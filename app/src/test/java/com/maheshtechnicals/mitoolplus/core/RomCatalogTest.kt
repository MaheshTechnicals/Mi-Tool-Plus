package com.maheshtechnicals.mitoolplus.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RomCatalogTest {
    private val sample = """
- android: '12.0'
  branch: Stable
  codename: lmi
  date: 2023-04-17
  link: https://cdnorg.d.miui.com/V14/lmi_images_V14.0.4.0.SJKCNXM_cn.tgz
  md5: C8619B5A5BC6BCD158560A6993903514
  method: Fastboot
  name: Redmi K30 Pro China
  size: 5.4 GB
  version: V14.0.4.0.SJKCNXM
- android: '12.0'
  branch: Stable
  codename: lmi
  date: 2023-05-12
  link: https://cdnorg.d.miui.com/V14/miui_LMI_V14.0.5.0.SJKCNXM.zip
  md5: 41456619f83094d13f2bf79fa3178784
  method: Recovery
  name: Redmi K30 Pro China
  size: 4.7 GB
  version: V14.0.5.0.SJKCNXM
- android: '13.0'
  branch: Weekly
  codename: sweet_global
  date: 2024-01-02
  link: https://cdnorg.d.miui.com/x/sweet_images_24.1.2_global.tgz
  md5: aaaabbbbccccddddeeeeffff00001111
  method: Fastboot
  name: Redmi Note 10 Pro Global
  size: 6.0 GB
  version: 24.1.2
""".trimIndent()

    @Test fun keepsFastbootAndRecoveryNewestFirst() {
        val roms = RomCatalog.parse(sample)
        assertEquals(3, roms.size)
        assertEquals("sweet_global", roms[0].codename)
        assertEquals("Recovery", roms[1].method)
        assertTrue(roms[1].isRecovery)
        assertEquals("c8619b5a5bc6bcd158560a6993903514", roms[2].md5)
        assertEquals("lmi_images_V14.0.4.0.SJKCNXM_cn.tgz", roms[2].fileName)
        assertEquals(2, RomCatalog.search(roms, "", null, "Fastboot").size)
        assertEquals(1, RomCatalog.search(roms, "", null, "Recovery").size)
    }

    @Test fun searchByCodenameNameAndBranch() {
        val roms = RomCatalog.parse(sample)
        assertEquals(2, RomCatalog.search(roms, "lmi", null).size)
        assertEquals(1, RomCatalog.search(roms, "lmi", null, "Fastboot").size)
        assertEquals(1, RomCatalog.search(roms, "note 10", null).size)
        assertEquals(0, RomCatalog.search(roms, "lmi", "Weekly").size)
        assertEquals(3, RomCatalog.search(roms, "", null).size)
    }

    @Test fun parsesRealFeedWhenAvailable() {
        val f = File(System.getenv("LATEST_YML") ?: return)
        if (!f.exists()) return
        val roms = RomCatalog.parse(f.readText())
        assertTrue(roms.size > 1000)
        assertTrue(roms.all { it.link.startsWith("http") && it.codename.isNotBlank() })
    }

    @Test fun sizeFormattingSwitchesUnits() {
        val r = RomCatalog.parse(sample)
        assertEquals(5_400_000_000L, r[2].sizeBytes)
        assertEquals("5.40 GB", formatSize(r[2].sizeBytes))
        assertEquals("279.7 MB", formatSize(279_700_000L))
        assertEquals("512 KB", formatSize(512_000L))
        assertEquals("346 B", formatSize(346L))
    }
}
