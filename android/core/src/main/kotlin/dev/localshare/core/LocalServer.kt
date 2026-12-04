package dev.localshare.core

import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.*
import java.net.InetAddress
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalServer(
    port: Int, val store: ShareStore, val pairing: Pairing,
    private val hosts: () -> Set<String>, private val asset: (String) -> InputStream,
    bindAddress: String = "127.0.0.1", private val scheme: String = "http",
    private val thumbnail: ((ShareItem) -> ByteArray?)? = null
) : DefendedServer(bindAddress, port) {
    private val lifecycle = Any()
    private var acceptingPairs = true
    private val feeds = Semaphore(8)
    private val uploads = Semaphore(8)
    private val downloads = Semaphore(8)
    private val metadata = Semaphore(4)
    private val archives = Semaphore(2)
    private val thumbnails = Semaphore(2)
    init {
        // Raw bounded bodies never need NanoHTTPD's shared-temp-directory multipart machinery.
        setTempFileManagerFactory {
            object : TempFileManager {
                override fun clear() = Unit
                override fun createTempFile(filenameHint: String?): TempFile = throw IOException("Automatic body parsing is disabled")
            }
        }
    }

    override fun useGzipWhenAccepted(r: Response) = false
    override fun stop() { synchronized(lifecycle) { acceptingPairs = false; pairing.clear() }; store.cancelAll(); store.changed(); super.stop() }
    override fun serve(s: IHTTPSession): Response {
        val result = try { route(s) }
        catch (e: AuthorizationRevoked) { json(Response.Status.UNAUTHORIZED, "Client authorization was revoked.") }
        catch (e: SecurityException) { json(Response.Status.FORBIDDEN, "This action is not permitted.") }
        catch (e: IllegalArgumentException) { json(Response.Status.BAD_REQUEST, "Invalid request or limit exceeded.") }
        catch (e: IOException) { json(Response.Status.BAD_REQUEST, "Transfer interrupted or storage unavailable.") }
        catch (e: Exception) { json(Response.Status.INTERNAL_ERROR, "Could not complete the request.") }
        result.addHeader("Cache-Control", "no-store")
        result.addHeader("X-Content-Type-Options", "nosniff")
        result.addHeader("Referrer-Policy", "no-referrer")
        result.addHeader("X-Frame-Options", "DENY")
        result.addHeader("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' blob:; connect-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
        result.closeConnection(true)
        return result
    }
    private fun json(status: Response.Status, error: String) = response(status, JSONObject().put("error", error))
    private fun response(status: Response.Status = Response.Status.OK, value: JSONObject) = newFixedLengthResponse(status, "application/json; charset=utf-8", value.toString())
    private fun readBody(s: IHTTPSession, max: Long): ByteArray {
        val length = length(s, max)
        limitBodyRead(length, s.uri == "/api/pair")
        val out = ByteArrayOutputStream()
        var left = length
        val buffer = ByteArray(8192)
        while (left > 0) {
            val n = s.inputStream.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw EOFException()
            out.write(buffer, 0, n); left -= n
        }
        finishBodyRead()
        return out.toByteArray()
    }
    private fun length(s: IHTTPSession, max: Long): Long {
        require(s.headers["transfer-encoding"] == null) { "Chunked requests are not supported." }
        return (s.headers["content-length"]?.toLongOrNull() ?: throw IllegalArgumentException()).also { require(it in 0..max) }
    }
    private fun route(s: IHTTPSession): Response {
        if (!isLocal(s.remoteIpAddress)) return json(Response.Status.FORBIDDEN, "Local network access only.")
        val host = s.headers["host"] ?: ""
        if (host !in hosts().map { "$it:$listeningPort" }.toSet()) return json(Response.Status.FORBIDDEN, "Invalid host.")
        val origin = s.headers["origin"]
        if (origin != null && origin != "$scheme://$host") return json(Response.Status.FORBIDDEN, "Invalid origin.")
        if (s.headers["sec-fetch-site"] == "cross-site") return json(Response.Status.FORBIDDEN, "Cross-site request blocked.")
        val path = s.uri
        if (s.method == Method.GET && path in setOf("/", "/app.js", "/style.css", "/icon.svg")) {
            val name = if (path == "/") "index.html" else path.drop(1)
            val type = when { name.endsWith("html") -> "text/html"; name.endsWith("js") -> "text/javascript"; name.endsWith("svg") -> "image/svg+xml"; else -> "text/css" }
            return newChunkedResponse(Response.Status.OK, "$type; charset=utf-8", asset(name))
        }
        if (s.method == Method.POST && path == "/api/pair") {
            if (s.headers["x-localshare"] != "1") return json(Response.Status.FORBIDDEN, "Pair from this page.")
            val j = JSONObject(String(readBody(s, 4096), Charsets.UTF_8))
            val c = synchronized(lifecycle) {
                if (!acceptingPairs) return json(Response.Status.SERVICE_UNAVAILABLE, "Server is stopping.")
                pairing.pair(j.optString("code"), j.optString("name", "Browser"), s.remoteIpAddress)
            } ?: return json(Response.Status.UNAUTHORIZED, "Pairing failed. Check the code, wait a minute or renew it on your phone.")
            store.changed()
            return response(value = JSONObject().put("csrf", c.csrf)).apply { addHeader("Set-Cookie", "localshare=${c.secret}; HttpOnly; SameSite=Strict; Path=/; Max-Age=43200${if (scheme == "https") "; Secure" else ""}") }
        }
        val client = pairing.authenticate(s.headers["cookie"]) ?: return json(Response.Status.UNAUTHORIZED, "Pair with the host to continue.")
        identifyOwner(client.id)
        if (s.method !in setOf(Method.GET, Method.HEAD) && !Pairing.equal(s.headers["x-csrf-token"] ?: "", client.csrf)) return json(Response.Status.FORBIDDEN, "Invalid request token.")
        return when {
            s.method == Method.GET && path == "/api/state" -> {
                if (!metadata.tryAcquire()) return json(Response.Status.SERVICE_UNAVAILABLE, "Workspace is busy. Retry shortly.")
                try {
                    if (!pairing.valid(client)) throw AuthorizationRevoked()
                    response(value = store.snapshot(client.id, s.parameters["page"]?.firstOrNull()?.toIntOrNull() ?: 0)
                        .put("csrf", client.csrf).put("clients", pairing.list().size).put("role", "client")
                        .put("encrypted", scheme == "https").put("storage", store.storageJson()))
                } finally { metadata.release() }
            }
            s.method == Method.GET && path.startsWith("/api/text/") -> {
                val item=store.find(path.substringAfterLast('/'))?.takeIf { it.text != null } ?: return json(Response.Status.NOT_FOUND,"Text not found.")
                pairing.withAuthorization(client) { newFixedLengthResponse(Response.Status.OK,"text/plain; charset=utf-8",store.readText(item)) }
            }
            s.method == Method.GET && path.startsWith("/api/thumbnail/") -> {
                val item=store.find(path.substringAfterLast('/'))?.takeIf { it.mime in setOf("image/png","image/jpeg","image/webp","image/gif") && it.size<=32L*1024*1024 } ?: return json(Response.Status.NOT_FOUND,"Preview unavailable.")
                if(!thumbnails.tryAcquire())return json(Response.Status.SERVICE_UNAVAILABLE,"Preview busy.")
                try { val bytes=thumbnail?.invoke(item) ?: return json(Response.Status.NOT_FOUND,"Preview unavailable.")
                    require(bytes.size<=1024*1024)
                    newFixedLengthResponse(Response.Status.OK,"image/jpeg",ByteArrayInputStream(bytes),bytes.size.toLong())
                } finally { thumbnails.release() }
            }
            s.method == Method.GET && path == "/api/events" -> events(client)
            s.method == Method.POST && path == "/api/text" -> {
                store.addText(String(readBody(s, ShareStore.MAX_TEXT.toLong()), Charsets.UTF_8), client.name, client.id, commitGate = { action -> pairing.withAuthorization(client, action) })
                response(value = JSONObject().put("ok", true))
            }
            s.method == Method.PUT && path == "/api/upload" -> {
                if (!uploads.tryAcquire()) return json(Response.Status.SERVICE_UNAVAILABLE, "Eight uploads are already active. Try again shortly.")
                try {
                    val len = length(s, ShareStore.MAX_FILE)
                    val name = s.parameters["name"]?.firstOrNull() ?: "File"
                    val id = s.headers["x-transfer-id"] ?: java.util.UUID.randomUUID().toString()
                    val item = store.receive(authorizedInput(s.inputStream, client), name, s.headers["content-type"] ?: "application/octet-stream", len, client.id, client.name, id, expectedSha256 = s.headers["x-content-sha256"], commitGate = { action -> pairing.withAuthorization(client, action) })
                    response(value = item.json(client.id))
                } finally { uploads.release() }
            }
            s.method in setOf(Method.GET, Method.HEAD) && path.startsWith("/api/file/") -> download(s, client)
            s.method == Method.GET && path == "/api/archive" -> archive(s, client)
            s.method == Method.DELETE && path == "/api/items" -> json(Response.Status.FORBIDDEN, "Only the host can clear the workspace.")
            s.method == Method.DELETE && path.startsWith("/api/items/") -> {
                val id = path.substringAfterLast('/'); require(ShareStore.validId(id)); if(!store.canDelete(id,client.id)) throw SecurityException("Not owned by this client"); store.deleteOwned(id, client.id, commitGate = { action -> pairing.withAuthorization(client, action) })
                response(value = JSONObject().put("ok", true))
            }
            s.method == Method.POST && path.startsWith("/api/cancel/") -> {
                val id = path.substringAfterLast('/')
                if (store.transfers.value.any { it.id == id && it.owner == client.id }) store.cancel(id)
                response(value = JSONObject().put("ok", true))
            }
            s.method == Method.POST && path == "/api/logout" -> {
                pairing.revoke(client.id); store.cancelOwner(client.id); store.changed()
                response(value = JSONObject().put("ok", true)).apply { addHeader("Set-Cookie", "localshare=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0") }
            }
            else -> json(Response.Status.NOT_FOUND, "Not found.")
        }
    }
    private fun archive(s: IHTTPSession, client: Client): Response {
        val ids = s.parameters["ids"]?.firstOrNull()?.split(',')?.distinct() ?: emptyList()
        require(ids.size in 1..100 && ids.all(ShareStore::validId))
        val items = ids.map { id -> store.find(id)?.takeIf { it.text == null } ?: throw IllegalArgumentException() }
        if (!archives.tryAcquire()) return json(Response.Status.SERVICE_UNAVAILABLE, "Two archives are already active.")
        val pipe = PipedInputStream(64 * 1024)
        val output = PipedOutputStream(pipe)
        val failure = AtomicReference<IOException?>(null)
        val producer = Thread({
            try {
                ZipOutputStream(output).use { zip ->
                    zip.setLevel(0)
                    items.forEachIndexed { index, item ->
                        if (!pairing.valid(client)) throw IOException("Client disconnected")
                        zip.putNextEntry(ZipEntry("${index + 1}-${item.name}"))
                        authorizedInput(store.download(item, client.id),client).use { it.copyTo(zip, 64 * 1024) }
                        zip.closeEntry()
                    }
                }
            } catch (e: Exception) { failure.set(if (e is IOException) e else IOException("Archive interrupted", e)); runCatching { output.close() } }
            finally { archives.release() }
        }, "localshare-archive").apply { isDaemon = true }
        producer.start()
        val wrapped = object : FilterInputStream(pipe) {
            override fun read(): Int { val n = super.read(); if (n < 0) failure.get()?.let { throw it }; return n }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n < 0) failure.get()?.let { throw it }
                return n
            }
            override fun close() { super.close(); producer.interrupt() }
        }
        return newChunkedResponse(Response.Status.OK, "application/zip", wrapped).apply {
            addHeader("Content-Disposition", "attachment; filename=\"LocalShare.zip\"")
        }
    }
    private fun download(s: IHTTPSession, client: Client): Response {
        val id = s.uri.substringAfterLast('/')
        require(ShareStore.validId(id))
        val item = store.find(id)?.takeIf { it.text == null } ?: return json(Response.Status.NOT_FOUND, "File no longer available.")
        val preview = s.parameters["preview"]?.firstOrNull() == "1" && item.mime in setOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/avif")
        val range = s.headers["range"]
        val offset = if (range == null) 0 else Regex("bytes=([0-9]+)-").matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()
            ?: return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "Unsupported range").apply { addHeader("Content-Range", "bytes */${item.size}") }
        if (offset >= item.size && (range != null || item.size != 0L)) return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "Invalid range").apply { addHeader("Content-Range", "bytes */${item.size}") }
        if (s.method != Method.HEAD && !downloads.tryAcquire()) return json(Response.Status.SERVICE_UNAVAILABLE,"Eight downloads are already active.")
        val stream = if (s.method == Method.HEAD) ByteArrayInputStream(byteArrayOf()) else try {
            val source=authorizedInput(store.download(item, client.id, offset),client)
            object : FilterInputStream(source) { var released=false;override fun close(){try{super.close()}finally{if(!released){released=true;downloads.release()}}} }
        } catch(e: Exception) { downloads.release();throw e }
        return newFixedLengthResponse(if (range == null) Response.Status.OK else Response.Status.PARTIAL_CONTENT,
            if (preview) item.mime else "application/octet-stream", stream, item.size - offset).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("Content-Disposition", "${if (preview) "inline" else "attachment"}; filename=\"download\"; filename*=UTF-8''${URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")}")
            item.sha256?.let { addHeader("X-Content-SHA256",it) }
            if (range != null) addHeader("Content-Range", "bytes $offset-${item.size - 1}/${item.size}")
            addHeader("Content-Security-Policy", "default-src 'none'; sandbox")
        }
    }
    private fun events(client: Client): Response {
        if (!feeds.tryAcquire()) return json(Response.Status.SERVICE_UNAVAILABLE, "Too many live connections.")
        val input = object : InputStream() {
            var pending = ByteArrayInputStream("retry: 2000\n\n".toByteArray())
            var version = -1L
            @Volatile var closed = false
            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (closed || !pairing.valid(client)) return -1
                if (pending.available() == 0) {
                    synchronized(store.events) {
                        if (version == store.version.get()) try { store.events.wait(15_000) } catch (_: InterruptedException) { return -1 }
                    }
                    if (closed || !pairing.valid(client)) return -1
                    val next = store.version.get()
                    val message = if (version == next) ": heartbeat\n\n" else "data: $next\n\n"
                    version = next
                    pending = ByteArrayInputStream(message.toByteArray())
                }
                return pending.read(b, off, len)
            }
            override fun close() { if (!closed) { closed = true; feeds.release(); synchronized(store.events) { store.events.notifyAll() } } }
        }
        return newChunkedResponse(Response.Status.OK, "text/event-stream", input).apply { addHeader("X-Accel-Buffering", "no") }
    }
    fun revoke(clientId: String) { pairing.revoke(clientId); closeOwner(clientId); store.cancelOwner(clientId); store.changed() }
    private fun authorizedInput(input: InputStream, client: Client): InputStream = object : FilterInputStream(input) {
        override fun read(): Int { if(!pairing.valid(client))throw AuthorizationRevoked();return super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { if(!pairing.valid(client))throw AuthorizationRevoked();return super.read(b,off,len) }
    }
    companion object {
        fun isLocal(address: String): Boolean = runCatching {
            val a = InetAddress.getByName(address)
            a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || (a.address.size == 16 && (a.address[0].toInt() and 0xfe) == 0xfc)
        }.getOrDefault(false)
    }
}
