package com.maheshtechnicals.mitoolplus.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class HubCatalogsTest {
    private val recoveries = """
    {"devices":{
      "sweet":{"codename":"sweet",
        "twrp":{"filename":"twrp-3.7.1_12-0-sweet.img","size":null,"date":"2024-02-18 21:07:44 UTC","page":"https://dl.twrp.me/sweet/twrp-3.7.1_12-0-sweet.img.html","version":"3.7.1_12-0","name":"Xiaomi Redmi Note 10 Pro","brand":"Xiaomi","info":"https://twrp.me/xiaomi/x.html"},
        "orangefox":{"stable":{"version":"R12.0_2","variant":"default","filename":"OrangeFox-R12.0_2-sweet.zip","size":71760721,"md5":"758B41A6653208E48447EFE925826BC6","date":"2026-05-22T16:08:25+00:00","archived":false,"page":"https://orangefox.download/release/abc","download":"https://api.orangefox.download/v3/release/abc/dl","mirrors":{"DL":"https://dl.orangefox.download/abc"}}},
        "pbrp":{"version":null,"filename":"PBRP-sweet-4.0-20230917-1245-OFFICIAL.zip","size":66709512,"md5":"aa","date":"2023-09-17T13:56:22+00:00","download":"https://sourceforge.net/projects/pbrp/files/sweet/PBRP-sweet-4.0-20230917-1245-OFFICIAL.zip/download","vendor":"xiaomi"}},
      "a04e":{"codename":"a04e","twrp":{"filename":"twrp-3.7.1_12-0-a04e.img.tar","size":null,"date":"2026-01-01 02:33:07 UTC","page":"p","version":"3.7.1_12-0","name":"Samsung Galaxy A04e","brand":"Samsung"}}
    }}""".trimIndent()

    @Test fun parsesRecoveries() {
        val d = RecoveryCatalog.parse(recoveries)
        assertEquals(listOf("sweet", "a04e"), d.map { it.codename }) // Xiaomi devices first
        val sweet = d[0]
        assertTrue(sweet.isXiaomi)
        assertEquals(listOf("TWRP", "OrangeFox", "PBRP"), sweet.builds.map { it.source })
        val twrp = sweet.builds[0]
        assertEquals("https://dl.twrp.me/sweet/twrp-3.7.1_12-0-sweet.img", twrp.link)
        assertNotNull(twrp.referer); assertEquals(0L, twrp.sizeBytes)
        val fox = sweet.builds[1]
        assertEquals("https://dl.orangefox.download/abc", fox.link) // mirror supports Range, /dl does not
        assertEquals("758b41a6653208e48447efe925826bc6", fox.md5); assertEquals("Stable", fox.channel)
        assertEquals("4.0", sweet.builds[2].version)
        assertEquals(DlKind.CUSTOM_RECOVERY, sweet.item(fox).kind)
    }

    @Test fun searchesRecoveries() {
        val d = RecoveryCatalog.parse(recoveries)
        assertEquals(1, RecoveryCatalog.search(d, "", null, true).size)
        assertEquals(2, RecoveryCatalog.search(d, "", null, false).size)
        assertEquals(listOf("sweet"), RecoveryCatalog.search(d, "note 10", null, false).map { it.codename })
        assertEquals(1, RecoveryCatalog.search(d, "", "OrangeFox", false).size)
    }

    private val roots = """
    {"root_managers":{
      "magisk":{"name":"Magisk","kind":"userspace","repo":"topjohnwu/Magisk","homepage":"h","stable":{"tag":"v31.1","version":"31.1","prerelease":false,"published":"2026-01-01T00:00:00Z","page":"p","changelog":"x","assets":[{"name":"Magisk-v31.1.apk","size":10679283,"download":"https://x/Magisk.apk","downloads":5,"sha256":"AB"}]},"prerelease":null},
      "resukisu":{"name":"ReSukiSU","kind":"kernel","repo":"r/r","homepage":"h","stable":null,"prerelease":{"tag":"v4","version":"4","prerelease":true,"published":"2026-01-01T00:00:00Z","page":"p","changelog":"","assets":[{"name":"a-arm64-v8a.apk","size":1,"download":"u1","downloads":1,"sha256":""},{"name":"a-universal.apk","size":2,"download":"u2","downloads":1,"sha256":""}]}}
    }}""".trimIndent()

    @Test fun parsesRootManagers() {
        val m = RootCatalog.parse(roots)
        assertEquals(listOf("magisk", "resukisu"), m.map { it.key })
        assertEquals("Userspace", m[0].kindLabel); assertEquals("Kernel-based", m[1].kindLabel)
        assertNull(m[1].stable); assertTrue(m[1].prerelease!!.prerelease)
        val item = m[0].item(m[0].stable!!, m[0].stable!!.assets[0])
        assertEquals("ab", item.sha256); assertTrue(item.isApk); assertEquals(DlKind.ROOT_MANAGER, item.kind)
    }

    /** Runs against the live API files when HUB_RECOVERIES / HUB_ROOTS point at downloaded copies. */
    @Test fun parsesLiveFilesIfProvided() {
        System.getenv("HUB_RECOVERIES")?.let { p ->
            val d = RecoveryCatalog.parse(File(p).readText())
            assertTrue("devices=${d.size}", d.size > 900)
            assertTrue(d.any { it.isXiaomi })
            assertTrue(d.all { dev -> dev.builds.all { it.link.startsWith("http") && it.fileName.isNotBlank() } })
        }
        System.getenv("HUB_ROOTS")?.let { p ->
            val m = RootCatalog.parse(File(p).readText())
            assertTrue(m.size >= 6); assertEquals("magisk", m[0].key)
            assertTrue(m.all { (it.stable ?: it.prerelease)!!.assets.all { a -> a.url.startsWith("https://") } })
        }
    }

    private val modules = """
    {"modules":[
     {"id":"a-mod","name":"Alpha","version":"1.0","versionCode":1,"author":"Bob","description":"Tweaks battery","verified":true,"timestamp":100.0,"size":1000,"stars":5,"license":"MIT","features":{"service":true,"resetprop":false},"categories":["System"],"readme":null,"support":"https://s","versions":[{"timestamp":50.0,"version":"0.9","versionCode":0,"zipUrl":"https://h/a/0.9.zip","changelog":""},{"timestamp":100.0,"version":"1.0","versionCode":1,"zipUrl":"https://h/a/1.0.zip","changelog":"https://c"}]},
     {"id":"z-mod","name":"Zulu","version":"2","versionCode":2,"author":"Amy","description":"Camera fix","verified":false,"timestamp":200.0,"size":2000,"versions":[{"timestamp":200.0,"version":"2","versionCode":2,"zipUrl":"https://h/z.zip","changelog":""}]},
     {"id":"broken","name":"Broken","versions":[]}
    ]}""".trimIndent()

    @Test fun parsesAndSearchesModules() {
        val m = ModuleCatalog.parse(modules)
        assertEquals(listOf("a-mod", "z-mod"), m.map { it.id }) // module without versions skipped
        assertEquals("1.0", m[0].latest!!.version); assertEquals(listOf("service"), m[0].features)
        assertEquals("", m[0].readme)
        val item = m[0].item(m[0].latest!!)
        assertEquals(DlKind.MODULE, item.kind); assertTrue(item.fileName.endsWith(".zip")); assertEquals(1000L, item.sizeBytes)
        assertEquals(0L, m[0].item(m[0].versions[1]).sizeBytes)
        assertEquals(listOf("z-mod", "a-mod"), ModuleCatalog.search(m, "", ModuleCatalog.Sort.LATEST, false).map { it.id })
        assertEquals(listOf("a-mod"), ModuleCatalog.search(m, "", ModuleCatalog.Sort.POPULAR, false).take(1).map { it.id })
        assertEquals(listOf("z-mod"), ModuleCatalog.search(m, "camera amy", ModuleCatalog.Sort.NAME, false).map { it.id })
        assertEquals(listOf("a-mod"), ModuleCatalog.search(m, "", ModuleCatalog.Sort.NAME, true).map { it.id })
    }

    @Test fun parsesLiveModulesIfProvided() {
        System.getenv("HUB_MODULES")?.let { p ->
            val m = ModuleCatalog.parse(File(p).readText())
            assertTrue(m.size > 100); assertTrue(m.all { it.latest != null && it.latest!!.zipUrl.startsWith("https://") })
        }
    }
}
