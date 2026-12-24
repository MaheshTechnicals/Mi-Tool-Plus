package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.FlashableRecoveryRom
import com.maheshtechnicals.mitoolplus.data.model.MiAssistantDeviceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin client for Xiaomi's `miotaV3.php` OTA verification & flashable Recovery ROM finder
 * used by Mi-Assistant (`sideload-host:<size>:<chunk>:<validate>:0`).
 */
class MiAssistantClient {

    data class LocalHashes(
        val md5: String,
        val sha1: String,
        val totalBytes: Long
    )

    data class ValidateCandidate(
        val keyName: String,
        val md5: String,
        val validateToken: String,
        val eraseFlag: String
    )

    data class ValidatedPackageResult(
        val validateToken: String,
        val eraseFlag: String,
        val eraseWarning: Boolean
    )

    suspend fun computeMd5AndSha1(
        stream: InputStream,
        totalBytes: Long,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): LocalHashes = withContext(Dispatchers.IO) {
        val md5 = MessageDigest.getInstance("MD5")
        val sha1 = MessageDigest.getInstance("SHA-1")
        val buf = ByteArray(1024 * 1024)
        var hashed = 0L
        while (true) {
            if (isCancelled()) error("Verification cancelled by user")
            val n = stream.read(buf)
            if (n <= 0) break
            md5.update(buf, 0, n)
            sha1.update(buf, 0, n)
            hashed += n
            if (totalBytes > 0L) {
                onProgress((hashed.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
            }
        }
        LocalHashes(
            md5 = md5.digest().joinToString("") { "%02x".format(it) },
            sha1 = sha1.digest().joinToString("") { "%02x".format(it) },
            totalBytes = hashed
        )
    }

    suspend fun findFlashableRoms(info: MiAssistantDeviceInfo): Result<List<FlashableRecoveryRom>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rootJson = queryMiOtaServer(info, pkgMd5 = "").getOrThrow()
                val candidates = extractValidateCandidates(rootJson)
                val out = mutableListOf<FlashableRecoveryRom>()
                for (cand in candidates) {
                    val pkgObj = queryMiOtaServer(info, pkgMd5 = cand.md5).getOrNull()?.optJSONObject("PkgRom")
                        ?: continue
                    if (pkgObj.optString("Validate").isBlank()) continue
                    val version = pkgObj.optString("version")
                    val filename = pkgObj.optString("filename")
                    if (filename.isBlank()) continue
                    out += FlashableRecoveryRom(
                        version = version,
                        filename = filename,
                        md5 = pkgObj.optString("md5").ifBlank { cand.md5 },
                        downloadUrl = "https://bigota.d.miui.com/$version/$filename",
                        eraseRequired = cand.eraseFlag == "1" || pkgObj.optString("Erase") == "1"
                    )
                }
                out
            }
        }

    suspend fun verifyPackageForDevice(
        info: MiAssistantDeviceInfo,
        md5: String,
        sha1: String
    ): Result<ValidatedPackageResult> = withContext(Dispatchers.IO) {
        runCatching {
            var rootJson = queryMiOtaServer(info, pkgMd5 = md5).getOrThrow()
            var pkg = rootJson.optJSONObject("PkgRom") ?: JSONObject()

            if (pkg.optString("Validate").isNotBlank()) {
                val decoded = decryptValidateToken(pkg.optString("Validate"))
                val serverSha1 = decoded.optString("SHA1")
                if (!serverSha1.equals(sha1, ignoreCase = true)) {
                    error("SHA-1 mismatch between local Recovery ROM and Xiaomi OTA server.")
                }
            } else {
                val checkJson = queryMiOtaServer(info, pkgMd5 = "").getOrThrow()
                val candidates = extractValidateCandidates(checkJson)
                val match = candidates.firstOrNull { cand ->
                    val decoded = runCatching { decryptValidateToken(cand.validateToken) }.getOrNull()
                    decoded?.optString("SHA1").equals(sha1, ignoreCase = true)
                } ?: error("Xiaomi server rejected this Recovery ROM for ${info.device.ifBlank { "this device" }}. Check 'Allowed ROMs' to see permitted packages.")

                var resolvedPkg = JSONObject()
                    .put("Validate", match.validateToken)
                    .put("md5", match.md5)
                    .put("Erase", match.eraseFlag)

                if (!match.md5.equals(md5, ignoreCase = true)) {
                    val refreshed = queryMiOtaServer(info, pkgMd5 = match.md5).getOrThrow().optJSONObject("PkgRom")
                    if (refreshed == null || refreshed.optString("Validate").isBlank()) {
                        error("Server did not return a flashable Validate ticket for matched ROM.")
                    }
                    val decoded = decryptValidateToken(refreshed.optString("Validate"))
                    if (!decoded.optString("SHA1").equals(sha1, ignoreCase = true)) {
                        error("SHA-1 mismatch between local ROM and matched Xiaomi server entry.")
                    }
                    resolvedPkg = refreshed
                }
                pkg = resolvedPkg
            }

            val token = pkg.optString("Validate")
            require(token.isNotBlank()) { "Missing Validate ticket from Xiaomi OTA server." }
            val eraseFlag = pkg.optString("Erase", "")
            ValidatedPackageResult(
                validateToken = token,
                eraseFlag = eraseFlag,
                eraseWarning = eraseFlag != "0"
            )
        }
    }

    suspend fun queryMiOtaServer(
        info: MiAssistantDeviceInfo,
        pkgMd5: String
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        runCatching {
            val zoneInt = info.romZone.trim().toIntOrNull() ?: 2
            val payload = JSONObject()
                .put("d", info.device.ifBlank { info.productDevice })
                .put("v", info.version)
                .put("c", info.codebase)
                .put("b", info.branch)
                .put("sn", info.serialNumber)
                .put("l", "en-US")
                .put("f", "1")
                .put("options", JSONObject().put("zone", zoneInt))
                .put("pkg", pkgMd5)

            val encryptedB64 = encryptOtaPayload(payload.toString())
            val formBody = "q=${URLEncoder.encode(encryptedB64, "UTF-8")}&t=&s=1"

            val conn = (URL(MIOTA_V3_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("User-Agent", MI_TUNES_UA)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val code: Int
            val respText: String
            try {
                conn.outputStream.use { it.write(formBody.toByteArray(StandardCharsets.UTF_8)) }
                code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                respText = stream.bufferedReader().use { it.readText() }.trim()
            } finally {
                conn.disconnect()
            }
            if (code !in 200..299) {
                error("update.miui.com returned HTTP $code")
            }
            val decrypted = decryptOtaPayload(respText)
            JSONObject(decrypted)
        }
    }

    companion object {
        /** Sideload phase shown from the Cancel tap until the USB transfer has stopped. */
        const val CANCELLING_LABEL = "Cancelling"
        private const val COPY_SPACE_MARGIN = 64L * 1024 * 1024

        /** miotaV3 and the erase warning need a real identity; a blank codename or version means the read failed. */
        fun requireUsableInfo(info: MiAssistantDeviceInfo): MiAssistantDeviceInfo {
            require(info.device.isNotBlank() && info.version.isNotBlank()) {
                "Mi-Recovery did not report the device and its version. Reconnect in Mi-Assistant mode and try again."
            }
            return info
        }

        /**
         * Buffers a ROM that cannot be read with random access (a pipe from a document provider) into [target].
         * [expectedBytes] <= 0 means the provider did not say how large it is.
         */
        suspend fun copyToFile(open: () -> InputStream, target: File, expectedBytes: Long): Unit =
            withContext(Dispatchers.IO) {
                target.delete()
                val free = target.absoluteFile.parentFile?.usableSpace ?: 0L
                if (expectedBytes > 0L && free in 1L until expectedBytes + COPY_SPACE_MARGIN) {
                    error(
                        "Not enough free space to buffer the package: " +
                            "${expectedBytes / (1024 * 1024)} MB needed, ${free / (1024 * 1024)} MB free"
                    )
                }
                var copied = 0L
                open().use { input ->
                    target.outputStream().use { out ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            copied += n
                        }
                    }
                }
                if (copied < expectedBytes) error("The ROM could not be read completely ($copied of $expectedBytes bytes)")
            }

        const val MIOTA_V3_URL = "http://update.miui.com/updates/miotaV3.php"
        private const val MI_TUNES_UA = "MiTunes_UserAgent_v3.0"
        private val AES_KEY = "miuiotavalided11".toByteArray(StandardCharsets.US_ASCII)
        private val AES_IV = "0102030405060708".toByteArray(StandardCharsets.US_ASCII)

        // Official Xiaomi Recovery OTA RSA-2048 X.509 public key (Base64 DER)
        private const val XIAOMI_OTA_RSA_PUBLIC_KEY_B64 =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAs3X/eMU56OEc5buvfnXe" +
                "D+9X4xKsImY7Q3Y+FY/xcdRIIvypKPjqxgqV548+Vf/H2VHeUXsMgiaeAqbmNAwP" +
                "BU0He0p0YlUEOZ9Bkn6dKniuEe9G7PeL3tx6qjnf+Y5actf7IwJBTGJefa7wt+OZ" +
                "4pNCBfgPHkTW+3VGlioP8rHbnLyZ98BdNxrvcLqJHCTblwomhVR64syqP1/eVOqE" +
                "BKeHT+IkTXFZAzEVGha0FyKgBwcET/851zW93FiiC1HYpubLSiK1crbtDVK2ho4z" +
                "NWzHCPfAfKQQn1VqXthiwxTZ25i4FYbuySwZ7xfXhqJwcLKuxN9uRCHBG8KV9V5T" +
                "7wIDAQAB"

        fun encryptOtaPayload(plainJson: String): String {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(AES_KEY, "AES"), IvParameterSpec(AES_IV))
            val enc = cipher.doFinal(plainJson.toByteArray(StandardCharsets.UTF_8))
            return Base64.getEncoder().encodeToString(enc)
        }

        fun decryptOtaPayload(cipherB64: String): String {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(AES_KEY, "AES"), IvParameterSpec(AES_IV))
            val dec = cipher.doFinal(Base64.getDecoder().decode(cipherB64.trim()))
            return String(dec, StandardCharsets.UTF_8)
        }

        /**
         * Verifies Xiaomi's RSA PKCS#1 Type-1 signed `Validate` blob using big-endian
         * modular exponentiation (`m = c^e mod n`) identically across Android & JVM runtimes.
         */
        fun decryptValidateToken(validateB64: String): JSONObject {
            val pubBytes = Base64.getDecoder().decode(XIAOMI_OTA_RSA_PUBLIC_KEY_B64)
            val key = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(pubBytes)) as RSAPublicKey

            val encryptedBytes = Base64.getDecoder().decode(validateB64.trim())
            val c = BigInteger(1, encryptedBytes)
            val m = c.modPow(key.publicExponent, key.modulus)

            val keySizeBytes = (key.modulus.bitLength() + 7) / 8
            val mRaw = m.toByteArray()
            val padded = ByteArray(keySizeBytes)
            if (mRaw.size >= keySizeBytes) {
                System.arraycopy(mRaw, mRaw.size - keySizeBytes, padded, 0, keySizeBytes)
            } else {
                System.arraycopy(mRaw, 0, padded, keySizeBytes - mRaw.size, mRaw.size)
            }

            require(padded.size >= 11 && padded[0] == 0x00.toByte() && padded[1] == 0x01.toByte()) {
                "Invalid PKCS#1 Type 1 Validate signature header"
            }
            var sep = -1
            for (i in 2 until padded.size) {
                if (padded[i] == 0x00.toByte()) {
                    sep = i
                    break
                }
            }
            require(sep > 2) { "PKCS#1 padding separator (0x00) not found" }
            val jsonStr = String(padded, sep + 1, padded.size - (sep + 1), StandardCharsets.UTF_8)
                .replace("}{", ",")
            return JSONObject(jsonStr)
        }

        fun extractValidateCandidates(rootJson: JSONObject): List<ValidateCandidate> {
            val out = mutableListOf<ValidateCandidate>()
            val seenMd5 = HashSet<String>()

            fun walk(node: Any?, parentKey: String) {
                when (node) {
                    is JSONObject -> {
                        val validate = node.optString("Validate")
                        if (validate.isNotBlank() && parentKey.isNotBlank()) {
                            val md5 = node.optString("md5")
                            if (md5.isNotBlank() && seenMd5.add(md5)) {
                                out += ValidateCandidate(
                                    keyName = parentKey,
                                    md5 = md5,
                                    validateToken = validate,
                                    eraseFlag = node.optString("Erase")
                                )
                            }
                        }
                        val keys = node.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            walk(node.opt(k), k)
                        }
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) {
                            walk(node.opt(i), parentKey)
                        }
                    }
                }
            }

            walk(rootJson, "")
            return out
        }
    }
}
