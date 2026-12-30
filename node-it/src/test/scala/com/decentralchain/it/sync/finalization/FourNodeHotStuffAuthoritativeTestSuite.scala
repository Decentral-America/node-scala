package com.decentralchain.it.sync.finalization

import com.typesafe.config.Config
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.it.api.*
import com.decentralchain.it.api.SyncHttpApi.*
import com.decentralchain.it.{Node, NodeConfigs}
import com.decentralchain.state.{GenerationPeriod, Height}
import com.decentralchain.test.NumericExt
import org.scalatest.OptionValues.*
import play.api.libs.json.Json

import scala.concurrent.duration.DurationInt

/** Real multi-node evidence for the T2 authoritative-finality hook (`dcc.hotstuff.authoritative = true`),
  * companion to `FourNodeHotStuffTestSuite` (which stays on the default observational mode).
  *
  * Same 4-node cluster/vocabulary as `HotStuffFourNodeSuite`, with `hotstuff.authoritative = true` and a
  * longer generation period. This proves the wiring added in `Application.scala` / `NodeHotStuffEffects.onCommit` /
  * `BlockchainUpdaterImpl.raiseHotStuffFinalizedHeight` runs end-to-end against a real Docker cluster,
  * not just the pure-core/single-JVM specs (`NodeHotStuffEffectsSpecification`,
  * `HotStuffAuthoritativeFinalitySpec`) -- i.e. that flipping the flag doesn't crash, hang, or fork a real
  * cluster, and that finality still advances and never regresses with the hook actively raising the
  * persisted floor on every commit.
  *
  * NOTE on scope: this suite does NOT attempt to construct a scenario where the HotStuff floor is
  * strictly ahead of feature-25's own finalizedHeight (both mechanisms watch the same honest majority
  * and settled-depth=3 in this harness, so they track each other under normal operation) -- reproducing a
  * genuine ahead-of/behind divergence deterministically needs either fault injection or a settled-depth
  * mismatch and is future work. What IS verified here, on real nodes: (a) the flag is live and accepted
  * (no config-validation crash on startup with hotstuff.enabled=true + authoritative=true), (b)
  * finalizedHeight advances and never regresses across normal operation with the hook firing on every
  * commit, and (c) each node's own log shows the hook actually executing real AUTHORITATIVE
  * raises (not silently falling back to the observational branch).
  */
class FourNodeHotStuffAuthoritativeTestSuite extends HotStuffFourNodeSuite {
  override protected def nodeConfigs: Seq[Config] =
    NodeConfigs.newBuilder
      .overrideBase(_.preactivatedFeatures((BlockchainFeatures.DeterministicFinality.id, Height(0))))
      .overrideBase(_.raw("dcc.miner.minimal-block-generation-offset = 10s"))
      .overrideBase(_.raw("dcc.miner.quorum = 1"))
      .overrideBase(_.raw("dcc.hotstuff.enabled = true"))
      .overrideBase(_.raw("dcc.hotstuff.round-timeout = 1200ms"))
      .overrideBase(_.raw("dcc.hotstuff.authoritative = true"))
      // template.conf uses 3 blocks, too short to replace the whole committee and see it commit
      .overrideBase(_.raw("dcc.blockchain.custom.functionality.generation-period-length = 10"))
      .withDefault(4)
      .buildNonConflicting()

  "T2 HotStuff AUTHORITATIVE mode on a real 4-node cluster" - {

    "starts up, finalizes on every node, and never regresses with the authoritative hook firing on every commit" in {
      val start    = leader.finalizedHeight
      val target   = start + 2
      val deadline = 4.minutes.fromNow
      var done     = false
      while (!done && deadline.hasTimeLeft()) {
        commitAllForNextPeriod()
        leader.transfer(leader.keyPair, hsNodes(1).address, 1.dcc, waitForTx = true)
        val fhs = hsNodes.map(_.finalizedHeight)
        fhs.foreach(fh => if (fh < start) fail(s"finalized height regressed below $start: got $fh"))
        done = fhs.forall(_ >= target)
      }
      if (!done)
        fail(
          s"authoritative-mode cluster did not finalize to $target within the deadline; per-node finalized=${hsNodes.map(_.finalizedHeight)}"
        )
      // NOTE: this harness's Docker wrapper (`Docker.scala`) only persists container logs to disk on
      // suite teardown (`saveLog`), not readable mid-test, so the "[HotStuff] AUTHORITATIVE commit" /
      // "AUTHORITATIVE raise" log lines are verified post-hoc from
      // `node-it/target/logs/<timestamp>/FourNodeHotStuffAuthoritativeTestSuite/node0*.log` after this
      // suite runs, not asserted on programmatically here.
    }

    "keeps committing across a full committee change" in {
      val (before, after) = hsNodes.splitAt(2)
      // `/node/status` reports the highest height this node has seen a HotStuff COMMIT certificate for;
      // unlike `finalizedHeight` it is not moved by feature 25.
      def hotStuffHeight(n: Node): Int =
        (Json.parse(n.get("/node/status").getResponseBody) \ "hotStuffFinalizedHeight").asOpt[Int].getOrElse(0)
      def awaitHotStuffCommit(atLeast: Height): Unit = {
        val deadline = 5.minutes.fromNow
        while (!hsNodes.forall(hotStuffHeight(_) >= atLeast.toInt) && deadline.hasTimeLeft()) Thread.sleep(2000)
        val heights = hsNodes.map(hotStuffHeight)
        if (heights.exists(_ < atLeast.toInt)) fail(s"HotStuff did not commit height $atLeast on every node: $heights")
      }
      def committeeAt(period: GenerationPeriod): Set[String]        = leader.generators(period.start).map(_.address).toSet
      def commitForNextPeriod(members: Seq[Node]): GenerationPeriod = {
        val next = leader.currentGenerationPeriod.value.next
        commitForUpcomingPeriod(members.map(n => (n, n.address)))
        leader.waitForGenerationPeriod(next, 5.minutes)
        next
      }

      // The commit can be too late for the period it targets, so retry until the first committee is exactly `before`.
      var first    = commitForNextPeriod(before)
      var attempts = 2
      while (committeeAt(first) != before.map(_.address).toSet && attempts > 0) {
        first = commitForNextPeriod(before)
        attempts -= 1
      }
      committeeAt(first) shouldBe before.map(_.address).toSet

      // Commit the replacement committee early in the first one's period, then see the first one commit a block
      // of its own period.
      commitForUpcomingPeriod(after.map(n => (n, n.address)))
      awaitHotStuffCommit(first.start)
      leader.height.toInt should be < first.next.start.toInt // so what was just committed is a block of the first period

      val second = first.next
      leader.waitForGenerationPeriod(second, 5.minutes)
      committeeAt(second) shouldBe after.map(_.address).toSet
      commitForUpcomingPeriod(after.map(n => (n, n.address)))

      // A certificate for a height of the second period is verified against that period's committee, none of whose
      // members was in the first one.
      awaitHotStuffCommit(second.start)
    }
  }
}
