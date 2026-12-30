package com.decentralchain.mining

import cats.syntax.either.*
import com.decentralchain.account.{Address, AddressScheme, KeyPair, PKKeyPair}
import com.decentralchain.block.Block.*
import com.decentralchain.block.{Block, FinalizationVoting, SignedBlockHeader}
import com.decentralchain.common.state.ByteStr
import com.decentralchain.consensus.hotstuff.HotStuffEquivocationProof
import com.decentralchain.consensus.nxt.NxtLikeConsensusBlockData
import com.decentralchain.consensus.{GeneratingBalanceProvider, PoSSelector}
import com.decentralchain.crypto
import com.decentralchain.crypto.bls.BlsKeyPair
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.metrics.{BlockStats, Instrumented, *}
import com.decentralchain.mining.Miner.*
import com.decentralchain.mining.microblocks.MicroBlockMiner
import com.decentralchain.network.*
import com.decentralchain.settings.DCCSettings
import com.decentralchain.state.*
import com.decentralchain.state.BlockchainUpdaterImpl.BlockApplyResult.{Applied, Ignored}
import com.decentralchain.state.appender.BlockAppender
import com.decentralchain.state.diffs.BlockDiffer
import com.decentralchain.state.diffs.FeeValidation.{FeeConstants, FeeUnit}
import com.decentralchain.transaction.*
import com.decentralchain.transaction.TxValidationError.BlockFromFuture
import com.decentralchain.utils.{ScorexLogging, Time}
import com.decentralchain.utx.UtxPool
import com.decentralchain.utx.UtxPool.PackStrategy
import com.decentralchain.wallet.Wallet
import io.netty.channel.group.ChannelGroup
import kamon.Kamon
import monix.eval.Task
import monix.execution.Scheduler
import monix.execution.cancelables.{CompositeCancelable, SerialCancelable}
import monix.reactive.Observable

import java.time.LocalTime
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

trait Miner {
  def scheduleMining(baseBlockchain: Option[Blockchain] = None, cancelMicroBlockMining: Boolean = true): Unit
}

trait MinerDebugInfo {
  def state: MinerDebugInfo.State
  def getNextBlockGenerationOffset(account: KeyPair): Either[String, FiniteDuration]
}

object MinerDebugInfo {
  sealed trait State
  case object MiningBlocks              extends State
  case object MiningMicroblocks         extends State
  case object Disabled                  extends State
  final case class Error(error: String) extends State
}

class MinerImpl(
    allChannels: ChannelGroup,
    blockchainUpdater: Blockchain & BlockchainUpdater & NG,
    settings: DCCSettings,
    timeService: Time,
    utx: UtxPool,
    blockEndorser: BlockEndorser,
    endorsementStorage: EndorsementStorage,
    wallet: Wallet,
    pos: PoSSelector,
    val minerScheduler: Scheduler,
    val appenderScheduler: Scheduler,
    transactionAdded: Observable[Unit],
    maxTimeDrift: Long = appender.MaxTimeDrift,
    hotStuffEquivocations: () => Seq[HotStuffEquivocationProof] = () => Seq.empty
) extends Miner
    with MinerDebugInfo
    with ScorexLogging {

  private val minerSettings              = settings.minerSettings
  private val minMicroBlockDurationMills = minerSettings.minMicroBlockAge.toMillis
  private val blockchainSettings         = settings.blockchainSettings

  private val scheduledAttempts = SerialCancelable()
  private val microBlockAttempt = SerialCancelable()

  // Per-account guard against re-dispatching a self-commit attempt on every `forgeBlock` re-entry
  // at the same period boundary (generateBlockTask recurses into forgeBlock on TemporaryFailure/
  // Ignored/no-quorum paths -- see the retry branches below -- and each re-entry would otherwise
  // re-run maybeSelfCommit). Tracks only the LAST period.next attempted per account: a single value
  // per account naturally supersedes itself as periods advance, so this needs no separate cleanup
  // and cannot grow unboundedly. This is NOT a substitute for the on-chain
  // committedGenerators(period.next) gate -- it only suppresses redundant same-process dispatch of
  // an already-attempted period; a fresh process restart legitimately attempts again.
  private val lastSelfCommitAttempt = new AtomicReference[Map[Address, GenerationPeriod]](Map.empty)

  // The self-commit accepted into the UTX pool for each account, with when it was last broadcast. Its
  // single broadcast can reach nobody (live testnet 2026-10-07: main self-committed 8s after a restart,
  // with 0 peers until 2 minutes later, and lost its committee slot), so while it is still pending it is
  // re-broadcast from later forges at most every `SelfCommitRebroadcastInterval`.
  private val pendingSelfCommits = new AtomicReference[Map[Address, (CommitToGenerationTransaction, Long)]](Map.empty)

  @volatile
  private var debugStateRef: MinerDebugInfo.State = MinerDebugInfo.Disabled

  private val microBlockMiner: MicroBlockMiner = MicroBlockMiner(
    debugStateRef = _,
    allChannels,
    blockchainUpdater,
    utx,
    endorsementStorage,
    blockEndorser,
    settings.minerSettings,
    minerScheduler,
    appenderScheduler,
    transactionAdded
  )

  def getNextBlockGenerationOffset(account: KeyPair): Either[String, FiniteDuration] =
    this.nextBlockGenOffsetWithConditions(account, blockchainUpdater)

  def scheduleMining(baseBlockchain: Option[Blockchain], cancelMicroBlockMining: Boolean): Unit =
    if (!settings.enableLightMode || blockchainUpdater.supportsLightNodeBlockFields()) {
      val accounts = if (settings.minerSettings.privateKeys.nonEmpty) {
        settings.minerSettings.privateKeys.map(PKKeyPair(_))
      } else {
        wallet.privateKeyAccounts
      }

      scheduledAttempts := CompositeCancelable.fromSet(accounts.map { account =>
        generateBlockTask(account, baseBlockchain)
          .onErrorHandle(err => log.warn(s"Error mining block by ${account.toAddress}: ${err.getMessage}"))
          .runAsyncLogErr(using appenderScheduler)
      }.toSet)

      if (cancelMicroBlockMining) {
        Miner.blockMiningStarted.increment()
        microBlockAttempt := SerialCancelable()
        debugStateRef = MinerDebugInfo.MiningBlocks
      }
    }

  override def state: MinerDebugInfo.State = debugStateRef

  private def checkAge(parentHeight: Int, parentTimestamp: Long): Either[String, Unit] =
    Either
      .cond(parentHeight == 1, (), (timeService.correctedTime() - parentTimestamp).millis)
      .left
      .flatMap(blockAge =>
        Either.cond(
          blockAge <= minerSettings.intervalAfterLastBlockThenGenerationIsAllowed,
          (),
          s"BlockChain is too old (last block timestamp is $parentTimestamp generated $blockAge ago)"
        )
      )

  private def ngEnabled: Boolean = blockchainUpdater.featureActivationHeight(BlockchainFeatures.NG).exists(Height(blockchainUpdater.height) > _ + 1)

  private def consensusData(blockchain: Blockchain, account: KeyPair, blockTime: Long): Either[String, NxtLikeConsensusBlockData] = {
    val lastBlockHeader = blockchain.lastBlockHeader.get.header
    pos
      .copy(blockchain = blockchain)
      .consensusData(
        account,
        blockchain.height,
        blockchainSettings.genesisSettings.averageBlockDelay,
        lastBlockHeader.baseTarget,
        lastBlockHeader.timestamp,
        blockchainUpdater.parentHeader(lastBlockHeader, 2).map(_.timestamp),
        blockTime
      )
      .leftMap(_.toString)
  }

  private def packTransactionsForKeyBlock(
      miner: Address,
      reference: ByteStr,
      prevStateHash: Option[ByteStr]
  ): Either[String, (Seq[Transaction], MiningConstraint, Option[ByteStr])] = {
    val estimators = MiningConstraints(blockchainUpdater, blockchainUpdater.height, Some(minerSettings))
    Miner
      .keyBlockStateHash(prevStateHash, BlockDiffer.createInitialBlockSnapshot(blockchainUpdater, reference, miner), miner, reference)
      .leftMap { err =>
        log.error(err)
        err
      }
      .map { keyBlockStateHash =>
        if (blockchainUpdater.isFeatureActivated(BlockchainFeatures.NG)) (Seq.empty, estimators.total, keyBlockStateHash)
        else {
          val mdConstraint                                       = MultiDimensionalMiningConstraint(estimators.total, estimators.keyBlock)
          val (maybeUnconfirmed, updatedMdConstraint, stateHash) = Instrumented.logMeasure(log, "packing unconfirmed transactions for block")(
            utx.packUnconfirmed(mdConstraint, keyBlockStateHash, PackStrategy.Limit(settings.minerSettings.microBlockInterval))
          )
          val unconfirmed = maybeUnconfirmed.getOrElse(Seq.empty)
          log.debug(s"Adding ${unconfirmed.size} unconfirmed transaction(s) to new block")
          (unconfirmed, updatedMdConstraint.head, stateHash)
        }
      }
  }

  def forgeBlock(account: KeyPair, referenceOpt: Option[ByteStr] = None): ForgeAttemptResult = {
    // should take last block right at the time of mining since microblocks might have been added
    def bestReference(): ByteStr = {
      val lastBlockHeader = blockchainUpdater.lastBlockHeader.get.header

      val maxMicroblockTimestampOffsetMs = // See min-micro-block-age in application.conf
        if (wallet.privateKeyAccount(lastBlockHeader.generator.toAddress).isRight) minMicroBlockDurationMills
        else 0L

      val lastBlockInfo = blockchainUpdater.bestLastBlockInfo(timeService.monotonicMillis() - maxMicroblockTimestampOffsetMs)
      lastBlockInfo.get.blockId
    }

    // The endorsement grace (up to 1200ms, see tryCollectSelfWithGrace) runs BEFORE the reference is
    // chosen, never after. Choosing the reference first and then blocking on the grace orphaned every
    // microblock the liquid-block owner appended during that window: the key block was sealed on the
    // stale tip, the orphaned microblock's transactions went back to the UTX pool, and any transaction
    // that depended on them (a transfer from a just-funded account, an invoke of a just-set dApp
    // script) was revalidated against state without them and evicted, never to be mined. Live testnet
    // 2026-10-10: 4 of the 18 key blocks that followed a microblock orphaned it, each with a ~1.2s
    // forge-to-append gap on every generator, and the admin E2E suite lost 4 dependent transactions.
    // If no microblock arrives during the grace the tip is unchanged and the collected voting is used
    // as before; if one does, the fresh tip is referenced and gets a single immediate collect (the
    // same None fallback the grace already has when nothing arrives in time).
    val address                 = account.toAddress
    val (reference, selfVoting) = referenceOpt match {
      case Some(ref) => (ref, () => tryCollectSelfWithGrace(ref, address))
      case None      =>
        val candidate = bestReference()
        val collected = tryCollectSelfWithGrace(candidate, address)
        val ref       = bestReference()
        (ref, () => if (ref == candidate) collected else blockEndorser.tryCollectSelf(ref, address))
    }

    // Pinned to `reference` so every read below (generatingBalance, isMiningAllowed, isConflict,
    // nextBlockVersion, lastStateHash, isFeatureActivated, consensusData, blockFeatures) is consistent
    // with what block-append validation will reconstruct from the same reference -- the fix for the
    // miner/validator read-skew class of bug (upstream PR #4034). Task 8 (appender) and Task 9
    // (BlockchainUpdaterImpl) match this same pinned-read pattern.
    val blockchain     = blockchainUpdater.referencedBlockchain(reference)
    val refBlockHeader = blockchain.lastBlockHeader.get
    val refBaseTarget  = refBlockHeader.header.baseTarget
    val height         = blockchain.height
    val newBlockHeight = Height(height + 1)
    val version        = blockchain.nextBlockVersion

    // Self-commit is attempted on EVERY key-block forge within the generation period, NOT only at the
    // period boundary. A CommitToGenerationTransaction is only accepted while
    // `blockchain.currentGenerationPeriod.next.start == tx.generationPeriodStart`
    // (CommitToGenerationTransactionDiff) -- i.e. it is valid for the WHOLE of `period` and becomes
    // permanently invalid (and gets evicted by UTX revalidation) the moment the chain enters
    // `period.next`. Attempting only at `period.end` gave the tx a single liquid period's microblock
    // window to land, with no retry -- and since `packTransactionsForKeyBlock` has already run by then,
    // it could never even make the block being forged at that moment. That single-shot pattern was
    // observed failing live 4/4 times in this codebase's history, which is exactly why the external
    // auto-commit-generators cron this replaces fired every 5-10 minutes across the entire ~100-block
    // period instead of once. Placed here, deliberately OUTSIDE the stopReasons/retryReasons
    // Either-chain: it is a pure fire-and-forget side effect (see maybeSelfCommit) and must never be
    // able to fail, delay, or otherwise perturb block forging. Cheap to call every forge --
    // maybeSelfCommit short-circuits on the memoized on-chain committedGenerators(period.next) gate
    // and on the per-(account, period.next) in-process claim before doing any work, so all but the
    // first call per period are no-ops.
    // The target is derived from the period of the LIQUID TIP (`height`), not of the block being forged
    // (`newBlockHeight`): the transaction is validated by the UTX pool (and later packed into a
    // microblock) against the liquid tip, whose `currentGenerationPeriod.next.start` is what
    // CommitToGenerationTransactionDiff requires. Deriving it from `newBlockHeight` made every attempt
    // taken while forging the FIRST block of a period target one period too far and get rejected
    // (`Expected the next period start height (x01), got x01+100`, live testnet 2026-10-04..06).
    blockchain.generationPeriodOf(Height(height)).foreach(period => maybeSelfCommit(account, blockchain, period))

    metrics.blockBuildTimeStats.measureSuccessful {
      val stopReasons = for {
        _ <- isAllowedForMiningByAccountScript(address, blockchain)
        balance = blockchain.generatingBalance(address)
        _ <- Either.raiseUnless(GeneratingBalanceProvider.isMiningAllowed(blockchain, newBlockHeight, balance)) {
          val minBalance = GeneratingBalanceProvider.minMiningBalance(blockchain, newBlockHeight)
          s"$address generating balance $balance below minimal $minBalance at $newBlockHeight"
        }
        _ <- Either.raiseWhen(blockchain.isConflict(newBlockHeight, address)) {
          s"$address is conflict on $newBlockHeight. Try to commit to generation on next period"
        }
      } yield balance

      def retryReasons(balance: Long) = for {
        _               <- checkQuorumAvailable()
        validBlockDelay <- pos
          .getValidBlockDelay(height, account, refBaseTarget, balance)
          .leftMap(_.toString)
        currentTime = timeService.correctedTime()
        blockTime   = math.max(
          refBlockHeader.header.timestamp + validBlockDelay,
          currentTime - 1.minute.toMillis
        )
        _ <- Either.cond(
          blockTime <= currentTime + maxTimeDrift,
          log.debug(s"Forging with $address, balance $balance, prev block $reference at $height with target $refBaseTarget"),
          s"Block time $blockTime is from the future: current time is $currentTime, MaxTimeDrift = $maxTimeDrift"
        )
        consensusData <- consensusData(blockchain, account, blockTime)
        prevStateHash =
          if (blockchain.isFeatureActivated(BlockchainFeatures.LightNode, newBlockHeight.toInt))
            Some(blockchain.lastStateHash(Some(reference)))
          else None
        (unconfirmed, totalConstraint, stateHash) <- packTransactionsForKeyBlock(address, reference, prevStateHash)
        committedGeneratorsHash = {
          // A period boundary is the LAST height of a GenerationPeriod (period.end), not simply
          // "height % generationPeriodLength == 0". Periods are anchored to the DeterministicFinality
          // feature's ACTIVATION height (see GenerationPeriod.from), which is only guaranteed to be 0
          // on testnet (pre-activated at genesis); on any chain where the feature activates at a
          // non-zero, non-period-aligned height, plain modulo arithmetic checks the wrong heights
          // entirely and this would silently never validate.
          blockchain.generationPeriodOf(newBlockHeight).filter(_.end == newBlockHeight).map { period =>
            val validators = blockchain.committedGenerators(period.next).sortBy(_._1.toString)
            // Observability alarm for the self-commit feature. The likely real failure mode is silent:
            // the tx was built and accepted into the UTX pool, then evicted by revalidation or simply
            // never mined -- producing no log line at all and looking exactly like "already committed,
            // nothing to do". This is the last height at which the upcoming period's committee can
            // still be influenced, so an absent address here IS the operator-actionable condition.
            // `validators` is already computed right here for the committee hash, so this costs nothing.
            if (minerSettings.selfCommitToGeneration && !validators.exists(_._1 == address))
              log.warn(
                s"$address failed to self-commit to generation period ${period.next}: not in the committed generators at period end $newBlockHeight"
              )
            ByteStr(crypto.fastHash(validators.flatMap { case (addr, blsKey) => addr.bytes ++ blsKey.arr }.toArray))
          }
        }
        block <- Block
          .buildAndSign(
            version,
            blockTime,
            reference,
            consensusData.baseTarget,
            consensusData.generationSignature,
            unconfirmed,
            account,
            blockFeatures(blockchain, version),
            blockRewardVote(version),
            if (blockchain.supportsLightNodeBlockFields(newBlockHeight.toInt)) stateHash else None,
            challengedHeader = None,
            // A key block seals the current tip (reference) and extends it directly, so THIS
            // block's own reference is that tip's id -- the candidate that block-append validation
            // reconstructs from `block.header.reference`. That's a DIFFERENT candidate than what
            // `vote()` produces (the tip's own parent, matching what a microblock extending the tip
            // would need instead) -- so unlike MicroBlockMinerImpl (where every microblock in a liquid
            // period shares the SAME candidate and carrying forward a prior vote is correct), every key
            // block targets a brand new candidate; there is nothing valid to carry forward here.
            // blockEndorser.tryCollectSelf is the parallel round that targets the tip's own id
            // specifically -- use its result (see tryCollectSelfWithGrace for why a single immediate
            // attempt isn't enough), or None if still nothing after giving other nodes' endorsements a
            // fair chance to arrive (safe: matches pre-fix behavior).
            // The self-round's endorser indexes refer to the committee of the TIP's generation period
            // (BlockEndorser.castVote), but block validation resolves them against the committee of
            // the NEW block's period (appender.validateFinalizationVoting). On the first block of a
            // period whose committee differs, carrying them made the miner forge a block it then
            // rejected itself ("Invalid endorser index: 1, expected < 0") and retry it forever: a chain
            // wedge, seen intermittently in node-it OneNodeFinalizationTestSuite since 2026-07-30.
            // Carry the votes only when both committees are identical (same members, same order).
            finalizationVoting = withHotStuffConflicts(
              if (selfVotingCommitteeMatches(blockchain, Height(height), newBlockHeight))
                Miner.withoutUnderfundedConflicts(selfVoting(), hasGeneratingBalance(blockchain, reference, newBlockHeight, blockTime))
              else None
            ),
            committedGeneratorsHash = committedGeneratorsHash
          )
          .leftMap(_.err)
      } yield ForgeAttemptResult.Success(block, totalConstraint)

      stopReasons
        .leftMap(ForgeAttemptResult.PermanentFailure.apply)
        .flatMap { balance =>
          retryReasons(balance).leftMap(ForgeAttemptResult.TemporaryFailure.apply)
        }
    }.merge
  }

  /** Checked-and-set BEFORE dispatching the async self-commit `Task`: returns true (and records the
    * claim) only the FIRST time a given (account, period.next) pair is seen by this process. Keyed on
    * `period.next` rather than on height, which is what makes calling `maybeSelfCommit` on EVERY
    * key-block forge throughout the period (see `forgeBlock`) safe: the many forges within one period
    * all resolve to the same `period.next`, so exactly one attempt is dispatched per period per
    * account, no matter how many times we are called or how often `generateBlockTask` recurses back
    * into `forgeBlock` at the same height (its TemporaryFailure/Ignored/no-quorum retry branches).
    * Without it, every forge would mint a distinct tx id -- CommitToGenerationTransaction's id is a
    * FastHashId over bodyBytes, which includes a freshly minted `timestamp` -- and so would sail past
    * the UTX pool's containsKey-by-id dedup, filling the pool with near-duplicate commits.
    *
    * Not a correctness gate (the on-chain `committedGenerators` check and
    * `CommitToGenerationTransactionDiff`'s on-append rejection are what actually prevent a double
    * commit from landing) -- purely a UTX-churn and log-noise suppressor. The claim is held for as long as
    * the attempt sits in the UTX pool (it is broadcast and stays valid for the whole period, so re-minting
    * it with a fresh timestamp would not make it land sooner), but it is RELEASED by
    * `releaseSelfCommitAttempt` when the attempt is rejected or fails to build, so a later forge in the
    * same period retries instead of giving up for the rest of the period.
    * The map tracks only the LAST `period.next` attempted per account, so entries supersede themselves
    * as periods advance -- no cleanup needed, and it cannot grow unboundedly. A fresh process restart
    * legitimately attempts again.
    */
  private def claimSelfCommitAttempt(address: Address, period: GenerationPeriod): Boolean = {
    val target  = period.next
    var claimed = false
    lastSelfCommitAttempt.updateAndGet { attempts =>
      if (attempts.get(address).contains(target)) attempts
      else {
        claimed = true
        attempts.updated(address, target)
      }
    }
    claimed
  }

  /** Releases a claim made by `claimSelfCommitAttempt` for an attempt that did NOT land in the UTX pool
    * (rejected, failed to build, or threw), so a later forge in the same period retries. Without this a
    * single rejected attempt consumed the period's only chance: live testnet 2026-10-04..06, a node forged
    * all 100 blocks of a period after one rejected attempt and never retried, leaving the next period's
    * committee empty. Only releases if the claim still names `target`, so it never clobbers a claim for a
    * newer period made meanwhile.
    */
  private def releaseSelfCommitAttempt(address: Address, target: GenerationPeriod): Unit = {
    lastSelfCommitAttempt.updateAndGet(attempts => if (attempts.get(address).contains(target)) attempts.removed(address) else attempts)
    ()
  }

  /** Keeps an accepted-but-not-yet-mined self-commit for `period.next` alive until it lands:
    *   - on chain (committed) or for another period: forget it;
    *   - still in the UTX pool: re-broadcast it, at most every `SelfCommitRebroadcastInterval` (same
    *     transaction, so peers dedup it by id; nothing new is signed);
    *   - gone from the pool without landing (evicted): release the claim so this call dispatches a new one.
    */
  private def followUpPendingSelfCommit(address: Address, period: GenerationPeriod, alreadyCommitted: Boolean): Unit =
    pendingSelfCommits.get().get(address).foreach { case (tx, lastBroadcast) =>
      if (alreadyCommitted || tx.generationPeriodStart != period.next.start) {
        pendingSelfCommits.updateAndGet(_.removed(address))
      } else if (utx.transactionById(tx.id()).isDefined) {
        val now = timeService.correctedTime()
        if (now - lastBroadcast >= Miner.SelfCommitRebroadcastInterval.toMillis) {
          allChannels.broadcast(tx)
          pendingSelfCommits.updateAndGet(_.updated(address, (tx, now)))
          log.info(s"Re-broadcast pending self-commit ${tx.id()} of $address to generation period ${period.next}")
        }
      } else {
        pendingSelfCommits.updateAndGet(_.removed(address))
        releaseSelfCommitAttempt(address, period.next)
        log.warn(s"Pending self-commit ${tx.id()} of $address to generation period ${period.next} left the UTX pool without landing; retrying")
      }
    }

  /** In-process replacement for the external auto-commit-generators/commit-generators-hotstuff
    * GH Actions crons (docs/superpowers/plans/2026-09-12-inprocess-self-commit-generation.md).
    * Called from `forgeBlock` on EVERY key-block forge for which the height falls inside a generation
    * period -- not just at the period boundary -- mirroring the every-5-to-10-minutes cadence of the
    * cron it replaces, because the transaction is valid for the whole of `period` and a single-shot
    * attempt was observed failing live 4/4 times. Its two short-circuit gates (the on-chain
    * `committedGenerators(period.next)` membership check and `claimSelfCommitAttempt`) make all but
    * the first call per period a cheap no-op; `committedGenerators` is memoized in `Caches.scala`, so
    * even the repeated reads do not mean repeated real blockchain queries.
    * Dispatched fire-and-forget on `appenderScheduler` (NOT `minerScheduler`, which `forgeBlock`
    * itself runs on -- see the executeOn call above) so a slow BLS sign or UTX pool contention never
    * delays block forging, which must stay fast.
    * Never constructs PoP bytes by hand -- goes through `CommitToGenerationTransaction.mkPopSignature`
    * exclusively, per the single-source-of-truth requirement documented at
    * `CommitToGenerationTransaction.scala:50-57`.
    * Guarded per-account by `claimSelfCommitAttempt` so the many forges within one period (and
    * `forgeBlock` re-entries at the same height via generateBlockTask's retry paths) dispatch exactly
    * one attempt per period.
    */
  private[mining] def maybeSelfCommit(account: KeyPair, blockchain: Blockchain, period: GenerationPeriod): Unit = {
    val alreadyCommitted = blockchain.committedGenerators(period.next).exists(_._1 == account.toAddress)
    followUpPendingSelfCommit(account.toAddress, period, alreadyCommitted)
    if (Miner.shouldSelfCommit(minerSettings.selfCommitToGeneration, alreadyCommitted) && claimSelfCommitAttempt(account.toAddress, period)) {
      Task {
        val blsKeyPair = BlsKeyPair(account.privateKey)
        val chainId    = AddressScheme.current.chainId
        val signature  = CommitToGenerationTransaction.mkPopSignature(blsKeyPair, period.next.start, account.publicKey, chainId)
        CommitToGenerationTransaction.selfSigned(
          version = TxVersion.V1,
          sender = account,
          endorserPublicKey = blsKeyPair.publicKey,
          generationPeriodStart = period.next.start,
          timestamp = timeService.correctedTime(),
          // The standard fee constant for this transaction type -- NOT `DepositInDcclets`. Those are
          // two different economic concepts: `DepositInDcclets` (100 DCC) is the generation DEPOSIT,
          // derived implicitly from committee membership by BalanceDiffValidation/BlockDiffer, never
          // paid as a fee. This matches exactly what the REST construction path
          // (`CommitToGenerationRequest.toTxFrom`) defaults to, so the in-process and HTTP paths
          // cannot silently disagree on the economics of the same transaction type.
          feeInDcc = FeeConstants(TransactionType.CommitToGeneration) * FeeUnit,
          commitmentSignature = signature,
          chainId = chainId
        ) match {
          case Right(tx) =>
            utx.putIfNew(tx).resultE match {
              case Right(true) =>
                // Gossip it like any REST-submitted transaction (TransactionPublisher broadcasts on accept).
                // utx.putIfNew alone only adds it to THIS node's pool, so it could only ever be mined in this
                // node's own blocks: live testnet 2026-10-04..06, 61/61 commits on chain were in a block forged
                // by their own sender, and a node that did not forge in time lost its committee slot.
                allChannels.broadcast(tx)
                pendingSelfCommits.updateAndGet(_.updated(account.toAddress, (tx, timeService.correctedTime())))
                log.info(s"Self-committed ${account.toAddress} to generation period ${period.next}")
              case Right(false) => log.debug(s"Self-commit for ${account.toAddress} at period ${period.next}: already in UTX pool")
              case Left(err)    =>
                releaseSelfCommitAttempt(account.toAddress, period.next)
                log.warn(s"Self-commit for ${account.toAddress} at period ${period.next} rejected: $err")
            }
          case Left(err) =>
            releaseSelfCommitAttempt(account.toAddress, period.next)
            log.warn(s"Failed to build self-commit tx for ${account.toAddress} at period ${period.next}: $err")
        }
      }.onErrorHandle { err =>
        releaseSelfCommitAttempt(account.toAddress, period.next)
        log.warn(s"Self-commit for ${account.toAddress} failed: ${err.getMessage}")
      }.runAsyncLogErr(using appenderScheduler)
      ()
    }
  }

  // The round that collected the self-voting saw the balances of the tip's parent, this block is validated against the tip
  private def hasGeneratingBalance(blockchain: Blockchain, reference: BlockId, newBlockHeight: Height, blockTime: Long)(
      index: GeneratorIndex
  ): Boolean =
    blockchain
      .generationPeriodOf(newBlockHeight)
      .flatMap(blockchain.committedGenerators(_).lift(index.toInt))
      .exists { case (address, _) =>
        GeneratingBalanceProvider
          .isGeneratingBalanceValid(blockchain, newBlockHeight.prev, blockTime, blockchain.generatingBalance(address, Some(reference)))
      }

  // The self-target round's endorsedId is a brand new candidate every key block (unlike the
  // parent-target round, which stays live across an entire liquid period's worth of microblock
  // retries) -- this is the ONLY point anything ever collects for this specific candidate, so unlike
  // MicroBlockMinerImpl (which gets many chances at the same target as microblocks keep arriving),
  // there is no second attempt if this one is too early. Other committee members' endorsements for
  // THIS candidate only start propagating once they've each independently processed the same
  // just-appended tip, so a single immediate check races real network delivery time. Confirmed live:
  // this node's own endorsement was recorded within ~5ms of voting starting, but the actual miner for
  // the NEXT block (a different node, possibly on a different continent) can seal that next block
  // before the other two members' broadcasts finish propagating to it, permanently losing the chance
  // to embed a real quorum for this height. 1200ms matches the round-timeout already established
  // elsewhere in this codebase for the same Frankfurt<->main-VPS link (p99 round latency ~1000ms +
  // 20% margin); polling short-circuits as soon as something arrives, so this only ever adds latency
  // on the (safe, matches pre-fix behavior) fallback path where nothing arrives in time.
  private def selfVotingCommitteeMatches(blockchain: Blockchain, tipHeight: Height, newBlockHeight: Height): Boolean =
    (blockchain.generationPeriodOf(tipHeight), blockchain.generationPeriodOf(newBlockHeight)) match {
      case (Some(tipPeriod), Some(blockPeriod)) =>
        tipPeriod == blockPeriod || blockchain.committedGenerators(tipPeriod) == blockchain.committedGenerators(blockPeriod)
      case _ => true // no generation periods (finality not active): nothing to resolve indexes against
    }

  private def tryCollectSelfWithGrace(endorsedId: BlockId, forger: Address): Option[FinalizationVoting] = {
    // Fast path: a disabled endorser (tests, the importer, the block generator) never collects
    // anything, so the grace poll below would burn the full 1200ms window on EVERY key-block forge
    // waiting for a guaranteed-None result -- pathologically slowing any miner-heavy suite. Production
    // always wires BlockEndorser.InMemory (enabled == true), so this skip changes no real forging or
    // finality behavior; it only removes dead waiting where nothing can ever arrive.
    if (!blockEndorser.enabled) return None

    // Widening this window does NOT fix the live testnet gap -- confirmed by testing 1200ms and
    // 8000ms side by side, both consistently return None (attempts maxed out, zero non-miner votes
    // collected). Root cause (confirmed via live debug logs, see project_finality_stall_recurrence
    // memory): the self-round's candidate is reset on EVERY microblock append (voteSelf() targets
    // the just-appended block's own id, which changes every microblock), so by the time a key block
    // is actually forged the live candidate has usually existed for well under a second -- nowhere
    // near enough for a real cross-datacenter 2-of-3 BLS vote round-trip, no matter how long we then
    // wait. Fixing this properly requires decoupling self-round vote accumulation from per-microblock
    // resets (e.g. retroactive credit for a superseded candidate), which is a real design change, not
    // a timing tweak -- scoped out as follow-up work. Kept at 1200ms (the node-it-verified bound,
    // where the local low-latency test network converges within it) rather than the wider diagnostic
    // value, since a longer wait has no live benefit and only delays block production for nothing.
    val deadline       = System.currentTimeMillis() + 1200
    val pollIntervalMs = 100
    var attempts       = 1
    var result         = blockEndorser.tryCollectSelf(endorsedId, forger)
    while (result.isEmpty && System.currentTimeMillis() < deadline) {
      Thread.sleep(pollIntervalMs)
      attempts += 1
      result = blockEndorser.tryCollectSelf(endorsedId, forger)
    }
    log.debug(s"tryCollectSelfWithGrace($endorsedId): attempts=$attempts result=$result")
    result
  }

  // T5 rev.2 (docs/superpowers/specs/2026-09-01-hotstuff-equivocation-evidence-design.md §5):
  // production-side slashingEnabled gate. Folds pending HotStuff equivocation proofs detected by
  // this replica's coordinator into the key block's FinalizationVoting, so they get union'd into
  // committedGenerators/conflictGenerators on append (validation/union elsewhere are unconditional).
  private def withHotStuffConflicts(voting: Option[FinalizationVoting]): Option[FinalizationVoting] = {
    val forgeHeight = Height(blockchainUpdater.height + 1)
    blockchainUpdater.generationPeriodOf(forgeHeight) match {
      case None         => voting // pre-activation: no periods, no committee, nothing to fold
      case Some(period) =>
        Miner.foldHotStuffConflicts(
          settings.hotStuffSettings.slashingEnabled,
          hotStuffEquivocations(),
          voting,
          period.index,
          idx => blockchainUpdater.conflictGenerators(period).upTo(forgeHeight).contains(GeneratorIndex(idx)),
          () => Miner.clampFinalizedHeight(blockchainUpdater.finalizedHeight.getOrElse(GenesisBlockHeight), blockchainUpdater.height),
          proof =>
            Option
              .when(proof.committeeEpoch < period.index)(proof)
              .flatMap(HotStuffCrossPeriod.resolve(blockchainUpdater, period, forgeHeight, _).toOption)
              .map(_.index.toInt)
        )
    }
  }

  private def checkQuorumAvailable(): Either[String, Int] =
    Right(allChannels.size())
      .ensureOr(chanCount => s"Quorum not available ($chanCount/${minerSettings.quorum}), not forging block.")(_ >= minerSettings.quorum)

  private def blockFeatures(blockchain: Blockchain, version: Byte): Seq[Short] =
    if (version <= PlainBlockVersion) Nil
    else {
      val exclude = blockchain.approvedFeatures.keySet ++ settings.blockchainSettings.functionalitySettings.preActivatedFeatures.keySet

      settings.featuresSettings.supported
        .filterNot(exclude)
        .filter(BlockchainFeatures.implemented)
        .sorted
    }

  private def blockRewardVote(version: Byte): Long =
    if (version < RewardBlockVersion) -1L
    else settings.rewardsSettings.desired.getOrElse(-1L)

  def nextBlockGenerationTime(blockchain: Blockchain, block: SignedBlockHeader, account: KeyPair): Either[String, Long] = {
    val balance = blockchain.generatingBalance(account.toAddress, Some(block.id()))

    if (GeneratingBalanceProvider.isMiningAllowed(blockchain, Height(blockchain.height), balance)) {
      val blockDelayE = pos.copy(blockchain = blockchain).getValidBlockDelay(blockchain.height, account, block.header.baseTarget, balance)
      for {
        delay <- blockDelayE.leftMap(_.toString)
        expectedTS = delay + block.header.timestamp
        _ <- Either.raiseUnless(0 < expectedTS && expectedTS < Long.MaxValue) {
          s"Invalid next block generation time: $expectedTS"
        }
      } yield expectedTS
    } else Left(s"Balance $balance of ${account.toAddress} is lower than required for generation")
  }

  private def nextBlockGenOffsetWithConditions(account: KeyPair, blockchain: Blockchain): Either[String, FiniteDuration] = {
    val height      = blockchain.height
    val lastBlock   = blockchain.lastBlockHeader.get
    val prevBlockTs = lastBlock.header.timestamp
    for {
      _           <- checkAge(height, prevBlockTs)
      _           <- isAllowedForMiningByAccountScript(account.toAddress, blockchain)
      nextBlockTs <- nextBlockGenerationTime(blockchain, lastBlock, account)
      minNextBlockTs  = if (height == 1) 0L else prevBlockTs + minerSettings.minimalBlockGenerationOffset.toMillis
      adjustedBlockTs = nextBlockTs.max(minNextBlockTs)
      offset          = 0L.max(adjustedBlockTs - timeService.correctedTime()).millis
    } yield offset
  }

  private[mining] def generateBlockTask(account: KeyPair, maybeBlockchain: Option[Blockchain]): Task[Unit] = {
    (for {
      offset <- nextBlockGenOffsetWithConditions(account, maybeBlockchain.getOrElse(blockchainUpdater))
      quorumAvailable = checkQuorumAvailable().isRight
    } yield {
      if (quorumAvailable) offset
      else offset.max(settings.minerSettings.noQuorumMiningDelay)
    }) match {
      case Right(offset) =>
        log.debug(
          f"Next attempt for acc=${account.toAddress} in ${offset.toUnit(SECONDS)}%.3f seconds (${LocalTime.now().plusNanos(offset.toNanos)})"
        )

        val waitBlockAppendedTask = maybeBlockchain match {
          case Some(value) =>
            def waitUntilBlockAppended(block: BlockId): Task[Unit] =
              if (blockchainUpdater.contains(block)) Task.unit
              else Task.defer(waitUntilBlockAppended(block)).delayExecution(1 seconds)

            waitUntilBlockAppended(value.lastBlockId.get)

          case None => Task.unit
        }

        def appendTask(
            block: Block,
            totalConstraint: MiningConstraint
        ) = // NOTE: Could accept blockAppender to reduce parameter count — current pattern works correctly
          // Only the append call itself is uncancelable: BlockAppender mutates the blockchain state, so
          // letting a cancellation land mid-append risks a torn write. The dispatch on its result (below)
          // must stay cancelable -- it now includes indefinitely-recursing delayed retries (the Left(err)
          // and Right(Ignored) branches), and those retries are exactly what a fresh scheduleMining() call
          // needs to be able to cancel via scheduledAttempts when a new block/state-change event supersedes
          // this attempt. Wrapping the whole flatMap in .uncancelable (as before) would mask cancellation
          // for the entire recursive retry chain -- including every subsequent re-entry into appendTask --
          // letting a stale retry chain race a fresh one started by scheduleMining() for the same account.
          BlockAppender(blockchainUpdater, timeService, utx, pos, blockEndorser, appenderScheduler)(block, None).uncancelable.flatMap {
            case Left(BlockFromFuture(_, _)) => // Time was corrected, retry
              generateBlockTask(account, None)

            case Left(err) =>
              // A forge/append failure here (e.g. a transient InvalidStateHash mismatch) must NOT be
              // allowed to reach onErrorHandle in scheduleMining: that combinator only logs and then
              // completes the task, and nothing else ever re-triggers scheduleMining except a block
              // append or state-change event elsewhere -- if THIS node is the one supposed to be
              // forging and no such event ever arrives, the miner would go silent forever (the
              // 2026-09-01 stall). Retrying here -- on the same already-scheduled task, after a
              // delay -- keeps the miner alive without touching scheduledAttempts/onErrorHandle at
              // all. noQuorumMiningDelay is reused rather than adding a new setting: it's already the
              // established "something transient is wrong, don't hammer immediately" backoff in this
              // same method (see the quorum branch above), and an unconditional retry with no delay
              // risks a tight loop if nextBlockGenOffsetWithConditions again returns offset=0.
              log.warn(s"Error appending block forged by ${account.toAddress}: $err, retrying in ${settings.minerSettings.noQuorumMiningDelay}")
              Task.defer(generateBlockTask(account, None)).delayExecution(settings.minerSettings.noQuorumMiningDelay)

            case Right(Applied(score = score)) =>
              log.debug(s"Forged and applied $block with cumulative score $score")
              BlockStats.mined(block, blockchainUpdater.height)
              if (blockchainUpdater.isLastBlockId(block.id())) {
                allChannels.broadcast(BlockForged(block))
                if (ngEnabled && !totalConstraint.isFull) startMicroBlockMining(account, block, totalConstraint)
              }
              Task.unit

            case Right(Ignored) =>
              // Same reasoning as the Left(err) branch above: don't let this reach onErrorHandle and
              // die silently. This case is expected to be rare ("should not happen"), but if it does,
              // the miner must keep trying rather than going permanently silent.
              log.warn(
                s"Newly created block $block by ${account.toAddress} has already been appended, should not happen; retrying in ${settings.minerSettings.noQuorumMiningDelay}"
              )
              Task.defer(generateBlockTask(account, None)).delayExecution(settings.minerSettings.noQuorumMiningDelay)
          }

        for {
          elapsed <- waitBlockAppendedTask.timed.map(_._1)
          newOffset = (offset - elapsed).max(Duration.Zero)

          _      <- Task.sleep(newOffset)
          result <- Task(forgeBlock(account)).executeOn(minerScheduler)

          _ <- result match {
            case ForgeAttemptResult.Success(block, restConstraint) =>
              appendTask(block, restConstraint)

            case ForgeAttemptResult.TemporaryFailure(err) =>
              log.debug(s"No block generated because $err, retrying")
              generateBlockTask(account, None)

            case ForgeAttemptResult.PermanentFailure(err) =>
              log.debug(s"No block generated because $err, stopping")
              Task.unit
          }
        } yield ()

      case Left(err) =>
        log.debug(s"Not scheduling block mining because $err")
        debugStateRef = MinerDebugInfo.Error(err)
        Task.unit
    }
  }

  private def startMicroBlockMining(
      account: KeyPair,
      lastBlock: Block,
      restTotalConstraint: MiningConstraint
  ): Unit = {
    Miner.microMiningStarted.increment()
    microBlockAttempt := microBlockMiner
      .generateMicroBlockSequence(account, lastBlock, restTotalConstraint, 0)
      .runAsyncLogErr(using minerScheduler)
    log.trace(s"MicroBlock mining scheduled for acc=${account.toAddress}")
  }

  // noinspection TypeAnnotation,ScalaStyle
  private object metrics {
    val blockBuildTimeStats = Kamon.timer("miner.pack-and-forge-block-time").withoutTags()
  }
}

object Miner {

  /** The key block's state hash, or an error that stops this forge attempt. A failed initial
    * snapshot used to become `stateHash = None` silently, surfacing only later as InvalidStateHash on
    * append with no trace of the cause.
    */
  private[mining] def keyBlockStateHash(
      prevStateHash: Option[ByteStr],
      initialSnapshot: => Either[com.decentralchain.lang.ValidationError, StateSnapshot],
      miner: Address,
      reference: ByteStr
  ): Either[String, Option[ByteStr]] =
    prevStateHash match {
      case None           => Right(None)
      case Some(prevHash) =>
        initialSnapshot
          .leftMap(e => s"Not forging on $reference for $miner: the key block's initial snapshot failed: $e")
          .map { s =>
            Some(if (s == StateSnapshot.empty) prevHash else TxStateSnapshotHashBuilder.createHashFromSnapshot(s, None).createHash(prevHash))
          }
    }

  private[mining] val blockMiningStarted = Kamon.counter("block-mining-started").withoutTags()
  private[mining] val microMiningStarted = Kamon.counter("micro-mining-started").withoutTags()

  val MaxTransactionsPerMicroblock: Int = 500

  /** How often a still-pending self-commit is re-broadcast (see `MinerImpl.followUpPendingSelfCommit`). */
  val SelfCommitRebroadcastInterval: FiniteDuration = 1.minute

  val StrictDisabledMiner: Miner & MinerDebugInfo = new Miner with MinerDebugInfo {
    override def scheduleMining(baseBlockchain: Option[Blockchain], cancelMicroBlockMining: Boolean): Unit = {}
    override def getNextBlockGenerationOffset(account: KeyPair): Either[String, FiniteDuration]            = Left("Disabled")
    override val state: MinerDebugInfo.State                                                               = MinerDebugInfo.Disabled
  }

  def forwardTo(underlying: => Miner): Miner = { (baseBlockchain: Option[Blockchain], cancelMicroBlockMining: Boolean) =>
    underlying.scheduleMining(baseBlockchain, cancelMicroBlockMining)
  }

  def isAllowedForMiningByAccountScript(address: Address, blockchain: Blockchain): Either[String, Unit] =
    Either.cond(
      blockchain.isFeatureActivated(BlockchainFeatures.RideV6) || !blockchain.hasAccountScript(address),
      (),
      s"Account($address) is scripted and not allowed to forge blocks"
    )

  /** Block validation refuses a conflicting endorsement from a generator without the generating balance, so a block
    * must not carry one. Returns None when nothing is left to vote on.
    */
  private[mining] def withoutUnderfundedConflicts(
      voting: Option[FinalizationVoting],
      hasGeneratingBalance: GeneratorIndex => Boolean
  ): Option[FinalizationVoting] =
    voting.map(v => v.copy(conflict = v.conflict.filter(c => hasGeneratingBalance(c.endorserIndex)))).filter(_.nonEmpty)

  /** T5 rev.2: fold pending verified equivocation proofs into the key block's FinalizationVoting.
    * PRODUCTION-side gate only (spec §5): validation/union on receipt are unconditional elsewhere.
    * Filters: epoch must equal the forge height's generation-period index, or `previousPeriodIndex` must place the
    * previous-period offender in the current committee (validation would reject anything else -- rule 3), voter not
    * already excluded on-chain (validation rule 5), dedup by voter. All voter checks use current-committee positions.
    * `fallbackFinalizedHeight` is evaluated only when synthesizing an FV from nothing.
    */
  private[mining] def foldHotStuffConflicts(
      slashingEnabled: Boolean,
      pending: Seq[HotStuffEquivocationProof],
      voting: Option[FinalizationVoting],
      forgeHeightPeriodIndex: Int,
      alreadyExcluded: Int => Boolean,
      fallbackFinalizedHeight: () => Height,
      previousPeriodIndex: HotStuffEquivocationProof => Option[Int] = _ => None
  ): Option[FinalizationVoting] = {
    // No voterIndex-vs-committee-size bounds filter here (appender/package.scala:376-378, rule 4):
    // unnecessary today because the coordinator that ultimately appends this block re-validates
    // every folded proof against that same period's committee anyway, and committees never shrink
    // within a period (Caches.committedGenerators only grows a period's generator set), so a
    // voterIndex in-bounds now stays in-bounds through append.
    val usable =
      if (!slashingEnabled) Seq.empty
      else
        pending
          .flatMap { p =>
            val index = if (p.committeeEpoch == forgeHeightPeriodIndex) Some(p.voterIndex) else previousPeriodIndex(p)
            index.filterNot(alreadyExcluded).map(p -> _)
          }
          .distinctBy(_._2)
    if (usable.isEmpty) voting
    else
      voting match {
        case Some(fv) =>
          // Validation rejects any hotstuffConflicts proof whose voterIndex already carries a T0
          // conflicting endorsement in the SAME voting (appender/package.scala:382-384, rule 6) --
          // fv.conflict is populated by the endorsement-collection path this fold runs after, so a
          // proof for a voter already present there must be dropped here too, or the composed block
          // fails that same validator rule on this node's own append.
          val conflictingVoters = fv.conflict.map(_.endorserIndex.toInt).toSet
          // Validation also rejects a proof for a voter that is a VALID endorser in the same voting
          // (from finality-hardening-height). Dropping it here unconditionally is always valid.
          val validVoters = fv.valid.map(_.toInt).toSet
          val stillUsable = usable
            .filterNot { case (_, index) => conflictingVoters.contains(index) || validVoters.contains(index) }
            .map(_._1)
          if (stillUsable.isEmpty) voting
          else Some(fv.copy(hotstuffConflicts = (fv.hotstuffConflicts ++ stillUsable).distinct))
        case None => Some(FinalizationVoting(Seq.empty, fallbackFinalizedHeight(), None, Seq.empty, usable.map(_._1)))
      }
  }

  /** Validation requires `fv.finalizedHeight.toInt < blockchain.height` (appender/package.scala:401,
    * evaluated while the chain tip is still at the parent height H that the miner read at forge
    * time) -- i.e. the synthesized value must land in `[GenesisBlockHeight, H-1]`. The raw
    * `blockchainUpdater.finalizedHeight` fallback can equal H itself once `hotstuff.authoritative`
    * has raised the finalized floor to the tip, which would forge a block this node's own appender
    * then rejects. Extracted as a small pure function (private[mining] for direct unit coverage)
    * rather than folded inline, since the pure `foldHotStuffConflicts` fold must stay agnostic to
    * "current chain height" and just pass through whatever fallback it's given.
    */
  private[mining] def clampFinalizedHeight(rawFallback: Height, currentHeight: Int): Height =
    Height(rawFallback.toInt.min(currentHeight - 1).max(GenesisBlockHeight.toInt))

  /** Decision for the in-process self-commit-to-generation replacement of the external
    * auto-commit-generators/commit-generators-hotstuff GH Actions crons (see
    * docs/superpowers/plans/2026-09-12-inprocess-self-commit-generation.md). Kept as a pure,
    * directly-testable predicate rather than inlined into `forgeBlock`'s already-dense stopReasons
    * chain, matching this file's existing convention for `foldHotStuffConflicts`/`clampFinalizedHeight`.
    */
  private[mining] def shouldSelfCommit(enabled: Boolean, alreadyCommitted: Boolean): Boolean =
    enabled && !alreadyCommitted
}
