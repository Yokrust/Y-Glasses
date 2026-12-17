package dev.yglasses.client

import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.ServerEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Prueba contra el servidor Python real en modo mock. Se salta si no hay `YGLASS_IT_URL`.
 *
 * ```
 * cd server && YGLASS_PORT=8799 YGLASS_VLM=mock YGLASS_STT=mock uv run yglass-server
 * cd glass && YGLASS_IT_URL=ws://127.0.0.1:8799/ws ./gradlew :client:test --tests '*RealServerIT*'
 * ```
 */
class RealServerIT {

    private val url: String? = System.getenv("YGLASS_IT_URL")

    @Test
    fun `hello, ask, audio y ping contra el servidor real`() {
        assumeTrue("YGLASS_IT_URL no definida: se salta la prueba real", !url.isNullOrBlank())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val link = OkHttpGlassLink(scope = scope)
        try {
            runBlocking {
                withTimeout(15_000) {
                    link.connect(url!!)
                    val connected = link.connection.first { it is ConnectionState.Connected } as ConnectionState.Connected
                    println("ready: ${connected.ready}")

                    // hello → ready actualizado con el nuevo formato de HUD.
                    val reReady = async { link.events.first { it is ServerEvent.Ready } }
                    delay(50)
                    assertTrue(link.send(ClientMessage.Hello("yglasses-client-it", maxLines = 2, charsPerLine = 20)))
                    val ready = assertIs<ServerEvent.Ready>(reReady.await())
                    assertEquals(2, ready.maxLines)
                    assertEquals(20, ready.charsPerLine)

                    // JPEG + ask → answer_delta… + answer que usa la imagen.
                    val askEvents = async { link.events.takeUntilAnswer() }
                    delay(50)
                    assertTrue(link.sendFrame(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())))
                    assertTrue(link.send(ClientMessage.Ask("hola")))
                    val events = askEvents.await()
                    events.forEach { println("ask → $it") }
                    assertTrue(events.any { it is ServerEvent.AnswerDelta })
                    val answer = assertIs<ServerEvent.Answer>(events.last())
                    assertTrue(answer.usedImage)
                    assertTrue(answer.lines.isNotEmpty() && answer.lines.size <= 2)
                    assertTrue("total_ms" in answer.timings)

                    // listen_start + audio + listen_end → transcript + answer.
                    val voiceEvents = async { link.events.takeUntilAnswer() }
                    delay(50)
                    assertTrue(link.send(ClientMessage.ListenStart()))
                    repeat(3) { assertTrue(link.sendAudio(ByteArray(3_200))) } // 3 × 100 ms de silencio
                    assertTrue(link.send(ClientMessage.ListenEnd))
                    val voice = voiceEvents.await()
                    voice.forEach { println("voz → $it") }
                    assertIs<ServerEvent.Transcript>(voice.first())
                    assertIs<ServerEvent.Answer>(voice.last())

                    // ping → pong.
                    val pong = async { link.events.first { it is ServerEvent.Pong } }
                    delay(50)
                    assertTrue(link.send(ClientMessage.Ping))
                    pong.await()
                }
            }
        } finally {
            link.close()
            scope.cancel()
        }
    }

    /** Eventos hasta el primer `answer` o `error`, incluido. */
    private suspend fun kotlinx.coroutines.flow.Flow<ServerEvent>.takeUntilAnswer(): List<ServerEvent> {
        val out = mutableListOf<ServerEvent>()
        takeWhile { event ->
            out += event
            event !is ServerEvent.Answer && event !is ServerEvent.Error
        }.toList()
        return out
    }
}
