package com.miforge.mitool

import com.miforge.mitool.core.FormatUtils
import com.miforge.mitool.data.model.DataCenterRegion
import com.miforge.mitool.data.model.FlashMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MiToolUnitTest {

    @Test
    fun formatBytes_formatsAllUnitsCorrectly() {
        assertEquals("512 B", FormatUtils.formatBytes(512))
        assertEquals("2.0 KB", FormatUtils.formatBytes(2048))
        assertEquals("5.0 MB", FormatUtils.formatBytes(5L * 1024 * 1024))
        assertEquals("1.50 GB", FormatUtils.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun beijingClockAndCountdown_areNonEmpty() {
        assertTrue(FormatUtils.currentBeijingTime().matches(Regex("\\d{2}:\\d{2}:\\d{2}")))
        assertTrue(FormatUtils.countdownToBeijingMidnight().contains("h"))
    }

    @Test
    fun regionsAndFlashModes_areConfigured() {
        assertEquals(6, DataCenterRegion.entries.size)
        assertEquals("flash_all.sh", FlashMode.CLEAN_ALL.scriptName)
    }
}
