package dev.localshare.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

const val HOST_OWNER = "host"

data class ShareItem(
    val id: String, val name: String, val mime: String, val size: Long,
    val created: Long, val source: String, val text: String? = null,
    val ownerId: String = HOST_OWNER, val reference: String? = null,
    val sha256: String? = null, val textStored: Boolean = false
) {
    /** Public metadata deliberately excludes filesystem paths and content URI references. */
    fun json(viewerId: String? = null) = JSONObject().put("id", id).put("name", name).put("mime", mime)
        .put("size", size).put("created", created).put("source", source).put("text", text ?: JSONObject.NULL)
        .put("textTruncated", text != null && size > text.toByteArray(Charsets.UTF_8).size)
        .put("sha256", sha256 ?: JSONObject.NULL).put("referenced", reference != null)
        .put("canDelete", viewerId == HOST_OWNER || viewerId != null && viewerId == ownerId)

    internal fun storedJson() = json().put("ownerId", ownerId).put("reference", reference ?: JSONObject.NULL)
        .put("textStored", textStored)

    companion object {
        fun from(j: JSONObject) = ShareItem(j.getString("id"), j.getString("name"), j.getString("mime"),
            j.getLong("size"), j.getLong("created"), j.getString("source"),
            if (j.isNull("text")) null else j.getString("text"), j.optString("ownerId", HOST_OWNER).let { if (it == "phone") HOST_OWNER else it },
            if (j.isNull("reference")) null else j.optString("reference").takeIf { it.isNotBlank() },
            if (j.isNull("sha256")) null else j.optString("sha256").takeIf { it.matches(Regex("[a-f0-9]{64}")) },
            j.optBoolean("textStored", false))
    }
}

data class Transfer(val id: String, val name: String, val total: Long, val owner: String,
    val direction: String, val started: Long = System.currentTimeMillis(), val done: Long = 0,
    val state: String = "transferring") {
    fun json(): JSONObject {
        val speed = done * 1000 / (System.currentTimeMillis() - started).coerceAtLeast(1)
        return JSONObject().put("id", id).put("name", name).put("total", total).put("done", done)
            .put("direction", direction).put("state", state).put("speed", speed)
            .put("remainingSeconds", if (total >= 0 && speed > 0) ((total - done).coerceAtLeast(0) + speed - 1) / speed else JSONObject.NULL)
    }
}

data class StoragePolicy(
    val workspaceQuotaBytes: Long = 20L * 1024 * 1024 * 1024,
    val clientQuotaBytes: Long = 10L * 1024 * 1024 * 1024,
    val minimumFreeBytes: Long = 256L * 1024 * 1024,
    val maxItems: Int = 1000
) {
    init { require(workspaceQuotaBytes > 0 && clientQuotaBytes > 0 && minimumFreeBytes >= 0 && maxItems in 1..1000) }
}

data class StorageStatus(val availableBytes: Long, val managedBytes: Long, val reservedBytes: Long,
    val quotaBytes: Long, val minimumFreeBytes: Long) {
    fun json() = JSONObject().put("availableBytes", availableBytes).put("managedBytes", managedBytes)
        .put("reservedBytes", reservedBytes).put("quotaBytes", quotaBytes).put("minimumFreeBytes", minimumFreeBytes)
}

class ShareStore(
    val directory: File,
    private val referenceOpener: ((String, Long) -> InputStream)? = null,
    val policy: StoragePolicy = StoragePolicy(),
    private val usableSpace: () -> Long = { directory.usableSpace },
    private val referenceSize: ((String) -> Long?)? = null,
    private val onReferenceReleased: (String) -> Unit = {},
    // Called under the store lock. A new platform grant may return rollback for failed publication.
    private val acquireReference: (String) -> (() -> Unit)? = { null }
) {
    private val lock = Any()
    private val mutableItems = MutableStateFlow<List<ShareItem>>(emptyList())
    val items = mutableItems.asStateFlow()
    private val mutableTransfers = MutableStateFlow<List<Transfer>>(emptyList())
    val transfers = mutableTransfers.asStateFlow()
    private val mutableStorage = MutableStateFlow(StorageStatus(0, 0, 0, policy.workspaceQuotaBytes, policy.minimumFreeBytes))
    val storage = mutableStorage.asStateFlow()
    private val cancellations = ConcurrentHashMap<String, AtomicBoolean>()
    private val streams = ConcurrentHashMap<String, Closeable>()
    private val activeIds = mutableSetOf<String>()
    private data class Reservation(val owner: String, var total: Long, var remaining: Long, val unknown: Boolean, val generation: Long)
    private val reservations = mutableMapOf<String, Reservation>()
    private var freeEstimate = 0L
    private var freeCheckedAt = 0L
    private var bytesSinceSpaceCheck = 0L
    private var managedBytes = 0L
    private var generation = 0L
    val version = AtomicLong(0)
    val events = Object()
    var recoveryNotice: String? = null; private set

    init {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create private workspace." }
        runCatching { Files.setPosixFilePermissions(directory.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
        val index = File(directory, "index.json")
        var migrate = false
        if (index.exists()) try {
            // Legacy inline text can be JSON-escaped up to six times its original size.
            require(index.length() <= 64L * 1024 * 1024)
            val array = JSONArray(index.readText(Charsets.UTF_8))
            require(array.length() <= policy.maxItems)
            mutableItems.value = (0 until array.length()).mapNotNull { n ->
                val old = ShareItem.from(array.getJSONObject(n))
                if (!validId(old.id)) null
                else if (old.text != null && !old.textStored) {
                    val bytes = old.text.toByteArray(Charsets.UTF_8)
                    require(bytes.size <= MAX_TEXT)
                    val destination = File(directory, "${old.id}.txt")
                    // Inline legacy metadata is authoritative until its migration commits.
                    // A previous crash may have left an incomplete destination file.
                    val migrating = File(directory, "${old.id}.part")
                    FileOutputStream(migrating).use { it.write(bytes); it.fd.sync() }
                    Files.move(migrating.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    migrate = true
                    old.copy(text = preview(old.text), size = bytes.size.toLong(), textStored = true, sha256 = digest(bytes))
                } else if (old.reference != null || file(old).isFile) old else null
            }
        } catch (_: Exception) {
            val recovered = File(directory, "index.corrupt-${System.currentTimeMillis()}")
            Files.move(index.toPath(), recovered.toPath(), StandardCopyOption.REPLACE_EXISTING)
            File(directory, "recovery.pending").writeText("Preserved unindexed workspace copies for manual recovery.\n")
            mutableItems.value = emptyList()
            recoveryNotice = "The history index was damaged. Original workspace copies and the index were preserved for recovery."
        }
        synchronized(lock) {
            File(directory, "index.tmp").delete()
            cleanupUnusedLocked()
            if (migrate || !index.exists()) persist(items.value)
            refreshStorageLocked()
        }
    }

    fun changed() { version.incrementAndGet(); synchronized(events) { events.notifyAll() } }
    fun file(item: ShareItem): File {
        require(item.reference == null) { "This item references an original source; use openItem instead." }
        require(validId(item.id))
        return File(directory, "${item.id}.${if (item.text != null) "txt" else "bin"}")
    }
    fun find(id: String) = items.value.firstOrNull { it.id == id }
    fun canDelete(id: String, ownerId: String) = find(id)?.let { normalizeOwner(ownerId) == HOST_OWNER || it.ownerId == normalizeOwner(ownerId) } ?: false
    fun storageJson(): JSONObject = synchronized(lock) { refreshStorageLocked(); storage.value.json() }
    fun snapshot(owner: String? = null, page: Int = 0, pageSize: Int = 100): JSONObject {
        require(page >= 0 && pageSize in 1..100)
        val snapshot = items.value
        val offset = (page.toLong() * pageSize).coerceAtMost(snapshot.size.toLong()).toInt()
        return JSONObject().put("items", JSONArray(snapshot.drop(offset).take(pageSize).map { it.json(owner) }))
            .put("totalItems", snapshot.size).put("page", page).put("pageSize", pageSize)
            .put("hasMore", offset + pageSize < snapshot.size)
            .put("transfers", JSONArray(transfers.value.map { it.json().put("canCancel", owner == HOST_OWNER || it.owner == owner) }))
            .put("storage", storage.value.json())
    }

    private fun persist(next: List<ShareItem>) {
        val temp = File(directory, "index.tmp")
        FileOutputStream(temp).use { it.write(JSONArray(next.map { item -> item.storedJson() }).toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
        Files.move(temp.toPath(), File(directory, "index.json").toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        mutableItems.value = next
        changed()
    }

    private fun appendLocked(item: ShareItem) {
        require(items.value.size < policy.maxItems) { "History is full. Delete some items first." }
        require(items.value.filter { it.text != null }.sumOf { it.size } + (if (item.text != null) item.size else 0) <= MAX_TOTAL_TEXT) { "Text history is full. Delete some text first." }
        persist(listOf(item) + items.value)
    }

    fun addText(text: String, source: String, ownerId: String = HOST_OWNER,
        commitGate: ((() -> Unit) -> Unit) = { it() }): ShareItem {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(text.isNotBlank() && bytes.size <= MAX_TEXT) { "Text must be between 1 byte and 1 MiB." }
        val id = UUID.randomUUID().toString()
        val owner = normalizeOwner(ownerId)
        val part = File(directory, "$id.part")
        val destination = File(directory, "$id.txt")
        reserve(id, owner, bytes.size.toLong(), id)
        var result: ShareItem? = null
        try {
            FileOutputStream(part).use { it.write(bytes); wrote(id, bytes.size.toLong()); it.fd.sync() }
            synchronized(lock) { commitGate {
                check(reservations[id]?.generation == generation) { "Workspace was cleared before this content was committed." }
                val item = ShareItem(id, "Text", "text/plain", bytes.size.toLong(), System.currentTimeMillis(), source,
                    preview(text), owner, sha256 = digest(bytes), textStored = true)
                check(part.renameTo(destination)) { "Could not finalize text." }
                appendLocked(item)
                reservations.remove(id)
                managedBytes += item.size
                result = item
            } }
            return result ?: throw IOException("Text commit was not authorized.")
        } catch (e: Exception) { part.delete(); destination.delete(); throw e }
        finally { release(id, id) }
    }

    /** References are host-only, retained outside the public JSON representation, and never deleted as originals. */
    fun addReference(reference: String, name: String, mime: String, length: Long, source: String,
        ownerId: String = HOST_OWNER): ShareItem = synchronized(lock) {
        require(normalizeOwner(ownerId) == HOST_OWNER) { "Only the host can import original source references." }
        require(reference.isNotBlank() && length in 0..MAX_FILE && referenceOpener != null)
        require(freeBytesLocked() - reservations.values.sumOf { it.remaining } >= policy.minimumFreeBytes + METADATA_RESERVE) { "Not enough free storage for workspace metadata." }
        val item = ShareItem(UUID.randomUUID().toString(), safeName(name), safeMime(mime), length, System.currentTimeMillis(), source,
            ownerId = HOST_OWNER, reference = reference)
        val rollback = acquireReference(reference)
        try { appendLocked(item) }
        catch (e: Exception) { rollback?.let { runCatching(it) }; throw e }
        refreshStorageLocked()
        item
    }

    fun readText(item: ShareItem): String {
        require(item.text != null && item.size <= MAX_TEXT)
        if (!item.textStored) return item.text
        val file = file(item)
        require(file.length() <= MAX_TEXT)
        return file.readText(Charsets.UTF_8)
    }

    fun openItem(item: ShareItem, offset: Long = 0): InputStream {
        require(offset >= 0 && offset <= item.size)
        val reference = item.reference
        if (reference != null) {
            val actualSize = referenceSize?.invoke(reference)
            if (actualSize != null && actualSize != item.size) throw IOException("The original file changed. Remove and share it again.")
            return referenceOpener?.invoke(reference, offset) ?: throw IOException("Original source is unavailable.")
        }
        return FileInputStream(file(item)).apply { try { channel.position(offset) } catch (e: Exception) { close(); throw e } }
    }

    fun checksum(item: ShareItem): String = openItem(item).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        digest.digest().hex()
    }

    /** Host API; callers serving clients must use deleteOwned after authentication. */
    fun delete(id: String) = deleteOwned(id, HOST_OWNER)
    fun deleteOwned(id: String, ownerId: String, commitGate: ((() -> Unit) -> Unit) = { it() }) = synchronized(lock) {
        val item = find(id) ?: return@synchronized
        require(canDelete(id, ownerId)) { "You can delete only your own content." }
        commitGate {
            persist(items.value.filterNot { it.id == id })
            if (item.reference == null) {
                val managed = file(item)
                val size = managed.length()
                if (managed.delete()) managedBytes = (managedBytes - size).coerceAtLeast(0)
            } else if (items.value.none { it.reference == item.reference }) runCatching { onReferenceReleased(item.reference) }
            cleanupUnusedLocked()
            refreshStorageLocked()
        }
    }

    /** Host-only workspace clearing; original referenced files are never removed. */
    fun clear() = synchronized(lock) {
        generation++
        cancelAll()
        val references = items.value.mapNotNull { it.reference }.distinct()
        persist(emptyList())
        File(directory, "recovery.pending").delete()
        directory.listFiles()?.filter { it.isFile && it.name.startsWith("index.corrupt-") }?.forEach { it.delete() }
        references.forEach { runCatching { onReferenceReleased(it) } }
        cleanupUnusedLocked()
        refreshStorageLocked()
    }

    fun cancel(id: String) { cancellations[id]?.set(true); runCatching { streams[id]?.close() }; changed() }
    fun cancelOwner(owner: String) { transfers.value.filter { it.owner == normalizeOwner(owner) && it.state == "transferring" }.forEach { cancel(it.id) } }
    fun cancelAll() { cancellations.keys.toList().forEach(::cancel) }
    private fun update(t: Transfer) = synchronized(lock) {
        val all = listOf(t) + transfers.value.filterNot { it.id == t.id }
        mutableTransfers.value = all.filter { it.state == "transferring" } + all.filter { it.state != "transferring" }.take(20)
        refreshStorageLocked()
        changed()
    }

    fun receive(input: InputStream, name: String, mime: String, length: Long, owner: String, source: String,
        transferId: String = UUID.randomUUID().toString(), expectedSha256: String? = null,
        commitGate: ((() -> Unit) -> Unit) = { it() }): ShareItem {
        require(length in -1..MAX_FILE && validId(transferId)) { "Invalid file size or transfer ID." }
        require(expectedSha256 == null || expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid SHA-256 digest." }
        require(cancellations.putIfAbsent(transferId, AtomicBoolean(false)) == null) { "Transfer ID already in use." }
        val flag = cancellations.getValue(transferId)
        val id = UUID.randomUUID().toString()
        val ownerId = normalizeOwner(owner)
        val part = File(directory, "$id.part")
        val destination = File(directory, "$id.bin")
        val t = Transfer(transferId, safeName(name), length, ownerId, "upload")
        var count = 0L; var last = 0L; var result: ShareItem? = null
        streams[transferId] = input
        try {
            reserve(transferId, ownerId, length, id)
            update(t)
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (length < 0 || count < length) {
                    if (flag.get()) throw InterruptedIOException("Transfer cancelled")
                    val wanted = if (length < 0) buffer.size else minOf(buffer.size.toLong(), length - count).toInt()
                    val n = input.read(buffer, 0, wanted)
                    if (n < 0) { if (length >= 0) throw EOFException("Connection interrupted"); break }
                    require(count + n <= MAX_FILE) { "Maximum file size is 10 GiB." }
                    beforeWrite(transferId, n.toLong())
                    output.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    count += n; wrote(transferId, n.toLong())
                    if (System.currentTimeMillis() - last >= 250) { last = System.currentTimeMillis(); update(t.copy(done = count)) }
                }
                if (flag.get()) throw InterruptedIOException("Transfer cancelled")
                output.fd.sync()
            }
            val checksum = digest.digest().hex()
            require(expectedSha256 == null || checksum.equals(expectedSha256, ignoreCase = true)) { "File integrity verification failed." }
            synchronized(lock) { commitGate {
                if (flag.get()) throw InterruptedIOException("Transfer cancelled")
                check(reservations[transferId]?.generation == generation) { "Workspace was cleared before this content was committed." }
                check(part.renameTo(destination)) { "Could not finalize file." }
                val item = ShareItem(id, safeName(name), safeMime(mime), count, System.currentTimeMillis(), source,
                    ownerId = ownerId, sha256 = checksum)
                appendLocked(item)
                reservations.remove(transferId)
                managedBytes += count
                result = item
            } }
            val item = result ?: throw IOException("File commit was not authorized.")
            update(t.copy(done = count, state = "complete"))
            return item
        } catch (e: Exception) {
            part.delete(); destination.delete()
            update(t.copy(done = count, state = if (flag.get()) "cancelled" else "failed"))
            throw e
        } finally { cancellations.remove(transferId); streams.remove(transferId); release(transferId, id) }
    }

    fun download(item: ShareItem, owner: String, offset: Long = 0, track: Boolean = true): InputStream {
        val input = openItem(item, offset)
        if (!track) return input
        val id = UUID.randomUUID().toString(); val flag = AtomicBoolean(false)
        cancellations[id] = flag
        val t = Transfer(id, item.name, item.size - offset, normalizeOwner(owner), "download")
        var count = 0L; var last = 0L
        val closed = AtomicBoolean(false)
        update(t)
        val wrapped = object : FilterInputStream(input) {
            override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (flag.get()) throw InterruptedIOException("Transfer cancelled")
                return super.read(b, off, len).also { n ->
                    if (n > 0) count += n
                    if (System.currentTimeMillis() - last >= 250) { last = System.currentTimeMillis(); update(t.copy(done = count)) }
                }
            }
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                try { super.close() } finally {
                    streams.remove(id); cancellations.remove(id)
                    update(t.copy(done = count, state = if (flag.get()) "cancelled" else if (count == t.total) "complete" else "interrupted"))
                    synchronized(lock) { cleanupUnusedLocked(); refreshStorageLocked() }
                }
            }
        }
        streams[id] = wrapped
        return wrapped
    }

    private fun reserve(key: String, owner: String, length: Long, id: String) = synchronized(lock) {
        cleanupUnusedLocked()
        val amount = length.coerceAtLeast(0)
        checkQuotaLocked(owner, amount)
        require(freeBytesLocked(force = true) - reservations.values.sumOf { it.remaining } >= policy.minimumFreeBytes + METADATA_RESERVE + amount) { "Not enough free storage." }
        check(reservations.put(key, Reservation(owner, amount, amount, length < 0, generation)) == null)
        activeIds.add(id)
        refreshStorageLocked()
    }

    private fun checkQuotaLocked(owner: String, extra: Long) {
        require(managedBytes + reservations.values.sumOf { it.total } + extra <= policy.workspaceQuotaBytes) { "Workspace storage quota exceeded." }
        if (owner != HOST_OWNER) require(items.value.filter { it.ownerId == owner && it.reference == null }.sumOf { it.size } +
            reservations.values.filter { it.owner == owner }.sumOf { it.total } + extra <= policy.clientQuotaBytes) { "Client storage quota exceeded." }
    }

    private fun beforeWrite(key: String, n: Long) = synchronized(lock) {
        val reservation = reservations.getValue(key)
        if (reservation.unknown) {
            checkQuotaLocked(reservation.owner, n)
            require(freeBytesLocked() - reservations.values.sumOf { it.remaining } >= policy.minimumFreeBytes + METADATA_RESERVE + n) { "Not enough free storage." }
            reservation.total += n; reservation.remaining += n
        } else {
            // Recheck headroom as other applications may consume disk after admission.
            require(freeBytesLocked() - reservations.values.sumOf { it.remaining } >= policy.minimumFreeBytes) { "Storage headroom was exhausted." }
        }
    }

    private fun wrote(key: String, n: Long) = synchronized(lock) {
        reservations.getValue(key).remaining = (reservations.getValue(key).remaining - n).coerceAtLeast(0)
        freeEstimate = (freeEstimate - n).coerceAtLeast(0)
        bytesSinceSpaceCheck += n
    }
    // Admission always checks the filesystem. Writes debit a conservative estimate between
    // bounded refreshes; the OS still reports ENOSPC if another process consumes the disk.
    private fun freeBytesLocked(force: Boolean = false): Long {
        val now = System.nanoTime()
        if (force || freeCheckedAt == 0L || now - freeCheckedAt >= 250_000_000L || bytesSinceSpaceCheck >= 4L * 1024 * 1024) {
            freeEstimate = usableSpace(); freeCheckedAt = now; bytesSinceSpaceCheck = 0
        }
        return freeEstimate
    }
    private fun release(key: String, id: String) = synchronized(lock) {
        reservations.remove(key); activeIds.remove(id)
        cleanupUnusedLocked(); refreshStorageLocked()
    }
    fun cleanupTemporaryFiles() = synchronized(lock) { cleanupUnusedLocked(); refreshStorageLocked() }
    private fun cleanupUnusedLocked() {
        freeCheckedAt = 0L
        val liveIds = items.value.map { it.id }.toSet() + activeIds
        val recovering = File(directory, "recovery.pending").exists()
        directory.listFiles()?.forEach { candidate ->
            val id = candidate.name.substringBeforeLast('.')
            if (!validId(id) || id in activeIds) return@forEach
            if (candidate.extension == "part" || !recovering && candidate.extension in setOf("bin", "txt") && id !in liveIds) candidate.delete()
        }
        managedBytes = directory.listFiles()?.filter { it.isFile && it.extension in setOf("bin", "txt") && validId(it.name.substringBeforeLast('.')) }?.sumOf { it.length() } ?: 0
    }
    private fun refreshStorageLocked() {
        mutableStorage.value = StorageStatus(minOf((freeBytesLocked() - reservations.values.sumOf { it.remaining } - policy.minimumFreeBytes).coerceAtLeast(0), (policy.workspaceQuotaBytes - managedBytes - reservations.values.sumOf { it.total }).coerceAtLeast(0)),
            managedBytes, reservations.values.sumOf { it.total }, policy.workspaceQuotaBytes, policy.minimumFreeBytes)
    }

    companion object {
        const val MAX_TEXT = 1024 * 1024
        const val MAX_TOTAL_TEXT = 8L * 1024 * 1024
        const val MAX_FILE = 10L * 1024 * 1024 * 1024
        const val BUFFER_SIZE = 64 * 1024
        private const val METADATA_RESERVE = 4L * 1024 * 1024
        fun validId(id: String) = id.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
        fun safeName(name: String) = name.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it != '\u007f' }.take(180).ifBlank { "File" }
        fun safeMime(mime: String) = mime.takeIf { it.matches(Regex("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+")) } ?: "application/octet-stream"
        private fun normalizeOwner(owner: String) = if (owner == "phone" || owner == HOST_OWNER) HOST_OWNER else owner
        private fun preview(text: String) = text.substring(0, text.offsetByCodePoints(0, minOf(512, text.codePointCount(0, text.length))))
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}
