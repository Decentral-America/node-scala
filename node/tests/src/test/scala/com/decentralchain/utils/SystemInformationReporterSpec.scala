package com.decentralchain.utils

import com.decentralchain.test.FreeSpec
import com.typesafe.config.ConfigFactory

class SystemInformationReporterSpec extends FreeSpec {
  "the logged configuration holds no secret" in {
    val config = ConfigFactory.parseString("""
      dcc.miner.private-keys = ["canary-miner"]
      dcc.miner.bls-keys = ["canary-bls"]
      dcc.wallet.seed = "canary-seed"
      dcc.extension.mnemonic = "canary-mnemonic"
      dcc.extension.passphrase = "canary-passphrase"
      dcc.extension.credentials = "canary-credentials"
      dcc.miner.quorum = 1
    """)

    val rendered = SystemInformationReporter.renderForLogs(config)
    rendered should include("quorum")
    rendered should not include "canary"
  }
}
