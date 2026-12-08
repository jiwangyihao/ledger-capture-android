package top.jwyihao.ledgercapture.crypto

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/**
 * Lightweight CLI harness for automated Kotlin <-> Python cross-language wire contract tests.
 *
 * Usage:
 *   encrypt <input.json> <output.json>
 *   decrypt <input.json> <output.json>
 */
object WireInteropCli {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 3) { "Usage: WireInteropCli <encrypt|decrypt> <in.json> <out.json>" }
        val mode = args[0]
        val inFile = File(args[1])
        val outFile = File(args[2])
        val input = JsonParser.parseString(inFile.readText(Charsets.UTF_8)).asJsonObject

        when (mode) {
            "encrypt" -> {
                val plaintext = input.get("plaintext_utf8").asString
                val kid = input.get("kid").asString
                val serverPub = WireEnvelopeCrypto.decodeKeyMaterial(input.get("server_pub").asString, 32)
                val hmacSecret = WireEnvelopeCrypto.decodeHmacSecret(input.get("hmac_secret").asString)
                val bearer = input.get("bearer_token").asString
                val ts = input.get("timestamp").asLong
                val nonce = input.get("nonce").asString
                val ephPriv = input.get("ephemeral_priv")?.takeIf { !it.isJsonNull }?.asString
                    ?.let { WireEnvelopeCrypto.decodeKeyMaterial(it, 32) }
                val aesNonce = input.get("aes_nonce")?.takeIf { !it.isJsonNull }?.asString
                    ?.let { WireEnvelopeCrypto.decodeKeyMaterial(it, 12) }

                val envelope = WireEnvelopeCrypto.encryptToEnvelope(
                    plaintextUtf8 = plaintext,
                    kid = kid,
                    serverPubRaw = serverPub,
                    timestampSec = ts,
                    nonceHex = nonce,
                    ephemeralPrivRaw = ephPriv,
                    aesNonceRaw = aesNonce,
                )
                val bodyUtf8 = WireEnvelopeCrypto.gson.toJson(envelope)
                val bodyBytes = bodyUtf8.toByteArray(Charsets.UTF_8)
                val sigHex = WireEnvelopeCrypto.computeHmacSignatureHex(hmacSecret, ts, nonce, bodyBytes)

                val out = JsonObject().apply {
                    addProperty("raw_http_body_utf8", bodyUtf8)
                    add("envelope", WireEnvelopeCrypto.gson.toJsonTree(envelope))
                    add("headers", JsonObject().apply {
                        addProperty("Content-Type", "application/json")
                        addProperty(WireContract.HEADER_AUTHORIZATION, "Bearer $bearer")
                        addProperty(WireContract.HEADER_TIMESTAMP, ts.toString())
                        addProperty(WireContract.HEADER_NONCE, nonce)
                        addProperty(WireContract.HEADER_SIGNATURE, sigHex)
                    })
                }
                outFile.writeText(WireEnvelopeCrypto.gson.toJson(out), Charsets.UTF_8)
            }

            "decrypt" -> {
                val rawBody = input.get("raw_http_body_utf8").asString
                val serverPriv = WireEnvelopeCrypto.decodeKeyMaterial(input.get("server_priv").asString, 32)
                val hmacSecret = WireEnvelopeCrypto.decodeHmacSecret(input.get("hmac_secret").asString)
                val ts = input.get("timestamp").asLong
                val nonce = input.get("nonce").asString
                val sigHex = input.get("signature").asString

                val bodyBytes = rawBody.toByteArray(Charsets.UTF_8)
                val hmacOk = WireEnvelopeCrypto.verifyHmacSignatureHex(hmacSecret, ts, nonce, bodyBytes, sigHex)
                require(hmacOk) { "HMAC signature verification failed" }

                val envelope = WireEnvelopeCrypto.gson.fromJson(rawBody, WireEnvelope::class.java)
                val plaintext = WireEnvelopeCrypto.decryptEnvelope(envelope, serverPriv, ts, nonce)

                val out = JsonObject().apply {
                    addProperty("hmac_ok", hmacOk)
                    addProperty("plaintext_utf8", plaintext)
                }
                outFile.writeText(WireEnvelopeCrypto.gson.toJson(out), Charsets.UTF_8)
            }

            else -> error("Unknown mode: $mode")
        }
    }
}
