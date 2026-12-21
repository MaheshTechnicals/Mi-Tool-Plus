package com.maheshtechnicals.mitoolplus.universal.fastboot

/** Decides what to do with a USB device that appears while another phone is already connected (audit A2). */
internal object UsbAttachPolicy {
    /**
     * A newly attached device must never replace a live session: the old one may be mid-flash, and every later reboot,
     * erase or set_active would be sent to the wrong phone. During a deliberate reconnect wait (reboot to another mode)
     * the manager's own candidate logic runs instead, so the second-device rule does not apply there.
     */
    fun shouldIgnoreSecondDevice(activeSessionLive: Boolean, reconnecting: Boolean, reconnectWaitActive: Boolean): Boolean =
        activeSessionLive && !reconnecting && !reconnectWaitActive
}
