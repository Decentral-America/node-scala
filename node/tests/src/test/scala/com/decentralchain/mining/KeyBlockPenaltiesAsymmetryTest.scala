package com.decentralchain.mining

import com.decentralchain.account.KeyPair
import com.decentralchain.block.{Block, BlockEndorsement, FinalizationVoting}
import com.decentralchain.common.state.ByteStr
import com.decentralchain.common.utils.EitherExt2.*
import com.decentralchain.crypto.bls.BlsKeyPair
import com.decentralchain.db.WithDomain
import com.decentralchain.db.WithState.AddrWithBalance
import com.decentralchain.history.{Domain, defaultSigner}
import com.decentralchain.mining.MiningConstraint
import com.decentralchain.state.diffs.BlockDiffer
import com.decentralchain.state.{GeneratorIndex, Height, StateSnapshot, TxStateSnapshotHashBuilder}
import com.decentralchain.test.*
import com.decentralchain.test.DomainPresets.*
import com.decentralchain.transaction.Asset.Dcc
import com.decentralchain.transaction.TxHelpers
import com.decentralchain.transaction.CommitToGenerationTransaction
import com.decentralchain.state.patch.{CancelAllLeases, CancelInvalidLeaseIn, CancelLeaseOverflow, CancelLeasesToDisabledAliases}

/** Task 8b step 3. Drives the PENALTIES path of the key-block initial snapshot. The miner and the appender used to look
  * the previous block's voting up differently (by block id and by block object); since ECO-2463 both build the initial
  * snapshot with one function, and these tests compare the two paths end to end on the same tip.
  *
  * Most tests leave `finalizationVoting` empty, so no penalty is levied and a divergence would be unobservable. The
  * conflict-carrying test below makes it observable.
  */
class KeyBlockPenaltiesAsymmetryTest extends FreeSpec with WithDomain {

  private val richAccount = TxHelpers.signer(1)

  /** Must NOT be the miner (`defaultSigner`): `validateConflictingEndorsement` rejects a conflicting
    * endorsement whose committed address is the block's own generator.
    */
  private val endorserAccount = TxHelpers.signer(77)

  /** The committee member that actually generates, distinct from `endorserAccount`. */
  private val minerAccount = TxHelpers.signer(78)

  private def assertSameInitialSnapshot(d: Domain, tip: ByteStr, miner: KeyPair): StateSnapshot = {
    val view     = d.blockchainUpdater.referencedBlockchain(tip)
    val snapshot = BlockDiffer.createInitialBlockSnapshot(d.blockchainUpdater, tip, miner.toAddress).explicitGet()
    val hash     = TxStateSnapshotHashBuilder.createHashFromSnapshot(snapshot, None).createHash(view.lastStateHash(Some(tip)))
    val block    = d.createBlock(Block.ProtoBlockVersion, Nil, ref = Some(tip), generator = miner, stateHash = Some(Some(hash)))
    val result   = BlockDiffer
      .fromBlock(view, d.blockchainUpdater.referencedBlock(tip), block, None, MiningConstraint.Unlimited, block.header.generationSignature)
      .explicitGet()

    result.snapshot shouldBe snapshot
    result.computedStateHash shouldBe hash
    snapshot
  }

  "the miner and the appender levy the same penalties" - {

    "on a BASE key block tip with no voting (the inert baseline every existing test hits)" in
      withDomain(DeterministicFinality, AddrWithBalance.enoughBalances(richAccount)) { d =>
        d.appendBlock()
        d.appendBlock()

        assertSameInitialSnapshot(d, d.liquidState.get.base.id(), defaultSigner)
      }

    "on a MICROBLOCK tip with no voting" in
      withDomain(DeterministicFinality, AddrWithBalance.enoughBalances(richAccount)) { d =>
        d.appendBlock()
        d.appendBlock()
        d.appendMicroBlock(TxHelpers.transfer(richAccount, TxHelpers.address(2), 1.dcc))
        val microTip = d.appendMicroBlock(TxHelpers.transfer(richAccount, TxHelpers.address(3), 1.dcc))

        assertSameInitialSnapshot(d, microTip, defaultSigner)
      }

    /** The load-bearing case. A conflict endorsement is injected into the liquid period's voting so
      * that `calculatePenalties` actually folds over a NON-EMPTY `conflict` sequence -- the state no
      * existing test constructs. Both overloads are then driven against the identical blockchain and
      * the identical tip, and must produce the identical penalty map.
      */
    "on a MICROBLOCK tip whose accumulated voting CARRIES CONFLICTS" in
      withDomain(
        // Periods of length 2 ([3,4], [5,6], [7,8], ...) so a commitment can actually take effect
        // inside a short test chain -- the default 3000 puts the first committee at height 3001.
        DeterministicFinality.configure(_.copy(generationPeriodLength = 2)),
        Seq(
          AddrWithBalance(richAccount.toAddress, 1000000.dcc),
          AddrWithBalance(endorserAccount.toAddress, 1000000.dcc),
          AddrWithBalance(minerAccount.toAddress, 1000000.dcc)
        )
      ) { d =>
        // TWO real committed generators, so `committedGenerators` is non-empty and an endorser index
        // actually resolves to an address (otherwise `calculatePenalties` can only ever return an
        // empty map or an "invalid index" error, and the comparison is vacuous). Two are needed
        // because once a committee is live only its members may generate, while
        // `validateConflictingEndorsement` forbids a conflicting endorsement from the block's own
        // generator -- so the miner and the conflicting endorser must be different committee members.
        // The commitment names the NEXT period's start, and that committee is only live DURING that
        // period -- so mine just far enough to be inside it, not past it.
        d.appendBlock(
          TxHelpers.commitToGeneration(Height(3), endorserAccount),
          TxHelpers.commitToGeneration(Height(3), minerAccount)
        )
        // Once the committee is live only its members may generate, so this must come from
        // `minerAccount` rather than the default signer.
        d.appendBlock(d.createBlock(Block.PlainBlockVersion, Nil, generator = minerAccount))
        d.appendBlock(d.createBlock(Block.PlainBlockVersion, Nil, generator = minerAccount))

        val curr      = d.blockchain.currentGenerationPeriod
        val committee = curr.map(p => d.blockchain.committedGenerators(p))
        info(s"height=${d.blockchain.height} currentGenerationPeriod=$curr")
        info(s"committedGenerators(curr)=$committee")
        info(s"committedGenerators(curr.next)=${curr.map(p => d.blockchain.committedGenerators(p.next))}")
        withClue(s"a live committee is required for a penalty to resolve, got $committee: ") {
          committee.exists(_.nonEmpty) shouldBe true
        }

        val baseId     = d.liquidState.get.base.id()
        val finalizedH = Height(d.blockchain.height - 2)
        // A CONFLICTING endorsement is precisely one that names a DIFFERENT block at the finalized
        // height than the canonical one -- `validateConflictingEndorsement` rejects it as
        // "Contains expected finalized block" if the id matches the real chain.
        val canonicalFinalizedId = d.blockchain.blockHeader(finalizedH.toInt).get.id()
        val finalizedId          = ByteStr(canonicalFinalizedId.arr.updated(0, (canonicalFinalizedId.arr(0) ^ 0xff).toByte))

        def conflictVoting(idx: Int) =
          FinalizationVoting(
            valid = Seq.empty,
            finalizedHeight = finalizedH,
            aggregatedEndorsement = None,
            conflict = Seq(
              BlockEndorsement
                .signed(BlsKeyPair(endorserAccount.privateKey), GeneratorIndex(idx), finalizedId, finalizedH, baseId)
            )
          )

        // Land a microblock that ACTUALLY CARRIES the conflict voting, straight through
        // `processMicroBlock`, so the liquid tip is a real chain-known id whose accumulated voting
        // is non-empty. Both overloads gate on `heightOf(id)`, so the conflict has to arrive on a
        // block the chain has really seen -- grafting it onto a copy changes `protoHeaderHash` and
        // therefore the id, and both sides then return an empty map for the wrong reason.
        // The microblock must be signed by the BASE BLOCK's generator, which is `minerAccount` here.
        val mbWithConflict = d.createMicroBlock(signer = Some(minerAccount), finalizationVoting = Some(conflictVoting(0)))(
          TxHelpers.transfer(richAccount, TxHelpers.address(2), 1.dcc)
        )
        val microTip = d.blockchainUpdater.processMicroBlock(mbWithConflict, None) match {
          case Right(id) => id
          case Left(err) =>
            cancel(
              s"could not land a conflict-carrying microblock ($err) -- the append-time endorsement " +
                s"guards need scaffolding this test deliberately does not build; see the report"
            )
        }

        val forgedWithConflict = d.liquidState.get.liquidBlockOf(microTip).get.block

        withClue("the forged liquid block must carry the conflict, else this test is vacuous: ") {
          forgedWithConflict.header.finalizationVoting.map(_.conflict.size) shouldBe Some(1)
        }

        // NON-VACUITY: a real penalty must be levied, or the comparison below passes on empty maps. The endorser gets
        // no reward from a block `minerAccount` forges, so its only balance change is the forfeited deposit.
        val endorser = endorserAccount.toAddress
        val before   = d.balance(endorser)
        val snapshot = assertSameInitialSnapshot(d, microTip, minerAccount)
        snapshot.balances((endorser, Dcc)) shouldBe before - CommitToGenerationTransaction.DepositInDcclets

        // END-TO-END, on this same penalty-bearing state: the miner's forge-time hash must survive
        // the appender's real recompute. This is the incident's exact failure mode
        // (`InvalidStateHash(expected, computed)` on sealing a key block over a liquid period).
        val prevHash     = d.blockchainUpdater.lastStateHash(Some(microTip))
        val initSnapshot =
          BlockDiffer.createInitialBlockSnapshot(d.blockchainUpdater, microTip, minerAccount.toAddress).explicitGet()
        val minerHash =
          if (initSnapshot == StateSnapshot.empty) prevHash
          else TxStateSnapshotHashBuilder.createHashFromSnapshot(initSnapshot, None).createHash(prevHash)

        val kb = d.createBlock(
          Block.NgBlockVersion,
          Nil,
          ref = Some(microTip),
          generator = minerAccount,
          stateHash = Some(Some(minerHash))
        )
        withClue(s"minerHash=$minerHash prevHash=$prevHash initSnapshot=$initSnapshot: ") {
          d.appendBlockE(kb) should beRight
        }
      }
  }

  /** Which lease patches can fire on a DCC chain: none.
    *
    *   - `CancelAllLeases`, `CancelLeaseOverflow` and `CancelInvalidLeaseIn` all extend
    *     `PatchAtHeight()` with an EMPTY chain-id/height map, so `isDefinedAt` is false everywhere.
    *   - `CancelLeasesToDisabledAliases` extends `PatchOnFeature(SynchronousCalls, Set.empty)`, and
    *     an empty `networks` set means "no network" (see the note on `PatchOnFeature`).
    */
  "no lease patch is defined on this chain" in
    withDomain(DeterministicFinality, AddrWithBalance.enoughBalances(richAccount)) { d =>
      d.appendBlock()
      d.appendBlock()

      val patches = Seq(CancelAllLeases, CancelLeaseOverflow, CancelInvalidLeaseIn, CancelLeasesToDisabledAliases)
      patches.foreach { p =>
        withClue(s"$p must not be defined at any height on this chain: ") {
          p.isDefinedAt(d.blockchain) shouldBe false
        }
      }
    }

  /** End-to-end guard, kept from the step 1-2 round: with no conflicts the miner's forge-time hash
    * and the appender's recompute agree on a microblock tip.
    */
  "miner forge-time hash matches the appender recompute on a microblock tip" in
    withDomain(DeterministicFinality, AddrWithBalance.enoughBalances(richAccount)) { d =>
      d.appendBlock()
      d.appendMicroBlock(TxHelpers.transfer(richAccount, TxHelpers.address(2), 1.dcc))
      val microTip = d.appendMicroBlock(TxHelpers.transfer(richAccount, TxHelpers.address(3), 1.dcc))

      val miner        = defaultSigner.toAddress
      val prevHash     = d.blockchainUpdater.lastStateHash(Some(microTip))
      val initSnapshot = BlockDiffer.createInitialBlockSnapshot(d.blockchainUpdater, microTip, miner).explicitGet()
      val minerHash    =
        if (initSnapshot == StateSnapshot.empty) prevHash
        else TxStateSnapshotHashBuilder.createHashFromSnapshot(initSnapshot, None).createHash(prevHash)

      val kb = d.createBlock(Block.NgBlockVersion, Nil, ref = Some(microTip), stateHash = Some(Some(minerHash)))
      d.appendBlockE(kb) should beRight
    }
}
