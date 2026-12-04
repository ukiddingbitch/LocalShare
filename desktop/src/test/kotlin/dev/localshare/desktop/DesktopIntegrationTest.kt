package dev.localshare.desktop

import dev.localshare.core.*
import org.junit.*
import org.junit.Assert.*
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class DesktopIntegrationTest {
    private lateinit var directory: Path
    private lateinit var files: DesktopFiles
    @Before fun setup() { directory = Files.createTempDirectory("localshare-desktop-test-"); files = DesktopFiles(directory.resolve("private")) }
    @After fun cleanup() { files.store.cancelAll(); deleteTestDirectory(directory) }

    @Test fun realHttpPairingReferenceRangeOwnershipRevocationAndNetworkLoss() { runSmoke() }

    @Test fun originalReferenceSurvivesHistoryDeleteRestartAndSave() {
        val content = ByteArray(3 * 1024 * 1024) { (it * 17).toByte() }
        val original = directory.resolve("original.bin").also { Files.write(it, content) }
        val item = files.importOriginal(original)
        assertNull(item.sha256) // Referencing does not eagerly copy/hash the original.
        val reloaded = DesktopFiles(directory.resolve("private"))
        assertEquals(item.id, reloaded.store.items.value.single().id)
        assertArrayEquals(content.copyOfRange(2 * 1024 * 1024, content.size), reloaded.store.openItem(item, 2L * 1024 * 1024).use { it.readBytes() })
        val output = directory.resolve("saved.bin")
        reloaded.save(item, output, false)
        assertArrayEquals(content, Files.readAllBytes(output))
        assertThrows(IllegalArgumentException::class.java) { reloaded.save(item, original, true) }
        reloaded.store.delete(item.id)
        assertArrayEquals(content, Files.readAllBytes(original))
        assertEquals(0, reloaded.store.items.value.size)
    }

    @Test fun managedFilesAndSymlinkReferencesCannotBeSharedAsOriginals() {
        val text = files.store.addText("private workspace data", "This computer")
        assertThrows(IllegalArgumentException::class.java) { files.importOriginal(files.store.file(text).toPath()) }
        val original = directory.resolve("real.bin").also { Files.write(it, byteArrayOf(1, 2, 3)) }
        val link = directory.resolve("link.bin")
        val canLink = runCatching { Files.createSymbolicLink(link, original); true }.getOrDefault(false)
        if (canLink) assertThrows(IllegalArgumentException::class.java) { files.importOriginal(link) }
        assertThrows(IllegalArgumentException::class.java) { files.validateExport(text, files.store.directory.toPath().resolve("export.txt")) }
    }

    @Test fun unavailableOrResizedOriginalIsReportedRatherThanServingDifferentBytes() {
        val original = directory.resolve("mutable.bin").also { Files.write(it, byteArrayOf(1, 2, 3)) }
        val item = files.importOriginal(original)
        Files.write(original, byteArrayOf(4, 5, 6, 7))
        assertThrows(java.io.IOException::class.java) { files.store.openItem(item).close() }
        Files.delete(original)
        assertThrows(java.io.IOException::class.java) { files.store.openItem(item).close() }
    }

    @Test fun previewsAreBoundedAndOriginalBytesRemainUnchanged() {
        val original = directory.resolve("large.png")
        val image = BufferedImage(2100, 1300, BufferedImage.TYPE_INT_RGB)
        ImageIO.write(image, "png", original.toFile())
        val before = Files.readAllBytes(original)
        val item = files.importOriginal(original)
        val thumbnail = files.thumbnail(item)!!
        assertEquals(0xff, thumbnail[0].toInt() and 0xff)
        assertEquals(0xd8, thumbnail[1].toInt() and 0xff) // Shared server advertises image/jpeg.
        val preview = ImageIO.read(ByteArrayInputStream(thumbnail))
        assertTrue(preview.width <= 512 && preview.height <= 512)
        assertArrayEquals(before, Files.readAllBytes(original))
        assertNull(files.thumbnail(item.copy(size = 32L * 1024 * 1024 + 1)))
    }

    @Test fun exportDoesNotOverwriteWithoutAnExplicitDecision() {
        val item = files.store.addText("new", "This computer")
        val output = directory.resolve("existing.txt").also { Files.writeString(it, "old") }
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) { files.save(item, output, false) }
        assertEquals("old", Files.readString(output))
        files.save(item, output, true)
        assertEquals("new", Files.readString(output))
    }

    @Test fun selectionCannotUseWildcardOrAnAddressOutsideEligibleList() {
        val host = DesktopHost(files, addresses = { listOf(LanAddress("127.0.0.1", "Test")) }, port = 0, allowLoopbackForTest = true)
        try {
            host.tick()
            assertThrows(IllegalArgumentException::class.java) { host.select("0.0.0.0") }
            assertThrows(IllegalArgumentException::class.java) { host.select("8.8.8.8") }
            host.start(); assertNotNull(host.server)
            host.stop(); assertNull(host.server); assertFalse(host.requested)
        } finally { host.close() }
    }

    @Test fun linuxXdgPathMustBeAbsoluteAndWindowsPathUsesLocalAppData() {
        assertEquals(Path.of("C:/LocalData/LocalShare"), defaultDataDirectory(mapOf("LOCALAPPDATA" to "C:/LocalData"), "Windows 11"))
        assertTrue(defaultDataDirectory(mapOf("XDG_DATA_HOME" to "relative"), "Linux").isAbsolute)
        assertTrue(defaultDataDirectory(emptyMap(), "Linux").endsWith(".local/share/localshare"))
    }
}
