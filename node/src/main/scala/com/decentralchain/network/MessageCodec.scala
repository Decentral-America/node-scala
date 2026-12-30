package com.decentralchain.network

import com.decentralchain.crypto
import com.decentralchain.utils.ScorexLogging
import io.netty.channel.ChannelHandler.Sharable
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.MessageToMessageCodec

import java.util
import scala.util.{Failure, Success}

@Sharable
class MessageCodec(peerDatabase: PeerDatabase, hotStuffEnabled: Boolean = true) extends MessageToMessageCodec[RawBytes, Message] with ScorexLogging {

  import BasicMessagesRepo.specsByCodes

  private val hotStuffCodes: Set[Byte] =
    Set(HotStuffVoteSpec.messageCode, QuorumCertificateSpec.messageCode, HotStuffProposalSpec.messageCode)

  override def encode(ctx: ChannelHandlerContext, msg: Message, out: util.List[AnyRef]): Unit = {
    val encodedMsg = msg match {
      // Have no spec
      case r: RawBytes              => r
      case LocalScoreChanged(score) => RawBytes.from(ScoreSpec, score)
      case BlockForged(b)           => RawBytes.fromBlock(b)

      // With a spec
      case GetPeers                      => RawBytes.from(GetPeersSpec, GetPeers)
      case k: KnownPeers                 => RawBytes.from(PeersSpec, k)
      case g: GetBlock                   => RawBytes.from(GetBlockSpec, g)
      case m: MicroBlockInv              => RawBytes.from(MicroBlockInvSpec, m)
      case m: MicroBlockRequest          => RawBytes.from(MicroBlockRequestSpec, m)
      case g: GetSnapshot                => RawBytes.from(GetSnapsnotSpec, g)
      case m: MicroSnapshotRequest       => RawBytes.from(MicroSnapshotRequestSpec, m)
      case s: BlockSnapshotResponse      => RawBytes.from(BlockSnapshotResponseSpec, s)
      case s: MicroBlockSnapshotResponse => RawBytes.from(MicroBlockSnapshotResponseSpec, s)
      case e: EndorseBlock               => RawBytes.from(EndorseBlockSpec, e)
      // T2 HotStuff (gated behind dcc.hotstuff.enabled). Without these cases the outbound encoder threw
      // "unsupported" and silently dropped every HotStuff message, so QCs never formed across nodes.
      case v: HotStuffVote       => RawBytes.from(HotStuffVoteSpec, v)
      case qc: QuorumCertificate => RawBytes.from(QuorumCertificateSpec, qc)
      case p: HotStuffProposal   => RawBytes.from(HotStuffProposalSpec, p)

      // Version switch
      case gs: GetSignatures if isNewMsgsSupported(ctx) =>
        RawBytes.from(GetBlockIdsSpec, gs)
      case gs: GetSignatures if GetSignaturesSpec.isSupported(gs.signatures) =>
        RawBytes.from(GetSignaturesSpec, gs)

      case s: Signatures =>
        if (isNewMsgsSupported(ctx)) {
          RawBytes.from(BlockIdsSpec, s)
        } else {
          val supported = s.signatures
            .dropWhile(_.arr.length != crypto.SignatureLength)
            .takeWhile(_.arr.length == crypto.SignatureLength)
          RawBytes.from(SignaturesSpec, s.copy(signatures = supported))
        }

      case _ =>
        throw new IllegalArgumentException(s"Can't send message $msg to $ctx (unsupported)")
    }

    out.add(encodedMsg)
  }

  override def decode(ctx: ChannelHandlerContext, msg: RawBytes, out: util.List[AnyRef]): Unit =
    // A node without HotStuff has no consumer for these, so they are not parsed. The sender is not at fault.
    if (!hotStuffEnabled && hotStuffCodes(msg.code)) log.trace(s"${id(ctx)} Discarding HotStuff message ${msg.code}")
    else
      specsByCodes(msg.code).deserializeData(msg.data) match {
        case Success(x) => out.add(x)
        case Failure(e) => block(ctx, e)
      }

  protected def block(ctx: ChannelHandlerContext, e: Throwable): Unit = {
    peerDatabase.blacklistAndClose(ctx.channel(), s"Invalid message. ${e.getMessage}")
  }

  private def isNewMsgsSupported(ctx: ChannelHandlerContext): Boolean = {
    val (v1, v2, _) = ctx.channel().attr(HandshakeHandler.NodeVersionAttributeKey).get()
    v1 > 1 || (v1 == 1 && v2 >= 2) // >= 1.2.0
  }
}
