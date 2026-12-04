package dev.localshare.desktop

import dev.localshare.core.*
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

data class LanAddress(val address: String, val interfaceName: String) {
    override fun toString() = "$interfaceName · $address"
}

fun eligibleAddresses(): List<LanAddress> = NetworkPolicy.localAddresses().map { address ->
    LanAddress(address, runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName(address))?.displayName }.getOrNull() ?: "Local network")
}

data class Transport(val scheme: String = "http", val context: SSLContext? = null) {
    companion object {
        fun environment(env: Map<String, String> = System.getenv()): Transport {
            val path = env["LOCALSHARE_TLS_PKCS12"]?.takeIf { it.isNotBlank() } ?: return Transport()
            val password = env["LOCALSHARE_TLS_PASSWORD"].orEmpty().toCharArray()
            return try {
                val keys = KeyStore.getInstance("PKCS12")
                Files.newInputStream(Path.of(path)).use { keys.load(it, password) }
                require(keys.aliases().toList().any(keys::isKeyEntry)) { "TLS keystore contains no private key." }
                val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
                Transport("https", SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) })
            } finally { password.fill('\u0000') }
        }
    }
}

/** All calls are serialized by the supervisor, never Swing's event thread. */
class DesktopHost(
    val files: DesktopFiles,
    val transport: Transport = Transport(),
    private val addresses: () -> List<LanAddress> = ::eligibleAddresses,
    private val port: Int = 8080,
    private val allowLoopbackForTest: Boolean = false
) : AutoCloseable {
    val pairing = Pairing()
    var server: LocalServer? = null; private set
    var requested = false; private set
    var selectedAddress: String? = null; private set
    var status = "Server stopped"; private set
    var lastAddresses: List<LanAddress> = emptyList(); private set
    val url: String? get() = server?.let { NetworkPolicy.url(selectedAddress!!, it.listeningPort, transport.scheme) }

    fun select(address: String) {
        require(address in lastAddresses.map { it.address }) { "Choose an eligible local network address." }
        if (address != selectedAddress) {
            stopCurrent()
            selectedAddress = address
            if (requested) tick()
        }
    }

    fun start() {
        tick()
        require(selectedAddress != null) { "Connect to Wi-Fi, Ethernet or a trusted hotspot first." }
        requested = true
        try { tick() } catch (e: Exception) { requested = false; throw e }
    }

    fun stop() { requested = false; stopCurrent(); status = "Server stopped" }

    fun tick() {
        lastAddresses = addresses().filter { choice ->
            if (allowLoopbackForTest && choice.address == "127.0.0.1") true
            else InetAddress.getByName(choice.address).let { address ->
                !address.isLoopbackAddress && !address.isAnyLocalAddress &&
                    (address.isSiteLocalAddress || (address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc))
            }
        }.distinctBy { it.address }
        if (selectedAddress == null) selectedAddress = lastAddresses.firstOrNull()?.address
        if (selectedAddress !in lastAddresses.map { it.address }) {
            stopCurrent()
            status = if (requested) "Network lost. Waiting for the selected address." else "No eligible local network. Connect to Wi-Fi or Ethernet."
            return
        }
        if (!requested) { status = "Server stopped"; return }
        if (server == null) {
            val bind = selectedAddress!!
            pairing.renew()
            val candidate = LocalServer(port, files.store, pairing, { setOf(NetworkPolicy.host(bind)) }, ::asset,
                bindAddress = bind, scheme = transport.scheme, thumbnail = files::thumbnail)
            try {
                transport.context?.let { candidate.makeSecure(it.serverSocketFactory, arrayOf("TLSv1.3", "TLSv1.2")) }
                candidate.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                server = candidate
            } catch (e: Exception) { candidate.stop(); status = "Could not start server. Check address and port 8080."; throw e }
        }
        status = "Ready to share"
    }

    fun renewCode() { pairing.renew(); files.store.changed() }
    fun revoke(id: String) { server?.revoke(id) ?: pairing.revoke(id) }
    private fun stopCurrent() { server?.stop(); server = null; pairing.clear(); files.store.cancelAll() }
    override fun close() { stop() }

    companion object {
        fun asset(name: String): InputStream = DesktopHost::class.java.getResourceAsStream("/web/$name")
            ?: throw java.io.FileNotFoundException("Bundled web resource is missing")
    }
}
