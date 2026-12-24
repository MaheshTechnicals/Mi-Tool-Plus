package com.maheshtechnicals.mitoolplus.universal.fastboot

/**
 * One risk policy for every typed fastboot command (audit F14). The terminal UI asks it before showing the
 * confirmation dialog and the view model asks it again before sending, so a command can never reach the phone
 * through a spelling the UI regex happened not to know.
 */
object CommandPolicy {
    /** Partitions whose overwrite can brick a phone or erase the user's data. */
    val CRITICAL_PARTITIONS = setOf(
        // boot chain
        "xbl", "xbl_config", "xbl_ramdump", "abl", "sbl1", "tz", "rpm", "preloader", "preloader1", "preloader_raw", "tee", "lk", "hyp",
        "devcfg", "aop", "uefi", "uefisecapp", "imagefv", "qupfw", "multiimgoem", "cmnlib", "cmnlib64", "keymaster", "keystore",
        "storsec", "apdp", "msadp", "bootloader", "dsp", "bluetooth", "cpucp", "shrm", "featenabler",
        // radio / identity data that cannot be restored from a ROM (IMEI, calibration, Wi-Fi/BT addresses)
        "efs", "modemst1", "modemst2", "fsg", "fsc", "nvram", "nvdata", "nvcfg", "protect1", "protect2", "persist", "modem",
        "devinfo", "proinfo", "seccfg", "frp", "misc", "persistent",
        // verified boot: a wrong vbmeta is a bootloop
        "vbmeta", "vbmeta_system", "vbmeta_vendor", "vbmeta_system_ext",
        // layout and user data
        "super", "super_empty", "userdata", "metadata"
    )

    private val DATA_TARGETS = setOf("userdata", "metadata", "data", "cache", "super")

    fun normalize(raw: String): String {
        var c = raw.trim()
        if (c.startsWith("fastboot ", true) || c.startsWith("fastboot:", true) ||
            c.startsWith("fastboot\t", true)
        ) c = c.substring("fastboot".length)
        val tokens = c.trim(' ', '\t', ':').lowercase().split(Regex("[\\s:]+"))
        var index = 0
        while (index < tokens.size) {
            val flag = tokens[index]
            index += when {
                flag in setOf("-s", "--slot") -> 2
                flag.startsWith("--slot=") || flag in setOf("--disable-verity", "--disable-verification", "-u", "%*", "$*") -> 1
                else -> break
            }
        }
        return tokens.drop(index).joinToString(" ")
    }

    /** Drops `_a`, `_b` and Xiaomi's `_ab` (both slots) so `xbl_ab` is judged like `xbl`. */
    fun stripSlot(p: String) = p.removeSuffix("_ab").removeSuffix("_a").removeSuffix("_b")

    /** The partition a `flash` command writes: skips the `raw` of `flash:raw` and leading flags. */
    internal fun flashTarget(tokens: List<String>): String =
        tokens.drop(1).firstOrNull { it != "raw" && !it.startsWith("-") }.orEmpty()

    private val ADB_DANGER = Regex(
        """(^|[\s;&|`("']|/system/x?bin/)(rm|dd|mkfs(\.\w+)?|mke2fs|make_f2fs|wipe|format|resize2fs|fsck\.\w+|toybox\s+rm|busybox\s+rm|""" +
            """setenforce|su|reboot\s+(edl|emergency|download)|recovery\s+--(wipe|factory)[a-z_]*|pm\s+(clear|uninstall|disable)|""" +
            """sm\s+(partition|format)|vdc\s+\w*(format|wipe)|cmd\s+\w+\s+wipe)(\s|$)|>\s*/dev/(block|mmcblk|sd)"""
    )

    /**
     * `adb ...` typed in the terminal, or any text typed while an ADB device is connected (the "adb " is optional
     * there): shell commands that delete, overwrite or reset need the same confirmation.
     */
    internal fun isDestructiveAdb(raw: String): Boolean {
        var c = raw.trim().lowercase()
        if (c == "adb" || c.startsWith("adb ") || c.startsWith("adb\t")) c = c.substring(3).trim()
        if (c.startsWith("reboot:")) c = "reboot " + c.substring("reboot:".length)
        val withoutSerial = if (c.startsWith("-s ")) c.drop(3).substringAfter(' ', "") else c
        val sub = withoutSerial.substringBefore(' ')
        val rest = withoutSerial.substringAfter(' ', "")
        return when (sub) {
            "shell", "exec-out" -> ADB_DANGER.containsMatchIn(rest)
            "reboot" -> rest.trim() in setOf("edl", "emergency", "download")
            "root", "remount", "disable-verity", "enable-verity", "uninstall", "unroot" -> true
            "sideload", "devices" -> false
            // Anything else runs as a shell command on the phone (`rm -rf x`, `shell:rm x`, `dd ...`).
            else -> ADB_DANGER.containsMatchIn(withoutSerial.removePrefix("shell:"))
        }
    }

    /**
     * True when the command can erase data, change the partition layout, write a critical partition or (un)lock.
     * [adbMode]: an ADB device is connected, so [raw] is judged as `adb <raw>` even without that prefix.
     */
    fun isDestructive(raw: String, adbMode: Boolean = false): Boolean {
        if (adbMode || raw.trim().startsWith("adb ", ignoreCase = true) || raw.trim().equals("adb", ignoreCase = true)) {
            return isDestructiveAdb(raw)
        }
        val c = normalize(raw)
        if (c.isEmpty()) return false
        val t = c.split(' ')
        val head = t[0]
        val arg = t.getOrNull(1).orEmpty()
        return when {
            c == "-w" || c == "--wipe" || c == "wipe" -> true
            head == "erase" || head == "format" -> true
            head == "wipe-super" || head == "update-super" -> true
            head == "delete-logical-partition" || head == "resize-logical-partition" || head == "create-logical-partition" -> true
            head == "snapshot-update" -> true
            head == "flashing" && (arg.startsWith("lock") || arg.startsWith("unlock")) -> true
            head == "oem" && (arg.contains("lock") || arg.contains("edl") || arg == "wipe" || arg == "format" || arg == "erase") -> true
            // `partition:0` (GPT, normalised to "partition 0") rewrites the partition table itself.
            head == "flash" -> flashTarget(t) == "partition" || stripSlot(flashTarget(t)) in CRITICAL_PARTITIONS
            head in setOf("reboot-edl", "reboot-emergency") || (head == "reboot" && arg in setOf("edl", "emergency")) -> true
            else -> false
        }
    }

    fun touchesUserData(raw: String): Boolean {
        val c = normalize(raw); val t = c.split(' ')
        return c == "-w" || c == "--wipe" || c == "wipe" ||
            ((t[0] == "erase" || t[0] == "format" || t[0] == "flash") &&
                stripSlot(if (t[0] == "flash") flashTarget(t) else t.getOrNull(1).orEmpty()) in DATA_TARGETS)
    }
}
