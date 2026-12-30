package com.decentralchain.network

import com.decentralchain.test.FreeSpec

import java.net.InetSocketAddress

class NetworkServerSpec extends FreeSpec {
  private def address(ip: String, port: Int) = new InetSocketAddress(ip, port)

  private def peer(remote: InetSocketAddress, declared: Option[InetSocketAddress]) =
    PeerInfo(remote, declared, "DCCT", (1, 0, 0), "node", 1L)

  "a connected inbound peer is not dialed again at its declared address" in {
    val known    = address("10.0.0.1", 6863)
    val excluded = NetworkServer.connectedAddresses(Seq(peer(address("10.0.0.1", 50000), Some(known))))

    excluded should contain(known)
    excluded should contain(address("10.0.0.1", 50000))
  }

  "a peer cannot exclude an address on another IP by declaring it" in {
    val victim = address("10.0.0.2", 6863)
    NetworkServer.connectedAddresses(Seq(peer(address("10.0.0.1", 50000), Some(victim)))) should not contain victim
  }

  "a peer without a declared address excludes only its remote address" in {
    val remote = address("10.0.0.3", 40000)
    NetworkServer.connectedAddresses(Seq(peer(remote, None))) shouldBe Set(remote)
  }
}
