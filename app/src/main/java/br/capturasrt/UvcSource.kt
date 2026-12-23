package br.capturasrt

import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.OrientationForced
import com.pedro.encoder.input.sources.video.VideoSource
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera

/** Placa de captura UVC, pedindo explicitamente a resolução e o fps desejados. */
class UvcSource(
    private val onInfo: (String) -> Unit,
    /** Chamado quando a placa informa os modos que aceita. */
    private val onSizes: (List<Size>) -> Unit,
) : VideoSource() {

    private var helper: ICameraHelper? = null
    private var surface: Surface? = null
    private var running = false
    private var opened = false
    private var released = false
    /** Largura, altura e fps com que a placa está aberta. */
    private var configured = ""
    private val main = Handler(Looper.getMainLooper())

    /** Dados da placa aberta, usados no diagnóstico. */
    var cardDevice: UsbDevice? = null
        private set
    var cardSizes: List<Size> = emptyList()
        private set

    override fun create(width: Int, height: Int, fps: Int, rotation: Int) = true

    // A placa fica aberta entre a prévia e a transmissão: só a superfície de saída é trocada.
    // Fechar e reabrir o USB a cada toque em "Transmitir" pode deixar a imagem preta.
    override fun start(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
        if (running) return
        surfaceTexture.setDefaultBufferSize(width, height)
        val output = Surface(surfaceTexture)
        surface = output
        running = true
        val camera = helper
        if (camera == null) {
            helper = CameraHelper().apply { setStateCallback(callback) }
        } else if (opened) {
            if (configured != wanted()) {
                camera.stopPreview()
                apply(camera)
                camera.startPreview()
            }
            camera.addSurface(output, false)
        }
    }

    private fun wanted() = "${width}x$height@$fps"

    private fun apply(camera: ICameraHelper) {
        // cópia, para que o ajuste de fps não altere a lista do diagnóstico
        val size = choose(cardSizes)?.clone() ?: return
        if (supportsFps(size)) size.fps = fps
        camera.previewSize = size
        configured = wanted()
        val format = if (size.type == UVCCamera.UVC_VS_FRAME_MJPEG) "MJPEG" else "sem compressão"
        info("Placa: ${size.width}x${size.height} @ ${size.fps} fps ($format)")
    }

    override fun stop() {
        surface?.let {
            helper?.removeSurface(it)
            it.release()
        }
        surface = null
        running = false
    }

    override fun release() {
        released = true
        stop()
        helper?.release()
        helper = null
        opened = false
    }

    override fun isRunning() = running

    override fun getOrientationConfig() = OrientationConfig(forced = OrientationForced.LANDSCAPE)

    private fun info(text: String) {
        main.post { if (!released) onInfo(text) }
    }

    private fun sizes(list: List<Size>) {
        main.post { if (!released) onSizes(list) }
    }

    private fun supportsFps(s: Size) = s.fps == fps || s.fpsList?.contains(fps) == true

    /** Preferência: tamanho exato, depois o fps pedido, depois MJPEG, depois o maior. */
    private fun choose(sizes: List<Size>): Size? = sizes.maxWithOrNull(
        compareBy<Size>(
            { it.width == width && it.height == height },
            { supportsFps(it) },
            { it.type == UVCCamera.UVC_VS_FRAME_MJPEG },
            { it.width * it.height }
        )
    )

    private val callback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            helper?.selectDevice(device)
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            helper?.openCamera()
        }

        override fun onCameraOpen(device: UsbDevice) {
            val camera = helper ?: return
            cardDevice = device
            cardSizes = camera.supportedSizeList ?: emptyList()
            apply(camera)
            camera.startPreview()
            opened = true
            surface?.let { camera.addSurface(it, false) }
            sizes(cardSizes)
        }

        override fun onCameraClose(device: UsbDevice) {
            opened = false
        }
        override fun onDeviceClose(device: UsbDevice) {
            opened = false
        }
        override fun onDetach(device: UsbDevice) {
            opened = false
            cardDevice = null
            cardSizes = emptyList()
            configured = ""
            info("Placa de captura desconectada")
        }
        override fun onCancel(device: UsbDevice) {
            info("Permissão USB negada")
        }
    }
}
