package dev.dpass

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.view.WindowManager
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

class WifiPanel(private val a: Activity, private val ready: ()->Boolean,
                private val status: (String)->Unit) {
    val view = LinearLayout(a).apply { orientation=LinearLayout.VERTICAL; setPadding(32,32,32,24) }
    private val worker=Executors.newSingleThreadExecutor()
    private val prefs=a.getSharedPreferences("desktop",Activity.MODE_PRIVATE)
    private val key=EditText(a).apply {
        hint=if(prefs.contains("access")) "Пароль сохранён • введите для замены" else "Пароль из WebUI или CLI компьютера"
        isSingleLine=true
        inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    private var access=""
    private var folder=""
    private data class Item(val name:String,val size:Long,val dir:Boolean=false)
    private var selected=listOf<Item>()
    private val resolver=a.contentResolver
    @Volatile var running=false
        private set
    @Volatile private var cancelled=false
    @Volatile private var active:HttpURLConnection?=null
    private fun button(label:String, action:()->Unit) {
        view.addView(Button(a).apply { text=label; isAllCaps=false; setOnClickListener{action()} })
    }
    private fun label(value:String) {
        view.addView(TextView(a).apply { text=value; textSize=16f; setPadding(4,16,4,12) })
    }
    init {
        label("Управление точкой по BLE • все прошивки\nАвтоотключение через 5 минут простоя.")
        label("AP по умолчанию: esp32s3-Link / HID / USB / Update / Net\nОбщий пароль: esp32s3Hub-32\nПрефикс и пароль меняются в «Настройки».")
        button("Открыть настройки Wi-Fi"){a.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))}
        label("Файлы компьютера")
        view.addView(key)
        view.addView(PasswordToggle(key))
        button("Отправить файлы на ПК"){
            if(checkReady()) a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{
                type="*/*"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
            },50)
        }
        button("Выбрать файлы на ПК"){browse("")}
        button("Прервать передачу"){cancel()}
        label("LocalSend  •  HTTP, порт 53317\nОтключите шифрование в LocalSend и оставьте приложение запущенным. Для приёма с ПК выберите файлы выше.")
        button("Открыть LocalSend"){launch()}
    }
    private fun launch(){
        val intent=a.packageManager.getLaunchIntentForPackage("org.localsend.localsend_app")
        if(intent!=null) a.startActivity(intent) else status("Установите LocalSend")
    }
    private fun checkReady():Boolean {
        if(!ready() || running) {status("Дождитесь окончания операции");return false}
        val password=key.text.toString()
        access=if(password.isEmpty()) prefs.getString("access","").orEmpty() else
            Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(password.toByteArray()),Base64.NO_WRAP)
        if(access.isEmpty()){status("Укажите пароль доступа к ПК на вкладке Wi-Fi");return false}
        return true
    }
    private fun job(onFinish:()->Unit={},task:()->String){
        if(!checkReady())return
        running=true;cancelled=false;key.isEnabled=false
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status("Подключение…")
        worker.execute{
            val msg=try{task()}catch(e:Exception){if(cancelled)"Отменено" else "Ошибка: ${e.message}"}
            finally { active?.disconnect();active=null }
            a.runOnUiThread{
                running=false;key.isEnabled=true
                onFinish()
                a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                status(msg)
            }
        }
    }
    private fun cancel(){cancelled=true;active?.disconnect()}
    fun close(){cancel();worker.shutdownNow()}
    private fun pc(path:String):HttpURLConnection{
        val cm=a.getSystemService(ConnectivityManager::class.java)
        val (wifi,host)=cm.allNetworks.firstNotNullOfOrNull{net->
            if(cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)!=true)return@firstNotNullOfOrNull null
            val prefixes=listOf("192.168.4.","192.168.78.","172.26.78.")
            val prefix=prefixes.firstOrNull{p->cm.getLinkProperties(net)?.linkAddresses?.any{it.address.hostAddress?.startsWith(p)==true}==true}
            prefix?.let{net to "${it}1"}
        }?:error("Подключитесь к AP платы: <префикс>-Link или <префикс>-Share")
        return (wifi.openConnection(URL("http://$host:53317/pc/$path")) as HttpURLConnection).apply{
            active=this; connectTimeout=7000;readTimeout=60000;instanceFollowRedirects=false
            setRequestProperty("X-DPass-Key",access)
            setRequestProperty("Connection","close")
            setRequestProperty("Accept-Encoding","identity")
        }
    }
    private fun HttpURLConnection.verify(){
        val code=responseCode
        if(url.host=="127.0.0.1"){
            check(code in 200..299){"LocalSend: HTTP $code"}
            return
        }
        check(code in 200..299){when(code){
            401 -> "Введите правильный пароль доступа к ПК"
            403 -> "На ПК не задана папка для скачивания (-share)"
            else -> "HTTP $code"
        }}
        if(prefs.getString("access",null)!=access){
            prefs.edit().putString("access",access).apply()
            a.runOnUiThread { key.text.clear();key.hint="Пароль сохранён • введите для замены" }
        }
    }
    fun terminalJob(onFinish:()->Unit,task:()->String):Boolean{
        if(running)return false
        job(onFinish,task)
        return running
    }
    fun terminalRequest(request:JSONObject):JSONObject{
        check(!cancelled){"Отменено"}
        val data=request.toString().toByteArray()
        val c=pc("terminal")
        try{
            c.requestMethod="POST"
            c.readTimeout=10000
            c.doOutput=true
            c.setRequestProperty("Content-Type","application/json")
            c.setFixedLengthStreamingMode(data.size)
            c.outputStream.use{it.write(data)}
            when(c.responseCode){
                400->error("Команда должна быть одной строкой до 4096 байт")
                403->error("Включите терминал в DPass на ПК: -terminal")
                404->error("Задание не найдено. Проверьте версию DPass на ПК")
                409->error("На ПК уже есть активный запрос")
                422->error("Выберите оболочку для ОС компьютера")
                503->error("Консоль DPass недоступна")
            }
            c.verify()
            return JSONObject(c.inputStream.bufferedReader().use{it.readText()})
        }finally{c.disconnect()}
    }
    private fun path(name:String)=if(folder.isEmpty())name else "$folder/$name"
    private fun browse(dir:String)=job{
        val c=pc("list?path="+Uri.encode(dir))
        val rows=try{c.verify();JSONArray(c.inputStream.bufferedReader().use{it.readText()})}finally{c.disconnect()}
        val files=(0 until rows.length()).map{
            val obj=rows.getJSONObject(it)
            Item(obj.getString("fileName"),obj.getLong("size"),obj.getBoolean("directory"))
        }.sortedWith(compareByDescending<Item>{it.dir}.thenBy{it.name.lowercase()})
        a.runOnUiThread{if(!a.isDestroyed) picker(dir,files)}
        "ПК подключён • ${files.size} объектов"
    }
    private fun picker(dir:String,files:List<Item>){
        folder=dir
        val choices=BooleanArray(files.size)
        val labels=files.map{if(it.dir)"▸ ${it.name}/" else "${it.name}  ·  ${it.size} Б"}.toTypedArray()
        fun choose(local:Boolean){
            selected=files.filterIndexed{i,f->choices[i] && !f.dir}
            if(selected.isEmpty()){status("Ничего не выбрано");return}
            if(local){
                job{offer(); "Передано в LocalSend"}
                launch()
            }else if(selected.size==1){
                a.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    type="application/octet-stream";addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_TITLE,selected.first().name)
                },51)
            }else a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),52)
        }
        val dialog=AlertDialog.Builder(a).setTitle("ПК /$dir")
            .setMultiChoiceItems(labels,choices){d,i,_ -> if(files[i].dir){d.dismiss();browse(path(files[i].name))} }
            .setPositiveButton("Скачать"){_,_->choose(false)}
            .setNeutralButton("LocalSend"){_,_->choose(true)}
        if(dir.isNotEmpty()) dialog.setNegativeButton("Вверх"){_,_->browse(dir.substringBeforeLast('/',""))}
        dialog.show()
    }
    fun result(code:Int,intent:Intent?){
        if(intent==null || code !in 50..52)return
        val clip=intent.clipData
        val uris=if(clip!=null)(0 until clip.itemCount).map{clip.getItemAt(it).uri} else listOfNotNull(intent.data)
        if(uris.isEmpty())return
        job{
            if(code==50) for(uri in uris) upload(uri)
            else for(file in selected){
                val uri=if(code==51)uris.first() else {
                    val tree=uris.first()
                    val parent=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
                    DocumentsContract.createDocument(resolver,parent,"application/octet-stream",file.name)?:error("Нет доступа к папке")
                }
                try{ resolver.openOutputStream(uri,"w")!!.use { download(file,it) } }
                catch(e:Exception){runCatching{DocumentsContract.deleteDocument(resolver,uri)};throw e}
            }
            "Готово • файлов: ${if(code==50)uris.size else selected.size}"
        }
    }
    private fun stream(input:InputStream,out:OutputStream,item:Item){
        val buf=ByteArray(32768);var count=0L;var last=0L
        while(true){
            check(!cancelled)
            val n=input.read(buf);if(n<0)break
            count+=n;check(count<=item.size);out.write(buf,0,n)
            val now=android.os.SystemClock.elapsedRealtime()
            if(now-last>300){status("${item.name}  •  $count / ${item.size} Б");last=now}
        }
        check(count==item.size){"Неполный файл: $count / ${item.size}"}
    }
    private fun upload(uri:Uri){
        val item=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)?.use{
            check(it.moveToFirst() && !it.isNull(1)){"Неизвестен размер файла"}
            Item(it.getString(0)?:"file.bin",it.getLong(1))
        }?:error("Файл недоступен")
        val c=pc("send?name="+Uri.encode(item.name))
        try{
            c.doOutput=true;c.setFixedLengthStreamingMode(item.size)
            c.setRequestProperty("Content-Type","application/octet-stream")
            resolver.openInputStream(uri)!!.use{input->c.outputStream.use{stream(input,it,item)}}
            c.verify()
        }finally{c.disconnect()}
    }
    private fun download(item:Item,out:OutputStream){
        val c=pc("file?path="+Uri.encode(path(item.name)))
        try{c.verify();c.inputStream.use{stream(it,out,item)}}finally{c.disconnect()}
    }
    // Let LocalSend own acceptance and destination. Relay from USB to the
    // phone's LocalSend listener without a second temporary copy on Android.
    private fun offer(){
        fun post(path:String,size:Long,body:(OutputStream)->Unit):String{
            val c=URL("http://127.0.0.1:53317/api/localsend/v2/$path").openConnection() as HttpURLConnection
            active=c
            try{
                c.instanceFollowRedirects=false;c.doOutput=true;c.connectTimeout=6000;c.readTimeout=120000
                c.setFixedLengthStreamingMode(size)
                c.setRequestProperty("Content-Type",if(path=="prepare-upload")"application/json" else "application/octet-stream")
                c.outputStream.use(body);c.verify()
                return c.inputStream.bufferedReader().use{it.readText()}
            }finally{c.disconnect()}
        }
        val info=JSONObject().put("alias","DPass-PC").put("version","2.0").put("deviceType","desktop")
            .put("fingerprint","dpass-hub-"+UUID.randomUUID()).put("port",53317).put("protocol","http")
        val files=JSONObject()
        selected.forEachIndexed{i,f->files.put("$i",JSONObject().put("id","$i").put("fileName",f.name)
            .put("size",f.size).put("fileType","application/octet-stream"))}
        val body=JSONObject().put("info",info).put("files",files).toString().toByteArray()
        status("Подтвердите приём в LocalSend")
        val result=JSONObject(post("prepare-upload",body.size.toLong()){it.write(body)})
        val session=Uri.encode(result.getString("sessionId"))
        val tokens=result.getJSONObject("files")
        try{
            selected.forEachIndexed{i,f->
                if(tokens.has("$i")){
                    val token=Uri.encode(tokens.getString("$i"))
                    post("upload?sessionId=$session&fileId=$i&token=$token",f.size){download(f,it)}
                }
            }
        }catch(e:Exception){runCatching{post("cancel?sessionId=$session",0){}};throw e}
    }
}
