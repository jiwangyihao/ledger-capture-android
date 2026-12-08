package top.jwyihao.ledgercapture.crypto

import com.google.gson.JsonParser

/**
 * Parses server-exported pairing JSON (from `personal-ledger ingest-export-pairing`)
 * for one-tap configuration import without manual key entry.
 *
 * Canonical Track A schema:
 * ```json
 * {
 *   "v": 1,
 *   "endpoint": "https://ingest.jwyihao.top/api/v1/raw-events",
 *   "kid": "k20261208-...",
 *   "bearer_token": "...",
 *   "hmac_secret_b64u": "...",
 *   "server_pub_b64u": "..."
 * }
 * ```
 */
data class PairingConfig(
    val primaryEndpoint: String,
    val backupEndpoint: String = "",
    val kid: String,
    val serverPublicKey: String,
    val bearerToken: String,
    val hmacSecret: String,
) {
    fun validate(): Result<Unit> = runCatching {
        require(primaryEndpoint.startsWith("https://") || primaryEndpoint.startsWith("http://")) {
            "Primary endpoint must start with https:// (or http:// for local testing)"
        }
        if (backupEndpoint.isNotBlank()) {
            require(backupEndpoint.startsWith("https://") || backupEndpoint.startsWith("http://")) {
                "Backup endpoint must start with https:// or http://"
            }
        }
        require(kid.isNotBlank()) { "Server key ID (kid) is required" }
        require(bearerToken.isNotBlank()) { "Bearer token is required" }
        WireEnvelopeCrypto.decodeKeyMaterial(serverPublicKey, expectedLen = 32)
        require(WireEnvelopeCrypto.decodeHmacSecret(hmacSecret).isNotEmpty()) {
            "HMAC secret is required"
        }
    }

    companion object {
        fun parseJson(rawJson: String): Result<PairingConfig> = runCatching {
            val root = JsonParser.parseString(rawJson.trim())
            require(root.isJsonObject) { "Pairing payload must be a JSON object" }
            val obj = root.asJsonObject

            fun firstString(vararg keys: String): String {
                for (k in keys) {
                    val elem = obj.get(k)
                    if (elem != null && elem.isJsonPrimitive) {
                        val v = elem.asString.trim()
                        if (v.isNotEmpty()) return v
                    }
                }
                return ""
            }

            val cfg = PairingConfig(
                primaryEndpoint = firstString("endpoint", "endpoint_url", "primary_endpoint", "primary_url"),
                backupEndpoint = firstString("backup_endpoint", "backup_endpoint_url", "backup_url"),
                kid = firstString("kid", "key_id", "server_kid"),
                serverPublicKey = firstString(
                    "server_pub_b64u",
                    "server_public_key_b64",
                    "server_pub_hex",
                    "server_public_key",
                    "x25519_public_key",
                ),
                bearerToken = firstString("bearer_token", "token"),
                hmacSecret = firstString("hmac_secret_b64u", "hmac_secret_hex", "hmac_secret"),
            )
            cfg.validate().getOrThrow()
            cfg
        }
    }
}
