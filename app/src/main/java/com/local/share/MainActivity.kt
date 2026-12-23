package com.local.share

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.Deflater
import android.provider.DocumentsContract
import android.view.DragEvent
import android.view.DragAndDropPermissions
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

data class ReceivedFile(val name: String, val uri: Uri, val isFolder: Boolean = false)

class MainActivity : AppCompatActivity() {
    private val discoveryPort = 45454
    private val receiverPort = 8080
    private val peers = ConcurrentHashMap<String, Peer>()
    private val peerPins = ConcurrentHashMap<String, String>()
    private val receivedFiles = mutableListOf<ReceivedFile>()
    private var selectedPeer: Peer? = null
    private var selectedPeerPin: String = ""
    @Volatile private var running = true
    @Volatile private var cancelTransfer = false
    @Volatile private var activeConnection: HttpURLConnection? = null
    @Volatile private var activeIncomingSocket: Socket? = null
    @Volatile private var activePeerIp: String? = null
    @Volatile private var activePeerPort: Int = 0
    @Volatile private var activePeerPin: String = ""
    private var serverSocket: ServerSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private lateinit var badgeView: TextView
    private lateinit var peersContainer: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var progressCard: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var recentFileCard: LinearLayout
    private lateinit var recentFileName: TextView
    private lateinit var recentListBtn: Button
    private lateinit var dropBanner: TextView
    private lateinit var logText: TextView
    private val dragPermissions = mutableListOf<DragAndDropPermissions>()

    private val prefs by lazy { getSharedPreferences("local_share_prefs", Context.MODE_PRIVATE) }

    private val selfId: String
        get() {
            var id = prefs.getString("self_id", null)
            if (id == null) {
                id = "android_${UUID.randomUUID().toString().take(8)}"
                prefs.edit().putString("self_id", id).apply()
            }
            return id
        }

    private var deviceName: String
        get() = prefs.getString("device_name", Build.MODEL ?: "Android") ?: "Android"
        set(v) { prefs.edit().putString("device_name", v).apply() }

    private var appPin: String
        get() = prefs.getString("pin", "") ?: ""
        set(v) { prefs.edit().putString("pin", v).apply() }

    private fun getTrustedDevices(): MutableMap<String, String> {
        val map = mutableMapOf<String, String>()
        val raw = prefs.getString("trusted_devices", "{}") ?: "{}"
        try {
            val obj = JSONObject(raw)
            obj.keys().forEach { k -> map[k] = obj.optString(k, k) }
        } catch (_: Exception) {}
        return map
    }

    private fun saveTrustedDevices(map: Map<String, String>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString("trusted_devices", obj.toString()).apply()
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        val peer = selectedPeer
        if (uris.isNotEmpty() && peer != null) sendFiles(uris, peer, selectedPeerPin)
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
        val peer = selectedPeer
        if (treeUri != null && peer != null) sendFolder(treeUri, peer, selectedPeerPin)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0F172A")
        window.navigationBarColor = Color.parseColor("#0F172A")

        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("LocalShareLock").apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (_: Exception) {}

        setContentView(buildModernUi())
        startDiscoveryListener()
        startDiscoveryBroadcaster()
        startReceiverServer()
        checkForUpdates(silent = true)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "غير معروف"
        val units = arrayOf("B", "KB", "MB", "GB")
        var v = bytes.toDouble()
        var idx = 0
        while (v >= 1024 && idx < units.lastIndex) {
            v /= 1024
            idx++
        }
        return if (idx == 0) "${v.toLong()} B" else String.format(Locale.US, "%.1f %s", v, units[idx])
    }

    private fun setActivePeer(ip: String?, port: Int, pin: String = "") {
        activePeerIp = ip
        activePeerPort = port
        activePeerPin = pin
    }

    private fun clearActivePeer() {
        activePeerIp = null
        activePeerPort = 0
        activePeerPin = ""
    }

    private fun notifyRemoteCancel(ip: String?, port: Int, pin: String) {
        if (ip.isNullOrBlank() || port <= 0) return
        thread {
            var c: HttpURLConnection? = null
            try {
                c = (URL("http://$ip:$port/cancel").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 2000
                    readTimeout = 2000
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                    doOutput = true
                    setFixedLengthStreamingMode(0)
                }
                c.outputStream.close()
                c.responseCode
            } catch (_: Exception) {
            } finally {
                try { c?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun handleRemoteCancel() {
        if (cancelTransfer) return
        cancelTransfer = true
        thread {
            try { activeConnection?.disconnect() } catch (_: Exception) {}
            try {
                activeIncomingSocket?.let { s ->
                    try { s.shutdownInput() } catch (_: Exception) {}
                    try { s.shutdownOutput() } catch (_: Exception) {}
                    s.close()
                }
            } catch (_: Exception) {}
        }
        runOnUiThread {
            progressCard.visibility = View.GONE
            Toast.makeText(this, "تم إلغاء النقل من الطرف الآخر", Toast.LENGTH_SHORT).show()
        }
        appendLog("✖ تم إلغاء النقل من الطرف الآخر.")
    }

    private fun cancelCurrentTransfer() {
        val ip = activePeerIp
        val port = activePeerPort
        val pin = activePeerPin
        notifyRemoteCancel(ip, port, pin)
        cancelTransfer = true
        thread {
            try { activeConnection?.disconnect() } catch (_: Exception) {}
            try {
                activeIncomingSocket?.let { s ->
                    try { s.shutdownInput() } catch (_: Exception) {}
                    try { s.shutdownOutput() } catch (_: Exception) {}
                    s.close()
                }
            } catch (_: Exception) {}
        }
        runOnUiThread {
            progressCard.visibility = View.GONE
            Toast.makeText(this, "تم إلغاء النقل", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setDropBannerState(state: String) {
        when (state) {
            "active" -> {
                dropBanner.text = "📥 أفلت الملفات هنا لإرسالها الآن"
                dropBanner.setTextColor(Color.parseColor("#E0F2FE"))
                dropBanner.background = roundedBg("#0C4A6E", "#38BDF8", 10)
            }
            "hover" -> {
                dropBanner.text = "🎯 أفلت الآن لإرسال الملفات!"
                dropBanner.setTextColor(Color.parseColor("#ECFDF5"))
                dropBanner.background = roundedBg("#065F46", "#34D399", 10)
            }
            else -> {
                dropBanner.text = "📥 اسحب الملفات وأفلتها هنا للإرسال السريع"
                dropBanner.setTextColor(Color.parseColor("#94A3B8"))
                dropBanner.background = roundedBg("#111827", "#334155", 10)
            }
        }
    }

    private fun attachDropListener(view: View, targetPeer: Peer?) {
        view.setOnDragListener { _: View, event: DragEvent ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    setDropBannerState("active")
                    true
                }
                DragEvent.ACTION_DRAG_ENTERED -> {
                    if (targetPeer != null) {
                        view.background = roundedBg("#1E3A5F", "#38BDF8", 14)
                        dropBanner.text = "🎯 أفلت لإرسال الملفات إلى ${targetPeer.name}"
                        dropBanner.setTextColor(Color.parseColor("#ECFDF5"))
                        dropBanner.background = roundedBg("#065F46", "#34D399", 10)
                    } else {
                        setDropBannerState("hover")
                    }
                    true
                }
                DragEvent.ACTION_DRAG_LOCATION -> true
                DragEvent.ACTION_DRAG_EXITED -> {
                    if (targetPeer != null) {
                        view.background = roundedBg("#1E293B", "#334155", 14)
                    }
                    setDropBannerState("active")
                    true
                }
                DragEvent.ACTION_DROP -> {
                    if (targetPeer != null) {
                        view.background = roundedBg("#1E293B", "#334155", 14)
                    }
                    setDropBannerState("idle")
                    handleDropEvent(event, targetPeer)
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    if (targetPeer != null) {
                        view.background = roundedBg("#1E293B", "#334155", 14)
                    }
                    setDropBannerState("idle")
                    true
                }
                else -> false
            }
        }
    }

    private fun handleDropEvent(event: DragEvent, targetPeer: Peer?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val perm: DragAndDropPermissions? = requestDragAndDropPermissions(event)
                if (perm != null) {
                    dragPermissions.add(perm)
                }
            } catch (_: Exception) {}
        }

        val clip: ClipData? = event.clipData
        val uris = mutableListOf<Uri>()
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val itemUri: Uri? = clip.getItemAt(i).uri
                if (itemUri != null && !uris.contains(itemUri)) {
                    uris.add(itemUri)
                }
            }
        }

        if (uris.isEmpty()) {
            Toast.makeText(this, "اسحب ملفات (صور أو مستندات) وليس نصاً فقط", Toast.LENGTH_SHORT).show()
            return false
        }

        if (targetPeer != null) {
            withPeerPin(targetPeer) { pin: String -> sendFiles(uris, targetPeer, pin) }
            return true
        }

        val list: List<Peer> = peers.values.toList()
        when {
            list.isEmpty() -> {
                appendLog("⚠ لا توجد أجهزة متصلة حالياً لاستقبال الملفات المسحوبة.")
                Toast.makeText(this, "لا توجد أجهزة متصلة حالياً", Toast.LENGTH_SHORT).show()
            }
            list.size == 1 -> {
                val onlyPeer = list[0]
                withPeerPin(onlyPeer) { pin: String -> sendFiles(uris, onlyPeer, pin) }
            }
            else -> {
                val labels = list.map { pItem: Peer ->
                    val icon = if (pItem.os.equals("Android", ignoreCase = true)) "📱" else "💻"
                    val lock = if (pItem.pinRequired) " 🔒" else ""
                    "$icon ${pItem.name}$lock (${pItem.ip})"
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("إرسال ${uris.size} ملف إلى:")
                    .setItems(labels) { _: android.content.DialogInterface, which: Int ->
                        val chosen = list[which]
                        withPeerPin(chosen) { pin: String -> sendFiles(uris, chosen, pin) }
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
        }
        return true
    }

    private fun openFileUri(file: ReceivedFile) {
        if (file.isFolder) {
            Toast.makeText(this, "تم حفظ المجلد في Downloads/LocalShare/${file.name}", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
            } catch (_: Exception) {}
            return
        }
        try {
            val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(file.uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(intent, "فتح ${file.name}"))
        } catch (e: Exception) {
            Toast.makeText(this, "لا يوجد تطبيق مناسب لفتح هذا الملف", Toast.LENGTH_SHORT).show()
        }
    }

    private fun recordReceivedFile(name: String, uri: Uri, isFolder: Boolean = false) {
        val rf = ReceivedFile(name, uri, isFolder)
        runOnUiThread {
            receivedFiles.add(0, rf)
            recentFileName.text = if (isFolder) "📁 $name" else "📄 $name"
            recentListBtn.text = "الكل (${receivedFiles.size})"
            recentListBtn.visibility = if (receivedFiles.size > 1) View.VISIBLE else View.GONE
            recentFileCard.visibility = View.VISIBLE
        }
    }

    private fun showReceivedFilesList() {
        if (receivedFiles.isEmpty()) return
        val names = receivedFiles.map { rf: ReceivedFile -> if (rf.isFolder) "📁 ${rf.name}" else "📄 ${rf.name}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("الملفات المستلمة (اضغط للفتح)")
            .setItems(names) { _, which -> openFileUri(receivedFiles[which]) }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun buildModernUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }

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
        dropBanner = TextView(this).apply {
            text = "📥 اسحب الملفات وأفلتها هنا للإرسال السريع"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            background = roundedBg("#111827", "#334155", 10)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(dropBanner)

        progressCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", "#334155", 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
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
     val cancelBtn = Button(this).apply {
         text = "✖ إلغاء النقل"
         textSize = 12f
         isAllCaps = false
         setTypeface(null, Typeface.BOLD)
         setTextColor(Color.WHITE)
         background = roundedBg("#EF4444", null, 8)
         layoutParams = LinearLayout.LayoutParams(
             LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
         ).apply { topMargin = dp(8) }
         setOnClickListener { cancelCurrentTransfer() }
     }
     progressCard.addView(cancelBtn)
        root.addView(progressCard)

        // بطاقة فتح آخر ملف مستلم مباشرة
        recentFileCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#064E3B", "#10B981", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        recentFileName = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#ECFDF5"))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val openNowBtn = Button(this).apply {
            text = "فتح"
            textSize = 12f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#10B981", null, 8)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)
            ).apply { marginStart = dp(6) }
            setOnClickListener {
                receivedFiles.firstOrNull()?.let { openFileUri(it) }
            }
        }
        recentListBtn = Button(this).apply {
            text = "الكل"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg("#047857", null, 8)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)
            ).apply { marginStart = dp(6) }
            setOnClickListener { showReceivedFilesList() }
        }
        recentFileCard.addView(recentFileName)
        recentFileCard.addView(openNowBtn)
        recentFileCard.addView(recentListBtn)
        root.addView(recentFileCard)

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
            text = "جاري البحث عن الأجهزة على نفس الشبكة...\nتأكد من تشغيل البرنامج على الجهاز الآخر"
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

        attachDropListener(root, null)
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
            text = "رمز PIN لحماية هذا الهاتف (اختياري):"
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
        val updateBtn = Button(this).apply {
            text = "🔄 البحث عن تحديث للتطبيق"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg("#3B82F6", null, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            setOnClickListener { checkForUpdates(silent = false) }
        }
        layout.addView(updateBtn)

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
            .setNeutralButton("الأجهزة الموثوقة") { _, _ -> showTrustedDevicesDialog() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showTrustedDevicesDialog() {
        val map = getTrustedDevices()
        if (map.isEmpty()) {
            Toast.makeText(this, "لا توجد أجهزة موثوقة حالياً", Toast.LENGTH_SHORT).show()
            return
        }
        val ids = map.keys.toList()
        val labels = ids.map { "${map[it]} (اضغط للإزالة)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("الأجهزة الموثوقة (قبول تلقائي)")
            .setItems(labels) { _, which ->
                val removed = map.remove(ids[which])
                saveTrustedDevices(map)
                appendLog("🗑 تم إزالة «$removed» من الأجهزة الموثوقة.")
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun withPeerPin(peer: Peer, onReady: (String) -> Unit) {
        if (!peer.pinRequired) {
            onReady("")
            return
        }
        val cached = peerPins[peer.id]
        if (cached != null) {
            onReady(cached)
            return
        }
        val input = EditText(this).apply {
            hint = "أدخل رمز PIN"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(20), dp(10), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("رمز PIN مطلوب لجهاز ${peer.name}")
            .setView(container)
            .setPositiveButton("متابعة") { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.isNotEmpty()) {
                    peerPins[peer.id] = pin
                    onReady(pin)
                }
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

        val icon = if (peer.os.equals("Android", ignoreCase = true)) "📱" else "💻"
        val lock = if (peer.pinRequired) " 🔒" else ""
        val nameTv = TextView(this).apply {
            text = "$icon  ${peer.name}$lock"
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
            text = "إرسال ملفات"
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#3B82F6", null, 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
            setOnClickListener {
                withPeerPin(peer) { pin ->
                    selectedPeer = peer
                    selectedPeerPin = pin
                    pickFiles.launch(arrayOf("*/*"))
                }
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
            setOnClickListener {
                withPeerPin(peer) { pin -> showSendTextDialog(peer, pin) }
            }
        }

        btnRow1.addView(sendFileBtn)
        btnRow1.addView(sendTextBtn)

        card.addView(nameTv)
        card.addView(subTv)
        card.addView(btnRow1)

        val sendFolderBtn = Button(this).apply {
            text = "📁 إرسال مجلد كامل"
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#D97706", null, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                withPeerPin(peer) { pin: String ->
                    selectedPeer = peer
                    selectedPeerPin = pin
                    pickFolder.launch(null)
                }
            }
        }
        card.addView(sendFolderBtn)

        if (!peer.os.equals("Android", ignoreCase = true)) {
            val browseBtn = Button(this).apply {
                text = "📂 تصفح وتحميل ملفات ${peer.name}"
                textSize = 13f
                isAllCaps = false
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = roundedBg("#6366F1", null, 10)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42))
                setOnClickListener {
                    withPeerPin(peer) { pin -> fetchPeerFiles(peer, pin) }
                }
            }
            card.addView(browseBtn)
        }
        attachDropListener(card, peer)
        return card
    }

    private fun fetchPeerFiles(peer: Peer, pin: String) {
        appendLog("⏳ بانتظار موافقة ${peer.name} على تصفح الملفات...")
        thread {
            try {
                val url = URL("http://${peer.ip}:${peer.port}/api/files")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 65000
                    setRequestProperty("X-Sender-Id", selfId)
                    setRequestProperty("X-Sender-Name", URLEncoder.encode(deviceName, "UTF-8"))
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                }
                val code = conn.responseCode
                if (code == 401) {
                    conn.disconnect()
                    peerPins.remove(peer.id)
                    appendLog("🔒 رمز PIN غير صحيح لجهاز ${peer.name}. أعد المحاولة.")
                    return@thread
                }
                if (code == 403) {
                    conn.disconnect()
                    appendLog("✖ رفض ${peer.name} السماح بتصفح الملفات.")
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
                                downloadFileFromPeer(peer, names[which], pin)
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

    private fun downloadFileFromPeer(peer: Peer, fileName: String, pin: String) {
        cancelTransfer = false
        runOnUiThread {
            progressCard.visibility = View.VISIBLE
            progressBar.progress = 0
            progressText.text = "جاري تحميل: $fileName..."
        }
        thread {
            setActivePeer(peer.ip, peer.port, pin)
            var conn: HttpURLConnection? = null
            try {
                val encoded = URLEncoder.encode(fileName, "UTF-8")
                val url = URL("http://${peer.ip}:${peer.port}/download?name=$encoded")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 65000
                    setRequestProperty("X-Sender-Id", selfId)
                    setRequestProperty("X-Sender-Name", URLEncoder.encode(deviceName, "UTF-8"))
                    setRequestProperty("X-Sender-Port", receiverPort.toString())
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                }
                activeConnection = conn
                if (conn.responseCode != 200) {
                    val code = conn.responseCode
                    if (code == 401) peerPins.remove(peer.id)
                    runOnUiThread { progressCard.visibility = View.GONE }
                    appendLog("✗ فشل تحميل $fileName (رمز $code)")
                    return@thread
                }
                val totalSize = conn.contentLengthLong
                val savedUri = saveStreamToDownloads(
                    fileName = fileName,
                    input = conn.inputStream,
                    expectedBytes = totalSize,
                    onProgress = { pct ->
                        runOnUiThread {
                            if (!cancelTransfer) {
                                progressBar.progress = pct
                                progressText.text = "جاري تحميل: $fileName ($pct%)"
                            }
                        }
                    },
                    shouldCancel = { cancelTransfer }
                )
                runOnUiThread {
                    progressCard.visibility = View.GONE
                    Toast.makeText(this, "تم حفظ $fileName — اضغط «فتح» بالأعلى", Toast.LENGTH_SHORT).show()
                }
                recordReceivedFile(fileName, savedUri)
                appendLog("⬇ تم تحميل \"$fileName\" ✓")
            } catch (e: Exception) {
                runOnUiThread { progressCard.visibility = View.GONE }
                if (cancelTransfer) {
                    appendLog("✖ تم إلغاء تحميل \"$fileName\".")
                } else {
                    appendLog("✗ فشل تحميل \"$fileName\": انقطع الاتصال!")
                    runOnUiThread {
                        Toast.makeText(this, "فشل التحميل: انقطع الاتصال", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                activeConnection = null
                clearActivePeer()
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun saveStreamToDownloads(
        fileName: String,
        input: InputStream,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)? = null,
        shouldCancel: (() -> Boolean)? = null
    ): Uri {
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "file_${System.currentTimeMillis()}" }
        val buffer = ByteArray(524288)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LocalShare")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("تعذر إنشاء الملف في التنزيلات")
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    copyWithLimit(input, out, expectedBytes, buffer, onProgress, shouldCancel)
                } ?: throw IOException("تعذر فتح الملف للكتابة")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                return uri
            } catch (e: Exception) {
                try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
        } else {
            val baseDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            val dir = File(baseDir, "LocalShare").apply { mkdirs() }
            val outFile = File(dir, safeName)
            try {
                FileOutputStream(outFile).use { out ->
                    copyWithLimit(input, out, expectedBytes, buffer, onProgress, shouldCancel)
                }
                return FileProvider.getUriForFile(this, "$packageName.provider", outFile)
            } catch (e: Exception) {
                try { outFile.delete() } catch (_: Exception) {}
                throw e
            }
        }
    }

    private fun copyWithLimit(
        input: InputStream,
        output: OutputStream,
        expectedBytes: Long,
        buffer: ByteArray,
        onProgress: ((Int) -> Unit)?,
        shouldCancel: (() -> Boolean)? = null
    ) {
        var copied = 0L
        var lastPct = -1
        if (expectedBytes > 0) {
            var remaining = expectedBytes
            while (remaining > 0) {
                if (shouldCancel?.invoke() == true) throw InterruptedIOException("cancelled")
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val n = input.read(buffer, 0, toRead)
                if (n <= 0) break
                output.write(buffer, 0, n)
                remaining -= n
                copied += n
                val pct = ((copied * 100) / expectedBytes).toInt()
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress?.invoke(pct)
                }
            }
            if (shouldCancel?.invoke() == true) throw InterruptedIOException("cancelled")
            if (remaining > 0) throw IOException("connection_dropped")
        } else {
            var n: Int
            while (input.read(buffer).also { n = it } != -1) {
                if (shouldCancel?.invoke() == true) throw InterruptedIOException("cancelled")
                output.write(buffer, 0, n)
                copied += n
            }
        }
    }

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

    private fun askUserPermission(senderId: String, senderName: String, fileName: String, fileSize: Long): Boolean {
        if (senderId.isNotEmpty() && getTrustedDevices().containsKey(senderId)) {
            return true
        }
        val latch = CountDownLatch(1)
        var accepted = false
        runOnUiThread {
            val builder = AlertDialog.Builder(this)
                .setTitle("طلب استلام ملف")
                .setMessage("الجهاز «$senderName» يريد إرسال:\n\n📄 $fileName\n📦 الحجم: ${formatSize(fileSize)}")
                .setCancelable(false)
                .setPositiveButton("قبول") { _, _ ->
                    accepted = true
                    latch.countDown()
                }
                .setNegativeButton("رفض") { _, _ ->
                    accepted = false
                    appendLog("✖ تم رفض استلام «$fileName» من $senderName.")
                    latch.countDown()
                }
            if (senderId.isNotEmpty()) {
                builder.setNeutralButton("قبول دائماً") { _, _ ->
                    accepted = true
                    val map = getTrustedDevices()
                    map[senderId] = senderName
                    saveTrustedDevices(map)
                    appendLog("★ تم إضافة «$senderName» إلى الأجهزة الموثوقة.")
                    latch.countDown()
                }
            }
            builder.show()
        }
        latch.await(60, TimeUnit.SECONDS)
        return accepted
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

                val remoteIp = s.inetAddress?.hostAddress ?: ""
                if (fullPath.substringBefore('?') == "/cancel") {
                    val expectedPinForCancel = appPin
                    val ipMatches = activePeerIp != null && activePeerIp == remoteIp
                    val pinMatches = expectedPinForCancel.isEmpty() || headers["x-pin"] == expectedPinForCancel
                    if (ipMatches || (activePeerIp != null && pinMatches)) {
                        handleRemoteCancel()
                        sendHttpResponse(output, "200 OK", "{\"status\":\"cancelled\"}")
                    } else {
                        sendHttpResponse(output, "403 Forbidden", "{\"error\":\"forbidden\"}")
                    }
                    return
                }

                val expectedPin = appPin
                if (expectedPin.isNotEmpty() && headers["x-pin"] != expectedPin) {
                    sendHttpResponse(output, "401 Unauthorized", "{\"error\":\"invalid_pin\"}")
                    appendLog("🔒 تم رفض طلب وارد برمز PIN غير صحيح")
                    return
                }

                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                val pathOnly = fullPath.substringBefore('?')
                val query = fullPath.substringAfter('?', "")
                val senderId = headers["x-sender-id"] ?: ""
                val senderName = URLDecoder.decode(headers["x-sender-name"] ?: "جهاز على الشبكة", "UTF-8")

                if (pathOnly == "/ask") {
                    val rawName = getQueryParam(query, "name") ?: "ملف"
                    val rawSize = getQueryParam(query, "size")?.toLongOrNull() ?: 0L
                    val isFolderAsk = headers["x-is-folder"] == "1" || getQueryParam(query, "is_folder") == "1"
                    val folderCountAsk = headers["x-folder-count"] ?: getQueryParam(query, "count") ?: "?"
                    val baseName = URLDecoder.decode(rawName, "UTF-8")
                    val displayName = if (isFolderAsk) {
                        val fn = URLDecoder.decode(headers["x-folder-name"] ?: rawName, "UTF-8")
                        "📁 مجلد «$fn» ($folderCountAsk ملف)"
                    } else {
                        baseName
                    }
                    if (askUserPermission(senderId, senderName, displayName, rawSize)) {
                        sendHttpResponse(output, "200 OK", "{\"status\":\"accepted\"}")
                    } else {
                        sendHttpResponse(output, "403 Forbidden", "{\"error\":\"rejected\"}")
                    }
                } else if (pathOnly == "/text") {
                    val baos = ByteArrayOutputStream()
                    copyWithLimit(input, baos, contentLength, ByteArray(8192), null)
                    val receivedText = baos.toString("UTF-8")
                    runOnUiThread {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("LocalShare", receivedText))
                        Toast.makeText(this, "تم استلام نص ونسخه للحافظة", Toast.LENGTH_SHORT).show()
                    }
                    appendLog("💬 نص مستلم من $senderName (نُسخ للحافظة):\n$receivedText")
                    sendHttpResponse(output, "200 OK")
                } else if (pathOnly == "/upload") {
                    val rawName = getQueryParam(query, "name") ?: "received_file"
                    val fileName = URLDecoder.decode(rawName, "UTF-8")
                    val isFolderUpload = headers["x-is-folder"] == "1"
                    val rawFolderName = if (isFolderUpload) {
                        val hdrName = headers["x-folder-name"]
                        if (!hdrName.isNullOrBlank()) URLDecoder.decode(hdrName, "UTF-8")
                        else fileName.removeSuffix(".zip").ifBlank { "Folder" }
                    } else ""
                    val folderCountHdr = headers["x-folder-count"] ?: "?"
                    if (headers["x-asked"] != "1") {
                        val promptName = if (isFolderUpload) "📁 مجلد «$rawFolderName» ($folderCountHdr ملف)" else fileName
                        if (!askUserPermission(senderId, senderName, promptName, contentLength)) {
                            sendHttpResponse(output, "403 Forbidden", "{\"error\":\"rejected\"}")
                            return
                        }
                    }
                    cancelTransfer = false
                    activeIncomingSocket = s
                    setActivePeer(remoteIp, headers["x-sender-port"]?.toIntOrNull() ?: peers[senderId]?.port ?: 8000, peerPins[senderId] ?: "")
                    if (isFolderUpload) {
                        val tmpZip = File(cacheDir, "recv_folder_${System.currentTimeMillis()}.zip")
                        runOnUiThread {
                            progressCard.visibility = View.VISIBLE
                            progressBar.progress = 0
                            progressText.text = "📁 جاري استقبال مجلد: $rawFolderName..."
                        }
                        try {
                            FileOutputStream(tmpZip).use { out ->
                                copyWithLimit(
                                    input = input,
                                    output = out,
                                    expectedBytes = contentLength,
                                    buffer = ByteArray(524288),
                                    onProgress = { pct: Int ->
                                        runOnUiThread {
                                            if (!cancelTransfer) {
                                                progressBar.progress = pct
                                                progressText.text = "📁 جاري استقبال مجلد: $rawFolderName ($pct%)"
                                            }
                                        }
                                    },
                                    shouldCancel = { cancelTransfer }
                                )
                            }
                            runOnUiThread {
                                if (!cancelTransfer) {
                                    progressBar.progress = 100
                                    progressText.text = "📂 جاري فك ضغط المجلد: $rawFolderName..."
                                }
                            }
                            val (finalName, extractedCount) = extractZipToDownloads(tmpZip, rawFolderName)
                            runOnUiThread {
                                progressCard.visibility = View.GONE
                                Toast.makeText(this, "تم استلام المجلد $finalName ($extractedCount ملف)", Toast.LENGTH_LONG).show()
                            }
                            recordReceivedFile(finalName, Uri.EMPTY, isFolder = true)
                            appendLog("📁 تم استلام مجلد \"$finalName\" ($extractedCount ملف) في Downloads/LocalShare/$finalName ✓")
                            sendHttpResponse(output, "200 OK")
                        } catch (e: Exception) {
                            runOnUiThread { progressCard.visibility = View.GONE }
                            if (cancelTransfer) {
                                appendLog("✖ تم إلغاء استلام المجلد \"$rawFolderName\".")
                            } else {
                                appendLog("✗ فشل استلام المجلد \"$rawFolderName\": ${e.message}")
                                try { sendHttpResponse(output, "500 Internal Server Error", "{\"error\":\"extract_failed\"}") } catch (_: Exception) {}
                            }
                        } finally {
                            try { tmpZip.delete() } catch (_: Exception) {}
                            activeIncomingSocket = null
                            clearActivePeer()
                        }
                    } else {
                        runOnUiThread {
                            progressCard.visibility = View.VISIBLE
                            progressBar.progress = 0
                            progressText.text = "جاري استقبال: $fileName..."
                        }
                        try {
                            val savedUri = saveStreamToDownloads(
                                fileName = fileName,
                                input = input,
                                expectedBytes = contentLength,
                                onProgress = { pct: Int ->
                                    runOnUiThread {
                                        if (!cancelTransfer) {
                                            progressBar.progress = pct
                                            progressText.text = "جاري استقبال: $fileName ($pct%)"
                                        }
                                    }
                                },
                                shouldCancel = { cancelTransfer }
                            )
                            runOnUiThread {
                                progressCard.visibility = View.GONE
                                Toast.makeText(this, "تم استلام $fileName — اضغط «فتح» بالأعلى", Toast.LENGTH_SHORT).show()
                            }
                            recordReceivedFile(fileName, savedUri, isFolder = false)
                            appendLog("⬇ تم استلام \"$fileName\" ✓")
                            sendHttpResponse(output, "200 OK")
                        } catch (e: Exception) {
                            runOnUiThread { progressCard.visibility = View.GONE }
                            if (cancelTransfer) {
                                appendLog("✖ تم إلغاء استلام \"$fileName\".")
                            } else {
                                appendLog("✗ فشل استلام \"$fileName\": انقطع الاتصال!")
                            }
                        } finally {
                            activeIncomingSocket = null
                            clearActivePeer()
                        }
                    }
                } else {
                    sendHttpResponse(output, "404 Not Found", "{\"error\":\"not_found\"}")
                }
            } catch (e: Exception) {
                runOnUiThread { progressCard.visibility = View.GONE }
                appendLog("✗ خطأ أثناء الاستقبال: ${e.message}")
            }
        }
    }

    private fun showSendTextDialog(peer: Peer, pin: String) {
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
                if (text.isNotEmpty()) sendText(text, peer, pin)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun sendText(text: String, peer: Peer, pin: String) {
        thread {
            try {
                val url = URL("http://${peer.ip}:${peer.port}/text")
                val bytes = text.toByteArray(Charsets.UTF_8)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                    setRequestProperty("X-Sender-Id", selfId)
                    setRequestProperty("X-Sender-Name", URLEncoder.encode(deviceName, "UTF-8"))
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                    setFixedLengthStreamingMode(bytes.size)
                }
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                conn.disconnect()
                when (code) {
                    200 -> appendLog("💬 تم إرسال نص إلى ${peer.name} ✓")
                    401 -> {
                        peerPins.remove(peer.id)
                        appendLog("🔒 رمز PIN غير صحيح لجهاز ${peer.name}. أعد المحاولة.")
                    }
                    else -> appendLog("✗ فشل إرسال النص (رمز $code)")
                }
            } catch (e: Exception) {
                appendLog("✗ خطأ أثناء إرسال النص: ${e.message}")
            }
        }
    }

    private fun getQueryParam(query: String, key: String): String? {
        val prefix = "$key="
        return query.split("&").firstOrNull { it.startsWith(prefix) }?.substringAfter(prefix)
    }

    private fun sanitizeName(raw: String, fallback: String): String {
        val cleaned = raw.replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]"), "_")
            .trim()
            .trimEnd('.', ' ')
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") fallback else cleaned
    }

    private fun getTreeFolderName(treeUri: Uri): String {
        return try {
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
            var found: String? = null
            contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (idx >= 0) found = c.getString(idx)
                }
            }
            val raw = found?.takeIf { it.isNotBlank() }
                ?: treeId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Folder" }
            sanitizeName(raw, "Folder")
        } catch (_: Exception) {
            "Folder"
        }
    }

    private fun collectTreeFiles(
        treeUri: Uri,
        docId: String,
        relPrefix: String,
        outFiles: MutableList<Pair<String, Uri>>,
        outEmptyDirs: MutableList<String>
    ) {
        if (cancelTransfer) throw InterruptedIOException("cancelled")
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        var hasChild = false
        try {
            contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    if (cancelTransfer) throw InterruptedIOException("cancelled")
                    hasChild = true
                    val childId = if (idIdx >= 0) c.getString(idIdx) ?: continue else continue
                    val rawChild = if (nameIdx >= 0) c.getString(nameIdx) ?: "item" else "item"
                    val childName = sanitizeName(rawChild, "item")
                    val mime = if (mimeIdx >= 0) c.getString(mimeIdx) ?: "" else ""
                    val relPath = if (relPrefix.isEmpty()) childName else "$relPrefix/$childName"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        collectTreeFiles(treeUri, childId, relPath, outFiles, outEmptyDirs)
                    } else {
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        outFiles.add(Pair(relPath, fileUri))
                    }
                }
            }
        } catch (e: InterruptedIOException) {
            throw e
        } catch (_: Exception) {}
        if (!hasChild && relPrefix.isNotEmpty()) {
            outEmptyDirs.add(relPrefix)
        }
    }

    private fun extractZipToDownloads(zipFile: File, rawFolderName: String): Pair<String, Int> {
        val safeFolder = sanitizeName(rawFolderName, "Folder")
        var extractedCount = 0
        var finalFolderName = safeFolder

        ZipFile(zipFile, Charsets.UTF_8).use { zf ->
            val validItems = mutableListOf<Pair<ZipEntry, List<String>>>()
            val enumEntries = zf.entries()
            while (enumEntries.hasMoreElements()) {
                val entry = enumEntries.nextElement()
                val norm = entry.name.replace('\\', '/')
                if (norm.isEmpty() || norm.contains('\u0000') || norm.startsWith("/")) continue
                val parts = norm.split('/').filter { it.isNotEmpty() && it != "." }
                if (parts.isEmpty() || parts.any { it == ".." || it.contains(':') }) continue
                validItems.add(Pair(entry, parts))
            }

            var stripPrefix = false
            if (validItems.isNotEmpty()) {
                val firstSegs = validItems.map { it.second[0] }.toSet()
                if (firstSegs.size == 1) {
                    val onlySeg = firstSegs.first()
                    val allHaveSub = validItems.all { it.second.size > 1 || it.first.isDirectory }
                    if (allHaveSub && (sanitizeName(onlySeg, onlySeg).equals(safeFolder, ignoreCase = true) || validItems.size > 1)) {
                        stripPrefix = true
                    }
                }
            }

            val totalFiles = maxOf(1, validItems.count { !it.first.isDirectory })
            var doneFiles = 0
            var lastPct = -1
            val buf = ByteArray(524288)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                for ((entry, parts) in validItems) {
                    if (cancelTransfer) throw InterruptedIOException("cancelled")
                    val relParts = if (stripPrefix) parts.drop(1) else parts
                    if (relParts.isEmpty() || entry.isDirectory) continue
                    val cleanParts = relParts.map { sanitizeName(it, "item") }
                    val fileName = cleanParts.last()
                    val subDir = cleanParts.dropLast(1).joinToString("/")
                    val relDir = if (subDir.isEmpty()) {
                        "${Environment.DIRECTORY_DOWNLOADS}/LocalShare/$safeFolder"
                    } else {
                        "${Environment.DIRECTORY_DOWNLOADS}/LocalShare/$safeFolder/$subDir"
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.RELATIVE_PATH, relDir)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: continue
                    try {
                        zf.getInputStream(entry).use { zin ->
                            contentResolver.openOutputStream(uri)?.use { out ->
                                var n: Int
                                while (zin.read(buf).also { n = it } != -1) {
                                    if (cancelTransfer) throw InterruptedIOException("cancelled")
                                    out.write(buf, 0, n)
                                }
                            } ?: throw IOException("تعذر فتح ملف الكتابة")
                        }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        extractedCount++
                    } catch (e: Exception) {
                        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                        throw e
                    }
                    doneFiles++
                    val pct = (doneFiles * 100) / totalFiles
                    if (pct != lastPct) {
                        lastPct = pct
                        runOnUiThread {
                            if (!cancelTransfer) {
                                progressBar.progress = pct
                                progressText.text = "📂 جاري فك ضغط المجلد: $safeFolder ($pct%)"
                            }
                        }
                    }
                }
            } else {
                val baseDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                val localShareDir = File(baseDir, "LocalShare").apply { mkdirs() }
                var targetRoot = File(localShareDir, safeFolder)
                var idx = 1
                while (targetRoot.exists()) {
                    finalFolderName = "$safeFolder ($idx)"
                    targetRoot = File(localShareDir, finalFolderName)
                    idx++
                }
                targetRoot.mkdirs()
                val canonicalRoot = targetRoot.canonicalPath + File.separator
                for ((entry, parts) in validItems) {
                    if (cancelTransfer) throw InterruptedIOException("cancelled")
                    val relParts = if (stripPrefix) parts.drop(1) else parts
                    if (relParts.isEmpty()) continue
                    val cleanParts = relParts.map { sanitizeName(it, "item") }
                    val outFile = File(targetRoot, cleanParts.joinToString(File.separator))
                    if (!outFile.canonicalPath.startsWith(canonicalRoot) && outFile.canonicalPath != targetRoot.canonicalPath) continue
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { zin ->
                            FileOutputStream(outFile).use { out ->
                                var n: Int
                                while (zin.read(buf).also { n = it } != -1) {
                                    if (cancelTransfer) throw InterruptedIOException("cancelled")
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        extractedCount++
                        doneFiles++
                        val pct = (doneFiles * 100) / totalFiles
                        if (pct != lastPct) {
                            lastPct = pct
                            runOnUiThread {
                                if (!cancelTransfer) {
                                    progressBar.progress = pct
                                    progressText.text = "📂 جاري فك ضغط المجلد: $finalFolderName ($pct%)"
                                }
                            }
                        }
                    }
                }
            }
        }
        return Pair(finalFolderName, extractedCount)
    }

    private fun sendFolder(treeUri: Uri, peer: Peer, pin: String) {
        cancelTransfer = false
        thread {
            val folderName = getTreeFolderName(treeUri)
            val tmpZip = File(cacheDir, "send_folder_${System.currentTimeMillis()}.zip")
            try {
                runOnUiThread {
                    progressCard.visibility = View.VISIBLE
                    progressBar.progress = 0
                    progressText.text = "📦 جاري فحص المجلد: $folderName..."
                }
                val treeId = DocumentsContract.getTreeDocumentId(treeUri)
                val files = mutableListOf<Pair<String, Uri>>()
                val emptyDirs = mutableListOf<String>()
                collectTreeFiles(treeUri, treeId, "", files, emptyDirs)
                if (files.isEmpty() && emptyDirs.isEmpty()) {
                    runOnUiThread {
                        progressCard.visibility = View.GONE
                        Toast.makeText(this, "المجلد فارغ!", Toast.LENGTH_SHORT).show()
                    }
                    return@thread
                }

                val totalFiles = maxOf(1, files.size)
                var lastPackPct = -1
                val buf = ByteArray(524288)
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpZip)), Charsets.UTF_8).use { zos ->
                    zos.setLevel(Deflater.NO_COMPRESSION)
                    for (emptyDir in emptyDirs) {
                        if (cancelTransfer) throw InterruptedIOException("cancelled")
                        zos.putNextEntry(ZipEntry("$folderName/$emptyDir/"))
                        zos.closeEntry()
                    }
                    for ((index, pair) in files.withIndex()) {
                        if (cancelTransfer) throw InterruptedIOException("cancelled")
                        val (relPath, fUri) = pair
                        try {
                            contentResolver.openInputStream(fUri)?.use { input ->
                                zos.putNextEntry(ZipEntry("$folderName/$relPath"))
                                var n: Int
                                while (input.read(buf).also { n = it } != -1) {
                                    if (cancelTransfer) throw InterruptedIOException("cancelled")
                                    zos.write(buf, 0, n)
                                }
                                zos.closeEntry()
                            }
                        } catch (e: InterruptedIOException) {
                            throw e
                        } catch (_: Exception) {}
                        val pct = ((index + 1) * 100) / totalFiles
                        if (pct != lastPackPct) {
                            lastPackPct = pct
                            runOnUiThread {
                                if (!cancelTransfer) {
                                    progressBar.progress = pct
                                    progressText.text = "📦 جاري تجهيز المجلد: $folderName ($pct%)"
                                }
                            }
                        }
                    }
                }

                val totalSize = tmpZip.length()
                val encSender = URLEncoder.encode(deviceName, "UTF-8")
                val encFolder = URLEncoder.encode(folderName, "UTF-8")
                val encZipName = URLEncoder.encode("$folderName.zip", "UTF-8")
                runOnUiThread { progressCard.visibility = View.GONE }
                appendLog("⏳ بانتظار موافقة ${peer.name} على مجلد «$folderName» (${files.size} ملف)...")

                val askUrl = URL("http://${peer.ip}:${peer.port}/ask?name=$encFolder&size=$totalSize&is_folder=1&count=${files.size}")
                val askConn = (askUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 65000
                    setRequestProperty("X-Sender-Id", selfId)
                    setRequestProperty("X-Sender-Name", encSender)
                    setRequestProperty("X-Sender-Port", receiverPort.toString())
                    setRequestProperty("X-Is-Folder", "1")
                    setRequestProperty("X-Folder-Name", encFolder)
                    setRequestProperty("X-Folder-Count", files.size.toString())
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                }
                val askCode = askConn.responseCode
                askConn.disconnect()

                if (cancelTransfer) return@thread
                if (askCode == 401) {
                    peerPins.remove(peer.id)
                    appendLog("🔒 رمز PIN غير صحيح لجهاز ${peer.name}. أعد المحاولة.")
                    return@thread
                }
                if (askCode == 403) {
                    appendLog("✖ رفض ${peer.name} استلام مجلد «$folderName».")
                    return@thread
                }
                if (askCode != 200) {
                    appendLog("✗ تعذر إرسال المجلد إلى ${peer.name} (رمز $askCode)")
                    return@thread
                }

                setActivePeer(peer.ip, peer.port, pin)
                runOnUiThread {
                    progressCard.visibility = View.VISIBLE
                    progressBar.progress = 0
                    progressText.text = "📁 جاري إرسال مجلد: $folderName (0%)"
                }
                val url = URL("http://${peer.ip}:${peer.port}/upload?name=$encZipName")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10000
                    readTimeout = 60000
                    setRequestProperty("X-Sender-Id", selfId)
                    setRequestProperty("X-Sender-Name", encSender)
                    setRequestProperty("X-Sender-Port", receiverPort.toString())
                    setRequestProperty("X-Asked", "1")
                    setRequestProperty("X-Is-Folder", "1")
                    setRequestProperty("X-Folder-Name", encFolder)
                    setRequestProperty("X-Folder-Count", files.size.toString())
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                    setFixedLengthStreamingMode(totalSize)
                }
                activeConnection = conn
                var sent = 0L
                var lastPct = -1
                FileInputStream(tmpZip).use { input ->
                    conn.outputStream.use { output ->
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            if (cancelTransfer) throw InterruptedIOException("cancelled")
                            output.write(buf, 0, n)
                            sent += n
                            if (totalSize > 0) {
                                val pct = ((sent * 100) / totalSize).toInt()
                                if (pct != lastPct) {
                                    lastPct = pct
                                    runOnUiThread {
                                        if (!cancelTransfer) {
                                            progressBar.progress = pct
                                            progressText.text = "📁 جاري إرسال مجلد: $folderName ($pct%)"
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val code = conn.responseCode
                conn.disconnect()
                if (code == 200) {
                    appendLog("📁 تم إرسال مجلد «$folderName» (${files.size} ملف) إلى ${peer.name} ✓")
                } else {
                    appendLog("✗ فشل إرسال مجلد «$folderName» (رمز $code)")
                }
            } catch (e: Exception) {
                if (cancelTransfer) {
                    appendLog("✖ تم إلغاء إرسال المجلد «$folderName».")
                } else {
                    appendLog("✗ فشل إرسال المجلد «$folderName»: انقطع الاتصال!")
                    runOnUiThread {
                        Toast.makeText(this, "فشل إرسال المجلد: انقطع الاتصال", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                activeConnection = null
                clearActivePeer()
                try { tmpZip.delete() } catch (_: Exception) {}
                runOnUiThread { progressCard.visibility = View.GONE }
            }
        }
    }

    private fun sendFiles(uris: List<Uri>, peer: Peer, pin: String) {
        cancelTransfer = false
        val totalFiles = uris.size
        thread {
            setActivePeer(peer.ip, peer.port, pin)
            val encSender = URLEncoder.encode(deviceName, "UTF-8")
            var successCount = 0

            for ((index, uri) in uris.withIndex()) {
                if (cancelTransfer) break
                val (fileName, totalSize) = getFileInfo(uri)
                val prefix = if (totalFiles > 1) "(${index + 1}/$totalFiles) " else ""
                appendLog("⏳ ${prefix}بانتظار موافقة ${peer.name} على: $fileName...")

                try {
                    val encodedName = URLEncoder.encode(fileName, "UTF-8")

                    val askUrl = URL("http://${peer.ip}:${peer.port}/ask?name=$encodedName&size=$totalSize")
                    val askConn = (askUrl.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 8000
                        readTimeout = 65000
                        setRequestProperty("X-Sender-Id", selfId)
                        setRequestProperty("X-Sender-Name", encSender)
                        setRequestProperty("X-Sender-Port", receiverPort.toString())
                        if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                    }
                    val askCode = askConn.responseCode
                    askConn.disconnect()

                    if (cancelTransfer) break
                    if (askCode == 401) {
                        peerPins.remove(peer.id)
                        appendLog("🔒 رمز PIN غير صحيح لجهاز ${peer.name}. أعد المحاولة.")
                        break
                    }
                    if (askCode == 403) {
                        appendLog("✖ رفض ${peer.name} استلام «$fileName».")
                        continue
                    }
                    if (askCode != 200) {
                        appendLog("✗ تعذر الإرسال إلى ${peer.name} (رمز $askCode)")
                        continue
                    }

                    runOnUiThread {
                        progressCard.visibility = View.VISIBLE
                        progressBar.progress = 0
                        progressText.text = "${prefix}جاري إرسال: $fileName..."
                    }
                    val url = URL("http://${peer.ip}:${peer.port}/upload?name=$encodedName")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 10000
                        readTimeout = 15000
                        setRequestProperty("X-Sender-Id", selfId)
                        setRequestProperty("X-Sender-Name", encSender)
                        setRequestProperty("X-Sender-Port", receiverPort.toString())
                        setRequestProperty("X-Asked", "1")
                        if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                        if (totalSize > 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(524288)
                    }
                    activeConnection = conn
                    var sent = 0L
                    var lastPct = -1
                    val buffer = ByteArray(524288)
                    try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            conn.outputStream.use { output ->
                                var bytesRead: Int
                                while (input.read(buffer).also { bytesRead = it } != -1) {
                                    if (cancelTransfer) throw InterruptedIOException("cancelled")
                                    output.write(buffer, 0, bytesRead)
                                    sent += bytesRead
                                    if (totalSize > 0) {
                                        val pct = ((sent * 100) / totalSize).toInt()
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            runOnUiThread {
                                                progressBar.progress = pct
                                                progressText.text = "${prefix}جاري إرسال: $fileName ($pct%)"
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val code = conn.responseCode
                        if (code == 200) {
                            successCount++
                            appendLog("⬆ ${prefix}تم إرسال \"$fileName\" إلى ${peer.name} ✓")
                        } else {
                            appendLog("✗ ${prefix}فشل إرسال \"$fileName\" (رمز $code)")
                        }
                    } finally {
                        activeConnection = null
                        conn.disconnect()
                    }
                } catch (e: Exception) {
                    activeConnection = null
                    if (cancelTransfer) {
                        appendLog("✖ تم إلغاء الإرسال.")
                        break
                    } else {
                        appendLog("✗ ${prefix}فشل إرسال \"$fileName\": انقطع الاتصال!")
                        runOnUiThread {
                            Toast.makeText(this, "فشل الإرسال: انقطع الاتصال", Toast.LENGTH_SHORT).show()
                        }
                        break
                    }
                }
            }

            clearActivePeer()
            runOnUiThread { progressCard.visibility = View.GONE }
            if (totalFiles > 1 && !cancelTransfer) {
                appendLog("✓ اكتمل إرسال $successCount من $totalFiles ملفات إلى ${peer.name}.")
            }
        }
    }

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


    private fun getCurrentVersionCode(): Long {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) { 0L }
    }

    private fun checkForUpdates(silent: Boolean) {
        if (!silent) appendLog("🔄 جاري البحث عن تحديثات جديدة...")
        thread {
            try {
                val url = URL("https://api.github.com/repos/saidnassr/local_share_android/releases/latest")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "LocalShare-Android")
                }
                if (conn.responseCode != 200) {
                    conn.disconnect()
                    if (!silent) runOnUiThread {
                        Toast.makeText(this, "تعذر التحقق من التحديثات الآن", Toast.LENGTH_SHORT).show()
                    }
                    return@thread
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                conn.disconnect()
                val json = JSONObject(body)
                val tag = json.optString("tag_name", "")
                val remoteCode = tag.removePrefix("build-").toLongOrNull() ?: 0L
                val currentCode = getCurrentVersionCode()

                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url")
                            break
                        }
                    }
                }

                if (remoteCode > currentCode && apkUrl.isNotEmpty()) {
                    runOnUiThread {
                        AlertDialog.Builder(this)
                            .setTitle("يتوفر تحديث جديد 🎉")
                            .setMessage("الإصدار الحالي: $currentCode\nالإصدار الجديد: $remoteCode\n\nهل تريد تحميل التحديث وتثبيته الآن؟")
                            .setPositiveButton("تحديث الآن") { _: android.content.DialogInterface, _: Int -> downloadAndInstallApk(apkUrl, remoteCode) }
                            .setNegativeButton("لاحقاً", null)
                            .show()
                    }
                } else if (!silent) {
                    runOnUiThread {
                        Toast.makeText(this, "أنت تستخدم أحدث إصدار ($currentCode) ✓", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                if (!silent) appendLog("✗ تعذر فحص التحديث: ${e.message}")
            }
        }
    }

    private fun downloadAndInstallApk(apkUrl: String, version: Long) {
        runOnUiThread {
            progressCard.visibility = View.VISIBLE
            progressBar.progress = 0
            progressText.text = "جاري تحميل التحديث ($version)..."
        }
        thread {
            try {
                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                val total = conn.contentLengthLong
                val apkFile = File(cacheDir, "update.apk")
                conn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buf = ByteArray(524288)
                        var copied = 0L
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            output.write(buf, 0, n)
                            copied += n
                            if (total > 0) {
                                val pct = ((copied * 100) / total).toInt()
                                runOnUiThread {
                                    progressBar.progress = pct
                                    progressText.text = "جاري تحميل التحديث ($pct%)"
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                runOnUiThread {
                    progressCard.visibility = View.GONE
                    val apkUri = FileProvider.getUriForFile(this, "$packageName.provider", apkFile)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(apkUri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }
            } catch (e: Exception) {
                runOnUiThread { progressCard.visibility = View.GONE }
                appendLog("✗ فشل تحميل التحديث: ${e.message}")
            }
        }
    }

    override fun onDestroy() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
        try {
            dragPermissions.forEach { dpPerm: DragAndDropPermissions ->
                try { dpPerm.release() } catch (_: Exception) {}
            }
            dragPermissions.clear()
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
