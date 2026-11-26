@file:OptIn(ExperimentalMaterial3Api::class)

package com.arziki.fileshare

import android.Manifest
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val core: Core get() = (application as ArzikiApp).core

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        core.onAppStart()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            ArzikiTheme(core.theme) { MainScreen(core, onScan = { startScan() }) }
        }
    }

    override fun onStart() {
        super.onStart()
        core.setUiVisible(true)
    }

    override fun onStop() {
        super.onStop()
        core.setUiVisible(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun startScan() {
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
            GmsBarcodeScanning.getClient(this, options)
                .startScan()
                .addOnSuccessListener { barcode -> core.onQrScanned(barcode.rawValue ?: "") }
                .addOnFailureListener { e ->
                    core.tab = 0
                    core.message = "Couldn't open the camera scanner (" + (e.message ?: "unknown error") + "). Pick a nearby device or type the address."
                }
        } catch (e: Exception) {
            core.tab = 0
            core.message = "Couldn't open the camera scanner. Pick a nearby device or type the address."
        }
    }

    @Suppress("DEPRECATION")
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.toList() ?: emptyList()
            else -> emptyList()
        }
        if (uris.isNotEmpty()) {
            core.sendUris(uris)
            intent.action = null
        }
    }
}

fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = -1
    while (v >= 1024 && i < units.size - 1) {
        v /= 1024
        i++
    }
    return String.format(Locale.US, "%.1f %s", v, units[i])
}

@Composable
fun MainScreen(vm: Core, onScan: () -> Unit) {
    var showSettings by remember { mutableStateOf(false) }
    val tabs = listOf("Connect" to "🔗", "Receive" to "⬇️", "Send" to "⬆️", "Share" to "📡", "History" to "🕘")

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Arziki Files Share") },
                navigationIcon = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, (label, emoji) ->
                    NavigationBarItem(
                        selected = vm.tab == i,
                        onClick = { vm.tab = i },
                        icon = { Text(emoji) },
                        label = { Text(label, maxLines = 1) }
                    )
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (vm.tab) {
                0 -> ConnectTab(vm, onScan)
                1 -> ReceiveTab(vm)
                2 -> SendTab(vm)
                3 -> ShareTab(vm)
                else -> HistoryTab(vm)
            }
        }
    }

    if (showSettings) SettingsDialog(vm) { showSettings = false }

    val req = vm.pending
    if (req != null) {
        AlertDialog(
            onDismissRequest = { vm.respondApproval(false) },
            title = { Text("Connection request") },
            text = { Text("\"${req.name}\" (${req.ip}) wants to connect and exchange files with this phone. Allow it?") },
            confirmButton = { Button(onClick = { vm.respondApproval(true) }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { vm.respondApproval(false) }) { Text("Deny") } }
        )
    }
}

@Composable
fun ConnectTab(vm: Core, onScan: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Share files", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Connect your device", style = MaterialTheme.typography.titleMedium)

        if (vm.connected) {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Connected", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    Text("${vm.pcName}  (${vm.hostInput})", color = MaterialTheme.colorScheme.onPrimaryContainer)
                    Text(
                        if (vm.online) "● Online" else "● Can't reach it right now, still trying…",
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            Text("Use Receive to download files from it, or Send to upload files to it. This keeps working when you minimize the app.")
            OutlinedButton(onClick = { vm.disconnect() }) { Text("Disconnect") }
        } else {
            Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) { Text("📷  Scan QR code") }
            Text(
                "Open the PC app (or the Share tab on another phone) and scan the QR code it shows.",
                style = MaterialTheme.typography.bodySmall
            )

            HorizontalDivider()
            Text("Nearby devices", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = vm.codeInput,
                onValueChange = { vm.codeInput = it.filter { ch -> ch.isDigit() }.take(6) },
                label = { Text("6-digit code (optional)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "Leave the code empty to approve this phone on the other device instead.",
                style = MaterialTheme.typography.bodySmall
            )
            if (vm.peers.isEmpty()) {
                Text(
                    "Searching… Both devices must be on the same WiFi or hotspot, with the app open.",
                    style = MaterialTheme.typography.bodySmall
                )
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            vm.peers.forEach { p ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, fontWeight = FontWeight.Medium, maxLines = 1)
                            Text(p.ip, style = MaterialTheme.typography.bodySmall)
                        }
                        Button(onClick = { vm.connectPeer(p) }, enabled = !vm.busy) { Text("Connect") }
                    }
                }
            }

            HorizontalDivider()
            Text("Or type the address", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = vm.hostInput,
                onValueChange = { vm.hostInput = it },
                label = { Text("Address (for example 192.168.43.1)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth()
            )
            Button(onClick = { vm.connect() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (vm.busy) "Please wait…" else "Connect")
            }
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (vm.message.isNotEmpty()) {
            Text(vm.message, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
fun NotConnected(vm: Core) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Connect to another device first.", textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        Button(onClick = { vm.tab = 0 }) { Text("Go to Connect") }
    }
}

@Composable
fun ReceiveTab(vm: Core) {
    if (!vm.connected) {
        NotConnected(vm)
        return
    }
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Files on ${vm.pcName}",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
                maxLines = 1
            )
            OutlinedButton(onClick = { vm.refreshFiles() }) { Text("Refresh") }
        }
        if (!vm.online) {
            Text("Can't reach ${vm.pcName} right now. Still trying…", color = MaterialTheme.colorScheme.error)
        }
        if (vm.filesLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (vm.filesMessage.isNotEmpty()) {
            Text(vm.filesMessage, color = MaterialTheme.colorScheme.error)
        }
        if (vm.files.isEmpty() && !vm.filesLoading && vm.filesMessage.isEmpty()) {
            Text("Nothing is shared there yet. Add files on the other device. This list updates by itself.")
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(vm.files, key = { it.id }) { f ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(f.name, fontWeight = FontWeight.Medium, maxLines = 2)
                            Text(formatSize(f.size), style = MaterialTheme.typography.bodySmall)
                        }
                        Button(onClick = { vm.download(f) }) { Text("Download") }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.downloadAll() },
                enabled = vm.files.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) { Text("Download all") }
            OutlinedButton(
                onClick = {
                    try {
                        context.startActivity(
                            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (e: Exception) {
                        // no app to open Downloads
                    }
                },
                modifier = Modifier.weight(1f)
            ) { Text("Open downloads") }
        }
    }
}

@Composable
fun SendTab(vm: Core) {
    if (!vm.connected) {
        NotConnected(vm)
        return
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.sendUris(uris)
    }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Send files to ${vm.pcName}", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Choose files to send") }
        Spacer(Modifier.height(16.dp))
        Text(
            "Tip: you can also use Share in Gallery or Files and pick Arziki Files Share.",
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun ShareTab(vm: Core) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            vm.ips = Net.localIps()
            delay(3000)
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.addShared(uris)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Share from this phone", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        if (!vm.sharing) {
            Text("Turn this on so another phone or a PC can connect to this phone, see the files below and send files to it. It keeps running when you minimize the app.")
            Button(onClick = { vm.startSharing() }, modifier = Modifier.fillMaxWidth()) { Text("Start sharing") }
        } else {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Column(
                    Modifier.padding(16.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Sharing is on", fontWeight = FontWeight.Bold)
                    Text(
                        if (vm.ips.isEmpty()) "Join a WiFi network or turn on your hotspot first."
                        else "Address: " + vm.ips.joinToString(", "),
                        textAlign = TextAlign.Center
                    )
                    Text("Code", style = MaterialTheme.typography.labelMedium)
                    Text(vm.pairingCode, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                    if (vm.ips.isNotEmpty()) {
                        val payload = remember(vm.ips, vm.pairingCode) {
                            JSONObject()
                                .put("app", EXPECTED_APP)
                                .put("ips", JSONArray(vm.ips))
                                .put("port", DEFAULT_PORT)
                                .put("code", vm.pairingCode)
                                .toString()
                        }
                        val bmp = remember(payload) { Qr.bitmap(payload) }
                        Image(bitmap = bmp.asImageBitmap(), contentDescription = "QR code", modifier = Modifier.size(220.dp))
                        Text("Another phone can scan this QR code from the Connect tab.", style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                    }
                    Text(
                        if (vm.lastPeerSeen > 0 && now - vm.lastPeerSeen < 15_000) "Connected device: ${vm.lastPeerName}" else "No device connected"
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.newPairingCode() }) { Text("New code") }
                        Button(onClick = { vm.stopSharing() }) { Text("Stop sharing") }
                    }
                }
            }
        }
        if (vm.sharingMessage.isNotEmpty()) {
            Text(vm.sharingMessage, color = MaterialTheme.colorScheme.error)
        }

        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Files you share", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Add files") }
        }
        if (vm.sharedFiles.isEmpty()) Text("No files yet. Tap Add files.")
        vm.sharedFiles.forEach { f ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, fontWeight = FontWeight.Medium, maxLines = 2)
                        Text(formatSize(f.size), style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { vm.removeShared(f.id) }) { Text("Remove") }
                }
            }
        }

        if (vm.pairedDevices.isNotEmpty()) {
            HorizontalDivider()
            Text("Paired devices", style = MaterialTheme.typography.titleMedium)
            vm.pairedDevices.forEach { d ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(d.second, modifier = Modifier.weight(1f), maxLines = 1)
                    TextButton(onClick = { vm.forgetDevice(d.first) }) { Text("Forget") }
                }
            }
        }
    }
}

@Composable
fun HistoryTab(vm: Core) {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Transfers", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.clearHistory() }) { Text("Clear") }
        }
        if (vm.transfers.isEmpty()) Text("No transfers yet.")
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(vm.transfers) { t ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text((if (t.sending) "⬆️ " else "⬇️ ") + t.name, fontWeight = FontWeight.Medium, maxLines = 2)
                        when (t.status) {
                            "active" -> {
                                val p = if (t.total > 0) (t.done.toFloat() / t.total.toFloat()).coerceIn(0f, 1f) else 0f
                                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                                Text(
                                    "${formatSize(t.done)} of ${if (t.total > 0) formatSize(t.total) else "?"}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            "done" -> Text("✅ " + t.message, style = MaterialTheme.typography.bodySmall)
                            else -> Text(
                                "❌ " + t.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsDialog(vm: Core, onClose: () -> Unit) {
    var name by remember { mutableStateOf(vm.deviceName) }
    var aboutOpen by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Settings") },
        confirmButton = {
            TextButton(onClick = {
                vm.saveDeviceName(name)
                onClose()
            }) { Text("Done") }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Appearance", fontWeight = FontWeight.Bold)
                listOf("System", "Light", "Dark").forEach { mode ->
                    Row(
                        Modifier.fillMaxWidth().clickable { vm.setThemeMode(mode) },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = vm.theme == mode, onClick = null)
                        Text(mode, modifier = Modifier.padding(start = 10.dp))
                    }
                }
                HorizontalDivider()
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("This phone's name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Other devices see this name when you connect or share.", style = MaterialTheme.typography.bodySmall)
                if (vm.connected) {
                    OutlinedButton(onClick = {
                        vm.disconnect()
                        onClose()
                    }) { Text("Forget this device") }
                }
                HorizontalDivider()
                Text(
                    if (aboutOpen) "About  ▴" else "About  ▾",
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth().clickable { aboutOpen = !aboutOpen }.padding(vertical = 6.dp)
                )
                if (aboutOpen) {
                    Text("Arziki Files Share")
                    Text("Developer: Muhammad Umar Gumel")
                    Text("Version $APP_VERSION")
                }
            }
        }
    )
}
