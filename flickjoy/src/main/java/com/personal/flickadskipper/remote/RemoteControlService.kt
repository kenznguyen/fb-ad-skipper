package com.personal.flickadskipper.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import com.personal.flickadskipper.FlickAdSkipperService
import com.personal.flickadskipper.MainActivity
import com.personal.flickadskipper.R
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Remote control cho riêng app FlickJoy.
 *
 * - Phát màn hình kiểu scrcpy: MediaProjection → VirtualDisplay → MediaCodec H264.
 *   Client đọc raw Annex-B H264 tại /stream?token=... (dùng ffplay -f h264).
 * - Ngoài ra phát MJPEG tại /mjpeg?token=... để xem trực tiếp bằng trình duyệt.
 * - API điều khiển: /api/status và /api/toggle (bật/tắt module FlickJoy, xem log/stats).
 *
 * Không can thiệp vào module game (com.personal.adskipper).
 */
class RemoteControlService : Service() {

    companion object {
        const val TAG = "FlickRemote"
        const val ACTION_START = "com.personal.flickadskipper.remote.START"
        const val ACTION_STOP = "com.personal.flickadskipper.remote.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        const val KEY_TOKEN = "remote_token"
        const val KEY_PORT = "remote_port"
        const val DEFAULT_PORT = 8765

        private const val NOTIFICATION_ID = 22
        private const val CHANNEL_ID = "flickjoy_remote"

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var localUrl = ""
            private set

        fun token(context: Context): String {
            val prefs = context.getSharedPreferences(
                FlickAdSkipperService.PREFS_NAME, Context.MODE_PRIVATE
            )
            var value = prefs.getString(KEY_TOKEN, null)
            if (value.isNullOrEmpty()) {
                value = UUID.randomUUID().toString().replace("-", "").take(12)
                prefs.edit().putString(KEY_TOKEN, value).apply()
            }
            return value
        }

        fun localIp(context: Context): String {
            try {
                @Suppress("DEPRECATION")
                val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val ip = wifi.connectionInfo.ipAddress
                if (ip != 0) {
                    return "%d.%d.%d.%d".format(
                        ip and 0xFF, (ip shr 8) and 0xFF, (ip shr 16) and 0xFF, (ip shr 24) and 0xFF
                    )
                }
            } catch (_: Exception) {
            }
            return try {
                val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
                var result = "127.0.0.1"
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addresses = iface.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val addr = addresses.nextElement()
                        if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                            result = addr.hostAddress ?: result
                        }
                    }
                }
                result
            } catch (_: Exception) {
                "127.0.0.1"
            }
        }
    }

    private enum class ClientKind { H264, MJPEG }

    private class Client(val socket: Socket, val out: OutputStream, val kind: ClientKind) {
        @Synchronized
        fun write(bytes: ByteArray) {
            if (socket.isClosed) return
            try {
                out.write(bytes)
                out.flush()
            } catch (_: Exception) {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    private lateinit var prefs: android.content.SharedPreferences
    private var notificationManager: NotificationManager? = null

    private var mediaProjection: MediaProjection? = null
    private var h264Display: VirtualDisplay? = null
    private var jpegDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var codec: MediaCodec? = null
    private var encoderThread: HandlerThread? = null
    private var jpegThread: HandlerThread? = null
    private var httpThread: Thread? = null
    private var serverSocket: ServerSocket? = null

    private val clients = CopyOnWriteArrayList<Client>()
    private var codecConfig: ByteArray? = null

    @Volatile
    private var latestJpeg: ByteArray? = null

    @Volatile
    private var lastJpegAt = 0L

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(FlickAdSkipperService.PREFS_NAME, Context.MODE_PRIVATE)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
        // Token được tạo sớm để MainActivity hiển thị link ngay cả khi service chưa chạy.
        token(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRemote(intent)
            ACTION_STOP -> {
                Log.i(TAG, "Yêu cầu tắt xem từ xa")
                stopRemote()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRemote(intent: Intent) {
        if (isRunning) {
            Log.i(TAG, "Remote đã chạy, bỏ qua lần bật lại")
            return
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = try {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
        } catch (_: Exception) {
            null
        }
        if (data == null) {
            Log.w(TAG, "Không có Intent kết quả MediaProjection")
            stopSelf()
            return
        }

        try {
            // Android 14+: phải là foreground service loại mediaProjection
            // TRƯỚC khi gọi getMediaProjection(), nếu không hệ thống từ chối.
            startForegroundNotification()
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = pm.getMediaProjection(resultCode, data)
            startCapture()
            startHttpServer()
            val port = prefs.getInt(KEY_PORT, DEFAULT_PORT)
            localUrl = "http://${localIp(this)}:$port/?token=${token(this)}"
            isRunning = true
            Log.i(TAG, "Remote sẵn sàng: $localUrl")
        } catch (e: Exception) {
            Log.w(TAG, "Không thể bật remote: ${e.message}")
            stopRemote()
        }
    }

    // ---------------------------------------------------------------------
    // Foreground + MediaProjection capture
    // ---------------------------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID, "FlickJoy xem từ xa", NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "Phát màn hình và nhận lệnh điều khiển từ xa"
        channel.enableVibration(false)
        try {
            notificationManager?.createNotificationChannel(channel)
        } catch (_: Exception) {
        }
    }

    private fun startForegroundNotification() {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("FlickJoy xem từ xa")
            .setContentText("Đang phát màn hình & nhận lệnh điều khiển")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground lỗi: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun realMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        return metrics
    }

    private fun startCapture() {
        val projection = mediaProjection ?: return
        val metrics = realMetrics()

        fun scaled(maxWidth: Int): Pair<Int, Int> {
            val scale = min(1f, maxWidth.toFloat() / metrics.widthPixels.coerceAtLeast(1))
            var w = (metrics.widthPixels * scale).roundToInt()
            var h = (metrics.heightPixels * scale).roundToInt()
            if (w % 2 != 0) w--
            if (h % 2 != 0) h--
            return Pair(w.coerceAtLeast(2), h.coerceAtLeast(2))
        }

        val (h264W, h264H) = scaled(960)
        val (mjpegW, mjpegH) = scaled(640)

        // H264: MediaCodec input surface → VirtualDisplay.
        encoderThread = HandlerThread("flick-h264").apply { start() }
        val surface = setupEncoder(h264W, h264H, encoderThread!!.looper)
        h264Display = projection.createVirtualDisplay(
            "flick-remote-h264",
            h264W, h264H, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, null
        )

        // MJPEG: ImageReader → JPEG frame → trình duyệt.
        jpegThread = HandlerThread("flick-mjpeg").apply { start() }
        imageReader = ImageReader.newInstance(mjpegW, mjpegH, android.graphics.ImageFormat.JPEG, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                latestJpeg = bytes
                lastJpegAt = System.currentTimeMillis()
            } finally {
                image.close()
            }
        }, Handler(jpegThread!!.looper))
        jpegDisplay = projection.createVirtualDisplay(
            "flick-remote-mjpeg",
            mjpegW, mjpegH, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun setupEncoder(width: Int, height: Int, looper: android.os.Looper): android.view.Surface {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 24)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                // Dùng input surface nên không cần xử lý buffer đầu vào.
            }

            override fun onOutputBufferAvailable(
                codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo
            ) {
                try {
                    val buffer = codec.getOutputBuffer(index) ?: return
                    if (info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buffer.get(bytes)
                        broadcastH264(bytes)
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.w(TAG, "H264 encoder lỗi: ${e.message}")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                codecConfig = extractCodecConfig(format)
                Log.i(TAG, "H264 codec config: ${codecConfig?.size ?: 0} bytes")
            }
        }, Handler(looper))
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()
        codec = encoder
        return inputSurface
    }

    private fun extractCodecConfig(format: MediaFormat): ByteArray? {
        val sps = format.getByteBuffer("csd-0") ?: return null
        val pps = format.getByteBuffer("csd-1")
        val out = ByteArrayOutputStream()
        listOfNotNull(sps, pps).forEach { buffer ->
            val copy = buffer.duplicate()
            copy.position(0)
            val bytes = ByteArray(copy.remaining())
            copy.get(bytes)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun broadcastH264(bytes: ByteArray) {
        clients.forEach { client ->
            if (client.kind == ClientKind.H264) client.write(bytes)
        }
    }

    // ---------------------------------------------------------------------
    // HTTP server: xem + điều khiển
    // ---------------------------------------------------------------------

    private fun startHttpServer() {
        val port = prefs.getInt(KEY_PORT, DEFAULT_PORT)
        httpThread = Thread {
            try {
                serverSocket = ServerSocket(port, 32, InetAddress.getByName("0.0.0.0"))
                Log.i(TAG, "HTTP server đang nghe cổng $port")
                while (!Thread.currentThread().isInterrupted) {
                    val socket = try {
                        serverSocket?.accept() ?: break
                    } catch (_: Exception) {
                        break
                    }
                    Thread { handleClient(socket) }.apply {
                        isDaemon = true
                        name = "flick-remote-client"
                        start()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "HTTP server lỗi: ${e.message}")
            }
        }.apply {
            isDaemon = true
            name = "flick-remote-http"
        }
        httpThread?.start()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val rawPath = parts.getOrNull(1) ?: "/"
            val queryAt = rawPath.indexOf('?')
            val path = if (queryAt >= 0) rawPath.substring(0, queryAt) else rawPath
            val params = if (queryAt >= 0) parseQuery(rawPath.substring(queryAt + 1)) else emptyMap()

            if (params["token"] != token(this)) {
                sendResponse(
                    socket, "401 Unauthorized", "text/plain; charset=utf-8",
                    "Token không đúng. Mở FlickJoy Ad Skipper để lấy link kèm token.".toByteArray(Charsets.UTF_8)
                )
                return
            }

            socket.soTimeout = 0
            when (path) {
                "/" -> sendResponse(socket, "200 OK", "text/html; charset=utf-8", htmlPage().toByteArray(Charsets.UTF_8))
                "/api/status" -> sendResponse(
                    socket, "200 OK", "application/json; charset=utf-8",
                    statusJson().toString().toByteArray(Charsets.UTF_8)
                )
                "/api/toggle" -> {
                    val enabled = params["enabled"]?.equals("true", ignoreCase = true) ?: !moduleEnabled()
                    prefs.edit().putBoolean(FlickAdSkipperService.KEY_SERVICE_ENABLED, enabled).apply()
                    val toggle = Intent(FlickAdSkipperService.ACTION_MODULE_TOGGLE)
                        .setPackage(packageName)
                        .putExtra(FlickAdSkipperService.EXTRA_MODULE_ENABLED, enabled)
                    sendBroadcast(toggle)
                    Log.i(TAG, "Toggle từ xa: enabled=$enabled (method=$method)")
                    val json = JSONObject().put("ok", true).put("enabled", enabled)
                    sendResponse(
                        socket, "200 OK", "application/json; charset=utf-8",
                        json.toString().toByteArray(Charsets.UTF_8)
                    )
                }
                "/stream" -> serveH264(socket)
                "/mjpeg" -> serveMjpeg(socket)
                else -> sendResponse(
                    socket, "404 Not Found", "text/plain; charset=utf-8",
                    "Không tìm thấy".toByteArray(Charsets.UTF_8)
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "Client đóng: ${e.message}")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        val result = HashMap<String, String>()
        query.split("&").forEach { pair ->
            val at = pair.indexOf('=')
            if (at > 0) {
                val key = URLDecoder.decode(pair.substring(0, at), "UTF-8")
                val value = URLDecoder.decode(pair.substring(at + 1), "UTF-8")
                result[key] = value
            }
        }
        return result
    }

    private fun sendResponse(socket: Socket, status: String, contentType: String, body: ByteArray) {
        val header = (
            "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        socket.getOutputStream().apply {
            write(header)
            write(body)
            flush()
        }
    }

    private fun serveH264(socket: Socket) {
        val out = socket.getOutputStream()
        out.write(
            "HTTP/1.1 200 OK\r\nContent-Type: video/h264\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII)
        )
        out.flush()
        codecConfig?.let { out.write(it); out.flush() }
        val client = Client(socket, out, ClientKind.H264)
        clients.add(client)
        try {
            while (!Thread.currentThread().isInterrupted && !socket.isClosed) {
                Thread.sleep(200)
            }
        } catch (_: InterruptedException) {
        } finally {
            clients.remove(client)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun serveMjpeg(socket: Socket) {
        val out = socket.getOutputStream()
        out.write((
            "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=--flickframe\r\n" +
            "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII))
        out.flush()
        val client = Client(socket, out, ClientKind.MJPEG)
        clients.add(client)
        try {
            while (!Thread.currentThread().isInterrupted && !socket.isClosed) {
                val frame = latestJpeg
                if (frame != null && System.currentTimeMillis() - lastJpegAt >= 80) {
                    val header = (
                        "--flickframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    client.write(header)
                    client.write(frame)
                    client.write("\r\n".toByteArray(Charsets.US_ASCII))
                    lastJpegAt = System.currentTimeMillis()
                } else {
                    Thread.sleep(20)
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            clients.remove(client)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun moduleEnabled(): Boolean =
        prefs.getBoolean(FlickAdSkipperService.KEY_SERVICE_ENABLED, true)

    // UserHandle.myUserId() là API ẩn; hashCode() của UserHandle trả về user id
    // (hữu ích để biết app đang chạy ở profile chính hay profile Shelter).
    private fun currentUserId(): Int = android.os.Process.myUserHandle().hashCode()

    private fun statusJson(): JSONObject = JSONObject().apply {
        put("moduleEnabled", moduleEnabled())
        put("skipCount", prefs.getInt(FlickAdSkipperService.KEY_SKIP_COUNT, 0))
        put("lastSkip", prefs.getString(FlickAdSkipperService.KEY_LAST_SKIP, "Chưa có") ?: "Chưa có")
        put("log", prefs.getString(FlickAdSkipperService.KEY_LOG, "") ?: "")
        put("user", currentUserId())
        put("stream", "/stream?token=${token(this@RemoteControlService)}")
        put("mjpeg", "/mjpeg?token=${token(this@RemoteControlService)}")
    }

    private fun htmlPage(): String {
        val token = token(this)
        return """
<!doctype html><html><head><meta charset="utf-8"><title>FlickJoy Remote</title>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{background:#121212;color:#eee;font-family:sans-serif;margin:12px}img{width:100%;border:1px solid #444}button{padding:8px 12px;margin:4px}</style>
</head><body>
<h2>🎬 FlickJoy Remote</h2>
<p>Module: <b id="state">…</b> · người dùng (profile): <b>${currentUserId()}</b></p>
<button onclick="toggle(true)">Bật module</button>
<button onclick="toggle(false)">Tắt module</button>
<p><img src="/mjpeg?token=$token" alt="Live screen"></p>
<pre id="log"></pre>
<script>
function toggle(on){fetch('/api/toggle?token=$token&enabled='+on).then(r=>r.json()).then(refresh)}
function refresh(){fetch('/api/status?token=$token').then(r=>r.json()).then(j=>{
  document.getElementById('state').textContent=j.moduleEnabled?'BẬT':'TẮT';
  document.getElementById('log').textContent=(j.log||'')+'\nLần cuối: '+j.lastSkip;
})}
refresh();setInterval(refresh,3000);
</script></body></html>
        """.trimIndent()
    }

    // ---------------------------------------------------------------------
    // Dọn dẹp
    // ---------------------------------------------------------------------

    private fun stopRemote() {
        isRunning = false
        localUrl = ""
        clients.forEach { try { it.socket.close() } catch (_: Exception) {} }
        clients.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        httpThread?.interrupt()
        httpThread = null

        try { h264Display?.release() } catch (_: Exception) {}
        h264Display = null
        try { jpegDisplay?.release() } catch (_: Exception) {}
        jpegDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        encoderThread?.quitSafely()
        encoderThread = null
        jpegThread?.quitSafely()
        jpegThread = null
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        stopRemote()
        super.onDestroy()
    }
}
