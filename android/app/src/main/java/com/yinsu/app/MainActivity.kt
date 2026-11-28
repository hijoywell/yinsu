package com.yinsu.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yinsu.app.data.local.AppSettings
import com.yinsu.app.data.local.SettingsStore
import com.yinsu.app.data.local.ThemeMode
import com.yinsu.app.ui.YinsuRoot
import com.yinsu.app.ui.theme.BrandBlue
import com.yinsu.app.ui.theme.YinsuTheme
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: SettingsViewModel = hiltViewModel()
            val settings by vm.settings.collectAsStateWithLifecycle()
            val seed = parseHex(settings.themeColor)

            YinsuTheme(
                themeMode = settings.themeMode,
                seedColor = seed,
                vibrance = settings.vibrance,
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    YinsuRoot()
                }
            }
        }
    }
}

private fun parseHex(hex: String): androidx.compose.ui.graphics.Color = runCatching {
    val clean = hex.removePrefix("#")
    val v = clean.toLong(16)
    val r = ((v shr 16) and 0xFF).toInt()
    val g = ((v shr 8) and 0xFF).toInt()
    val b = (v and 0xFF).toInt()
    androidx.compose.ui.graphics.Color(red = r, green = g, blue = b, alpha = 255)
}.getOrElse { BrandBlue }

@HiltViewModel
class SettingsViewModel @Inject constructor(
    store: SettingsStore,
) : ViewModel() {
    val settings: StateFlow<AppSettings> = store.settings
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = AppSettings(),
        )
}
