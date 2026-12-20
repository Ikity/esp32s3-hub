package dev.dpass

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

class StoragePanel(private val a:Activity,private val ready:()->Boolean,private val status:(String)->Unit) {
    val view=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL; setPadding(32,32,32,24) }
    private var files=listOf<Uri>()
    private var tree:Uri?=null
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
    init {
        label("USB Storage • сеть DPass-USB, пароль DPassUSB-32. Для записи обновите USB Storage через OTA.")
        buttons+=button("Настройки Wi-Fi"){a.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))}
        view.addView(state)
        stopButton=button("Отключить / отменить"){DiskService.stop()}
        label("Диск обмена • 1 ГиБ, чтение и запись\nХранится на телефоне между сеансами. Сначала извлеките на ПК, затем отключите здесь.")
        buttons+=button("Подключить диск обмена"){start(DiskRequest(writable=true))}
        buttons+=button("Скопировать диск обмена в папку"){
            if(File(a.filesDir,"exchange.img").isFile)
                a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),62)
            else status("Сначала подключите диск обмена")
        }
        label("Только чтение • временная копия\nПри сворачивании приложения диск продолжит работать.")
        buttons+=button("Диск с клиентами Windows и Linux"){start(DiskRequest(bundled=true))}
        buttons+=button("Выбрать файлы"){
            a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{
                type="*/*"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
            },60)
        }
        buttons+=button("Выбрать папку"){
            a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),61)
        }
        view.addView(selection)
        buttons+=button("Подключить USB-диск"){
            if(files.isEmpty() && tree==null)status("Выберите файлы или папку")
            else start(DiskRequest(files,tree))
        }
        DiskService.listener=event
        render(DiskService.message)
    }
    private fun start(job:DiskRequest){
        if(running || !ready()){status("Дождитесь окончания операции");return}
        DiskService.start(a,job)
    }
    fun result(code:Int,intent:Intent?){
        if(intent==null || running)return
        if(code==62){intent.data?.let{start(DiskRequest(export=it))};return}
        val clip=intent.clipData
        tree=if(code==61)intent.data else null
        files=if(tree!=null)emptyList() else if(clip!=null)(0 until clip.itemCount).mapNotNull{clip.getItemAt(it).uri}.distinct() else listOfNotNull(intent.data)
        selection.text=if(tree!=null)"Папка: ${tree?.lastPathSegment}\nНа диске появится всё её содержимое." else "Выбрано файлов: ${files.size}"
    }
    fun close(){if(DiskService.listener===event)DiskService.listener=null}
}
