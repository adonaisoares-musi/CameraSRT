package br.capturasrt

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Tally contra um OBS de mentira que fala o protocolo obs-websocket 5. */
@RunWith(AndroidJUnit4::class)
class TallyTest {

    private class FakeObs : WebSocketListener() {
        @Volatile var program = false
        @Volatile var previewScene = "Outra"

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"op":0,"d":{"rpcVersion":1,"authentication":{"challenge":"desafio","salt":"sal"}}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = JSONObject(text)
            val d = message.getJSONObject("d")
            if (message.getInt("op") == 1) {
                if (d.optString("authentication") == expected("segredo")) {
                    webSocket.send("""{"op":2,"d":{"negotiatedRpcVersion":1}}""")
                } else {
                    webSocket.close(4009, "auth")
                }
                return
            }
            val data = d.getJSONObject("requestData")
            val type = d.getString("requestType")
            val body = when (type) {
                "GetInputList" -> """{"inputs":[{"inputName":"Vinheta"},{"inputName":"Celular"}]}"""
                "GetInputSettings" ->
                    if (data.getString("inputName") == "Celular") {
                        """{"inputSettings":{"input":"srt://0.0.0.0:9000?mode=listener"}}"""
                    } else """{"inputSettings":{}}"""
                "GetSourceActive" -> """{"videoActive":$program,"videoShowing":$program}"""
                "GetStudioModeEnabled" -> """{"studioModeEnabled":true}"""
                "GetCurrentPreviewScene" -> """{"sceneName":"$previewScene"}"""
                "GetSceneItemList" -> when (data.getString("sceneName")) {
                    "Com camera" -> """{"sceneItems":[{"sourceName":"Aninhada","sourceType":"OBS_SOURCE_TYPE_SCENE","sceneItemEnabled":true,"isGroup":null}]}"""
                    "Aninhada" -> """{"sceneItems":[{"sourceName":"Celular","sourceType":"OBS_SOURCE_TYPE_INPUT","sceneItemEnabled":true,"isGroup":null}]}"""
                    else -> """{"sceneItems":[]}"""
                }
                else -> "{}"
            }
            webSocket.send(
                """{"op":7,"d":{"requestId":"${d.getString("requestId")}","requestType":"$type",""" +
                    """"requestStatus":{"result":true,"code":100},"responseData":$body}}"""
            )
        }

        private fun expected(password: String): String {
            fun hash(text: String) = Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(text.toByteArray()), Base64.NO_WRAP
            )
            return hash(hash(password + "sal") + "desafio")
        }
    }

    @Test
    fun reconhecePreviewProgramaECenaAninhada() {
        val obs = FakeObs()
        val states = LinkedBlockingQueue<TallyState>()
        val messages = CopyOnWriteArrayList<String>()
        withTally(obs, "segredo", states, messages) {
            waitFor(messages, "Celular")
            obs.previewScene = "Com camera"
            assertEquals(TallyState.PREVIEW, states.poll(10, TimeUnit.SECONDS))
            obs.program = true
            assertEquals(TallyState.PROGRAM, states.poll(10, TimeUnit.SECONDS))
            obs.program = false
            obs.previewScene = "Outra"
            assertEquals(TallyState.OFF, states.poll(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun senhaErradaAvisa() {
        val messages = CopyOnWriteArrayList<String>()
        withTally(FakeObs(), "errada", LinkedBlockingQueue(), messages) {
            waitFor(messages, "senha")
        }
    }

    private fun withTally(
        obs: FakeObs,
        password: String,
        states: LinkedBlockingQueue<TallyState>,
        messages: CopyOnWriteArrayList<String>,
        block: () -> Unit,
    ) {
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(obs))
        server.start()
        val tally = ObsTally(server.hostName, server.port, password, "", 9000, { states.add(it) }, { messages.add(it) })
        tally.start()
        try {
            block()
        } finally {
            tally.stop()
            runCatching { server.shutdown() }
        }
    }

    private fun waitFor(messages: List<String>, part: String) {
        val end = System.currentTimeMillis() + 15_000
        while (messages.none { it.contains(part) }) {
            if (System.currentTimeMillis() > end) throw AssertionError("Sem aviso com '$part': $messages")
            Thread.sleep(100)
        }
    }
}
