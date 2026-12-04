package dev.localshare.core

import fi.iki.elonen.NanoHTTPD
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Limits transport resource lifetime before application authentication is reached. */
open class DefendedServer(address: String, port: Int) : NanoHTTPD(address, port) {
    private val pending = LinkedHashMap<Socket, Long>()
    private val sockets = ConcurrentHashMap<ClientHandler, Socket>()
    private val owners = ConcurrentHashMap<Socket, String>()
    private val current = ThreadLocal<Socket>()
    private val accepted = ConcurrentHashMap<Socket, Long>()
    private val deadlines = ConcurrentHashMap<Socket, Long>()
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "localshare-deadlines").apply { isDaemon = true } }
    init {
        setAsyncRunner(object : AsyncRunner {
            val pool = ThreadPoolExecutor(32,32,30,TimeUnit.SECONDS,ArrayBlockingQueue(16),ThreadFactory { r -> Thread(r,"localshare-http").apply { isDaemon=true } }).apply { allowCoreThreadTimeOut(true) }
            override fun exec(code: ClientHandler) {
                try { pool.execute {
                    current.set(sockets[code])
                    try { code.run() } finally { current.remove() }
                } } catch (_: RejectedExecutionException) { code.close(); closed(code) }
            }
            override fun closed(code: ClientHandler) {
                sockets.remove(code)?.let { socket -> synchronized(pending) { pending.remove(socket) }; owners.remove(socket); accepted.remove(socket); deadlines.remove(socket) }
            }
            override fun closeAll() { sockets.keys.toList().forEach { it.close(); closed(it) }; pool.shutdownNow() }
        })
        watchdog.scheduleAtFixedRate({
            val time=System.nanoTime()
            val expired=synchronized(pending) { pending.filterValues { time-it>HEADER_NANOS }.keys.toList() }
            expired.forEach { runCatching { it.close() } }
            deadlines.filterValues { time>it }.keys.forEach { runCatching { it.close() } }
        },100,100,TimeUnit.MILLISECONDS)
    }
    protected fun limitBodyRead(length: Long, anonymous: Boolean) {
        current.get()?.let { socket ->
            val now=System.nanoTime()
            deadlines[socket]=now+TimeUnit.MILLISECONDS.toNanos(5000+(length*1000/65536).coerceAtMost(25_000))
            if(anonymous) synchronized(pending) {
                if(pending.size>=16)pending.keys.firstOrNull()?.let { old -> pending.remove(old);runCatching{old.close()} }
                pending[socket]=now
            }
        }
    }
    protected fun finishBodyRead() { current.get()?.let { socket -> synchronized(pending){pending.remove(socket)};deadlines[socket]=System.nanoTime()+MAX_REQUEST_NANOS } }
    protected fun identifyOwner(owner: String) { current.get()?.let { owners[it]=owner } }
    fun closeOwner(owner: String) { owners.filterValues { it==owner }.keys.forEach { runCatching { it.close() } } }
    override fun createClientHandler(socket: Socket, input: InputStream): ClientHandler {
        val time=System.nanoTime()
        val evicted=synchronized(pending) {
            // Preempt an old unauthenticated header reader rather than refusing a fresh client sharing its IP.
            val old=if(pending.size>=16) pending.keys.firstOrNull() else null
            old?.let { pending.remove(it) }; pending[socket]=time;old
        }
        evicted?.let { runCatching { it.close() } }
        accepted[socket]=time
        deadlines[socket]=time+MAX_REQUEST_NANOS
        val complete=AtomicBoolean(false)
        val guarded=object : FilterInputStream(input) {
            var bytes=0;var ending=0
            fun scan(buffer: ByteArray, offset: Int, count: Int) {
                if(complete.get())return
                for(i in offset until offset+count) {
                    if(++bytes>8192)throw IOException("Header limit exceeded")
                    val b=buffer[i].toInt() and 255
                    ending=when { ending==0 && b==13 -> 1; ending==1 && b==10 -> 2; ending==2 && b==13 -> 3; ending==3 && b==10 -> 4; b==13 -> 1; else -> 0 }
                    if(ending==4) { complete.set(true);synchronized(pending){pending.remove(socket)};return }
                }
            }
            override fun read(): Int { val buffer=ByteArray(1);return if(read(buffer,0,1)<0)-1 else buffer[0].toInt() and 255 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if(len==0)return 0
                if(!complete.get() && System.nanoTime()-time>HEADER_NANOS)throw IOException("Header deadline exceeded")
                val count=super.read(b,off,len)
                if(count>0)scan(b,off,count)
                return count
            }
            override fun close() { synchronized(pending){pending.remove(socket)};super.close() }
        }
        return super.createClientHandler(socket,guarded).also { sockets[it]=socket }
    }
    override fun stop() { watchdog.shutdownNow();super.stop() }
    companion object {
        private val HEADER_NANOS=TimeUnit.SECONDS.toNanos(5)
        private val MAX_REQUEST_NANOS=TimeUnit.HOURS.toNanos(6)
    }
}
