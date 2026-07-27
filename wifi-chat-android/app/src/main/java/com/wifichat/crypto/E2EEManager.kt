package com.wifichat.crypto

import android.util.Base64
import com.wifichat.data.FileLogger
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class E2EEManager {
    private val TAG = "E2EE"
    private val keyPair: KeyPair
    val publicKeyBase64: String

    // Peer public keys and derived shared keys
    private val peerPublicKeys = mutableMapOf<String, PublicKey>()
    private val sharedKeys = mutableMapOf<String, SecretKey>()

    init {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        keyPair = kpg.generateKeyPair()
        // Export in raw (uncompressed) format for Go WebCrypto interop
        publicKeyBase64 = Base64.encodeToString(exportRawPublicKey(keyPair.public), Base64.NO_WRAP)
        FileLogger.d(TAG, "Generated ECDH key pair (raw format for cross-platform interop)")
    }

    /**
     * Export EC public key in raw uncompressed format (0x04 || x || y).
     * This matches the Web Crypto API's raw export format used by the Go frontend.
     */
    private fun exportRawPublicKey(publicKey: PublicKey): ByteArray {
        val ecKey = publicKey as java.security.interfaces.ECPublicKey
        val point = ecKey.w
        val fieldSize = 32 // P-256 field size in bytes
        val x = point.affineX.toByteArray().let { padOrTrim(it, fieldSize) }
        val y = point.affineY.toByteArray().let { padOrTrim(it, fieldSize) }
        // Uncompressed point: 0x04 || x || y
        return byteArrayOf(0x04) + x + y
    }

    private fun padOrTrim(bytes: ByteArray, size: Int): ByteArray {
        return when {
            bytes.size == size -> bytes
            bytes.size > size -> bytes.copyOfRange(bytes.size - size, bytes.size)
            else -> ByteArray(size - bytes.size) + bytes
        }
    }

    /**
     * Import a peer's public key. Supports both raw (65 bytes, Web Crypto)
     * and X509/DER encoded formats for cross-platform interop.
     */
    fun importPeerKey(username: String, publicKeyB64: String) {
        try {
            val keyBytes = Base64.decode(publicKeyB64, Base64.NO_WRAP)
            val peerPubKey = if (keyBytes.size == 65 && keyBytes[0] == 0x04.toByte()) {
                // Raw uncompressed format from Go WebCrypto frontend
                importRawPublicKey(keyBytes)
            } else {
                // X509-encoded format from another Android device
                val keySpec = X509EncodedKeySpec(keyBytes)
                val keyFactory = KeyFactory.getInstance("EC")
                keyFactory.generatePublic(keySpec)
            }
            peerPublicKeys[username] = peerPubKey

            // Derive shared secret
            val keyAgreement = KeyAgreement.getInstance("ECDH")
            keyAgreement.init(keyPair.private)
            keyAgreement.doPhase(peerPubKey, true)
            val sharedSecret = keyAgreement.generateSecret()

            // Derive AES-256 key from shared secret via SHA-256
            val digest = MessageDigest.getInstance("SHA-256")
            val aesKeyBytes = digest.digest(sharedSecret)
            sharedKeys[username] = SecretKeySpec(aesKeyBytes, "AES")

            FileLogger.d(TAG, "Imported key for $username, derived shared key")
        } catch (e: Exception) {
            FileLogger.e(TAG, "Failed to import key for $username", e)
        }
    }

    /**
     * Import a raw uncompressed EC public key (0x04 || x || y) into a PublicKey.
     */
    private fun importRawPublicKey(raw: ByteArray): PublicKey {
        val fieldSize = 32
        val x = java.math.BigInteger(1, raw.copyOfRange(1, 1 + fieldSize))
        val y = java.math.BigInteger(1, raw.copyOfRange(1 + fieldSize, 1 + 2 * fieldSize))
        val ecPoint = java.security.spec.ECPoint(x, y)
        val params = java.security.AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        val ecParams = params.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        val pubKeySpec = java.security.spec.ECPublicKeySpec(ecPoint, ecParams)
        return KeyFactory.getInstance("EC").generatePublic(pubKeySpec)
    }

    fun hasKeyFor(username: String): Boolean = sharedKeys.containsKey(username)

    /**
     * Briar-inspired: Get a human-readable key fingerprint for contact verification.
     * Users can compare fingerprints in person to verify identity.
     */
    fun getFingerprint(username: String? = null): String {
        val keyBytes = if (username == null) {
            exportRawPublicKey(keyPair.public)
        } else {
            val peerKey = peerPublicKeys[username] ?: return "No key available"
            exportRawPublicKey(peerKey)
        }
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(keyBytes)
            // Format as uppercase hex, grouped by 4 hex chars — matches web crypto.js format
            val hex = hash.joinToString("") { "%02X".format(it) }
            hex.chunked(4).joinToString(" ")
        } catch (e: Exception) {
            "Error computing fingerprint"
        }
    }

    fun encrypt(username: String, plaintext: String): String? {
        val key = sharedKeys[username] ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

            // Combine IV + ciphertext
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)

            Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (e: Exception) {
            FileLogger.e(TAG, "Encryption failed for $username", e)
            null
        }
    }

    fun decrypt(username: String, ciphertextB64: String): String? {
        val key = sharedKeys[username] ?: return null
        return try {
            val combined = Base64.decode(ciphertextB64, Base64.NO_WRAP)
            val iv = combined.copyOfRange(0, 12)
            val ciphertext = combined.copyOfRange(12, combined.size)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = GCMParameterSpec(128, iv)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            FileLogger.w(TAG, "Decryption failed for $username", e)
            null
        }
    }
}
