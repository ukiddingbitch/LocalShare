package dev.localshare

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.*
import androidx.core.app.NotificationCompat
import dev.localshare.core.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream

class SharingService : Service() {
    private val app get()=application as LocalShareApp
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var task: Job?=null
    @Volatile private var destroyed=false
    private var wake: PowerManager.WakeLock?=null
    override fun onBind(intent: Intent?)=null
    override fun onStartCommand(intent: Intent?,flags:Int,startId:Int):Int {
        if(intent?.action=="STOP"){stopSelf();return START_NOT_STICKY}
        if(task!=null)return START_NOT_STICKY
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("sharing","Local sharing",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,1,Intent(this,SharingService::class.java).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
        val notification=NotificationCompat.Builder(this,"sharing").setSmallIcon(R.drawable.ic_localshare).setContentTitle("LocalShare")
            .setContentText("Local network sharing · Port ${app.port}").setContentIntent(open).setOngoing(true).setSilent(true).addAction(0,"Stop server",stop).build()
        if(Build.VERSION.SDK_INT>=29)startForeground(1,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)else startForeground(1,notification)
        app.servingRequested.value=true
        wake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"LocalShare:transfer").apply{setReferenceCounted(false)}
        scope.launch {
            app.store.transfers.collect { transfers -> synchronized(this@SharingService) {
                if(!destroyed && transfers.any{it.state=="transferring"}) { if(wake?.isHeld!=true)wake?.acquire(6*60*60*1000L) }
                else if(wake?.isHeld==true)wake?.release()
            } }
        }
        task=scope.launch {
            try {
                var first=true
                while(isActive){
                    app.refreshAddresses()
                    val address=app.addresses.value.firstOrNull()
                    if(address==null){if(first)error("Connect to Wi-Fi or enable a hotspot before starting.");delay(2000);continue}
                    first=false;app.pairing.renew()
                    val server=LocalServer(app.port,app.store,app.pairing,{setOf(NetworkPolicy.host(address))},{assets.open("web/$it")},bindAddress=address,
                        thumbnail={item->makeThumbnail(item)})
                    synchronized(this@SharingService){if(destroyed)return@launch;app.server=server;server.start(30_000,true);app.activeAddress.value=address;app.running.value=true}
                    while(isActive){
                        app.refreshAddresses();app.clients.value=app.pairing.list()
                        if(address !in app.addresses.value)break
                        delay(2000)
                    }
                    server.stop();app.server=null;app.running.value=false;app.activeAddress.value=null;app.clients.value=emptyList()
                }
            }catch(e:Exception){if(e !is CancellationException){app.error.value=e.message ?: "Server failed.";stopSelf()}}
        }
        return START_NOT_STICKY
    }
    private fun makeThumbnail(item:ShareItem):ByteArray?=runCatching {
        val options=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        app.store.openItem(item).use{BitmapFactory.decodeStream(it,null,options)}
        require(options.outWidth>0 && options.outHeight>0)
        var sample=1;while(maxOf(options.outWidth,options.outHeight)/sample>512)sample*=2
        options.inJustDecodeBounds=false;options.inSampleSize=sample
        val bitmap=app.store.openItem(item).use{BitmapFactory.decodeStream(it,null,options)} ?: return@runCatching null
        try{ByteArrayOutputStream().use{bitmap.compress(Bitmap.CompressFormat.JPEG,80,it);it.toByteArray()}}finally{bitmap.recycle()}
    }.getOrNull()
    override fun onDestroy(){
        destroyed=true;scope.cancel()
        synchronized(this){app.server?.stop();app.server=null;app.running.value=false;app.activeAddress.value=null;app.servingRequested.value=false;app.clients.value=emptyList();if(wake?.isHeld==true)wake?.release()}
        stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy()
    }
}
