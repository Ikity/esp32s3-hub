package dev.dpass

import android.app.Activity
import android.app.AlertDialog
import org.json.JSONObject
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class AdapterPanel(private val a:Activity,private val send:(String,ByteArray?)->Unit){
    val view=LinearLayout(a).apply{orientation=LinearLayout.VERTICAL;setPadding(32,32,32,24)}
    private val network=EditText(a).apply{
        hint="SSID роутера, 2,4 ГГц";isSingleLine=true;isSaveEnabled=false
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }
    private val password=EditText(a).apply{
        hint="Пароль WPA2";isSingleLine=true;isSaveEnabled=false
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    private val state=TextView(a).apply{textSize=16f;setPadding(0,20,0,20);setTextIsSelectable(true)}
    private fun field(label:String,secret:Boolean=false)=EditText(a).apply{
        hint=label;isSingleLine=true;isSaveEnabled=false
        inputType=InputType.TYPE_CLASS_TEXT or (if(secret)InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    }
    private val proxy=CheckBox(a).apply{text="Через SOCKS5 • TCP и DNS";isSaveEnabled=false}
    private val fallback=CheckBox(a).apply{text="Разрешить прямой TCP при сбое прокси (включая DNS)";isSaveEnabled=false}
    private val directPing=CheckBox(a).apply{text="Разрешить внешний ping напрямую, мимо SOCKS5";isSaveEnabled=false}
    private val routerDns=CheckBox(a).apply{text="DNS раздачи напрямую, мимо SOCKS5";isSaveEnabled=false}
    private val primary=field("Основной DNS • IPv4").apply{setText("8.8.8.8")}
    private val secondary=field("Резервный DNS • необязательно").apply{setText("9.9.9.9")}
    private val auth=CheckBox(a).apply{text="Авторизация по логину и паролю";isSaveEnabled=false}
    private val host=field("IPv4 сервера SOCKS5")
    private val gateway=CheckBox(a).apply{text="SOCKS5 на шлюзе / телефоне • адрес автоматически";isSaveEnabled=false}
    private val port=field("Порт").apply{inputType=InputType.TYPE_CLASS_NUMBER;setText("1080")}
    private val login=field("Логин • необязательно")
    private val secret=field("Пароль SOCKS5",true)
    private val share=CheckBox(a).apply{text="Раздавать по Wi-Fi • <префикс>-Share";isSaveEnabled=false}
    private val profile=NetworkProfile(a)
    private val texts=mapOf("ssid" to network,"wifi" to password,"host" to host,"port" to port,
        "login" to login,"secret" to secret,"primary" to primary,"secondary" to secondary)
    private val flags=linkedMapOf("share" to share,"proxy" to proxy,"auth" to auth,"fallback" to fallback,"gateway" to gateway,"directPing" to directPing,"routerDns" to routerDns)
    private var lastSaved=""
    private fun serialize()=JSONObject().apply{
        texts.forEach{(key,field)->put(key,field.text.toString())}
        flags.forEach{(key,box)->put(key,box.isChecked)}
    }
    fun save(){
        val data=serialize()
        if(data.toString()==lastSaved)return
        try{
            profile.save(data)
            lastSaved=data.toString()
        }catch(_:Exception){state.text="Не удалось сохранить настройки на телефоне."}
    }
    private fun restore(){
        try{
            profile.load()?.let{data->
                flags.forEach{(key,box)->box.isChecked=data.optBoolean(key)}
                texts.forEach{(key,field)->if(data.has(key))field.setText(data.getString(key))}
            }
        }catch(_:Exception){state.text="Не удалось прочитать сохранённые настройки. Введите их заново."}
        lastSaved=serialize().toString()
    }
    private fun forget(){
        profile.clear()
        flags.values.forEach{it.isChecked=false}
        texts.values.forEach{it.text.clear()}
        port.setText("1080")
        primary.setText("8.8.8.8");secondary.setText("9.9.9.9")
        lastSaved=serialize().toString()
        state.text="Настройки удалены с телефона."
    }
    fun chooseNetwork(results:List<Pair<String,Int>>){
        if(a.isFinishing || a.isDestroyed || results.isEmpty())return
        val labels=results.map{(name,signal)->"$name   •   $signal дБм"}.toTypedArray()
        AlertDialog.Builder(a).setTitle("Сети 2,4 ГГц рядом с ESP32")
            .setItems(labels){_,index->
                val ssid=results[index].first
                if(ssid!=network.text.toString())password.text.clear()
                network.setText(ssid)
                password.requestFocus()
            }.setNegativeButton("Отмена",null).show()
    }
    private fun configure(){
        val name=network.text.toString().toByteArray()
        val pass=password.text.toString().toByteArray()
        val reuse=pass.isEmpty() && name.isEmpty()
        if(!reuse && (name.size !in 1..32 || pass.size !in 8..63)){
            state.text="SSID: 1–32 байта, пароль: 8–63 байта. Для прежней сети оставьте оба поля пустыми.";return
        }
        val use=proxy.isChecked
        val manual=use && !gateway.isChecked
        val address=if(manual)host.text.toString().trim().split('.').map{it.toIntOrNull()?:-1} else listOf(0,0,0,0)
        val p=if(use)port.text.toString().toIntOrNull()?:0 else 0
        if((manual && (address.size!=4 || address.any{it !in 0..255} || address[0] !in 1..223 || address[0]==127)) || (use && p !in 1..65535)){
            state.text="Укажите IPv4 сервера и порт 1–65535.";return
        }
        fun bytes(v:EditText,on:Boolean)=if(on)v.text.toString().toByteArray() else byteArrayOf()
        val credentials=use && auth.isChecked
        val user=bytes(login,credentials);val key=bytes(secret,credentials)
        val access=if(share.isChecked)"enabled!".toByteArray() else byteArrayOf()
        if(credentials && (user.size !in 1..32 || key.size !in 1..32)){
            state.text="Для авторизации нужны и логин, и пароль, до 32 байт каждый.";return
        }
        val fields=listOf(name,pass,user,key,access)
        val custom=use && !routerDns.isChecked
        val data=ByteArray(13+fields.sumOf{it.size}+if(custom)8 else 0)
        data[0]=0xfe.toByte();data[1]=if(use && fallback.isChecked)1 else 0
        if(use && gateway.isChecked)data[1]=(data[1].toInt() or 2).toByte()
        if(use && directPing.isChecked)data[1]=(data[1].toInt() or 4).toByte()
        if(use)data[1]=(data[1].toInt() or (if(custom)8 else 16)).toByte()
        if(custom){
            listOf(primary,secondary).forEachIndexed{i,field->
                val text=field.text.toString().trim()
                if(i==1 && text.isEmpty())return@forEachIndexed
                val parts=text.split('.').map{it.toIntOrNull()?:-1}
                if(parts.size!=4 || parts.any{it !in 0..255} || parts[0] !in 1..223 || parts[0]==127){
                    field.error="Укажите IPv4 DNS";field.requestFocus();return
                }
                parts.forEachIndexed{j,v->data[data.size-8+4*i+j]=v.toByte()}
            }
        }
        address.forEachIndexed{i,v->data[2+i]=v.toByte()}
        data[6]=(p shr 8).toByte();data[7]=p.toByte()
        var index=13
        fields.forEachIndexed{i,v->data[8+i]=v.size.toByte();v.copyInto(data,index);index+=v.size;v.fill(0)}
        save()
        send("CONFIG",data)
    }
    private fun button(label:String,action:()->Unit){
        view.addView(Button(a).apply{text=label;isAllCaps=false;setOnClickListener{action()}})
    }
    init{
        view.addView(TextView(a).apply{
            val version=a.packageManager.getPackageInfo(a.packageName,0).versionName
            text="ESP32S3 Hub $version • USB Ethernet / Wi-Fi\nРоутер: 2,4 ГГц и WPA2. Настройки автоматически сохраняются на телефоне в зашифрованном виде."
        })
        button("Выбрать доступную сеть (SSID)"){send("SCAN",null)}
        view.addView(network);view.addView(password)
        view.addView(PasswordToggle(password))
        view.addView(share)
        view.addView(TextView(a).apply{text="Имя и пароль AP, включая Share, общие для всех прошивок. Изменяются в «Настройки»."})
        view.addView(proxy)
        val options=LinearLayout(a).apply{
            orientation=LinearLayout.VERTICAL;visibility=View.GONE
            listOf(gateway,host,port,auth,login,secret).forEach{addView(it)}
            val reveal=PasswordToggle(secret).apply{visibility=View.GONE}
            addView(reveal)
            addView(TextView(a).apply{text="DNS через SOCKS5 • основной и резервный IPv4"})
            listOf(primary,secondary,routerDns,fallback,directPing).forEach{addView(it)}
            routerDns.setOnCheckedChangeListener{_,v->primary.isEnabled=!v;secondary.isEnabled=!v}
            gateway.setOnCheckedChangeListener{_,v->host.isEnabled=!v}
            addView(TextView(a).apply{text="Для прокси на телефоне-раздатчике включите автоматический адрес. На телефоне разрешите доступ к SOCKS5 из локальной сети. Ручной адрес сохранится."})
            login.visibility=View.GONE;secret.visibility=View.GONE
            auth.setOnCheckedChangeListener{_,v->
                login.visibility=if(v)View.VISIBLE else View.GONE
                secret.visibility=login.visibility
                reveal.visibility=login.visibility
                if(!v)reveal.isChecked=false
            }
            addView(TextView(a).apply{text="Обычные DNS-запросы идут через SOCKS5 по TCP:53 или напрямую к DNS раздачи по UDP. В последнем случае раздача видит запросы. QUIC заблокирован. SOCKS5 сам не шифрует соединение."})
        }
        view.addView(options)
        val apply=Button(a).apply{isAllCaps=false;text="Подключить напрямую";setOnClickListener{configure()}}
        proxy.setOnCheckedChangeListener{_,v->
            options.visibility=if(v)View.VISIBLE else View.GONE
            if(!v)PasswordToggle.hideAll(options)
            apply.text=if(v)"Подключить через SOCKS5" else "Подключить напрямую"
            if(!v){fallback.isChecked=false;directPing.isChecked=false;routerDns.isChecked=false}
        }
        view.addView(apply)
        view.addView(state)
        button("Проверить состояние и счётчики"){send("STATUS",null)}
        button("Повторить последние настройки платы"){send("START",null)}
        button("Выключить адаптер"){send("OFF",null)}
        button("Включить OTA"){send("SHOW",null)}
        button("Удалить настройки с телефона"){forget()}
        button("Забыть сеть и выключить"){forget();send("CLEAR",null)}
        view.addView(TextView(a).apply{
            text="USB Ethernet: ПК получает интернет по USB. В Wi-Fi режиме включите Share.\n\nПараметры внешней сети хранятся до RESET. Общий профиль AP сохраняется между перезагрузками и прошивками. По умолчанию OTA: esp32s3-Net • esp32s3Hub-32 • http://192.168.4.1/ • admin. Для изменения профиля откройте «Настройки»."
        })
        restore()
    }
    fun report(message:String){
        val time=java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.ROOT).format(java.util.Date())
        state.text="$message\n$time"
    }
}
