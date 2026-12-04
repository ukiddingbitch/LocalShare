package dev.localshare.desktop

import dev.localshare.core.*
import java.awt.image.BufferedImage
import java.awt.Color
import java.io.*
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.*
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlin.math.ceil
import kotlin.math.max

fun defaultDataDirectory(env: Map<String, String> = System.getenv(), os: String = System.getProperty("os.name")): Path {
    val home = Path.of(System.getProperty("user.home"))
    return if (os.startsWith("Windows", true))
        (env["LOCALAPPDATA"]?.takeIf { it.isNotBlank() }?.let(Path::of) ?: home.resolve("AppData/Local")).resolve("LocalShare")
    else (env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() }?.let(Path::of)?.takeIf { it.isAbsolute } ?: home.resolve(".local/share")).resolve("localshare")
}

/** Host-only original references. Public JSON never contains these paths. */
class DesktopFiles(val privateDirectory: Path) {
    init {
        Files.createDirectories(privateDirectory)
        runCatching { Files.setPosixFilePermissions(privateDirectory, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
    }
    private val privateRoot = privateDirectory.toRealPath()
    val store = ShareStore(privateRoot.resolve("shared").toFile(), ::openReference, referenceSize = ::referenceSize)

    fun validateOriginal(path: Path): Path {
        val absolute = path.toAbsolutePath().normalize()
        var current: Path? = absolute
        while (current != null) {
            require(!Files.isSymbolicLink(current)) { "Select the original file, not a symbolic link." }
            current = current.parent
        }
        val real = absolute.toRealPath()
        require(!real.startsWith(privateRoot)) { "Files inside LocalShare's private workspace cannot be imported as originals." }
        require(Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(real)) { "Select a readable regular file." }
        return real
    }

    fun importOriginal(path: Path): ShareItem {
        val real = validateOriginal(path)
        val size = Files.size(real)
        require(size <= ShareStore.MAX_FILE) { "Maximum file size is 10 GiB." }
        return store.addReference(real.toString(), real.fileName.toString(), Files.probeContentType(real) ?: "application/octet-stream", size, "This computer")
    }

    private fun openReference(reference: String, offset: Long): InputStream {
        val path = validateOriginal(Path.of(reference))
        val channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        return try { require(offset in 0..channel.size()); Channels.newInputStream(channel.position(offset)) }
        catch (e: Exception) { channel.close(); throw e }
    }

    private fun referenceSize(reference: String): Long = Files.size(validateOriginal(Path.of(reference)))

    fun validateExport(item: ShareItem, destination: Path): Path {
        val absolute = destination.toAbsolutePath().normalize()
        val parent = absolute.parent.toRealPath()
        val resolved = parent.resolve(absolute.fileName)
        require(!parent.startsWith(privateRoot)) { "Choose a destination outside LocalShare's workspace." }
        require(!Files.isSymbolicLink(resolved)) { "Cannot replace a symbolic link." }
        item.reference?.let { reference ->
            require(resolved != Path.of(reference) && (!Files.exists(resolved) || !Files.isSameFile(resolved, Path.of(reference)))) { "Choose a different destination from the shared original." }
        }
        return resolved
    }

    fun save(item: ShareItem, destination: Path, replace: Boolean) {
        val target = validateExport(item, destination)
        val partial = Files.createTempFile(target.parent, ".localshare-", ".part")
        try {
            store.download(item, HOST_OWNER).use { input -> Files.newOutputStream(partial).use { input.copyTo(it, ShareStore.BUFFER_SIZE) } }
            // The final existence check also protects a file created after the save dialog.
            if (!replace && Files.exists(target)) throw FileAlreadyExistsException(target.toString())
            try {
                if (replace) Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                else Files.move(partial, target)
            }
            catch (_: AtomicMoveNotSupportedException) {
                if (replace) Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING) else Files.move(partial, target)
            }
        } finally { Files.deleteIfExists(partial) }
    }

    /** Subsample during decoding; never ImageIO.read/full-decode just to create a preview. */
    fun thumbnail(item: ShareItem): ByteArray? {
        if (item.mime !in setOf("image/png", "image/jpeg") || item.size > 32L * 1024 * 1024) return null
        return runCatching {
            store.openItem(item).use { source -> MemoryCacheImageInputStream(source).use { input ->
                val readers = ImageIO.getImageReaders(input)
                if (!readers.hasNext()) return null
                val reader = readers.next()
                try {
                    reader.setInput(input, true, true)
                    val width = reader.getWidth(0); val height = reader.getHeight(0)
                    if (width <= 0 || height <= 0 || width > 32768 || height > 32768 || width.toLong() * height > 100_000_000) return null
                    val sample = ceil(max(width, height) / 512.0).toInt().coerceAtLeast(1)
                    val parameters = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
                    val preview = reader.read(0, parameters)
                    require(preview.width <= 512 && preview.height <= 512)
                    // The shared HTTP thumbnail contract is image/jpeg. Composite alpha explicitly.
                    val rgb = BufferedImage(preview.width, preview.height, BufferedImage.TYPE_INT_RGB)
                    val graphics = rgb.createGraphics()
                    try { graphics.color = Color(14, 25, 19); graphics.fillRect(0, 0, rgb.width, rgb.height); graphics.drawImage(preview, 0, 0, null) }
                    finally { graphics.dispose() }
                    ByteArrayOutputStream().use { out -> check(ImageIO.write(rgb, "jpeg", out)); out.toByteArray() }
                } finally { reader.dispose() }
            } }
        }.getOrNull()
    }

    fun importClipboardImage(image: BufferedImage): ShareItem {
        require(image.width > 0 && image.height > 0 && image.width.toLong() * image.height <= 16_000_000) { "Clipboard image is too large; share the original file instead." }
        val temporary = Files.createTempFile(privateRoot, "clipboard-", ".png")
        try {
            Files.newOutputStream(temporary).use { check(ImageIO.write(image, "png", it)) }
            return Files.newInputStream(temporary).use { store.receive(it, "Clipboard.png", "image/png", Files.size(temporary), HOST_OWNER, "This computer") }
        } finally { Files.deleteIfExists(temporary) }
    }
}
