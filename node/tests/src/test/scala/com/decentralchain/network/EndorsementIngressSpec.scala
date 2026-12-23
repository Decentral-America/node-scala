package com.decentralchain.network

import com.decentralchain.account.Address
import com.decentralchain.block.Block.BlockId
import com.decentralchain.block.{BlockEndorsement, FinalizationVoting}
import com.decentralchain.common.state.ByteStr
import com.decentralchain.crypto.bls.BlsKeyPair
import com.decentralchain.state.{EndorsementFilter, EndorsementStorage, GeneratorIndex, Height}
import com.decentralchain.test.FreeSpec
import com.decentralchain.transaction.TxHelpers
import io.netty.channel.Channel
import io.netty.channel.local.LocalChannel
import monix.execution.Scheduler
import monix.reactive.Observable

import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration.*

class EndorsementIngressSpec extends FreeSpec {
  private val good = EndorseBlock(1, ByteStr(Array.fill[Byte](32)(1)), Height(5), ByteStr(Array.fill[Byte](32)(2)), ByteStr(Array.fill[Byte](96)(3)))
  private val bad  = good.copy(endorserIndex = -2)

  /** Throws for a negative index exactly like the pre-fix `GeneratorIndex.checked` did. */
  private val throwingStorage = new EndorsementStorage {
    def tryAdd(msg: EndorseBlock): Either[String, Boolean] = {
      require(msg.endorserIndex >= -1, s"Wrong generator index: ${msg.endorserIndex}. Expected -1 or >= 0")
      Right(true)
    }
    def startVoting(filter: EndorsementFilter): Boolean                                 = false
    def tryCollectAndClear(endorsedId: BlockId): Option[FinalizationVoting]             = None
    def tryCollectFor(endorsedId: BlockId, forger: Address): Option[FinalizationVoting] = None
  }

  "a message that makes the handler throw does not end the subscription: the next valid message is still processed" in {
    val broadcasted = mutable.ListBuffer.empty[EndorseBlock]
    val failures    = mutable.ListBuffer.empty[String]
    val ch: Channel = new LocalChannel()
    val handler     =
      EndorsementIngress.handler(throwingStorage, EndorsementStorage.Disabled, (x, _) => broadcasted += x, (_, reason) => failures += reason)
    val done = Observable(ch -> bad, ch -> good).foreach(handler)(using Scheduler.global)
    Await.result(done, 10.seconds)
    broadcasted.toList shouldBe List(good)
    failures should have size 1
  }

  "a peer endorsement for the current self round reaches the self-round storage and is relayed" in new Rounds {
    val msg = endorse(1, selfRoundId)
    deliver(msg)

    broadcasted.toList shouldBe List(msg)
    selfRound.tryCollectFor(selfRoundId, address(0)).map(_.valid) shouldBe Some(Seq(GeneratorIndex(1)))
    parentRound.tryCollectAndClear(parentRoundId) shouldBe None
  }

  "a peer endorsement for the current parent round still reaches the parent-round storage only" in new Rounds {
    val msg = endorse(1, parentRoundId)
    deliver(msg)

    broadcasted.toList shouldBe List(msg)
    parentRound.tryCollectAndClear(parentRoundId).map(_.valid) shouldBe Some(Seq(GeneratorIndex(1)))
    selfRound.tryCollectFor(selfRoundId, address(0)) shouldBe None
  }

  "stale and invalid endorsements are dropped by both rounds" in new Rounds {
    val staleTarget     = endorse(1, blockId(9))
    val wrongSignature  = endorse(1, selfRoundId).copy(signature = endorse(2, selfRoundId).signature)
    val outOfCommittee  = endorse(1, selfRoundId).copy(endorserIndex = 7)
    val futureFinalized = endorse(1, selfRoundId).copy(finalizedHeight = Height(6))
    Seq(staleTarget, wrongSignature, outOfCommittee, futureFinalized).foreach(deliver)

    broadcasted shouldBe empty
    failures shouldBe empty
    selfRound.tryCollectFor(selfRoundId, address(0)) shouldBe None
    parentRound.tryCollectAndClear(parentRoundId) shouldBe None
  }

  private def blockId(n: Int): ByteStr = ByteStr(Array.fill[Byte](32)(n.toByte))

  /** A committee of three with equal balances: member 0 carries the block, so one more endorsement finalizes. */
  private trait Rounds {
    val finalizedId   = blockId(1)
    val parentRoundId = blockId(2)
    val selfRoundId   = blockId(3)

    private val accounts = (1 to 3).map(TxHelpers.signer)
    private val blsKeys  = accounts.map(a => BlsKeyPair(a.privateKey))

    def address(i: Int): Address = accounts(i).toAddress

    private def filter(endorsedId: ByteStr, miner: GeneratorIndex) = EndorsementFilter(
      maxValidEndorsers = 3,
      miner = miner,
      isMiner = false,
      finalizedId = finalizedId,
      finalizedHeight = Height(5),
      endorsedId = endorsedId,
      normalizedGeneratorSet = accounts.indices.map(i => (address(i), blsKeys(i).publicKey, 100L)),
      conflict = Set.empty
    )

    val parentRound = EndorsementStorage.InMemory((_, _) => true)
    val selfRound   = EndorsementStorage.InMemory((_, _) => true)
    parentRound.startVoting(filter(parentRoundId, GeneratorIndex(0)))
    selfRound.startVoting(filter(selfRoundId, EndorsementFilter.UnknownCarrierMiner))

    val broadcasted = mutable.ListBuffer.empty[EndorseBlock]
    val failures    = mutable.ListBuffer.empty[String]

    private val handler =
      EndorsementIngress.handler(parentRound, selfRound, (x, _) => broadcasted += x, (_, reason) => failures += reason)
    def deliver(msg: EndorseBlock): Unit = handler(new LocalChannel() -> msg)

    def endorse(idx: Int, endorsedId: ByteStr): EndorseBlock =
      EndorseBlock.from(BlockEndorsement.signed(blsKeys(idx), GeneratorIndex(idx), finalizedId, Height(5), endorsedId))
  }

  "without SafeHandler the same throwing handler stops the stream (documents the Monix behaviour being guarded)" in {
    val seen = mutable.ListBuffer.empty[Int]
    val done = Observable(-2, 1).foreach { x => require(x >= 0); seen += x }(using Scheduler.global)
    a[IllegalArgumentException] should be thrownBy Await.result(done, 10.seconds)
    seen shouldBe empty
  }
}
