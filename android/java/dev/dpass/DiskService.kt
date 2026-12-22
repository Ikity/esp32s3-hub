package dev.dpass

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/** Activity recreation and screen-off must not close the sector socket. */
internal class DiskService:Service(){
    companion object {
        private const val CHANNEL="usb_disk"
        private const val ID=230
        private const val STOP="dev.dpass.STOP_DISK"
        private var pending:DiskRequest?=null
        private var current:DiskSession?=null
        var listener:((String)->Unit)?=null
        var message=""
            private set
        val running get()=pending!=null || current!=null
        fun start(context:Context,job:DiskRequest){
            check(!running)
            pending=job
            try{
                context.startForegroundService(Intent(context,DiskService::class.java))
                update("Подготовка USB-диска…")
            }catch(e:Exception){pending=null;update("USB: ${e.message}")}
        }
        fun stop(){
            pending=null
            current?.stop()
            update(if(current==null)"Отключено" else "Завершение…")
        }
        private fun update(text:String){message=text;listener?.invoke(text)}
    }
    private val ui=Handler(Looper.getMainLooper())
    private var cpu:PowerManager.WakeLock?=null
    private var wifi:WifiManager.WifiLock?=null
    private var owner:DiskSession?=null
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        if(intent?.action==STOP){stop();if(current==null)stopSelf();return START_NOT_STICKY}
        if(current!=null)return START_NOT_STICKY
        val job=pending
        pending=null
        if(job==null){stopSelf();return START_NOT_STICKY}
        val session=DiskSession(applicationContext,job){text->
            ui.post{if(owner!=null)update(text)}
        }
        owner=session;current=session
        try{
            val manager=getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"USB-диск",NotificationManager.IMPORTANCE_LOW))
            val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE)
            val stop=PendingIntent.getService(this,1,Intent(this,DiskService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
            val note=Notification.Builder(this,CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(if(job.export!=null)"ESP32S3 Hub • экспорт" else "ESP32S3 Hub • USB-диск")
                .setContentText(if(job.export!=null)"Копирование файлов" else "Перед отключением извлеките диск на ПК")
                .setOngoing(true).setContentIntent(open)
                .addAction(Notification.Action.Builder(null,"Отключить",stop).build()).build()
            startForeground(ID,note)
            cpu=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"DPass:Disk")
            cpu!!.acquire()
            if(job.export==null){
                wifi=applicationContext.getSystemService(WifiManager::class.java)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"DPass:Disk")
                wifi!!.acquire()
            }
            Thread({
                val result=try{session.run()}catch(e:Exception){
                    if(session.cancelled)"Отключено" else "USB: ${e.message?:e.javaClass.simpleName}"
                }
                ui.post{if(owner===session)finish(result)}
            },"usb-disk").start()
        }catch(e:Exception){finish("USB: ${e.message}")}
        return START_NOT_STICKY
    }
    private fun release(){
        if(cpu?.isHeld==true)cpu?.release()
        if(wifi?.isHeld==true)wifi?.release()
        if(current===owner)current=null
        owner=null
    }
    private fun finish(result:String){
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        update(result)
    }
    override fun onDestroy(){
        owner?.stop()
        release()
        super.onDestroy()
    }
}
