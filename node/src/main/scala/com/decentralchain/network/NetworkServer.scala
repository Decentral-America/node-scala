package com.decentralchain.network

import com.decentralchain.Version
import com.decentralchain.metrics.Metrics
import com.decentralchain.settings.*
import com.decentralchain.state.Cast
import com.decentralchain.utils.ScorexLogging
import io.netty.bootstrap.{Bootstrap, ServerBootstrap}
import io.netty.channel.*
import io.netty.channel.group.ChannelGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.{NioServerSocketChannel, NioSocketChannel}
import io.netty.handler.codec.{LengthFieldBasedFrameDecoder, LengthFieldPrepender}
import io.netty.util.concurrent.{DefaultThreadFactory, GenericFutureListener}
import monix.reactive.Observable
import org.influxdb.dto.Point

import java.net.{InetSocketAddress, NetworkInterface, SocketAddress}
import java.nio.channels.ClosedChannelException
import java.util.concurrent.{ConcurrentHashMap, ThreadLocalRandom}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

trait NetworkServer {
  def connect(remoteAddress: InetSocketAddress): Unit
  def shutdown(): Unit
  def closedChannels: Observable[Channel]
}

object NetworkServer extends ScorexLogging {
  val MaxFrameLength: Int            = 100 * 1024 * 1024
  private val AverageHandshakePeriod = 1.second
  private val LengthFieldSize        = 4

  /** Addresses that must not be dialed because a peer is already connected there. An inbound peer's remote port is ephemeral,
    * so its declared listening address is excluded too, but only on the IP it is connected from: the declared address is
    * unverified, and any other IP would let a peer stop this node from dialing somebody else.
    */
  private[network] def connectedAddresses(peers: Iterable[PeerInfo]): Set[InetSocketAddress] =
    peers.flatMap { peer =>
      peer.remoteAddress.cast[InetSocketAddress].toList.flatMap { remote =>
        remote :: peer.declaredAddress.filter(_.getAddress == remote.getAddress).toList
      }
    }.toSet

  def apply(
      applicationName: String,
      networkSettings: NetworkSettings,
      peerDatabase: PeerDatabase,
      allChannels: ChannelGroup,
      peerInfo: ConcurrentHashMap[Channel, PeerInfo],
      protocolSpecificPipeline: => Seq[ChannelHandlerAdapter]
  ): NetworkServer = {
    @volatile var shutdownInitiated = false

    val bossGroup   = new MultiThreadIoEventLoopGroup(0, new DefaultThreadFactory("nio-boss-group", true), NioIoHandler.newFactory());
    val workerGroup = new MultiThreadIoEventLoopGroup(0, new DefaultThreadFactory("nio-worker-group", true), NioIoHandler.newFactory());
    val handshake   = Handshake(
      applicationName,
      Version.VersionTuple,
      networkSettings.derivedNodeName,
      networkSettings.derivedNonce,
      networkSettings.derivedDeclaredAddress
    )

    val excludedAddresses: Set[InetSocketAddress] =
      networkSettings.derivedBindAddress.fold(Set.empty[InetSocketAddress]) { bindAddress =>
        val isLocal        = Option(bindAddress.getAddress).exists(_.isAnyLocalAddress)
        val localAddresses = if (isLocal) {
          NetworkInterface.getNetworkInterfaces.asScala
            .flatMap(_.getInetAddresses.asScala.map(a => new InetSocketAddress(a, bindAddress.getPort)))
            .toSet
        } else Set(bindAddress)

        localAddresses ++ networkSettings.derivedDeclaredAddress.toSet
      }

    val lengthFieldPrepender = new LengthFieldPrepender(4)

    // There are two error handlers by design. WriteErrorHandler adds a future listener to make sure writes to network
    // succeed. It is added to the head of pipeline (it's the closest of the two to actual network), because some writes
    // are initiated from the middle of the pipeline (e.g. extension requests). FatalErrorHandler, on the other hand,
    // reacts to inbound exceptions (the ones thrown during channelRead). It is added to the tail of pipeline to handle
    // exceptions bubbling up from all the handlers below. When a fatal exception is caught (like OutOfMemory), the
    // application is terminated.
    val writeErrorHandler = new WriteErrorHandler
    val fatalErrorHandler = new FatalErrorHandler

    val inboundConnectionFilter =
      new InboundConnectionFilter(peerDatabase, networkSettings.maxInboundConnections, networkSettings.maxConnectionsPerHost)

    val (channelClosedHandler, closedChannelsSubject) = ChannelClosedHandler()
    val peerConnectionsMap                            = new ConcurrentHashMap[PeerKey, Channel](10, 0.9f, 10)
    val serverHandshakeHandler = new HandshakeHandler.Server(handshake, peerInfo, peerConnectionsMap, peerDatabase, allChannels)

    def pipelineTail: Seq[ChannelHandlerAdapter] =
      Seq(
        lengthFieldPrepender,
        new LengthFieldBasedFrameDecoder(MaxFrameLength, 0, LengthFieldSize, 0, LengthFieldSize)
      ) ++ protocolSpecificPipeline ++
        Seq(writeErrorHandler, channelClosedHandler, fatalErrorHandler)

    val serverChannel = networkSettings.derivedBindAddress.map { bindAddress =>
      new ServerBootstrap()
        .group(bossGroup, workerGroup)
        .channel(classOf[NioServerSocketChannel])
        .childHandler(
          new PipelineInitializer(
            Seq(
              inboundConnectionFilter,
              new BrokenConnectionDetector(networkSettings.breakIdleConnectionsTimeout),
              new HandshakeDecoder(peerDatabase),
              new HandshakeTimeoutHandler(networkSettings.handshakeTimeout),
              serverHandshakeHandler
            ) ++ pipelineTail
          )
        )
        .bind(bindAddress)
        .channel()
    }

    val outgoingChannels = new ConcurrentHashMap[InetSocketAddress, Channel]

    val clientHandshakeHandler = new HandshakeHandler.Client(handshake, peerInfo, peerConnectionsMap, peerDatabase, allChannels)

    val bootstrap = new Bootstrap()
      .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, networkSettings.connectionTimeout.toMillis.toInt: Integer)
      .group(workerGroup)
      .channel(classOf[NioSocketChannel])
      .handler(
        new PipelineInitializer(
          Seq(
            new BrokenConnectionDetector(networkSettings.breakIdleConnectionsTimeout),
            new HandshakeDecoder(peerDatabase),
            // Was `if (peerConnectionsMap.isEmpty) AverageHandshakePeriod else
            // networkSettings.handshakeTimeout` -- AverageHandshakePeriod is
            // 1 second, meant for how *often* to retry connecting while
            // disconnected (see scheduleConnectTask below), not for how long
            // an in-flight handshake gets before being killed. Reusing it
            // here gave every reconnect attempt only 1s to complete a full
            // TCP + DCC handshake round trip -- exactly when reconnecting
            // after losing all peers, the worst possible moment to make the
            // timeout 30x tighter than normal. Any attempt slower than 1s
            // (routine for a cross-region path, e.g. LKE Frankfurt <-> a
            // main-region VPS) got suspended for 300s and retried into the same
            // 1s ceiling again -- a self-reinforcing connect/suspend loop.
            // Confirmed live via INCIDENT-GEN0-PEERS.md #11: newly-added
            // info-level logging caught a connection established then
            // suspended+closed 1.5s later with no successful handshake ever
            // logged in between. Always use the real handshake-timeout.
            new HandshakeTimeoutHandler(networkSettings.handshakeTimeout),
            clientHandshakeHandler
          ) ++ pipelineTail
        )
      )

    def formatOutgoingChannelEvent(channel: Channel, event: String) = s"${id(channel)} $event, outgoing channel count: ${outgoingChannels.size()}"

    def handleOutgoingChannelClosed(remoteAddress: InetSocketAddress)(closeFuture: ChannelFuture): Unit = {
      outgoingChannels.remove(remoteAddress, closeFuture.channel())

      // Bumped from trace/debug to info (INCIDENT-GEN0-PEERS.md #11, 2026-07-07):
      // this is the only place that logs why an outbound peer connection
      // actually closed, and it was invisible at every log level tested,
      // including targeted TRACE overrides -- made diagnosing repeated
      // gen-0/gen-1/val-0 disconnects from main impossible without a rebuild.
      if (closeFuture.isSuccess)
        log.info(formatOutgoingChannelEvent(closeFuture.channel(), "Channel closed (expected)"))
      else {
        // Only suspend on a genuinely abnormal close. An "expected" (isSuccess)
        // close is a graceful shutdown of this side of the socket -- most
        // commonly the remote peer's own duplicate-connection dedup (same
        // (host, nonce) PeerKey already has a live channel, see
        // HandshakeHandler) closing OUR outgoing leg because it already has
        // a connection to us via the other direction. That is completely
        // benign, but suspending on it anyway meant gen-0/gen-1, whose only
        // known-peer is main, got a fresh, successful handshake immediately
        // suspended for 30s every single reconnect cycle -- a permanent
        // connect/handshake-ok/suspend/retry loop that never let them stay
        // caught up (confirmed live 2026-08-13: repeating "Connection
        // established" -> "Accepted handshake" -> "Suspending ... for 30
        // seconds" -> "Channel closed (expected)" on ~30s centers, exactly
        // matching suspension-residence-time). Genuine failures (reset,
        // timeout, I/O error) still suspend below.
        if (!shutdownInitiated) peerDatabase.suspend(remoteAddress)
        log.info(
          formatOutgoingChannelEvent(
            closeFuture.channel(),
            s"Channel closed: ${Option(closeFuture.cause()).map(_.getMessage).getOrElse("no message")}"
          )
        )
      }

      logConnections()
    }

    def handleConnectionAttempt(remoteAddress: InetSocketAddress)(thisConnFuture: ChannelFuture): Unit = {
      if (thisConnFuture.isSuccess) {
        log.info(formatOutgoingChannelEvent(thisConnFuture.channel(), "Connection established"))
        thisConnFuture.channel().closeFuture().addListener((f: ChannelFuture) => handleOutgoingChannelClosed(remoteAddress)(f))
      } else if (thisConnFuture.cause() != null) {
        peerDatabase.suspend(remoteAddress)
        outgoingChannels.remove(remoteAddress, thisConnFuture.channel())
        thisConnFuture.cause() match {
          case e: ClosedChannelException =>
            // this can happen when the node is shut down before connection attempt succeeds
            log.info(
              formatOutgoingChannelEvent(
                thisConnFuture.channel(),
                s"Channel closed by connection issue: ${Option(e.getMessage).getOrElse("no message")}"
              )
            )
          case other => log.info(formatOutgoingChannelEvent(thisConnFuture.channel(), other.getMessage))
        }
      }
      logConnections()
    }

    def doConnect(remoteAddress: InetSocketAddress): Unit =
      outgoingChannels.computeIfAbsent(
        remoteAddress,
        _ => {
          val newConnFuture = bootstrap.connect(remoteAddress)

          log.trace(s"${id(newConnFuture.channel())} Connecting to $remoteAddress")
          newConnFuture.addListener((f: ChannelFuture) => handleConnectionAttempt(remoteAddress)(f)).channel()
        }
      )

    def logConnections(): Unit = {
      def mkAddressString(addresses: IterableOnce[SocketAddress]) =
        addresses.iterator.map(_.toString).toVector.sorted.mkString("[", ",", "]")

      val incoming = peerInfo.values().asScala.view.map(_.remoteAddress).filterNot(outgoingChannels.containsKey)

      lazy val incomingStr = mkAddressString(incoming)
      lazy val outgoingStr = mkAddressString(outgoingChannels.keySet.iterator().asScala)

      val all = peerInfo.values().iterator().asScala.flatMap(_.remoteAddress.cast[InetSocketAddress])

      log.trace(s"Outgoing: $outgoingStr ++ incoming: $incomingStr")

      Metrics.write(
        Point
          .measurement("connections")
          .addField("outgoing", outgoingStr)
          .addField("incoming", incomingStr)
          .addField("n", all.size)
      )
    }

    val stallDetector = new PeerStallDetector(networkSettings.peerStallThreshold)

    def scheduleConnectTask(): Unit = if (!shutdownInitiated) {
      val delay = (if (peerConnectionsMap.isEmpty || networkSettings.minConnections.exists(_ > peerConnectionsMap.size())) AverageHandshakePeriod
                   else 5.seconds) +
        (ThreadLocalRandom.current().nextInt(1000) - 500).millis // add some noise so that nodes don't attempt to connect to each other simultaneously

      workerGroup.schedule(delay) {
        // The next tick is scheduled in `finally`: an exception escaping the body would otherwise end outbound dialing for good.
        try {
          val hasConnections = !peerConnectionsMap.isEmpty
          var candidateFound = false
          if (outgoingChannels.size() < networkSettings.maxOutboundConnections) {
            peerDatabase
              .nextCandidate(excluded = excludedAddresses ++ connectedAddresses(peerInfo.values().asScala))
              .foreach { candidate =>
                candidateFound = true
                doConnect(candidate)
              }
          }

          // In-process replacement for peer-watchdog.yml's external SSH+docker-restart remedy
          // (docs/superpowers/plans/2026-09-12-inprocess-peer-stall-detection.md). Fires only on a
          // genuine, sustained stall (0 connections AND no candidate at all for `peerStallThreshold`
          // consecutive ticks) -- clears suspension ONLY, never blacklist. A candidate existing but
          // still mid-handshake is not a stall (candidateFound is derived from nextCandidate
          // returning Some(...), not from a live connection), and this branch never fires on a node
          // that simply has no candidates configured at all in a way that reads as an alarm --
          // PeerStallDetector.tick only returns true once, on the tick where the threshold is newly
          // crossed, so this log line/self-heal is inherently gated on genuine sustained exhaustion,
          // not on every empty-candidate tick.
          //
          // clearSuspension() returning 0 (nothing to clear) is expected and harmless on a node
          // deliberately configured with known-peers=[] + peers-exchange=no (e.g. the main node) --
          // gate the WARN on "was anything actually cleared" so that legitimate quiet configuration
          // doesn't produce a log line that reads as an alarm.
          if (stallDetector.tick(hasConnections, candidateFound)) {
            val cleared = peerDatabase.clearSuspension()
            if (cleared > 0) {
              log.warn(
                s"Peer reconnection stalled: 0 connections and no candidate for ${networkSettings.peerStallThreshold} consecutive attempts. " +
                  s"Cleared $cleared suspended peer(s) (blacklist untouched) to allow retrying previously-suspended peers."
              )
            } else {
              log.debug(
                s"Peer reconnection stalled: 0 connections and no candidate for ${networkSettings.peerStallThreshold} consecutive attempts, " +
                  "but suspension cache was already empty -- nothing to clear (expected on a deliberately peerless configuration)."
              )
            }
          }
        } catch {
          case NonFatal(e) => log.warn("Connect task failed, will try again", e)
        } finally scheduleConnectTask()
      }
    }

    scheduleConnectTask()

    new NetworkServer {
      override def connect(remoteAddress: InetSocketAddress): Unit = doConnect(remoteAddress)

      override def shutdown(): Unit =
        try {
          shutdownInitiated = true
          serverChannel.foreach(_.close().await())
          log.debug("Unbound server")
          allChannels.close().await()
          log.debug("Closed all channels")
        } finally {
          workerGroup.shutdownGracefully().await()
          bossGroup.shutdownGracefully().await()
          channelClosedHandler.shutdown()
        }

      override val closedChannels: Observable[Channel] = closedChannelsSubject
    }
  }
}
