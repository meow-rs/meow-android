package io.github.madeye.meow.repo

import io.github.madeye.meow.bg.MeowInstance
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConfigValidatorTest {
    @get:Rule val folder = TemporaryFolder()
    private val yaml = "rules:\n  - MATCH,DIRECT\n"

    @Test fun validationWaitsForHome() = runBlocking {
        val entered = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val validator = ConfigValidator(
            prepare = {
                entered.countDown()
                check(ready.await(5, TimeUnit.SECONDS))
            },
            validateNative = {
                val error = if (ready.count == 0L && it == yaml) null else "home not prepared"
                entered.countDown()
                error
            },
        )
        val result = async(Dispatchers.IO) { validator.validate(yaml) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            ready.countDown()
        }
        assertNull(result.await())
    }

    @Test fun preparationFailureSkipsNativeValidation() = runBlocking {
        val validator = ConfigValidator({ throw IOException("unavailable") }, { error("called JNI") })
        assertEquals("Could not prepare the engine home", validator.validate(yaml))
    }

    @Test fun concurrentSeedNeverSeesPartialDatabase() = runBlocking {
        val target = folder.root.resolve("Country.mmdb")
        val written = CountDownLatch(1)
        val resume = CountDownLatch(1)
        // Separate processes do not share the preparation lock.
        val first = async(Dispatchers.IO) {
            MeowInstance.seedGeox(target) { file ->
                file.writeText("part")
                written.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                file.appendText(" one")
            }
        }
        try {
            assertTrue(written.await(5, TimeUnit.SECONDS))
            MeowInstance.seedGeox(target) { it.writeText("complete") }
            assertEquals("complete", target.readText())
        } finally {
            resume.countDown()
        }
        first.await()
        assertTrue(target.readText() in listOf("complete", "part one"))
        assertEquals(listOf(target), folder.root.listFiles()!!.toList())
    }

    @Test fun failedSeedCanBeRetried() {
        val target = folder.root.resolve("Country.mmdb")
        MeowInstance.seedGeox(target) {
            it.writeText("part")
            throw IOException("copy interrupted")
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
        MeowInstance.seedGeox(target) { it.writeText("complete") }
        assertEquals("complete", target.readText())
    }
}
