package br.capturasrt

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Looper
import android.util.Log
import android.widget.Spinner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.OrientationForced
import com.pedro.encoder.input.sources.video.BitmapSource
import com.pedro.encoder.input.sources.video.VideoSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Timer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.schedule

/** No emulador, 10.0.2.2 é o computador que roda o ffmpeg recebendo o SRT (ver ci/teste.sh). */
@RunWith(AndroidJUnit4::class)
class TransmissaoTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private lateinit var activity: MainActivity
    private val watchdog = Timer()

    @Before
    fun vigiar() {
        // se algo travar, registra onde a thread da tela parou
        watchdog.schedule(150_000) {
            Looper.getMainLooper().thread.stackTrace.forEach { Log.e("CameraSRT", "tela parada em: $it") }
        }
    }

    @After
    fun cleanup() {
        watchdog.cancel()
        MainActivity.testSource = null
    }

    @Test
    fun transmiteSemAudioComTelasEReinicio() {
        abrir(port = 9000, audio = false).use {
            shot("1-parado")
            main { it.screen.menuButton.performClick() }
            assertTrue(main { it.screen.isMenuOpen })
            shot("2-menu")
            main { it.screen.scrim.performClick() }
            assertFalse(main { it.screen.isMenuOpen })

            tapRec()
            waitState(LiveState.LIVE)
            Thread.sleep(8000)
            shot("3-ao-vivo")
            main {
                it.screen.tally.isChecked = true
                it.onTally(TallyState.PREVIEW)
            }
            shot("4-tally-preview")
            main { it.onTally(TallyState.PROGRAM) }
            shot("5-tally-programa")
            main { it.screen.tally.isChecked = false }

            tapRec()
            waitState(LiveState.IDLE)
            Thread.sleep(2000)
            passo("segunda transmissão sem fechar o app")
            tapRec()
            waitState(LiveState.LIVE)
            Thread.sleep(7000)
            tapRec()
            waitState(LiveState.IDLE)
            passo("fechando")
        }
    }

    @Test
    fun transmiteComAudio() {
        abrir(port = 9001, audio = true).use {
            tapRec()
            waitState(LiveState.LIVE)
            Thread.sleep(10000)
            tapRec()
            waitState(LiveState.IDLE)
            passo("fechando")
        }
    }

    /** Escolhe pelo menu, como a pessoa faria. */
    private fun escolher(lista: (Screen) -> Spinner, item: String) {
        main { it.screen.menuButton.performClick() }
        waitFor("opção $item") { main { a -> posicao(lista(a.screen), item) >= 0 } }
        main { lista(it.screen).setSelection(posicao(lista(it.screen), item)) }
        Thread.sleep(1500)
        main { it.screen.scrim.performClick() }
        passo("escolhido $item")
        Thread.sleep(1500)
    }

    private fun posicao(spinner: Spinner, item: String) =
        (0 until spinner.count).firstOrNull { spinner.getItemAtPosition(it).toString().startsWith(item) } ?: -1

    private fun opcoes(spinner: Spinner) = (0 until spinner.count).joinToString { spinner.getItemAtPosition(it).toString() }

    @Test
    fun cameraDoCelularComTrocaAoVivo() {
        abrir(port = 9002, audio = true).use {
            passo("câmeras: " + main { opcoes(it.screen.camera) })
            escolher({ it.camera }, "Traseira")
            passo("modos: " + main { opcoes(it.screen.resolution) })
            shot("8-camera-traseira")
            tapRec()
            waitState(LiveState.LIVE)
            Thread.sleep(8000)
            escolher({ it.camera }, "Placa")
            Thread.sleep(6000)
            assertEquals(LiveState.LIVE, main { it.state })
            escolher({ it.camera }, "Frontal")
            Thread.sleep(6000)
            shot("9-frontal-ao-vivo")
            assertEquals(LiveState.LIVE, main { it.state })
            escolher({ it.camera }, "Traseira")
            Thread.sleep(6000)
            assertEquals(LiveState.LIVE, main { it.state })
            tapRec()
            waitState(LiveState.IDLE)
            escolher({ it.camera }, "Placa")
            passo("fechando")
        }
    }

    /** Foto direto do sensor, sem girar nem espelhar: serve de gabarito para a imagem transmitida. */
    @Test
    fun referenciaDasCameras() {
        abrir(port = 9004, audio = false).use {
            val manager = context.getSystemService(CameraManager::class.java)
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            manager.cameraIdList.forEach { id ->
                val info = manager.getCameraCharacteristics(id)
                passo("camera $id: sensor ${info.get(CameraCharacteristics.SENSOR_ORIENTATION)}, tela ${display.rotation}")
                foto(manager, id, "12-sensor-$id")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun foto(manager: CameraManager, id: String, name: String) {
        val thread = HandlerThread("foto").also { it.start() }
        val handler = Handler(thread.looper)
        val sizes = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.JPEG)
        val size = sizes.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }.maxByOrNull { it.width }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }!!
        passo("foto da câmera $id em $size; tamanhos: ${sizes.joinToString()}")
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 4)
        val frames = AtomicInteger()
        val done = CountDownLatch(1)
        var jpeg: ByteArray? = null
        reader.setOnImageAvailableListener({ source ->
            source.acquireNextImage()?.use { image ->
                // os primeiros quadros saem antes de a câmera ajustar a exposição
                val buffer = image.planes[0].buffer
                jpeg = ByteArray(buffer.remaining()).also { buffer.get(it) }
                if (frames.incrementAndGet() == 5) done.countDown()
            }
        }, handler)
        var device: CameraDevice? = null
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(opened: CameraDevice) {
                device = opened
                val request = opened.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                request.addTarget(reader.surface)
                @Suppress("DEPRECATION")
                opened.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        session.setRepeatingRequest(request.build(), null, handler)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        passo("câmera $id: configuração recusada")
                        done.countDown()
                    }
                }, handler)
            }

            override fun onDisconnected(camera: CameraDevice) {
                passo("câmera $id: desconectada")
                done.countDown()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                passo("câmera $id: erro $error")
                done.countDown()
            }
        }, handler)
        done.await(30, TimeUnit.SECONDS)
        passo("câmera $id: ${frames.get()} quadros")
        device?.close()
        reader.close()
        thread.quitSafely()
        val bytes = checkNotNull(jpeg) { "a câmera $id não entregou imagem" }
        val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        val small = Bitmap.createScaledBitmap(full, 640, full.height * 640 / full.width, true)
        val folder = File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(folder, "$name.jpg").outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 60, it) }
    }

    @Test
    fun resolucaoEscolhida() {
        abrir(port = 9003, audio = false).use {
            escolher({ it.resolution }, "720p 60")
            shot("10-menu-720p60")
            tapRec()
            waitState(LiveState.LIVE)
            Thread.sleep(8000)
            tapRec()
            waitState(LiveState.IDLE)
            passo("fechando")
        }
    }

    @Test
    fun semServidorMostraOMotivoNaTela() {
        abrir(port = 9999, audio = false).use {
            tapRec()
            waitFor("aviso de falta de resposta") { status().contains("Sem resposta") }
            assertEquals(LiveState.CONNECTING, main { it.state })
            shot("6-sem-resposta")
            tapRec()
            waitState(LiveState.IDLE)
            passo("fechando")
        }
    }

    private fun abrir(port: Int, audio: Boolean): ActivityScenario<MainActivity> {
        context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit().clear()
            .putString("ip", "10.0.2.2")
            .putString("port", port.toString())
            .putBoolean("audio", audio)
            .commit()
        MainActivity.testSource = { Paisagem(BitmapSource(testImage())) }
        passo("abrindo o app")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity = it }
        Thread.sleep(2000)
        passo("app aberto: ${status()}")
        return scenario
    }

    /** Imagem fixa tratada como a placa de captura: sempre em paisagem, sem girar. */
    private class Paisagem(private val inner: VideoSource) : VideoSource() {
        override fun create(width: Int, height: Int, fps: Int, rotation: Int) = inner.init(width, height, fps, rotation)
        override fun start(surfaceTexture: android.graphics.SurfaceTexture) = inner.start(surfaceTexture)
        override fun stop() = inner.stop()
        override fun release() = inner.release()
        override fun isRunning() = inner.isRunning()
        override fun getOrientationConfig() = OrientationConfig(forced = OrientationForced.LANDSCAPE)
    }

    private fun passo(text: String) {
        Log.i("CameraSRT", "teste: $text")
    }

    private fun <T> main(block: (MainActivity) -> T): T {
        val result = arrayOfNulls<Any>(1)
        instrumentation.runOnMainSync { result[0] = block(activity) }
        @Suppress("UNCHECKED_CAST")
        return result[0] as T
    }

    private fun status(): String = main { it.screen.status.text.toString() }

    private fun tapRec() {
        waitFor("botão REC habilitado") { main { it.screen.rec.isEnabled } }
        passo("toque no REC")
        main { it.screen.rec.performClick() }
        passo("depois do toque: ${status()}")
    }

    private fun waitState(wanted: LiveState) {
        try {
            waitFor("estado $wanted") { main { it.state } == wanted }
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; na tela: ${status()}")
        }
        passo("estado $wanted")
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 45_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("Tempo esgotado esperando $what")
            Thread.sleep(200)
        }
    }

    private fun testImage(): Bitmap {
        val bitmap = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        listOf(Color.GRAY, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.BLUE)
            .forEachIndexed { i, color ->
                paint.color = color
                canvas.drawRect(i * 320f, 0f, (i + 1) * 320f, 1080f, paint)
            }
        paint.color = Color.BLACK
        paint.textSize = 160f
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("IMAGEM DE TESTE", 960f, 600f, paint)
        return bitmap
    }

    private fun shot(name: String) {
        passo("captura $name")
        Thread.sleep(1500)
        val full = instrumentation.uiAutomation.takeScreenshot() ?: return
        val small = Bitmap.createScaledBitmap(full, 1000, full.height * 1000 / full.width, true)
        val folder = File(context.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(folder, "$name.jpg").outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 55, it) }
    }
}
