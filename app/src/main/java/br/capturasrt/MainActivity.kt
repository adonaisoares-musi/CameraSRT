package br.capturasrt

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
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
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.widget.AdapterView
import android.view.WindowManager
import android.widget.Toast
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.library.srt.SrtStream
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "CameraSRT"
private const val USB = "usb"
private const val PICK_LUTS = 2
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
    private var phoneSource: PhoneCameraSource? = null
    lateinit var controls: ImageControls
        private set
    private var tally: ObsTally? = null
    private var tallyKey = ""
    private var tallyState = TallyState.OFF
    private var surfaceReady = false
    private var preparedKey = ""
    private var mainStatus = "Parado"
    private var sourceStatus = "Conecte a placa de captura"
    private var cameras: List<PhoneCamera> = emptyList()
    /** "usb" para a placa de captura, ou o id de uma câmera do celular. */
    private var sourceKey = USB
    private var cardSizes: List<Size> = emptyList()
    private var modes: List<VideoMode> = Cameras.cardDefault
    private var mode = VideoMode(1920, 1080, 30)
    /** Último modo escolhido pela pessoa; volta quando a fonte o aceitar. */
    private var wantedMode = mode.key
    private var displayListener: DisplayManager.DisplayListener? = null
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
    private val qualities = arrayOf("Alta", "Máxima", "Rede fraca")
    private val latencies = intArrayOf(120, 500, 1000, 1500)

    private val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = Screen(this)
        setContentView(screen.root)
        loadSettings()
        controls = ImageControls(
            this, screen.adjust, screen.overlay, getPreferences(Context.MODE_PRIVATE),
            fps = { mode.fps }, log = ::log, warn = ::fail,
        )
        screen.onPreviewTap = { x, y -> controls.tap(x, y) }
        screen.adjust.importLut.setOnClickListener { pickLuts() }
        screen.adjust.deleteLut.setOnClickListener { confirmDeleteLut() }

        screen.preview.holder.addCallback(this)
        screen.rec.isEnabled = false
        screen.rec.setOnClickListener {
            if (state == LiveState.IDLE) startStreaming() else stopStreaming("Parado")
        }
        screen.menuButton.setOnClickListener {
            if (screen.isMenuOpen) {
                screen.closeMenu()
            } else {
                controls.close()
                screen.openMenu()
            }
        }
        screen.onMenuClosed = {
            saveSettings()
            applySettings()
        }
        screen.diagnostics.setOnClickListener { showDiagnostics() }
        screen.camera.onItemSelectedListener = onSelect { position ->
            selectSource(if (position == 0) USB else cameras.getOrNull(position - 1)?.id ?: USB)
        }
        screen.resolution.onItemSelectedListener = onSelect(::selectMode)
        screen.codec.onItemSelectedListener = onSelect { if (state == LiveState.IDLE && stream != null) refreshModes() }
        screen.quality.onItemSelectedListener = onSelect { updateQualityLabels() }
        screen.grid.onItemSelectedListener = onSelect { screen.overlay.grid = Grid.entries[it] }
        watchRotation()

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
        cameras = Cameras.phoneCameras(this)
        if (sourceKey != USB && cameras.none { it.id == sourceKey }) sourceKey = USB
        stream = SrtStream(this, this, makeSource(sourceKey), NoAudioSource()).also { it.forceBt709Color(true) }
        controls.select(sourceKey, phone(sourceKey), phoneSource)
        screen.setItems(screen.camera, listOf(CARD_NAME) + cameras.map { it.name }, sourceIndex())
        refreshModes()
        screen.rec.isEnabled = true
        ensurePreview()
    }

    // ---- câmera e modo ----

    private fun onSelect(action: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = action(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    private fun phone(key: String) = cameras.firstOrNull { it.id == key }

    private fun sourceName(key: String) = phone(key)?.name ?: CARD_NAME

    private fun sourceIndex() = cameras.indexOfFirst { it.id == sourceKey } + 1

    private fun makeSource(key: String): VideoSource {
        val camera = phone(key)
        phoneSource = null
        if (camera != null) {
            card = null
            sourceStatus = "Câmera: ${camera.name}"
            return PhoneCameraSource(this, camera) { message ->
                sourceStatus = message
                log(message)
                renderStatus()
            }.also { phoneSource = it }
        }
        sourceStatus = "Conecte a placa de captura"
        testSource?.let { return it() }
        return UvcSource(
            onInfo = {
                sourceStatus = it
                log(it)
                renderStatus()
            },
            onSizes = {
                cardSizes = it
                if (sourceKey == USB && state == LiveState.IDLE) {
                    refreshModes()
                    ensurePreview()
                }
            },
        ).also { card = it }
    }

    /** Modos que a fonte e o codificador aceitam. */
    private fun modesFor(key: String): List<VideoMode> {
        val source = phone(key)?.modes ?: Cameras.cardModes(cardSizes).ifEmpty { Cameras.cardDefault }
        val mime = Cameras.mime(screen.codec.selectedItemPosition == 1)
        return source.filter { Cameras.encoderSupports(mime, it) }
            .ifEmpty { listOf(source.firstOrNull() ?: VideoMode(1280, 720, 30)) }
    }

    private fun refreshModes() {
        modes = modesFor(sourceKey)
        mode = modes.firstOrNull { it.key == wantedMode }
            ?: modes.firstOrNull { it.key == "1080p30" }
            ?: modes.first()
        screen.setItems(screen.resolution, modes.map { it.label }, modes.indexOf(mode))
        updateQualityLabels()
    }

    private fun updateQualityLabels() {
        val labels = qualities.indices.map {
            "${qualities[it]} (${Cameras.bitrate(bitrates[it], mode) / 1_000_000} Mbps)"
        }
        screen.setItems(screen.quality, labels, screen.quality.selectedItemPosition)
    }

    private fun selectMode(position: Int) {
        val chosen = modes.getOrNull(position) ?: return
        if (chosen == mode || state != LiveState.IDLE) return
        mode = chosen
        wantedMode = chosen.key
        log("Modo escolhido: ${chosen.label}")
        updateQualityLabels()
        saveSettings()
        ensurePreview()
    }

    /** Troca a fonte de vídeo; durante a transmissão, só se a nova aceitar o modo atual. */
    private fun selectSource(key: String) {
        val s = stream ?: return
        if (key == sourceKey) return
        val live = state != LiveState.IDLE
        if (live && mode !in modesFor(key)) {
            screen.setItems(screen.camera, listOf(CARD_NAME) + cameras.map { it.name }, sourceIndex())
            fail("${sourceName(key)} não faz ${mode.label}. Pare a transmissão para trocar.")
            return
        }
        val previous = sourceKey
        val previousPhone = phoneSource
        try {
            if (!live) stopPreview(s)
            s.changeVideoSource(makeSource(key))
            sourceKey = key
            controls.select(key, phone(key), phoneSource)
            log("Fonte de vídeo: ${sourceName(key)}")
            applyMirror(s)
            if (live && screen.audio.isChecked) {
                val microphone = microphoneFor(key)
                if (microphone != null) s.changeAudioSource(microphone)
                else log("Sem áudio USB: o áudio continua o anterior")
            }
        } catch (e: Exception) {
            log(Log.getStackTraceString(e))
            fail("Não consegui trocar para ${sourceName(key)}: ${e.message}")
            sourceKey = previous
            phoneSource = previousPhone
            controls.select(previous, phone(previous), previousPhone)
            screen.setItems(screen.camera, listOf(CARD_NAME) + cameras.map { it.name }, sourceIndex())
        }
        if (!live) {
            preparedKey = ""
            refreshModes()
            ensurePreview()
        }
        saveSettings()
        renderStatus()
    }

    /** A câmera frontal entrega a imagem espelhada; no OBS ela deve sair normal. */
    private fun applyMirror(s: SrtStream) {
        s.getGlInterface().setIsStreamHorizontalFlip(phone(sourceKey)?.front == true)
    }

    /** Virar o celular de um lado para o outro não recria a tela, então o giro é ajustado aqui. */
    private fun watchRotation() {
        val manager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (phone(sourceKey) == null) return
                stream?.getGlInterface()?.setCameraOrientation(PhoneCameraSource.rotation(this@MainActivity))
            }
        }
        manager.registerDisplayListener(listener, handler)
        displayListener = listener
    }

    // ---- LUTs ----

    private fun pickLuts() {
        // o seletor de arquivos tira o app da tela, e o Android pode cortar a câmera nesse tempo
        if (state != LiveState.IDLE) return fail("Pare a transmissão para importar um LUT.")
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*") // .cube não tem um tipo próprio no Android
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, PICK_LUTS)
        } catch (e: ActivityNotFoundException) {
            fail("Este aparelho não tem um seletor de arquivos.")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != PICK_LUTS || resultCode != RESULT_OK || data == null) return
        val several = data.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }
        controls.importLuts(several ?: listOfNotNull(data.data))
    }

    private fun confirmDeleteLut() {
        AlertDialog.Builder(this)
            .setMessage("Excluir o LUT \"${controls.settings.lut}\" do app?")
            .setPositiveButton("Excluir") { _, _ -> controls.deleteLut() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---- vídeo ----

    private fun videoKey() =
        "$sourceKey-${screen.codec.selectedItemPosition}-${screen.quality.selectedItemPosition}-${mode.key}"

    /** Prepara o codificador (só quando codec ou qualidade mudam) e liga a prévia. */
    private fun ensurePrepared(s: SrtStream): Boolean {
        if (videoKey() != preparedKey) {
            stopPreview(s)
            val bitrate = Cameras.bitrate(bitrates[screen.quality.selectedItemPosition.coerceAtLeast(0)], mode)
            val codec = if (screen.codec.selectedItemPosition == 1) VideoCodec.H265 else VideoCodec.H264
            s.setVideoCodec(codec)
            // H.264: tenta High Profile (mais qualidade); se o aparelho recusar, usa o padrão
            var ok = codec == VideoCodec.H264 && s.prepareVideo(
                mode.width, mode.height, bitrate, mode.fps, iFrameInterval = 2,
                profile = CodecProfileLevel.AVCProfileHigh, level = Cameras.h264Level(mode)
            )
            if (!ok) ok = s.prepareVideo(mode.width, mode.height, bitrate, mode.fps, iFrameInterval = 2)
            if (!ok) {
                fail("Este aparelho não conseguiu preparar o vídeo ${mode.label}. Escolha um modo menor ou outro codec.")
                return false
            }
            preparedKey = videoKey()
            applyMirror(s)
            log("Vídeo preparado: ${mode.label}, ${bitrate / 1_000_000} Mbps")
        }
        if (surfaceReady && !s.isOnPreview) startPreview(s)
        return true
    }

    private fun ensurePreview() {
        val s = stream ?: return
        if (!surfaceReady) return
        try {
            if (s.isStreaming) {
                if (!s.isOnPreview) startPreview(s)
            } else {
                ensurePrepared(s)
            }
        } catch (e: Exception) {
            log(Log.getStackTraceString(e))
            fail("Erro na prévia: ${e.message}")
        }
    }

    private fun startPreview(s: SrtStream) {
        s.startPreview(screen.preview)
        controls.attach(s.getGlInterface())
    }

    // A biblioteca desliga o OpenGL em outra thread e espera no máximo 100 ms. Religar ou liberar
    // antes de isso terminar derruba o app (liberação em duplicidade), então damos uma folga.
    private fun stopPreview(s: SrtStream) {
        if (!s.isOnPreview) return
        s.stopPreview()
        SystemClock.sleep(200)
    }

    private fun release(s: SrtStream) {
        if (s.isStreaming) s.stopStream()
        stopPreview(s)
        SystemClock.sleep(300) // cobre também a prévia desligada quando a tela saiu de cena
        s.release()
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
                microphone = microphoneFor(sourceKey)
                if (microphone == null) {
                    fail("Nenhum áudio USB encontrado. Desligue o áudio ou reconecte a placa.")
                    return
                }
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
            log("Iniciando: $host:$port, áudio=$withAudio, latência=$latency ms, ${sourceName(sourceKey)}, ${mode.label}")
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
        refreshModes() // a câmera pode ter sido trocada durante a transmissão
        ensurePreview()
    }

    private fun lockSettings(locked: Boolean) {
        // a câmera continua livre: dá para trocar durante a transmissão
        listOf<View>(screen.ip, screen.port, screen.audio, screen.codec, screen.quality, screen.latency, screen.resolution)
            .forEach { it.isEnabled = !locked }
    }

    private fun audioInputs(): List<AudioDeviceInfo> {
        val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
    }

    private fun usbAudioDevices() = audioInputs().filter {
        it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    /** O áudio acompanha a câmera: placa usa o áudio USB, o celular usa o próprio microfone. */
    private fun microphoneFor(key: String): MicrophoneSource? {
        val device = if (phone(key) == null) {
            val usb = usbAudioDevices().firstOrNull()
            if (usb == null && testSource == null) return null
            usb
        } else {
            // com a placa conectada o Android tende a usar o áudio dela, então o microfone é fixado
            audioInputs().firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        }
        val source = if (phone(key) == null) MediaRecorder.AudioSource.DEFAULT else MediaRecorder.AudioSource.CAMCORDER
        return MicrophoneSource(source).also { if (device != null) it.setPreferredDevice(device) }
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
        screen.status.text = listOf(if (state == LiveState.IDLE) sourceStatus else "", mainStatus, tallyStatus)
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
        screen.grid.setSelection(saved.getInt("grid", 0).coerceIn(Grid.entries.indices))
        screen.tally.isChecked = saved.getBoolean("tally", false)
        screen.obsPort.setText(saved.getString("obsPort", "4455"))
        screen.obsPassword.setText(saved.getString("obsPassword", ""))
        screen.obsSource.setText(saved.getString("obsSource", ""))
        sourceKey = saved.getString("camera", USB) ?: USB
        wantedMode = saved.getString("mode", "1080p30") ?: "1080p30"
    }

    private fun saveSettings() {
        getPreferences(Context.MODE_PRIVATE).edit()
            .putString("ip", screen.ip.text.toString().trim())
            .putString("port", screen.port.text.toString())
            .putBoolean("audio", screen.audio.isChecked)
            .putInt("codec", screen.codec.selectedItemPosition)
            .putInt("quality", screen.quality.selectedItemPosition)
            .putInt("latency", screen.latency.selectedItemPosition)
            .putInt("grid", screen.grid.selectedItemPosition)
            .putBoolean("tally", screen.tally.isChecked)
            .putString("obsPort", screen.obsPort.text.toString())
            .putString("obsPassword", screen.obsPassword.text.toString())
            .putString("obsSource", screen.obsSource.text.toString().trim())
            .putString("camera", sourceKey)
            .putString("mode", wantedMode)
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
            appendLine(if (phone(sourceKey) == null) "Placa não detectada." else "Placa não selecionada.")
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
        appendLine("Câmeras do celular:")
        cameras.forEach { camera ->
            appendLine("${camera.name} [id ${camera.id}]: ${camera.modes.joinToString { it.label }}")
            val limits = camera.manual
            appendLine(
                if (limits == null) "  sem ISO e obturador manuais"
                else "  manual: ISO ${limits.iso.lower} a ${limits.iso.upper}, obturador ${limits.shutter.lower / 1000} a " +
                    "${limits.shutter.upper / 1000} µs, abertura ${limits.apertures.joinToString { "f/$it" }}"
            )
            val focus = camera.focus
            appendLine(
                if (focus == null) "  foco fixo"
                else "  foco: " + FocusMode.entries.filter(focus::allows).joinToString { it.label } +
                    ", mais perto ${focus.nearest} dioptrias, em metros: ${if (focus.metric) "sim" else "não"}"
            )
            if (camera.slowMotion.isNotEmpty()) appendLine("  só em câmera lenta: ${camera.slowMotion}")
        }
        appendLine("Em uso: ${sourceName(sourceKey)}, ${mode.label}")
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
        when {
            screen.isMenuOpen -> screen.closeMenu()
            screen.adjust.opened != null -> controls.close()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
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

    override fun onPause() {
        saveSettings()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        displayListener?.let { (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it) }
        tally?.stop()
        controls.release()
        stream?.let { release(it) }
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
            if (framesStuck >= 3) "Conectado, mas a câmera não está entregando imagem."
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
