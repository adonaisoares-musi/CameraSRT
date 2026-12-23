package br.capturasrt

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaRecorder
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.library.srt.SrtStream
import com.serenegiant.usb.UVCCamera

private const val WIDTH = 1920
private const val HEIGHT = 1080
private const val FPS = 30
private const val LATENCY_MS = 1500

class MainActivity : Activity(), ConnectChecker, SurfaceHolder.Callback {

    private lateinit var preview: SurfaceView
    private lateinit var status: TextView
    private lateinit var cardInfo: TextView
    private lateinit var ip: EditText
    private lateinit var port: EditText
    private lateinit var audio: Switch
    private lateinit var codec: Spinner
    private lateinit var quality: Spinner
    private lateinit var button: Button
    private var stream: SrtStream? = null
    private var surfaceReady = false
    private var card: UvcSource? = null

    private val bitrates = intArrayOf(12, 20, 8)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()

        val wanted = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (wanted.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(wanted, 1)
        } else {
            setup()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            setup()
        } else {
            status.text = "Permita o acesso à câmera para usar a placa de captura."
        }
    }

    private fun setup() {
        val source = UvcSource { cardInfo.text = it }
        card = source
        stream = SrtStream(this, this, source, NoAudioSource())
        button.isEnabled = true
        if (surfaceReady) startPreview()
    }

    private fun startPreview() {
        val s = stream ?: return
        if (s.isOnPreview) return
        if (!s.isStreaming && !s.prepareVideo(WIDTH, HEIGHT, bitrate(), FPS)) {
            status.text = "Este aparelho não conseguiu preparar o vídeo 1080p."
            return
        }
        s.startPreview(preview)
    }

    private fun bitrate() = bitrates[quality.selectedItemPosition] * 1_000_000

    private fun toggle() {
        val s = stream ?: return
        if (s.isStreaming) {
            s.stopStream()
            showIdle("Parado")
            return
        }

        val host = ip.text.toString().trim()
        val portNumber = port.text.toString().toIntOrNull()
        if (host.isEmpty() || portNumber == null) {
            status.text = "Informe o IP e a porta do computador com OBS."
            return
        }
        getPreferences(Context.MODE_PRIVATE).edit()
            .putString("ip", host)
            .putString("port", port.text.toString())
            .putBoolean("audio", audio.isChecked)
            .putInt("codec", codec.selectedItemPosition)
            .putInt("quality", quality.selectedItemPosition)
            .apply()

        val withAudio = audio.isChecked
        var usbAudio: AudioDeviceInfo? = null
        if (withAudio) {
            usbAudio = usbAudioDevices().firstOrNull()
            if (usbAudio == null) {
                status.text = "Nenhum áudio USB encontrado. Desligue o áudio ou reconecte a placa."
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                status.text = "Permita o microfone nas configurações do app para enviar áudio."
                return
            }
        }

        try {
            if (s.isOnPreview) s.stopPreview()

            val videoCodec = if (codec.selectedItemPosition == 1) VideoCodec.H265 else VideoCodec.H264
            s.setVideoCodec(videoCodec)
            // BT.709 é o padrão de cor para HD
            s.forceBt709Color(true)

            // H.264: tenta High Profile (mais qualidade); se o aparelho recusar, usa o padrão
            var videoOk = false
            if (videoCodec == VideoCodec.H264) {
                videoOk = s.prepareVideo(
                    WIDTH, HEIGHT, bitrate(), FPS, iFrameInterval = 2,
                    profile = CodecProfileLevel.AVCProfileHigh, level = CodecProfileLevel.AVCLevel41
                )
            }
            if (!videoOk) videoOk = s.prepareVideo(WIDTH, HEIGHT, bitrate(), FPS, iFrameInterval = 2)

            if (withAudio) {
                val microphone = MicrophoneSource(MediaRecorder.AudioSource.DEFAULT)
                microphone.setPreferredDevice(usbAudio)
                s.changeAudioSource(microphone)
            } else {
                s.changeAudioSource(NoAudioSource())
            }
            val audioOk = s.prepareAudio(48000, true, 192_000)

            if (!videoOk || !audioOk) {
                status.text = "Este aparelho não aceitou essa configuração. Tente H.264 ou menos qualidade."
                startPreview()
                return
            }

            val client = s.getStreamClient()
            client.setOnlyVideo(!withAudio)
            client.setLatency(LATENCY_MS)
            client.setRetransmitOverhead(50)
            client.setReTries(1000)

            s.startPreview(preview)
            s.startStream("srt://$host:$portNumber/live")
            button.text = "Parar"
            setControls(false)
        } catch (e: Exception) {
            if (s.isStreaming) s.stopStream()
            showIdle("Erro: ${e.message}")
        }
    }

    private fun usbAudioDevices(): List<AudioDeviceInfo> {
        val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    private fun showDiagnostics() {
        val report = diagnostics()
        AlertDialog.Builder(this)
            .setTitle("Diagnóstico da placa")
            .setMessage(report)
            .setPositiveButton("Copiar") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Diagnóstico", report))
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun diagnostics(): String {
        val device = card?.cardDevice
            ?: return "Placa não detectada. Conecte e espere aparecer a linha que começa com \"Placa:\"."
        return buildString {
            appendLine("Aparelho: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            appendLine("Placa: ${device.manufacturerName ?: "?"} ${device.productName ?: "?"}")
            appendLine("ID USB: %04x:%04x".format(device.vendorId, device.productId))
            appendLine("Versão USB: ${usbVersion(device)}")
            appendLine()
            appendLine("Vídeo:")
            card?.cardSizes.orEmpty()
                .sortedByDescending { it.width * it.height }
                .forEach { size ->
                    val format = if (size.type == UVCCamera.UVC_VS_FRAME_MJPEG) "MJPEG" else "sem compressão"
                    val rates = size.fpsList?.sortedDescending()?.joinToString("/") ?: size.fps.toString()
                    appendLine("${size.width}x${size.height} $format: $rates fps")
                }
            appendLine()
            appendLine("Áudio USB:")
            val inputs = usbAudioDevices()
            if (inputs.isEmpty()) appendLine("nenhum encontrado")
            inputs.forEach {
                appendLine("${it.productName}: ${it.sampleRates.joinToString()} Hz, canais ${it.channelCounts.joinToString()}")
            }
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
        }.getOrDefault("desconhecida")
    }

    private fun showIdle(message: String) {
        status.text = message
        button.text = "Transmitir"
        setControls(true)
    }

    private fun setControls(enabled: Boolean) {
        listOf(ip, port, audio, codec, quality).forEach { it.isEnabled = enabled }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        startPreview()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        stream?.getGlInterface()?.setPreviewResolution(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stream?.let { if (it.isOnPreview) it.stopPreview() }
    }

    override fun onDestroy() {
        stream?.release()
        super.onDestroy()
    }

    override fun onConnectionStarted(url: String) {
        status.text = "Conectando…"
    }

    override fun onConnectionSuccess() {
        status.text = "Transmitindo"
    }

    override fun onConnectionFailed(reason: String) {
        val s = stream ?: return
        if (!s.isStreaming) return
        if (s.getStreamClient().reTry(3000, reason)) {
            status.text = "Sem conexão, tentando de novo… ($reason)"
        } else {
            s.stopStream()
            showIdle("Falhou: $reason")
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        val s = stream ?: return
        if (!s.isStreaming) return
        val client = s.getStreamClient()
        val dropped = client.getDroppedVideoFrames()
        status.text = "Transmitindo: %.1f Mbps | quadros perdidos: %d".format(bitrate / 1e6, dropped)
    }

    override fun onDisconnect() {}

    override fun onAuthError() {
        onConnectionFailed("Erro de autenticação")
    }

    override fun onAuthSuccess() {}

    private fun buildUi() {
        val saved = getPreferences(Context.MODE_PRIVATE)
        val pad = (12 * resources.displayMetrics.density).toInt()

        preview = SurfaceView(this)
        preview.holder.addCallback(this)
        // mantém a prévia em 16:9
        val frame = object : FrameLayout(this) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val w = r - l
                val h = b - t
                val pw = minOf(w, h * 16 / 9)
                val ph = pw * 9 / 16
                val x = (w - pw) / 2
                val y = (h - ph) / 2
                preview.layout(x, y, x + pw, y + ph)
            }
        }
        frame.addView(preview)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun label(text: String) = TextView(this).apply { this.text = text }.also { panel.addView(it) }

        label("IP do computador (OBS)")
        ip = EditText(this).apply {
            hint = "192.168.0.10"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(saved.getString("ip", ""))
        }
        panel.addView(ip)
        label("Porta")
        port = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(saved.getString("port", "9000"))
        }
        panel.addView(port)

        audio = Switch(this).apply {
            text = "Enviar áudio"
            isChecked = saved.getBoolean("audio", true)
        }
        panel.addView(audio)

        fun spinner(items: List<String>, selected: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(selected)
        }.also { panel.addView(it) }

        label("Codec")
        codec = spinner(listOf("H.264", "H.265 (mais eficiente)"), saved.getInt("codec", 0))
        label("Qualidade")
        quality = spinner(listOf("Alta (12 Mbps)", "Máxima (20 Mbps)", "Rede fraca (8 Mbps)"), saved.getInt("quality", 0))

        button = Button(this).apply {
            text = "Transmitir"
            isEnabled = false
            setOnClickListener { toggle() }
        }
        panel.addView(button)
        panel.addView(Button(this).apply {
            text = "Diagnóstico da placa"
            setOnClickListener { showDiagnostics() }
        })
        cardInfo = label("Conecte a placa de captura")
        status = label("Parado")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        root.addView(frame, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f))
        root.addView(ScrollView(this).apply { addView(panel) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        setContentView(root)
    }
}
