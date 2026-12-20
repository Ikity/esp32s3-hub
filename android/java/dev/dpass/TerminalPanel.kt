package dev.dpass

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.*
import android.util.Base64
import java.io.ByteArrayOutputStream
import org.json.JSONObject

class TerminalPanel(private val a:Activity,private val wifi:WifiPanel,private val status:(String)->Unit) {
    val view=LinearLayout(a).apply{orientation=LinearLayout.VERTICAL;setPadding(26,22,26,32)}
    private val prefs=a.getSharedPreferences("terminal",Context.MODE_PRIVATE)
    private val defaults=linkedMapOf(
        "PowerShell" to linkedMapOf(
            "Текущая папка" to "Get-Location",
            "Файлы и папки" to "Get-ChildItem",
            "Свободное место" to "Get-PSDrive -PSProvider FileSystem",
            "Дата и время" to "Get-Date",
            "Версия Windows" to "[Environment]::OSVersion.VersionString",
            "Версия PowerShell" to "\$PSVersionTable.PSVersion",
            "Время запуска Windows" to "(Get-CimInstance Win32_OperatingSystem).LastBootUpTime",
            "Нагрузка на процессор" to "Get-CimInstance Win32_Processor | Select-Object Name,LoadPercentage",
            "Очереди печати" to "Get-Printer | Select-Object Name,PrinterStatus",
            "Приложения Office" to "Get-Process WINWORD,EXCEL,POWERPNT,OUTLOOK -ErrorAction SilentlyContinue | Select-Object Name,CPU,WorkingSet"
        ),
        "CMD" to linkedMapOf(
            "Текущая папка" to "cd",
            "Файлы и папки" to "dir",
            "Только имена файлов" to "dir /b",
            "Свободное место" to "dir C:\\",
            "Версия Windows" to "ver",
            "Дата и время" to "echo %DATE% %TIME%",
            "Имя компьютера" to "hostname",
            "Запущенные приложения" to "tasklist",
            "Справка CMD" to "help"
        ),
        "Linux" to linkedMapOf(
            "Текущая папка" to "pwd",
            "Файлы и папки" to "ls -lah",
            "Свободное место" to "df -h",
            "Память" to "free -h",
            "Время работы" to "uptime",
            "Дата и время" to "date",
            "Версия ядра" to "uname -r",
            "Размер текущей папки" to "du -sh ."
        )
    )
    private val shell=Spinner(a)
    private val command=EditText(a).apply{
        hint="Введите команду или выберите пресет"
        isSingleLine=true;typeface=Typeface.MONOSPACE;textSize=14f
        setHorizontallyScrolling(true)
    }
    private val result=TextView(a).apply{
        setBackgroundColor(Color.rgb(13,23,33));setTextColor(Color.rgb(197,244,234))
        setTextIsSelectable(true);typeface=Typeface.MONOSPACE;textSize=13f;setPadding(18,18,18,18)
        gravity=Gravity.START
        minHeight=(170*resources.displayMetrics.density).toInt()
    }
    private val state=TextView(a).apply{text="Готово к вводу";setPadding(4,14,4,14)}
    private val controls=mutableListOf<View>()
    private val stop:Button
    @Volatile private var cancel=false
    private fun row()=LinearLayout(a).also{view.addView(it)}
    private fun button(row:LinearLayout,title:String,action:()->Unit):Button{
        val b=Button(a).apply{text=title;isAllCaps=false;setOnClickListener{action()}}
        row.addView(b,LinearLayout.LayoutParams(0,-2,1f))
        return b
    }
    init{
        view.addView(TextView(a).apply{
            text="DPass-Link • пароль на вкладке Wi-Fi\nНа ПК: DPass.exe COM5 -terminal\nБыстрые показатели — сразу. Для команд оболочки: y + Enter на ПК."
        })
        val names=defaults.keys.toList()
        shell.adapter=ArrayAdapter(a,android.R.layout.simple_spinner_dropdown_item,names)
        shell.setSelection(names.indexOf(prefs.getString("shell","PowerShell")).coerceAtLeast(0))
        view.addView(shell)
        controls+=shell
        controls+=button(row(),"Быстрые показатели • без подтверждения"){
            val queries=linkedMapOf("Дата и время" to ":time","Время работы" to ":uptime",
                "Свободное место на домашнем диске" to ":space","Число логических процессоров" to ":cpu")
            AlertDialog.Builder(a).setTitle("Запросить с ПК")
                .setItems(queries.keys.toTypedArray()){_,index->
                    run(queries.values.elementAt(index))
                }.setNegativeButton("Отмена",null).show()
        }
        view.addView(command)
        controls+=command
        val presets=row()
        controls+=button(presets,"Пресеты"){choose(false)}
        controls+=button(presets,"Сохранить"){save()}
        controls+=button(presets,"Мои"){choose(true)}
        val actions=row()
        controls+=button(actions,"Отправить"){run()}
        stop=button(actions,"Стоп"){cancel=true;stopPending()}
        stop.isEnabled=false
        controls+=button(actions,"Очистить"){command.text.clear();result.text="";state.text=""}
        view.addView(state)
        view.addView(result)
    }
    private fun stopPending(){
        stop.isEnabled=false
        state.text="Остановка…"
    }
    private fun custom(mode:String):Map<String,String>{
        val obj=JSONObject(prefs.getString("user:$mode","{}")!!)
        return obj.keys().asSequence().sorted().associateWith{obj.getString(it)}
    }
    private fun choose(mine:Boolean){
        val mode=shell.selectedItem.toString()
        val items=if(mine)custom(mode) else defaults.getValue(mode)
        val titles=items.keys.toList()
        if(titles.isEmpty()){status("Введите команду и нажмите «Сохранить»");return}
        AlertDialog.Builder(a).setTitle(if(mine)"Мои • $mode" else mode)
            .setItems(titles.toTypedArray()){_,i->
                val title=titles[i]
                val line=items.getValue(title)
                fun fill(){command.setText(line);command.setSelection(line.length)}
                if(!mine)fill() else AlertDialog.Builder(a).setTitle(title).setMessage(line)
                    .setPositiveButton("Вставить"){_,_->fill()}
                    .setNeutralButton("Изменить"){_,_->fill();save(title)}
                    .setNegativeButton("Удалить"){_,_->
                        val obj=JSONObject(items);obj.remove(title)
                        prefs.edit().putString("user:$mode",obj.toString()).apply()
                    }.show()
            }.setNegativeButton("Закрыть",null).show()
    }
    private fun save(old:String?=null){
        val mode=shell.selectedItem.toString()
        val title=EditText(a).apply{hint="Название";setText(old.orEmpty());isSingleLine=true}
        val line=EditText(a).apply{hint="Команда";setText(command.text.toString());isSingleLine=true}
        val box=LinearLayout(a).apply{orientation=LinearLayout.VERTICAL;setPadding(38,12,38,12);addView(title);addView(line)}
        AlertDialog.Builder(a).setTitle("Мой пресет • $mode").setView(box)
            .setNegativeButton("Отмена",null).setPositiveButton("Сохранить"){_,_->
                val name=title.text.toString().trim()
                val text=line.text.toString().trim()
                if(name.isEmpty() || text.isEmpty()){status("Нужны название и команда");return@setPositiveButton}
                val obj=JSONObject(custom(mode))
                if(name!=old && obj.has(name)){status("Такое название уже есть в «Мои»");return@setPositiveButton}
                if(old!=null)obj.remove(old)
                obj.put(name,text)
                prefs.edit().putString("user:$mode",obj.toString()).apply()
                command.setText(text);command.setSelection(text.length)
                status("Сохранено в «Мои» • $mode")
            }.show()
    }
    private fun run(quick:String?=null){
        val mode=shell.selectedItem.toString()
        val line=quick?:command.text.toString().trim()
        if(line.isEmpty() || line.toByteArray().size>4096){status("Введите команду до 4096 байт");return}
        if(wifi.running){status("Дождитесь окончания операции");return}
        cancel=false
        if(!wifi.terminalJob({
            controls.forEach{it.isEnabled=true}
            stop.isEnabled=false
            state.text="Запрос завершён"
        }){execute(mode,line)})return
        prefs.edit().putString("shell",mode).apply()
        controls.forEach{it.isEnabled=false}
        result.text="";stop.isEnabled=true;state.text="Отправка…"
    }
    private fun execute(mode:String,line:String):String{
        var response=wifi.terminalRequest(JSONObject().put("action","submit").put("shell",mode).put("line",line))
        val id=response.getString("id")
        val output=ByteArrayOutputStream()
        var lastState=""
        while(true){
            val phase=response.getString("state")
            val bytes=Base64.decode(response.getString("bytes"),Base64.DEFAULT)
            output.write(bytes)
            val more=response.getBoolean("more")
            val done=phase !in listOf("pending","running","stopping") && !more
            if(lastState!=phase || bytes.isNotEmpty() || done){
                val text=output.toString("UTF-8")+
                    if(response.optBoolean("truncated"))"\n[Достигнут лимит 512 КиБ]" else ""
                a.runOnUiThread{
                    result.text=text
                    if(!cancel)state.text=if(phase=="pending")"На ПК: y + Enter — выполнить, n — отклонить" else "Выполняется…"
                }
                lastState=phase
            }
            if(done)return when(phase){
                "done"->"Код завершения: ${response.getInt("exit")}"
                "timeout"->"Превышено время выполнения"
                else->"Запрос отменён или отклонён"
            }
            if(!more && !cancel)Thread.sleep(450)
            response=wifi.terminalRequest(JSONObject().put("id",id).put("offset",output.size())
                .put("action",if(cancel && phase in listOf("pending","running"))"cancel" else "read"))
        }
    }
}
