package com.decentralchain.settings

import com.typesafe.config.ConfigFactory
import com.decentralchain.test.FlatSpec
import pureconfig.error.ConfigReaderException

class KnownChainParametersSpecification extends FlatSpec {
  private def dccTestnet(functionalityExtra: String): BlockchainSettings =
    BlockchainSettings.fromRootConfig(
      loadConfig(
        ConfigFactory.parseString(
          s"""dcc {
             |  directory = "/tmp/dcc-known-chain-spec"
             |  blockchain {
             |    type = CUSTOM
             |    custom {
             |      address-scheme-character = "!"
             |      functionality {
             |        generation-period-length = 100
             |        $functionalityExtra
             |      }
             |      rewards { term = 100000, term-after-capped-reward-feature = 50000, initial = 600000000, min-increment = 50000000, voting-interval = 10000 }
             |      genesis {
             |        average-block-delay = 30s
             |        initial-base-target = 218
             |        timestamp = 1788539579643
             |        block-timestamp = 1788539579643
             |        signature = "5be1Fs9oqWGnUt1vVpBDXaJNN583tqic72hFwY9mmMf56n5WevrmwqMzdLSRVdEu7DWGhuQkVL1zhYBn4iuz9DX4"
             |        initial-balance = 10000000000000000
             |        transactions = [{ recipient = "31VMNVAvVh67dPZ41nMnYZvhoZFW7wwPrmq", amount = 10000000000000000 }]
             |      }
             |    }
             |  }
             |}""".stripMargin
        )
      )
    )

  "the DCC testnet relaunch chain" should "get its pinned values when the config omits the keys (stale config)" in {
    val fs = dccTestnet("").functionalitySettings
    fs.hotStuffEquivocationPenaltyHeight shouldBe 60000
    fs.finalityHardeningHeight shouldBe 90000
  }

  it should "accept the pinned values when set explicitly" in {
    val fs = dccTestnet("hot-stuff-equivocation-penalty-height = 60000\n finality-hardening-height = 90000").functionalitySettings
    fs.hotStuffEquivocationPenaltyHeight shouldBe 60000
    fs.finalityHardeningHeight shouldBe 90000
  }

  it should "refuse to load a conflicting value" in {
    val e = the[ConfigReaderException[?]] thrownBy dccTestnet("hot-stuff-equivocation-penalty-height = 50000")
    e.getMessage should include("conflicts with the value 60000")
  }

  "the cross-period evidence height" should "be unscheduled on every known chain, and refuse a configured height" in {
    FunctionalitySettings().hotStuffCrossPeriodEvidenceHeight shouldBe Int.MaxValue
    dccTestnet("").functionalitySettings.hotStuffCrossPeriodEvidenceHeight shouldBe Int.MaxValue
    for (sig <- KnownChainParameters.byGenesisSignature.keys)
      KnownChainParameters
        .enforce(Some(sig), FunctionalitySettings(hotStuffCrossPeriodEvidenceHeight = 100000))
        .left
        .map(_.contains("hot-stuff-cross-period-evidence-height = 100000 conflicts")) shouldBe Left(true)
  }

  "the committed-generators-hash enforcement height" should "be off by default and read from its config key" in {
    FunctionalitySettings().enforceCommittedGeneratorsHashFromHeight shouldBe Int.MaxValue
    KnownChainParameters.enforce(None, FunctionalitySettings(enforceCommittedGeneratorsHashFromHeight = 500)) shouldBe
      Right(FunctionalitySettings(enforceCommittedGeneratorsHashFromHeight = 500))
  }

  it should "be pinned off on testnet and stagenet, and left to the config on mainnet" in {
    dccTestnet("").functionalitySettings.enforceCommittedGeneratorsHashFromHeight shouldBe Int.MaxValue
    val e = the[ConfigReaderException[?]] thrownBy dccTestnet("enforce-committed-generators-hash-from-height = 500000")
    e.getMessage should include("enforce-committed-generators-hash-from-height = 500000 conflicts")
    KnownChainParameters
      .enforce(Some(KnownChainParameters.DccStagenetGenesis), FunctionalitySettings(enforceCommittedGeneratorsHashFromHeight = 500000))
      .isLeft shouldBe true
    KnownChainParameters
      .enforce(Some(KnownChainParameters.DccMainnetGenesis), FunctionalitySettings(enforceCommittedGeneratorsHashFromHeight = 500000))
      .map(_.enforceCommittedGeneratorsHashFromHeight) shouldBe Right(500000)
  }

  "an unknown chain" should "keep exactly what is configured (defaults = hardened from genesis)" in {
    KnownChainParameters.enforce(None, FunctionalitySettings()) shouldBe Right(FunctionalitySettings())
    FunctionalitySettings().finalityHardeningHeight shouldBe 0
  }

  "the stagenet and mainnet genesis" should "be pinned to genesis-height values" in {
    for (sig <- Seq(KnownChainParameters.DccStagenetGenesis, KnownChainParameters.DccMainnetGenesis)) {
      KnownChainParameters
        .enforce(Some(sig), FunctionalitySettings())
        .map(fs => (fs.hotStuffEquivocationPenaltyHeight, fs.finalityHardeningHeight)) shouldBe Right((0, 0))
      KnownChainParameters
        .enforce(Some(sig), FunctionalitySettings(hotStuffEquivocationPenaltyHeight = 5))
        .left
        .map(_.contains("conflicts with the value 0")) shouldBe Left(true)
    }
  }
}
