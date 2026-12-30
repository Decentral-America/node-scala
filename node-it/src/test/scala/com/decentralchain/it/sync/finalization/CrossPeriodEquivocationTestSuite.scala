package com.decentralchain.it.sync.finalization

import com.typesafe.config.{Config, ConfigFactory}
import com.decentralchain.common.state.ByteStr
import com.decentralchain.consensus.hotstuff.HotStuffQuorum
import com.decentralchain.crypto.bls.BlsKeyPair
import com.decentralchain.it.api.AsyncNetworkApi.*
import com.decentralchain.it.api.SyncHttpApi.*
import com.decentralchain.network.{HotStuffVote, HotStuffVoteSpec, RawBytes}
import com.decentralchain.state.{GenerationPeriod, Height}
import io.decentralchain.protobuf.block.HotStuffPhase
import play.api.libs.json.{JsArray, Json}

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

/** AUD-106: a double vote cast at the last height of a generation period is carried by a block of the next one.
  *
  * The double vote is injected over the P2P protocol, signed with one committee member's own key. Slashing is enabled
  * for this private cluster only; it stays off in every shipped configuration.
  */
class CrossPeriodEquivocationTestSuite extends HotStuffFourNodeSuite {
  private val PeriodLength = 10

  private val overrides = ConfigFactory.parseString(
    s"""dcc.blockchain.custom.functionality {
       |  generation-period-length = $PeriodLength
       |  hot-stuff-cross-period-evidence-height = 0
       |}
       |dcc.hotstuff.slashing-enabled = true""".stripMargin
  )

  override protected def nodeConfigs: Seq[Config] = super.nodeConfigs.map(overrides.withFallback(_))

  // Feature 25 is pre-activated at height 0 in this cluster.
  private def periodOf(h: Int): GenerationPeriod = GenerationPeriod.from(Height(h), Height(0), PeriodLength).get

  "an equivocation proof from the last height of a period is included in the next period" in {
    commitAllForNextPeriod()
    val period = leader.currentGenerationPeriod.get
    val next   = periodOf(period.start.toInt).next
    commitForUpcomingPeriod(commitTargets)

    leader.waitForHeight(periodOf(period.start.toInt).end, 5.minutes)
    val height    = leader.height.toInt
    val current   = periodOf(height)
    val committee = leader.generators(current.start)
    val offender  = smallestStakeNode(committee)
    val index     = committee.indexWhere(_.address == offender.address)

    def vote(b: Byte): HotStuffVote = {
      val view    = 1000000
      val phase   = HotStuffPhase.HOTSTUFF_PHASE_PREPARE
      val blockId = ByteStr(Array.fill(32)(b))
      val message = HotStuffQuorum.voteMessage(view, phase, blockId, height, current.index)
      val sig     = BlsKeyPair(offender.keyPair.privateKey).sign(message, HotStuffQuorum.VoteDst)
      HotStuffVote(view, phase, blockId, Height(height), index, ByteStr(sig.arr), current.index)
    }

    // The test client's codec sends only raw frames.
    val frames = Seq(vote(1), vote(2)).map(RawBytes.from(HotStuffVoteSpec, _))
    hsNodes.foreach(n => Await.result(n.sendByNetwork(frames*), 30.seconds))

    val window = next.start.toInt until next.start.toInt + PeriodLength / 2
    leader.waitForHeight(Height(window.end), 5.minutes)

    val carried = window.flatMap { h =>
      val header = Json.parse(leader.get(s"/blocks/headers/at/$h").getResponseBody)
      (header \ "finalizationVoting" \ "hotstuffConflicts").asOpt[JsArray].toSeq.flatMap(_.value)
    }
    withClue(s"blocks $window: ") {
      carried.map(p => ((p \ "committeeEpoch").as[Int], (p \ "voterIndex").as[Int])) should contain((current.index, index))
    }
  }
}
