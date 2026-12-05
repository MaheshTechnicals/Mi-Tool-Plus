package com.maheshtechnicals.mitoolplus

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.maheshtechnicals.mitoolplus.ui.navigation.MiToolApp
import com.maheshtechnicals.mitoolplus.ui.theme.MiToolTheme
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import com.maheshtechnicals.mitoolplus.viewmodel.MiToolViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: MiToolViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        UsbHub.attachActivity(this)
        setContent {
            val themeMode by viewModel.themeMode.collectAsState()
            val usbBusy by UsbHub.isBusy.collectAsState()
            DisposableEffect(usbBusy) {
                if (usbBusy) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                onDispose {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            MiToolTheme(themeMode = themeMode) {
                MiToolApp(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        UsbHub.attachActivity(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val device = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
        }
        if (device != null) {
            UsbHub.handleUsbAttached(device)
        } else {
            viewModel.scanUsbDevices()
        }
    }
}
