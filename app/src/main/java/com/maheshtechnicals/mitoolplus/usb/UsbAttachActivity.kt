package com.maheshtechnicals.mitoolplus.usb

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.core.content.IntentCompat

/**
 * Receives "USB device attached" without showing anything. With that filter on MainActivity, plugging a phone in while a
 * file picker (or anything else) was above it started a second copy of the app, with empty screens.
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && device != null) {
            UsbHub.start(applicationContext)
            UsbHub.handleUsbAttached(device)
        }
        // Bring the app forward the way the launcher does: an existing task comes back as it is, picker and all.
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        }
        finish()
    }
}
