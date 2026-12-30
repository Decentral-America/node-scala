package com.decentralchain.it.sync.lightnode

import com.google.common.primitives.Ints
import com.typesafe.config.Config
import com.decentralchain.account.{Address, PublicKey}
import com.decentralchain.it.api.SyncHttpApi.*
import com.decentralchain.it.{BaseFunSuite, NodeConfigs, TransferSending}
import com.decentralchain.state.Height

class LightNodeRollbackSuite extends BaseFunSuite with TransferSending {
  override def nodeConfigs: Seq[Config] =
    NodeConfigs.newBuilder
      .overrideBase(_.quorum(0))
      .overrideBase(_.preactivatedFeatures((14, Height(1000000))))
      // a light node requests peer snapshots only once blocks carry state hashes
      .overrideBase(_.raw("dcc.blockchain.custom.functionality.light-node-block-fields-absence-interval = 0"))
      .withDefault(1)
      .withSpecial(1, _.lightNode)
      .buildNonConflicting()

  test("NODE-1156. Light node should synchronize with other nodes after rollback") {
    val lightNode   = nodes.last
    val startHeight = lightNode.height

    val allTxIds = (1 to 3).flatMap { blockIdx =>
      val transactionIds = (1 to 50).map { idx =>
        val destPk   = Ints.toByteArray(blockIdx) ++ Ints.toByteArray(idx) ++ new Array[Byte](24)
        val destAddr = Address.fromPublicKey(PublicKey(destPk)).toString
        sender.transfer(sender.keyPair, destAddr, idx).id
      }
      transactionIds.foreach(lightNode.waitForTransaction(_))
      nodes.waitForHeightArise()
      transactionIds
    }

    val stateHeight        = lightNode.height
    val stateAfterFirstTry = lightNode.debugStateAt(stateHeight)

    lightNode.rollback(startHeight)
    allTxIds.foreach(lightNode.waitForTransaction(_))
    val maxHeight = Height(sender.transactionStatus(allTxIds).flatMap(_.height).max)
    sender.waitForHeight(maxHeight + 2) // so that NG fees won't affect miner's balances

    val stateAfterSecondTry = nodes.head.debugStateAt(maxHeight + 1)
    stateAfterSecondTry.toSet shouldBe stateAfterFirstTry.toSet
  }
}
