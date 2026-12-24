package br.capturasrt

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.view.Display
import android.view.Surface
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.video.VideoSource
import kotlin.math.abs

/** Exposição fixa, com o automático desligado. Obturador em nanossegundos. */
data class Manual(val iso: Int, val shutter: Long, val aperture: Float?)

/** O que a câmera usou de fato num quadro. */
data class Metered(val iso: Int, val shutter: Long, val aperture: Float?)

/** Uma câmera do próprio celular, na resolução e fps escolhidos. Tudo roda na thread da tela. */
class PhoneCameraSource(
    private val context: Context,
    val camera: PhoneCamera,
    private val onError: (String) -> Unit,
) : VideoSource() {

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())
    private var device: CameraDevice? = null
    /** Superfície da abertura atual; nula quando parada. */
    private var output: Surface? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null

    private var manual: Manual? = null
    private var evSteps = 0
    private var adjustPending = false
    private var lastMetered = 0L
    var onMetered: ((Metered) -> Unit)? = null

    private var focus = Focus()
    private var defaultFocus: Int? = null
    /** Falta mandar a câmera focar na área escolhida. */
    private var triggerPending = false
    /** Os quadros que chegam ainda são de antes do pedido de foco. */
    private var awaitingTrigger = false
    private var focusState = FocusState.SEARCHING
    private val tracker = FaceTracker()
    private var faces: List<RectF> = emptyList()
    private var faceArea: Rect? = null
    private var lastFaces = 0L
    /** Posição atual da lente, em dioptrias. */
    var lensDistance: Float? = null
        private set
    var onFocus: ((FocusInfo) -> Unit)? = null

    fun setFocus(new: Focus) {
        if (new == focus) return
        if (new.mode != focus.mode) {
            tracker.reset()
            faces = emptyList()
            faceArea = null
        }
        focus = new
        focusState = FocusState.SEARCHING
        triggerPending = new.mode == FocusMode.AREA
        schedule()
    }

    /** Passa a acompanhar o rosto tocado; falso se não há rosto ali. */
    fun pickFace(x: Float, y: Float) = tracker.pick(faces, x, y, SystemClock.uptimeMillis())

    private fun sensorMap(): SensorMap {
        val display = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val degrees = (display.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_90) * 90
        // a frontal aparece espelhada na prévia
        return SensorMap(camera.sensorArea, SensorMap.turn(camera.sensorOrientation, degrees, camera.front), camera.front)
    }

    private fun fillFocus(request: CaptureRequest.Builder) {
        val limits = camera.focus ?: return
        val mode = when (focus.mode) {
            FocusMode.AUTO -> defaultFocus
            FocusMode.AREA -> CaptureRequest.CONTROL_AF_MODE_AUTO
            FocusMode.PERSON -> if (camera.continuousFocus) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else defaultFocus
            FocusMode.MANUAL -> CaptureRequest.CONTROL_AF_MODE_OFF
        }
        if (mode != null) request.set(CaptureRequest.CONTROL_AF_MODE, mode)
        if (focus.mode == FocusMode.MANUAL) request.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus.distance)
        if (limits.area) {
            val area = when (focus.mode) {
                FocusMode.AREA -> sensorMap().around(focus.x, focus.y, AREA_SIZE)
                FocusMode.PERSON -> faceArea
                else -> null
            }
            // peso zero quer dizer "sem área": a câmera usa a cena toda
            val region = if (area == null) MeteringRectangle(0, 0, 0, 0, 0)
            else MeteringRectangle(area, MeteringRectangle.METERING_WEIGHT_MAX)
            request.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
        }
        if (limits.faceMode != null) {
            request.set(
                CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                if (focus.mode == FocusMode.PERSON) limits.faceMode else CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
            )
        }
    }

    /** Manda focar uma vez. Depois disso a lente fica parada até um novo pedido. */
    private fun trigger(session: CameraCaptureSession, request: CaptureRequest.Builder) {
        awaitingTrigger = true
        focusState = FocusState.SEARCHING
        for (step in intArrayOf(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL, CaptureRequest.CONTROL_AF_TRIGGER_START)) {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, step)
            session.capture(request.build(), results, main)
        }
        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
    }

    private fun readFocus(request: CaptureRequest, result: TotalCaptureResult, now: Long) {
        lensDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        when (focus.mode) {
            FocusMode.AREA -> {
                if (request.get(CaptureRequest.CONTROL_AF_TRIGGER) == CaptureRequest.CONTROL_AF_TRIGGER_START) awaitingTrigger = false
                if (awaitingTrigger) return
                val state = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> FocusState.LOCKED
                    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> FocusState.FAILED
                    else -> FocusState.SEARCHING
                }
                if (state == focusState) return
                focusState = state
                onFocus?.invoke(FocusInfo(state, emptyList(), -1))
            }
            FocusMode.PERSON -> {
                if (now - lastFaces < 100) return
                lastFaces = now
                val map = sensorMap()
                val found = result.get(CaptureResult.STATISTICS_FACES).orEmpty().map { it.bounds }
                faces = found.map(map::toPreview)
                val target = tracker.update(faces, now)
                val area = when {
                    target >= 0 -> map.clip(found[target])
                    tracker.lost -> null
                    // sumiu por um instante: mantém o foco onde a pessoa estava
                    else -> faceArea
                }
                if (moved(faceArea, area)) {
                    faceArea = area
                    schedule()
                }
                onFocus?.invoke(FocusInfo(if (target >= 0) FocusState.LOCKED else FocusState.SEARCHING, faces, target))
            }
            else -> {}
        }
    }

    /** Ignora o tremor da detecção, para a lente não ficar corrigindo à toa. */
    private fun moved(from: Rect?, to: Rect?): Boolean {
        if (from == null || to == null) return from != to
        val limit = from.width() / 5
        return abs(from.centerX() - to.centerX()) > limit || abs(from.centerY() - to.centerY()) > limit ||
            abs(from.width() - to.width()) > limit
    }

    /** Muda a exposição sem reabrir a câmera; [manual] nulo deixa no automático com [evSteps] de compensação. */
    fun adjust(manual: Manual?, evSteps: Int) {
        if (manual == this.manual && evSteps == this.evSteps) return
        this.manual = manual
        this.evSteps = evSteps
        schedule()
    }

    private fun schedule() {
        // o dedo no controle gera dezenas de mudanças por segundo: junta as próximas numa só
        if (adjustPending) return
        adjustPending = true
        main.postDelayed({
            adjustPending = false
            try {
                repeat()
            } catch (e: Exception) {
                onError("A câmera não aceitou o ajuste: ${e.message}")
            }
        }, 40)
    }

    private fun repeat() {
        val session = session ?: return
        val request = request ?: return
        val fixed = manual
        if (fixed == null) {
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
        } else {
            val frame = 1_000_000_000L / fps
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            request.set(CaptureRequest.SENSOR_SENSITIVITY, fixed.iso)
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, fixed.shutter.coerceAtMost(frame))
            request.set(CaptureRequest.SENSOR_FRAME_DURATION, frame)
            if (fixed.aperture != null) request.set(CaptureRequest.LENS_APERTURE, fixed.aperture)
        }
        fillFocus(request)
        session.setRepeatingRequest(request.build(), results, main)
        if (triggerPending) {
            triggerPending = false
            trigger(session, request)
        }
    }

    private val results = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(from: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val now = SystemClock.uptimeMillis()
            if (from !== session) return
            readFocus(request, result, now)
            if (now - lastMetered < 400) return
            lastMetered = now
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0 } ?: return
            onMetered?.invoke(Metered(iso, shutter, result.get(CaptureResult.LENS_APERTURE)))
        }
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int) = true

    override fun start(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
        if (output != null) return
        surfaceTexture.setDefaultBufferSize(width, height)
        val surface = Surface(surfaceTexture)
        output = surface
        connect(surface, attempts = 3)
    }

    // Ao trocar de fonte, a anterior pode demorar um instante para soltar a superfície:
    // por isso uma falha é tentada de novo antes de virar aviso.
    @SuppressLint("MissingPermission")
    private fun connect(surface: Surface, attempts: Int) {
        if (output !== surface) return
        try {
            manager.openCamera(camera.id, object : CameraDevice.StateCallback() {
                override fun onOpened(opened: CameraDevice) {
                    if (output !== surface) return opened.close()
                    device = opened
                    configure(opened, surface, attempts)
                }

                override fun onDisconnected(lost: CameraDevice) = fail(surface, lost, "A câmera foi interrompida", attempts)

                override fun onError(failed: CameraDevice, error: Int) =
                    fail(surface, failed, "Erro $error na câmera", attempts)
            }, main)
        } catch (e: Exception) {
            fail(surface, null, "Não consegui abrir a câmera: ${e.message}", attempts)
        }
    }

    private fun configure(opened: CameraDevice, surface: Surface, attempts: Int) {
        val refused = "Esta câmera não aceitou ${width}x$height a $fps fps"
        try {
            val request = opened.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            request.addTarget(surface)
            fpsRange()?.let { request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (camera.continuousFocus) {
                request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            defaultFocus = request.get(CaptureRequest.CONTROL_AF_MODE)
            @Suppress("DEPRECATION")
            opened.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (output !== surface) return
                    try {
                        this@PhoneCameraSource.request = request
                        session = configured
                        // câmera reaberta perde a trava: foca de novo na mesma área
                        triggerPending = focus.mode == FocusMode.AREA
                        repeat()
                    } catch (e: Exception) {
                        fail(surface, opened, "$refused: ${e.message}", attempts)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = fail(surface, opened, refused, attempts)
            }, main)
        } catch (e: Exception) {
            fail(surface, opened, "$refused: ${e.message}", attempts)
        }
    }

    /** Prefere o fps fixo, para os quadros saírem em intervalos regulares. */
    private fun fpsRange(): Range<Int>? =
        camera.fpsRanges.filter { it.upper == fps }.maxByOrNull { it.lower }
            ?: camera.fpsRanges.filter { it.lower <= fps && it.upper >= fps }.minByOrNull { it.upper }

    private fun fail(surface: Surface, opened: CameraDevice?, message: String, attempts: Int) {
        opened?.close()
        if (output !== surface) return
        device = null
        session = null
        if (attempts > 1) {
            main.postDelayed({ connect(surface, attempts - 1) }, 500)
        } else {
            stop()
            onError(message)
        }
    }

    override fun stop() {
        val surface = output ?: return
        output = null
        session = null
        device?.close()
        device = null
        surface.release()
    }

    override fun release() = stop()

    override fun isRunning() = output != null

    override fun getOrientationConfig() = OrientationConfig(cameraOrientation = rotation(context), isPortrait = false)

    companion object {
        /** Lado da área de foco, em fração da largura do vídeo. */
        const val AREA_SIZE = 0.1f

        /** Giro da imagem da câmera para o celular deitado, de um lado ou do outro. */
        fun rotation(context: Context): Int {
            val display = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            return if (display.getDisplay(Display.DEFAULT_DISPLAY)?.rotation == Surface.ROTATION_270) 90 else 270
        }
    }
}
