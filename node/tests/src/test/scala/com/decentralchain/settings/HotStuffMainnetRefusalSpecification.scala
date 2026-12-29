package com.decentralchain.settings

import com.typesafe.config.ConfigFactory
import com.decentralchain.test.FlatSpec

/** Owner decision 2026-12-26: finality is enforced from feature 25 and HotStuff stays disabled on mainnet. */
class HotStuffMainnetRefusalSpecification extends FlatSpec {
  private def load(chain: String, hotStuffEnabled: Boolean): DCCSettings =
    DCCSettings.fromRootConfig(
      loadConfig(
        ConfigFactory.parseString(s"dcc.blockchain.type = $chain\ndcc.hotstuff.enabled = $hotStuffEnabled").withFallback(ConfigFactory.load())
      )
    )

  "a node on the mainnet chain id" should "refuse to load with HotStuff enabled" in {
    val e = the[IllegalArgumentException] thrownBy load("MAINNET", hotStuffEnabled = true)
    e.getMessage should include("dcc.hotstuff.enabled must be false on the mainnet chain id")
  }

  it should "load with HotStuff disabled" in {
    load("MAINNET", hotStuffEnabled = false).hotStuffSettings.enabled shouldBe false
  }

  "a node on another chain id" should "still load with HotStuff enabled" in {
    load("TESTNET", hotStuffEnabled = true).hotStuffSettings.enabled shouldBe true
  }
}
