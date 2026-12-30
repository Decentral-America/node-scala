package com.decentralchain.finalization.conflict

import com.decentralchain.block.Block
import com.decentralchain.db.WithState.AddrWithBalance
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.finalization.BaseFinalizationSpec
import com.decentralchain.history.Domain
import com.decentralchain.state.diffs.ENOUGH_AMT
import com.decentralchain.state.{GeneratorIndex, Height}
import com.decentralchain.test.*
import com.decentralchain.test.DomainPresets.DCCSettingsOps
import com.decentralchain.transaction.TxHelpers
import org.scalatest.Assertion

/** A conflicting endorsement needs a generator with enough balance, unless the liquid block already carries it
  * (accepting it removed the generator from the set).
  */
class ConflictEndorserBalanceSuite extends BaseFinalizationSpec {
  private val validGenerator = TxHelpers.signer(0)
  private val generator1     = TxHelpers.signer(1)
  private val generator2     = TxHelpers.signer(2)
  private val recipient      = TxHelpers.address(1000)

  private val settings = DomainPresets.DeterministicFinality
    .addFeatures(BlockchainFeatures.SmallerMinimalGeneratingBalance)
    .configure(_.copy(generationPeriodLength = 2, lightNodeBlockFieldsAbsenceInterval = 0))

  private val underfunded = "has insufficient balance"

  "a generator without the generating balance" - {
    "can't be reported as conflicting by a key block" in withPeriodStarted(drain = true) { (d, endorsedId) =>
      val block = d.createBlock(
        version = Block.ProtoBlockVersion,
        txs = Nil,
        generator = validGenerator,
        strictTime = true,
        finalizationVoting = Some(mkFinalizationVoting().withConflict(generator1, GeneratorIndex(1), endorsedId))
      )
      d.appender.appendBlockWithoutFallback(block) should produce(underfunded)
    }

    "can't be reported as conflicting by a microblock" in withPeriodStarted(drain = true) { (d, endorsedId) =>
      appendKeyBlock(d)
      val micro = d.createMicroBlock(
        signer = Some(validGenerator),
        finalizationVoting = Some(mkFinalizationVoting().withConflict(generator1, GeneratorIndex(1), endorsedId))
      )(TxHelpers.transfer(validGenerator, recipient))

      d.appendMicroBlockE(micro) should produce(underfunded)
    }
  }

  "conflicting endorsements already in the liquid block stay accepted" in withPeriodStarted(drain = false) { (d, endorsedId) =>
    appendKeyBlock(d)
    def append(conflictOf: Option[(com.decentralchain.account.KeyPair, Int)]) = d.appendMicroBlock(
      d.createMicroBlock(
        signer = Some(validGenerator),
        finalizationVoting = conflictOf.map { (kp, i) => mkFinalizationVoting().withConflict(kp, GeneratorIndex(i), endorsedId) }
      )(TxHelpers.transfer(validGenerator, recipient))
    )

    append(Some(generator1 -> 1))
    append(None)
    append(Some(generator2 -> 2))

    val period = d.blockchain.currentGenerationPeriod.value
    d.blockchain.conflictGenerators(period).all shouldBe Set(GeneratorIndex(1), GeneratorIndex(2))
  }

  private def appendKeyBlock(d: Domain): Unit =
    d.appender.appendBlock(d.createBlock(version = Block.ProtoBlockVersion, txs = Nil, generator = validGenerator, strictTime = true))

  /** Block 2 commits the generators for the period starting at height 3, and may then leave the second one without funds. */
  private def withPeriodStarted(drain: Boolean)(f: (Domain, Block.BlockId) => Assertion): Assertion =
    withDomain(settings, AddrWithBalance.enoughBalances(validGenerator, generator1, generator2)) { d =>
      val commitments = Seq(validGenerator, generator1, generator2).map(TxHelpers.commitToGeneration(Height(3), _))
      val drainTxs    = if (drain) Seq(TxHelpers.transfer(generator1, recipient, ENOUGH_AMT - 500.dcc)) else Nil
      val block2      =
        d.createBlock(version = Block.ProtoBlockVersion, txs = commitments ++ drainTxs, generator = validGenerator, strictTime = true)
      d.appender.appendBlock(block2)
      f(d, block2.id())
    }
}
