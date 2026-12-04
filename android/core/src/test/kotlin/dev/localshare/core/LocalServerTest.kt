package dev.localshare.core

import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class LocalServerTest {
    private lateinit var directory: File
    private lateinit var store: ShareStore
    private lateinit var pairing: Pairing
    private lateinit var server: LocalServer
    private var cookie = ""
    private var csrf = ""
    private lateinit var root: String
    @Before fun setup() {
        directory = Files.createTempDirectory("localshare-test").toFile()
        store = ShareStore(directory); pairing = Pairing()
        server = LocalServer(0, store, pairing, { setOf("127.0.0.1") }, { ByteArrayInputStream("offline asset".toByteArray()) })
        server.start(2000, true); root = "http://127.0.0.1:${server.listeningPort}"
    }
    @After fun cleanup() { server.stop(); directory.deleteRecursively() }
    data class Result(val status: Int, val body: ByteArray, val headers: Map<String?, List<String>>) {
        fun json() = JSONObject(String(body))
    }
    private fun request(path: String, method: String = "GET", body: ByteArray? = null, headers: Map<String,String> = emptyMap(), auth: Boolean = true): Result {
        val c = URL(root + path).openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 5000; c.requestMethod = method
        if (auth && cookie.isNotEmpty()) c.setRequestProperty("Cookie", cookie)
        if (auth && method != "GET") c.setRequestProperty("X-CSRF-Token", csrf)
        headers.forEach(c::setRequestProperty)
        if (body != null) { c.doOutput = true; c.setFixedLengthStreamingMode(body.size); c.outputStream.use { it.write(body) } }
        val status = c.responseCode
        val bytes = (if (status >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() } ?: byteArrayOf()
        val result = Result(status, bytes, c.headerFields); c.disconnect(); return result
    }
    private fun pair() {
        val result = request("/api/pair", "POST", JSONObject().put("code", pairing.pin).put("name", "Test computer").toString().toByteArray(), mapOf("X-LocalShare" to "1"), false)
        assertEquals(200, result.status)
        cookie = result.headers.entries.first { it.key.equals("Set-Cookie",true) }.value.first().substringBefore(';')
        csrf = result.json().getString("csrf")
    }
    @Test fun authenticationOriginCsrfAndHostAreEnforced() {
        assertEquals(200, request("/").status)
        assertEquals(401, request("/api/state").status)
        assertEquals(403, request("/api/pair", "POST", "{}".toByteArray()).status)
        pair()
        assertEquals(200, request("/api/state").status)
        assertEquals(403, request("/api/text", "POST", "bad".toByteArray(), mapOf("X-CSRF-Token" to "bad")).status)
        // HttpURLConnection silently strips Origin on some JDKs; send the security case over a raw socket.
        val originResult = Socket("127.0.0.1", server.listeningPort).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().write(("POST /api/text HTTP/1.1\r\nHost: 127.0.0.1:${server.listeningPort}\r\nCookie: $cookie\r\nX-CSRF-Token: $csrf\r\nOrigin: http://evil.example\r\nContent-Length: 3\r\n\r\nbad").toByteArray())
            socket.getInputStream().bufferedReader().readLine()
        }
        assertTrue(originResult.contains("403"))
        val raw = Socket("127.0.0.1", server.listeningPort).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: attacker.example:${server.listeningPort}\r\n\r\n".toByteArray())
            socket.getInputStream().bufferedReader().readLine()
        }
        assertTrue(raw.contains("403")); assertTrue(store.items.value.isEmpty())
    }
    @Test fun pairingRateLimitAndRevocation() {
        repeat(10) { assertNull(pairing.pair("bad", "Attacker", "127.0.0.1")) }
        assertNull(pairing.pair(pairing.pin, "Browser", "127.0.0.1"))
        pairing = Pairing()
        val client = pairing.pair(pairing.token, "Browser", "127.0.0.1")!!
        assertNotNull(pairing.authenticate("localshare=${client.secret}"))
        pairing.revoke(client.id)
        assertNull(pairing.authenticate("localshare=${client.secret}"))
    }
    @Test fun textIsStoredAsDataAndHistorySurvivesRestart() {
        pair()
        val text = "<script>alert('xss')</script>\nhttps://example.test/ 🦊"
        assertEquals(200, request("/api/text", "POST", text.toByteArray()).status)
        val item = store.items.value.single()
        assertEquals(text, request("/api/state").json().getJSONArray("items").getJSONObject(0).getString("text"))
        assertEquals(text, ShareStore(directory).items.value.single().text)
        assertEquals(200, request("/api/items/${item.id}", "DELETE").status)
        assertTrue(ShareStore(directory).items.value.isEmpty())
    }
    @Test fun binaryRoundTripRangeAndArchivePreserveBytes() {
        pair()
        val bytes = ByteArray(4 * 1024 * 1024) { (it * 31).toByte() }
        val upload = request("/api/upload?name=photo.png", "PUT", bytes, mapOf("Content-Type" to "image/png"))
        assertEquals(200, upload.status)
        val id = upload.json().getString("id")
        val downloaded = request("/api/file/$id")
        assertEquals(200, downloaded.status); assertArrayEquals(hash(bytes), hash(downloaded.body))
        val ranged = request("/api/file/$id", headers = mapOf("Range" to "bytes=3145728-"))
        assertEquals(206, ranged.status); assertArrayEquals(bytes.copyOfRange(3145728,bytes.size), ranged.body)
        assertEquals(416, request("/api/file/$id", headers = mapOf("Range" to "bytes=999999999-")).status)
        val empty = request("/api/upload?name=empty.bin", "PUT", byteArrayOf()).json().getString("id")
        assertEquals(0,request("/api/file/$empty").body.size)
        assertEquals(416,request("/api/file/$empty", headers = mapOf("Range" to "bytes=0-")).status)
        val archive = request("/api/archive?ids=$id")
        assertEquals(200, archive.status)
        ZipInputStream(ByteArrayInputStream(archive.body)).use { zip -> assertEquals("1-photo.png",zip.nextEntry.name); assertArrayEquals(hash(bytes),hash(zip.readBytes())) }
        // A missing/deleted source must interrupt the response, not silently produce a successful incomplete ZIP.
        store.file(store.find(id)!!).delete()
        try { request("/api/archive?ids=$id"); fail("Incomplete ZIP must not look successful") } catch (_: IOException) {}
    }
    @Test fun pathTraversalAndActiveContentCannotBeServedAsHtml() {
        pair()
        val result = request("/api/upload?name=..%2F..%2Fevil.svg", "PUT", "<svg onload='alert(1)'/>".toByteArray(), mapOf("Content-Type" to "image/svg+xml"))
        assertEquals(200,result.status); assertEquals("evil.svg",result.json().getString("name"))
        val response = request("/api/file/${result.json().getString("id")}?preview=1")
        assertTrue(response.headers.entries.first { it.key.equals("Content-Type",true) }.value.first().startsWith("application/octet-stream"))
        assertTrue(response.headers.entries.first { it.key.equals("Content-Disposition",true) }.value.first().startsWith("attachment"))
        assertEquals(400,request("/api/file/..%2F..%2Findex.json").status)
        assertEquals(404,request("/index.json").status)
    }
    @Test fun limitsRejectOversizedBodiesBeforeReading() {
        pair()
        try { server.tempFileManagerFactory.create().createTempFile("unused"); fail("Automatic temporary-file parsing must stay disabled") } catch (_: IOException) {}
        val result = Socket("127.0.0.1", server.listeningPort).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().write(("PUT /api/upload HTTP/1.1\r\nHost: 127.0.0.1:${server.listeningPort}\r\nCookie: $cookie\r\nX-CSRF-Token: $csrf\r\nContent-Length: ${ShareStore.MAX_FILE + 1}\r\nConnection: close\r\n\r\n").toByteArray())
            socket.getInputStream().bufferedReader().readLine()
        }
        assertTrue(result.contains("400")); assertTrue(store.items.value.isEmpty())
    }
    @Test fun eventStreamNotifiesAndStopsAfterRevocation() {
        pair()
        val c = URL("$root/api/events").openConnection() as HttpURLConnection
        c.setRequestProperty("Cookie", cookie); c.readTimeout = 4000
        val input = c.inputStream.bufferedReader()
        assertEquals("retry: 2000",input.readLine()); input.readLine()
        assertTrue(input.readLine().startsWith("data: ")); input.readLine()
        store.addText("Instant update", "Phone")
        assertTrue(input.readLine().startsWith("data: ")); input.readLine()
        pairing.revoke(pairing.list().single().id); store.changed()
        assertNull(input.readLine()); c.disconnect()
        assertEquals(401,request("/api/state").status)
    }
    @Test fun interruptedAndCancelledUploadsLeaveNoPartialFiles() {
        try { store.receive(ByteArrayInputStream(byteArrayOf(1,2)), "bad", "text/plain",100,"phone","Phone"); fail() } catch (_: EOFException) {}
        assertTrue(store.items.value.isEmpty()); assertTrue(directory.listFiles()!!.none { it.extension == "part" || it.extension == "bin" })
        val id = UUID.randomUUID().toString()
        val stream = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { store.cancel(id); return minOf(len,10) }
        }
        try { store.receive(stream,"cancelled","application/octet-stream",100,"phone","Phone",id); fail() } catch (_: InterruptedIOException) {}
        assertEquals("cancelled",store.transfers.value.first().state)
        assertTrue(directory.listFiles()!!.none { it.extension == "part" || it.extension == "bin" })
    }
    @Test fun largeTransferUsesFixedBufferAndConcurrentMetadataRemainsValid() {
        var maximumRead = 0; var left = 64L * 1024 * 1024
        val input = object : InputStream() {
            override fun read(): Int = error("Bulk reads required")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                maximumRead = maxOf(maximumRead,len)
                if (left == 0L) return -1
                val n = minOf(left,len.toLong()).toInt(); java.util.Arrays.fill(b,off,off+n,42.toByte()); left -= n; return n
            }
        }
        val start = System.nanoTime()
        val item = store.receive(input,"large.bin","application/octet-stream",64L * 1024 * 1024,"phone","Phone")
        val elapsed = (System.nanoTime() - start) / 1e9
        assertEquals(65536,maximumRead); assertEquals(64L*1024*1024,store.file(item).length())
        println("STREAM_BENCHMARK: bytes=${item.size}, buffer=$maximumRead, seconds=$elapsed, MiB_per_second=${64/elapsed}")
        val pool = Executors.newFixedThreadPool(4)
        val tasks = (1..16).map { pool.submit { store.addText("Concurrent $it", "Phone") } }
        tasks.forEach { it.get(10,TimeUnit.SECONDS) }; pool.shutdown()
        assertEquals(17,ShareStore(directory).items.value.size)
    }
    @Test fun localAddressPolicyAndCorruptIndexRecovery() {
        listOf("127.0.0.1","192.168.1.1","10.1.2.3","172.16.0.1","169.254.1.1","fd00::1").forEach { assertTrue(it,LocalServer.isLocal(it)) }
        listOf("8.8.8.8","1.1.1.1","172.32.0.1").forEach { assertFalse(it,LocalServer.isLocal(it)) }
        val item = store.receive(ByteArrayInputStream(byteArrayOf(42)),"original","application/octet-stream",1,"phone","Phone")
        File(directory,"index.json").writeText("broken")
        val recovered = ShareStore(directory)
        assertNotNull(recovered.recoveryNotice); assertTrue(store.file(item).exists())
        assertTrue(directory.listFiles()!!.any { it.name.startsWith("index.corrupt-") })
    }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
}
