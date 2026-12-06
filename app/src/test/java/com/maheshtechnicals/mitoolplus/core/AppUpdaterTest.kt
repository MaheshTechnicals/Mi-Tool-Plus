package com.maheshtechnicals.mitoolplus.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test fun newerVersionsCompareHigher() {
        assertTrue(AppUpdater.compareVersions("2.1.1", "2.1.0") > 0)
        assertTrue(AppUpdater.compareVersions("2.10.0", "2.9.9") > 0)
        assertTrue(AppUpdater.compareVersions("3.0", "2.9.9") > 0)
    }

    @Test fun equalAndOlderVersions() {
        assertEquals(0, AppUpdater.compareVersions("2.1.0", "2.1"))
        assertEquals(0, AppUpdater.compareVersions("2.1.0-beta", "2.1.0"))
        assertTrue(AppUpdater.compareVersions("2.0.9", "2.1.0") < 0)
    }
}
