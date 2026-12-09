package com.watch.g2translator

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.util.UUID

class MainActivity : AppCompatActivity(), RecognitionListener {
    private lateinit var statusText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var modeBtn: Button

    private var speechService: SpeechService? = null
    private var modelEn: Model? = null
    private var modelCn: Model? = null
    private var isEnToCn = true

    private val gattList = mutableListOf<BluetoothGatt>()
    private val txChars = mutableListOf<BluetoothGattCharacteristic>()

    private val UART_SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val UART_TX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

    private val enToCnTranslator = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(TranslateLanguage.CHINESE).build()
    )
    private val cnToEnTranslator = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.CHINESE).setTargetLanguage(TranslateLanguage.ENGLISH).build()
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(20, 20, 20, 20)
        }
        statusText = TextView(this).apply { text = "加载双语离线模型..."; textSize = 12f; gravity = Gravity.CENTER }
        subtitleText = TextView(this).apply { text = "请授予蓝牙与麦克风权限"; textSize = 14f; gravity = Gravity.CENTER }
        val scanBtn = Button(this).apply { text = "1. 连接 Even G2"; textSize = 12f; setOnClickListener { startBleScan() } }
        modeBtn = Button(this).apply { text = "2. 当前: 听英文 → 译中文"; textSize = 12f; setOnClickListener { toggleLanguageMode() } }

        layout.addView(statusText)
        layout.addView(scanBtn)
        layout.addView(modeBtn)
        layout.addView(subtitleText)
        setContentView(layout)

        ActivityCompat.requestPermissions(this, arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        ), 1)

        enToCnTranslator.downloadModelIfNeeded().addOnSuccessListener {
            cnToEnTranslator.downloadModelIfNeeded().addOnSuccessListener {
                runOnUiThread { statusText.text = "双语离线词库已就绪" }
            }
        }

        StorageService.unpack(this, "model-en-us", "model-en", { mEn: Model ->
            modelEn = mEn
            StorageService.unpack(this, "model-cn", "model-cn", { mCn: Model ->
                modelCn = mCn
                startListeningWithModel(modelEn!!)
            }, { e -> statusText.text = "中文模型失败: ${e.message}" })
        }, { e -> statusText.text = "英文模型失败: ${e.message}" })
    }

    private fun toggleLanguageMode() {
        isEnToCn = !isEnToCn
        if (isEnToCn) {
            modeBtn.text = "2. 当前: 听英文 → 译中文"
            modelEn?.let { startListeningWithModel(it) }
        } else {
            modeBtn.text = "2. 当前: 说中文 → 译英文"
            modelCn?.let { startListeningWithModel(it) }
        }
    }

    private fun startListeningWithModel(model: Model) {
        speechService?.stop()
        speechService?.shutdown()
        val rec = Recognizer(model, 16000.0f)
        speechService = SpeechService(rec, 16000.0f).apply { startListening(this@MainActivity) }
        runOnUiThread { statusText.text = if (isEnToCn) "离线听译中 (英文→中文)" else "离线听译中 (中文→英文)" }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        statusText.text = "正在搜索 Even 眼镜..."
        adapter.bluetoothLeScanner?.startScan(object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.device.name ?: return
                if (name.contains("Even", true) || name.contains("G2", true)) {
                    result.device.connectGatt(this@MainActivity, false, object : BluetoothGattCallback() {
                        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                            if (newState == BluetoothProfile.STATE_CONNECTED) {
                                gattList.add(gatt)
                                gatt.discoverServices()
                                runOnUiThread { statusText.text = "已连接: $name" }
                            }
                        }
                        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                            gatt.getService(UART_SERVICE)?.getCharacteristic(UART_TX)?.let { txChars.add(it) }
                        }
                    })
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun pushToGlasses(displayText: String) {
        if (txChars.isEmpty()) return
        val payload = byteArrayOf(0x4E, 0x00, 0x01, 0x01, 0x31) + displayText.toByteArray(Charsets.UTF_8)
        for (i in gattList.indices) {
            if (i < txChars.size) {
                txChars[i].value = payload
                gattList[i].writeCharacteristic(txChars[i])
            }
        }
    }

    override fun onPartialResult(hypothesis: String?) {}
    override fun onResult(hypothesis: String?) {
        val rawText = JSONObject(hypothesis ?: return).optString("text", "").trim()
        if (rawText.isEmpty()) return
        val cleanText = if (isEnToCn) rawText else rawText.replace(" ", "")
        runOnUiThread { subtitleText.text = cleanText }
        val activeTranslator = if (isEnToCn) enToCnTranslator else cnToEnTranslator
        activeTranslator.translate(cleanText).addOnSuccessListener { translated ->
            runOnUiThread { subtitleText.text = "$cleanText\n→ $translated" }
            pushToGlasses(translated)
        }
    }
    override fun onFinalResult(hypothesis: String?) {}
    override fun onError(e: Exception?) {}
    override fun onTimeout() {}
    override fun onDestroy() { super.onDestroy(); speechService?.shutdown(); gattList.forEach { it.close() } }
}
