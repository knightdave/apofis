package pl.rycerz.apofis

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundTest {
    private val calls = mutableListOf<String>()

    @Test
    fun stopDuringASlowResumeEndsWithPause() = runTest {
        val slow = CompletableDeferred<Unit>()
        val fg = Foreground(backgroundScope, resume = { _ ->
            calls += "resume"
            slow.await()
            calls += "resumed"
        }, pause = { calls += "pause" }, onError = {})

        fg.start()
        runCurrent()
        fg.stop() // arrives while resumeAll is still running
        assertEquals(listOf("resume", "pause"), calls) // paused before stop() returned
        slow.complete(Unit)
        runCurrent()

        assertEquals(listOf("resume", "pause", "resumed", "pause"), calls) // the late resume is closed again
    }

    @Test
    fun theLateStopOfAnOlderActivityPausesNothing() = runTest {
        val fg = Foreground(backgroundScope, resume = { _ -> calls += "resume" }, pause = { calls += "pause" }, onError = {})
        fg.start()
        fg.start() // the system started the app again: the new activity is visible before the old one stops
        fg.stop()
        runCurrent()
        assertEquals(listOf("resume", "resume"), calls)

        fg.stop() // the new one leaves the screen
        assertEquals("pause", calls.last())
    }
}
