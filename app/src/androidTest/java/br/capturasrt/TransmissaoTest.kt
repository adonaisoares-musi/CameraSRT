package br.capturasrt

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pedro.encoder.input.sources.video.BitmapSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Timer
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
        MainActivity.testSource = { BitmapSource(testImage()) }
        passo("abrindo o app")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity = it }
        Thread.sleep(2000)
        passo("app aberto: ${status()}")
        return scenario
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

    private fun <T> ActivityScenario<MainActivity>.read(block: (MainActivity) -> T): T {
        val result = arrayOfNulls<Any>(1)
        onActivity { result[0] = block(it) }
        @Suppress("UNCHECKED_CAST")
        return result[0] as T
    }

    private fun ActivityScenario<MainActivity>.status(): String = read { it.screen.status.text.toString() }

    private fun ActivityScenario<MainActivity>.tapRec() {
        waitFor("botão REC habilitado") { read { it.screen.rec.isEnabled } }
        onActivity { it.screen.rec.performClick() }
    }

    private fun ActivityScenario<MainActivity>.waitState(wanted: LiveState) {
        try {
            waitFor("estado $wanted") { read { it.state } == wanted }
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; na tela: ${status()}")
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 45_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("Tempo esgotado esperando $what")
            Thread.sleep(200)
        }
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
