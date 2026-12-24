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
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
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

    // ---- ajustes de imagem ----

    /** Cor de cada barra da imagem que vai para o codificador, já com os ajustes. */
    private fun barras(): List<IntArray> {
        Thread.sleep(700)
        val done = CountDownLatch(1)
        var photo: Bitmap? = null
        main { it.controls.gl!!.takePhoto { bitmap -> photo = bitmap; done.countDown() } }
        assertTrue("sem imagem do codificador", done.await(10, TimeUnit.SECONDS))
        val image = photo!!
        return (0..5).map { i ->
            val pixel = image.getPixel(image.width * (2 * i + 1) / 12, image.height / 10)
            intArrayOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
        }
    }

    private fun ajustar(control: Control, position: Float) {
        main {
            if (it.screen.adjust.opened != control) it.screen.adjust.button(control).performClick()
            it.screen.adjust.slider.moveTo(position, true)
        }
    }

    private fun zerar(control: Control) = main {
        if (it.screen.adjust.opened != control) it.screen.adjust.button(control).performClick()
        it.screen.adjust.reset.performClick()
    }

    /** Refaz a conta fora da placa de vídeo e compara com o que saiu dela. */
    private fun conferir(nome: String, original: List<IntArray>, conta: (DoubleArray) -> DoubleArray) {
        val saiu = barras()
        val esperado = original.map { cor ->
            conta(DoubleArray(3) { cor[it] / 255.0 }).map { (it.coerceIn(0.0, 1.0) * 255).toInt() }
        }
        passo("$nome: saiu ${saiu.joinToString { it.joinToString("/") }} esperado ${esperado.joinToString { it.joinToString("/") }}")
        saiu.zip(esperado).forEach { (a, b) ->
            (0..2).forEach { assertTrue("$nome: ${a.toList()} em vez de $b", kotlin.math.abs(a[it] - b[it]) <= 5) }
        }
    }

    private fun cores(c: DoubleArray, saturacao: Double, vibracao: Double): DoubleArray {
        val luma = c[0] * 0.2126 + c[1] * 0.7152 + c[2] * 0.0722
        val quanto = saturacao * (1 + vibracao * (1 - (c.max() - c.min())))
        return DoubleArray(3) { luma + (c[it] - luma) * quanto }
    }

    private fun lut(nome: String, pontos: Int, cor: (Double, Double, Double) -> String): Uri {
        val file = File(context.cacheDir, "$nome.cube")
        file.printWriter().use { out ->
            out.println("TITLE \"$nome\"\n# teste\nLUT_3D_SIZE $pontos")
            val n = pontos - 1.0
            for (b in 0 until pontos) for (g in 0 until pontos) for (r in 0 until pontos) out.println(cor(r / n, g / n, b / n))
        }
        return Uri.fromFile(file)
    }

    private fun importar(uri: Uri, nome: String) {
        main { it.controls.importLuts(listOf(uri)) }
        waitFor("LUT $nome") { main { it.controls.look().lut?.name } == nome }
    }

    @Test
    fun ajustesDeImagemELut() {
        File(context.filesDir, "luts").listFiles()?.forEach { it.delete() }
        abrir(port = 9005, audio = false).use {
            val original = barras()
            assertFalse(main { it.screen.adjust.isAvailable(Control.SHUTTER) })

            ajustar(Control.EXPOSURE, 4f / 6)
            assertEquals(1f, main { it.controls.settings.ev })
            conferir("exposição +1", original) { c -> DoubleArray(3) { c[it] * Math.pow(2.0, 1 / 2.2) } }
            shot("13-exposicao")
            ajustar(Control.EXPOSURE, 2f / 6)
            conferir("exposição -1", original) { c -> DoubleArray(3) { c[it] * Math.pow(2.0, -1 / 2.2) } }
            zerar(Control.EXPOSURE)
            conferir("exposição zerada", original) { it }

            ajustar(Control.ISO, 0.75f)
            assertEquals(800, main { it.controls.settings.iso })
            conferir("ISO 800", original) { c -> DoubleArray(3) { c[it] * Math.pow(2.0, 1 / 2.2) } }
            zerar(Control.ISO)

            ajustar(Control.SATURATION, 0f)
            conferir("saturação -100", original) { cores(it, 0.0, 0.0) }
            ajustar(Control.SATURATION, 0.25f)
            conferir("saturação -50", original) { cores(it, 0.5, 0.0) }
            ajustar(Control.VIBRANCE, 0.9f)
            conferir("saturação -50 e vibração +80", original) { cores(it, 0.5, 0.8) }
            zerar(Control.SATURATION)
            conferir("vibração +80", original) { cores(it, 1.0, 0.8) }
            ajustar(Control.VIBRANCE, 0.1f)
            conferir("vibração -80", original) { cores(it, 1.0, -0.8) }
            zerar(Control.VIBRANCE)

            main { it.controls.open(Control.LUT) }
            importar(lut("Neutro", 33) { r, g, b -> "$r $g $b" }, "Neutro")
            conferir("LUT neutro", original) { it }
            importar(lut("Troca", 17) { r, g, b -> "$b ${g * g} $r" }, "Troca")
            conferir("LUT troca", original) { c -> doubleArrayOf(c[2], c[1] * c[1], c[0]) }
            shot("14-lut")
            ajustar(Control.LUT, 0.5f)
            conferir("LUT troca 50%", original) { c ->
                doubleArrayOf((c[0] + c[2]) / 2, (c[1] + c[1] * c[1]) / 2, (c[0] + c[2]) / 2)
            }

            // arquivo que não é LUT: avisa e mantém o atual
            val ruim = File(context.cacheDir, "ruim.cube").apply { writeText("isto não é um lut") }
            main { it.controls.importLuts(listOf(Uri.fromFile(ruim))) }
            waitFor("aviso de LUT inválido") { status().contains("não importado") }
            assertEquals("Troca", main { it.controls.settings.lut })

            // cada fonte guarda os próprios ajustes
            escolher({ it.camera }, "Traseira")
            assertEquals("", main { it.controls.settings.lut })
            escolher({ it.camera }, "Placa")
            waitFor("LUT de volta") { main { it.controls.look().lut?.name } == "Troca" }
            assertEquals(50, main { it.controls.settings.lutAmount })
            ajustar(Control.LUT, 1f)

            // o ajuste também chega a quem recebe, e pode mudar ao vivo
            tapRec()
            waitState(LiveState.LIVE)
            Thread.sleep(6000)
            ajustar(Control.SATURATION, 0f)
            shot("15-ajuste-ao-vivo")
            Thread.sleep(6000)
            tapRec()
            waitState(LiveState.IDLE)
            conferir("depois de parar", original) { c -> cores(doubleArrayOf(c[2], c[1] * c[1], c[0]), 0.0, 0.0) }
            main { it.controls.deleteLut() }
            assertEquals("", main { it.controls.settings.lut })
            passo("fechando")
        }
    }

    @Test
    fun controleManualDaCamera() {
        abrir(port = 9006, audio = false).use {
            Cameras.phoneCameras(context).forEach { camera ->
                passo("limites de ${camera.name}: ${camera.manual}, compensação ${camera.evRange} x ${camera.evStep}")
            }
            for (nome in listOf("Traseira", "Frontal")) {
                escolher({ it.camera }, nome)
                Thread.sleep(2000)
                val limites = Cameras.phoneCameras(context).first { it.name.startsWith(nome) }.manual
                passo("$nome medido: ${main { it.controls.metered }}")
                assertEquals(limites != null, main { it.screen.adjust.isAvailable(Control.SHUTTER) })
                if (limites == null) continue
                ajustar(Control.ISO, 1f)
                ajustar(Control.SHUTTER, 0.5f)
                val pedido = main { it.controls.settings }
                Thread.sleep(2500)
                val usado = main { it.controls.metered }
                passo("$nome pedido $pedido, usado $usado")
                shot("16-manual-${nome.lowercase()}")
                assertEquals(pedido.iso, usado?.iso)
                assertEquals(pedido.shutter!!.toDouble(), usado!!.shutter.toDouble(), pedido.shutter!! * 0.05)
                zerar(Control.ISO)
                assertEquals(null, main { it.controls.settings.shutter })
            }
            escolher({ it.camera }, "Placa")
            passo("fechando")
        }
    }

    // ---- foco e grades ----

    /** Toque de verdade na tela, em fração da prévia. */
    private fun tocar(x: Float, y: Float) {
        main {
            val at = IntArray(2)
            val origin = IntArray(2)
            it.screen.marks.getLocationInWindow(at)
            it.screen.root.getLocationInWindow(origin)
            val px = at[0] - origin[0] + x * it.screen.marks.width
            val py = at[1] - origin[1] + y * it.screen.marks.height
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, now, action, px, py, 0)
                it.screen.root.dispatchTouchEvent(event)
                event.recycle()
            }
        }
        Thread.sleep(300)
    }

    @Test
    fun grades() {
        abrir(port = 9007, audio = false).use {
            escolher({ it.grid }, "Regra dos terços")
            assertEquals(Grid.THIRDS, main { it.screen.marks.grid })
            shot("18-tercos")
            escolher({ it.grid }, "Regra dos terços com diagonais")
            assertEquals(Grid.THIRDS_DIAGONALS, main { it.screen.marks.grid })
            shot("19-tercos-diagonais")
            assertFalse("a placa não tem foco", main { it.screen.adjust.isAvailable(Control.FOCUS) })
            escolher({ it.grid }, "Desligada")
            assertEquals(Grid.NONE, main { it.screen.marks.grid })
            passo("fechando")
        }
    }

    private fun cor() = main { it.screen.marks.boxes.single().color }

    @Test
    fun focoDasCameras() {
        abrir(port = 9007, audio = false).use {
            for (nome in listOf("Traseira", "Frontal")) {
                val camera = Cameras.phoneCameras(context).first { it.name.startsWith(nome) }
                val focus = camera.focus
                passo("foco de $nome: $focus, sensor ${camera.sensorArea}")
                escolher({ it.camera }, nome)
                assertEquals(focus != null, main { it.screen.adjust.isAvailable(Control.FOCUS) })
                if (focus == null) continue
                main { it.screen.adjust.button(Control.FOCUS).performClick() }
                assertEquals(FocusMode.AUTO, main { it.controls.settings.focus })

                if (focus.allows(FocusMode.AREA)) {
                    tocar(0.7f, 0.3f)
                    assertEquals(FocusMode.AREA, main { it.controls.settings.focus })
                    val ponto = main { it.controls.focusPoint }
                    assertEquals(0.7f, ponto.x, 0.01f)
                    assertEquals(0.3f, ponto.y, 0.01f)
                    // a câmera virtual sorteia se o foco dá certo, então tenta algumas vezes
                    var travou = false
                    for (vez in 1..15) {
                        waitFor("fim da busca de foco") { cor() != PreviewOverlay.SEARCHING }
                        travou = cor() == PreviewOverlay.LOCKED
                        passo("$nome toque $vez, travou: $travou")
                        if (travou) break
                        tocar(0.7f, 0.3f)
                    }
                    assertTrue("o foco nunca travou", travou)
                    ajustar(Control.EXPOSURE, 0.6f)
                    Thread.sleep(2000)
                    assertEquals("a trava não resistiu ao ajuste", PreviewOverlay.LOCKED, cor())
                    zerar(Control.EXPOSURE)
                    main { it.screen.adjust.button(Control.FOCUS).performClick() }
                    shot("20-foco-area-${nome.lowercase()}")
                    // com o painel fechado, o toque ainda muda o ponto
                    main { it.screen.adjust.button(Control.FOCUS).performClick() }
                    tocar(0.4f, 0.6f)
                    assertEquals(0.4f, main { it.controls.focusPoint.x }, 0.01f)
                    main { it.screen.adjust.button(Control.FOCUS).performClick() }
                }
                if (focus.allows(FocusMode.PERSON)) {
                    main { it.screen.adjust.focusChip(FocusMode.PERSON).performClick() }
                    Thread.sleep(3000)
                    shot("21-foco-pessoa-${nome.lowercase()}")
                }
                if (focus.allows(FocusMode.MANUAL)) {
                    main { it.screen.adjust.focusChip(FocusMode.MANUAL).performClick() }
                    for (position in listOf(0f, 0.5f, 1f)) {
                        main { it.screen.adjust.slider.moveTo(position, true) }
                        Thread.sleep(1500)
                        val pedido = main { it.controls.settings.focusDistance }
                        val lente = main { it.controls.source?.lensDistance }
                        passo("$nome foco manual $position: pedido $pedido, lente $lente")
                        assertEquals(focus.nearest * (1 - position), pedido, 0.01f)
                        assertEquals(pedido, lente!!, 0.1f)
                        if (position == 0.5f) shot("22-foco-manual-${nome.lowercase()}")
                    }
                }
                main { it.screen.adjust.focusChip(FocusMode.AUTO).performClick() }
                assertTrue(main { it.screen.marks.boxes.isEmpty() })
            }
            // o emulador não tem rostos: confere só o desenho das marcações
            main {
                val faces = listOf(RectF(0.2f, 0.2f, 0.32f, 0.45f), RectF(0.6f, 0.25f, 0.75f, 0.55f))
                it.controls.showFocus(FocusInfo(FocusState.LOCKED, faces, 1), FocusMode.PERSON)
            }
            shot("23-rostos")
            escolher({ it.camera }, "Placa")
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
        listOf(Color.GRAY, Color.rgb(170, 110, 90), Color.CYAN, Color.GREEN, Color.MAGENTA, Color.BLUE)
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
