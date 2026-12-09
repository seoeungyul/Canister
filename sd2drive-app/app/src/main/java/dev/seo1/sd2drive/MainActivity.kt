package dev.seo1.sd2drive

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import dev.seo1.sd2drive.ui.AppRoot
import dev.seo1.sd2drive.ui.theme.Sd2DriveTheme

class MainActivity : ComponentActivity() {
    /** sd2drive://pair?... 로 열렸을 때 (다른 QR 앱으로 찍은 경우) */
    private val pendingPair = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handle(intent)
        setContent {
            Sd2DriveTheme {
                AppRoot(
                    pendingPair = pendingPair.value,
                    onPendingConsumed = { pendingPair.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "sd2drive") pendingPair.value = data.toString()
    }
}
