package dev.localshare.desktop

import java.awt.Image
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/** Preload before constructing Swing windows so resource IO stays off the EDT. */
object AppIcon {
    private val sizes = listOf(16, 24, 32, 48, 64, 128, 256, 512)
    @Volatile private var loaded: List<BufferedImage>? = null
    val images: List<BufferedImage> get() = checkNotNull(loaded) { "Preload the application icon before constructing the window" }
    @Synchronized fun preload() {
        if (loaded != null) return
        check(!SwingUtilities.isEventDispatchThread())
        loaded = sizes.map { size ->
            AppIcon::class.java.getResourceAsStream("/icons/localshare-$size.png").use { input ->
                checkNotNull(input) { "Missing bundled application icon" }
                checkNotNull(ImageIO.read(input)).also { check(it.width == size && it.height == size) }
            }
        }
    }
    fun image(size: Int) = images.first { it.width == size }
    fun matches(actual: List<Image>): Boolean = actual.size == images.size && actual.zip(images).all { (image, expected) ->
        image is BufferedImage && image.width == expected.width && image.height == expected.height &&
            image.getRGB(0, 0, image.width, image.height, null, 0, image.width).contentEquals(expected.getRGB(0, 0, expected.width, expected.height, null, 0, expected.width))
    }
}
