package br.capturasrt

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Range
import android.view.Display
import android.view.Surface
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.video.VideoSource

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
            @Suppress("DEPRECATION")
            opened.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (output !== surface) return
                    try {
                        session.setRepeatingRequest(request.build(), null, main)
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
        device?.close()
        device = null
        surface.release()
    }

    override fun release() = stop()

    override fun isRunning() = output != null

    override fun getOrientationConfig() = OrientationConfig(cameraOrientation = rotation(context), isPortrait = false)

    companion object {
        /** Giro da imagem da câmera para o celular deitado, de um lado ou do outro. */
        fun rotation(context: Context): Int {
            val display = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            return if (display.getDisplay(Display.DEFAULT_DISPLAY)?.rotation == Surface.ROTATION_270) 90 else 270
        }
    }
}
