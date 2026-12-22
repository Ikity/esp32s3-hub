package dev.dpass

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket

internal data class DiskRequest(val files:List<Uri> = emptyList(),val tree:Uri?=null,
    val bundled:Boolean=false,val writable:Boolean=false,val export:Uri?=null)

internal class DiskSession(private val a:Context,private val job:DiskRequest,private val progress:(String)->Unit) {
    private val resolver=a.contentResolver
    private val files=job.files
    private val tree=job.tree
    @Volatile private var socket:Socket?=null
    @Volatile var cancelled=false
        private set
    private fun checkActive(){check(!cancelled){"Отключено"}}
    private fun network():Network {
        val cm=a.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull{
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true &&
            cm.getLinkProperties(it)?.linkAddresses?.any{addr->addr.address.hostAddress?.startsWith("192.168.4.")==true}==true
        }?:error("Подключитесь к DPass-USB")
    }
    private fun file(uri:Uri,name:String,size:Long)=DiskItem(name,size){
        resolver.openInputStream(uri)?:error("Не удалось открыть: $name")
    }
    private fun collect():DiskItem{
        val root=DiskItem("")
        val base=tree
        var count=0
        fun folder(dir:DiskItem,id:String,depth:Int){
            check(depth<=32){"Глубина папок больше 32"}
            val uri=DocumentsContract.buildChildDocumentsUriUsingTree(base!!,id)
            val columns=arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE)
            val subdirs=mutableListOf<Pair<DiskItem,String>>()
            resolver.query(uri,columns,null,null,null)?.use{c->
                while(c.moveToNext()){
                    checkActive()
                    check(++count<=10000){"Более 10 000 объектов"}
                    val childId=c.getString(0)
                    val name=c.getString(1)?:"item-$count"
                    if(c.getString(2)==Document.MIME_TYPE_DIR){
                        val sub=DiskItem(name)
                        dir.children+=sub
                        subdirs+=sub to childId
                    }else{
                        val doc=DocumentsContract.buildDocumentUriUsingTree(base,childId)
                        dir.children+=file(doc,name,if(c.isNull(3))-1 else c.getLong(3))
                    }
                }
            }?:error("Не удалось прочитать папку")
            for((sub,childId) in subdirs)folder(sub,childId,depth+1)
        }
        if(base!=null) folder(root,DocumentsContract.getTreeDocumentId(base),0)
        else {
            check(files.size<=10000){"Более 10 000 файлов"}
            for(uri in files){
                checkActive()
                resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)?.use{c->
                    check(c.moveToFirst()){"Нет доступа к файлу"}
                    root.children+=file(uri,c.getString(0)?:"file.bin",if(c.isNull(1))-1 else c.getLong(1))
                }?:error("Не удалось прочитать файл")
            }
        }
        return root
    }
    private fun serve(network:Network,image:RandomAccessFile){
        network.socketFactory.createSocket().use { s->
            socket=s
            checkActive()
            s.connect(InetSocketAddress("192.168.4.1",53400),5000)
            s.tcpNoDelay=true;s.soTimeout=20000
            DiskWire.serve(image,s.getInputStream(),s.getOutputStream(),job.writable){
                progress(if(job.writable)"Диск обмена • чтение и запись" else "DPASS USB • только чтение")
            }
        }
    }
    private fun clients():DiskItem{
        val root=DiskItem("")
        for(name in listOf("esp32s3hub-client.exe","esp32s3hub-client-linux-amd64")){
            val path="clients/$name"
            val size=a.assets.open("$path.size").bufferedReader().use{it.readText().trim().toLong()}
            root.children+=DiskItem(name,size){a.assets.open(path)}
        }
        val note=("ESP32S3 Hub | Windows & Linux x64\r\n"+
            "1. Copy your client to the PC before ejecting the USB disk.\r\n"+
            "2. Eject DPASS USB, then select OTA > USB Storage > DPass Wi-Fi or BLE on Android.\r\n"+
            "3. Windows: run esp32s3hub-client.exe\r\n"+
            "   Linux: chmod +x esp32s3hub-client-linux-amd64 && ./esp32s3hub-client-linux-amd64\r\n").toByteArray()
        root.children+=DiskItem("README.txt",note.size.toLong()){note.inputStream()}
        return root
    }
    fun run():String {
        val disk=File(a.filesDir,"exchange.img")
        val target=job.export
        if(target!=null){
            progress("Копирование с диска обмена…")
            return exportDisk(disk,target)
        }
        val wifi=network()
        if(job.writable){
            if(!disk.exists()){
                val tmp=File(a.filesDir,"exchange.tmp")
                try{
                    RandomAccessFile(tmp,"rw").use{
                        PhoneDisk.write(it,DiskItem(""),262144){_,_->checkActive()}
                        it.fd.sync()
                    }
                    check(tmp.renameTo(disk)){"Не удалось создать диск"}
                }finally{tmp.delete()}
            }
            RandomAccessFile(disk,"rw").use{image->
                check(image.length()==(32+2*2049+262144*8)*512L){"Неверный размер диска обмена"}
                try{serve(wifi,image)}finally{image.fd.sync()}
            }
        }else{
            progress("Чтение списка файлов…")
            val root=if(job.bundled)clients() else collect()
            val tmp=File.createTempFile("usb-",".img",a.cacheDir)
            try{
                RandomAccessFile(tmp,"rw").use { image->
                    tmp.delete()
                    var last=0L
                    PhoneDisk.write(image,root){done,total->
                        checkActive()
                        val now=android.os.SystemClock.elapsedRealtime()
                        if(now-last>250){progress("Подготовка: ${done/1024} / ${total/1024} КиБ");last=now}
                    }
                    progress("Подключение к плате…")
                    serve(wifi,image)
                }
            }finally{tmp.delete()}
        }
        return "USB-диск отключён"
    }
    private fun exportDisk(disk:File,target:Uri):String{
        val parent=DocumentsContract.buildDocumentUriUsingTree(target,DocumentsContract.getTreeDocumentId(target))
        fun create(dir:Uri,type:String,name:String)=DocumentsContract.createDocument(resolver,dir,type,name)
            ?:error("Не удалось создать $name")
        val root=create(parent,Document.MIME_TYPE_DIR,"DPass-${System.currentTimeMillis()}")
        val dirs=mutableMapOf(0 to root)
        var files=0
        RandomAccessFile(disk,"r").use{image->
            ExchangeReader(image).visit{dir,name,child,copy->
                checkActive()
                val dest=dirs.getValue(dir)
                if(copy==null)dirs[child]=create(dest,Document.MIME_TYPE_DIR,name)
                else {
                    val uri=create(dest,"application/octet-stream",name)
                    try{resolver.openOutputStream(uri,"w")!!.use{copy(it,::checkActive)}}
                    catch(e:Exception){runCatching{DocumentsContract.deleteDocument(resolver,uri)};throw e}
                    files++
                }
            }
        }
        return "Экспортировано файлов: $files. На диске осталась копия."
    }
    fun stop(){
        cancelled=true
        runCatching{socket?.close()}
    }
}
