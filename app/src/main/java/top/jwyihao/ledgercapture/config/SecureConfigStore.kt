package top.jwyihao.ledgercapture.config

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import top.jwyihao.ledgercapture.crypto.PairingConfig
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto
import java.security.SecureRandom

data class IngestEndpointConfig(
    val primaryEndpoint: String,
    val backupEndpoint: String,
    val kid: String,
    val serverPublicKey: String,
    val bearerToken: String,
    val hmacSecret: String,
    val deviceId: String,
    val retentionDays: Int,
    val captureScreenshotOnTile: Boolean,
) {
    fun isConfigured(): Boolean {
        return primaryEndpoint.isNotBlank() &&
            kid.isNotBlank() &&
            serverPublicKey.isNotBlank() &&
            bearerToken.isNotBlank() &&
            hmacSecret.isNotBlank()
    }

    fun endpointCandidates(): List<String> = buildList {
        if (primaryEndpoint.isNotBlank()) add(primaryEndpoint.trim())
        if (backupEndpoint.isNotBlank() && backupEndpoint.trim() != primaryEndpoint.trim()) {
            add(backupEndpoint.trim())
        }
    }
}

/**
 * Encrypted configuration store backed by Android Keystore (`EncryptedSharedPreferences`)
 * with safe fallback when Keystore is unavailable in headless unit tests.
 */
class SecureConfigStore(context: Context) {

    private val prefs: SharedPreferences = createPrefs(context.applicationContext)

    fun loadConfig(): IngestEndpointConfig {
        return IngestEndpointConfig(
            primaryEndpoint = prefs.getString(KEY_PRIMARY_ENDPOINT, DEFAULT_PRIMARY_ENDPOINT).orEmpty(),
            backupEndpoint = prefs.getString(KEY_BACKUP_ENDPOINT, "").orEmpty(),
            kid = prefs.getString(KEY_KID, "").orEmpty(),
            serverPublicKey = prefs.getString(KEY_SERVER_PUB, "").orEmpty(),
            bearerToken = prefs.getString(KEY_BEARER_TOKEN, "").orEmpty(),
            hmacSecret = prefs.getString(KEY_HMAC_SECRET, "").orEmpty(),
            deviceId = getOrCreateDeviceId(),
            retentionDays = prefs.getInt(KEY_RETENTION_DAYS, DEFAULT_RETENTION_DAYS),
            captureScreenshotOnTile = prefs.getBoolean(KEY_CAPTURE_SCREENSHOT, true),
        )
    }

    fun saveConfig(
        primaryEndpoint: String,
        backupEndpoint: String,
        kid: String,
        serverPublicKey: String,
        bearerToken: String,
        hmacSecret: String,
        retentionDays: Int = DEFAULT_RETENTION_DAYS,
        captureScreenshotOnTile: Boolean = true,
    ) {
        prefs.edit {
            putString(KEY_PRIMARY_ENDPOINT, primaryEndpoint.trim())
            putString(KEY_BACKUP_ENDPOINT, backupEndpoint.trim())
            putString(KEY_KID, kid.trim())
            putString(KEY_SERVER_PUB, serverPublicKey.trim())
            putString(KEY_BEARER_TOKEN, bearerToken.trim())
            putString(KEY_HMAC_SECRET, hmacSecret.trim())
            putInt(KEY_RETENTION_DAYS, retentionDays.coerceIn(1, 90))
            putBoolean(KEY_CAPTURE_SCREENSHOT, captureScreenshotOnTile)
        }
    }

    fun importPairingJson(rawJson: String): Result<PairingConfig> {
        return PairingConfig.parseJson(rawJson).onSuccess { cfg ->
            val current = loadConfig()
            saveConfig(
                primaryEndpoint = cfg.primaryEndpoint,
                backupEndpoint = cfg.backupEndpoint.ifBlank { current.backupEndpoint },
                kid = cfg.kid,
                serverPublicKey = cfg.serverPublicKey,
                bearerToken = cfg.bearerToken,
                hmacSecret = cfg.hmacSecret,
                retentionDays = current.retentionDays,
                captureScreenshotOnTile = current.captureScreenshotOnTile,
            )
        }
    }

    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        val generated = "android-${WireEnvelopeCrypto.bytesToHex(bytes)}"
        prefs.edit { putString(KEY_DEVICE_ID, generated) }
        return generated
    }

    fun recordUploadSuccess(endpoint: String, accepted: Int, duplicates: Int, nowMs: Long = System.currentTimeMillis()) {
        prefs.edit {
            putLong(KEY_LAST_SUCCESS_MS, nowMs)
            putString(KEY_LAST_SUCCESS_SUMMARY, "$endpoint (accepted=$accepted, dup=$duplicates)")
            remove(KEY_LAST_ERROR)
            remove("payment_last_error")
        }
    }

    fun recordUploadError(message: String, nowMs: Long = System.currentTimeMillis()) {
        prefs.edit {
            putLong(KEY_LAST_ERROR_MS, nowMs)
            putString(KEY_LAST_ERROR, message.take(300))
        }
    }

    fun getLastSuccessMs(): Long = prefs.getLong(KEY_LAST_SUCCESS_MS, prefs.getLong("payment_last_success_ms", 0L))
    fun getLastSuccessSummary(): String = prefs.getString(KEY_LAST_SUCCESS_SUMMARY, prefs.getString("payment_last_success_summary", "")).orEmpty()
    fun getLastError(): String = prefs.getString(KEY_LAST_ERROR, prefs.getString("payment_last_error", "")).orEmpty()
    fun getLastErrorMs(): Long = prefs.getLong(KEY_LAST_ERROR_MS, prefs.getLong("payment_last_error_ms", 0L))

    fun getNotificationAppWhitelist(defaultValue: String): String {
        return prefs.getString(KEY_NOTIFICATION_APPS, null)?.takeIf { it.isNotBlank() } ?: defaultValue
    }

    fun isLoopbackBridgeEnabled(): Boolean = prefs.getBoolean(KEY_LOOPBACK_BRIDGE, false)

    fun setLoopbackBridgeEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_LOOPBACK_BRIDGE, enabled) }
    }

    fun isAutomaticCaptureEnabled(): Boolean = prefs.getBoolean("automatic_root_capture", true)

    fun setAutomaticCaptureEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("automatic_root_capture", enabled) }
    }

    companion object {
        private const val PREFS_NAME = "ledger_capture_secure_prefs"
        private const val FALLBACK_PREFS_NAME = "ledger_capture_fallback_prefs"

        const val DEFAULT_PRIMARY_ENDPOINT = "https://ingest.jwyihao.top/api/v1/raw-events"
        const val DEFAULT_RETENTION_DAYS = 7

        private const val KEY_PRIMARY_ENDPOINT = "primary_endpoint"
        private const val KEY_BACKUP_ENDPOINT = "backup_endpoint"
        private const val KEY_KID = "kid"
        private const val KEY_SERVER_PUB = "server_pub"
        private const val KEY_BEARER_TOKEN = "bearer_token"
        private const val KEY_HMAC_SECRET = "hmac_secret"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_CAPTURE_SCREENSHOT = "capture_screenshot"
        private const val KEY_NOTIFICATION_APPS = "notification_apps"
        private const val KEY_LOOPBACK_BRIDGE = "loopback_bridge"

        private const val KEY_LAST_SUCCESS_MS = "last_success_ms"
        private const val KEY_LAST_SUCCESS_SUMMARY = "last_success_summary"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_LAST_ERROR_MS = "last_error_ms"

        private fun createPrefs(context: Context): SharedPreferences {
            return runCatching {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            }.getOrElse {
                context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
            }
        }
    }
}
