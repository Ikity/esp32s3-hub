package dev.dpass

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.provider.DocumentsContract
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import org.json.JSONArray

class StoragePanel(private val a:Activity,private val ready:()->Boolean,private val status:(String)->Unit) {
    val view=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL; setPadding(32,32,32,24) }
    private var files=listOf<Uri>()
    private var tree:Uri?=null
    private var export:Uri?=null
    private val prefs=a.getSharedPreferences("usbPaths",Activity.MODE_PRIVATE)
    private val read=Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val write=Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val exportLabel=TextView(a)
    private val exportAgain:Button
    private val selection=TextView(a).apply { text="Нет выбранных файлов"; setPadding(0,20,0,20) }
    private val state=TextView(a).apply { setPadding(0,18,0,18); textSize=16f }
    private val buttons=mutableListOf<Button>()
    private val stopButton:Button
    val running get()=DiskService.running
    private val event:(String)->Unit={text->render(text);status(text)}
    private fun render(text:String){
        buttons.forEach{it.isEnabled=!running}
        stopButton.isEnabled=running
        state.text=text
    }
    private fun button(label:String, action:()->Unit):Button {
        val b=Button(a).apply { text=label; isAllCaps=false; setOnClickListener{action()} }
        view.addView(b)
        return b
    }
    private fun label(value:String) {
        view.addView(TextView(a).apply {text=value;textSize=16f;setPadding(0,10,0,16)})
    }
    private fun picker(code:Int){
        val intent=Intent(if(code==60)Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT_TREE)
        if(code==60){
            intent.type="*/*";intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
        }
        intent.addFlags(read or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        if(code==62)intent.addFlags(write)
        (if(code==62)export else tree)?.let{intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,it)}
        a.startActivityForResult(intent,code)
    }
    private fun display(){
        selection.text=when{
            tree!=null->"Папка: ${tree?.lastPathSegment}\nНа диске появится всё её содержимое."
            files.isNotEmpty()->"Выбрано файлов: ${files.size}\n"+files.take(4).joinToString("\n"){it.lastPathSegment?:it.toString()}
            else->"Нет выбранных файлов"
        }
        exportLabel.text=export?.let{"Папка экспорта: ${it.lastPathSegment}"}?:""
        exportAgain.visibility=if(export==null)android.view.View.GONE else android.view.View.VISIBLE
    }
    private fun paths():Map<Uri,Int>{
        val result=mutableMapOf<Uri,Int>()
        tree?.let{result[it]=read}
        files.forEach{result[it]=read}
        export?.let{result[it]=read or write}
        return result
    }
    private fun save(old:Map<Uri,Int>){
        val current=paths()
        val resolver=a.contentResolver
        old.forEach{(uri,flags)->
            val unused=flags and (current[uri]?:0).inv()
            if(unused!=0)runCatching{resolver.releasePersistableUriPermission(uri,unused)}
        }
        val grants=resolver.persistedUriPermissions.associateBy{it.uri}
        val sourceOK=listOfNotNull(tree).plus(files).all{grants[it]?.isReadPermission==true}
        val exportOK=export==null || grants[export]?.let{it.isReadPermission && it.isWritePermission}==true
        prefs.edit().clear().apply{
            if(sourceOK){
                putString("tree",tree?.toString())
                putString("files",JSONArray(files.map{it.toString()}).toString())
            }
            if(exportOK)putString("export",export?.toString())
        }.apply()
        display()
        if(!sourceOK || !exportOK)status("Хранилище не сохранило доступ. После перезапуска выберите путь заново.")
    }
    private fun restore(){
        tree=prefs.getString("tree",null)?.let(Uri::parse)
        export=prefs.getString("export",null)?.let(Uri::parse)
        val list=JSONArray(prefs.getString("files","[]"))
        files=List(list.length()){Uri.parse(list.getString(it))}
        val old=paths()
        val grants=a.contentResolver.persistedUriPermissions.associateBy{it.uri}
        if((files+listOfNotNull(tree)).any{grants[it]?.isReadPermission!=true}){
            tree=null;files=emptyList()
        }
        if(grants[export]?.let{it.isWritePermission && it.isReadPermission}!=true)export=null
        if(old!=paths()){
            save(old)
            state.text="Доступ к сохранённому пути отозван. Выберите его заново."
        }else display()
    }
    init {
        label("USB Storage • сеть DPass-USB, пароль DPassUSB-32. Для записи обновите USB Storage через OTA.")
        buttons+=button("Настройки Wi-Fi"){a.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))}
        view.addView(state)
        stopButton=button("Отключить / отменить"){DiskService.stop()}
        label("Диск обмена • 1 ГиБ, чтение и запись\nХранится на телефоне между сеансами. Сначала извлеките на ПК, затем отключите здесь.")
        buttons+=button("Подключить диск обмена"){start(DiskRequest(writable=true))}
        view.addView(exportLabel)
        exportAgain=button("Скопировать в сохранённую папку"){export?.let{start(DiskRequest(export=it))}}
        buttons+=exportAgain
        buttons+=button("Выбрать папку и скопировать диск обмена"){
            if(File(a.filesDir,"exchange.img").isFile)
                picker(62)
            else status("Сначала подключите диск обмена")
        }
        label("Только чтение • временная копия\nПри сворачивании приложения диск продолжит работать.")
        buttons+=button("Диск с клиентами Windows и Linux"){start(DiskRequest(bundled=true))}
        buttons+=button("Выбрать файлы"){picker(60)}
        buttons+=button("Выбрать папку"){picker(61)}
        view.addView(selection)
        buttons+=button("Подключить USB-диск"){
            if(files.isEmpty() && tree==null)status("Выберите файлы или папку")
            else start(DiskRequest(files,tree))
        }
        buttons+=button("Забыть пути USB"){
            val old=paths()
            files=emptyList();tree=null;export=null
            save(old)
        }
        DiskService.listener=event
        render(DiskService.message)
        restore()
    }
    private fun start(job:DiskRequest){
        if(running || !ready()){status("Дождитесь окончания операции");return}
        DiskService.start(a,job)
    }
    fun result(code:Int,intent:Intent?){
        if(intent==null || running)return
        val old=paths()
        val clip=intent.clipData
        val chosen=if(code==60 && clip!=null)(0 until clip.itemCount).mapNotNull{clip.getItemAt(it).uri}.distinct() else listOfNotNull(intent.data)
        if(chosen.isEmpty())return
        val flags=intent.flags and (if(code==62)read or write else read)
        chosen.forEach{uri->runCatching{a.contentResolver.takePersistableUriPermission(uri,flags)}}
        when(code){
            60->{files=chosen;tree=null}
            61->{files=emptyList();tree=chosen.first()}
            62->export=chosen.first()
        }
        save(old)
        if(code==62)start(DiskRequest(export=export))
    }
    fun close(){if(DiskService.listener===event)DiskService.listener=null}
}
