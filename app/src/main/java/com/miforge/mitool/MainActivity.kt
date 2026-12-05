package com.miforge.mitool

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.miforge.mitool.ui.navigation.MiToolApp
import com.miforge.mitool.ui.theme.MiToolTheme
import com.miforge.mitool.viewmodel.MiToolViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: MiToolViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val themeMode by viewModel.themeMode.collectAsState()
            MiToolTheme(themeMode = themeMode) {
                MiToolApp(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        viewModel.scanUsbDevices()
    }
}
