package io.github.madeye.meow.bg

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VpnSessionTest {
    @Test fun mainCanAnswerAnotherStartWhileNativeStopBlocks() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            try {
                runBlocking {
                    val old = VpnSession()
                    val next = VpnSession()
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val events = mutableListOf<String>()
                    val stopping = launch(Dispatchers.Main) {
                        assertTrue(old.claim())
                        assertTrue(old.beginStop(restart = false))
                        try {
                            stopAndCloseTun(stop = {
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                                events += "joined"
                            }, close = { events += "closed" })
                        } finally {
                            old.finishStop()
                        }
                    }
                    try {
                        assertTrue(entered.await(5, TimeUnit.SECONDS))
                        val answered = CountDownLatch(1)
                        launch(Dispatchers.Main) {
                            if (next.claim()) events += "started"
                            answered.countDown()
                        }
                        assertTrue("Main blocked in stop", answered.await(3, TimeUnit.SECONDS))
                        assertTrue("Premature events: $events", events.isEmpty())
                        stopping.cancel()
                    } finally {
                        release.countDown()
                    }
                    stopping.join()
                    withContext(Dispatchers.Main) {
                        if (next.claim()) events += "started"
                        assertTrue(next.beginStop(restart = false))
                        next.finishStop()
                    }
                    assertEquals(listOf("joined", "closed", "started"), events)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    @Test fun revokeDuringReloadCancelsRestartWithoutASecondStop() {
        val session = VpnSession()
        assertTrue(session.claim())
        assertTrue(session.beginStop(restart = true))
        assertFalse(session.beginStop(restart = false))
        assertFalse(session.beginStop(restart = true))
        assertFalse(session.finishStop())
        assertTrue(session.claim())
        assertTrue(session.beginStop(restart = true))
        assertTrue(session.finishStop())
    }

    @Test fun destroyCannotReleaseEarlyOrStopTheReplacement() {
        val old = VpnSession()
        val next = VpnSession()
        assertTrue(old.claim())
        assertTrue(old.beginStop(restart = true))
        old.retire()
        assertFalse(next.claim())
        assertFalse(old.finishStop())
        assertFalse(old.claim())
        assertTrue(next.claim())
        assertFalse(old.beginStop(restart = false))
        assertTrue(next.beginStop(restart = false))
        assertFalse(next.finishStop())
    }

    @Test fun alreadyCancelledCallerStillStopsAndCloses() = runBlocking {
        val events = mutableListOf<String>()
        launch {
            cancel()
            stopAndCloseTun({ events += "joined" }, { events += "closed" })
        }.join()
        assertEquals(listOf("joined", "closed"), events)
    }

    @Test fun failedStopStillCloses() = runBlocking {
        val events = mutableListOf<String>()
        try {
            stopAndCloseTun({
                events += "failed"
                throw IOException("stop failed")
            }, { events += "closed" })
        } catch (_: IOException) {
        }
        assertEquals(listOf("failed", "closed"), events)
    }
}
