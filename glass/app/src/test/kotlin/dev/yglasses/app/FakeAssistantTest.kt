package dev.yglasses.app

import dev.yglasses.app.fake.FakeAssistant
import dev.yglasses.core.Phase
import dev.yglasses.core.Speaker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FakeAssistantTest {
    private class RecordingSpeaker : Speaker {
        val said = mutableListOf<String>()
        var stops = 0
        override fun speak(text: String) { said += text }
        override fun stop() { stops++ }
    }

    @Test fun `ciclo completo y error de vez en cuando`() = runTest {
        val speaker = RecordingSpeaker()
        val fake = FakeAssistant(speaker, "ws://x", StandardTestDispatcher(testScheduler))
        assertEquals(Phase.OFFLINE, fake.state.value.phase)
        advanceUntilIdle()
        assertEquals(Phase.IDLE, fake.state.value.phase)

        val phases = mutableListOf<Phase>()
        repeat(4) {
            fake.toggleListening()
            assertEquals(Phase.LISTENING, fake.state.value.phase)
            fake.toggleListening()
            assertEquals(Phase.THINKING, fake.state.value.phase)
            advanceUntilIdle()
            phases += fake.state.value.phase
        }
        assertEquals(listOf(Phase.ANSWER, Phase.ANSWER, Phase.ANSWER, Phase.ERROR), phases)
        assertEquals(3, speaker.said.size)
        assertTrue(fake.state.value.error!!.isNotBlank())
        fake.close()
    }

    @Test fun `cancelar vuelve a reposo y calla`() = runTest {
        val speaker = RecordingSpeaker()
        val fake = FakeAssistant(speaker, "ws://x", StandardTestDispatcher(testScheduler))
        advanceUntilIdle()
        fake.toggleListening()
        fake.toggleListening()
        fake.cancel()
        advanceUntilIdle()
        assertEquals(Phase.IDLE, fake.state.value.phase)
        assertTrue(speaker.said.isEmpty())
        assertTrue(speaker.stops > 0)
        fake.close()
    }

    @Test fun `la grabacion se envia sola`() = runTest {
        val fake = FakeAssistant(RecordingSpeaker(), "ws://x", StandardTestDispatcher(testScheduler))
        advanceUntilIdle()
        fake.toggleListening()
        advanceUntilIdle()
        assertEquals(Phase.ANSWER, fake.state.value.phase)
        fake.close()
    }
}
