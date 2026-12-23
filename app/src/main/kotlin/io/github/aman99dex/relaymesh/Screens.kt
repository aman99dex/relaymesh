package io.github.aman99dex.relaymesh

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.aman99dex.relaymesh.core.ContactCard
import io.github.aman99dex.relaymesh.core.Messenger
import io.github.aman99dex.relaymesh.core.Status
import io.github.aman99dex.relaymesh.core.fingerprint
import io.github.aman99dex.relaymesh.core.fromB64
import kotlinx.coroutines.launch

@Composable
fun Home(app: RelayMeshApp, name: String, contacts: List<Contact>, onOpen: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val neighbours by app.neighbours.collectAsState()
    val latest by app.db.messages().latest().collectAsState(initial = emptyList())
    var myCard by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(name) { myCard = app.myCard() }
    var notice by remember { mutableStateOf<String?>(null) }
    var showCode by rememberSaveable { mutableStateOf(false) }
    var pasted by rememberSaveable { mutableStateOf<String?>(null) }
    var peer by rememberSaveable { mutableStateOf<String?>(null) }

    fun add(text: String) {
        val card = ContactCard.decode(text.trim())
        when {
            card == null -> notice = "That isn't a valid RelayMesh contact code."
            card.publicKey.contentEquals(app.identity.publicKey) -> notice = "That's your own code."
            else -> scope.launch {
                notice = runCatching { app.addContact(card) }.fold(
                    { "Added ${card.name}. They need to add you too. Compare fingerprints in person." },
                    { "Couldn't add ${card.name}. Ask them for a new code." },
                )
            }
        }
    }

    val scan = rememberLauncherForActivityResult(ScanContract()) { it.contents?.let(::add) }

    LazyColumn(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(name, Modifier.padding(top = 16.dp), style = MaterialTheme.typography.headlineSmall)
            Text(
                // Links, not devices: one phone reached over both Wi-Fi and Bluetooth has two.
                when (neighbours) { 0 -> "No devices in range"; 1 -> "Connected, 1 link"; else -> "Connected, $neighbours links" },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    scan.launch(ScanOptions().setPrompt("Scan a RelayMesh contact code").setBeepEnabled(false).setOrientationLocked(false))
                }) { Text("Scan code") }
                OutlinedButton(onClick = { showCode = !showCode }) { Text(if (showCode) "Hide my code" else "My code") }
                TextButton(onClick = { pasted = if (pasted == null) "" else null }) { Text("Paste") }
            }
        }
        pasted?.let { text ->
            item {
                OutlinedTextField(text, { pasted = it }, Modifier.fillMaxWidth(), label = { Text("Contact code") }, singleLine = true)
                TextButton(onClick = { add(text); pasted = null }, enabled = text.isNotBlank()) { Text("Add contact") }
            }
        }
        notice?.let { item { Text(it, color = MaterialTheme.colorScheme.primary) } }
        if (showCode) item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                myCard?.let { card ->
                    Image(remember(card) { qrBitmap(card).asImageBitmap() }, "Your contact code", Modifier.size(280.dp))
                    Fingerprint(app.identity.publicKey)
                    TextButton(onClick = {
                        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("RelayMesh contact code", card))
                        notice = "Copied your contact code."
                    }) { Text("Copy as text") }
                }
            }
        }
        item {
            HorizontalDivider()
            if (contacts.isEmpty()) Text("No contacts yet. Scan each other's code to start.", Modifier.padding(vertical = 16.dp))
        }
        items(contacts, key = { it.publicKey }) { c ->
            Column(Modifier.fillMaxWidth().clickable { onOpen(c.publicKey) }.padding(vertical = 12.dp)) {
                Text(c.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    latest.firstOrNull { it.contact == c.publicKey }?.let { (if (it.status != null) "You: " else "") + it.text } ?: "No messages yet",
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            TextButton(onClick = { peer = if (peer == null) app.lanPeer else null }) { Text("Connect to an address") }
            peer?.let { text ->
                OutlinedTextField(text, { peer = it.trim() }, Modifier.fillMaxWidth(), label = { Text("host:port on this network") }, singleLine = true)
                TextButton(
                    onClick = { app.lanPeer = text; MeshService.start(app); peer = null },
                    enabled = text.isEmpty() || MeshService.parsePeer(text) != null,
                ) { Text(if (text.isEmpty()) "Stop connecting" else "Connect") }
            }
        }
    }
}

@Composable
fun Chat(app: RelayMeshApp, contact: Contact, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val messages by remember(contact.publicKey) { app.db.messages().with(contact.publicKey) }.collectAsState(initial = emptyList())
    var draft by rememberSaveable(contact.publicKey) { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Back") }
            Column {
                Text(contact.name, style = MaterialTheme.typography.titleMedium)
                Fingerprint(contact.publicKey.fromB64())
            }
        }
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp), reverseLayout = true, verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom)) {
            items(messages, key = { it.id }) { Bubble(it) }
        }
        error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 4)
            val fits = draft.toByteArray().size <= Messenger.MAX_TEXT
            Button(enabled = draft.isNotBlank() && fits, onClick = {
                val text = draft.trim()
                draft = ""
                scope.launch {
                    error = runCatching { app.send(contact.publicKey, text) }.exceptionOrNull()?.let {
                        draft = text
                        // The only expected failure: a contact saved by version 0.1, whose code had no Signal key.
                        "Couldn't send. Scan ${contact.name}'s code again."
                    }
                }
            }) { Text(if (fits) "Send" else "Too long") }
        }
    }
}

@Composable
private fun Bubble(m: Message) {
    val mine = m.status != null
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        ) { Text(m.text, Modifier.widthIn(max = 280.dp).padding(horizontal = 12.dp, vertical = 8.dp)) }
        val state = when (m.status) {
            null -> null
            Status.QUEUED -> "Waiting for their keys"
            Status.SENT -> "On its way"
            Status.DELIVERED -> "Delivered"
            Status.FAILED -> "Not delivered"
        }
        val time = DateUtils.formatDateTime(LocalContext.current, m.sentAt, DateUtils.FORMAT_SHOW_TIME)
        Text(listOfNotNull(time, state).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Fingerprint(publicKey: ByteArray) =
    Text(fingerprint(publicKey), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)

@Composable
fun NameSetup(onDone: (String) -> Unit) {
    var input by remember { mutableStateOf("") }
    val trimmed = input.trim()
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Welcome to RelayMesh", style = MaterialTheme.typography.headlineSmall)
        Text("This phone creates your identity as a key pair. You don't need a phone number or an account. Choose the name your contacts will see.")
        OutlinedTextField(input, { if (it.length <= ContactCard.MAX_NAME) input = it }, label = { Text("Display name") }, singleLine = true)
        Button(onClick = { onDone(trimmed) }, enabled = trimmed.isNotEmpty()) { Text("Continue") }
    }
}

private fun qrBitmap(text: String, size: Int = 640): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    val px = IntArray(size * size) { if (m[it % size, it / size]) Color.BLACK else Color.WHITE }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}
