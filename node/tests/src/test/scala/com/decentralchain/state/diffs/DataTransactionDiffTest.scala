package com.decentralchain.state.diffs

import com.decentralchain.account.KeyPair
import com.decentralchain.common.state.ByteStr
import com.decentralchain.db.WithDomain
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.lagonaki.mocks.TestBlock.create as block
import com.decentralchain.settings.TestFunctionalitySettings
import com.decentralchain.state.{BinaryDataEntry, BooleanDataEntry, IntegerDataEntry}
import com.decentralchain.test.*
import com.decentralchain.test.DomainPresets.RideV3
import com.decentralchain.transaction.Asset.Dcc
import com.decentralchain.transaction.{DataTransaction, GenesisTransaction, TxHelpers, TxVersion}

class DataTransactionDiffTest extends PropSpec with WithDomain {

  val fs = TestFunctionalitySettings.Enabled.copy(preActivatedFeatures = Map(BlockchainFeatures.DataTransaction.id -> 0))

  val baseSetup: (GenesisTransaction, KeyPair) = {
    val master = TxHelpers.signer(1)

    val genesis = TxHelpers.genesis(master.toAddress)

    (genesis, master)
  }

  property("state invariants hold") {
    val setup = {
      val (genesis, master) = baseSetup

      val key1    = "key1"
      val item1   = IntegerDataEntry(key1, 1)
      val dataTx1 = TxHelpers.data(master, List(item1))

      val key2    = "key2"
      val item2   = BooleanDataEntry(key2, true)
      val dataTx2 = TxHelpers.data(master, List(item2))

      val item3   = IntegerDataEntry(key1, 3)
      val dataTx3 = TxHelpers.data(master, List(item3))

      (genesis, Seq(item1, item2, item3), Seq(dataTx1, dataTx2, dataTx3))
    }

    val (genesisTx, items, txs) = setup
    val sender                  = txs.head.sender.toAddress

    val item1 = items.head
    withDomain(RideV3) { d =>
      d.appendBlock(genesisTx)
      d.appendBlock(txs(0))
      d.liquidSnapshot.balances((sender, Dcc)) shouldBe (ENOUGH_AMT - txs(0).fee.value)
      d.liquidSnapshot.accountData(sender)(item1.key) shouldBe item1
      val carryFee = -txs(0).fee.value * 3 / 5
      assertBalanceInvariant(d.liquidSnapshot, d.rocksDBWriter, carryFee)
    }

    val item2 = items(1)
    withDomain(RideV3) { d =>
      d.appendBlock(genesisTx)
      d.appendBlock(txs(0), txs(1))
      d.liquidSnapshot.balances((sender, Dcc)) shouldBe (ENOUGH_AMT - txs.take(2).map(_.fee.value).sum)
      d.liquidSnapshot.accountData(sender)(item1.key) shouldBe item1
      d.liquidSnapshot.accountData(sender)(item2.key) shouldBe item2
      val carryFee = -(txs(0).fee.value + txs(1).fee.value) * 3 / 5
      assertBalanceInvariant(d.liquidSnapshot, d.rocksDBWriter, carryFee)
    }

    val item3 = items(2)
    withDomain(RideV3) { d =>
      d.appendBlock(genesisTx)
      d.appendBlock(txs(0), txs(1), txs(2))
      d.liquidSnapshot.balances((sender, Dcc)) shouldBe (ENOUGH_AMT - txs.map(_.fee.value).sum)
      d.liquidSnapshot.accountData(sender)(item1.key) shouldBe item3
      d.liquidSnapshot.accountData(sender)(item2.key) shouldBe item2
      val carryFee = -(txs(0).fee.value + txs(1).fee.value + txs(2).fee.value) * 3 / 5
      assertBalanceInvariant(d.liquidSnapshot, d.rocksDBWriter, carryFee)
    }
  }

  property("cannot overspend funds") {
    val setup = {
      val (genesis, master) = baseSetup
      val dataTx            = TxHelpers.data(master, List(BinaryDataEntry("key", ByteStr.fill(64)(1))), fee = ENOUGH_AMT + 1)

      (genesis, dataTx)
    }

    val (genesis, dataTx) = setup
    assertDiffEi(Seq(block(Seq(genesis))), block(Seq(dataTx)), fs) { blockDiffEi =>
      blockDiffEi should produce("negative dcc balance")
    }
  }

  property("validation fails prior to feature activation") {
    val setup = {
      val (genesis, master) = baseSetup
      val dataTx            = TxHelpers.data(master, List())

      (genesis, dataTx)
    }
    val settings = TestFunctionalitySettings.Enabled.copy(preActivatedFeatures = Map(BlockchainFeatures.DataTransaction.id -> 10))

    val (genesis, data) = setup
    assertDiffEi(Seq(block(Seq(genesis))), block(Seq(data)), settings) { blockDiffEi =>
      blockDiffEi should produce("Data Transaction feature has not been activated")
    }
  }

  property("keys that encode to the same bytes are duplicates") {
    val sender                            = TxHelpers.signer(1)
    def tx(first: String, second: String) =
      DataTransaction.selfSigned(TxVersion.V1, sender, Seq(IntegerDataEntry(first, 1), IntegerDataEntry(second, 2)), 1.dcc.toLong, 0L)

    // Unpaired surrogates have no UTF-8 form: each is written as "?"
    Seq("\ud800" -> "\udc00", "\ud800" -> "?", "a\ud800" -> "a\ud801").foreach { (first, second) =>
      first should not be second
      tx(first, second) should produce("Duplicated keys")
    }
    // Paired surrogates, outside the BMP, are distinct keys
    tx("\ud83d\ude00", "\ud83d\ude01") should beRight
  }
}
