package com.maheshtechnicals.mitoolplus.core

import android.content.pm.PackageManager
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class DownloadsFixesTest {

    @get:Rule
    val temp = TemporaryFolder()

    // ── ROM feed ─────────────────────────────────────────────────────────────

    private fun record(name: String, codename: String, version: String = "V14.0.4.0.SJKCNXM", android: String = "13.0",
                       date: String = "2024-01-01", md5: String = "null", link: String = "https://h/$codename-$version.tgz") = """
- android: '$android'
  branch: Stable
  codename: $codename
  date: $date
  link: $link
  md5: $md5
  method: Fastboot
  name: $name
  size: 5.0 GB
  version: $version"""

    @Test fun romsWithoutMd5GetTheirOwnIds() {
        val roms = RomCatalog.parse(record("A", "a") + record("B", "b") + record("B", "b") + record("C", "c", md5 = "nothex"))
        assertEquals(3, roms.size) // the repeated record is dropped
        assertTrue(roms.all { it.md5 == "" && it.id == it.link })
        assertEquals(3, roms.map { it.id }.distinct().size)
        val hashed = RomCatalog.parse(record("A", "a", md5 = "C8619B5A5BC6BCD158560A6993903514"))
        assertEquals("c8619b5a5bc6bcd158560a6993903514", hashed[0].id)
    }

    private val searchRoms = RomCatalog.parse(
        record("Redmi Note 11 Pro+ 5G China", "pissarro", version = "V14.0.12.0.TKTCNXM", android = "12.0", date = "2025-05-01") +
            record("Redmi Note 12T Pro China", "pearl", date = "2025-04-01") +
            record("Redmi Note 12 Pro 4G Global", "sweet_k6a_global", android = "11.0", date = "2024-02-01") +
            record("Redmi Note 120 China", "future", date = "2024-01-15") +
            record("Mi 11 Global", "venus_global", android = "12.0", date = "2023-01-01") +
            record("POCO F2 Pro Global", "lmi_global", version = "V12.0.1.0.RJKMIXM", android = "11.0", date = "2022-01-01")
    )

    private fun found(query: String) = RomCatalog.search(searchRoms, query, null).map { it.codename }

    @Test fun modelNumbersDoNotMatchVersionsOrAndroid() {
        // Exact phrase first, then "12T"; not the Android 12 "Note 11" and not "Note 120".
        assertEquals(listOf("sweet_k6a_global", "pearl"), found("Redmi Note 12"))
        assertEquals(listOf("venus_global"), found("mi 11"))
    }

    @Test fun androidVersionIsSearchedOnlyWhenAskedFor() {
        assertEquals(listOf("pissarro", "venus_global"), found("android 12"))
        assertEquals(listOf("venus_global"), found("mi android12"))
        assertEquals(searchRoms.size, found("android").size)
    }

    @Test fun codenameAndVersionStillSearchable() {
        assertEquals(listOf("lmi_global"), found("lmi"))
        assertEquals(listOf("lmi_global"), found("lmi_glob"))
        assertEquals(listOf("lmi_global"), found("rjkmixm"))
        assertEquals(listOf("pissarro"), found("14.0.12"))
        assertEquals(listOf("pissarro"), found("note pro+"))
    }

    // ── ROM list cache ───────────────────────────────────────────────────────

    @Test fun emptyOrPartialCacheIsNotTrusted() {
        val cache = temp.newFile("roms.yml").apply { writeText("- android: '1") }
        RomCatalog.memory = null
        val roms = RomCatalog.loadCached(cache, forceRefresh = false) { record("A", "a") }
        assertEquals(listOf("a"), roms.map { it.codename })
        assertEquals(listOf("a"), RomCatalog.parse(cache.readText()).map { it.codename })
        assertEquals(listOf("roms.yml"), cache.parentFile!!.list()!!.toList()) // no temp file left behind
        RomCatalog.memory = null
    }

    @Test fun downloadedListSurvivesAFailedCacheWriteAndOfflineUsesTheCache() {
        RomCatalog.memory = null
        val unwritable = File(temp.root, "missing-folder/roms.yml")
        assertEquals(1, RomCatalog.loadCached(unwritable, true) { record("A", "a") }.size)

        val cache = temp.newFile("cached.yml").apply { writeText(record("B", "b")) }
        assertEquals("b", RomCatalog.loadCached(cache, true) { throw IOException("offline") }[0].codename)

        RomCatalog.memory = null
        val empty = File(temp.root, "none.yml")
        assertTrue(runCatching { RomCatalog.loadCached(empty, true) { throw IOException("offline") } }.isFailure)
    }

    // ── Recoveries, root managers, modules ───────────────────────────────────

    private fun fox(codename: String) =
        """"$codename":{"orangefox":{"stable":{"version":"R11","filename":"OrangeFox-$codename.zip","download":"https://h/$codename"}}}"""

    @Test fun orangeFoxOnlyDevicesTakeNameAndBrandFromTheRomFeed() {
        val json = """{"devices":{${fox("lmi")},${fox("topaz")},${fox("sweet")},${fox("zzz")},
            "beyond":{"pbrp":{"filename":"PBRP-beyond.zip","download":"https://h/b","vendor":"samsung","version":null}}}}"""
        val roms = RomCatalog.parse(
            record("Redmi K30 Pro China", "lmi") + record("POCO F2 Pro Global", "lmi_global") +
                record("POCO F2 Pro EEA", "lmi_eea_global") + record("Redmi Note 12 4G NFC Global", "topaz_global") +
                record("Redmi Note 10 Pro Global", "sweet_global") + record("Redmi Note 12 Pro 4G Global", "sweet_k6a_global") +
                record("Mi Beyond China", "beyond")
        )
        val devices = RecoveryCatalog.fillNames(RecoveryCatalog.parse(json), roms)
        val by = devices.associateBy { it.codename }
        assertEquals("Redmi K30 Pro / POCO F2 Pro", by.getValue("lmi").name)
        assertEquals("Redmi Note 12 4G NFC", by.getValue("topaz").name)
        assertEquals("Redmi Note 10 Pro", by.getValue("sweet").name) // k6a is another phone
        assertTrue(by.getValue("lmi").isXiaomi && by.getValue("topaz").isXiaomi)
        assertEquals("", by.getValue("zzz").name)
        assertEquals("Samsung" to "", by.getValue("beyond").brand to by.getValue("beyond").name)
        assertEquals(listOf("lmi", "sweet", "topaz", "beyond", "zzz"), devices.map { it.codename })
        assertEquals(listOf("lmi"), RecoveryCatalog.search(devices, "poco f2", null, true).map { it.codename })
    }

    @Test fun nullCatalogValuesAreEmpty() {
        val json = """{"devices":{"x":{"twrp":{"filename":"t.img","version":null,"name":null,"brand":null,"page":null,"info":null}}}}"""
        val device = RecoveryCatalog.parse(json)[0]
        assertEquals("", device.name)
        assertEquals("", device.builds[0].version)
        assertNull(device.builds[0].infoPage)
        assertEquals("TWRP", device.item(device.builds[0]).version)
    }

    private fun asset(name: String) = RootAsset(name, 1, "https://h/$name", 0, "")

    @Test fun recommendedApkIsNeverAWearOrRiscvBuildForAPhone() {
        val assets = listOf("B-arm64-v8a-release.apk", "B-riscv64-release.apk", "B-wear-x86_64-release.apk", "B-x86_64-release.apk").map(::asset)
        assertEquals("B-x86_64-release.apk", RootCatalog.bestAsset(assets, listOf("x86_64", "x86"))!!.name)
        assertNull(RootCatalog.bestAsset(assets, listOf("x86")))
        assertEquals("B-riscv64-release.apk", RootCatalog.bestAsset(assets, listOf("riscv64"))!!.name)
    }

    @Test fun badRemoteRecordsCannotProduceEmptyNamesOrRepeatedKeys() {
        val roots = """{"root_managers":{"abc":{"name":"","stable":{"tag":"1","assets":[{"name":"a.apk","download":"https://h/a.apk"}]}}}}"""
        assertEquals("abc", RootCatalog.parse(roots)[0].name)
        val version = """"versions":[{"version":"1","zipUrl":"https://h/a.zip"}]"""
        val modules = """{"modules":[{"id":"a",$version},{"id":"a",$version},{"id":"",$version}]}"""
        assertEquals(listOf("a"), ModuleCatalog.parse(modules).map { it.id })
    }

    @Test fun readmeLinksOpenTheGitHubPage() {
        val raw = "https://raw.githubusercontent.com/o/r"
        assertEquals("https://github.com/o/r/blob/4.0.6/README.md", readmePageUrl("$raw/4.0.6/README.md"))
        assertEquals("https://github.com/o/r/blob/main/docs/R.md", readmePageUrl("$raw/refs/heads/main/docs/R.md"))
        assertEquals("https://example.com/readme", readmePageUrl("https://example.com/readme"))
    }

    // ── Downloader ───────────────────────────────────────────────────────────

    private fun item(id: String, fileName: String, kind: DlKind = DlKind.FASTBOOT, link: String = "https://h/$fileName") =
        DlItem(id = id, kind = kind, title = "t", subtitle = "s", version = "1", channel = "Stable", link = link, fileName = fileName)

    private fun restored(id: String) = RomDownloader.tasks.value.filter { it.id == id }

    @Test fun restoreLooksInEveryFolderAndSkipsRemovedAndRepeatedIds() {
        val current = temp.newFolder("public")
        val earlier = temp.newFolder("private")
        File(earlier, "old.tgz").writeText("x")
        File(current, "hidden.tgz").writeText("x")
        File(current, "one.tgz").writeText("x")
        File(current, "two.tgz").writeText("x")
        RomDownloader.restore(
            listOf(current, File(temp.root, "not-there"), earlier), setOf("r-hidden"),
            listOf(item("r-old", "old.tgz"), item("r-hidden", "hidden.tgz"), item("r-twice", "one.tgz"), item("r-twice", "two.tgz"))
        )
        assertEquals(File(earlier, "old.tgz"), restored("r-old").single().file)
        assertEquals(DlStatus.DONE, restored("r-old").single().status)
        assertTrue(restored("r-hidden").isEmpty())
        assertEquals("one.tgz", restored("r-twice").single().file.name)
    }

    @Test fun partialDownloadSavedUnderTheNullIdIsAdopted() {
        val dir = temp.newFolder("null-id")
        val file = File(dir, "rom.tgz")
        val total = 5L * 1024 * 1024
        val oldPart = RomDownloader.partFile(file, "null")
        RandomAccessFile(oldPart, "rw").use { it.setLength(total) }
        val oldState = File(dir, oldPart.name.removeSuffix(".part") + ".mtpart")
        oldState.writeText("v2:$total:null\n\"tag\"\nhttps://h/old\n0,")
        val id = "https://h/null-id/rom.tgz"
        RomDownloader.restore(listOf(dir), emptySet(), listOf(item(id, "rom.tgz", link = id)))
        val task = restored(id).single()
        assertEquals(DlStatus.PAUSED, task.status)
        assertEquals(4L * 1024 * 1024, task.downloaded)
        assertTrue(RomDownloader.partFile(file, id).exists())
        assertTrue(!oldPart.exists() && !oldState.exists())
    }

    @Test fun resumeSurvivesASignedUrlThatChangesOnEveryRequest() = runBlocking {
        val chunk = 4 * 1024 * 1024
        val payload = ByteArray(chunk + 4096) { (it % 251).toByte() }
        val ranges = Collections.synchronizedList(ArrayList<String>())
        val signature = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rom.bin") { ex ->
            ex.responseHeaders.add("Location", "/signed?st=${signature.incrementAndGet()}")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/signed") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            ranges.add(range)
            val (start, end) = range.removePrefix("bytes=").split("-").map { it.toInt() }
            ex.responseHeaders.add("ETag", "\"v1\"")
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, (end - start + 1).toLong())
            ex.responseBody.use { it.write(payload, start, end - start + 1) }
        }
        server.start()
        try {
            val dir = temp.newFolder("resume")
            val file = File(dir, "rom.bin")
            val id = "signed-resume"
            val part = RomDownloader.partFile(file, id)
            RandomAccessFile(part, "rw").use { it.setLength(payload.size.toLong()); it.write(payload, 0, chunk) }
            File(dir, part.name.removeSuffix(".part") + ".mtpart")
                .writeText("v2:${payload.size}:$id\n\"v1\"\nhttp://127.0.0.1/signed?st=old\n0,")
            val link = "http://127.0.0.1:${server.address.port}/rom.bin"
            val done = RomDownloader.downloadToTaskForTest(DownloadTask(id, item(id, "rom.bin", link = link), file))
            assertEquals(done.error, DlStatus.DONE, done.status)
            assertArrayEquals(payload, file.readBytes())
            assertEquals(listOf("bytes=0-0", "bytes=$chunk-${payload.size - 1}"), ranges.toList())
        } finally {
            server.stop(0)
        }
    }

    // ── Updater ──────────────────────────────────────────────────────────────

    @Suppress("DEPRECATION")
    @Test fun android9And10AlsoAskForTheOldSignatureFlag() {
        assertEquals(PackageManager.GET_SIGNATURES, AppUpdater.signatureFlags(27))
        for (sdk in listOf(28, 29, 35)) {
            assertNotEquals(0, AppUpdater.signatureFlags(sdk) and PackageManager.GET_SIGNATURES)
            assertNotEquals(0, AppUpdater.signatureFlags(sdk) and PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }
}
