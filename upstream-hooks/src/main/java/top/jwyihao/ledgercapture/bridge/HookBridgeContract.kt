package top.jwyihao.ledgercapture.bridge

/**
 * IPC contract shared between LSPosed hooks running inside target processes
 * (android, com.android.phone, com.tencent.mm, com.eg.android.AlipayGphone)
 * and the host LedgerCapture app process.
 */
object HookBridgeContract {
    const val HOST_PACKAGE = "top.jwyihao.ledgercapture"
    const val PROVIDER_AUTHORITY = "$HOST_PACKAGE.bridge"
    const val PROVIDER_URI = "content://$PROVIDER_AUTHORITY"

    const val METHOD_INGEST_RAW_EVENT = "ingest_raw_event"
    const val METHOD_GET_SETTING = "get_setting"
    const val METHOD_PING = "ping"
    const val METHOD_GET_CAPTURE_STATE = "get_capture_state"
    const val METHOD_ORDER_TREE = "capture_order_tree"
    const val METHOD_ROOT_HEARTBEAT = "root_heartbeat"
    const val EXTRA_ENABLED = "enabled"
    const val EXTRA_HOST_UID = "host_uid"
    const val EXTRA_SCREEN_SAMPLED_NS = "screen_sampled_ns"
    const val EXTRA_SCREEN_AVAILABLE = "screen_available"
    const val EXTRA_NODE_COUNT = "node_count"

    const val EXTRA_SOURCE = "source"
    const val EXTRA_APP_PKG = "app_pkg"
    const val EXTRA_RAW_PAYLOAD = "raw_payload"
    const val EXTRA_CAPTURED_AT_MS = "captured_at_ms"
    const val EXTRA_META_JSON = "meta_json"

    const val EXTRA_SETTING_KEY = "setting_key"
    const val EXTRA_SETTING_DEFAULT = "setting_default"
    const val EXTRA_SETTING_VALUE = "setting_value"

    const val RESULT_OK = "ok"
    const val RESULT_EVENT_HASH = "event_hash"
    const val RESULT_ERROR = "error"

    /** Loopback fallback port used if Android 11+ package visibility hides ContentProvider. */
    const val LOCAL_BRIDGE_HOST = "127.0.0.1"
    const val LOCAL_BRIDGE_PORT = 52046
    const val LOCAL_BRIDGE_BASE_URL = "http://$LOCAL_BRIDGE_HOST:$LOCAL_BRIDGE_PORT"
}
