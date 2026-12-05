package com.maheshtechnicals.mitoolplus

import com.maheshtechnicals.mitoolplus.core.ApplyParseResult
import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.core.MiAssistantClient
import com.maheshtechnicals.mitoolplus.core.MiFlashRomManager
import com.maheshtechnicals.mitoolplus.core.RawApiCallResult
import com.maheshtechnicals.mitoolplus.core.RecoveryRomInspector
import com.maheshtechnicals.mitoolplus.core.RemotePayloadParser
import com.maheshtechnicals.mitoolplus.core.RemoteZipExtractor
import com.maheshtechnicals.mitoolplus.core.TgzRomParser
import com.maheshtechnicals.mitoolplus.core.XiaomiCommunityClient
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.core.XiaomiUnlockClient
import com.maheshtechnicals.mitoolplus.usb.FastbootProtocol
import com.maheshtechnicals.mitoolplus.usb.SparseImageHelper
import com.maheshtechnicals.mitoolplus.core.timing.ApplyExecutor
import com.maheshtechnicals.mitoolplus.core.timing.BurstEngine
import com.maheshtechnicals.mitoolplus.core.timing.ClockProvider
import com.maheshtechnicals.mitoolplus.core.timing.LatencyProbe
import com.maheshtechnicals.mitoolplus.core.timing.NtpClock
import com.maheshtechnicals.mitoolplus.core.timing.SntpSample
import com.maheshtechnicals.mitoolplus.core.timing.TriggerPlanner
import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import com.maheshtechnicals.mitoolplus.data.model.ApplyLogLevel
import com.maheshtechnicals.mitoolplus.data.model.ApplyOutcome
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.FastbootAction
import com.maheshtechnicals.mitoolplus.data.model.FlashMode
import com.maheshtechnicals.mitoolplus.data.model.LatencyQuality
import com.maheshtechnicals.mitoolplus.data.model.RomPackageType
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MiToolUnitTest {

    @Test
    fun formatUtils_formatsBytesAndDurations() {
        assertEquals("512 B", FormatUtils.formatBytes(512))
        assertEquals("2.0 KB", FormatUtils.formatBytes(2048))
        assertEquals("5.0 MB", FormatUtils.formatBytes(5L * 1024 * 1024))
        assertEquals("1.50 GB", FormatUtils.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("01h 02m 03s", FormatUtils.formatDuration(((3600 + 120 + 3) * 1000L)))
        assertTrue(FormatUtils.currentBeijingTime().matches(Regex("\\d{2}:\\d{2}:\\d{2}")))
        assertTrue(FormatUtils.countdownToBeijingMidnight().contains("h"))
        assertTrue(FormatUtils.millisUntilBeijingMidnight(-150) > 0L)
    }

    @Test
    fun regionsAndFlashModes_areConfigured() {
        assertEquals(6, DataCenterRegion.entries.size)
        assertEquals("flash_all.sh", FlashMode.CLEAN_ALL.scriptName)
    }

    @Test
    fun tgzRomParser_inspectsResolvesAndStreamsImages() {
        val bootData = "ANDROID!BOOT".toByteArray()
        val vbmetaData = "AVB0".toByteArray()
        val flashAllScript = "#!/bin/bash\nfastboot flash boot images/boot.img\nfastboot flash vbmeta images/vbmeta.img\n".toByteArray()
        val saveDataScript = "#!/bin/bash\nfastboot flash boot images/boot.img\n".toByteArray()

        val tgzBytes = buildTgz(
            mapOf(
                "rom/flash_all.sh" to flashAllScript,
                "rom/flash_all_except_storage.sh" to saveDataScript,
                "rom/images/boot.img" to bootData,
                "rom/images/vbmeta.img" to vbmetaData
            )
        )

        val inspection = TgzRomParser.inspectTgz(ByteArrayInputStream(tgzBytes))
        assertTrue(inspection.scripts.containsKey("flash_all.sh"))
        assertTrue(inspection.scripts.containsKey("flash_all_except_storage.sh"))
        assertEquals(2, inspection.imageEntries.size)

        val cleanSteps = TgzRomParser.resolveFlashSteps(inspection, FlashMode.CLEAN_ALL)
        assertEquals(2, cleanSteps.size)
        assertEquals("boot", cleanSteps[0].partition)
        assertEquals("vbmeta", cleanSteps[1].partition)

        val saveSteps = TgzRomParser.resolveFlashSteps(inspection, FlashMode.SAVE_USER_DATA)
        assertEquals(1, saveSteps.size)
        assertEquals("boot", saveSteps[0].partition)

        val loaded = mutableMapOf<String, ByteArray>()
        TgzRomParser.streamSelectedImages(
            ByteArrayInputStream(tgzBytes),
            setOf("rom/images/boot.img")
        ) { name, bytes -> loaded[name] = bytes }
        assertEquals(bootData.toList(), loaded["rom/images/boot.img"]?.toList())
    }

    @Test
    fun recoveryRomInspector_validatesZipPackages() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("payload.bin"))
            zos.write(ByteArray(32))
            zos.closeEntry()
        }

        val valid = RecoveryRomInspector.inspect(ByteArrayInputStream(baos.toByteArray()))
        assertTrue(valid.isValidZip)
        assertTrue(valid.hasPayloadBin)
        assertEquals(1, valid.entryCount)

        val invalid = RecoveryRomInspector.inspect(ByteArrayInputStream("not-a-zip".toByteArray()))
        assertFalse(invalid.isValidZip)
        assertEquals(0, invalid.entryCount)
    }

    @Test
    fun remoteZipExtractor_parsesEocdAndCentralDirectory() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("images/boot.img"))
            zos.write("BOOT_PAYLOAD".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("images/vbmeta.img"))
            zos.write("VBMETA_PAYLOAD".toByteArray())
            zos.closeEntry()
        }
        val zipBytes = baos.toByteArray()
        val eocdPos = RemoteZipExtractor.findEocdOffsetInTail(zipBytes)
        assertTrue(eocdPos >= 0)

        val eocdBuf = ByteBuffer.wrap(zipBytes, eocdPos, zipBytes.size - eocdPos)
            .slice()
            .order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = eocdBuf.getInt(12)
        val cdOffset = eocdBuf.getInt(16)
        val cdBytes = zipBytes.copyOfRange(cdOffset, cdOffset + cdSize)

        val entries = RemoteZipExtractor.parseCentralDirectoryBytes(cdBytes)
        assertEquals(2, entries.size)
        assertEquals("images/boot.img", entries[0].fileName)
        assertEquals("images/vbmeta.img", entries[1].fileName)
    }

    @Test
    fun xiaomiCookieParser_extractsTokenAndUserIdStrictly() {
        val validCookie = "userId=198273645; new_bbs_serviceToken=AbCdEf1234567890XYZ_token; path=/"
        val auth = XiaomiCookieParser.extractAuthFromCookies(validCookie)
        assertEquals("198273645", auth?.userId)
        assertEquals("AbCdEf1234567890XYZ_token", auth?.serviceToken)

        assertEquals(null, XiaomiCookieParser.extractServiceTokenFromCookies("new_bbs_serviceToken=deleted;"))
        assertEquals(null, XiaomiCookieParser.extractServiceTokenFromCookies("new_bbs_serviceToken=short;"))
        assertTrue(XiaomiCookieParser.isAllowedXiaomiHost("account.xiaomi.com"))
        assertTrue(XiaomiCookieParser.isAllowedXiaomiHost("sgp-api.buy.mi.com"))
        assertFalse(XiaomiCookieParser.isAllowedXiaomiHost("evil.example.com"))
    }

    @Test
    fun triggerPlanner_computesProfilesAndValidatesCustomOffsets() {
        val nowMs = 1_700_000_000_000L
        val autoPlan = TriggerPlanner.plan(nowMs, TimingProfile.AUTO, avgLatencyMs = 120L, customTimingsMs = emptyList())
        assertEquals(1, autoPlan.triggerMomentsBeijingMs.size)
        assertEquals(autoPlan.midnightBeijingMs - 120L, autoPlan.primaryTriggerBeijingMs)

        val euPlan = TriggerPlanner.plan(nowMs, TimingProfile.EUROPE, avgLatencyMs = 0L, customTimingsMs = emptyList())
        assertEquals(6, euPlan.triggerMomentsBeijingMs.size)

        val validated = TriggerPlanner.validateCustomTimings(listOf(57_000, 59_500, 59_100, 59_100, 60_500))
        assertEquals(listOf(59_100, 59_500), validated)
    }

    @Test
    fun ntpAndLatencyHelpers_rejectOutliersAndClassify() {
        val samples = listOf(
            SntpSample("s1", 10L, 40L, 1000L, 1L),
            SntpSample("s2", 12L, 35L, 1000L, 1L),
            SntpSample("s3", 1500L, 500L, 1000L, 1L)
        )
        val best = NtpClock.selectBestSample(samples)
        assertEquals(35L, best?.rttMs)

        assertEquals(125L, LatencyProbe.dropHighestAndAverage(listOf(100L, 150L, 900L)))
        assertEquals(LatencyQuality.GREAT, LatencyProbe.classifyQuality(90L))
        assertEquals(LatencyQuality.GOOD, LatencyProbe.classifyQuality(220L))
        assertEquals(LatencyQuality.POOR, LatencyProbe.classifyQuality(450L))
    }

    @Test
    fun communityClient_parsesStatusAndApplyPayloads() {
        assertEquals(
            AccountApplyState.AccountTooNew,
            XiaomiCommunityClient.parseStatusBody("""{"code":0,"data":{"is_pass":4,"button_state":3}}""")
        )
        assertEquals(
            AccountApplyState.ReadyToApply,
            XiaomiCommunityClient.parseStatusBody("""{"code":0,"data":{"is_pass":0,"button_state":1}}""")
        )
        assertEquals(
            AccountApplyState.TokenExpired,
            XiaomiCommunityClient.parseStatusBody("""{"code":100004}""")
        )

        val quota = XiaomiCommunityClient.parseApplyBody("""{"code":0,"data":{"apply_result":3,"deadline_format":"05/12"}}""")
        assertTrue(quota is ApplyParseResult.QuotaReached)
    }

    @Test
    fun burstEngine_stopsEarlyOnApprovalAndLogsShots() = runBlocking {
        val jvmClock = object : ClockProvider {
            override fun currentTimeMillis(): Long = System.currentTimeMillis()
            override fun elapsedRealtimeNanos(): Long = System.nanoTime()
        }
        val engine = BurstEngine(NtpClock(clock = jvmClock), XiaomiCommunityClient())
        val logs = mutableListOf<Pair<ApplyLogLevel, String>>()
        var calls = 0
        val fakeExecutor = object : ApplyExecutor {
            override fun sendApply(): Pair<ApplyParseResult, RawApiCallResult> {
                calls++
                val res = if (calls == 1) ApplyParseResult.Rejected else ApplyParseResult.Approved("2027-01-01")
                return res to RawApiCallResult(200, "{}", 25L)
            }

            override suspend fun checkStatus(): AccountApplyState = AccountApplyState.Approved("2027-01-01")
        }

        val now = System.currentTimeMillis()
        val summary = engine.executeBurst(
            token = "tok",
            deviceId = "dev",
            triggerMomentsBeijingMs = listOf(now),
            burstCount = 5,
            burstIntervalMs = 10,
            onProgress = { _, _ -> },
            onLog = { lvl, msg -> logs.add(lvl to msg) },
            executorOverride = fakeExecutor,
            dispatcherOverride = Dispatchers.Default,
            beijingNowProvider = { System.currentTimeMillis() }
        )

        assertEquals(ApplyOutcome.APPROVED, summary.outcome)
        assertEquals("2027-01-01", summary.validUntil)
        assertTrue(summary.requestsSent in 2..5)
        assertTrue(logs.any { it.first == ApplyLogLevel.SUCCESS && it.second.contains("APPROVED") })
    }

    @Test
    fun xiaomiCookieParser_extractsFullSsoTokensIncludingPassToken() {
        val cookieHeader = "passToken=EXPIRED; passToken=V1_valid_pass_token_123456; " +
            "deviceId=wb_abc1234567; userId=deleted; userId=5707589467; " +
            "new_bbs_serviceToken=Nb1F2gValidCommunityToken987654"
        val unlockCookies = "serviceToken=UnlockServiceTokenSecretValue1234"
        val extracted = XiaomiCookieParser.extractFullAuthFromCookies(cookieHeader, unlockCookies)
        assertTrue(extracted != null)
        assertEquals("V1_valid_pass_token_123456", extracted?.passToken)
        assertEquals("wb_abc1234567", extracted?.deviceId)
        assertEquals("5707589467", extracted?.userId)
        assertEquals("Nb1F2gValidCommunityToken987654", extracted?.communityToken)
        assertEquals("UnlockServiceTokenSecretValue1234", extracted?.unlockServiceToken)
    }

    @Test
    fun xiaomiUnlockClient_encryptsSignsDecryptsAndMapsErrors() {
        val rawKey = ByteArray(16) { (it + 1).toByte() }
        val ssecurity = java.util.Base64.getEncoder().encodeToString(rawKey)
        val params = mapOf(
            "r" to "abcdefghijklmnop",
            "data" to """{"product":"fuxi"}"""
        )
        val encrypted = XiaomiUnlockClient.buildEncryptedQueryParams(
            path = "/api/v2/nonce",
            paramsRaw = params,
            ssecurity = ssecurity
        )
        assertTrue(encrypted.containsKey("sign"))
        assertTrue(encrypted.containsKey("signature"))
        assertTrue(encrypted.containsKey("r"))
        assertTrue(encrypted.containsKey("data"))
        assertTrue(encrypted.containsKey("sid"))

        // Round-trip AES response decryption
        val innerB64 = java.util.Base64.getEncoder().encodeToString(
            """{"code":0,"nonce":"xyz123"}""".toByteArray(Charsets.UTF_8)
        )
        val outerEncryptedB64 = XiaomiUnlockClient.aesCbcEncryptBase64(
            innerB64.toByteArray(Charsets.UTF_8),
            rawKey
        )
        val decoded = XiaomiUnlockClient.decryptUnlockResponse(outerEncryptedB64, ssecurity)
        assertEquals(0, decoded.getInt("code"))
        assertEquals("xyz123", decoded.getString("nonce"))

        assertEquals(DataCenterRegion.INDIA, DataCenterRegion.fromCountryCode("IN"))
        assertEquals(DataCenterRegion.EUROPE, DataCenterRegion.fromCountryCode("DE"))
        val waitErr = XiaomiUnlockClient.mapUnlockError(20036, "Please unlock 168 hours later")
        assertEquals(168, waitErr.waitHours)
        assertTrue(waitErr.description.contains("168 hours"))
    }

    @Test
    fun fastbootProtocol_normalizesMultiLineTokensAndHex() {
        val token = FastbootProtocol.normalizeTokenLines(
            infoMessages = listOf("token: VQEBAAAA", "token: 1234ABCD"),
            payload = ""
        )
        assertEquals("VQEBAAAA1234ABCD", token)

        val bytes = FastbootProtocol.hexToBytes("0a1bff")
        assertEquals(3, bytes.size)
        assertEquals(0x0A.toByte(), bytes[0])
        assertEquals(0x1B.toByte(), bytes[1])
        assertEquals(0xFF.toByte(), bytes[2])
    }

    @Test
    fun tgzRomParser_parsesRealXiaomiVariablesAbSlotsEraseAndLock() {
        val script = """
            #!/bin/bash
            CURRENT_ANTI_VER=2
            fastboot $* getvar product 2>&1 | grep "^product: *fuxi"
            fastboot $* flash vbmeta_ab `dirname $0`/images/vbmeta.img || exit 1
            fastboot $* erase metadata || exit 1
            fastboot $* set_active a || exit 1
            fastboot $* oem lock || exit 1
        """.trimIndent()
        val images = mapOf("fuxi_images/images/vbmeta.img" to 4096L)
        val actions = TgzRomParser.parseScriptActions(script, images, isAbDevice = true)
        assertEquals(5, actions.size)
        assertEquals(FastbootAction.Flash("vbmeta_a", "fuxi_images/images/vbmeta.img", 4096L), actions[0])
        assertEquals(FastbootAction.Flash("vbmeta_b", "fuxi_images/images/vbmeta.img", 4096L), actions[1])
        assertEquals(FastbootAction.Erase("metadata"), actions[2])
        assertEquals(FastbootAction.SetActiveSlot("a"), actions[3])
        assertEquals(FastbootAction.OemCommand("lock"), actions[4])

        val (product, anti) = TgzRomParser.extractSafetyMetadata(mapOf("flash_all_lock.sh" to script))
        assertEquals("fuxi", product)
        assertEquals("2", anti)
    }

    @Test
    fun miFlashRomManager_inspectsFastbootZipAndRecoveryOtaZip() {
        val fbZip = buildZip(
            mapOf(
                "linux_fastboot_first_install_with_data_format.sh" to "fastboot $* flash boot images/boot.img\n".toByteArray(),
                "images/boot.img" to ByteArray(2048) { 0x11 }
            )
        )
        val fbRes = MiFlashRomManager.inspectZip(ByteArrayInputStream(fbZip), "xiaomi.eu_rom.zip")
        assertEquals(RomPackageType.ZIP_FASTBOOT, fbRes.packageType)
        assertFalse(fbRes.isRecoveryOta)
        val resolved = MiFlashRomManager.resolveActions(fbRes, FlashMode.CLEAN_ALL, "boot")
        assertEquals(1, resolved.size)
        assertEquals(FastbootAction.Flash("boot", "images/boot.img", 2048L), resolved.first())

        val otaZip = buildZip(
            mapOf(
                "META-INF/com/google/android/update-binary" to "#!/sbin/sh".toByteArray(),
                "system.new.dat.br" to ByteArray(512)
            )
        )
        val otaRes = MiFlashRomManager.inspectZip(ByteArrayInputStream(otaZip), "miui_ota.zip")
        assertEquals(RomPackageType.RECOVERY_OTA_ZIP, otaRes.packageType)
        assertTrue(otaRes.isRecoveryOta)
    }

    @Test
    fun sparseImageHelper_parsesAndStreamsValidSparseImage() = runBlocking {
        val blockSize = 4096L
        val chunkPayload = ByteArray(4096) { 0x5A }
        val totalChunks = 3
        val tmpIn = java.io.File.createTempFile("test_sparse_in", ".img")
        val sliceDir = java.io.File(tmpIn.parentFile, "test_sparse_slices_${System.nanoTime()}")
        try {
            java.io.FileOutputStream(tmpIn).use { fos ->
                fos.write(SparseImageHelper.buildSparseHeaderBytes(blockSize, totalChunks.toLong(), totalChunks))
                repeat(totalChunks) {
                    fos.write(
                        SparseImageHelper.encodeChunkHeader(
                            SparseImageHelper.CHUNK_TYPE_RAW,
                            0,
                            1L,
                            12L + chunkPayload.size
                        )
                    )
                    fos.write(chunkPayload)
                }
            }
            assertTrue(SparseImageHelper.isSparseFile(tmpIn))
            val slicesSeen = mutableListOf<Long>()
            SparseImageHelper.streamResparesedSlices(tmpIn, 32L * 1024L * 1024L, sliceDir) { slice ->
                slicesSeen.add(slice.sizeBytes)
                assertTrue(SparseImageHelper.isSparseFile(slice.file))
            }
            assertEquals(1, slicesSeen.size)
            assertEquals(tmpIn.length(), slicesSeen.first())
        } finally {
            tmpIn.delete()
            sliceDir.deleteRecursively()
        }
    }

    @Test
    fun miAssistantClient_encryptsOtaPayloadsExtractsCandidatesAndHashes() = runBlocking {
        val sampleJson = """{"d":"fuxi","v":"OS2.0.1.0","options":{"zone":2}}"""
        val cipherText = MiAssistantClient.encryptOtaPayload(sampleJson)
        val decrypted = MiAssistantClient.decryptOtaPayload(cipherText)
        assertEquals(sampleJson, decrypted)

        val root = org.json.JSONObject(
            """
            {
              "CurrentRom": {
                "md5": "abc123md5",
                "Validate": "TOKEN_A",
                "Erase": "0"
              },
              "LatestFullRom": {
                "md5": "def456md5",
                "Validate": "TOKEN_B",
                "Erase": "1"
              }
            }
            """.trimIndent()
        )
        val candidates = MiAssistantClient.extractValidateCandidates(root)
        assertEquals(2, candidates.size)
        assertEquals("abc123md5", candidates[0].md5)
        assertEquals("0", candidates[0].eraseFlag)
        assertEquals("1", candidates[1].eraseFlag)

        val client = MiAssistantClient()
        val payload = "hello-miassistant".toByteArray()
        val hashes = client.computeMd5AndSha1(ByteArrayInputStream(payload), payload.size.toLong())
        assertEquals(32, hashes.md5.length)
        assertEquals(40, hashes.sha1.length)
        assertEquals(payload.size.toLong(), hashes.totalBytes)
    }

    @Test
    fun recoveryRomInspector_extractsAndroidMetadata() {
        val zipBytes = buildZip(
            mapOf(
                "payload.bin" to ByteArray(64),
                "META-INF/com/android/metadata" to "pre-device=fuxi\nota-type=AB\npost-build-incremental=OS2.0.1.0.VMCMIXM\n".toByteArray()
            )
        )
        val inspected = RecoveryRomInspector.inspect(ByteArrayInputStream(zipBytes))
        assertTrue(inspected.isValidZip)
        assertTrue(inspected.hasPayloadBin)
        assertEquals("fuxi", inspected.preDevice)
        assertEquals("AB", inspected.otaType)
        assertEquals("OS2.0.1.0.VMCMIXM", inspected.buildId)
        assertTrue(inspected.metadataSummary.contains("fuxi"))
    }

    @Test
    fun burstEngine_rechecksStatusOn100003AndConfirmsApproval() = runBlocking {
        val jvmClock = object : ClockProvider {
            override fun currentTimeMillis(): Long = System.currentTimeMillis()
            override fun elapsedRealtimeNanos(): Long = System.nanoTime()
        }
        val engine = BurstEngine(NtpClock(clock = jvmClock), XiaomiCommunityClient())
        val logs = mutableListOf<Pair<ApplyLogLevel, String>>()
        val fakeExecutor = object : ApplyExecutor {
            override fun sendApply(): Pair<ApplyParseResult, RawApiCallResult> {
                return ApplyParseResult.MaybeApprovedRecheck to RawApiCallResult(200, """{"code":100003}""", 25L)
            }

            override suspend fun checkStatus(): AccountApplyState = AccountApplyState.Approved("2027-02-01")
        }
        val now = System.currentTimeMillis()
        val summary = engine.executeBurst(
            token = "dummy_token",
            deviceId = "dev123",
            triggerMomentsBeijingMs = listOf(now),
            burstCount = 2,
            burstIntervalMs = 5,
            onProgress = { _, _ -> },
            onLog = { lvl, msg -> logs.add(lvl to msg) },
            executorOverride = fakeExecutor,
            dispatcherOverride = Dispatchers.Default,
            beijingNowProvider = { System.currentTimeMillis() }
        )
        assertEquals(ApplyOutcome.APPROVED, summary.outcome)
        assertEquals("2027-02-01", summary.validUntil)
        assertEquals(0, summary.badResponseCount)
        assertTrue(logs.any { it.second.contains("100003") })
        assertTrue(logs.any { it.first == ApplyLogLevel.SUCCESS && it.second.contains("APPROVED") })
    }

    @Test
    fun remoteZipExtractor_parsesZip64ExtraFieldOffsetsAndSizes() {
        val fileName = "payload.bin".toByteArray(Charsets.UTF_8)
        val zip64Extra = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0001.toShort()) // ZIP64 extra field tag
            putShort(24.toShort())     // data size (3 * 8 bytes)
            putLong(5_500_000_000L)    // uncompressed size (>4 GB)
            putLong(5_500_000_000L)    // compressed size (>4 GB)
            putLong(4_300_000_000L)    // local header offset (>4 GB)
        }.array()

        val cdEntry = ByteBuffer.allocate(46 + fileName.size + zip64Extra.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x02014b50)
            putShort(45.toShort())     // version made by
            putShort(45.toShort())     // version needed
            putShort(0)                // flags
            putShort(0)                // method STORED
            putShort(0); putShort(0)   // mod time / date
            putInt(0)                  // crc
            putInt(0xFFFFFFFF.toInt()) // 32-bit comp size overflow sentinel
            putInt(0xFFFFFFFF.toInt()) // 32-bit uncomp size overflow sentinel
            putShort(fileName.size.toShort())
            putShort(zip64Extra.size.toShort())
            putShort(0)                // comment len
            putShort(0); putShort(0)   // disk / internal attrs
            putInt(0)                  // external attrs
            putInt(0xFFFFFFFF.toInt()) // 32-bit local offset overflow sentinel
            put(fileName)
            put(zip64Extra)
        }.array()

        val entries = RemoteZipExtractor.parseCentralDirectoryBytes(cdEntry)
        assertEquals(1, entries.size)
        assertEquals("payload.bin", entries[0].fileName)
        assertEquals(5_500_000_000L, entries[0].uncompressedSize)
        assertEquals(5_500_000_000L, entries[0].compressedSize)
        assertEquals(4_300_000_000L, entries[0].localHeaderOffset)
    }

    @Test
    fun remoteZipExtractor_inspectsAndExtractsPayloadPartitionsViaHttpRangeWithRedirectAndSha256() = runBlocking {
        // Build an original 13,000-byte fake boot.img spanning RAW + XZ + ZSTD + BZ2 blocks
        val blockSize = 4096
        val bootRaw = ByteArray(13_000) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val bootDigest = java.security.MessageDigest.getInstance("SHA-256").digest(bootRaw)

        val blk0 = bootRaw.copyOfRange(0, 4096)
        val blk1 = bootRaw.copyOfRange(4096, 8192)
        val blk2 = bootRaw.copyOfRange(8192, 12288)
        val blk3Padded = ByteArray(4096).also { dst ->
            System.arraycopy(bootRaw, 12288, dst, 0, bootRaw.size - 12288)
        }

        val xzBlob = ByteArrayOutputStream().also { out ->
            org.tukaani.xz.XZOutputStream(out, org.tukaani.xz.LZMA2Options(1)).use { it.write(blk1) }
        }.toByteArray()
        val zstdBlob = com.github.luben.zstd.Zstd.compress(blk2)
        val bzBlob = ByteArrayOutputStream().also { out ->
            org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(out).use { it.write(blk3Padded) }
        }.toByteArray()

        val blobsConcat = ByteArrayOutputStream().apply {
            write(blk0)
            write(xzBlob)
            write(zstdBlob)
            write(bzBlob)
        }.toByteArray()

        val off0 = 0L
        val off1 = blk0.size.toLong()
        val off2 = off1 + xzBlob.size
        val off3 = off2 + zstdBlob.size

        fun encodeExtent(start: Long, count: Long): ByteArray = ByteArrayOutputStream().also { o ->
            writeProtoVarintField(o, 1, start)
            writeProtoVarintField(o, 2, count)
        }.toByteArray()

        fun encodeOp(type: Int, dataOffset: Long, dataLen: Long, startBlk: Long): ByteArray = ByteArrayOutputStream().also { o ->
            writeProtoVarintField(o, 1, type.toLong())
            writeProtoVarintField(o, 2, dataOffset)
            writeProtoVarintField(o, 3, dataLen)
            writeProtoBytesField(o, 6, encodeExtent(startBlk, 1L))
        }.toByteArray()

        val partInfoBytes = ByteArrayOutputStream().also { o ->
            writeProtoVarintField(o, 1, bootRaw.size.toLong())
            writeProtoBytesField(o, 2, bootDigest)
        }.toByteArray()

        val bootUpdateBytes = ByteArrayOutputStream().also { o ->
            writeProtoBytesField(o, 1, "boot".toByteArray(Charsets.UTF_8))
            writeProtoBytesField(o, 7, partInfoBytes)
            writeProtoBytesField(o, 8, encodeOp(RemotePayloadParser.OP_REPLACE, off0, blk0.size.toLong(), 0L))
            writeProtoBytesField(o, 8, encodeOp(RemotePayloadParser.OP_REPLACE_XZ, off1, xzBlob.size.toLong(), 1L))
            writeProtoBytesField(o, 8, encodeOp(RemotePayloadParser.OP_REPLACE_ZSTD, off2, zstdBlob.size.toLong(), 2L))
            writeProtoBytesField(o, 8, encodeOp(RemotePayloadParser.OP_REPLACE_BZ, off3, bzBlob.size.toLong(), 3L))
        }.toByteArray()

        val manifestBytes = ByteArrayOutputStream().also { o ->
            writeProtoVarintField(o, 3, blockSize.toLong())
            writeProtoVarintField(o, 12, 0L)
            writeProtoBytesField(o, 13, bootUpdateBytes)
            writeProtoBytesField(o, 18, "2026-12-01".toByteArray(Charsets.UTF_8))
        }.toByteArray()

        val payloadBytes = ByteArrayOutputStream().also { o ->
            o.write("CrAU".toByteArray(Charsets.US_ASCII))
            o.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(2L).array())
            o.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(manifestBytes.size.toLong()).array())
            o.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(0).array())
            o.write(manifestBytes)
            o.write(blobsConcat)
        }.toByteArray()

        // Package payload.bin STORED inside a ZIP archive (standard Xiaomi A/B OTA format)
        val zipBytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zos ->
                val crc = java.util.zip.CRC32().apply { update(payloadBytes) }.value
                val storedEntry = ZipEntry("payload.bin").apply {
                    method = ZipEntry.STORED
                    size = payloadBytes.size.toLong()
                    compressedSize = payloadBytes.size.toLong()
                    this.crc = crc
                }
                zos.putNextEntry(storedEntry)
                zos.write(payloadBytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("META-INF/com/android/metadata"))
                zos.write("post-build=Xiaomi/fuxi/2.0\n".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "/rom.zip")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/rom.zip") { exchange ->
            val rangeHdr = exchange.requestHeaders.getFirst("Range")
            if (exchange.requestMethod.equals("HEAD", ignoreCase = true)) {
                exchange.responseHeaders.add("Content-Length", zipBytes.size.toString())
                exchange.sendResponseHeaders(200, -1)
            } else if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                val (s, e) = rangeHdr.removePrefix("bytes=").split("-")
                val start = s.toInt()
                val end = minOf(e.toIntOrNull() ?: (zipBytes.size - 1), zipBytes.size - 1)
                val len = end - start + 1
                exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${zipBytes.size}")
                exchange.sendResponseHeaders(206, len.toLong())
                exchange.responseBody.use { it.write(zipBytes, start, len) }
            } else {
                exchange.sendResponseHeaders(200, zipBytes.size.toLong())
                exchange.responseBody.use { it.write(zipBytes) }
            }
            exchange.close()
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/redirect"
            val extractor = RemoteZipExtractor()
            val inspection = extractor.inspectRemoteArchive(baseUrl).getOrThrow()

            assertTrue(inspection.archiveInfo.hasPayloadBin)
            assertEquals("2026-12-01", inspection.archiveInfo.securityPatchLevel)
            assertEquals(1, inspection.partitions.size)
            assertEquals("boot", inspection.partitions[0].partitionName)
            assertEquals(bootRaw.size.toLong(), inspection.partitions[0].sizeBytes)

            val extractedOut = ByteArrayOutputStream()
            val extractRes = extractor.extractPayloadPartitionToStream(
                zipUrl = baseUrl,
                partition = inspection.partitions[0],
                archiveInfo = inspection.archiveInfo,
                output = extractedOut
            ).getOrThrow()

            assertTrue(extractRes.sha256Verified)
            assertEquals(bootRaw.size.toLong(), extractRes.bytesWritten)
            assertTrue(bootRaw.contentEquals(extractedOut.toByteArray()))
        } finally {
            server.stop(0)
        }
    }

    private fun writeProtoVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    private fun writeProtoVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeProtoVarint(out, ((fieldNumber shl 3) or 0).toLong())
        writeProtoVarint(out, value)
    }

    private fun writeProtoBytesField(out: ByteArrayOutputStream, fieldNumber: Int, data: ByteArray) {
        writeProtoVarint(out, ((fieldNumber shl 3) or 2).toLong())
        writeProtoVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun buildZip(files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zos ->
            files.forEach { (name, bytes) ->
                zos.putNextEntry(java.util.zip.ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun buildTgz(files: Map<String, ByteArray>): ByteArray {
        val tarOut = ByteArrayOutputStream()
        files.forEach { (name, content) ->
            val header = ByteArray(512)
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
            val mode = "0000644\u0000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(mode, 0, header, 100, mode.size)
            val sizeStr = String.format("%011o\u0000", content.size).toByteArray(Charsets.US_ASCII)
            System.arraycopy(sizeStr, 0, header, 124, sizeStr.size)
            header[156] = '0'.code.toByte()
            val ustar = "ustar\u000000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(ustar, 0, header, 257, ustar.size)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            val checksum = header.sumOf { it.toInt() and 0xFF }
            val chkStr = String.format("%06o\u0000 ", checksum).toByteArray(Charsets.US_ASCII)
            System.arraycopy(chkStr, 0, header, 148, chkStr.size)

            tarOut.write(header)
            tarOut.write(content)
            val rem = content.size % 512
            if (rem != 0) tarOut.write(ByteArray(512 - rem))
        }
        tarOut.write(ByteArray(1024)) // end-of-archive blocks

        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(tarOut.toByteArray()) }
        return gzOut.toByteArray()
    }
}
