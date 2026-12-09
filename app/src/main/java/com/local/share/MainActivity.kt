package com.local.share

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class Peer(
    val id: String,
    val name: String,
    val os: String,
    val ip: String,
    val port: Int,
    val pinRequired: Boolean,
    var lastSeen: Long
)

class MainActivity : AppCompatActivity() {
    private val discoveryPort = 45454
    private val receiverPort = 8080
    private val selfId by lazy { "android_${Build.MODEL.replace(" ", "_")}_${System.identityHashCode(this)}" }
    private val peers = ConcurrentHashMap<String, Peer>()
    private var selectedPeer: Peer? = null
    @Volatile private var running = true
    private var serverSocket: ServerSocket? = null

    private lateinit var badgeView: TextView
    private lateinit var peersContainer: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var progressCard: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var logText: TextView

    private val prefs by lazy { getSharedPreferences("local_share_prefs", Context.MODE_PRIVATE) }
    private var deviceName: String
        get() = prefs.getString("device_name", Build.MODEL ?: "Android") ?: "Android"
        set(v) { prefs.edit().putString("device_name", v).apply() }

    private var appPin: String
        get() = prefs.getString("pin", "") ?: ""
        set(v) { prefs.edit().putString("pin", v).apply() }

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val peer = selectedPeer
        if (uri != null && peer != null) sendFile(uri, peer)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0F172A")
        window.navigationBarColor = Color.parseColor("#0F172A")

        setContentView(buildModernUi())
        startDiscoveryListener()
        startDiscoveryBroadcaster()
        startReceiverServer()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun buildModernUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }

        // الشريط العلوي
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        val title = TextView(this).apply {
            text = "نقل الملفات المحلي"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val settingsBtn = Button(this).apply {
            text = "⚙ إعدادات"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#E2E8F0"))
            background = roundedBg("#334155", null, 18)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)
            ).apply { marginEnd = dp(8) }
            setOnClickListener { showSettingsDialog() }
        }
        badgeView = TextView(this).apply {
            text = "● يبحث الآن"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            background = roundedBg("#064E3B", null, 20)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        header.addView(title)
        header.addView(settingsBtn)
        header.addView(badgeView)
        root.addView(header)

        // بطاقة التقدم
        progressCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", "#334155", 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        progressText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 0, 0, dp(6))
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        progressCard.addView(progressText)
        progressCard.addView(progressBar)
        root.addView(progressCard)

        val peersTitle = TextView(this).apply {
            text = "الأجهزة المتاحة على الشبكة"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(peersTitle)

        val peersScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.4f)
        }
        peersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        emptyView = TextView(this).apply {
            text = "جاري البحث عن الأجهزة على نفس الشبكة...\nتأكد من تشغيل البرنامج على الكمبيوتر"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
            background = roundedBg("#1E293B", "#334155", 14)
            setPadding(dp(20), dp(30), dp(20), dp(30))
        }
        peersContainer.addView(emptyView)
        peersScroll.addView(peersContainer)
        root.addView(peersScroll)

        val logTitle = TextView(this).apply {
            text = "سجل النشاط"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(12), 0, dp(6))
        }
        root.addView(logTitle)

        val logScroll = ScrollView(this).apply {
            background = roundedBg("#0B1120", "#334155", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.8f)
        }
        logText = TextView(this).apply {
            text = "جاهز للإرسال والاستقبال ($deviceName)..."
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        logScroll.addView(logText)
        root.addView(logScroll)

        return root
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), 0)
        }
        val nameLbl = TextView(this).apply { text = "اسم الهاتف على الشبكة:" }
        val nameEt = EditText(this).apply { setText(deviceName) }
        val pinLbl = TextView(this).apply {
            text = "رمز PIN (اختياري للحماية):"
            setPadding(0, dp(12), 0, 0)
        }
        val pinEt = EditText(this).apply {
            hint = "اتركه فارغاً بدون حماية"
            setText(appPin)
        }
        layout.addView(nameLbl)
        layout.addView(nameEt)
        layout.addView(pinLbl)
        layout.addView(pinEt)

        AlertDialog.Builder(this)
            .setTitle("إعدادات الجهاز")
            .setView(layout)
            .setPositiveButton("حفظ") { _, _ ->
                val newName = nameEt.text.toString().trim()
                if (newName.isNotEmpty()) deviceName = newName
                appPin = pinEt.text.toString().trim()
                val pinState = if (appPin.isNotEmpty()) "مفعّل 🔒" else "غير مفعّل"
                appendLog("✓ تم الحفظ — الاسم: $deviceName | PIN: $pinState")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun createPeerCard(peer: Peer): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", "#334155", 14)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val lock = if (peer.pinRequired) " 🔒" else ""
        val nameTv = TextView(this).apply {
            text = "💻  ${peer.name}$lock"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        val subTv = TextView(this).apply {
            text = "${peer.os} • ${peer.ip}"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(3), 0, dp(12))
        }

        val btnRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val sendFileBtn = Button(this).apply {
            text = "إرسال ملف"
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#3B82F6", null, 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
            setOnClickListener {
                selectedPeer = peer
                pickFile.launch(arrayOf("*/*"))
            }
        }

        val sendTextBtn = Button(this).apply {
            text = "إرسال نص"
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#10B981", null, 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
            setOnClickListener { showSendTextDialog(peer) }
        }

        btnRow1.addView(sendFileBtn)
        btnRow1.addView(sendTextBtn)

        val browseBtn = Button(this).apply {
            text = "📂 تصفح وتحميل ملفات ${peer.name}"
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#6366F1", null, 10)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42))
            setOnClickListener { fetchPeerFiles(peer) }
        }

        card.addView(nameTv)
        card.addView(subTv)
        card.addView(btnRow1)
        card.addView(browseBtn)
        return card
    }

    // ==========================================================
    // 1. تصفح وتحميل ملفات الكمبيوتر
    // ==========================================================
    private fun fetchPeerFiles(peer: Peer) {
        appendLog("📂 جاري جلب قائمة الملفات من ${peer.name}...")
        thread {
            try {
                val url = URL("http://${peer.ip}:${peer.port}/api/files")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    if (appPin.isNotEmpty()) setRequestProperty("X-Pin", appPin)
                }
                val code = conn.responseCode
                if (code == 401) {
                    conn.disconnect()
                    appendLog("🔒 رمز PIN غير متطابق! اضبط نفس الرمز من ⚙ إعدادات.")
                    return@thread
                }
                if (code != 200) {
                    conn.disconnect()
                    appendLog("✗ تعذر جلب الملفات (رمز $code)")
                    return@thread
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                conn.disconnect()
                val arr = JSONArray(body)
                val names = mutableListOf<String>()
                val labels = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val n = obj.getString("name")
                    val s = obj.optString("size", "")
                    names.add(n)
                    labels.add("$n  ($s)")
                }
                runOnUiThread {
                    if (names.isEmpty()) {
                        Toast.makeText(this, "المجلد المشترك فارغ حالياً", Toast.LENGTH_SHORT).show()
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("ملفات ${peer.name} (اضغط للتحميل)")
                            .setItems(labels.toTypedArray()) { _, which ->
                                downloadFileFromPeer(peer, names[which])
                            }
                            .setNegativeButton("إغلاق", null)
                            .show()
                    }
                }
            } catch (e: Exception) {
                appendLog("✗ خطأ في جلب الملفات: ${e.message}")
            }
        }
    }

    private fun downloadFileFromPeer(peer: Peer, fileName: String) {
        runOnUiThread {
            progressCard.visibility = View.VISIBLE
            progressBar.progress = 0
            progressText.text = "جاري تحميل: $fileName..."
        }
        thread {
            try {
                val encoded = URLEncoder.encode(fileName, "UTF-8")
                val url = URL("http://${peer.ip}:${peer.port}/download?name=$encoded")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    if (appPin.isNotEmpty()) setRequestProperty("X-Pin", appPin)
                }
                if (conn.responseCode != 200) {
                    val code = conn.responseCode
                    conn.disconnect()
                    runOnUiThread { progressCard.visibility = View.GONE }
                    appendLog("✗ فشل تحميل $fileName (رمز $code)")
                    return@thread
                }
                val totalSize = conn.contentLengthLong
                saveStreamToDownloads(fileName, conn.inputStream, totalSize) { pct ->
                    runOnUiThread {
                        progressBar.progress = pct
                        progressText.text = "جاري تحميل: $fileName ($pct%)"
                    }
                }
                conn.disconnect()
                runOnUiThread {
                    progressCard.visibility = View.GONE
                    Toast.makeText(this, "تم حفظ $fileName في Downloads/LocalShare", Toast.LENGTH_SHORT).show()
                }
                appendLog("⬇ تم تحميل \"$fileName\" في Downloads/LocalShare ✓")
            } catch (e: Exception) {
                runOnUiThread { progressCard.visibility = View.GONE }
                appendLog("✗ خطأ أثناء التحميل: ${e.message}")
            }
        }
    }

    private fun saveStreamToDownloads(
        fileName: String,
        input: InputStream,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)? = null
    ) {
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "file_${System.currentTimeMillis()}" }
        val buffer = ByteArray(65536)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LocalShare")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("تعذر إنشاء الملف في التنزيلات")
            contentResolver.openOutputStream(uri)?.use { out ->
                copyWithLimit(input, out, expectedBytes, buffer, onProgress)
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } else {
            val baseDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            val dir = File(baseDir, "LocalShare").apply { mkdirs() }
            val outFile = File(dir, safeName)
            FileOutputStream(outFile).use { out ->
                copyWithLimit(input, out, expectedBytes, buffer, onProgress)
            }
        }
    }

    private fun copyWithLimit(
        input: InputStream,
        output: OutputStream,
        expectedBytes: Long,
        buffer: ByteArray,
        onProgress: ((Int) -> Unit)?
    ) {
        var copied = 0L
        if (expectedBytes > 0) {
            var remaining = expectedBytes
            while (remaining > 0) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val n = input.read(buffer, 0, toRead)
                if (n <= 0) break
                output.write(buffer, 0, n)
                remaining -= n
                copied += n
                onProgress?.invoke(((copied * 100) / expectedBytes).toInt())
            }
        } else {
            var n: Int
            while (input.read(buffer).also { n = it } != -1) {
                output.write(buffer, 0, n)
                copied += n
            }
        }
    }

    // ==========================================================
    // 2. خادم الاستقبال المباشر على الهاتف (استقبال ملفات ونصوص من الكمبيوتر)
    // ==========================================================
    private fun startReceiverServer() {
        thread {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(receiverPort))
                }
                serverSocket = srv
                while (running) {
                    val client = try { srv.accept() } catch (_: Exception) { break }
                    thread { handleIncomingClient(client) }
                }
            } catch (e: Exception) {
                appendLog("ملاحظة خادم الاستقبال: ${e.message}")
            }
        }
    }

    private fun readHeaderLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("UTF-8")
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            baos.write(b)
        }
    }

    private fun sendHttpResponse(out: OutputStream, status: String, body: String = "{\"status\":\"ok\"}") {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    private fun handleIncomingClient(socket: Socket) {
        socket.use { s ->
            try {
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()
                val reqLine = readHeaderLine(input) ?: return
                val parts = reqLine.split(" ")
                if (parts.size < 2) return
                val fullPath = parts[1]
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readHeaderLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.US)] = line.substring(idx + 1).trim()
                    }
                }

                val expectedPin = appPin
                if (expectedPin.isNotEmpty() && headers["x-pin"] != expectedPin) {
                    sendHttpResponse(output, "401 Unauthorized", "{\"error\":\"invalid_pin\"}")
                    appendLog("🔒 تم رفض طلب وارد برمز PIN غير صحيح")
                    return
                }

                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                val pathOnly = fullPath.substringBefore('?')

                if (pathOnly == "/text") {
                    val baos = ByteArrayOutputStream()
                    copyWithLimit(input, baos, contentLength, ByteArray(8192), null)
                    val receivedText = baos.toString("UTF-8")
                    runOnUiThread {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("LocalShare", receivedText))
                        Toast.makeText(this, "تم استلام نص ونسخه للحافظة", Toast.LENGTH_SHORT).show()
                    }
                    appendLog("💬 نص مستلم (نُسخ للحافظة):\n$receivedText")
                    sendHttpResponse(output, "200 OK")
                } else if (pathOnly == "/upload") {
                    val query = fullPath.substringAfter('?', "")
                    val rawName = query.split("&")
                        .firstOrNull { it.startsWith("name=") }
                        ?.substringAfter("name=") ?: "received_file"
                    val fileName = URLDecoder.decode(rawName, "UTF-8")
                    runOnUiThread {
                        progressCard.visibility = View.VISIBLE
                        progressBar.progress = 0
                        progressText.text = "جاري استقبال: $fileName..."
                    }
                    saveStreamToDownloads(fileName, input, contentLength) { pct ->
                        runOnUiThread {
                            progressBar.progress = pct
                            progressText.text = "جاري استقبال: $fileName ($pct%)"
                        }
                    }
                    runOnUiThread {
                        progressCard.visibility = View.GONE
                        Toast.makeText(this, "تم استلام $fileName في Downloads/LocalShare", Toast.LENGTH_SHORT).show()
                    }
                    appendLog("⬇ تم استلام \"$fileName\" وحفظه في Downloads/LocalShare ✓")
                    sendHttpResponse(output, "200 OK")
                } else {
                    sendHttpResponse(output, "404 Not Found", "{\"error\":\"not_found\"}")
                }
            } catch (e: Exception) {
                runOnUiThread { progressCard.visibility = View.GONE }
                appendLog("✗ خطأ أثناء الاستقبال: ${e.message}")
            }
        }
    }

    // ==========================================================
    // 3. إرسال النصوص والملفات للكمبيوتر
    // ==========================================================
    private fun showSendTextDialog(peer: Peer) {
        val input = EditText(this).apply {
            hint = "اكتب أو الصق النص أو الرابط هنا..."
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("إرسال نص إلى ${peer.name}")
            .setView(container)
            .setPositiveButton("إرسال") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) sendText(text, peer)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun sendText(text: String, peer: Peer) {
        thread {
            try {
                val url = URL("http://${peer.ip}:${peer.port}/text")
                val bytes = text.toByteArray(Charsets.UTF_8)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                    if (appPin.isNotEmpty()) setRequestProperty("X-Pin", appPin)
                    setFixedLengthStreamingMode(bytes.size)
                }
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                conn.disconnect()
                when (code) {
                    200 -> appendLog("💬 تم إرسال نص إلى ${peer.name} ✓")
                    401 -> appendLog("🔒 فشل إرسال النص: رمز PIN غير متطابق")
                    else -> appendLog("✗ فشل إرسال النص (رمز $code)")
                }
            } catch (e: Exception) {
                appendLog("✗ خطأ أثناء إرسال النص: ${e.message}")
            }
        }
    }

    private fun sendFile(uri: Uri, peer: Peer) {
        val (fileName, totalSize) = getFileInfo(uri)
        runOnUiThread {
            progressCard.visibility = View.VISIBLE
            progressBar.progress = 0
            progressText.text = "جاري إرسال: $fileName..."
        }
        thread {
            try {
                val encoded = URLEncoder.encode(fileName, "UTF-8")
                val url = URL("http://${peer.ip}:${peer.port}/upload?name=$encoded")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    if (appPin.isNotEmpty()) setRequestProperty("X-Pin", appPin)
                    if (totalSize > 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(65536)
                }
                var sent = 0L
                val buffer = ByteArray(65536)
                contentResolver.openInputStream(uri)?.use { input ->
                    conn.outputStream.use { output ->
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            sent += bytesRead
                            if (totalSize > 0) {
                                val pct = ((sent * 100) / totalSize).toInt()
                                runOnUiThread {
                                    progressBar.progress = pct
                                    progressText.text = "جاري إرسال: $fileName ($pct%)"
                                }
                            }
                        }
                    }
                }
                val code = conn.responseCode
                conn.disconnect()
                runOnUiThread { progressCard.visibility = View.GONE }
                when (code) {
                    200 -> appendLog("⬆ تم إرسال \"$fileName\" إلى ${peer.name} ✓")
                    401 -> appendLog("🔒 فشل الإرسال: رمز PIN غير متطابق")
                    else -> appendLog("✗ فشل الإرسال إلى ${peer.name} (رمز $code)")
                }
            } catch (e: Exception) {
                runOnUiThread { progressCard.visibility = View.GONE }
                appendLog("✗ خطأ أثناء الإرسال: ${e.message}")
            }
        }
    }

    // ==========================================================
    // 4. الاكتشاف المتبادل على الشبكة (UDP Broadcast + Listener)
    // ==========================================================
    private fun startDiscoveryBroadcaster() {
        thread {
            try {
                val socket = DatagramSocket().apply { broadcast = true }
                val dest = InetAddress.getByName("255.255.255.255")
                while (running) {
                    val payload = JSONObject().apply {
                        put("id", selfId)
                        put("name", deviceName)
                        put("os", "Android")
                        put("port", receiverPort)
                        put("pin_required", appPin.isNotEmpty())
                    }.toString().toByteArray(Charsets.UTF_8)
                    try {
                        socket.send(DatagramPacket(payload, payload.size, dest, discoveryPort))
                    } catch (_: Exception) {}
                    Thread.sleep(2000)
                }
                socket.close()
            } catch (_: Exception) {}
        }
    }

    private fun startDiscoveryListener() {
        thread {
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(discoveryPort))
                }
                val buf = ByteArray(2048)
                while (running) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val json = JSONObject(msg)
                    val id = json.optString("id")
                    if (id.isNotEmpty() && id != selfId) {
                        peers[id] = Peer(
                            id = id,
                            name = json.optString("name", "PC"),
                            os = json.optString("os", "Linux"),
                            ip = packet.address.hostAddress ?: "",
                            port = json.optInt("port", 8000),
                            pinRequired = json.optBoolean("pin_required", false),
                            lastSeen = System.currentTimeMillis()
                        )
                        updateUiList()
                    }
                }
                socket.close()
            } catch (e: Exception) {
                appendLog("خطأ في الشبكة: ${e.message}")
            }
        }
    }

    private fun updateUiList() {
        val now = System.currentTimeMillis()
        peers.entries.removeIf { now - it.value.lastSeen > 8000 }
        val list = peers.values.toList()
        runOnUiThread {
            peersContainer.removeAllViews()
            if (list.isEmpty()) {
                peersContainer.addView(emptyView)
                badgeView.text = "● يبحث الآن"
            } else {
                badgeView.text = "● متصل (${list.size})"
                list.forEach { peersContainer.addView(createPeerCard(it)) }
            }
        }
    }

    private fun getFileInfo(uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
            if (c.moveToFirst()) {
                if (nameIdx >= 0) name = c.getString(nameIdx)
                if (sizeIdx >= 0) size = c.getLong(sizeIdx)
            }
        }
        return Pair(name, size)
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        runOnUiThread {
            val current = logText.text.toString()
            logText.text = "[$ts] $msg\n$current"
        }
    }

    override fun onDestroy() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
