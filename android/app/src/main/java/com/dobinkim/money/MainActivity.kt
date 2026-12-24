package com.dobinkim.money

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (intent?.getBooleanExtra("demo", false) == true) vm.showDemo()
        setContent { MoneyTheme { Root(vm) } }

        // Refresh every 30 s while on screen; the Mac mini uploads price moves every 30 s.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    vm.refresh()
                    delay(30_000)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)  // back from the sign-in page; the sign-in coroutine finishes on its own
        setIntent(intent)
    }
}

object Palette {
    val green = Color(0xFF166534)
    val greenDark = Color(0xFF064E3B)
    val mint = Color(0xFF6EE7B7)
}

@Composable
fun MoneyTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) darkColorScheme(
        primary = Palette.mint, onPrimary = Color(0xFF052E22),
        background = Color(0xFF0D1410), onBackground = Color(0xFFE8F1EB),
        surface = Color(0xFF0D1410), onSurface = Color(0xFFE8F1EB),
        surfaceContainer = Color(0xFF151E18), surfaceContainerHigh = Color(0xFF1B261F),
        surfaceContainerLow = Color(0xFF121A15),
        onSurfaceVariant = Color(0xFF94A69B), outlineVariant = Color(0xFF24302A),
        secondaryContainer = Color(0xFF1E3A2B), onSecondaryContainer = Color(0xFFCFEBDB),
    ) else lightColorScheme(
        primary = Palette.green, onPrimary = Color.White,
        background = Color(0xFFF4F8F5), onBackground = Color(0xFF0F1F16),
        surface = Color(0xFFF4F8F5), onSurface = Color(0xFF0F1F16),
        surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFEFF4F1),
        surfaceContainerLow = Color(0xFFF9FBFA),
        onSurfaceVariant = Color(0xFF5B6B61), outlineVariant = Color(0xFFE3EBE6),
        secondaryContainer = Color(0xFFDCF1E4), onSecondaryContainer = Color(0xFF0F3D24),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}
