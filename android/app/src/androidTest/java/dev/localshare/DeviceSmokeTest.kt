package dev.localshare

import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as LocalShareApp
    private val device get() = UiDevice.getInstance(instrumentation)
    private fun shell(command: String) { instrumentation.uiAutomation.executeShellCommand(command).use { ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() } }
    private fun waitFor(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!predicate() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue(predicate())
    }
    @Test fun shareIntentsRotationAndForegroundServer() {
        shell("pm grant dev.localshare android.permission.POST_NOTIFICATIONS")
        shell("pm grant dev.localshare android.permission.NEARBY_WIFI_DEVICES")
        shell("pm grant dev.localshare android.permission.ACCESS_LOCAL_NETWORK")
        device.wakeUp()
        shell("wm dismiss-keyguard")
        shell("am start -W -n dev.localshare/.MainActivity")
        assertTrue("Start server button should be visible", device.wait(Until.hasObject(By.text("Start server")), 30_000))
        device.findObject(By.text("Start server")).click()
        waitFor { app.running.value }
        assertTrue(device.wait(Until.hasObject(By.text("Stop server")), 5000))
        app.startActivity(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Device share intent ✓").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor { app.store.items.value.any { it.text == "Device share intent ✓" } }
        val files = (1..2).map { File(app.store.directory,"fixture-$it.incoming").apply { writeBytes(ByteArray(4096) { it.toByte() }) } }
        val uris = ArrayList(files.map { FileProvider.getUriForFile(app,"dev.localshare.files",it) })
        app.startActivity(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).setType("application/octet-stream")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        waitFor { app.store.items.value.count { it.name.startsWith("fixture-") } == 2 }
        files.forEach { it.delete() }
        device.setOrientationLeft(); Thread.sleep(500); device.setOrientationNatural()
        assertTrue(app.running.value)
        assertEquals(1,app.store.items.value.count { it.text == "Device share intent ✓" })
        device.pressHome(); device.sleep(); Thread.sleep(1000)
        val connection = URL(dev.localshare.core.NetworkPolicy.url(app.addresses.value.first(), app.port)).openConnection() as HttpURLConnection
        connection.connectTimeout = 5000; connection.readTimeout = 5000
        assertEquals(200, connection.responseCode); assertTrue(connection.inputStream.use { String(it.readBytes()).contains("LocalShare") }); connection.disconnect()
        device.wakeUp(); device.unfreezeRotation()
        // Leave the user-started service available for the external browser integration checks.
    }
}
