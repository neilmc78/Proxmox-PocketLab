package dev.pocketlab

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pocketlab.ui.PocketlabRoot
import dev.pocketlab.ui.theme.PocketlabTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Root shells, container logs, inventory and secret fields: kept out of the recents thumbnail,
        // screenshots and screen recordings until "Allow screenshots" is turned on in Settings. Blocked
        // from the first frame, before the settings are read. The "Pocketlab Dev" test build always allows them.
        val devBuild = isDevBuild(packageName)
        if (!devBuild) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            val cfg by PocketlabApp.lab.store.config.collectAsStateWithLifecycle()
            SideEffect {
                if (devBuild || cfg.allowScreenshots) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            PocketlabTheme(cfg.appearance) { PocketlabRoot() }
        }
    }
}

/** The "Pocketlab Dev" test build (dev.pocketlab.dev) always allows screenshots. */
fun isDevBuild(packageName: String) = packageName.endsWith(".dev")
