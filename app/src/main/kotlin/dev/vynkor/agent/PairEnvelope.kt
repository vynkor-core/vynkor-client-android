package dev.vynkor.agent

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Single-use P-256 recipient, held only while the pairing dialog is open. */
internal class PairEnvelope {
    private val keys = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val public = keys.public as ECPublicKey
    private fun coordinate(n: BigInteger) = (ByteArray(32) + n.toByteArray()).takeLast(32).toByteArray()
    val bytes = byteArrayOf(4) + coordinate(public.w.affineX) + coordinate(public.w.affineY)
    val code = MessageDigest.getInstance("SHA-256").digest(bytes).take(4).joinToString("") { "%02X".format(it) }

    fun open(id: String, envelope: ByteArray): String {
        require(envelope.size in 82..4096 && envelope[0].toInt() == 4)
        val point = ECPoint(BigInteger(1, envelope.copyOfRange(1, 33)), BigInteger(1, envelope.copyOfRange(33, 65)))
        val sender = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, public.params))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(keys.private)
            doPhase(sender, true)
            generateSecret()
        }
        // RFC 5869, SHA-256, a single 32-byte output block.
        fun hmac(key: ByteArray, value: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(value)
        }
        val key = hmac(hmac(id.toByteArray(), shared), "vynkor-pair-v1".toByteArray() + byteArrayOf(1))
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(12)))
            updateAAD(id.toByteArray())
            doFinal(envelope, 65, envelope.size - 65).toString(Charsets.UTF_8)
        }
    }
}
