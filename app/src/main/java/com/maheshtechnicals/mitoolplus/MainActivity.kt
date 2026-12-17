package com.maheshtechnicals.mitoolplus

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.maheshtechnicals.mitoolplus.ui.navigation.MiToolApp
import com.maheshtechnicals.mitoolplus.ui.screens.AndroidFlashingSplashScreen
import com.maheshtechnicals.mitoolplus.ui.theme.MiToolTheme
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import com.maheshtechnicals.mitoolplus.viewmodel.MiToolViewModel
import com.maheshtechnicals.mitoolplus.core.AppLocaleManager
import androidx.compose.runtime.LaunchedEffect
import android.content.Context

class MainActivity : ComponentActivity() {

    private val viewModel: MiToolViewModel by viewModels()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocaleManager.attachBaseContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        UsbHub.attachActivity(this)
        setContent {
            val themeMode by viewModel.themeMode.collectAsState()
            val appLanguage by viewModel.appLanguage.collectAsState()
            LaunchedEffect(appLanguage) {
                if (AppLocaleManager.shouldRecreate(applicationContext, appLanguage)) {
                    recreate()
                }
            }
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
                var showSplash by rememberSaveable { mutableStateOf(true) }
                Box(modifier = Modifier.fillMaxSize()) {
                    MiToolApp(viewModel = viewModel)
                    AnimatedVisibility(
                        visible = showSplash,
                        exit = fadeOut(animationSpec = tween(420)) +
                            scaleOut(targetScale = 1.05f, animationSpec = tween(420))
                    ) {
                        AndroidFlashingSplashScreen(
                            onFinished = { showSplash = false }
                        )
                    }
                }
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
