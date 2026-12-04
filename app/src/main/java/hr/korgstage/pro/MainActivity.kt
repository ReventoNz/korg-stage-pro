package hr.korgstage.pro

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var midiManager: MidiManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sendLock = Any()

    private var activeDevice: MidiDevice? = null
    private var activeDeviceId: Int = -1
    private var activeDeviceName: String = ""
    private var inputPort: MidiInputPort? = null   // App -> Korg (keyboard input)
    private var outputPort: MidiOutputPort? = null // Korg -> App (keyboard output)

    private var lastBackPressMs: Long = 0L

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            notifyDevicesChanged()
            if (activeDevice == null) {
                autoConnectInternal()
            }
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            if (device.id == activeDeviceId) {
                closeActiveDevice()
                notifyStatus(false, "", -1, "USB MIDI uređaj odspojen")
            }
            notifyDevicesChanged()
        }
    }

    private val midiReceiver = object : MidiReceiver() {
        private var runningStatus = 0
        private var inSysEx = false
        private val dataBuf = IntArray(2)
        private var dataIndex = 0
        private var expectedDataBytes = 0

        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            val end = (offset + count).coerceAtMost(msg.size)
            var i = offset
            while (i < end) {
                val b = msg[i].toInt() and 0xFF
                i++

                // Real-time messages (0xF8..0xFF) can appear anywhere
                if (b >= 0xF8) {
                    // Ignore Active Sensing (0xFE) to avoid unnecessary WebView load
                    if (b == 0xFA || b == 0xFB || b == 0xFC) {
                        dispatchToJs(b, 0, 0)
                    }
                    continue
                }

                if (b == 0xF0) {
                    inSysEx = true
                    runningStatus = 0
                    dataIndex = 0
                    expectedDataBytes = 0
                    continue
                }

                if (b == 0xF7) {
                    inSysEx = false
                    continue
                }

                if (inSysEx) {
                    if (b < 0x80) continue
                    inSysEx = false
                }

                if (b >= 0x80) {
                    // Status byte
                    if (b < 0xF0) {
                        runningStatus = b
                    } else {
                        runningStatus = 0
                    }
                    dataIndex = 0
                    expectedDataBytes = expectedLengthForStatus(b)
                    if (expectedDataBytes == 0 && b >= 0xF0) {
                        dispatchToJs(b, 0, 0)
                    }
                } else {
                    // Data byte (0x00..0x7F)
                    if (expectedDataBytes == 0 && runningStatus != 0) {
                        expectedDataBytes = expectedLengthForStatus(runningStatus)
                        dataIndex = 0
                    }
                    if (expectedDataBytes > 0) {
                        dataBuf[dataIndex++] = b
                        if (dataIndex >= expectedDataBytes) {
                            val st = runningStatus
                            val d1 = dataBuf[0]
                            val d2 = if (expectedDataBytes > 1) dataBuf[1] else 0
                            if (st != 0) {
                                dispatchToJs(st, d1, d2)
                            }
                            dataIndex = 0
                            // Keep expectedDataBytes ready for running status
                        }
                    }
                }
            }
        }

        private fun expectedLengthForStatus(status: Int): Int {
            return when (status and 0xF0) {
                0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 2
                0xC0, 0xD0 -> 1
                else -> when (status) {
                    0xF1, 0xF3 -> 1
                    0xF2 -> 2
                    else -> 0
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.parseColor("#090B10")
        window.navigationBarColor = Color.parseColor("#090B10")

        webView = WebView(this)
        webView.setBackgroundColor(Color.parseColor("#090B10"))
        setContentView(webView)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.allowFileAccess = true

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                notifyDevicesChanged()
                if (activeDevice != null) {
                    notifyStatus(true, activeDeviceName, activeDeviceId, "Spojeno: $activeDeviceName")
                } else {
                    autoConnectInternal()
                }
            }
        }

        webView.addJavascriptInterface(AndroidMidiBridge(), "AndroidMidi")

        if (packageManager.hasSystemFeature(PackageManager.FEATURE_MIDI)) {
            midiManager = getSystemService(Context.MIDI_SERVICE) as? MidiManager
            registerMidiCallbacks()
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun registerMidiCallbacks() {
        val mm = midiManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mm.registerDeviceCallback(
                MidiManager.TRANSPORT_MIDI_BYTE_STREAM,
                mainExecutor,
                deviceCallback
            )
        } else {
            @Suppress("DEPRECATION")
            mm.registerDeviceCallback(deviceCallback, mainHandler)
        }
    }

    private fun getAllMidiDevices(): List<MidiDeviceInfo> {
        val mm = midiManager ?: return emptyList()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mm.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM).toList()
        } else {
            @Suppress("DEPRECATION")
            mm.devices.toList()
        }
    }

    private fun getDeviceDisplayName(info: MidiDeviceInfo): String {
        val props = info.properties
        val name = props.getString(MidiDeviceInfo.PROPERTY_NAME)
        if (!name.isNullOrBlank()) return name
        val mfr = props.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER) ?: ""
        val prod = props.getString(MidiDeviceInfo.PROPERTY_PRODUCT) ?: ""
        val combined = "$mfr $prod".trim()
        return if (combined.isNotBlank()) combined else "USB MIDI #${info.id}"
    }

    private fun autoConnectInternal() {
        val list = getAllMidiDevices()
        if (list.isEmpty()) return
        // Prefer Korg or USB hardware devices
        val preferred = list.firstOrNull {
            val n = getDeviceDisplayName(it).lowercase()
            n.contains("korg") || n.contains("pa5x") || n.contains("pa4x") || n.contains("kronos")
        } ?: list.firstOrNull {
            it.type == MidiDeviceInfo.TYPE_USB
        } ?: list.first()
        connectToDeviceById(preferred.id)
    }

    private fun connectToDeviceById(deviceId: Int) {
        val mm = midiManager ?: run {
            notifyStatus(false, "", -1, "Android MIDI servis nije dostupan")
            return
        }
        val info = getAllMidiDevices().firstOrNull { it.id == deviceId } ?: run {
            notifyStatus(false, "", -1, "MIDI uređaj nije pronađen")
            return
        }

        closeActiveDevice()
        val displayName = getDeviceDisplayName(info)

        mm.openDevice(info, { device ->
            if (device == null) {
                notifyStatus(false, "", -1, "Ne mogu otvoriti $displayName")
                return@openDevice
            }
            synchronized(sendLock) {
                activeDevice = device
                activeDeviceId = info.id
                activeDeviceName = displayName

                // Open keyboard OUTPUT port so app receives MIDI from Korg
                if (info.outputPortCount > 0) {
                    outputPort = device.openOutputPort(0)
                    outputPort?.connect(midiReceiver)
                }

                // Open keyboard INPUT port so app sends MIDI back to Korg
                if (info.inputPortCount > 0) {
                    inputPort = device.openInputPort(0)
                }
            }
            notifyStatus(true, displayName, info.id, "Spojeno: $displayName")
            notifyDevicesChanged()
        }, mainHandler)
    }

    private fun closeActiveDevice() {
        synchronized(sendLock) {
            try { outputPort?.disconnect(midiReceiver) } catch (_: Exception) {}
            try { outputPort?.close() } catch (_: Exception) {}
            try { inputPort?.close() } catch (_: Exception) {}
            try { activeDevice?.close() } catch (_: Exception) {}
            outputPort = null
            inputPort = null
            activeDevice = null
            activeDeviceId = -1
            activeDeviceName = ""
        }
    }

    private fun sendBytes(bytes: ByteArray) {
        synchronized(sendLock) {
            try {
                inputPort?.send(bytes, 0, bytes.size)
            } catch (_: Exception) {
            }
        }
    }

    private fun dispatchToJs(status: Int, d1: Int, d2: Int) {
        mainHandler.post {
            webView.evaluateJavascript("if(window.onNativeMidiMessage){window.onNativeMidiMessage($status,$d1,$d2);}", null)
        }
    }

    private fun notifyStatus(connected: Boolean, name: String, id: Int, message: String) {
        val obj = JSONObject()
        obj.put("connected", connected)
        obj.put("name", name)
        obj.put("id", id)
        obj.put("message", message)
        val json = JSONObject.quote(obj.toString())
        mainHandler.post {
            webView.evaluateJavascript("if(window.onNativeMidiStatus){window.onNativeMidiStatus(JSON.parse($json));}", null)
        }
    }

    private fun notifyDevicesChanged() {
        val json = JSONObject.quote(buildDevicesJson())
        mainHandler.post {
            webView.evaluateJavascript("if(window.onNativeMidiDevices){window.onNativeMidiDevices(JSON.parse($json));}", null)
        }
    }

    private fun buildDevicesJson(): String {
        val arr = JSONArray()
        for (info in getAllMidiDevices()) {
            val obj = JSONObject()
            obj.put("id", info.id)
            obj.put("name", getDeviceDisplayName(info))
            obj.put("inPorts", info.inputPortCount)
            obj.put("outPorts", info.outputPortCount)
            obj.put("isUsb", info.type == MidiDeviceInfo.TYPE_USB)
            obj.put("connected", info.id == activeDeviceId && activeDevice != null)
            arr.put(obj)
        }
        return arr.toString()
    }

    inner class AndroidMidiBridge {
        @JavascriptInterface
        fun isAvailable(): Boolean = midiManager != null

        @JavascriptInterface
        fun getDevicesJson(): String = buildDevicesJson()

        @JavascriptInterface
        fun autoConnect() {
            mainHandler.post {
                val devs = getAllMidiDevices()
                if (devs.isEmpty()) {
                    notifyStatus(false, "", -1, "Nema spojenog USB-MIDI uređaja")
                } else {
                    autoConnectInternal()
                }
            }
        }

        @JavascriptInterface
        fun connectDevice(deviceId: Int) {
            mainHandler.post { connectToDeviceById(deviceId) }
        }

        @JavascriptInterface
        fun disconnect() {
            mainHandler.post {
                closeActiveDevice()
                notifyStatus(false, "", -1, "Odspojeno")
                notifyDevicesChanged()
            }
        }

        @JavascriptInterface
        fun sendMidi3(status: Int, data1: Int, data2: Int) {
            val buf = byteArrayOf(
                (status and 0xFF).toByte(),
                (data1 and 0x7F).toByte(),
                (data2 and 0x7F).toByte()
            )
            sendBytes(buf)
        }

        @JavascriptInterface
        fun sendMidi2(status: Int, data1: Int) {
            val buf = byteArrayOf(
                (status and 0xFF).toByte(),
                (data1 and 0x7F).toByte()
            )
            sendBytes(buf)
        }

        @JavascriptInterface
        fun panicAllChannels() {
            synchronized(sendLock) {
                val port = inputPort ?: return
                try {
                    for (ch in 0..15) {
                        val b1 = byteArrayOf((0xB0 or ch).toByte(), 123.toByte(), 0.toByte()) // All Notes Off
                        val b2 = byteArrayOf((0xB0 or ch).toByte(), 120.toByte(), 0.toByte()) // All Sound Off
                        val b3 = byteArrayOf((0xB0 or ch).toByte(), 64.toByte(), 0.toByte())  // Sustain Off
                        port.send(b1, 0, 3)
                        port.send(b2, 0, 3)
                        port.send(b3, 0, 3)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs < 2000) {
            super.onBackPressed()
        } else {
            lastBackPressMs = now
            Toast.makeText(this, "Stisni Natrag još jednom za izlaz", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        closeActiveDevice()
        try {
            midiManager?.unregisterDeviceCallback(deviceCallback)
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
