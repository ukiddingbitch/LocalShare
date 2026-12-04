package dev.localshare.desktop

import dev.localshare.core.*
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

data class DesktopSnapshot(
    val addresses: List<LanAddress> = emptyList(), val selectedAddress: String? = null,
    val running: Boolean = false, val requested: Boolean = false, val status: String = "Starting…",
    val url: String? = null, val pin: String = "", val token: String = "", val expires: Long = 0,
    val clients: List<Client> = emptyList(), val items: List<ShareItem> = emptyList(),
    val transfers: List<Transfer> = emptyList(), val storage: StorageStatus? = null,
    val version: Long = -1
)

class DesktopController(val host: DesktopHost) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val supervisor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "localshare-network").apply { isDaemon = true } }
    private val io = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(24),
        { r -> Thread(r, "localshare-io").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    val snapshot = AtomicReference(DesktopSnapshot())
    @Volatile var onError: (String) -> Unit = {}
    @Volatile var activity: String? = host.files.store.recoveryNotice

    init {
        supervisor.scheduleWithFixedDelay({
            if (!closed.get()) try { host.tick(); host.files.store.storageJson(); publish() }
            catch (_: Exception) { activity = "Network or storage unavailable. Check the selected connection."; publish() }
        }, 0, 1, TimeUnit.SECONDS)
    }

    private fun publish() {
        val store = host.files.store
        snapshot.set(DesktopSnapshot(host.lastAddresses.toList(), host.selectedAddress, host.server != null, host.requested,
            host.status, host.url, host.pairing.pin, host.pairing.token, host.pairing.expires,
            host.pairing.list(), store.items.value, store.transfers.value, store.storage.value, store.version.get()))
    }

    private fun failure(e: Exception) {
        val text = when (e) {
            is IllegalArgumentException, is IllegalStateException -> e.message ?: "Could not complete the action."
            else -> "Could not complete the action. The file, network or destination may be unavailable."
        }
        SwingUtilities.invokeLater { if (!closed.get()) onError(text) }
    }

    fun network(action: DesktopHost.() -> Unit) {
        if (!closed.get()) supervisor.execute { try { host.action(); publish() } catch (e: Exception) { failure(e); publish() } }
    }
    fun task(action: () -> Unit) {
        if (closed.get()) return
        try { io.execute { try { action() } catch (e: Exception) { failure(e) } } }
        catch (_: RejectedExecutionException) { SwingUtilities.invokeLater { if (!closed.get()) onError("Busy. Wait for the current actions to finish.") } }
    }
    fun addText(text: String, done: () -> Unit) = task {
        host.files.store.addText(text, "This computer")
        activity = "Text shared"
        SwingUtilities.invokeLater(done)
    }
    fun importFiles(paths: List<Path>) = task {
        require(paths.size <= 1000) { "Select at most 1,000 files." }
        var count = 0
        paths.forEach { path -> activity = "Sharing file ${count + 1} of ${paths.size}…"; host.files.importOriginal(path); count++ }
        activity = "$count ${if (count == 1) "file" else "files"} shared"
    }
    fun copy(text: String) = task { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null); activity = "Copied" }
    fun paste() = task {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        val contents = clipboard.getContents(null) ?: throw IllegalArgumentException("Clipboard is empty.")
        when {
            contents.isDataFlavorSupported(DataFlavor.javaFileListFlavor) -> {
                @Suppress("UNCHECKED_CAST") val paths = (contents.getTransferData(DataFlavor.javaFileListFlavor) as List<java.io.File>).map { it.toPath() }
                require(paths.size <= 1000) { "Select at most 1,000 files." }
                paths.forEach(host.files::importOriginal)
            }
            contents.isDataFlavorSupported(DataFlavor.stringFlavor) -> host.files.store.addText(contents.getTransferData(DataFlavor.stringFlavor) as String, "This computer")
            contents.isDataFlavorSupported(DataFlavor.imageFlavor) -> {
                val image = contents.getTransferData(DataFlavor.imageFlavor) as Image
                val width = image.getWidth(null); val height = image.getHeight(null)
                require(width > 0 && height > 0 && width.toLong() * height <= 16_000_000) { "Clipboard image is too large; share the original file instead." }
                val bitmap = if (image is BufferedImage) image else BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
                    createGraphics().useGraphics { it.drawImage(image, 0, 0, null) }
                }
                host.files.importClipboardImage(bitmap)
            }
            else -> throw IllegalArgumentException("Clipboard has no supported text, files or image.")
        }
        activity = "Clipboard shared"
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            // Revoke and close server sockets before stopping the worker pool.
            supervisor.execute { host.close() }
            supervisor.shutdown()
            io.shutdownNow()
        }
    }
    fun awaitShutdown() { supervisor.awaitTermination(5, TimeUnit.SECONDS); io.awaitTermination(5, TimeUnit.SECONDS) }
}

private inline fun java.awt.Graphics2D.useGraphics(action: (java.awt.Graphics2D) -> Unit) {
    try { action(this) } finally { dispose() }
}
