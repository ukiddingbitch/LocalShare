package dev.localshare

import android.Manifest
import android.content.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.localshare.core.ShareItem
import dev.localshare.core.NetworkPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val app get() = application as LocalShareApp
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        if (savedInstanceState == null) acceptShare(intent)
        setContent { LocalShareTheme { SharingScreen(app) } }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); acceptShare(intent) }
    @Suppress("DEPRECATION") private fun acceptShare(intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }?.let { text -> app.report { app.store.addText(text, "Phone") } }
        val uris = if (intent.action == Intent.ACTION_SEND_MULTIPLE) intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        (uris + (0 until (intent.clipData?.itemCount ?: 0)).mapNotNull { intent.clipData?.getItemAt(it)?.uri })
            .distinct().take(100).forEach { app.import(it) }
        intent.action = Intent.ACTION_MAIN
    }
}

@Composable private fun LocalShareTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = if (dark) darkColorScheme(
        primary = Color(0xFFA3D4B7), onPrimary = Color(0xFF102B1C), surface = Color(0xFF18231C),
        background = Color(0xFF101813), surfaceContainerHighest = Color(0xFF24392A),
        surfaceContainerHigh = Color(0xFF203226), surfaceContainer = Color(0xFF1C2A21),
        surfaceContainerLow = Color(0xFF18231C), onSurface = Color(0xFFD8E6D9), onSurfaceVariant = Color(0xFFB4C4B5))
        else lightColorScheme(
            primary = Color(0xFF386A53), surface = Color.White, background = Color(0xFFF2F5EF),
            surfaceContainerHighest = Color(0xFFE7EDE3), surfaceContainerHigh = Color(0xFFEDF2E9),
            surfaceContainer = Color(0xFFF2F5EF), surfaceContainerLow = Color(0xFFF9FBF7),
            onSurface = Color(0xFF243B30), onSurfaceVariant = Color(0xFF627465)), content = content)
}

@Composable private fun SharingScreen(app: LocalShareApp) {
    val context = LocalContext.current
    val running by app.running.collectAsStateWithLifecycle()
    val requested by app.servingRequested.collectAsStateWithLifecycle()
    val addresses by app.addresses.collectAsStateWithLifecycle()
    val activeAddress by app.activeAddress.collectAsStateWithLifecycle()
    val storage by app.store.storage.collectAsStateWithLifecycle()
    val clients by app.clients.collectAsStateWithLifecycle()
    val error by app.error.collectAsStateWithLifecycle()
    val items by app.store.items.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { app.store.recoveryNotice?.let { app.error.value = it } }
    val transfers by app.store.transfers.collectAsStateWithLifecycle()
    var text by rememberSaveableState()
    var codeVersion by remember { mutableIntStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    var saveItem by remember { mutableStateOf<ShareItem?>(null) }
    var operationNotice by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(operationNotice) {
        operationNotice?.let { snackbar.showSnackbar(it); operationNotice = null }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { it.take(100).forEach(app::import) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val item = saveItem
        if (uri != null && item != null) app.report {
            context.contentResolver.openOutputStream(uri)?.use { output -> app.store.openItem(item).use { it.copyTo(output, 65536) } }
                ?: error("Cannot save this file.")
        }
    }
    val start = { ContextCompat.startForegroundService(context, Intent(context, SharingService::class.java)); Unit }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { start() }
    fun copy(value: String) { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("LocalShare", value)); operationNotice = "Copied" }
    val url = activeAddress?.let { NetworkPolicy.url(it,app.port) }
    Scaffold(containerColor = MaterialTheme.colorScheme.background, snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 24.dp, vertical = 16.dp)) {
            Text("↔  LocalShare", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item {
                Card(shape = RoundedCornerShape(24.dp)) { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (running) "●  Ready to share" else if(requested) "○  Waiting for network" else "○  Server is stopped", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                        Text(if (running) "LOCAL NETWORK" else "OFFLINE", style = MaterialTheme.typography.labelSmall)
                    }
                    Button(onClick = {
                        if (requested) context.stopService(Intent(context, SharingService::class.java))
                        else {
                            val wanted = mutableListOf<String>()
                            if (Build.VERSION.SDK_INT >= 33) { wanted += Manifest.permission.POST_NOTIFICATIONS; wanted += Manifest.permission.NEARBY_WIFI_DEVICES }
                            if (Build.VERSION.SDK_INT >= 37) wanted += "android.permission.ACCESS_LOCAL_NETWORK"
                            if (wanted.isEmpty()) start() else permissions.launch(wanted.toTypedArray())
                        }
                    }, modifier = Modifier.fillMaxWidth()) { Text(if (requested) "Stop server" else "Start server") }
                    if (running && url == null) Text("Connect to Wi-Fi or enable your phone's hotspot. Your address will appear here.")
                    if (running && url != null) {
                        Text(url, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text("Open this address on a computer on the same network.", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { copy(url) }) { Text("Copy address") }
                            OutlinedButton(onClick = { app.pairing.renew(); codeVersion++ }) { Text("New code") }
                        }
                        key(codeVersion, running, url) {
                            PairingCard("$url/#${app.pairing.token}", app.pairing.pin, app.pairing.expires)
                        }
                        Text("Pairing controls access. HTTP does not encrypt transfers. Use a trusted network.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } }
            }
            if (clients.isNotEmpty()) item {
                Card { Column(Modifier.padding(16.dp)) {
                    Text("Paired devices · ${clients.size}", style = MaterialTheme.typography.titleMedium)
                    clients.forEach { c -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(c.name); Text(c.address, style = MaterialTheme.typography.bodySmall) }
                        TextButton(onClick = { app.revoke(c.id) }) { Text("Disconnect") }
                    } }
                } }
            }
            item { Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Add to shared space", style = MaterialTheme.typography.titleMedium)
                Text("${size(storage.availableBytes)} available", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(text, { text = it }, modifier = Modifier.fillMaxWidth(), placeholder = { Text("A note, a link, anything…") }, minLines = 3, maxLines = 8)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = text.isNotBlank(), onClick = { val value = text; app.report { app.store.addText(value, "Phone") }; text = "" }) { Text("Share text") }
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Add files") }
                }
                TextButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java).primaryClip
                    val entry = clipboard?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                    if (entry?.uri != null) app.import(entry.uri) else text = entry?.coerceToText(context)?.toString().orEmpty()
                }) { Text("Paste from clipboard") }
            } } }
            items(transfers.filter { it.state == "transferring" }, key = { "transfer-${it.id}" }) { t ->
                Card { Column(Modifier.padding(16.dp)) {
                    Text(t.name, maxLines = 1)
                    if (t.total > 0) LinearProgressIndicator(progress = { (t.done.toFloat() / t.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${size(t.done)} / ${if (t.total < 0) "unknown" else size(t.total)}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { app.store.cancel(t.id) }) { Text("Cancel") }
                    }
                    val rate = t.done * 1000 / (System.currentTimeMillis() - t.started).coerceAtLeast(1)
                    Text("${size(rate)}/s · ${t.direction}${if(rate>0 && t.total>t.done) " · ${(t.total-t.done)/rate}s left" else ""}", style = MaterialTheme.typography.bodySmall)
                } }
            }
            if (items.isNotEmpty()) item { Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Shared history", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (items.isNotEmpty()) TextButton(onClick = { confirmClear = true }) { Text("Clear all") }
            } }
            items(items, key = { it.id }) { item ->
                ItemCard(item, app, onCopy = { copy(it) }, onSave = { saveItem = item; save.launch(item.name) }, onOpen = {
                    runCatching {
                        val uri = if(item.reference != null) Uri.parse(item.reference) else FileProvider.getUriForFile(context, "${context.packageName}.files", app.store.file(item), item.name)
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, item.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Open file"))
                    }.onFailure { operationNotice = "No app can open this file. Use Save instead." }
                })
            }
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false }, title = { Text("Clear shared history?") }, text = { Text("Remove shared items and app copies? Original referenced files remain on your device.") },
        confirmButton = { TextButton(onClick = { app.report { app.store.clear() }; confirmClear = false }) { Text("Clear all") } }, dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } })
    if (error != null) AlertDialog(onDismissRequest = { app.error.value = null }, text = { Text(error.orEmpty()) }, confirmButton = { TextButton(onClick = { app.error.value = null }) { Text("OK") } })
}

@Composable private fun rememberSaveableState() = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

@Composable private fun PairingCard(url: String, pin: String, expires: Long) {
    val qr by produceState<Bitmap?>(null, url) { value = withContext(Dispatchers.Default) {
        val bits = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 300, 300)
        Bitmap.createBitmap(300, 300, Bitmap.Config.RGB_565).apply {
            for (y in 0 until 300) for (x in 0 until 300) setPixel(x, y, if (bits[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    } }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expires) { while (now < expires) { kotlinx.coroutines.delay(1000); now = System.currentTimeMillis() } }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (now < expires) qr?.let { Image(it.asImageBitmap(), "Scan to pair with LocalShare", Modifier.size(160.dp)) }
        Text(if (now >= expires) "Code expired · tap New code" else "Pairing code  $pin", style = MaterialTheme.typography.titleLarge)
        if (now < expires) Text("Expires in ${(expires - now) / 60000}:${"%02d".format(((expires - now) / 1000) % 60)}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun ItemCard(item: ShareItem, app: LocalShareApp, onCopy: (String) -> Unit, onSave: () -> Unit, onOpen: () -> Unit) {
    val preview by produceState<Bitmap?>(null, item.id) {
        if (item.mime.startsWith("image/") && item.text == null && item.size<=32L*1024*1024) value = withContext(Dispatchers.IO) { runCatching {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            app.store.openItem(item).use { BitmapFactory.decodeStream(it, null, options) }
            var sample = 1
            while (maxOf(options.outWidth, options.outHeight) / sample > 1024) sample *= 2
            options.inJustDecodeBounds = false; options.inSampleSize = sample
            app.store.openItem(item).use { BitmapFactory.decodeStream(it, null, options) }
        }.getOrNull() }
    }
    Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (item.text != null) "Text" else item.name, style = MaterialTheme.typography.titleMedium, maxLines = 2)
        Text("${item.source} · ${size(item.size)} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Locale.ENGLISH).format(Date(item.created))}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (item.text != null) androidx.compose.foundation.text.selection.SelectionContainer { Text(item.text.orEmpty(), maxLines = 12) }
        preview?.let { Image(it.asImageBitmap(), item.name, Modifier.fillMaxWidth().heightIn(max = 300.dp), contentScale = ContentScale.Fit) }
        Row {
            if (item.text != null) TextButton(onClick = { app.report { val value=app.store.readText(item); withContext(Dispatchers.Main) { onCopy(value) } } }) { Text("Copy text") }
            else { TextButton(onClick = onOpen) { Text("Open") }; TextButton(onClick = onSave) { Text("Save") } }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { app.report { app.store.delete(item.id) } }) { Text("Delete") }
        }
    } }
}

private fun size(bytes: Long): String = when { bytes < 1024 -> "$bytes B"; bytes < 1048576 -> "%.1f KB".format(Locale.ENGLISH, bytes / 1024.0); bytes < 1073741824 -> "%.1f MB".format(Locale.ENGLISH, bytes / 1048576.0); else -> "%.1f GB".format(Locale.ENGLISH, bytes / 1073741824.0) }
