package dev.localshare.desktop

import dev.localshare.core.*
import org.json.JSONObject
import java.awt.GraphicsEnvironment
import java.awt.Robot
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

fun main(args: Array<String>) {
    if (args.any { it == "--smoke" || it == "--headless-test" || it == "--lan-smoke" }) {
        runSmoke(useEligibleLan = "--lan-smoke" in args)
        println("LocalShare desktop smoke OK: HTTP, pairing, references, range, ownership, revocation, network loss")
        return
    }
    if (args.firstOrNull() == "--ui-smoke") {
        require(args.size == 2) { "Supply the GUI smoke screenshot destination." }
        runUiSmoke(Path.of(args[1]))
        println("LocalShare desktop GUI smoke OK")
        return
    }
    check(!GraphicsEnvironment.isHeadless()) { "A graphical desktop is required. Use --headless-test for validation." }
    try {
        val host = DesktopHost(DesktopFiles(defaultDataDirectory()), Transport.environment())
        val controller = DesktopController(host)
        AppIcon.preload()
        Runtime.getRuntime().addShutdownHook(Thread({ controller.close(); controller.awaitShutdown() }, "localshare-shutdown"))
        SwingUtilities.invokeLater { DesktopWindow(controller).isVisible = true }
    } catch (_: Exception) {
        SwingUtilities.invokeLater { JOptionPane.showMessageDialog(null,
            "Could not open LocalShare. Check storage access and optional TLS keystore configuration.", "LocalShare", JOptionPane.ERROR_MESSAGE) }
    }
}

data class HttpResult(val status: Int, val body: ByteArray, val headers: Map<String?, List<String>>) {
    fun json() = JSONObject(String(body, Charsets.UTF_8))
}

internal fun request(base: String, path: String, method: String = "GET", body: ByteArray? = null, headers: Map<String, String> = emptyMap()): HttpResult {
    val connection = URI(base + path).toURL().openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 4000; connection.readTimeout = 5000; connection.requestMethod = method
        headers.forEach(connection::setRequestProperty)
        if (body != null) { connection.doOutput = true; connection.setFixedLengthStreamingMode(body.size); connection.outputStream.use { it.write(body) } }
        val code = connection.responseCode
        HttpResult(code, (if (code >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes() } ?: byteArrayOf(), connection.headerFields)
    } finally { connection.disconnect() }
}

fun runSmoke(useEligibleLan: Boolean = false) {
    val initialNetwork = if (useEligibleLan) eligibleAddresses().also { check(it.isNotEmpty()) { "No eligible physical LAN address is available" } }
        else listOf(LanAddress("127.0.0.1", "Isolated smoke loopback"))
    val directory = Files.createTempDirectory("localshare-desktop-smoke-")
    var network = initialNetwork
    val files = DesktopFiles(directory.resolve("private"))
    val host = DesktopHost(files, addresses = { network }, port = 0, allowLoopbackForTest = !useEligibleLan)
    try {
        val content = ByteArray(256 * 1024) { (it * 31).toByte() }
        val original = directory.resolve("original.bin").also { Files.write(it, content) }
        val item = files.importOriginal(original)
        host.start()
        val base = host.url!!
        check(request(base, "/").status == 200)
        check(request(base, "/api/state").status == 401)
        val paired = request(base, "/api/pair", "POST", JSONObject().put("code", host.pairing.pin).put("name", "Smoke browser").toString().toByteArray(), mapOf("X-LocalShare" to "1"))
        check(paired.status == 200)
        val cookie = paired.headers.entries.first { it.key.equals("Set-Cookie", true) }.value.first().substringBefore(';')
        val headers = mapOf("Cookie" to cookie, "X-CSRF-Token" to paired.json().getString("csrf"))
        check(request(base, "/api/file/${item.id}", headers = headers).body.contentEquals(content))
        val range = request(base, "/api/file/${item.id}", headers = headers + ("Range" to "bytes=65536-"))
        check(range.status == 206 && range.body.contentEquals(content.copyOfRange(65536, content.size)))
        check(request(base, "/api/file/${item.id}", headers = headers + ("Range" to "bytes=1-2")).status == 416)
        check(request(base, "/api/items/${item.id}", "DELETE", headers = headers).status == 403)
        check(request(base, "/api/upload?name=uploaded.bin", "PUT", content, headers + ("Content-Type" to "application/octet-stream")).status == 200)
        val uploaded = files.store.items.value.first { it.id != item.id }
        check(request(base, "/api/file/${uploaded.id}", headers = headers).body.contentEquals(content))
        check(request(base, "/api/items/${uploaded.id}", "DELETE", headers = headers).status == 200)
        network = emptyList(); host.tick()
        check(host.server == null && host.pairing.list().isEmpty() && host.requested)
        network = initialNetwork; host.tick()
        check(host.server != null && request(host.url!!, "/api/state", headers = headers).status == 401)
        files.store.delete(item.id)
        check(Files.readAllBytes(original).contentEquals(content))
    } finally { host.close(); deleteTestDirectory(directory) }
}

private fun runUiSmoke(destination: Path) {
    val directory = Files.createTempDirectory("localshare-desktop-ui-")
    val files = DesktopFiles(directory.resolve("private"))
    val host = DesktopHost(files, addresses = { listOf(LanAddress("127.0.0.1", "GUI smoke loopback")) }, port = 0, allowLoopbackForTest = true)
    val controller = DesktopController(host)
    AppIcon.preload()
    val done = CountDownLatch(1)
    val scheduler = Executors.newSingleThreadScheduledExecutor()
    var window: DesktopWindow? = null
    var error: Throwable? = null
    SwingUtilities.invokeAndWait {
        window = DesktopWindow(controller).apply { isVisible = true }
    }
    try {
        Thread.sleep(1200)
        SwingUtilities.invokeAndWait {
            window!!.textInput.text = "https://example.com/\nShared from desktop"
            window!!.shareButton.doClick()
            window!!.startButton.doClick()
        }
        scheduler.schedule({
            try {
                check(controller.snapshot.get().running && files.store.items.value.size == 1)
                check(AppIcon.matches(window!!.iconImages)) { "JFrame icon images differ from the canonical APK icon resources" }
                val bounds = java.util.concurrent.atomic.AtomicReference<java.awt.Rectangle>()
                SwingUtilities.invokeAndWait { bounds.set(window!!.bounds) }
                Files.createDirectories(destination.toAbsolutePath().parent)
                ImageIO.write(Robot().createScreenCapture(bounds.get()), "png", destination.toFile())
            } catch (e: Throwable) { error = e }
            finally { done.countDown() }
        }, 3, TimeUnit.SECONDS)
        check(done.await(10, TimeUnit.SECONDS)) { "GUI smoke did not finish" }
        error?.let { throw it }
    } finally {
        scheduler.shutdownNow()
        SwingUtilities.invokeAndWait { window?.dispose() }
        controller.close(); controller.awaitShutdown()
        deleteTestDirectory(directory)
    }
}

internal fun deleteTestDirectory(directory: Path) {
    Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
}
