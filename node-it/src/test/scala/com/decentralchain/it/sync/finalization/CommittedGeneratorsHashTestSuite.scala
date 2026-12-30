package com.decentralchain.it.sync.finalization

import com.typesafe.config.Config
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.it.api.SyncHttpApi.*
import com.decentralchain.it.{BaseFreeSpec, NodeConfigs}
import com.decentralchain.state.Height

import scala.concurrent.duration.DurationInt

/** ECO-2461 (AC144). With committedGeneratorsHash mandatory from genesis, a block at a period end without the right hash
  * is rejected by every node, the producer included, so the chain only gets past a boundary if the miner sets it.
  */
class CommittedGeneratorsHashTestSuite extends BaseFreeSpec {
  private val PeriodLength = 3

  private val enforced: String =
    s"""dcc.blockchain.custom.functionality {
       |  generation-period-length = $PeriodLength
       |  enforce-committed-generators-hash-from-height = 0
       |}""".stripMargin

  override protected def nodeConfigs: Seq[Config] =
    NodeConfigs.newBuilder
      .overrideBase(_.quorum(0))
      .overrideBase(_.preactivatedFeatures((BlockchainFeatures.DeterministicFinality.id, Height(0))))
      .overrideBase(_.raw(enforced))
      .withDefault(1)
      .withSpecial(_.nonMiner)
      .buildNonConflicting()

  private def producer  = dockerNodes().head
  private def validator = dockerNodes().last

  "both nodes cross generation-period boundaries with the hash enforced" in {
    val target = producer.height + 3 * PeriodLength
    // the first block of a fresh chain alone can take most of the default request timeout
    producer.waitForHeight(target, 4.minutes)
    validator.waitForHeight(target, 4.minutes)

    val producerBlocks  = producer.blockSeq(Height(1), target - 1).map(_.id)
    val validatorBlocks = validator.blockSeq(Height(1), target - 1).map(_.id)
    validatorBlocks shouldBe producerBlocks
  }
}
