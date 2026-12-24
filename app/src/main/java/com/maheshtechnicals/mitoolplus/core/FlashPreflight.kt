package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.universal.fastboot.ReconnectIdentityMatcher

/**
 * Pre-flash identity checks (audit F06). Unknown is never treated as "matches": a package that names its target
 * phone can only be flashed when the live phone's codename is known and equal, a package that declares an
 * anti-rollback version needs the phone's, and a relock needs a comparable pair.
 */
object FlashPreflight {
    /** @param romCodename one codename, or several as "a|b" when the ROM accepts any of them. */
    fun codenameMatches(romCodename: String, deviceCodename: String): Boolean =
        romCodename.split('|').any { it.trim().equals(deviceCodename, ignoreCase = true) }

    /**
     * The anti-rollback value to compare, from the phone's `getvar:anti` answer. Like Xiaomi's own script, a phone
     * that answers without a counter counts as 0; no answer at all stays unknown (""), and so does a missing
     * counter before a relock.
     */
    fun deviceArbFrom(answered: Boolean, value: String, relocks: Boolean): String {
        val clean = value.trim()
        return when {
            !answered -> ""
            clean.toIntOrNull() != null -> clean
            clean.isEmpty() && !relocks -> "0"
            else -> ""
        }
    }

    /** True when the phone answering now is the one that was checked: by serial, or by codename without a real one. */
    fun isSameTarget(serial: String, product: String, nowSerial: String, nowProduct: String): Boolean =
        if (!ReconnectIdentityMatcher.isPlaceholderSerial(serial)) serial.equals(nowSerial, ignoreCase = true)
        else product.isNotBlank() && product.equals(nowProduct, ignoreCase = true)

    /**
     * @param fastbootd true when a full ROM is about to be flashed to a phone that is in FastbootD.
     * @return a blocking reason, or null when every required check passed.
     */
    fun blockReason(
        romCodename: String, romArb: String, deviceCodename: String, deviceArb: String, relocks: Boolean,
        fastbootd: Boolean = false
    ): String? {
        if (fastbootd)
            return "The phone is in FastbootD, where its anti-rollback version cannot be checked. Reboot it to bootloader (Fastboot) mode and start again."
        val deviceKnown = deviceCodename.isNotBlank() && deviceCodename != "—"
        if (romCodename.isNotBlank()) {
            val wanted = romCodename.replace("|", "' or '")
            if (!deviceKnown) return "Could not read the phone's codename, so the ROM for '$wanted' cannot be matched. Reconnect in Fastboot and try again."
            if (!codenameMatches(romCodename, deviceCodename))
                return "Codename mismatch aborted safely: phone is '$deviceCodename' but ROM targets '$wanted'."
        }
        val d = deviceArb.trim().toIntOrNull()
        val r = romArb.trim().toIntOrNull()
        if (d != null && r != null && d > r)
            return "Anti-Rollback aborted: device ARB ($d) > ROM ARB ($r). Flashing older firmware may hard-brick."
        if (relocks && (d == null || r == null))
            return "Relock blocked: the anti-rollback version of the phone or ROM is unknown, so a safe relock cannot be confirmed."
        if (r != null && d == null)
            return "This ROM declares anti-rollback version $r, but the phone's could not be read. Reboot to bootloader (Fastboot), reconnect and try again."
        return null
    }
}
