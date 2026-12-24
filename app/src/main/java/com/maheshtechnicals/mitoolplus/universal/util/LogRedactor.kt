package com.maheshtechnicals.mitoolplus.universal.util

/**
 * Masks identifiers in log text before it leaves the app (share sheet, clipboard): device serial numbers, IMEI-like
 * numbers and MAC addresses. Only the last four characters of a serial stay, enough to tell two phones apart.
 */
object LogRedactor {
    private val SERIAL = Regex(
        """(?i)\b(serial(?:[\s_-]*(?:number\b|no\b\.?))?|ro\.(?:boot\.)?serialno|iserial)([\]\[:=\s]+)([A-Za-z0-9]{6,})"""
    )
    /** A `devices` listing names the phone by serial alone: `<serial>\tdevice` (the tab may have become a space). */
    private val DEVICE_LIST = Regex(
        """^((?:\[[^\]]*\]\s*)*)((?=[A-Za-z]*\d)[A-Za-z0-9]{6,})(\s+(?:device|fastboot|fastbootd|sideload|recovery))\s*$"""
    )
    private val IMEI = Regex("""\b\d{15}\b""")
    private val MAC = Regex("""\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""")
    private val TOKEN = Regex("""(?i)\b(token|authorization|password|passwd|cookie|sid)\b(\s*[:=]\s*)\S+""")

    fun redact(line: String): String {
        if (line.length < 6) return line
        var out = SERIAL.replace(line) { m ->
            val (label, separator, value) = m.destructured
            // "the serial number failed" is prose: without ':' or '=' only a value with a digit is taken for a serial.
            if (value.none(Char::isDigit) && separator.none { it == ':' || it == '=' }) m.value
            else label + separator + mask(value)
        }
        out = DEVICE_LIST.replace(out) { m -> m.groupValues[1] + mask(m.groupValues[2]) + m.groupValues[3] }
        out = IMEI.replace(out) { mask(it.value) }
        out = MAC.replace(out, "xx:xx:xx:xx:xx:xx")
        out = TOKEN.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + "[hidden]" }
        return out
    }

    fun redactAll(lines: List<String>): List<String> = lines.map(::redact)

    private fun mask(value: String): String = if (value.length <= 4) "****" else "****" + value.takeLast(4)
}
