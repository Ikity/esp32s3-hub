package dev.dpass

import android.app.Activity
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

class StoragePanel(private val a:Activity,private val ready:()->Boolean,private val status:(String)->Unit) {
    val view=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL; setPadding(32,32,32,24) }
    private val worker=Executors.newSingleThreadExecutor()
    private val resolver=a.contentResolver
    private var files=listOf<Uri>()
    private var tree:Uri?=null
    private val selection=TextView(a).apply { text="Нет выбранных файлов"; setPadding(0,20,0,20) }
    private val state=TextView(a).apply { setPadding(0,18,0,18); textSize=16f }
    private val buttons=mutableListOf<Button>()
    private val stopButton:Button
    @Volatile private var socket:Socket?=null
    @Volatile private var cancelled=false
    @Volatile var running=false
        private set
    private fun button(label:String, action:()->Unit):Button {
        val b=Button(a).apply { text=label; isAllCaps=false; setOnClickListener{action()} }
        view.addView(b)
        return b
    }
    private fun label(value:String) {
        view.addView(TextView(a).apply {text=value;textSize=16f;setPadding(0,10,0,16)})
    }
    init {
        label("USB-диск • только чтение\n\n1. Через OTA установите USB Storage.\n2. Подключитесь к DPass-USB, пароль DPassUSB-32. Оставьте сеть без интернета.")
        buttons+=button("Настройки Wi-Fi"){a.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))}
        buttons+=button("Диск с клиентами Windows и Linux"){start(true)}
        label("Или выберите свои файлы:")
        buttons+=button("Выбрать файлы"){
            a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{
                type="*/*"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
            },60)
        }
        buttons+=button("Выбрать папку"){
            a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),61)
        }
        view.addView(selection)
        buttons+=button("Подключить USB-диск"){start()}
        stopButton=button("Отключить диск"){stop()}
        stopButton.isEnabled=false
        view.addView(state)
        label("На телефоне будет создан временный образ FAT32. Нужен запас памяти на копию. Каждый файл — менее 4 ГиБ. Держите приложение открытым. Сначала извлеките диск на ПК, затем отключите его здесь.")
    }
    fun result(code:Int,intent:Intent?){
        if(intent==null || running)return
        val clip=intent.clipData
        tree=if(code==61)intent.data else null
        files=if(tree!=null)emptyList() else if(clip!=null)(0 until clip.itemCount).mapNotNull{clip.getItemAt(it).uri}.distinct() else listOfNotNull(intent.data)
        selection.text=if(tree!=null)"Папка: ${tree?.lastPathSegment}\nНа диске появится всё её содержимое." else "Выбрано файлов: ${files.size}"
        state.text=""
    }
    private fun checkActive(){check(!cancelled){"Отключено"}}
    private fun progress(text:String)=a.runOnUiThread { if(!a.isDestroyed)state.text=text }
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
            s.tcpNoDelay=true;s.soTimeout=10000
            val input=DataInputStream(s.getInputStream())
            val output=DataOutputStream(s.getOutputStream())
            val sectors=image.length()/512
            output.writeInt(0x44505331);output.writeInt(sectors.toInt())
            check(input.readInt()==0x44505331){"Проверьте прошивку USB Storage"}
            val bytes=ByteArray(16384)
            var mounted=false
            while(!cancelled){
                val lba=try{input.readInt()}catch(e:java.io.EOFException){
                    if(mounted)return else throw e
                }
                val count=input.readInt()
                if(count==0){ output.write(1);continue }
                check(count in 1..32 && lba>=0 && lba.toLong()+count<=sectors){"Недопустимый сектор"}
                image.seek(lba*512L)
                image.readFully(bytes,0,count*512)
                output.write(bytes,0,count*512)
                if(!mounted){
                    mounted=true
                    progress("Образ доступен плате • ищите DPASS USB на ПК")
                    status("USB-диск активен")
                }
            }
        }
    }
    private fun clients():DiskItem{
        val root=DiskItem("")
        for(name in listOf("DPass.exe","dpass-linux-amd64")){
            val path="clients/$name"
            val size=a.assets.open("$path.size").bufferedReader().use{it.readText().trim().toLong()}
            root.children+=DiskItem(name,size){a.assets.open(path)}
        }
        val note=("DPass Hub | Windows & Linux x64\r\n"+
            "1. Copy your client to the PC before ejecting the USB disk.\r\n"+
            "2. Eject DPASS USB, then select OTA > USB Storage > DPass Wi-Fi or BLE on Android.\r\n"+
            "3. Windows: run DPass.exe\r\n"+
            "   Linux: chmod +x dpass-linux-amd64 && ./dpass-linux-amd64\r\n").toByteArray()
        root.children+=DiskItem("README.txt",note.size.toLong()){note.inputStream()}
        return root
    }
    private fun start(bundled:Boolean=false){
        if(running || !ready()){status("Дождитесь окончания операции");return}
        if(!bundled && files.isEmpty() && tree==null){status("Выберите файлы или папку");return}
        running=true;cancelled=false
        buttons.forEach{it.isEnabled=false};stopButton.isEnabled=true
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status("Подготовка USB-диска…")
        worker.execute{
            val message=try{
                val wifi=network()
                progress("Чтение списка файлов…")
                val root=if(bundled)clients() else collect()
                val tmp=File.createTempFile("usb-",".img",a.cacheDir)
                try{
                    RandomAccessFile(tmp,"rw").use { image->
                        // Unlink while open so even process death releases the snapshot.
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
                "USB-диск отключён"
            }catch(e:Exception){
                if(cancelled)"USB-диск отключён" else "USB: ${e.message?:e.javaClass.simpleName}"
            }finally{socket=null}
            a.runOnUiThread{
                running=false
                if(!a.isDestroyed){
                    a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    buttons.forEach{it.isEnabled=true};stopButton.isEnabled=false
                    state.text=message;status(message)
                }
            }
        }
    }
    private fun stop(){
        cancelled=true
        runCatching{socket?.close()}
    }
    fun close(){stop();worker.shutdownNow()}
}
