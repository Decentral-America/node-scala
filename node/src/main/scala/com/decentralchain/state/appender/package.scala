package com.decentralchain.state

import cats.instances.seq.*
import cats.syntax.either.*
import cats.syntax.traverse.*
import com.typesafe.scalalogging.Logger
import com.decentralchain.account.{Address, PublicKey}
import com.decentralchain.block.{Block, BlockEndorsement, BlockSnapshot, FinalizationVoting}
import com.decentralchain.common.state.ByteStr
import com.decentralchain.consensus.PoSSelector
import com.decentralchain.consensus.hotstuff.HotStuffEquivocationProof
import com.decentralchain.crypto.bls.BlsPublicKey
import com.decentralchain.lang.ValidationError
import com.decentralchain.metrics.*
import com.decentralchain.mining.Miner
import com.decentralchain.network.BlockSnapshotResponse
import io.decentralchain.protobuf.PBSnapshots
import com.decentralchain.state
import com.decentralchain.state.BlockchainUpdaterImpl.BlockApplyResult
import com.decentralchain.state.BlockchainUpdaterImpl.BlockApplyResult.Applied
import com.decentralchain.state.diffs.BlockDiffer
import com.decentralchain.transaction.*
import com.decentralchain.transaction.TxValidationError.{BlockAppendError, BlockFromFuture, GenericError}
import com.decentralchain.utils.Time
import com.decentralchain.utx.UtxPool
import kamon.Kamon

package object appender {

  val MaxTimeDrift: Long = 100 // millis

  // Invalid blocks, that are already in blockchain
  private val exceptions = List(
    Height(812608) -> ByteStr.decodeBase58("2GNCYVy7k3kEPXzz12saMtRDeXFKr8cymVsG8Yxx3sZZ75eHj9csfXnGHuuJe7XawbcwjKdifUrV1uMq4ZNCWPf1").get,
    Height(813207) -> ByteStr.decodeBase58("5uZoDnRKeWZV9Thu2nvJVZ5dBvPB7k2gvpzFD618FMXCbBVBMN2rRyvKBZBhAGnGdgeh2LXEeSr9bJqruJxngsE7").get
  )

  private def responseToSnapshot(block: Block, height: Height)(s: BlockSnapshotResponse): Either[ValidationError, BlockSnapshot] =
    BlockDiffer.checkSnapshotCount(block.transactionData.size, s.snapshots.size).map { _ =>
      BlockSnapshot(
        block.id(),
        block.transactionData.zip(s.snapshots).map { case (tx, pbs) => PBSnapshots.fromProtobuf(pbs, tx.id(), height) }
      )
    }

  /** @return generatorBalances before newBlock
    */
  def findBlockAndGetGenerators(
      blockchain: Blockchain,
      newBlock: Block
  ): Either[ValidationError, (parentHeight: Height, generatorSet: GeneratorSet)] = {
    val parentBlockId = newBlock.header.reference
    val r             = for {
      parentHeight <- blockchain
        .heightOf(parentBlockId)
        .map(Height(_))
        .toRight(s"height: history does not contain parent $parentBlockId")

      blockHeight   = parentHeight.next
      currentPeriod = blockchain.generationPeriodOf(blockHeight)
      minerAddress  = newBlock.header.generator.toAddress

      conflictGenerators  = currentPeriod.fold(ConflictGenerators.empty)(blockchain.conflictGenerators).upTo(blockHeight)
      committedGenerators = currentPeriod.fold(Nil)(blockchain.committedGenerators)
      validGenerators     = committedGenerators.view
        .map { case v @ (address, _) => v -> blockchain.generatingBalance(address, Some(parentBlockId)) }
        .zipWithIndex
        .collect {
          case (((address, blsPk), balance), idx)
              if !conflictGenerators.contains(GeneratorIndex(idx))
                && blockchain.isGeneratingBalanceValid(parentHeight, newBlock.header, balance) =>
            GeneratorInfo(GeneratorIndex(idx), address, blsPk, balance)
        }
        .toSeq

      generatorSet = validGenerators.view.map(_.address).toSet

      // If no one commited, fallback to classic
      _ <- Either.raiseWhen(validGenerators.nonEmpty && !generatorSet.contains(minerAddress)) {
        s"$minerAddress is not allowed to generate a block, allowed: ${generatorSet.mkString(", ")}. " +
          s"If this is your node: commit to generation for the next period"
      }
    } yield (parentHeight, validGenerators)

    r.leftMap(GenericError(_))
  }

  /** The state an incoming block is validated against: the block it references, not the live tip.
    *
    * A key block can reference the current liquid block, any of its microblocks, or (competing for the same height)
    * the liquid block's parent. The live tip may contain microblocks the incoming block discards, or a competing
    * liquid block it replaces, so validating against the live tip makes the outcome depend on which liquid state this
    * node happens to hold. `referencedBlockchain` is the same view `BlockchainUpdaterImpl.processBlock` builds for
    * the referenced block, and it is used for every path that appends a key block: broadcast, extension and
    * challenge (ECO-413).
    *
    * The view is defined for a reference to the liquid block, one of its microblocks, the liquid block's parent, or
    * the last persisted block when there is no liquid block. `BlockAppender.apply` admits only such blocks;
    * `ExtensionAppender` first rolls back to the common block when it lies below the tip (otherwise the common block
    * is the liquid block or one of its microblocks), then each block references the one appended before it. For any
    * other reference `processBlock` rejects the block.
    */
  private def referencedView(blockchainUpdater: BlockchainUpdater & Blockchain, block: Block): Blockchain =
    blockchainUpdater.referencedBlockchain(block.header.reference)

  /** Validates a key block (no challenged header) against its referenced state and applies it. Shared by the
    * broadcast and extension paths.
    */
  private def validateAndProcessKeyBlock(
      blockchainUpdater: BlockchainUpdater & Blockchain,
      pos: PoSSelector,
      time: Time,
      verify: Boolean,
      txSignParCheck: Boolean
  )(block: Block, snapshot: Option[BlockSnapshotResponse]): Either[ValidationError, BlockApplyResult] = {
    val blockchain = referencedView(blockchainUpdater, block)
    for {
      data                  <- findBlockAndGetGenerators(blockchain, block)
      (hitSource, balances) <-
        if (verify) validateBlock(blockchain, pos, time, data.generatorSet)(block, data.parentHeight)
        else pos.validateGenerationSignature(block).map(_ -> Seq.empty)
      blockSnapshot <- snapshot.traverse(responseToSnapshot(block, Height(blockchain.height + 1)))
      applyResult   <-
        metrics.appendBlock
          .measureSuccessful(
            blockchainUpdater
              .processBlock(
                block,
                hitSource,
                blockSnapshot,
                balances,
                challengedHitSource = None,
                verify,
                txSignParCheck
              )
          )
    } yield applyResult
  }

  private[appender] def appendKeyBlock(
      blockchainUpdater: BlockchainUpdater & Blockchain,
      utx: UtxPool,
      pos: PoSSelector,
      time: Time,
      log: Logger,
      verify: Boolean,
      txSignParCheck: Boolean
  )(block: Block, snapshot: Option[BlockSnapshotResponse]): Either[ValidationError, BlockApplyResult] =
    validateAndProcessKeyBlock(blockchainUpdater, pos, time, verify, txSignParCheck)(block, snapshot).map {
      case res @ Applied(discardedDiffs = discardedDiffs) =>
        // NOTE: UTX cleanup is done in appender — could be refactored to a dedicated service
        if (block.transactionData.nonEmpty) {
          utx.removeAll(block.transactionData)
          log.trace(
            s"Removing txs of ${block.id()} ${block.transactionData.map(_.id()).mkString("(", ", ", ")")} from UTX pool"
          )
        }
        utx.setPrioritySnapshots(discardedDiffs)
        utx.scheduleCleanup()
        res
      case res => res
    }

  private[appender] def appendExtensionBlock(
      blockchainUpdater: BlockchainUpdater & Blockchain,
      pos: PoSSelector,
      time: Time,
      verify: Boolean,
      txSignParCheck: Boolean
  )(block: Block, snapshot: Option[BlockSnapshotResponse]): Either[ValidationError, (BlockApplyResult, Int)] =
    if (block.header.challengedHeader.nonEmpty)
      processBlockWithChallenge(blockchainUpdater, pos, time, verify, txSignParCheck)(block, snapshot)
    else
      validateAndProcessKeyBlock(blockchainUpdater, pos, time, verify, txSignParCheck)(block, snapshot).map(_ -> blockchainUpdater.height)

  private[appender] def appendChallengeBlock(
      blockchainUpdater: BlockchainUpdater & Blockchain,
      utx: UtxPool,
      pos: PoSSelector,
      time: Time,
      log: Logger,
      verify: Boolean,
      txSignParCheck: Boolean
  )(block: Block, snapshot: Option[BlockSnapshotResponse]): Either[ValidationError, BlockApplyResult] =
    processBlockWithChallenge(blockchainUpdater, pos, time, verify, txSignParCheck)(block, snapshot).map {
      case (res @ Applied(discardedDiffs = discardedDiffs), _) =>
        if (block.transactionData.nonEmpty) {
          utx.removeAll(block.transactionData)
          log.trace(
            s"Removing txs of ${block.id()} ${block.transactionData.map(_.id()).mkString("(", ", ", ")")} from UTX pool"
          )
        }
        utx.setPrioritySnapshots(discardedDiffs)
        utx.scheduleCleanup()
        res
      case (res, _) => res
    }

  private def processBlockWithChallenge(
      blockchainUpdater: BlockchainUpdater & Blockchain,
      pos: PoSSelector,
      time: Time,
      verify: Boolean,
      txSignParCheck: Boolean
  )(block: Block, snapshot: Option[BlockSnapshotResponse]): Either[ValidationError, (BlockApplyResult, Int)] = {
    // The challenging block and the challenged original reference the same block, so both are validated against
    // that block's state -- and the snapshot height derived from it. The live tip is wrong here in two ways: it may
    // still hold microblocks the challenge discards, and when the challenge replaces a liquid block at the same
    // height the live height is one above the challenging block's parent.
    val blockchain      = referencedView(blockchainUpdater, block)
    val challengedBlock = block.toOriginal
    for {
      data <- findBlockAndGetGenerators(blockchain, challengedBlock)

      (challengedHitSource, _) <-
        if (verify) validateBlock(blockchain, pos, time, data.generatorSet)(challengedBlock, data.parentHeight)
        else pos.validateGenerationSignature(challengedBlock).map(_ -> Seq.empty)

      (hitSource, balances) <-
        if (verify) validateBlock(blockchain, pos, time, data.generatorSet)(block, data.parentHeight)
        else pos.validateGenerationSignature(block).map(_ -> Seq.empty)

      blockSnapshot <- snapshot.traverse(responseToSnapshot(block, Height(blockchain.height + 1)))

      applyResult <-
        metrics.appendBlock
          .measureSuccessful(
            blockchainUpdater.processBlock(
              block,
              hitSource,
              blockSnapshot,
              balances,
              Some(challengedHitSource),
              verify,
              txSignParCheck
            )
          )
    } yield applyResult -> blockchainUpdater.height
  }

  /** @return
    *   Hit source
    */
  private def validateBlock(blockchainUpdater: Blockchain, pos: PoSSelector, time: Time, generatorSet: GeneratorSet)(
      block: Block,
      parentHeight: Height
  ): Either[ValidationError, (ByteStr, GeneratorSet)] =
    for {
      _ <- Miner.isAllowedForMiningByAccountScript(block.sender.toAddress, blockchainUpdater).leftMap(BlockAppendError(_, block))
      r <- blockConsensusValidation(blockchainUpdater, pos, time.correctedTime())(block, parentHeight)
      _ <- validateStateHash(block, blockchainUpdater)
      _ <- validateChallengedHeader(block, blockchainUpdater)
      b <- validateFinalizationVoting(block, blockchainUpdater, generatorSet)
    } yield (r, b)

  private def blockConsensusValidation(blockchain: Blockchain, pos: PoSSelector, currentTs: Long)(
      block: Block,
      parentHeight: Height
  ): Either[ValidationError, ByteStr] =
    metrics.blockConsensusValidation
      .measureSuccessful {
        val blockTime = block.header.timestamp
        val miner     = block.sender.toAddress

        for {
          parent <- blockchain.parentHeader(block.header).toRight(GenericError(s"parent: history does not contain parent ${block.header.reference}"))
          grandParent = blockchain.parentHeader(parent, 2)

          minerBalance <- minerBalance(blockchain, miner, parentHeight, block).leftMap(GenericError(_))
          _            <- validateBlockVersion(parentHeight.toInt, block, blockchain)
          _            <- Either.cond(blockTime - currentTs < MaxTimeDrift, (), BlockFromFuture(blockTime, currentTs))
          _            <- pos.validateBaseTarget(parentHeight.toInt, block, parent, grandParent)
          hitSource    <- pos.validateGenerationSignature(block)
          _            <- pos
            .validateBlockDelay(parentHeight.toInt, block.header, parent, minerBalance)
            .leftFlatMap(checkExceptions(parentHeight, block, _))
        } yield hitSource
      }
      .left
      .map {
        case GenericError(x) => GenericError(s"$block is invalid: $x")
        case x               => x
      }

  private def minerBalance(blockchain: Blockchain, minerAddress: Address, parentHeight: Height, block: Block): Either[String, Long] = {
    val parentBlockId = Some(block.header.reference)

    val ownBalance        = blockchain.generatingBalance(minerAddress, parentBlockId)
    val challengedBalance = block.header.challengedHeader.map(ch => blockchain.generatingBalance(ch.generator.toAddress, parentBlockId)).getOrElse(0L)
    val balance           = ownBalance + challengedBalance

    if (blockchain.isGeneratingBalanceValid(parentHeight, block.header, balance)) Either.right(balance)
    else if (minerAddress == block.sender.toAddress) Either.left(s"generator's effective balance $balance is less that required for generation")
    else Either.right(0L) // Ignore for a regular generator, not a miner
  }

  private def checkExceptions(height: Height, block: Block, origError: ValidationError): Either[ValidationError, Unit] =
    Either.raiseUnless(exceptions.contains((height, block.id())))(origError)

  private def validateBlockVersion(parentHeight: Int, block: Block, blockchain: Blockchain): Either[ValidationError, Unit] = {
    Either.cond(
      blockchain.blockVersionAt(parentHeight + 1) == block.header.version,
      (),
      GenericError(s"Block version should be equal to ${blockchain.blockVersionAt(parentHeight + 1)}")
    )
  }

  private def validateChallengedHeader(block: Block, blockchain: Blockchain): Either[ValidationError, Unit] =
    for {
      _ <- Either.cond(
        block.header.challengedHeader.isEmpty || blockchain.supportsLightNodeBlockFields(blockchain.height + 1),
        (),
        BlockAppendError("Challenged header is not supported yet", block)
      )
      _ <- Either.cond(
        !block.header.challengedHeader.map(_.generator).contains(block.header.generator),
        (),
        BlockAppendError("Challenged block generator and challenging block generator should not be equal", block)
      )
    } yield ()

  private def validateStateHash(block: Block, blockchain: Blockchain): Either[ValidationError, Unit] =
    Either.cond(
      block.header.stateHash.isEmpty || blockchain.supportsLightNodeBlockFields(blockchain.height + 1),
      (),
      BlockAppendError("Block state hash is not supported yet", block)
    )

  private def validateConflictingEndorsement(
      blockchain: Blockchain,
      commitedGenerators: IndexedSeq[(Address, BlsPublicKey)],
      conflictingGenerators: Set[GeneratorIndex],
      validEndorsements: Set[Address],
      minerAddress: Address,
      generatorsWithEnoughBalance: Set[GeneratorIndex],
      validFinalizedHeight: Height,
      allowLegacyDst: Boolean,
      liquidConflicts: Set[GeneratorIndex]
  )(
      conflictingEndorsement: BlockEndorsement
  ): Either[String, Unit] = for {
    _                       <- Either.raiseWhen(commitedGenerators.isEmpty)("No one committed")
    (address, blsPublicKey) <- commitedGenerators
      .lift(conflictingEndorsement.endorserIndex.toInt)
      .toRight(s"Invalid conflicting endorser index ${conflictingEndorsement.endorserIndex}")
    _ <- Either.raiseWhen(conflictingGenerators.contains(conflictingEndorsement.endorserIndex)) {
      "Second conflicting endorsement from one generator"
    }
    _ <- Either.raiseUnless(
      generatorsWithEnoughBalance.contains(conflictingEndorsement.endorserIndex) ||
        liquidConflicts.contains(conflictingEndorsement.endorserIndex) // Already accepted, and so left out of the generator set
    ) {
      s"Conflicting endorsement sender $address has insufficient balance"
    }
    _ <- Either.raiseWhen(address == minerAddress)("Conflicting endorsement from miner is not allowed")
    _ <- Either.raiseWhen(validEndorsements.contains(address))(s"Block contains both conflicting and valid endorsement from $address")
    _ <- Either.raiseWhen(conflictingEndorsement.finalizedHeight > validFinalizedHeight) {
      s"Finalized height ${conflictingEndorsement.finalizedHeight} is higher than expected $validFinalizedHeight"
    }
    finalizedBlock <- blockchain
      .blockHeader(conflictingEndorsement.finalizedHeight.toInt)
      .toRight(s"Can't find block at ${conflictingEndorsement.finalizedHeight}")
    _ <- Either.raiseWhen(conflictingEndorsement.finalizedId == finalizedBlock.id()) {
      s"Contains expected finalized block: ${conflictingEndorsement.finalizedId}"
    }
    _ <- conflictingEndorsement
      .signatureValid(blsPublicKey, allowLegacyDst)
      .leftMap(err => s"Invalid conflicting endorsement signature from $address: $err")
  } yield ()

  /** Deterministic, unconditional re-verification of block-carried HotStuff equivocation proofs
    * (finding H5 -- no local-flag gating, no `hotStuffSettings`/`slashingEnabled` reference here).
    * All-or-nothing: any failing proof fails the whole block.
    */
  private def validateHotStuffEquivocationProofs(
      fv: FinalizationVoting,
      resolve: HotStuffEquivocationProof => Either[String, (index: GeneratorIndex, blsPublicKey: BlsPublicKey)],
      knownConflictGenerators: Set[GeneratorIndex],
      enforceDisjointFromValid: Boolean,
      allowLegacyDst: Boolean
  ): Either[String, Unit] =
    if (fv.hotstuffConflicts.isEmpty) Right(())
    else
      for {
        resolved <- fv.hotstuffConflicts.toList.traverse(proof => proof.consistent.flatMap(_ => resolve(proof)).map(proof -> _))
        // Positions in the block's own committee: a previous-period proof and a current one can name the same generator.
        voters = resolved.map(_._2.index.toInt)
        _ <- Either.raiseWhen(voters.toSet.size != voters.length)("Duplicate equivocation-proof voter indexes")
        conflictIdxs = fv.conflict.map(_.endorserIndex.toInt).toSet
        validIdxs    = fv.valid.map(_.toInt).toSet
        _ <- resolved.traverse { case (proof, offender) =>
          val index = offender.index.toInt
          for {
            _ <- Either.raiseWhen(knownConflictGenerators.contains(offender.index))(
              s"Voter $index is already excluded as a conflict generator"
            )
            _ <- Either.raiseWhen(conflictIdxs.contains(index))(
              s"Voter $index already carries a conflicting endorsement in this voting"
            )
            _ <- Either.raiseWhen(enforceDisjointFromValid && validIdxs.contains(index))(
              s"Voter $index carries both a valid endorsement and an equivocation proof in this voting"
            )
            _ <- proof.signaturesValid(_ => Some(offender.blsPublicKey), allowLegacyDst)
          } yield ()
        }
      } yield ()

  /** @param liquidConflicts
    *   conflicting endorsers the liquid block carried before the microblock being validated; empty for a whole block
    */
  def validateFinalizationVoting(
      block: Block,
      blockchain: Blockchain,
      generatorSet: GeneratorSet,
      liquidConflicts: Set[GeneratorIndex] = Set.empty
  ): Either[ValidationError, GeneratorSet] =
    block.header.finalizationVoting
      .fold(Right(generatorSet)) { fv =>
        for {
          _ <- Either.raiseUnless(blockchain.supportsFinalizationVoting(blockchain.height + 1))(
            "Finalization voting is not allowed before Deterministic Finality feature activation"
          )
          _ <- Either.raiseWhen(block.header.challengedHeader.nonEmpty && block.header.finalizationVoting.nonEmpty)(
            "Finalization voting is not allowed in challenging block"
          )
          _ <- Either.raiseWhen(fv.finalizedHeight < GenesisBlockHeight)(s"Finalized block height is less than $GenesisBlockHeight")
          _ <- Either.raiseWhen(fv.finalizedHeight.toInt >= blockchain.height)("Voting for finalized block")
          _ <- Either.raiseWhen(fv.valid.isEmpty && fv.conflict.isEmpty && fv.hotstuffConflicts.isEmpty)(
            "Finalization voting contains neither valid nor conflicting endorsements nor equivocation proofs"
          )
          _ <- Either.raiseWhen(fv.valid.size > blockchain.settings.functionalitySettings.maxValidEndorsers)("Too many valid endorsements")
          _ <- Either.raiseWhen(fv.valid.toSet.size != fv.valid.length)("Duplicate valid endorser indexes")
          _ <- Either.raiseWhen(fv.conflict.groupBy(_.endorserIndex).size != fv.conflict.length)("Duplicate conflicting endorser indexes")

          generatorsWithEnoughBalance = generatorSet.view.map(_._1).toSet
          blockHeight                 = Height(blockchain.height + 1)
          legacyDstAllowed            = blockchain.legacyBlsDstAllowedAt(blockHeight.toInt)
          blockGenerationPeriod <- blockchain
            .generationPeriodOf(blockHeight)
            .toRight(s"No period for height $blockHeight")
          allCommittedGenerators = blockchain.committedGenerators(blockGenerationPeriod)

          validEndorsers <- fv.valid.traverse { gi =>
            allCommittedGenerators.lift(gi.toInt).toRight(s"Invalid endorser index: $gi, expected < ${allCommittedGenerators.length}")
          }
          _ <- fv.valid.traverse { idx =>
            Either.raiseUnless(generatorsWithEnoughBalance.contains(idx))(s"Valid endorsement sender $idx has insufficient balance")
          }
          validEndorserAddresses = validEndorsers.view.map(_._1).toSet
          _ <- Either.raiseWhen(validEndorserAddresses.contains(block.header.generator.toAddress))("Miner can't endorse its own block")

          knownConflictGenerators = blockchain.conflictGenerators(blockGenerationPeriod).upTo(blockHeight)
          _ <- fv.conflict
            .traverse(
              validateConflictingEndorsement(
                blockchain,
                allCommittedGenerators,
                knownConflictGenerators,
                validEndorserAddresses,
                block.header.generator.toAddress,
                generatorsWithEnoughBalance,
                fv.finalizedHeight,
                legacyDstAllowed,
                liquidConflicts
              )
            )
          _ <- validateHotStuffEquivocationProofs(
            fv,
            HotStuffCrossPeriod.resolve(blockchain, blockGenerationPeriod, blockHeight, _),
            knownConflictGenerators,
            enforceDisjointFromValid = blockHeight.toInt >= blockchain.settings.functionalitySettings.finalityHardeningHeight,
            allowLegacyDst = legacyDstAllowed
          )
          // Safe by construction: FinalizationVoting.allConflictGeneratorIndexes wraps each proof's raw voterIndex
          // in GeneratorIndex.apply, which throws on negative input. That's sound here because
          // PBHotStuffEquivocationProofs.vanilla already rejects any wire proof with voterIndex < 0 at decode
          // time, before it can ever reach this validation -- see PBHotStuffEquivocationProofs.vanilla.
          conflictingEndorsers     = ConflictIndexMapping.conflictIndexes(blockchain, blockGenerationPeriod, fv).toSet
          nonConflictingGenerators = generatorSet.filterNot(x => conflictingEndorsers.contains(x.index))
          _ <- fv.aggregatedEndorsement match {
            case None => Either.raiseWhen(validEndorsers.nonEmpty)("No endorsements are included, but aggregated endorsement signature is non-empty")
            case Some(aggregatedEndorsement) =>
              if (validEndorsers.isEmpty) Left("Endorsements are included, but aggregated endorsement signature is empty")
              else
                for {
                  finalizedBlockId <- blockchain.blockId(fv.finalizedHeight.toInt).toRight(s"Unable to get block ID at height ${fv.finalizedHeight}")
                  _                <-
                    if (validEndorsers.isEmpty) Either.unit
                    else
                      BlockEndorsement.verifyAgg(
                        aggregatedEndorsement.arr,
                        BlockEndorsement.mkMessage(finalizedBlockId, fv.finalizedHeight, block.header.reference),
                        validEndorsers.view.map(_._2.arr),
                        legacyDstAllowed
                      )
                } yield ()
          }
        } yield nonConflictingGenerators
      }
      .leftMap(s => BlockAppendError(s, block))

  private object metrics {
    val blockConsensusValidation = Kamon.timer("block-appender.block-consensus-validation").withoutTags()
    val appendBlock              = Kamon.timer("block-appender.blockchain-append-block").withoutTags()
  }

}
