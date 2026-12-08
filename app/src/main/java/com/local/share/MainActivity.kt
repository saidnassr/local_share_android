package com.local.share

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class Peer(val id: String, val name: String, val os: String, val ip: String, val port: Int, var lastSeen: Long)

class MainActivity : AppCompatActivity() {
    private val discoveryPort = 45454
    private val peers = ConcurrentHashMap<String, Peer>()
    private var selectedPeer: Peer? = null
    @Volatile private var running = true

    private lateinit var badgeView: TextView
    private lateinit var peersContainer: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var progressCard: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var logText: TextView

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val peer = selectedPeer
        if (uri != null && peer != null) sendFile(uri, peer)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0F172A")
        window.navigationBarColor = Color.parseColor("#0F172A")

        setContentView(buildModernUi())
        startDiscovery()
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
            setPadding(dp(18), dp(20), dp(18), dp(18))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        val title = TextView(this).apply {
            text = "نقل الملفات المحلي"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        badgeView = TextView(this).apply {
            text = "● يبحث الآن"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            background = roundedBg("#064E3B", null, 20)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        header.addView(title)
        header.addView(badgeView)
        root.addView(header)

        progressCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", "#334155", 14)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        progressText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 0, 0, dp(8))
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
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(peersTitle)

        val peersScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.4f)
        }
        peersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        emptyView = TextView(this).apply {
            text = "جاري البحث عن أجهزة الكمبيوتر على نفس الشبكة...\nتأكد من تشغيل البرنامج على الكمبيوتر"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
            background = roundedBg("#1E293B", "#334155", 14)
            setPadding(dp(20), dp(32), dp(20), dp(32))
        }
        peersContainer.addView(emptyView)
        peersScroll.addView(peersContainer)
        root.addView(peersScroll)

        val logTitle = TextView(this).apply {
            text = "سجل النشاط"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(14), 0, dp(8))
        }
        root.addView(logTitle)

        val logScroll = ScrollView(this).apply {
            background = roundedBg("#0B1120", "#334155", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.8f)
        }
        logText = TextView(this).apply {
            text = "جاهز لنقل الملفات والنصوص..."
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        logScroll.addView(logText)
        root.addView(logScroll)

        return root
    }

    private fun createPeerCard(peer: Peer): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", "#334155", 14)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val nameTv = TextView(this).apply {
            text = "💻  ${peer.name}"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        val subTv = TextView(this).apply {
            text = "${peer.os} • ${peer.ip}"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(12))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val sendFileBtn = Button(this).apply {
            text = "إرسال ملف"
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#3B82F6", null, 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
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
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showSendTextDialog(peer) }
        }

        btnRow.addView(sendFileBtn)
        btnRow.addView(sendTextBtn)

        card.addView(nameTv)
        card.addView(subTv)
        card.addView(btnRow)
        return card
    }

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
                    setFixedLengthStreamingMode(bytes.size)
                }
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                conn.disconnect()
                if (code == 200) {
                    appendLog("💬 تم إرسال نص إلى ${peer.name} ✓")
                } else {
                    appendLog("فشل إرسال النص (رمز $code)")
                }
            } catch (e: Exception) {
                appendLog("خطأ أثناء إرسال النص: ${e.message}")
            }
        }
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        runOnUiThread {
            val current = logText.text.toString()
            logText.text = "[$ts] $msg\n$current"
        }
    }

    private fun startDiscovery() {
        thread {
            try {
                val socket = DatagramSocket(discoveryPort).apply { broadcast = true }
                val buf = ByteArray(1024)
                while (running) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val json = JSONObject(msg)
                    val id = json.optString("id")
                    if (id.isNotEmpty()) {
                        peers[id] = Peer(
                            id = id,
                            name = json.optString("name", "PC"),
                            os = json.optString("os", "Linux"),
                            ip = packet.address.hostAddress ?: "",
                            port = json.optInt("port", 8000),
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
                if (code == 200) {
                    appendLog("⬆ تم إرسال \"$fileName\" إلى ${peer.name} بنجاح ✓")
                } else {
                    appendLog("فشل الإرسال إلى ${peer.name} (رمز $code)")
                }
            } catch (e: Exception) {
                runOnUiThread { progressCard.visibility = View.GONE }
                appendLog("خطأ أثناء الإرسال: ${e.message}")
            }
        }
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}
