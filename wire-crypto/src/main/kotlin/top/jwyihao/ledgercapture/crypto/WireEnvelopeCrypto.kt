package top.jwyihao.ledgercapture.crypto

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Pure JVM/Android-safe implementation of Wire Contract v1 using BouncyCastle lightweight APIs:
 * - RFC 7748 X25519 (raw 32-byte little-endian)
 * - RFC 5869 HKDF-SHA256 (salt = epk_raw || server_pub_raw, info = "personal-ledger-raw-ingest-v1", len = 32)
 * - GZIP (RFC 1952) compression of UTF-8 JSON plaintext prior to encryption
 * - AES-256-GCM (12-byte nonce, 16-byte auth tag appended, AAD = "v1:<kid>:<X-Timestamp>:<X-Nonce>")
 * - HMAC-SHA256 request signing over "<X-Timestamp>\n<X-Nonce>\n<sha256_hex(raw_http_body)>"
 *
 * Uses BouncyCastle low-level primitives directly so behavior is 100% identical across
 * desktop JVM (JDK 17/21) and all Android API levels without JCA provider/JNI differences.
 */
object WireEnvelopeCrypto {

    private val secureRandom = SecureRandom()
    private val hexChars = "0123456789abcdef".toCharArray()
    private val b64uEncoder = Base64.getUrlEncoder().withoutPadding()
    private val b64uDecoder = Base64.getUrlDecoder()
    private val b64StdDecoder = Base64.getDecoder()

    val gson: Gson = GsonBuilder()
        .disableHtmlEscaping()
        .serializeNulls()
        .create()

    fun generateNonceHex(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytesToHex(bytes)
    }

    fun generateAesNonce(): ByteArray {
        val bytes = ByteArray(12)
        secureRandom.nextBytes(bytes)
        return bytes
    }

    fun generateX25519KeyPair(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(X25519.SCALAR_SIZE)
        X25519.generatePrivateKey(secureRandom, priv)
        val pub = ByteArray(X25519.POINT_SIZE)
        X25519.generatePublicKey(priv, 0, pub, 0)
        return priv to pub
    }

    fun x25519PublicFromPrivate(privRaw: ByteArray): ByteArray {
        require(privRaw.size == X25519.SCALAR_SIZE) { "X25519 private key must be 32 bytes" }
        val pub = ByteArray(X25519.POINT_SIZE)
        X25519.generatePublicKey(privRaw, 0, pub, 0)
        return pub
    }

    fun x25519SharedSecret(privRaw: ByteArray, peerPubRaw: ByteArray): ByteArray {
        require(privRaw.size == X25519.SCALAR_SIZE) { "X25519 private key must be 32 bytes" }
        require(peerPubRaw.size == X25519.POINT_SIZE) { "X25519 public key must be 32 bytes" }
        val shared = ByteArray(X25519.POINT_SIZE)
        X25519.scalarMult(privRaw, 0, peerPubRaw, 0, shared, 0)
        require(shared.any { it != 0.toByte() }) { "X25519 produced all-zero shared secret" }
        return shared
    }

    fun deriveAesKey(sharedSecret: ByteArray, epkRaw: ByteArray, serverPubRaw: ByteArray): ByteArray {
        require(sharedSecret.size == 32) { "sharedSecret must be 32 bytes" }
        require(epkRaw.size == 32) { "epkRaw must be 32 bytes" }
        require(serverPubRaw.size == 32) { "serverPubRaw must be 32 bytes" }
        val salt = ByteArray(64)
        System.arraycopy(epkRaw, 0, salt, 0, 32)
        System.arraycopy(serverPubRaw, 0, salt, 32, 32)

        val info = WireContract.HKDF_INFO.toByteArray(StandardCharsets.UTF_8)
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(sharedSecret, salt, info))
        val aesKey = ByteArray(32)
        hkdf.generateBytes(aesKey, 0, aesKey.size)
        return aesKey
    }

    fun buildAad(kid: String, timestampSec: Long, nonceHex: String): ByteArray {
        return "${WireContract.AAD_PREFIX}:$kid:$timestampSec:$nonceHex".toByteArray(StandardCharsets.UTF_8)
    }

    fun gzipCompress(plainBytes: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(plainBytes) }
        return baos.toByteArray()
    }

    fun gzipDecompress(gzBytes: ByteArray): ByteArray {
        return GZIPInputStream(ByteArrayInputStream(gzBytes)).use { it.readBytes() }
    }

    fun aes256GcmEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(key.size == 32) { "AES-256 key must be 32 bytes" }
        require(nonce.size == 12) { "AES-GCM nonce must be 12 bytes" }
        val cipher = GCMBlockCipher.newInstance(AESEngine.newInstance())
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        len += cipher.doFinal(out, len)
        return if (len == out.size) out else out.copyOf(len)
    }

    fun aes256GcmDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextWithTag: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(key.size == 32) { "AES-256 key must be 32 bytes" }
        require(nonce.size == 12) { "AES-GCM nonce must be 12 bytes" }
        require(ciphertextWithTag.size >= 16) { "Ciphertext too short to contain GCM tag" }
        val cipher = GCMBlockCipher.newInstance(AESEngine.newInstance())
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(ciphertextWithTag.size))
        var len = cipher.processBytes(ciphertextWithTag, 0, ciphertextWithTag.size, out, 0)
        len += cipher.doFinal(out, len)
        return if (len == out.size) out else out.copyOf(len)
    }

    fun encryptToEnvelope(
        plaintextUtf8: String,
        kid: String,
        serverPubRaw: ByteArray,
        timestampSec: Long,
        nonceHex: String,
        ephemeralPrivRaw: ByteArray? = null,
        aesNonceRaw: ByteArray? = null,
    ): WireEnvelope {
        val (ephPriv, ephPub) = if (ephemeralPrivRaw != null) {
            ephemeralPrivRaw to x25519PublicFromPrivate(ephemeralPrivRaw)
        } else {
            generateX25519KeyPair()
        }
        val aesNonce = aesNonceRaw ?: generateAesNonce()
        val shared = x25519SharedSecret(ephPriv, serverPubRaw)
        val aesKey = deriveAesKey(shared, ephPub, serverPubRaw)
        val aad = buildAad(kid, timestampSec, nonceHex)
        val compressed = gzipCompress(plaintextUtf8.toByteArray(StandardCharsets.UTF_8))
        val ctWithTag = aes256GcmEncrypt(aesKey, aesNonce, compressed, aad)

        return WireEnvelope(
            v = WireContract.VERSION,
            kid = kid,
            epk = b64uEncode(ephPub),
            nonce = b64uEncode(aesNonce),
            ct = b64uEncode(ctWithTag),
        )
    }

    fun decryptEnvelope(
        envelope: WireEnvelope,
        serverPrivRaw: ByteArray,
        timestampSec: Long,
        nonceHex: String,
    ): String {
        require(envelope.v == WireContract.VERSION) { "Unsupported envelope version: ${envelope.v}" }
        val serverPubRaw = x25519PublicFromPrivate(serverPrivRaw)
        val epkRaw = b64uDecode(envelope.epk)
        val aesNonce = b64uDecode(envelope.nonce)
        val ctWithTag = b64uDecode(envelope.ct)

        val shared = x25519SharedSecret(serverPrivRaw, epkRaw)
        val aesKey = deriveAesKey(shared, epkRaw, serverPubRaw)
        val aad = buildAad(envelope.kid, timestampSec, nonceHex)
        val gzPlain = aes256GcmDecrypt(aesKey, aesNonce, ctWithTag, aad)
        val plainBytes = gzipDecompress(gzPlain)
        return String(plainBytes, StandardCharsets.UTF_8)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return bytesToHex(digest)
    }

    fun computeHmacSignatureHex(
        hmacSecretBytes: ByteArray,
        timestampSec: Long,
        nonceHex: String,
        rawBodyBytes: ByteArray,
    ): String {
        val bodyHashHex = sha256Hex(rawBodyBytes)
        val signingString = "$timestampSec\n$nonceHex\n$bodyHashHex"
        val signingBytes = signingString.toByteArray(StandardCharsets.UTF_8)

        val hmac = HMac(SHA256Digest())
        hmac.init(KeyParameter(hmacSecretBytes))
        hmac.update(signingBytes, 0, signingBytes.size)
        val mac = ByteArray(hmac.macSize)
        hmac.doFinal(mac, 0)
        return bytesToHex(mac)
    }

    fun verifyHmacSignatureHex(
        hmacSecretBytes: ByteArray,
        timestampSec: Long,
        nonceHex: String,
        rawBodyBytes: ByteArray,
        providedSignatureHex: String,
    ): Boolean {
        val expected = computeHmacSignatureHex(hmacSecretBytes, timestampSec, nonceHex, rawBodyBytes)
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.US_ASCII),
            providedSignatureHex.trim().lowercase().toByteArray(StandardCharsets.US_ASCII),
        )
    }

    fun buildSignedEncryptedRequest(
        batchPayload: RawEventBatchPayload,
        kid: String,
        serverPubRaw: ByteArray,
        bearerToken: String,
        hmacSecretBytes: ByteArray,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
        nonceHex: String = generateNonceHex(),
        ephemeralPrivRaw: ByteArray? = null,
        aesNonceRaw: ByteArray? = null,
    ): SignedEncryptedRequest {
        val plaintextJson = gson.toJson(batchPayload)
        val envelope = encryptToEnvelope(
            plaintextUtf8 = plaintextJson,
            kid = kid,
            serverPubRaw = serverPubRaw,
            timestampSec = timestampSec,
            nonceHex = nonceHex,
            ephemeralPrivRaw = ephemeralPrivRaw,
            aesNonceRaw = aesNonceRaw,
        )
        val bodyUtf8 = gson.toJson(envelope)
        val bodyBytes = bodyUtf8.toByteArray(StandardCharsets.UTF_8)
        val signatureHex = computeHmacSignatureHex(hmacSecretBytes, timestampSec, nonceHex, bodyBytes)
        return SignedEncryptedRequest(
            bodyUtf8 = bodyUtf8,
            bodyBytes = bodyBytes,
            envelope = envelope,
            timestampSec = timestampSec,
            nonceHex = nonceHex,
            signatureHex = signatureHex,
            authorizationHeader = "Bearer ${bearerToken.trim()}",
        )
    }

    /**
     * Deterministic canonical 64-char SHA-256 event hash for lossless raw events.
     */
    fun computeCanonicalEventHash(
        source: String,
        appPkg: String,
        capturedAtMs: Long,
        rawPayload: String,
        attachmentBytes: ByteArray? = null,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("v1\n".toByteArray(StandardCharsets.UTF_8))
        md.update(source.trim().toByteArray(StandardCharsets.UTF_8))
        md.update('\n'.code.toByte())
        md.update(appPkg.trim().toByteArray(StandardCharsets.UTF_8))
        md.update('\n'.code.toByte())
        md.update(capturedAtMs.toString().toByteArray(StandardCharsets.UTF_8))
        md.update('\n'.code.toByte())
        md.update(rawPayload.toByteArray(StandardCharsets.UTF_8))
        if (attachmentBytes != null && attachmentBytes.isNotEmpty()) {
            md.update('\n'.code.toByte())
            md.update(attachmentBytes)
        }
        return bytesToHex(md.digest())
    }

    /**
     * Decodes a 32-byte key or HMAC secret represented as:
     * - 64-char hex string, OR
     * - base64url (with or without padding), OR
     * - standard base64 (with or without padding).
     */
    fun decodeKeyMaterial(encoded: String, expectedLen: Int? = 32): ByteArray {
        val trimmed = encoded.trim()
        require(trimmed.isNotEmpty()) { "Key material is empty" }

        val decoded = when {
            trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } ->
                hexToBytes(trimmed)
            else -> runCatching { b64uDecode(trimmed) }
                .recoverCatching { b64StdDecoder.decode(padBase64(trimmed)) }
                .getOrThrow()
        }
        if (expectedLen != null) {
            require(decoded.size == expectedLen) {
                "Expected $expectedLen-byte key material, got ${decoded.size} bytes"
            }
        }
        return decoded
    }

    /**
     * Decodes an HMAC secret string: supports 64-char hex, base64url/base64 (32+ bytes),
     * or falls back to raw UTF-8 bytes if a plain passphrase was manually entered.
     */
    fun decodeHmacSecret(secret: String): ByteArray {
        val trimmed = secret.trim()
        require(trimmed.isNotEmpty()) { "HMAC secret is empty" }
        if (trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return hexToBytes(trimmed)
        }
        val b64Attempt = runCatching { b64uDecode(trimmed) }
            .recoverCatching { b64StdDecoder.decode(padBase64(trimmed)) }
            .getOrNull()
        if (b64Attempt != null && b64Attempt.size == 32) {
            return b64Attempt
        }
        return trimmed.toByteArray(StandardCharsets.UTF_8)
    }

    fun b64uEncode(bytes: ByteArray): String = b64uEncoder.encodeToString(bytes)

    fun b64uDecode(input: String): ByteArray {
        val normalized = input.trim().replace('+', '-').replace('/', '_').trimEnd('=')
        return b64uDecoder.decode(normalized)
    }

    private fun padBase64(input: String): String {
        val mod = input.length % 4
        return if (mod == 0) input else input + "=".repeat(4 - mod)
    }

    fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Hex string length must be even" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character in key" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
