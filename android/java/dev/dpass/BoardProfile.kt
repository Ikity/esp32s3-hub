package dev.dpass

import android.app.Activity
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject

internal data class ApCredentials(val prefix:String="esp32s3",val password:String="esp32s3Hub-32")
internal fun apCredentials(a:Activity):ApCredentials{
    val data=NetworkProfile(a,"board-ap").load()?:return ApCredentials()
    return ApCredentials(data.getString("prefix"),data.getString("password"))
}

internal class BoardProfile(private val a:Activity,private val ready:()->Boolean,
                            private val changed:(ApCredentials)->Unit){
    val view=LinearLayout(a).apply{orientation=LinearLayout.VERTICAL}
    private val store=NetworkProfile(a,"board-ap")
    private val prefix=EditText(a).apply{hint="Префикс AP • до 20 символов";isSingleLine=true;isSaveEnabled=false}
    private val password=EditText(a).apply{
        hint="Общий пароль AP и OTA • 8–63 ASCII";isSingleLine=true;isSaveEnabled=false
        inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    private val status=TextView(a)
    private val save:Button
    private val send:Button
    @Volatile private var closed=false
    @Volatile private var request:HttpURLConnection?=null
    private var current=ApCredentials()
    val busy get()=request!=null
    init{
        view.addView(TextView(a).apply{text="Общее имя и пароль всех точек платы\nПо умолчанию esp32s3-{Update,HID,Link,USB,Net,Share}, пароль esp32s3Hub-32.\nИзменение применяется после RESET и сохраняется при OTA. Запишите пароль: RESET его не сбрасывает."})
        view.addView(prefix);view.addView(password)
        save=Button(a).apply{text="Использовать в приложении";isAllCaps=false;setOnClickListener{saveLocally()}}
        send=Button(a).apply{text="Записать на плату по Wi-Fi";isAllCaps=false;setOnClickListener{sendToBoard()}}
        view.addView(save);view.addView(send);view.addView(status)
        try{current=apCredentials(a)}catch(_:Exception){status.text="Не удалось прочитать профиль AP"}
        prefix.setText(current.prefix);password.setText(current.password);changed(current)
    }
    private fun input():ApCredentials?{
        val p=prefix.text.toString();val pw=password.text.toString()
        if(!p.matches(Regex("[A-Za-z0-9_-]{1,20}")) || pw.length !in 8..63 || pw.any{it.code !in 32..126}){
            status.text="Префикс: A–Z, a–z, 0–9, _ или -, 1–20 символов. Пароль: 8–63 печатных ASCII.";return null
        }
        return ApCredentials(p,pw)
    }
    private fun persist(value:ApCredentials){
        store.save(JSONObject().put("prefix",value.prefix).put("password",value.password))
        current=value;changed(value)
    }
    private fun saveLocally(){
        val next=input()?:return
        try{persist(next);status.text="Сохранено только в приложении. Плата не изменена."}
        catch(_:Exception){status.text="Не удалось сохранить профиль"}
    }
    private fun sendToBoard(){
        if(!ready() || busy){status.text="Сначала завершите передачу, USB-диск или OTA";return}
        val next=input()?:return
        val cm=a.getSystemService(ConnectivityManager::class.java)
        val net=cm.allNetworks.firstOrNull{
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true &&
            cm.getLinkProperties(it)?.linkAddresses?.any{ip->ip.address.hostAddress?.startsWith("192.168.4.")==true}==true
        }
        if(net==null){status.text="Включите OTA по BLE и подключите телефон к текущей AP платы (192.168.4.1).";return}
        val old=current
        val conn=net.openConnection(URL("http://192.168.4.1/ap-profile")) as HttpURLConnection
        request=conn;save.isEnabled=false;send.isEnabled=false
        Thread({
            val result=try{
                conn.requestMethod="POST";conn.doOutput=true;conn.connectTimeout=6000;conn.readTimeout=10000
                conn.instanceFollowRedirects=false
                conn.setRequestProperty("Authorization","Basic "+Base64.encodeToString("admin:${old.password}".toByteArray(),Base64.NO_WRAP))
                conn.setRequestProperty("Content-Type","application/x-www-form-urlencoded; charset=UTF-8")
                val body="prefix="+URLEncoder.encode(next.prefix,"UTF-8")+"&password="+URLEncoder.encode(next.password,"UTF-8")
                conn.outputStream.use{it.write(body.toByteArray())}
                val code=conn.responseCode
                val reply=(if(code==200)conn.inputStream else conn.errorStream)?.bufferedReader()?.use{it.readText()}.orEmpty()
                check(code==200 && reply.startsWith("Saved;")){"HTTP $code. Нужна новая прошивка и текущий общий пароль."}
                "Записано на плату. Нажмите RESET. Новая сеть ${next.prefix}-… и пароль действуют во всех новых прошивках."
            }catch(e:Exception){"Настройки не подтверждены: ${e.message}"}
            finally{conn.disconnect();request=null}
            a.runOnUiThread{
                if(result.startsWith("Записано")){
                    try{persist(next)}catch(_:Exception){
                        if(!closed)status.text="На плате сохранено, но телефон не сохранил профиль. Запишите пароль и нажмите RESET."
                        if(!closed){save.isEnabled=true;send.isEnabled=true}
                        return@runOnUiThread
                    }
                }
                if(!closed){status.text=result;save.isEnabled=true;send.isEnabled=true}
            }
        },"ap-profile").start()
    }
    fun close(){closed=true;request?.disconnect()}
}
