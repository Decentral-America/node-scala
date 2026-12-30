package com.decentralchain.mining

import com.decentralchain.block.{BlockEndorsement, FinalizationVoting}
import com.decentralchain.crypto.bls.BlsKeyPair
import com.decentralchain.state.{GeneratorIndex, GenesisBlockHeight}
import com.decentralchain.test.FreeSpec
import com.decentralchain.transaction.TxHelpers

class MinerUnderfundedConflictsSpecification extends FreeSpec {
  private def conflict(i: Int) = BlockEndorsement.signed(
    BlsKeyPair(TxHelpers.signer(i).privateKey),
    GeneratorIndex(i),
    TxHelpers.randomBlockId,
    finalizedHeight = GenesisBlockHeight,
    endorsedId = TxHelpers.randomBlockId
  )

  private def voting(conflicts: BlockEndorsement*) =
    FinalizationVoting(Nil, GenesisBlockHeight, aggregatedEndorsement = None, conflicts)

  private val onlyFirstFunded: GeneratorIndex => Boolean = _ == GeneratorIndex(1)

  "conflicts of underfunded generators are left out of a forged block" in {
    val first = conflict(1)
    Miner.withoutUnderfundedConflicts(Some(voting(first, conflict(2))), onlyFirstFunded) shouldBe Some(voting(first))
  }

  "a voting with nothing left is dropped" in {
    Miner.withoutUnderfundedConflicts(Some(voting(conflict(2))), onlyFirstFunded) shouldBe None
    Miner.withoutUnderfundedConflicts(None, onlyFirstFunded) shouldBe None
  }
}
