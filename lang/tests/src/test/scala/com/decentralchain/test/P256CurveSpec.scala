package com.decentralchain.test

import com.decentralchain.crypto.P256Curve
import org.web3j.utils.Numeric.toBytesPadded

import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.{KeyPairGenerator, Signature}

class P256CurveSpec extends FreeSpec {
  private val keyPair = {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(new ECGenParameterSpec("secp256r1"))
    generator.generateKeyPair()
  }
  private val message   = "message".getBytes("UTF-8")
  private val publicKey = {
    val point = keyPair.getPublic.asInstanceOf[ECPublicKey].getW
    toBytesPadded(point.getAffineX, 32) ++ toBytesPadded(point.getAffineY, 32)
  }
  private val signature = {
    val signer = Signature.getInstance("SHA256withECDSAinP1363Format")
    signer.initSign(keyPair.getPrivate)
    signer.update(message)
    signer.sign()
  }

  "P256Curve.verify" - {
    def check(name: String, failingCall: () => Either[String, Boolean]): Unit =
      name in {
        P256Curve.verify(message, signature, publicKey) shouldBe Right(true)
        failingCall().isLeft shouldBe true
        P256Curve.verify(message, signature, publicKey) shouldBe Right(true)
      }

    check("invalid public key", () => P256Curve.verify(message, signature, new Array[Byte](64)))
    check("short public key", () => P256Curve.verify(message, signature, new Array[Byte](10)))
    check("short signature", () => P256Curve.verify(message, new Array[Byte](10), publicKey))
  }
}
