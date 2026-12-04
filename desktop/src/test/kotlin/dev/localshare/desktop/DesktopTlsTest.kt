package dev.localshare.desktop

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

class DesktopTlsTest {
    @Test fun explicitPkcs12EnablesRealTlsWithoutChangingGlobalTrust() {
        val directory = Files.createTempDirectory("localshare-tls-test-")
        val keystore = directory.resolve("test-only.p12")
        val password = "localshare-isolated-test-only"
        val tool = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool")
        var host: DesktopHost? = null
        try {
            val log = directory.resolve("keytool.log")
            val process = ProcessBuilder(tool.toString(), "-genkeypair", "-alias", "test-only", "-keyalg", "EC", "-groupname", "secp256r1",
                "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", password,
                "-dname", "CN=localhost", "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-noprompt")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start()
            if (!process.waitFor(15, TimeUnit.SECONDS)) { process.destroyForcibly(); fail("Test keystore generation did not finish") }
            assertEquals(0, process.exitValue())
            val transport = Transport.environment(mapOf("LOCALSHARE_TLS_PKCS12" to keystore.toString(), "LOCALSHARE_TLS_PASSWORD" to password))
            assertEquals("https", transport.scheme)
            val savedKeys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(keystore).use { load(it, password.toCharArray()) } }
            val trusted = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("test-only", savedKeys.getCertificate("test-only")) }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
            val client = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
            host = DesktopHost(DesktopFiles(directory.resolve("private")), transport, { listOf(LanAddress("127.0.0.1", "TLS test")) }, 0, true)
            host.start()
            val connection = java.net.URI(host.url!! + "/").toURL().openConnection() as HttpsURLConnection
            try {
                connection.sslSocketFactory = client.socketFactory
                connection.connectTimeout = 4000; connection.readTimeout = 4000
                assertEquals(200, connection.responseCode)
                assertTrue(connection.inputStream.use { it.readBytes() }.isNotEmpty())
            } finally { connection.disconnect() }
            // No default/global trust manager or hostname verifier was modified.
            assertEquals("http", Transport.environment(emptyMap()).scheme)
            assertThrows(Exception::class.java) { Transport.environment(mapOf("LOCALSHARE_TLS_PKCS12" to keystore.toString(), "LOCALSHARE_TLS_PASSWORD" to "incorrect")) }
        } finally { host?.close(); deleteTestDirectory(directory) }
    }
}
