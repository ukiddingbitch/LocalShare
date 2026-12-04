package dev.localshare

import android.app.Application
import android.content.Intent
import java.io.InputStream
import java.io.EOFException
import java.io.IOException
import android.net.Uri
import android.provider.OpenableColumns
import dev.localshare.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

class LocalShareApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val store by lazy {
        ShareStore(File(filesDir, "shared"),
            referenceOpener = { reference, offset -> openReference(reference, offset) },
            referenceSize = { reference -> referenceLength(Uri.parse(reference)) },
            onReferenceReleased = { reference ->
                runCatching { contentResolver.releasePersistableUriPermission(Uri.parse(reference), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }, acquireReference = { reference ->
                val uri = Uri.parse(reference)
                if (contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) null
                else {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (contentResolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) throw SecurityException("Durable access unavailable")
                    ({ runCatching { contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; Unit })
                }
            })
    }
    val running = MutableStateFlow(false)
    val servingRequested = MutableStateFlow(false)
    val addresses = MutableStateFlow<List<String>>(emptyList())
    val activeAddress = MutableStateFlow<String?>(null)
    val error = MutableStateFlow<String?>(null)
    val clients = MutableStateFlow<List<Client>>(emptyList())
    val pairing = Pairing()
    @Volatile var server: LocalServer? = null
    val port = 8080
    private val imports = Semaphore(3)
    fun refreshAddresses() { addresses.value = NetworkPolicy.localAddresses() }
    fun report(block: suspend () -> Unit) { scope.launch { try { block() } catch (e: Exception) { if (e is CancellationException) throw e; error.value = e.message ?: "Operation failed. Please try again." } } }
    /** Use the provider's original file only when Android grants durable read access. */
    fun import(uri: Uri) = report { imports.withPermit {
        require(uri.scheme == "content") { "Select a file through the system picker or a content-sharing app." }
        var name = "File"; var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val ni = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0 && !cursor.isNull(ni)) name = cursor.getString(ni)
                if (si >= 0 && !cursor.isNull(si)) size = cursor.getLong(si)
            }
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val eligible = size >= 0 && uri.authority in setOf("com.android.externalstorage.documents", "com.android.providers.media.documents", "com.android.providers.downloads.documents", "media")
        var referenced = false
        if (eligible) try {
            store.addReference(uri.toString(), name, mime, size, "Phone")
            referenced = true
        } catch (_: SecurityException) { /* Temporary grants use a private copy instead. */ }
        if (!referenced) {
            val input = contentResolver.openInputStream(uri) ?: error("Cannot open the shared file.")
            input.use { store.receive(it, name, mime, size, HOST_OWNER, "Phone") }
        }
    } }

    private fun referenceLength(uri: Uri): Long? = contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) null else {
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index < 0 || cursor.isNull(index)) null else cursor.getLong(index).takeIf { it >= 0 }
        }
    }

    private fun openReference(reference: String, offset: Long): InputStream {
        val uri = Uri.parse(reference)
        require(uri.scheme == "content")
        val input = contentResolver.openInputStream(uri) ?: throw IOException("The original file is unavailable.")
        try {
            var remaining = offset
            val buffer = ByteArray(ShareStore.BUFFER_SIZE)
            while (remaining > 0) {
                val skipped = runCatching { input.skip(remaining) }.getOrDefault(0)
                if (skipped > 0) remaining -= skipped
                else {
                    val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (n < 0) throw EOFException("The original file was truncated.")
                    remaining -= n
                }
            }
            return input
        } catch (e: Exception) { input.close(); throw e }
    }
    fun revoke(id: String) = report { server?.revoke(id) ?: run { pairing.revoke(id); store.cancelOwner(id) }; clients.value = pairing.list(); store.changed() }
}
