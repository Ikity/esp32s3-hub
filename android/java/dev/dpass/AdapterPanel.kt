package dev.dpass

import android.app.Activity
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class AdapterPanel(private val a:Activity,private val send:(String,ByteArray?)->Unit){
    val view=LinearLayout(a).apply{orientation=LinearLayout.VERTICAL;setPadding(32,32,32,24)}
    private val network=EditText(a).apply{
        hint="SSID роутера, 2,4 ГГц";isSingleLine=true
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }
    private val password=EditText(a).apply{
        hint="Пароль WPA2";isSingleLine=true;isSaveEnabled=false
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    private val state=TextView(a).apply{textSize=16f;setPadding(0,20,0,20);setTextIsSelectable(true)}
    private fun button(label:String,action:()->Unit){
        view.addView(Button(a).apply{text=label;isAllCaps=false;setOnClickListener{action()}})
    }
    init{
        view.addView(TextView(a).apply{
            val version=a.packageManager.getPackageInfo(a.packageName,0).versionName
            text="DPass Hub $version • USB Ethernet (RNDIS)\nПри раздаче с телефона выберите 2,4 ГГц и WPA2."
        })
        view.addView(network);view.addView(password)
        button("Передать сеть и подключить"){
            val name=network.text.toString().toByteArray()
            val pass=password.text.toString().toByteArray()
            if(name.size !in 1..32 || pass.size !in 8..63){
                state.text="SSID: 1–32 байта, пароль: 8–63 байта"
            }else{
                val data=byteArrayOf(name.size.toByte(),pass.size.toByte())+name+pass
                pass.fill(0)
                send("CONFIG",data)
            }
        }
        view.addView(state)
        button("Проверить состояние и счётчики"){send("STATUS",null)}
        button("Включить адаптер"){send("START",null)}
        button("Выключить адаптер"){send("OFF",null)}
        button("Включить OTA"){send("SHOW",null)}
        button("Забыть сеть и выключить"){password.text.clear();send("CLEAR",null)}
        view.addView(TextView(a).apply{
            text="Без BLE: нажмите RESET, подключитесь к DPass-Net (DPassNet-32), откройте http://192.168.4.1/ • admin / DPassUpdate-32. Введите сеть и включите раздачу телефона после отправки формы.\n\nНастройки хранятся до RESET. Для смены прошивки нажмите «Включить OTA» или RESET, затем OTA → USB Ethernet."
        })
    }
    fun report(message:String){
        val time=java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.ROOT).format(java.util.Date())
        state.text="$message\n$time"
        if(message.startsWith("Роутер:"))password.text.clear()
    }
}
