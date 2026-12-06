package com.inferno.civiccopilot

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    @Volatile private var isConnected = false

    private lateinit var tvStatus: TextView
    private lateinit var tvRpmSpeed: TextView
    private lateinit var tvTempVolt: TextView
    private lateinit var tvFuelTrims: TextView
    private lateinit var tvDiagLog: TextView
    private lateinit var swAutoMute: Switch
    private lateinit var swWarmupVoice: Switch

    private var tts: TextToSpeech? = null
    private lateinit var audioManager: AudioManager
    private var originalVolume = -1
    private var isDucked = false
    private var wasMoving = false
    private var warmupSpoken = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvRpmSpeed = findViewById(R.id.tvRpmSpeed)
        tvTempVolt = findViewById(R.id.tvTempVolt)
        tvFuelTrims = findViewById(R.id.tvFuelTrims)
        tvDiagLog = findViewById(R.id.tvDiagLog)
        swAutoMute = findViewById(R.id.swAutoMute)
        swWarmupVoice = findViewById(R.id.swWarmupVoice)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("ru")
            }
        }

        requestPermissionsIfNeeded()

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            showPairedDevicesAndConnect()
        }

        findViewById<Button>(R.id.btnCheckCar).setOnClickListener {
            if (!isConnected) {
                tvDiagLog.text = "Сначала подключитесь к ELM327!"
            } else {
                runFullCheck()
            }
        }
    }

    private fun requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
                101
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDevicesAndConnect() {
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter: BluetoothAdapter? = btManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            tvStatus.text = "Включите Bluetooth на телефоне!"
            return
        }

        val devices: List<BluetoothDevice> = adapter.bondedDevices.toList()
        if (devices.isEmpty()) {
            tvStatus.text = "Нет спаренных устройств. Сначала подключите OBDII / ELM327 в настройках Bluetooth телефона (пароль 1234 или 0000)."
            return
        }

        val names = devices.map { "${it.name} (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Выберите адаптер ELM327")
            .setItems(names) { _, which ->
                connectToElm(devices[which])
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun connectToElm(device: BluetoothDevice) {
        tvStatus.text = "Подключение к ${device.name}..."
        thread {
            try {
                socket?.close()
                socket = device.createRfcommSocketToServiceRecord(sppUuid)
                socket?.connect()
                input = socket?.inputStream
                output = socket?.outputStream

                sendCmd("AT Z")
                Thread.sleep(600)
                val ver = sendCmd("AT I")
                sendCmd("AT E0")
                sendCmd("AT L0")
                sendCmd("AT S0")
                sendCmd("AT SP 6")

                isConnected = true
                runOnUiThread {
                    tvStatus.text = "Подключено: $ver (CAN 500k Civic 2017)"
                    speak("Адаптер подключен. Приятной поездки.")
                }
                startTelemetryLoop()
            } catch (e: Exception) {
                isConnected = false
                runOnUiThread {
                    tvStatus.text = "Ошибка подключения: ${e.message}"
                }
            }
        }
    }

    private fun startTelemetryLoop() {
        thread {
            while (isConnected) {
                try {
                    val rpmHex = sendCmd("010C")
                    val speedHex = sendCmd("010D")
                    val coolantHex = sendCmd("0105")
                    val stftHex = sendCmd("0106")
                    val ltftHex = sendCmd("0107")
                    val voltRaw = sendCmd("AT RV")

                    val rpm = parseRpm(rpmHex)
                    val speed = parseByte(speedHex, "410D")
                    val coolant = parseByte(coolantHex, "4105") - 40
                    val stft = parseTrim(stftHex, "4106")
                    val ltft = parseTrim(ltftHex, "4107")
                    val volt = voltRaw.replace("V", "").trim()

                    runOnUiThread {
                        tvRpmSpeed.text = "Обороты: $rpm об/мин  |  Скорость: $speed км/ч"
                        tvTempVolt.text = "ОЖ: $coolant °C  |  Напряжение АКБ: $volt В"
                        tvFuelTrims.text = String.format("Коррекции: STFT %.1f%% | LTFT %.1f%%", stft, ltft)
                        handleSalonAutomation(rpm, speed, coolant)
                    }
                    Thread.sleep(400)
                } catch (e: Exception) {
                    isConnected = false
                    runOnUiThread { tvStatus.text = "Связь потеряна: ${e.message}" }
                }
            }
        }
    }

    private fun handleSalonAutomation(rpm: Int, speed: Int, coolant: Int) {
        if (swWarmupVoice.isChecked && rpm > 500 && coolant >= 68 && !warmupSpoken) {
            speak("Двигатель прогрет до рабочей температуры")
            warmupSpoken = true
        }

        if (rpm > 500 && coolant >= 103) {
            speak("Внимание! Перегрев двигателя, температура $coolant градусов")
        }

        if (swAutoMute.isChecked) {
            if (speed > 25) wasMoving = true
            if (wasMoving && speed in 1..5 && !isDucked) {
                originalVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val targetVol = (originalVolume * 0.3).toInt().coerceAtLeast(1)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                isDucked = true
            } else if (speed > 15 && isDucked && originalVolume != -1) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0)
                isDucked = false
            }
        }
    }

    private fun runFullCheck() {
        tvDiagLog.text = "Сканирование ЭБУ Civic..."
        thread {
            try {
                val dtcRaw = sendCmd("03")
                val distClearedHex = sendCmd("0131")
                val distCleared = parseTwoBytes(distClearedHex, "4131")
                val vinRaw = sendCmd("0902")

                val report = """
                    === ОТЧЕТ ПО ЭБУ (HONDA CIVIC) ===
                    • Коды ошибок (Mode 03): $dtcRaw
                    • Пробег после сброса ошибок: $distCleared км
                    • Ответ VIN (Mode 09): $vinRaw
                """.trimIndent()

                runOnUiThread { tvDiagLog.text = report }
            } catch (e: Exception) {
                runOnUiThread { tvDiagLog.text = "Ошибка чтения: ${e.message}" }
            }
        }
    }

    @Synchronized
    private fun sendCmd(cmd: String): String {
        val out = output ?: return ""
        val inp = input ?: return ""
        while (inp.available() > 0) inp.read()
        out.write("$cmd\r".toByteArray(Charsets.US_ASCII))
        out.flush()

        val sb = StringBuilder()
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 1500) {
            if (inp.available() > 0) {
                val c = inp.read().toChar()
                if (c == '>') break
                sb.append(c)
            } else {
                Thread.sleep(10)
            }
        }
        return sb.toString().replace("\r", "").replace("\n", "").trim()
    }

    private fun parseRpm(hex: String): Int {
        val i = hex.indexOf("410C")
        if (i == -1 || hex.length < i + 8) return 0
        val a = hex.substring(i + 4, i + 6).toIntOrNull(16) ?: 0
        val b = hex.substring(i + 6, i + 8).toIntOrNull(16) ?: 0
        return ((a * 256) + b) / 4
    }

    private fun parseByte(hex: String, header: String): Int {
        val i = hex.indexOf(header)
        if (i == -1 || hex.length < i + 6) return 0
        return hex.substring(i + 4, i + 6).toIntOrNull(16) ?: 0
    }

    private fun parseTwoBytes(hex: String, header: String): Int {
        val i = hex.indexOf(header)
        if (i == -1 || hex.length < i + 8) return 0
        val a = hex.substring(i + 4, i + 6).toIntOrNull(16) ?: 0
        val b = hex.substring(i + 6, i + 8).toIntOrNull(16) ?: 0
        return (a * 256) + b
    }

    private fun parseTrim(hex: String, header: String): Float {
        val i = hex.indexOf(header)
        if (i == -1 || hex.length < i + 6) return 0f
        val a = hex.substring(i + 4, i + 6).toIntOrNull(16) ?: 128
        return (a - 128) * 100f / 128f
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "civic_tts")
    }

    override fun onDestroy() {
        isConnected = false
        socket?.close()
        tts?.shutdown()
        super.onDestroy()
    }
}
