package com.decentralchain.network

import com.decentralchain.common.state.ByteStr
import com.decentralchain.state.Height
import com.decentralchain.test.FlatSpec
import com.decentralchain.crypto
import com.decentralchain.network.message.Message.ChecksumLength
import io.decentralchain.protobuf.block.HotStuffPhase
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel

import scala.concurrent.duration.DurationInt

class HotStuffMessagesSpecification extends FlatSpec {
  private val blockId = ByteStr(Array.fill[Byte](32)(7))
  private val sig     = ByteStr(Array.fill[Byte](96)(3)) // BLS signature length

  "HotStuffVoteSpec" should "round-trip a vote through protobuf" in {
    val vote = HotStuffVote(
      view = 5,
      phase = HotStuffPhase.HOTSTUFF_PHASE_PREPARE,
      blockId = blockId,
      blockHeight = Height(1234),
      voterIndex = 2,
      signature = sig
    )
    val bytes = HotStuffVoteSpec.serializeData(vote)
    HotStuffVoteSpec.deserializeData(bytes).get should be(vote)
    HotStuffVoteSpec.messageCode should be(39: Byte)
  }

  "QuorumCertificateSpec" should "round-trip a QC through protobuf" in {
    val qc = QuorumCertificate(
      view = 5,
      phase = HotStuffPhase.HOTSTUFF_PHASE_COMMIT,
      blockId = blockId,
      blockHeight = Height(1234),
      signerIndexes = Seq(0, 1, 3),
      aggregatedSignature = sig
    )
    val bytes = QuorumCertificateSpec.serializeData(qc)
    QuorumCertificateSpec.deserializeData(bytes).get should be(qc)
    QuorumCertificateSpec.messageCode should be(40: Byte)
  }

  "HotStuffProposalSpec" should "round-trip a proposal (with justify QC) through protobuf" in {
    val justify  = QuorumCertificate(4, HotStuffPhase.HOTSTUFF_PHASE_PRE_COMMIT, blockId, Height(1233), Seq(0, 1, 2), sig)
    val proposal = HotStuffProposal(view = 5, blockId = blockId, justify = Some(justify))
    val bytes    = HotStuffProposalSpec.serializeData(proposal)
    HotStuffProposalSpec.deserializeData(bytes).get should be(proposal)
    HotStuffProposalSpec.messageCode should be(41: Byte)
  }

  it should "round-trip a proposal with no justify (genesis/first view)" in {
    val proposal = HotStuffProposal(view = 0, blockId = blockId, justify = None)
    HotStuffProposalSpec.deserializeData(HotStuffProposalSpec.serializeData(proposal)).get should be(proposal)
  }

  /** Feeds one frame through the two decoders a node uses. The frame codec is what enforces `maxLength`. */
  private def receive(code: Byte, data: Array[Byte]): (Option[AnyRef], Boolean) = {
    val channel = new EmbeddedChannel(new LegacyFrameCodecL1(PeerDatabase.NoOp, 1.minute), new MessageCodec(PeerDatabase.NoOp))
    val frame   = Unpooled
      .buffer()
      .writeInt(LegacyFrameCodec.Magic)
      .writeByte(code)
      .writeInt(data.length)
      .writeBytes(crypto.fastHash(data), 0, ChecksumLength)
      .writeBytes(data)
    channel.writeInbound(frame)
    (Option(channel.readInbound[AnyRef]()), channel.isOpen)
  }

  // Widest encoding of every field, with 128 signers.
  private val largeQc = QuorumCertificate(
    view = Int.MaxValue,
    phase = HotStuffPhase.HOTSTUFF_PHASE_COMMIT,
    blockId = blockId,
    blockHeight = Height(Int.MaxValue),
    signerIndexes = (0 until 128).map(Int.MaxValue - _),
    aggregatedSignature = sig,
    committeeEpoch = Int.MaxValue
  )

  "A certificate with 128 signers" should "pass the frame size limit, alone and inside a proposal" in {
    val proposal = HotStuffProposal(view = Int.MaxValue, blockId = blockId, justify = Some(largeQc))

    receive(QuorumCertificateSpec.messageCode, QuorumCertificateSpec.serializeData(largeQc)) should be((Some(largeQc), true))
    receive(HotStuffProposalSpec.messageCode, HotStuffProposalSpec.serializeData(proposal)) should be((Some(proposal), true))
  }

  "An oversize HotStuff message" should "be rejected and close the connection" in {
    Seq(HotStuffVoteSpec, QuorumCertificateSpec, HotStuffProposalSpec).foreach { spec =>
      withClue(spec.messageName) {
        receive(spec.messageCode, new Array[Byte](spec.maxLength + 1)) should be((None, false))
      }
    }
    // A well-formed certificate is refused for its size alone.
    val oversizeQc = largeQc.copy(signerIndexes = (0 until 2 * QuorumCertificateSpec.MaxSigners).map(Int.MaxValue - _))
    receive(QuorumCertificateSpec.messageCode, QuorumCertificateSpec.serializeData(oversizeQc)) should be((None, false))
  }

  "HotStuff message codes 39/40/41" should "be registered without collision" in {
    BasicMessagesRepo.specsByCodes.get(39: Byte) should be(Some(HotStuffVoteSpec))
    BasicMessagesRepo.specsByCodes.get(40: Byte) should be(Some(QuorumCertificateSpec))
    BasicMessagesRepo.specsByCodes.get(41: Byte) should be(Some(HotStuffProposalSpec))
  }
}
