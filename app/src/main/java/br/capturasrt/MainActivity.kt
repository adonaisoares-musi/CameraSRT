package br.capturasrt

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.library.srt.SrtStream
import com.serenegiant.usb.UVCCamera
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "CameraSRT"
private const val WIDTH = 1920
private const val HEIGHT = 1080
private const val FPS = 30
private const val RED = 0xFFFF3B30.toInt()
private const val GREEN = 0xFF30D158.toInt()
private const val AMBER = 0xFFFFB000.toInt()
private const val GRAY = 0xFFB0B0B5.toInt()

enum class LiveState { IDLE, CONNECTING, LIVE }

class MainActivity : Activity(), ConnectChecker, SurfaceHolder.Callback {

    companion object {
        /** Só para os testes automatizados: substitui a placa USB e dispensa o áudio USB. */
        @Volatile
        var testSource: (() -> VideoSource)? = null
    }

    lateinit var screen: Screen
        private set
    var state = LiveState.IDLE
        private set
    private var stream: SrtStream? = null
    private var card: UvcSource? = null
    private var tally: ObsTally? = null
    private var tallyKey = ""
    private var tallyState = TallyState.OFF
    private var surfaceReady = false
    private var preparedKey = ""
    private var mainStatus = "Parado"
    private var cardStatus = "Conecte a placa de captura"
    private var tallyStatus = ""
    private var lastFrames = 0L
    private var framesStuck = 0
    private val events = ArrayDeque<String>()

    private val handler = Handler(Looper.getMainLooper())
    /** A conexão anterior ainda está sendo encerrada; a biblioteca ignora um novo início nesse intervalo. */
    private var closing = false
    private var startPending = false
    private val finishClosing = Runnable {
        closing = false
        if (startPending) {
            startPending = false
            state = LiveState.IDLE
            startStreaming()
            updateIndicators()
        }
    }

    private val bitrates = intArrayOf(12, 20, 8)
    private val latencies = intArrayOf(120, 500, 1000, 1500)

    private val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = Screen(this)
        setContentView(screen.root)
        loadSettings()

        screen.preview.holder.addCallback(this)
        screen.rec.isEnabled = false
        screen.rec.setOnClickListener {
            if (state == LiveState.IDLE) startStreaming() else stopStreaming("Parado")
        }
        screen.menuButton.setOnClickListener {
            if (screen.isMenuOpen) screen.closeMenu() else screen.openMenu()
        }
        screen.onMenuClosed = {
            saveSettings()
            applySettings()
        }
        screen.diagnostics.setOnClickListener { showDiagnostics() }

        log("App $version em ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        renderStatus()

        val wanted = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (wanted.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(wanted, 1)
        } else {
            setup()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            setup()
        } else {
            fail("Permita o acesso à câmera para usar a placa de captura.")
        }
    }

    private fun setup() {
        if (stream != null) return
        val source = testSource?.invoke() ?: UvcSource {
            cardStatus = it
            log(it)
            renderStatus()
        }.also { card = it }
        stream = SrtStream(this, this, source, NoAudioSource()).also { it.forceBt709Color(true) }
        screen.rec.isEnabled = true
        ensurePreview()
    }

    // ---- vídeo ----

    private fun videoKey() = "${screen.codec.selectedItemPosition}-${screen.quality.selectedItemPosition}"

    /** Prepara o codificador (só quando codec ou qualidade mudam) e liga a prévia. */
    private fun ensurePrepared(s: SrtStream): Boolean {
        if (videoKey() != preparedKey) {
            if (s.isOnPreview) s.stopPreview()
            val bitrate = bitrates[screen.quality.selectedItemPosition] * 1_000_000
            val codec = if (screen.codec.selectedItemPosition == 1) VideoCodec.H265 else VideoCodec.H264
            s.setVideoCodec(codec)
            // H.264: tenta High Profile (mais qualidade); se o aparelho recusar, usa o padrão
            var ok = codec == VideoCodec.H264 && s.prepareVideo(
                WIDTH, HEIGHT, bitrate, FPS, iFrameInterval = 2,
                profile = CodecProfileLevel.AVCProfileHigh, level = CodecProfileLevel.AVCLevel41
            )
            if (!ok) ok = s.prepareVideo(WIDTH, HEIGHT, bitrate, FPS, iFrameInterval = 2)
            if (!ok) {
                fail("Este aparelho não conseguiu preparar o vídeo 1080p. Tente H.264 ou menos qualidade.")
                return false
            }
            preparedKey = videoKey()
        }
        if (surfaceReady && !s.isOnPreview) s.startPreview(screen.preview)
        return true
    }

    private fun ensurePreview() {
        val s = stream ?: return
        if (!surfaceReady) return
        try {
            if (s.isStreaming) {
                if (!s.isOnPreview) s.startPreview(screen.preview)
            } else {
                ensurePrepared(s)
            }
        } catch (e: Exception) {
            log(Log.getStackTraceString(e))
            fail("Erro na prévia: ${e.message}")
        }
    }

    // ---- transmissão ----

    private fun startStreaming() {
        screen.closeMenu()
        if (closing) {
            startPending = true
            state = LiveState.CONNECTING
            log("Aguardando a conexão anterior fechar")
            setMainStatus("Encerrando a conexão anterior, já vai conectar…")
            updateIndicators()
            return
        }
        val s = stream
        if (s == null) {
            fail("Permita o acesso à câmera para usar a placa de captura.")
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        val host = screen.ip.text.toString().trim()
        val port = screen.port.text.toString().toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) {
            screen.openMenu()
            screen.ip.requestFocus()
            fail("Informe o IP e a porta do computador com OBS.")
            return
        }
        saveSettings()

        try {
            val withAudio = screen.audio.isChecked
            var microphone: MicrophoneSource? = null
            if (withAudio) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    fail("Permita o microfone nas configurações do app, ou desligue o áudio.")
                    return
                }
                val usb = usbAudioDevices().firstOrNull()
                if (usb == null && testSource == null) {
                    fail("Nenhum áudio USB encontrado. Desligue o áudio ou reconecte a placa.")
                    return
                }
                microphone = MicrophoneSource(MediaRecorder.AudioSource.DEFAULT)
                if (usb != null) microphone.setPreferredDevice(usb)
            }

            if (!ensurePrepared(s)) return
            s.changeAudioSource(microphone ?: NoAudioSource())
            if (!s.prepareAudio(48000, true, 192_000)) {
                fail("Este aparelho não aceitou o áudio. Desligue o áudio e tente de novo.")
                return
            }
            val latency = latencies[screen.latency.selectedItemPosition]
            val client = s.getStreamClient()
            client.setOnlyVideo(!withAudio)
            client.setLatency(latency)
            client.setRetransmitOverhead(50)
            // leituras curtas para a conexão fechar rápido ao parar
            client.setSocketTimeout(1000)
            client.setServerSilenceTimeout(5000)
            client.setReTries(1_000_000)
            client.setLogs(false)

            state = LiveState.CONNECTING
            lastFrames = 0
            framesStuck = 0
            log("Iniciando: $host:$port, áudio=$withAudio, latência=$latency ms, vídeo=$preparedKey")
            setMainStatus("Conectando a $host:$port…")
            s.startStream("srt://$host:$port/live")
            lockSettings(true)
            syncTally()
            updateIndicators()
        } catch (e: Exception) {
            log(Log.getStackTraceString(e))
            stopStreaming("Erro ao iniciar: ${e.javaClass.simpleName}: ${e.message}")
            Toast.makeText(this, mainStatus, Toast.LENGTH_LONG).show()
        }
    }

    private fun stopStreaming(message: String) {
        state = LiveState.IDLE
        startPending = false
        try {
            stream?.let {
                if (it.isStreaming) {
                    closing = true
                    handler.removeCallbacks(finishClosing)
                    // garantia, caso a biblioteca não avise que terminou
                    handler.postDelayed(finishClosing, 12_000)
                    it.stopStream()
                }
            }
        } catch (e: Exception) {
            log(Log.getStackTraceString(e))
        }
        lockSettings(false)
        syncTally()
        log(message)
        setMainStatus(message)
        updateIndicators()
        // dá tempo de a conexão anterior fechar antes de um novo toque
        screen.rec.isEnabled = false
        screen.rec.postDelayed({ screen.rec.isEnabled = true }, 800)
        ensurePreview()
    }

    private fun lockSettings(locked: Boolean) {
        listOf<View>(screen.ip, screen.port, screen.audio, screen.codec, screen.quality, screen.latency)
            .forEach { it.isEnabled = !locked }
    }

    private fun usbAudioDevices(): List<AudioDeviceInfo> {
        val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    // ---- tally e avisos na tela ----

    /** Liga, desliga ou reinicia o tally conforme o estado e as configurações. */
    private fun syncTally() {
        val host = screen.ip.text.toString().trim()
        val obsPort = screen.obsPort.text.toString().toIntOrNull() ?: 4455
        val password = screen.obsPassword.text.toString()
        val name = screen.obsSource.text.toString().trim()
        val srtPort = screen.port.text.toString().toIntOrNull() ?: 9000
        val wanted = state != LiveState.IDLE && screen.tally.isChecked
        val key = if (wanted) "$host|$obsPort|$password|$name|$srtPort" else ""
        if (key == tallyKey) return

        tally?.stop()
        tally = null
        tallyKey = key
        tallyState = TallyState.OFF
        tallyStatus = ""
        if (wanted) {
            lateinit var created: ObsTally
            created = ObsTally(host, obsPort, password, name, srtPort,
                onState = { new -> runOnUiThread { if (tally === created) onTally(new) } },
                onMessage = { message ->
                    runOnUiThread {
                        if (tally === created) {
                            tallyStatus = message
                            log(message)
                            renderStatus()
                        }
                    }
                })
            tally = created
            created.start()
        }
        renderStatus()
    }

    fun onTally(new: TallyState) {
        tallyState = new
        updateIndicators()
    }

    private fun updateIndicators() {
        screen.rec.recording = state != LiveState.IDLE
        when {
            state == LiveState.IDLE -> screen.hideBadge()
            state == LiveState.CONNECTING -> screen.showBadge("CONECTANDO", AMBER, null, false)
            !screen.tally.isChecked -> screen.showBadge("AO VIVO", RED, RED, false)
            tallyState == TallyState.PROGRAM -> screen.showBadge("AO VIVO", RED, RED, true)
            tallyState == TallyState.PREVIEW -> screen.showBadge("PREVIEW", GREEN, GREEN, false)
            else -> screen.showBadge("TRANSMITINDO", GRAY, null, false)
        }
    }

    private fun setMainStatus(text: String) {
        mainStatus = text
        renderStatus()
    }

    private fun renderStatus() {
        screen.status.text = listOf(if (state == LiveState.IDLE) cardStatus else "", mainStatus, tallyStatus)
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun fail(message: String) {
        log(message)
        setMainStatus(message)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        events.addLast("$time ${message.take(600)}")
        while (events.size > 40) events.removeFirst()
    }

    // ---- configurações ----

    private fun loadSettings() {
        val saved = getPreferences(Context.MODE_PRIVATE)
        screen.ip.setText(saved.getString("ip", ""))
        screen.port.setText(saved.getString("port", "9000"))
        screen.audio.isChecked = saved.getBoolean("audio", true)
        screen.codec.setSelection(saved.getInt("codec", 0))
        screen.quality.setSelection(saved.getInt("quality", 0))
        screen.latency.setSelection(saved.getInt("latency", 0))
        screen.tally.isChecked = saved.getBoolean("tally", false)
        screen.obsPort.setText(saved.getString("obsPort", "4455"))
        screen.obsPassword.setText(saved.getString("obsPassword", ""))
        screen.obsSource.setText(saved.getString("obsSource", ""))
    }

    private fun saveSettings() {
        getPreferences(Context.MODE_PRIVATE).edit()
            .putString("ip", screen.ip.text.toString().trim())
            .putString("port", screen.port.text.toString())
            .putBoolean("audio", screen.audio.isChecked)
            .putInt("codec", screen.codec.selectedItemPosition)
            .putInt("quality", screen.quality.selectedItemPosition)
            .putInt("latency", screen.latency.selectedItemPosition)
            .putBoolean("tally", screen.tally.isChecked)
            .putString("obsPort", screen.obsPort.text.toString())
            .putString("obsPassword", screen.obsPassword.text.toString())
            .putString("obsSource", screen.obsSource.text.toString().trim())
            .apply()
    }

    private fun applySettings() {
        if (state == LiveState.IDLE) ensurePreview()
        syncTally()
        updateIndicators()
    }

    // ---- diagnóstico ----

    private fun showDiagnostics() {
        val report = diagnostics()
        AlertDialog.Builder(this)
            .setTitle("Diagnóstico")
            .setMessage(report)
            .setPositiveButton("Copiar") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Diagnóstico", report))
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun diagnostics(): String = buildString {
        appendLine("App $version | ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        appendLine()
        appendLine("Registro:")
        events.forEach { appendLine(it) }
        appendLine()
        val device = card?.cardDevice
        if (device == null) {
            appendLine("Placa não detectada.")
        } else {
            appendLine("Placa: ${device.manufacturerName ?: "?"} ${device.productName ?: "?"}")
            appendLine("ID USB: %04x:%04x, USB %s".format(device.vendorId, device.productId, usbVersion(device)))
            card?.cardSizes.orEmpty()
                .filter { it.width >= 1280 }
                .forEach { size ->
                    val format = if (size.type == UVCCamera.UVC_VS_FRAME_MJPEG) "MJPEG" else "sem compressão"
                    val rates = size.fpsList?.sortedDescending()?.joinToString("/") ?: size.fps.toString()
                    appendLine("${size.width}x${size.height} $format: $rates fps")
                }
        }
        appendLine("Áudio USB:")
        val inputs = usbAudioDevices()
        if (inputs.isEmpty()) appendLine("nenhum encontrado")
        inputs.forEach {
            appendLine("${it.productName}: ${it.sampleRates.joinToString()} Hz, canais ${it.channelCounts.joinToString()}")
        }
    }

    /** Lê o campo bcdUSB do descritor do dispositivo. */
    private fun usbVersion(device: UsbDevice): String {
        return runCatching {
            val manager = getSystemService(Context.USB_SERVICE) as UsbManager
            val connection = manager.openDevice(device)!!
            try {
                val raw = connection.rawDescriptors
                "${raw[3].toInt() and 0xFF}.${(raw[2].toInt() and 0xFF) shr 4}"
            } finally {
                connection.close()
            }
        }.getOrDefault("desconhecido")
    }

    // ---- ciclo de vida ----

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (screen.isMenuOpen) screen.closeMenu() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        ensurePreview()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        stream?.getGlInterface()?.setPreviewResolution(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stream?.let { if (it.isOnPreview) it.stopPreview() }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        tally?.stop()
        stream?.release()
        super.onDestroy()
    }

    // ---- eventos da conexão SRT ----

    override fun onConnectionStarted(url: String) {
        log("Tentando $url")
    }

    override fun onConnectionSuccess() {
        if (state == LiveState.IDLE) return
        state = LiveState.LIVE
        log("Conectado")
        // pede um quadro completo para a imagem aparecer no OBS logo após conectar
        stream?.requestKeyframe()
        setMainStatus("Transmitindo")
        updateIndicators()
    }

    override fun onConnectionFailed(reason: String) {
        val s = stream ?: return
        if (!s.isStreaming) return
        log("Falha: $reason")
        state = LiveState.CONNECTING
        if (s.getStreamClient().reTry(3000, reason)) {
            val address = "${screen.ip.text}:${screen.port.text}"
            setMainStatus("Sem resposta do OBS em $address. Tentando de novo…\n$reason")
            updateIndicators()
        } else {
            stopStreaming("Falhou: $reason")
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        val s = stream ?: return
        if (state != LiveState.LIVE || !s.isStreaming) return
        val client = s.getStreamClient()
        val frames = client.getSentVideoFrames()
        framesStuck = if (frames == lastFrames) framesStuck + 1 else 0
        lastFrames = frames
        setMainStatus(
            if (framesStuck >= 3) "Conectado, mas a placa não está entregando imagem."
            else "Transmitindo %.1f Mbps | quadros perdidos: %d".format(bitrate / 1e6, client.getDroppedVideoFrames())
        )
    }

    override fun onDisconnect() {
        if (!closing) return
        // a biblioteca ainda termina de limpar a conexão depois de avisar
        handler.removeCallbacks(finishClosing)
        handler.postDelayed(finishClosing, 500)
    }

    override fun onAuthError() {
        onConnectionFailed("Erro de autenticação")
    }

    override fun onAuthSuccess() {}
}
