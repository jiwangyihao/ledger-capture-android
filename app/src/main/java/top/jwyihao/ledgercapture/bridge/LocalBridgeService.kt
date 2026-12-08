package top.jwyihao.ledgercapture.bridge

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.R
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Optional ultra-lightweight loopback-only (`127.0.0.1:52046`) HTTP bridge using stdlib ServerSocket.
 * Acts as a fallback for Android 11+ hooked apps whose package visibility blocks ContentProvider IPC.
 */
class LocalBridgeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var serverSocket: ServerSocket? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        if (serverSocket == null) {
            scope.launch { runServerLoop() }
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, LedgerCaptureApp.CHANNEL_BRIDGE)
            .setSmallIcon(R.drawable.ic_capture_tile)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.bridge_service_running))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private suspend fun runServerLoop() {
        runCatching {
            val ss = ServerSocket(
                HookBridgeContract.LOCAL_BRIDGE_PORT,
                16,
                InetAddress.getByName(HookBridgeContract.LOCAL_BRIDGE_HOST),
            )
            serverSocket = ss
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                scope.launch { handleClient(client) }
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 3000
            val input = BufferedInputStream(sock.getInputStream())
            val rawHeaderBytes = readUntilHeaderEnd(input) ?: return
            val headerText = String(rawHeaderBytes, Charsets.UTF_8)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty()
            val contentLength = lines
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull()
                ?: 0

            if (!requestLine.startsWith("POST /bridge/raw-event") || contentLength <= 0 || contentLength > MAX_IPC_BODY) {
                writeResponse(sock.getOutputStream(), 400, """{"ok":false}""")
                return
            }

            val body = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(body, offset, contentLength - offset)
                if (read <= 0) break
                offset += read
            }
            val bodyStr = String(body, 0, offset, Charsets.UTF_8)
            val obj = runCatching { JsonParser.parseString(bodyStr).asJsonObject }.getOrNull()
            if (obj == null) {
                writeResponse(sock.getOutputStream(), 400, """{"ok":false,"error":"bad_json"}""")
                return
            }

            val app = application as LedgerCaptureApp
            val hash = app.repository.enqueueRawEvent(
                source = obj.get(HookBridgeContract.EXTRA_SOURCE)?.asString.orEmpty(),
                appPkg = obj.get(HookBridgeContract.EXTRA_APP_PKG)?.asString.orEmpty(),
                rawPayload = obj.get(HookBridgeContract.EXTRA_RAW_PAYLOAD)?.asString.orEmpty(),
                capturedAtMs = obj.get(HookBridgeContract.EXTRA_CAPTURED_AT_MS)?.asLong ?: System.currentTimeMillis(),
                metaJson = obj.get(HookBridgeContract.EXTRA_META_JSON)?.asString ?: "{}",
            )
            writeResponse(sock.getOutputStream(), 200, """{"ok":true,"event_hash":"$hash"}""")
        }
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val out = ArrayList<Byte>(256)
        var matched = 0
        val marker = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size < 8192) {
            val b = input.read()
            if (b == -1) return null
            val byteVal = b.toByte()
            out.add(byteVal)
            matched = if (byteVal == marker[matched]) matched + 1 else if (byteVal == marker[0]) 1 else 0
            if (matched == 4) {
                return out.toByteArray()
            }
        }
        return null
    }

    private fun writeResponse(os: OutputStream, status: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        os.write(headers.toByteArray(Charsets.US_ASCII))
        os.write(bytes)
        os.flush()
    }

    override fun onDestroy() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 1042
        private const val MAX_IPC_BODY = 2 * 1024 * 1024
    }
}
