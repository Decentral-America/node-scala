package com.decentralchain.finalization.conflict

import com.decentralchain.TestValues
import com.decentralchain.account.KeyPair
import com.decentralchain.block.Block
import com.decentralchain.common.state.ByteStr
import com.decentralchain.consensus.hotstuff.{HotStuffEquivocationProof, HotStuffQuorum}
import com.decentralchain.crypto.bls.BlsKeyPair
import com.decentralchain.db.WithState.AddrWithBalance
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.finalization.BaseFinalizationSpec
import com.decentralchain.history.Domain
import com.decentralchain.network.HotStuffVote
import com.decentralchain.state.diffs.ENOUGH_AMT
import com.decentralchain.state.{GeneratorIndex, Height, HotStuffCrossPeriod, Portfolio}
import com.decentralchain.test.DomainPresets
import com.decentralchain.test.DomainPresets.DCCSettingsOps
import com.decentralchain.transaction.CommitToGenerationTransaction.DepositInDcclets
import com.decentralchain.transaction.TxHelpers
import io.decentralchain.protobuf.block.HotStuffPhase

/** AUD-106: a double vote cast near the end of a generation period must still be punishable in the next one.
  *
  * Periods are 4 blocks long here (window 2): period 1 is heights 5..8, period 2 is heights 9..12. The offender is at
  * position 2 of period 1's committee and at position 0 of period 2's, so a wrong translation punishes someone else.
  */
class HotStuffCrossPeriodEvidenceSuite extends BaseFinalizationSpec {
  private val miner    = TxHelpers.signer(0)
  private val other    = TxHelpers.signer(1)
  private val offender = TxHelpers.signer(2)
  private val fourth   = TxHelpers.signer(3)

  private val period1Committee = Seq(miner, other, offender, fourth)
  private val period2Committee = Seq(offender, miner, other, fourth)

  private def settings(activation: Int) =
    DomainPresets.DeterministicFinality
      .addFeatures(BlockchainFeatures.SmallerMinimalGeneratingBalance)
      .configure(
        _.copy(generationPeriodLength = 4, lightNodeBlockFieldsAbsenceInterval = 0, hotStuffCrossPeriodEvidenceHeight = activation)
      )

  private def proof(epoch: Int, voterIndex: Int): HotStuffEquivocationProof = {
    def vote(b: Byte) = {
      val phase   = HotStuffPhase.HOTSTUFF_PHASE_PREPARE
      val blockId = ByteStr(Array.fill(32)(b))
      val sig     = BlsKeyPair(offender.privateKey).sign(HotStuffQuorum.voteMessage(5, phase, blockId, 8, epoch), HotStuffQuorum.VoteDst)
      HotStuffVote(5, phase, blockId, Height(8), voterIndex, ByteStr(sig.arr), epoch)
    }
    HotStuffEquivocationProof(vote(1), vote(2))
  }

  private val previousPeriodProof = proof(epoch = 1, voterIndex = 2)

  private def append(d: Domain, proofs: Seq[HotStuffEquivocationProof] = Nil, committing: Seq[KeyPair] = Nil, start: Int = 0) = {
    val txs    = committing.map(x => TxHelpers.commitToGeneration(generationPeriodStart = Height(start), x))
    val voting = Option.when(proofs.nonEmpty)(mkFinalizationVoting().copy(hotstuffConflicts = proofs))
    d.appender.appendBlockWithoutFallback(
      d.createBlock(version = Block.ProtoBlockVersion, txs = txs, generator = miner, strictTime = true, finalizationVoting = voting)
    )
  }

  /** Builds the chain up to and including height `height`, with both committees committed. */
  private def chain(activation: Int, height: Int, second: Seq[KeyPair] = period2Committee)(test: Domain => Unit): Unit =
    withDomain(settings(activation), AddrWithBalance.enoughBalances(period1Committee*)) { d =>
      append(d, committing = period1Committee, start = 5) should beRight
      (3 to height).foreach { h =>
        if (h == 6) append(d, committing = second, start = 9) should beRight
        else append(d) should beRight
      }
      d.blockchain.height shouldBe height
      test(d)
    }

  private def rejectionOf(r: Either[?, ?]): String = r.left.toOption.value.toString

  private val wrongEpoch = "epoch 1 does not match block generation period 2"

  "the window is half of a short period and at most 100 blocks" in {
    Seq(1, 2, 4, 100, 1000, 10000).map(HotStuffCrossPeriod.windowLength) shouldBe Seq(1, 1, 2, 50, 100, 100)
  }

  "a previous-period proof inside the window forfeits the current deposit of the generator that double-voted" in
    chain(activation = 9, height = 8) { d =>
      append(d, proofs = Seq(previousPeriodProof)) should beRight
      append(d) should beRight

      val period2 = d.blockchain.generationPeriodOf(Height(9)).value
      d.blockchain.conflictGenerators(period2).all shouldBe Set(GeneratorIndex(0))
      d.blockchain.dccPortfolio(offender.toAddress) shouldBe
        Portfolio(balance = ENOUGH_AMT - 2 * TestValues.commitToGenerationFee - DepositInDcclets)
      d.blockchain.dccPortfolio(other.toAddress).generationDeposit shouldBe DepositInDcclets

      // Persisted, not only liquid.
      append(d) should beRight
      d.blockchain.conflictGenerators(period2).all shouldBe Set(GeneratorIndex(0))
    }

  "the last height of the window still accepts it" in chain(activation = 0, height = 9) { d =>
    append(d, proofs = Seq(previousPeriodProof)) should beRight
  }

  "the first height after the window rejects it" in chain(activation = 0, height = 10) { d =>
    rejectionOf(append(d, proofs = Seq(previousPeriodProof))) should include(wrongEpoch)
  }

  "below the activation height the block is rejected as before" in chain(activation = 10, height = 8) { d =>
    rejectionOf(append(d, proofs = Seq(previousPeriodProof))) should include(wrongEpoch)
  }

  "with no activation height configured the block is rejected as before" in chain(activation = Int.MaxValue, height = 8) { d =>
    rejectionOf(append(d, proofs = Seq(previousPeriodProof))) should include(wrongEpoch)
  }

  "a proof from two periods back is rejected" in chain(activation = 0, height = 8) { d =>
    rejectionOf(append(d, proofs = Seq(proof(epoch = 0, voterIndex = 2)))) should include("epoch 0 does not match block generation period 2")
  }

  "an offender that did not commit to the current period cannot be named" in
    chain(activation = 0, height = 8, second = Seq(miner, other, fourth)) { d =>
      rejectionOf(append(d, proofs = Seq(previousPeriodProof))) should include("not committed to the current period")
    }

  "a voter already excluded in the previous period is not punished a second time" in chain(activation = 0, height = 6) { d =>
    append(d, proofs = Seq(previousPeriodProof)) should beRight
    append(d) should beRight
    rejectionOf(append(d, proofs = Seq(previousPeriodProof))) should include("already excluded as a conflict generator in the previous period")
  }

  "one block cannot punish the same generator through both periods' proofs" in chain(activation = 0, height = 8) { d =>
    rejectionOf(append(d, proofs = Seq(previousPeriodProof, proof(epoch = 2, voterIndex = 0)))) should include("Duplicate equivocation-proof")
  }

  "rolling back past the carrying block restores the deposit" in chain(activation = 0, height = 8) { d =>
    val beforeProof = d.lastBlockId
    append(d, proofs = Seq(previousPeriodProof)) should beRight
    append(d) should beRight
    d.rollbackTo(beforeProof)
    append(d) should beRight
    append(d) should beRight

    d.blockchain.conflictGenerators(d.blockchain.generationPeriodOf(Height(9)).value).all shouldBe empty
    d.blockchain.dccPortfolio(offender.toAddress).generationDeposit shouldBe DepositInDcclets
  }
}
