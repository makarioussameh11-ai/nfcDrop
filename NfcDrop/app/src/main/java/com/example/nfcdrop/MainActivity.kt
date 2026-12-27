package com.example.nfcdrop

import android.Manifest.permission.*
import android.content.ContentValues
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.util.UUID

class MainActivity : ComponentActivity() {
    private val serviceId = "com.example.nfcdrop"
    private val nearby by lazy { Nearby.getConnectionsClient(this) }
    private val nfc by lazy { NfcAdapter.getDefaultAdapter(this) }
    private lateinit var status: TextView
    private var fileUri: Uri? = null
    private var token = ""
    private var sending = false
    private var incoming: Payload? = null
    private var incomingName = "file"
    private var done = false
    private var outgoingId = 0L

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { reset(); fileUri = uri; sending = true; startReader() }
    }
    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r.values.any { !it }) say("لازم توافق على كل الأذونات")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 20f; text = "اختار إرسال أو استقبال" }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 200, 48, 48)
        }
        root.addView(Button(this).apply {
            text = "إرسال ملف"
            setOnClickListener { picker.launch(arrayOf("*/*")) }
        })
        root.addView(Button(this).apply { text = "استقبال"; setOnClickListener { receive() } })
        root.addView(status)
        setContentView(root)
        permissions.launch(neededPermissions())
    }

    private fun neededPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT <= 32) list += listOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31)
            list += listOf(BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        if (Build.VERSION.SDK_INT >= 33) list += NEARBY_WIFI_DEVICES
        return list.toTypedArray()
    }

    private fun say(msg: String) = runOnUiThread { status.text = msg }

    private fun reset() {
        CardService.token = null
        nfc?.disableReaderMode(this)
        nearby.stopAdvertising(); nearby.stopDiscovery(); nearby.stopAllEndpoints()
        incoming = null; incomingName = "file"; done = false
    }

    private fun receive() {
        reset()
        sending = false
        token = UUID.randomUUID().toString()
        nearby.startAdvertising(token, serviceId, connection,
            AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build())
            .addOnSuccessListener {
                CardService.token = token
                say("جاهز. قرّب موبايل المرسل من ضهر موبايلك")
            }
            .addOnFailureListener { say("خطأ: ${it.message}") }
    }

    private fun startReader() {
        if (nfc?.isEnabled != true) { say("شغّل الـ NFC الأول"); return }
        say("قرّب الموبايل من موبايل المستقبل")
        nfc?.enableReaderMode(this, ::onTag,
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
    }

    private fun onTag(tag: Tag) {
        val card = IsoDep.get(tag) ?: return
        try {
            card.connect()
            val select = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x07,
                0xF0.toByte(), 1, 2, 3, 4, 5, 6, 0x00)
            val res = card.transceive(select)
            if (res.size <= 2 || !res.takeLast(2).toByteArray().contentEquals(OK)) return
            val found = String(res, 0, res.size - 2)
            runOnUiThread { discover(found) }
        } catch (e: Exception) {
            say("قرّب تاني")
        } finally {
            runCatching { card.close() }
        }
    }

    private fun discover(found: String) {
        token = found
        nfc?.disableReaderMode(this)
        say("جاري الاتصال...")
        nearby.startDiscovery(serviceId, object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
                if (info.endpointName != token) return
                nearby.stopDiscovery()
                nearby.requestConnection(token, id, connection)
                    .addOnFailureListener { say("فشل الاتصال: ${it.message}") }
            }
            override fun onEndpointLost(id: String) {}
        }, DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build())
            .addOnFailureListener { say("خطأ: ${it.message}") }
    }

    private val connection = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            // مش بنقبل غير اللي قرا الكود بالـ NFC
            if (info.endpointName == token) nearby.acceptConnection(id, payloads)
            else nearby.rejectConnection(id)
        }
        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            if (!result.status.isSuccess) { say("الاتصال فشل، جرّب تاني"); return }
            CardService.token = null
            nearby.stopAdvertising()
            if (sending) sendFile(id) else say("جاري الاستقبال...")
        }
        override fun onDisconnected(id: String) {
            if (!done) say("الاتصال اتقطع")
        }
    }

    private fun sendFile(id: String) {
        val uri = fileUri ?: return
        var name = "file"
        contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst())
                name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
        val pfd = contentResolver.openFileDescriptor(uri, "r") ?: return
        nearby.sendPayload(id, Payload.fromBytes(name.toByteArray()))
        val file = Payload.fromFile(pfd)
        outgoingId = file.id
        nearby.sendPayload(id, file)
        say("جاري الإرسال...")
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, p: Payload) {
            if (p.type == Payload.Type.BYTES)
                incomingName = String(p.asBytes()!!).substringAfterLast('/')
            else incoming = p
        }
        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
            if (u.status == PayloadTransferUpdate.Status.FAILURE) say("النقل فشل")
            if (u.status != PayloadTransferUpdate.Status.SUCCESS) return
            if (sending) {
                if (u.payloadId == outgoingId) { done = true; say("تم الإرسال") }
                return
            }
            val file = incoming ?: return
            if (u.payloadId != file.id) return
            save(file)
            nearby.disconnectFromEndpoint(id)
        }
    }

    private fun save(p: Payload) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, incomingName)
            }
            val out = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openInputStream(p.asFile()!!.asUri()!!)!!.use { input ->
                contentResolver.openOutputStream(out)!!.use { input.copyTo(it) }
            }
            done = true
            say("اتحفظ في التنزيلات: $incomingName")
        } catch (e: Exception) {
            say("معرفتش أحفظ الملف: ${e.message}")
        }
    }

    override fun onDestroy() { reset(); super.onDestroy() }
}
