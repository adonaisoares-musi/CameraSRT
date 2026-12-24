package br.capturasrt

import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.util.Range
import android.util.Size
import com.serenegiant.usb.UVCCamera
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import com.serenegiant.usb.Size as UvcSize

/** Resolução e quadros por segundo enviados ao OBS. */
data class VideoMode(val width: Int, val height: Int, val fps: Int) {
    val key get() = "${height}p$fps"
    val label get() = "${if (height == 2160) "4K" else "${height}p"} $fps fps"
}

data class PhoneCamera(
    val id: String,
    val name: String,
    val front: Boolean,
    val modes: List<VideoMode>,
    val fpsRanges: List<Range<Int>>,
    val continuousFocus: Boolean,
    /** Modos que o aparelho só libera como câmera lenta. Aparecem apenas no diagnóstico. */
    val slowMotion: String,
    /** Compensação da exposição automática, em passos de [evStep] pontos. */
    val evRange: Range<Int>?,
    val evStep: Float,
    /** Limites do controle manual; nulo se a câmera não permite. */
    val manual: ManualLimits?,
    /** Nulo se a lente é de foco fixo. */
    val focus: FocusLimits?,
    /** Área do sensor em que o foco é informado, e quanto ele está girado no aparelho. */
    val sensorArea: Rect,
    val sensorOrientation: Int,
)

data class ManualLimits(val iso: Range<Int>, val shutter: Range<Long>, val apertures: List<Float>)

object Cameras {
    private val sizes = listOf(1920 to 1080, 1280 to 720, 2560 to 1440, 3840 to 2160)
    private val rates = listOf(30, 60, 120)
    private val all = sizes.flatMap { (w, h) -> rates.map { VideoMode(w, h, it) } }
    private val order = compareBy<VideoMode>({ it.height }, { it.fps })

    /** Usado enquanto a placa de captura ainda não informou o que aceita. */
    val cardDefault = listOf(
        VideoMode(1280, 720, 30), VideoMode(1280, 720, 60),
        VideoMode(1920, 1080, 30), VideoMode(1920, 1080, 60),
    )

    fun cardModes(card: List<UvcSize>): List<VideoMode> = all.filter { mode ->
        card.any {
            it.width == mode.width && it.height == mode.height && it.type == UVCCamera.UVC_VS_FRAME_MJPEG &&
                (it.fps == mode.fps || it.fpsList?.contains(mode.fps) == true)
        }
    }.sortedWith(order)

    fun phoneCameras(context: Context): List<PhoneCamera> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val found = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
            .mapNotNull { id -> runCatching { read(manager, id) }.getOrNull() }
            .filter { it.modes.isNotEmpty() }
        val seen = mutableMapOf<String, Int>()
        return found.map { camera ->
            val count = (seen[camera.name] ?: 0) + 1
            seen[camera.name] = count
            if (count == 1) camera else camera.copy(name = "${camera.name} ($count)")
        }
    }

    private fun read(manager: CameraManager, id: String): PhoneCamera? {
        val info = manager.getCameraCharacteristics(id)
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val outputs = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()

        val modes = all.filter { mode ->
            val size = Size(mode.width, mode.height)
            if (size !in outputs) return@filter false
            val frameTime = map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
            val fastEnough = frameTime == 0L || 1e9 / frameTime >= mode.fps - 0.5
            fastEnough && ranges.any {
                if (mode.fps == 30) it.lower <= 30 && it.upper >= 30 else it.upper == mode.fps
            }
        }.sortedWith(order)

        val facing = info.get(CameraCharacteristics.LENS_FACING)
        val front = facing == CameraCharacteristics.LENS_FACING_FRONT
        val focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sensor = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        // distância focal equivalente à de uma câmera 35 mm
        val equivalent = if (focal != null && sensor != null) {
            (focal * 43.27 / hypot(sensor.width.toDouble(), sensor.height.toDouble())).roundToInt()
        } else null
        val kind = when {
            front -> "Frontal"
            facing == CameraCharacteristics.LENS_FACING_EXTERNAL -> "Externa"
            equivalent != null && equivalent < 21 -> "Traseira ultra-angular"
            equivalent != null && equivalent > 45 -> "Traseira teleobjetiva"
            else -> "Traseira"
        }
        val name = if (equivalent == null) kind else "$kind $equivalent mm"

        val slow = runCatching {
            map.highSpeedVideoSizes.orEmpty().filter { it.width >= 1280 }.joinToString { size ->
                val top = map.getHighSpeedVideoFpsRangesFor(size).maxOf { it.upper }
                "${size.width}x${size.height} até $top fps"
            }
        }.getOrDefault("")

        val focusModes = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val continuous = focusModes.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

        val abilities = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val iso = info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val shutter = info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val sensorControl = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in abilities
        val manual = if (sensorControl && iso != null && shutter != null) {
            val apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList().orEmpty()
            ManualLimits(iso, shutter, apertures.sorted())
        } else null
        return PhoneCamera(
            id, name, front, modes, ranges, continuous, slow,
            info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE),
            info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f,
            manual, readFocus(info, focusModes),
            info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 1920, 1080),
            info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
        )
    }

    private fun readFocus(info: CameraCharacteristics, modes: IntArray): FocusLimits? {
        val nearest = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val calibration = info.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
        val areas = info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val faceModes = info.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
        val limits = FocusLimits(
            nearest = if (CameraCharacteristics.CONTROL_AF_MODE_OFF in modes) nearest else 0f,
            metric = calibration != null && calibration != CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED,
            area = areas > 0 && CameraCharacteristics.CONTROL_AF_MODE_AUTO in modes,
            faceMode = faceModes.filter { it != CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_OFF }.maxOrNull(),
        )
        return limits.takeIf { it.area || it.nearest > 0f }
    }

    fun mime(h265: Boolean) = if (h265) "video/hevc" else "video/avc"

    /** Algum codificador do aparelho declara que aguenta este tamanho e fps? */
    fun encoderSupports(mime: String, mode: VideoMode): Boolean = encoders.any { codec ->
        codec.supportedTypes.any { it.equals(mime, true) } && runCatching {
            codec.getCapabilitiesForType(mime).videoCapabilities
                ?.areSizeAndRateSupported(mode.width, mode.height, mode.fps.toDouble()) == true
        }.getOrDefault(false)
    }

    private val encoders by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder } }

    /** Taxa em bits/s para o modo, partindo da taxa de referência em 1080p30. */
    fun bitrate(reference: Int, mode: VideoMode): Int {
        val size = mode.width * mode.height / (1920.0 * 1080.0)
        val mbps = reference * size.pow(0.75) * (mode.fps / 30.0).pow(0.6)
        // acima disso o Wi-Fi do celular dificilmente entrega
        return mbps.roundToInt().coerceAtMost(60) * 1_000_000
    }

    /** Menor nível H.264 que comporta o modo. */
    fun h264Level(mode: VideoMode): Int {
        val blocks = ((mode.width + 15) / 16) * ((mode.height + 15) / 16)
        val perSecond = blocks * mode.fps
        return when {
            blocks <= 8192 && perSecond <= 245_760 -> CodecProfileLevel.AVCLevel41
            blocks <= 8704 && perSecond <= 522_240 -> CodecProfileLevel.AVCLevel42
            blocks <= 22_080 && perSecond <= 589_824 -> CodecProfileLevel.AVCLevel5
            perSecond <= 983_040 -> CodecProfileLevel.AVCLevel51
            else -> CodecProfileLevel.AVCLevel52
        }
    }
}
