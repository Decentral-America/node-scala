package com.decentralchain.it.sync.finalization

import com.typesafe.config.Config
import com.decentralchain.block.Block
import com.decentralchain.common.state.ByteStr
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.it.api.*
import com.decentralchain.it.api.SyncHttpApi.*
import com.decentralchain.it.{BaseFreeSpec, Docker, Node, NodeConfigs}
import com.decentralchain.network.*
import com.decentralchain.network.client.NetworkClient
import com.decentralchain.settings.Constants
import com.decentralchain.state.Height
import com.decentralchain.test.NumericExt
import com.decentralchain.utils.ScorexLogging
import io.netty.channel.{Channel, ChannelHandlerContext, ChannelInboundHandlerAdapter}
import monix.eval.Coeval
import org.scalatest.OptionValues

import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Promise}

/** A node refuses a peer's fork that would replace finalized blocks, and an operator rollback still works.
  *
  * The two nodes are partitioned from genesis: neither knows the other's address, so each mines its own chain. Only the
  * first node commits a committee, so only its chain finalizes. An honest peer cannot reach the guard, because a node
  * sends block ids down to its finalized height only; the test client therefore offers the other node's blocks itself,
  * as a peer that ignores the requested ids would.
  */
class FinalizedRollbackRefusalTestSuite extends BaseFreeSpec, OptionValues, ScorexLogging, HotStuffCommitOps {
  override protected def nodeConfigs: Seq[Config] =
    NodeConfigs.newBuilder
      .overrideBase(_.quorum(0))
      .overrideBase(_.preactivatedFeatures((BlockchainFeatures.DeterministicFinality.id, Height(0))))
      .withDefault(2)
      .buildNonConflicting()

  // The fork node starts first, so that its chain is the longer one when it is offered.
  override protected val dockerNodes: Coeval[Seq[Docker.DockerNode]] = Coeval.evalOnce {
    val Seq(finalizing, forking) = nodeConfigs
    val forkNode                 = docker.startNode(forking, autoConnect = false)
    forkNode.waitForHeight(Height(12), 5.minutes)
    Seq(docker.startNode(finalizing, autoConnect = false), forkNode)
  }

  private def finalizingNode = dockerNodes().head
  private def forkNode       = dockerNodes().last

  private lazy val secondAccount = finalizingNode.createKeyPairServerSide().toAddress.toString

  override protected def commitTargets: Seq[(Node, String)] =
    Seq((finalizingNode, finalizingNode.address), (finalizingNode, secondAccount))
  override protected def commitLeader: Node = finalizingNode

  private lazy val genesisId = ByteStr.decodeBase58(finalizingNode.blockHeaderAt(Height(1)).id).get

  private lazy val fork: Seq[Block] = {
    val ids = (2 to forkNode.height.toInt).map(h => ByteStr.decodeBase58(forkNode.blockHeaderAt(Height(h)).id).get)
    fetchBlocks(forkNode, ids)
  }

  private def connect(node: Node, onMessage: (Channel, RawBytes) => Unit): Channel = {
    val client = new NetworkClient(
      Constants.ApplicationName + node.settings.blockchainSettings.addressSchemeCharacter,
      s"it-peer-of-${node.name}",
      System.nanoTime()
    )
    val channel = Await.result(client.connect(node.networkAddressAccessibleFromHost), 30.seconds)
    channel
      .pipeline()
      .addLast(new ChannelInboundHandlerAdapter {
        override def channelRead(ctx: ChannelHandlerContext, msg: AnyRef): Unit = msg match {
          case raw: RawBytes => onMessage(ctx.channel(), raw)
          case _             =>
        }
      })
    channel.closeFuture().addListener(_ => new Thread(() => client.shutdown()).start())
    channel
  }

  private def fetchBlocks(node: Node, ids: Seq[ByteStr]): Seq[Block] = {
    val received = new ConcurrentHashMap[ByteStr, Block]()
    val done     = Promise[Unit]()
    val channel  = connect(
      node,
      (_, raw) =>
        if (raw.code == PBBlockSpec.messageCode) {
          val block = PBBlockSpec.deserializeData(raw.data).get
          received.put(block.id(), block)
          if (ids.forall(received.containsKey)) done.trySuccess(())
        }
    )
    ids.foreach(id => channel.write(RawBytes.from(GetBlockSpec, GetBlock(id))))
    channel.flush()
    Await.result(done.future, 1.minute)
    channel.close().await()
    ids.map(received.get)
  }

  /** Connects as a peer with a much higher score and serves `fork`. Returns the ids the node asked for. */
  private def offerFork(): (Channel, java.util.Set[ByteStr]) = {
    val blocks    = fork.map(b => b.id() -> b).toMap
    val offered   = Signatures(genesisId +: fork.map(_.id()))
    val requested = ConcurrentHashMap.newKeySet[ByteStr]()
    val channel   = connect(
      finalizingNode,
      (ch, raw) =>
        raw.code match {
          case GetBlockIdsSpec.messageCode   => ch.writeAndFlush(RawBytes.from(BlockIdsSpec, offered))
          case GetSignaturesSpec.messageCode => ch.writeAndFlush(RawBytes.from(SignaturesSpec, offered))
          case GetBlockSpec.messageCode      =>
            val id = GetBlockSpec.deserializeData(raw.data).get.signature
            blocks.get(id).foreach { block =>
              requested.add(id)
              ch.writeAndFlush(RawBytes.fromBlock(block))
            }
          case _ =>
        }
    )
    channel.writeAndFlush(RawBytes.from(ScoreSpec, BigInt(2).pow(200)))
    (channel, requested)
  }

  "the first node finalizes blocks of its own chain" in {
    commitAllForNextPeriod()

    val deadline = 3.minutes.fromNow
    while (finalizingNode.finalizedHeight.toInt < 2 && deadline.hasTimeLeft())
      // Voting needs a microblock, so keep sending transactions.
      finalizingNode.transfer(finalizingNode.keyPair, secondAccount, 1.dcc, waitForTx = true)

    finalizingNode.finalizedHeight.toInt should be >= 2
  }

  "a longer fork from below the finalized height is refused" in {
    forkNode.height.toInt should be > finalizingNode.height.toInt
    val finalized    = finalizingNode.finalizedHeight
    val finalizedId  = finalizingNode.blockHeaderAt(finalized).id
    val heightBefore = finalizingNode.height
    fork.head.header.reference shouldBe genesisId
    fork.head.id().toString should not be finalizingNode.blockHeaderAt(Height(2)).id

    val (channel, requested) = offerFork()

    channel.closeFuture().await(1.minute.toMillis) shouldBe true
    requested.size shouldBe fork.size
    finalizingNode.blockHeaderAt(finalized).id shouldBe finalizedId
    finalizingNode.height.toInt should be >= heightBefore.toInt
    finalizingNode.blockHeaderAt(Height(2)).id should not be fork.head.id().toString
    finalizingNode.blacklistedPeers shouldBe empty
  }

  "an admin rollback below the finalized height succeeds, and the node can then follow the fork" in {
    val finalized = finalizingNode.finalizedHeight
    finalized.toInt should be >= 2

    finalizingNode.rollback(Height(1), returnToUTX = false)
    finalizingNode.finalizedHeight.toInt should be < finalized.toInt

    offerFork()
    finalizingNode.waitFor("the offered fork is applied")(
      n => if (n.height.toInt > fork.size) n.blockHeaderAt(Height(fork.size + 1)).id else "",
      (id: String) => id == fork.last.id().toString,
      1.second
    )
  }
}
