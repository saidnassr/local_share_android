package com.local.share

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class Peer(val id: String, val name: String, val os: String, val ip: String, val port: Int, var lastSeen: Long)

class MainActivity : AppCompatActivity() {
    private val discoveryPort = 45454
    private val peers = ConcurrentHashMap<String, Peer>()
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var statusText: TextView
    private var selectedPeer: Peer? = null
    @Volatile private var running = true

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val peer = selectedPeer
        if (uri != null && peer != null) sendFile(uri, peer)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
        }
        statusText = TextView(this).apply {
            text = "جاري البحث عن الأجهزة على نفس الشبكة..."
            textSize = 15f
            setPadding(0, 0, 0, 24)
        }
        val listView = ListView(this)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        listView.adapter = adapter

        listView.setOnItemClickListener { _, _, pos, _ ->
            val list = peers.values.toList()
            if (pos < list.size) {
                selectedPeer = list[pos]
                pickFile.launch(arrayOf("*/*"))
            }
        }

        root.addView(statusText)
        root.addView(listView)
        setContentView(root)
        startDiscovery()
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
                runOnUiThread { statusText.text = "خطأ في الشبكة: ${e.message}" }
            }
        }
    }

    private fun updateUiList() {
        val now = System.currentTimeMillis()
        peers.entries.removeIf { now - it.value.lastSeen > 8000 }
        val items = peers.values.map { "${it.name} (${it.os}) - ${it.ip}\nاضغط لإرسال ملف" }
        runOnUiThread {
            adapter.clear()
            adapter.addAll(items)
            adapter.notifyDataSetChanged()
            statusText.text = if (items.isEmpty()) "جاري البحث عن الأجهزة..." else "الأجهزة المتاحة (${items.size}):"
        }
    }

    private fun getFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && idx >= 0) return c.getString(idx)
        }
        return "file_${System.currentTimeMillis()}"
    }

    private fun sendFile(uri: Uri, peer: Peer) {
        val fileName = getFileName(uri)
        runOnUiThread { statusText.text = "جاري إرسال: $fileName إلى ${peer.name}..." }
        thread {
            try {
                val encoded = URLEncoder.encode(fileName, "UTF-8")
                val url = URL("http://${peer.ip}:${peer.port}/upload?name=$encoded")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setChunkedStreamingMode(65536)
                }
                contentResolver.openInputStream(uri)?.use { input ->
                    conn.outputStream.use { output -> input.copyTo(output, 65536) }
                }
                val code = conn.responseCode
                conn.disconnect()
                runOnUiThread {
                    statusText.text = if (code == 200) "تم إرسال $fileName بنجاح ✓" else "فشل الإرسال (رمز $code)"
                }
            } catch (e: Exception) {
                runOnUiThread { statusText.text = "فشل الإرسال: ${e.message}" }
            }
        }
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}
