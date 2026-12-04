package dev.localshare.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ShareStoreHardeningTest {
    private lateinit var directory: File
    @Before fun setup() { directory = Files.createTempDirectory("localshare-storage-test").toFile() }
    @After fun cleanup() { directory.deleteRecursively() }
    private fun store(policy: StoragePolicy = StoragePolicy()) = ShareStore(directory, policy = policy)
    private fun bytes(value: String) = value.toByteArray(Charsets.UTF_8)

    @Test fun legacyInlineTextMigratesToBoundedPreviewAndPrivatePayload() {
        val id = UUID.randomUUID().toString()
        val original = "\u0000".repeat(5000) + "Complete original text"
        File(directory, "index.json").writeText(JSONArray().put(JSONObject().put("id",id).put("name","Text")
            .put("mime","text/plain").put("size",bytes(original).size).put("created",1).put("source","Phone").put("text",original)).toString())
        val store = store()
        val item = store.items.value.single()
        assertEquals(HOST_OWNER,item.ownerId)
        assertTrue(item.textStored);assertTrue(item.text!!.length <= 512)
        assertEquals(original,store.readText(item));assertTrue(File(directory,"$id.txt").isFile)
        assertTrue(File(directory,"index.json").length() < 5000)
        assertEquals(original,ShareStore(directory).readText(item))
    }

    @Test fun ownerChecksSurviveRestartAndDoNotExposePrivateOwnershipReferences() {
        val store = store()
        val host = store.addText("Host data","Phone")
        val alice = store.addText("Alice data","Alice","alice")
        val bob = store.addText("Bob data","Bob","bob")
        assertFalse(store.canDelete(host.id,"alice"));assertFalse(store.canDelete(bob.id,"alice"));assertTrue(store.canDelete(alice.id,"alice"))
        try { store.deleteOwned(bob.id,"alice");fail() } catch (_: IllegalArgumentException) {}
        assertNotNull(store.find(bob.id));assertTrue(store.canDelete(bob.id,HOST_OWNER))
        store.deleteOwned(alice.id,"alice")
        val reloaded = ShareStore(directory)
        assertEquals("bob",reloaded.find(bob.id)!!.ownerId)
        assertFalse(reloaded.snapshot("alice").toString().contains("reference" + "\":\""))
        assertFalse(reloaded.find(bob.id)!!.json("alice").getBoolean("canDelete"))
        assertTrue(reloaded.find(bob.id)!!.json("bob").getBoolean("canDelete"))
    }

    @Test fun originalReferenceIsNotCopiedOrDeletedAndGrantReleasesOnlyAtLastReference() {
        val original = File(directory.parentFile,"${directory.name}-original.bin").apply { writeBytes(ByteArray(16){it.toByte()}) }
        val released = AtomicInteger()
        try {
            val store = ShareStore(directory, referenceOpener = { _, offset -> original.inputStream().apply { channel.position(offset) } },
                referenceSize = { original.length() }, onReferenceReleased = { released.incrementAndGet() })
            val first = store.addReference(original.path,"same.bin","application/octet-stream",16,"Phone")
            val second = store.addReference(original.path,"same.bin","application/octet-stream",16,"Phone")
            assertEquals(0,store.storage.value.managedBytes)
            assertTrue(directory.listFiles()!!.none { it.extension=="bin" })
            assertFalse(first.json(HOST_OWNER).toString().contains(original.path))
            assertFalse(first.json(HOST_OWNER).has("reference"))
            assertArrayEquals(ByteArray(8){(it+8).toByte()},store.openItem(first,8).use { it.readBytes() })
            store.delete(first.id);assertEquals(0,released.get());assertTrue(original.exists())
            store.delete(second.id);assertEquals(1,released.get());assertTrue(original.exists());assertEquals(16,original.length())
            try { store.addReference(original.path,"bad","application/octet-stream",16,"Alice","alice");fail() } catch (_: IllegalArgumentException) {}
        } finally { original.delete() }
    }

    @Test fun referenceUsesLongOffsetsAboveFourGiBWithoutAllocatingTheFile() {
        val observed = AtomicLong(-1)
        val length = ShareStore.MAX_FILE
        val store = ShareStore(directory, referenceOpener = { _, offset ->
            observed.set(offset)
            object : InputStream() { var left = length-offset; override fun read(): Int = if (left-- > 0) 42 else -1 }
        }, referenceSize = { length })
        val item = store.addReference("virtual:ten-gib","large.bin","application/octet-stream",length,"Host")
        assertEquals(length,item.json().getLong("size"))
        assertArrayEquals(byteArrayOf(42,42,42),store.download(item,HOST_OWNER,length-3).use { it.readBytes() })
        assertEquals(length-3,observed.get());assertEquals(0,store.storage.value.managedBytes)
        println("VIRTUAL_LARGE_SOURCE: 10 GiB logical size and >4 GiB offset verified; no physical 10 GiB file was created.")
    }

    @Test fun concurrentKnownUploadsReserveStorageBeforeReadingAndKeepActivePart() {
        val policy = StoragePolicy(workspaceQuotaBytes=100L*1024*1024,clientQuotaBytes=100L*1024*1024,minimumFreeBytes=5L*1024*1024)
        val store = ShareStore(directory,policy=policy,usableSpace={10L*1024*1024})
        val entered = CountDownLatch(1);val continueRead=CountDownLatch(1);var left=800*1024
        val input = object : InputStream() {
            override fun read(): Int = error("Bulk read expected")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                entered.countDown();assertTrue(continueRead.await(3,TimeUnit.SECONDS))
                if(left==0)return -1
                val count=minOf(left,len);left-=count;return count
            }
        }
        val pool=Executors.newSingleThreadExecutor()
        try {
            val first=pool.submit<ShareItem> { store.receive(input,"one.bin","application/octet-stream",800L*1024,"alice","Alice") }
            assertTrue(entered.await(2,TimeUnit.SECONDS));assertEquals(800L*1024,store.storage.value.reservedBytes)
            store.cleanupTemporaryFiles();assertTrue(directory.listFiles()!!.any { it.extension=="part" })
            var read=false
            val second=object:InputStream(){override fun read():Int { read=true;return -1 }}
            try { store.receive(second,"two.bin","application/octet-stream",400L*1024,"bob","Bob");fail() } catch (_: IllegalArgumentException) {}
            assertFalse(read)
            continueRead.countDown();assertEquals(800L*1024,first.get(3,TimeUnit.SECONDS).size)
            assertEquals(0,store.storage.value.reservedBytes)
            assertTrue(directory.listFiles()!!.none { it.extension=="part" })
        } finally { continueRead.countDown();pool.shutdownNow() }
    }

    @Test fun clientQuotaAndIntegrityFailureHaveNoUnindexedCopies() {
        val store=store(StoragePolicy(workspaceQuotaBytes=1000,clientQuotaBytes=8,minimumFreeBytes=0))
        try { store.receive(ByteArrayInputStream(ByteArray(9)),"too-big","application/octet-stream",9,"alice","Alice");fail() } catch (_: IllegalArgumentException) {}
        assertTrue(store.items.value.isEmpty())
        try { store.receive(ByteArrayInputStream(bytes("data")),"wrong-hash","application/octet-stream",4,"alice","Alice",expectedSha256="0".repeat(64));fail() } catch (_: IllegalArgumentException) {}
        assertTrue(store.items.value.isEmpty());assertEquals(0,store.storage.value.reservedBytes)
        assertTrue(directory.listFiles()!!.none { it.extension in setOf("part","bin") })
        val digest=MessageDigest.getInstance("SHA-256").digest(bytes("data")).joinToString(""){"%02x".format(it)}
        val item=store.receive(ByteArrayInputStream(bytes("data")),"same","application/octet-stream",4,"alice","Alice",expectedSha256=digest)
        assertEquals(digest,item.sha256);assertEquals(digest,store.checksum(item))
        val duplicate=store.receive(ByteArrayInputStream(bytes("data")),"same","application/octet-stream",4,"alice","Alice")
        assertNotEquals(item.id,duplicate.id)
    }

    @Test fun failedCommitAndClearDuringTextCommitLeaveNoLateContent() {
        val store=store()
        try { store.receive(ByteArrayInputStream(bytes("data")),"revoked","application/octet-stream",4,"alice","Alice",commitGate={throw SecurityException("Revoked")});fail() } catch (_: SecurityException) {}
        assertTrue(store.items.value.isEmpty());assertEquals(0,store.storage.value.reservedBytes)
        try { store.addText("pending","Alice","alice",commitGate={ action -> store.clear();action() });fail() } catch (_: IllegalStateException) {}
        assertTrue(store.items.value.isEmpty());assertEquals(0,store.storage.value.reservedBytes)
        assertTrue(directory.listFiles()!!.none { it.extension in setOf("part","bin","txt") })
    }

    @Test fun cleanupRemovesOnlyOwnedUnusedCopiesAndRecoveryPreservesDataUntilExplicitClear() {
        val store=store();val unrelated=File(directory,"original-user-name.bin").apply { writeText("keep") }
        val orphan=File(directory,"${UUID.randomUUID()}.bin").apply { writeText("unused") }
        val partial=File(directory,"${UUID.randomUUID()}.part").apply { writeText("partial") }
        store.cleanupTemporaryFiles();assertFalse(orphan.exists());assertFalse(partial.exists());assertTrue(unrelated.exists())
        val item=store.receive(ByteArrayInputStream(bytes("recovery")),"recover","application/octet-stream",8,HOST_OWNER,"Host")
        File(directory,"index.json").writeText("broken")
        val recovered=ShareStore(directory);assertNotNull(recovered.recoveryNotice);assertTrue(store.file(item).exists())
        val reloaded=ShareStore(directory);assertTrue(store.file(item).exists());assertTrue(File(directory,"recovery.pending").exists())
        reloaded.clear();assertFalse(store.file(item).exists());assertFalse(File(directory,"recovery.pending").exists());assertTrue(unrelated.exists())
    }
    @Test fun physicalSpaceChecksAreBoundedAndUnknownUploadsStillRespectQuota() {
        val calls = AtomicInteger()
        val store = ShareStore(directory, usableSpace = { calls.incrementAndGet(); 1024L * 1024 * 1024 })
        val bytes = ByteArray(16 * 1024 * 1024)
        store.receive(ByteArrayInputStream(bytes), "bounded.bin", "application/octet-stream", bytes.size.toLong(), HOST_OWNER, "Host")
        assertTrue("Filesystem checks must not run per 64 KiB chunk: ${calls.get()}", calls.get() < 30)
        store.clear()
        val small = ShareStore(directory, policy = StoragePolicy(workspaceQuotaBytes = 100_000, minimumFreeBytes = 0))
        try { small.receive(ByteArrayInputStream(ByteArray(120_000)), "unknown.bin", "application/octet-stream", -1, HOST_OWNER, "Host"); fail() }
        catch (_: IllegalArgumentException) {}
        assertTrue(small.items.value.isEmpty())
        assertEquals(0, small.storage.value.reservedBytes)
        assertTrue(directory.listFiles()!!.none { it.extension in setOf("part", "bin") })
    }

    @Test fun interruptedLegacyMigrationRebuildsPayloadFromAuthoritativeInlineText() {
        val id=UUID.randomUUID().toString();val original="Complete original text ".repeat(100)
        File(directory,"$id.txt").writeText("incomplete")
        File(directory,"index.json").writeText(JSONArray().put(JSONObject().put("id",id).put("name","Text")
            .put("mime","text/plain").put("size",bytes(original).size).put("created",1).put("source","Phone").put("text",original)).toString())
        val migrated=store();assertEquals(original,migrated.readText(migrated.items.value.single()))
        val restarted=store();assertEquals(original,restarted.readText(restarted.items.value.single()))
        assertTrue(directory.listFiles()!!.none{it.extension=="part"})
    }

    @Test fun referenceGrantAdmissionIsRecheckedAndRolledBackInsideTheStoreBoundary() {
        var granted=false;var acquisitions=0
        val store=ShareStore(directory, referenceOpener={_,_->ByteArrayInputStream(byteArrayOf(1))},
            onReferenceReleased={granted=false}, acquireReference={
                check(!granted);granted=true;acquisitions++
                ({granted=false})
            })
        val first=store.addReference("original","first","application/octet-stream",1,"Host")
        assertTrue(granted);store.delete(first.id);assertFalse(granted)
        store.addReference("original","second","application/octet-stream",1,"Host")
        assertTrue(granted);assertEquals(2,acquisitions)
        store.clear();assertFalse(granted)
        val full=ShareStore(directory,policy=StoragePolicy(maxItems=1),referenceOpener={_,_->ByteArrayInputStream(byteArrayOf(1))},acquireReference={granted=true;({granted=false})})
        full.addText("occupies history","Host")
        try{full.addReference("original","failed","application/octet-stream",1,"Host");fail()}catch(_:IllegalArgumentException){}
        assertFalse("Failed reference publication releases only its newly acquired grant",granted)
        assertEquals(1,full.items.value.size)
    }

}
