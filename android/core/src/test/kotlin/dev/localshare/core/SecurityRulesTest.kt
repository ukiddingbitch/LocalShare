package dev.localshare.core

import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.net.*
import java.nio.file.Files

class SecurityRulesTest {
    lateinit var dir:File;lateinit var store:ShareStore;lateinit var pairing:Pairing;lateinit var server:LocalServer
    @Before fun setup(){dir=Files.createTempDirectory("ls-security").toFile();store=ShareStore(dir);pairing=Pairing();server=LocalServer(0,store,pairing,{setOf("127.0.0.1")},{ByteArrayInputStream("fixture".toByteArray())});server.start(10000,true)}
    @After fun close(){server.stop();dir.deleteRecursively()}
    private fun client()=pairing.pair(pairing.pin,"Client","127.0.0.1")!!
    private fun request(client:Client?,path:String,method:String="GET",body:String?=null):Pair<Int,String>{
        val c=URI("http://127.0.0.1:${server.listeningPort}$path").toURL().openConnection() as HttpURLConnection
        c.requestMethod=method;c.connectTimeout=2000;c.readTimeout=3000
        client?.let{c.setRequestProperty("Cookie","localshare=${it.secret}");c.setRequestProperty("X-CSRF-Token",it.csrf)}
        body?.let{c.doOutput=true;val bytes=it.toByteArray();c.setFixedLengthStreamingMode(bytes.size);c.outputStream.use{out->out.write(bytes)}}
        val status=c.responseCode;val text=(if(status>=400)c.errorStream else c.inputStream)?.use{String(it.readBytes())}.orEmpty();c.disconnect();return status to text
    }
    @Test fun serverEnforcesOwnerAndHostRights(){
        val a=client();val b=client();assertNotEquals(a.id,b.id)
        val host=store.addText("host content","Phone")
        assertEquals(200,request(a,"/api/text","POST","A content").first);val own=store.items.value.first()
        assertEquals(403,request(b,"/api/items/${own.id}","DELETE").first)
        assertEquals(403,request(a,"/api/items/${host.id}","DELETE").first)
        assertEquals(403,request(a,"/api/items","DELETE").first)
        assertNotNull(store.find(own.id));assertNotNull(store.find(host.id))
        assertEquals(200,request(a,"/api/items/${own.id}","DELETE").first);assertNull(store.find(own.id))
        assertEquals(200,request(b,"/api/state").first)
    }
    @Test fun revokedPendingTextCannotCommit(){
        val c=client();c.seen=0
        Socket("127.0.0.1",server.listeningPort).use{socket->
            socket.soTimeout=2000;val out=socket.getOutputStream()
            out.write(("POST /api/text HTTP/1.1\r\nHost: 127.0.0.1:${server.listeningPort}\r\nCookie: localshare=${c.secret}\r\nX-CSRF-Token: ${c.csrf}\r\nContent-Length: 6\r\n\r\n").toByteArray());out.flush()
            val deadline=System.currentTimeMillis()+2000;while(c.seen==0L&&System.currentTimeMillis()<deadline)Thread.sleep(5)
            assertTrue(c.seen>0);server.revoke(c.id)
            runCatching{out.write("AFTER!".toByteArray());out.flush();socket.getInputStream().readBytes()}
        }
        assertTrue(store.items.value.isEmpty());assertEquals(401,request(c,"/api/state").first)
    }
    @Test fun slowUnauthenticatedHeadersDoNotMonopolizeWorkers(){
        val sockets=mutableListOf<Socket>()
        try{repeat(24){Socket("127.0.0.1",server.listeningPort).also{sockets.add(it);runCatching{it.getOutputStream().write('G'.code)}}};Thread.sleep(150);assertEquals(200,request(null,"/").first)}finally{sockets.forEach{runCatching{it.close()}}}
    }
    @Test fun expirationAndQrReplayAndSharedIpAreIndependent(){
        var clock=1000L;val p=Pairing{clock};val token=p.token;val first=p.pair(token,"First","10.0.0.1")!!
        assertNull(p.pair(token,"Replay","10.0.0.1"));val second=p.pair(p.pin,"Second","10.0.0.1")!!
        assertNotEquals(first.id,second.id);p.revoke(first.id);assertTrue(p.valid(second));assertFalse(p.valid(first))
        clock+=Pairing.SESSION_MILLIS+1;assertNull(p.authenticate("localshare=${second.secret}"))
        val rescue=Pairing();repeat(20){rescue.pair("bad","Attacker","10.0.0.1")};assertNotNull(rescue.pair(rescue.token,"Owner invitation","10.0.0.1"))
    }
    @Test fun stoppingServerCannotLeaveAnInFlightPairingSessionForTheNextListener() {
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        lateinit var pairingRequest:java.util.concurrent.Future<*>
        lateinit var stopping:java.util.concurrent.Future<*>
        try {
            synchronized(pairing) {
                pairingRequest=pool.submit {
                    val c=URI("http://127.0.0.1:${server.listeningPort}/api/pair").toURL().openConnection() as HttpURLConnection
                    try{c.requestMethod="POST";c.setRequestProperty("X-LocalShare","1");c.doOutput=true;c.readTimeout=3000
                        val body=org.json.JSONObject().put("code",pairing.pin).toString().toByteArray()
                        c.setFixedLengthStreamingMode(body.size);c.outputStream.use{it.write(body)};runCatching{c.inputStream.use{it.readBytes()}}
                    }finally{c.disconnect()}
                }
                val deadline=System.currentTimeMillis()+2000
                while(System.currentTimeMillis()<deadline && Thread.getAllStackTraces().values.none{stack->stack.any{it.className==Pairing::class.java.name && it.methodName=="pair"}})Thread.sleep(5)
                assertTrue(Thread.getAllStackTraces().values.any{stack->stack.any{it.className==Pairing::class.java.name && it.methodName=="pair"}})
                stopping=pool.submit{server.stop()};Thread.sleep(100)
            }
            stopping.get(4,java.util.concurrent.TimeUnit.SECONDS);pairingRequest.get(4,java.util.concurrent.TimeUnit.SECONDS)
            assertTrue("Stop must invalidate a request queued at the pairing commit",pairing.list().isEmpty())
        }finally{pool.shutdownNow()}
    }

}
