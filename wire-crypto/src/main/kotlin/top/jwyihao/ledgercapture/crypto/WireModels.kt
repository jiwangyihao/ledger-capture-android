package top.jwyihao.ledgercapture.crypto

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

/**
 * Single lossless raw event inside the decrypted batch payload.
 */
data class RawEventWireItem(
    @SerializedName("event_hash") val eventHash: String,
    @SerializedName("source") val source: String,
    @SerializedName("app_pkg") val appPkg: String,
    @SerializedName("captured_at_ms") val capturedAtMs: Long,
    @SerializedName("raw_payload") val rawPayload: String,
    @SerializedName("meta") val meta: JsonObject = JsonObject(),
    @SerializedName("attachment_b64") val attachmentB64: String? = null,
    @SerializedName("attachment_mime") val attachmentMime: String? = null,
)

/**
 * Plaintext JSON structure (gzip-compressed prior to AES-256-GCM encryption).
 */
data class RawEventBatchPayload(
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("sent_at_ms") val sentAtMs: Long,
    @SerializedName("events") val events: List<RawEventWireItem>,
)

/**
 * Outer JSON wire envelope transmitted over HTTPS POST.
 */
data class WireEnvelope(
    @SerializedName("v") val v: Int = WireContract.VERSION,
    @SerializedName("kid") val kid: String,
    @SerializedName("epk") val epk: String,
    @SerializedName("nonce") val nonce: String,
    @SerializedName("ct") val ct: String,
)

/**
 * Complete signed HTTP request ready to transmit via OkHttp.
 */
data class SignedEncryptedRequest(
    val bodyUtf8: String,
    val bodyBytes: ByteArray,
    val envelope: WireEnvelope,
    val timestampSec: Long,
    val nonceHex: String,
    val signatureHex: String,
    val authorizationHeader: String,
) {
    fun headersMap(): Map<String, String> = linkedMapOf(
        WireContract.HEADER_AUTHORIZATION to authorizationHeader,
        WireContract.HEADER_TIMESTAMP to timestampSec.toString(),
        WireContract.HEADER_NONCE to nonceHex,
        WireContract.HEADER_SIGNATURE to signatureHex,
    )
}

/**
 * Parsed server ingest response supporting both Track A count responses
 * (`{"ok": true, "accepted": 2, "duplicates": 1, "event_ids": [1, 2]}`)
 * and optional hash-list responses.
 */
data class IngestResponse(
    val ok: Boolean,
    val acceptedCount: Int,
    val duplicateCount: Int,
    val acceptedHashes: Set<String>,
    val duplicateHashes: Set<String>,
    val error: String?,
) {
    companion object {
        fun parse(json: JsonElement?): IngestResponse {
            if (json == null || !json.isJsonObject) {
                return IngestResponse(false, 0, 0, emptySet(), emptySet(), "invalid_json")
            }
            val obj = json.asJsonObject
            val ok = obj.get("ok")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            val error = obj.get("error")?.takeIf { it.isJsonPrimitive }?.asString

            var acceptedCount = 0
            val acceptedHashes = mutableSetOf<String>()
            obj.get("accepted")?.let { elem ->
                when {
                    elem.isJsonPrimitive && elem.asJsonPrimitive.isNumber -> acceptedCount = elem.asInt
                    elem.isJsonArray -> {
                        elem.asJsonArray.forEach { if (it.isJsonPrimitive) acceptedHashes.add(it.asString.lowercase()) }
                        acceptedCount = acceptedHashes.size
                    }
                }
            }

            var duplicateCount = 0
            val duplicateHashes = mutableSetOf<String>()
            obj.get("duplicates")?.let { elem ->
                when {
                    elem.isJsonPrimitive && elem.asJsonPrimitive.isNumber -> duplicateCount = elem.asInt
                    elem.isJsonArray -> {
                        elem.asJsonArray.forEach { if (it.isJsonPrimitive) duplicateHashes.add(it.asString.lowercase()) }
                        duplicateCount = duplicateHashes.size
                    }
                }
            }

            return IngestResponse(
                ok = ok,
                acceptedCount = acceptedCount,
                duplicateCount = duplicateCount,
                acceptedHashes = acceptedHashes,
                duplicateHashes = duplicateHashes,
                error = error,
            )
        }
    }
}
