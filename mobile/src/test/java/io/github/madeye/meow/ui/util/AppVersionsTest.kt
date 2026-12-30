package io.github.madeye.meow.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

class AppVersionsTest {

    @Test
    fun `stable versions include versionCode`() {
        assertEquals("1.0.12 (1000029)", formatAppVersion("1.0.12", 1000029L))
    }

    @Test
    fun `builds with plus metadata drop the redundant versionCode suffix`() {
        assertEquals("1.0.12+alpha.c7c3cd9", formatAppVersion("1.0.12+alpha.c7c3cd9", 1000029L))
    }

    @Test
    fun `blank or null versionName formats as empty`() {
        assertEquals("", formatAppVersion(null, 1000029L))
        assertEquals("", formatAppVersion("   ", 1000029L))
    }
}
