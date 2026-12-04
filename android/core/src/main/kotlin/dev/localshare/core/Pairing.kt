package dev.localshare.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

data class Client(val id: String, val secret: String, val csrf: String, val name: String, val address: String,
    val expires: Long, @Volatile var seen: Long = System.currentTimeMillis()) {
    internal val authorization = Any()
    @Volatile internal var revoked = false
}

class AuthorizationRevoked : SecurityException("Client authorization expired or was revoked")

class Pairing(private val now: () -> Long = System::currentTimeMillis) {
    private val random = SecureRandom()
    private val clients = ConcurrentHashMap<String, Client>()
    @Volatile var pin = ""; private set
    @Volatile var token = ""; private set
    @Volatile var expires = 0L; private set
    private var window = 0L
    private var attempts = 0
    init { renew() }
    private fun secret() = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    @Synchronized fun renew() {
        pin = (100000 + random.nextInt(900000)).toString()
        token = secret(); expires = now() + 5 * 60_000
    }
    @Synchronized fun pair(code: String, name: String, address: String): Client? {
        val time = now()
        if (time - window >= 60_000) { window = time; attempts = 0 }
        val byToken = equal(code, token)
        if ((!byToken && ++attempts > 10) || time >= expires || list().size >= MAX_CLIENTS) return null
        if (!equal(code, pin) && !byToken) return null
        val c = Client("client_" + secret().take(32), secret(), secret(), name.filter { it >= ' ' && it != '\u007f' }.take(60).ifBlank { "Browser" }, address, time + SESSION_MILLIS)
        clients[c.secret] = c
        // A QR invitation is single-use; the host displays a fresh token after the next state refresh.
        if (byToken) token = secret()
        return c
    }
    fun authenticate(cookie: String?): Client? {
        val value = cookie?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("localshare=") }?.substringAfter('=') ?: return null
        return clients[value]?.takeIf(::valid)?.also { it.seen = now() }
    }
    fun valid(client: Client) = !client.revoked && clients[client.secret] === client && client.expires > now()
    fun <T> withAuthorization(client: Client, action: () -> T): T = synchronized(client.authorization) {
        if (!valid(client)) throw AuthorizationRevoked()
        action()
    }
    fun list(): List<Client> {
        clients.values.filter { it.expires <= now() }.forEach { revoke(it.id) }
        return clients.values.sortedBy { it.name }
    }
    fun revoke(id: String) {
        clients.values.filter { it.id == id }.forEach { client -> synchronized(client.authorization) {
            client.revoked = true
            clients.remove(client.secret, client)
        } }
    }
    fun clear() { clients.values.toList().forEach { revoke(it.id) } }
    companion object {
        const val MAX_CLIENTS = 8
        const val SESSION_MILLIS = 12L * 60 * 60_000
        fun equal(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
}
