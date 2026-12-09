package top.jwyihao.ledgercapture.crypto

/**
 * Constants for Wire Contract v1 shared identically with personal-ledger (Python).
 */
object WireContract {
    const val VERSION: Int = 1
    const val HKDF_INFO: String = "personal-ledger-raw-ingest-v1"
    const val AAD_PREFIX: String = "v1"

    const val HEADER_AUTHORIZATION: String = "Authorization"
    const val HEADER_TIMESTAMP: String = "X-Timestamp"
    const val HEADER_NONCE: String = "X-Nonce"
    const val HEADER_SIGNATURE: String = "X-Signature"

    const val MAX_EVENTS_PER_BATCH: Int = 50
    const val DEFAULT_BATCH_SIZE: Int = 30
    /** Keep request body safely under 1.5 MiB for ESA / EdgeOne CDN WAF friendliness (server limit 2 MiB). */
    const val SAFE_MAX_BODY_BYTES: Int = 1_500_000

    const val SOURCE_AUTO_HOOK = "auto_hook"
    const val SOURCE_NOTIFICATION = "notification"
    const val SOURCE_SMS = "sms"
    const val SOURCE_UI_TREE = "ui_tree"
    const val SOURCE_SCREENSHOT = "screenshot"
    const val SOURCE_PAYMENT_NOTIFICATION = "payment_notification"

    val VALID_SOURCES: Set<String> = setOf(
        SOURCE_AUTO_HOOK,
        SOURCE_NOTIFICATION,
        SOURCE_SMS,
        SOURCE_UI_TREE,
        SOURCE_SCREENSHOT,
        SOURCE_PAYMENT_NOTIFICATION,
    )
}
