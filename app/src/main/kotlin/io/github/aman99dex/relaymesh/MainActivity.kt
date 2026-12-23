package io.github.aman99dex.relaymesh

import android.Manifest
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // No screenshots, and no preview in the recent-apps screen. Debug builds can opt out to take the README's pictures:
        // adb shell am start -n io.github.aman99dex.relaymesh/.MainActivity --ez allow_screenshots true
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!(debuggable && intent.getBooleanExtra("allow_screenshots", false))) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface { Screens(application as RelayMeshApp) }
            }
        }
    }
}

@Composable
private fun Screens(app: RelayMeshApp) {
    var name by remember { mutableStateOf(app.displayName) }
    if (name.isBlank()) {
        NameSetup { app.displayName = it; name = it }
        return
    }

    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        MeshService.start(app) // whatever was granted; the LAN transport needs none of them
    }
    LaunchedEffect(Unit) {
        askPermissions.launch(BleTransport.permissions() + if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray())
    }

    val contacts by app.db.contacts().all().collectAsState(initial = emptyList())
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val contact = contacts.firstOrNull { it.publicKey == open }
    LaunchedEffect(contact) { app.visibleContact = contact?.publicKey }
    if (contact == null) {
        Home(app, name, contacts) { open = it }
    } else {
        BackHandler { open = null }
        Chat(app, contact) { open = null }
    }
}
