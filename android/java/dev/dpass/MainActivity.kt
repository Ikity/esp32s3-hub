package dev.dpass

import android.Manifest
import android.widget.ScrollView
import android.widget.ViewFlipper
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.location.LocationManager
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import dev.dpass.ota.FirmwareSwitcher

class MainActivity : com.elysium.keyboardcontroller.MainActivity() {
    private lateinit var wifi: WifiPanel
    private lateinit var storage: StoragePanel
    private lateinit var ethernet: AdapterPanel
    private val netService=UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153860")
    private val netConfig=UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153861")
    private val netState=UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153862")
    private var routerData:ByteArray?=null
    private var command: String? = null
    private val wifiService = UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153850")
    private val wifiControl = UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153851")
    private val serviceId = UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153840")
    private val rxId = UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153841")
    private val txId = UUID.fromString("9ad17663-0a6e-3ba6-8e46-b0897e153842")
    private val cccdId = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var pick: Button
    private lateinit var send: Button
    private lateinit var receive: Button
    private lateinit var pathInput: EditText
    private lateinit var firmwareButton: Button
    private lateinit var firmwareSwitcher: FirmwareSwitcher
    private lateinit var boardProfile:BoardProfile
    private var selected: Uri? = null
    private var target: Uri? = null
    private var requestedPath = ""
    private var downloading = false
    private class Connection(val downloading: Boolean, val uri: Uri?, val requestedPath: String) {
        @Volatile var gatt: BluetoothGatt? = null
        var rx: BluetoothGattCharacteristic? = null
        var mtu = 23
        var sequence = 0
        var sentSettings=0
        var retries=0
        @Volatile var stage="подключение"
        @Volatile var statusOnly=false
        @Volatile var workerStarted = false
        var notificationsRequested = false
        var scannerCallback: ScanCallback? = null
        val events = LinkedBlockingQueue<Event>()
    }
    @Volatile private var connection: Connection? = null
    private var busy = false
    private var scanning = false
    private var stopped = false

    private data class Event(val type: String, val code: Int = 0, val data: ByteArray = byteArrayOf(), val sequence: Int = 0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        pick = Button(this).apply { text = "Выбрать файл" }
        send = Button(this).apply { text = "Отправить на ПК"; isEnabled = false }
        pathInput = EditText(this).apply {
            hint = "Путь относительно папки -share"
            isSingleLine = true
        }
        receive = Button(this).apply { text = "Скачать с ПК" }
        status = TextView(this).apply { text = "ESP32S3 Hub  •  Подключите ESP32-S3 к ПК"; setPadding(32,18,32,18) }
        firmwareButton = Button(this).apply { text = "Обновить прошивку (OTA)";isAllCaps=false }
        firmwareSwitcher = FirmwareSwitcher(this) { updating ->
            pauseHid(updating)
            pick.isEnabled = !updating && !busy
            send.isEnabled = !updating && !busy && selected != null
            receive.isEnabled = !updating && !busy
            pathInput.isEnabled = !updating && !busy
            firmwareButton.isEnabled = !updating && !busy
        }
        firmwareButton.setOnClickListener {
            if(storage.running) show("Сначала извлеките диск на ПК и отключите его на вкладке USB")
            else if (!busy && !wifi.running && !boardProfile.busy) firmwareSwitcher.show()
        }
        layout.addView(TextView(this).apply { text = "DPass BLE  •  До 16 МиБ\nЗапустите DPass на компьютере." })
        layout.addView(pick, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2))
        layout.addView(send, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2))
        layout.addView(pathInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2))
        layout.addView(receive, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabs = LinearLayout(this)
        val pages = ViewFlipper(this)
        storage=StoragePanel(this,{!busy && !wifi.running && !firmwareSwitcher.isBusy},{show(it)})
        wifi = WifiPanel(this, { !busy && !storage.running && !firmwareSwitcher.isBusy }, { show(it) })
        pages.addView(ScrollView(this).apply { addView(wifi.view) })
        pages.addView(ScrollView(this).apply { addView(layout) })
        pages.addView(hidPanel)
        pages.addView(ScrollView(this).apply {addView(storage.view)})
        val settingsPage=LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32,48,32,32)
            addView(TextView(this@MainActivity).apply {
                text = "Прошивки ESP32-S3\nЕсли телефон уже в сети платы, сразу выберите, что установить. Иначе включите точку платы по BLE и выберите подключение в меню OTA."
            })
            addView(firmwareButton)
            addView(Button(this@MainActivity).apply{
                text="Подключиться к Wi-Fi платы";isAllCaps=false
                setOnClickListener {
                    if(storage.running || busy || wifi.running || boardProfile.busy || firmwareSwitcher.isBusy)
                        show("Сначала завершите текущую операцию")
                    else firmwareSwitcher.connectOnly()
                }
            })
            boardProfile=BoardProfile(this@MainActivity,firmwareSwitcher,{!busy && !storage.running && !wifi.running && !firmwareSwitcher.isBusy}){
                firmwareSwitcher.setApProfile(it.prefix,it.password)
            }
            addView(boardProfile.view)
        }
        fun select(index: Int) {
            if(pages.displayedChild!=index)PasswordToggle.hideAll(pages.currentView)
            if (pages.displayedChild == 2 && index != 2) pauseHid(false)
            pages.displayedChild = index
            for (i in 0 until tabs.childCount) {
                val tab = tabs.getChildAt(i) as Button
                tab.setBackgroundColor(if (i == index) 0xff5de1e6.toInt() else 0xff182735.toInt())
                tab.setTextColor(if (i == index) 0xff0d1721.toInt() else -1)
            }
        }
        val terminal=TerminalPanel(this,wifi){show(it)}
        pages.addView(ScrollView(this).apply {addView(terminal.view)})
        ethernet=AdapterPanel(this){cmd,data->
            if(storage.running || busy || wifi.running || firmwareSwitcher.isBusy || boardProfile.busy){
                data?.fill(0);show("Дождитесь окончания операции")
            }else{
                routerData?.fill(0);routerData=data
                downloading=false;command="NET:$cmd";checkPermissionsAndScan()
            }
        }
        pages.addView(ScrollView(this).apply{addView(ethernet.view)})
        pages.addView(ScrollView(this).apply{addView(settingsPage)})
        listOf("Wi-Fi","BLE","HID","USB","Терминал","Сеть","Настройки").forEachIndexed { i,title ->
            tabs.addView(Button(this).apply {
                text=title;isAllCaps=false;textSize=13f;setPadding(0,0,0,0)
                setOnClickListener { select(i) }
            }, LinearLayout.LayoutParams(0,-2,if(i==4 || i==6)1.6f else 1f))
        }
        select(if(storage.running)3 else 0)
        root.addView(tabs)
        val radioBar=LinearLayout(this).apply {gravity=android.view.Gravity.CENTER_VERTICAL}
        radioBar.addView(TextView(this).apply {text="  Wi-Fi\n  по BLE  ";textSize=12f})
        for((title,cmd) in listOf("Скрытая" to "ON","Видимая" to "SHOW","Выкл." to "OFF")){
            radioBar.addView(Button(this).apply {
                text=title;isAllCaps=false;textSize=14f;setPadding(0,0,0,0)
                setOnClickListener {
                    if(storage.running)show("Сначала отключите USB-диск")
                    else if(busy || wifi.running || firmwareSwitcher.isBusy)show("Дождитесь окончания операции")
                    else {downloading=false;command=if(pages.displayedChild==5)"NET:$cmd" else cmd;checkPermissionsAndScan()}
                }
            },LinearLayout.LayoutParams(0,-2,1f))
        }
        root.addView(radioBar)
        root.addView(pages,LinearLayout.LayoutParams(-1,0,1f))
        root.addView(status)
        setContentView(root)
        pick.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
            }, 1)
        }
        send.setOnClickListener { if(!wifi.running && !storage.running) { command=null; downloading = false; checkPermissionsAndScan() } }
        receive.setOnClickListener {
            if(wifi.running || storage.running) return@setOnClickListener
            command=null
            val path = pathInput.text.toString().trim()
            if (path.isEmpty() || path.toByteArray(Charsets.UTF_8).size > 500) {
                show("Введите имя файла или полный путь (до 500 байт).")
                return@setOnClickListener
            }
            requestedPath = path
            downloading = true
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = "application/octet-stream"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_TITLE, path.replace('\\', '/').substringAfterLast('/'))
            }, 3)
        }
    }

    @Deprecated("For compatibility with API 26")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && requestCode in 50..52) wifi.result(requestCode,data)
        if (resultCode == RESULT_OK && requestCode in 60..62) storage.result(requestCode,data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            selected = data?.data
            send.isEnabled = selected != null && !busy
            show("Файл выбран. Запустите Windows-клиент, затем нажмите «Отправить».")
        }
        if (requestCode == 3 && resultCode == RESULT_OK) {
            target = data?.data
            if (target != null) checkPermissionsAndScan()
        }
    }

    private fun show(message: String, session: Connection? = null) = runOnUiThread {
        if (session == null || connection === session) status.text = message
    }

    private fun checkPermissionsAndScan() {
        val permissions = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 2) else scan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grants)
        if (firmwareSwitcher.onPermissionsResult(requestCode, grants)) return
        if (requestCode == 2 && grants.isNotEmpty() && grants.all { it == PackageManager.PERMISSION_GRANTED }) scan()
        else if (requestCode == 2) {
            discardTarget()
            show("Для поиска ESP32 нужно разрешение Bluetooth.")
        }
    }

    private fun discardTarget() {
        val uri = target ?: return
        target = null
        try { contentResolver.delete(uri, null, null) } catch (_: Exception) { }
    }

    @Suppress("MissingPermission")
    private fun scan() {
        if (busy || firmwareSwitcher.isBusy) return
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            discardTarget(); show("Включите Bluetooth."); return
        }
        if (Build.VERSION.SDK_INT < 31) {
            val location = getSystemService(LocationManager::class.java)
            val enabled = if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled else
                location.isProviderEnabled(LocationManager.GPS_PROVIDER) || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            if (!enabled) {
                discardTarget(); show("Для поиска BLE на Android 8–11 включите «Местоположение» в настройках телефона. GPS-координаты приложение не запрашивает."); return
            }
        }
        busy = true; stopped = false; send.isEnabled = false; pick.isEnabled = false
        receive.isEnabled = false; pathInput.isEnabled = false
        firmwareButton.isEnabled = false
        val session = Connection(downloading, if (downloading) target else selected, requestedPath)
        connection = session
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val radio = command != null
        val net=command?.startsWith("NET:")==true
        show(if(net)"Ищу DP-NET по BLE…" else if(radio) "Ищу управление точкой по BLE…" else "Ищу DPass-S3…")
        scanning = true
        val scannerCallback = scanCallbacks(session)
        session.scannerCallback = scannerCallback
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) { finishTransfer("BLE-сканер недоступен. Выключите и включите Bluetooth.", session); return }
        val filters = mutableListOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceId)).build(),
            ScanFilter.Builder().setDeviceName("DPass-S3").build()
        )
        if(radio) filters.add(ScanFilter.Builder().setServiceUuid(ParcelUuid(wifiService)).build())
        if(net)filters.clear()
        if(radio)filters.add(ScanFilter.Builder().setServiceUuid(ParcelUuid(netService)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        try { scanner.startScan(filters, settings, scannerCallback) }
        catch (e: Exception) { finishTransfer("Не удалось запустить BLE-поиск: ${e.message}", session); return }
        main.postDelayed({
            if (scanning && connection === session) {
                scanner.stopScan(scannerCallback)
                scanning = false
                finishTransfer(if(net)"DP-NET не найден. Установите USB Ethernet или DPass Wi-Fi через OTA." else if(radio) "Управление не найдено. Для старой прошивки нажмите RESET и обновите её через OTA." else "DPass-S3 не найден. Проверьте прошивку BLE.", session)
            }
        }, 20000)
    }

    private fun scanCallbacks(session: Connection) = object : ScanCallback() {
        @Suppress("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (connection !== session || !scanning) return
            val record = result.scanRecord
            val hasService = record?.serviceUuids?.any { it.uuid == serviceId } == true
            if (command==null && !DPassDiscovery.matches(record?.deviceName, hasService)) return
            scanning = false
            getSystemService(BluetoothManager::class.java).adapter.bluetoothLeScanner.stopScan(this)
            connectDevice(session,result.device)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
        }

        override fun onScanFailed(errorCode: Int) = finishTransfer(
            if (errorCode == 6) "Android временно ограничил BLE-поиск. Подождите 30 секунд и повторите."
            else "Ошибка BLE-сканирования: $errorCode. Выключите и включите Bluetooth.", session)
    }

    @Suppress("MissingPermission")
    private fun connectDevice(session:Connection,device:BluetoothDevice){
        if(connection!==session)return
        val net=command?.startsWith("NET:")==true
        fun open(){
            if(connection!==session)return
            session.stage="соединение"
            show("Подключаюсь по BLE…",session)
            session.gatt=device.connectGatt(this,false,callbacks(session),BluetoothDevice.TRANSPORT_LE)
            if(session.gatt==null)finishTransfer("Не удалось открыть BLE",session)
        }
        main.postDelayed({
            if(connection===session && !session.workerStarted)
                finishTransfer("Тайм-аут BLE: ${session.stage}. Повторите подключение.",session)
        },if(net)120000L else 20000L)
        if((command!="NET:CONFIG" && command!="NET:SCAN") || session.statusOnly || device.bondState==BluetoothDevice.BOND_BONDED){
            open();return
        }
        // Android can report 133 if ATT reads overlap the initial pairing.
        // Do the bond first, then open a fresh LE connection after it settles.
        session.stage="сопряжение"
        show("Подтвердите сопряжение с DP-NET…",session)
        if(device.bondState==BluetoothDevice.BOND_NONE && !device.createBond()){
            finishTransfer("Не удалось начать сопряжение с DP-NET",session);return
        }
        val start=android.os.SystemClock.elapsedRealtime()
        fun awaitBond(){
            if(connection!==session)return
            val elapsed=android.os.SystemClock.elapsedRealtime()-start
            when{
                device.bondState==BluetoothDevice.BOND_BONDED->main.postDelayed({open()},1200)
                elapsed>45000 || (elapsed>3000 && device.bondState==BluetoothDevice.BOND_NONE)->
                    finishTransfer("Сопряжение не завершилось. Удалите DP-NET в Bluetooth и повторите.",session)
                else->main.postDelayed({awaitBond()},300)
            }
        }
        awaitBond()
    }

    @Suppress("MissingPermission")
    private fun adapterError(session:Connection,g:BluetoothGatt,code:Int)=runOnUiThread{
        if(connection!==session)return@runOnUiThread
        val details="DP-NET: ${session.stage}, BLE $code"
        if(session.retries>=2 || code !in listOf(5,8,15,19,22,62,133)){
            finishTransfer("$details. Проверьте состояние или откройте 192.168.4.1 в сети DPass-Net.",session)
            return@runOnUiThread
        }
        val next=Connection(false,null,"")
        next.retries=session.retries+1
        next.statusOnly=session.statusOnly
        connection=next
        val device=g.device
        g.disconnect();g.close()
        show("$details • повтор ${next.retries}/2",next)
        main.postDelayed({connectDevice(next,device)},1200L*next.retries)
    }

    @Suppress("MissingPermission","DEPRECATION")
    private fun callbacks(session: Connection) = object : BluetoothGattCallback() {
        private var scanSent=false
        private var scanPolls=0
        private fun pollNetworks(g:BluetoothGatt,c:BluetoothGattCharacteristic){
            if(++scanPolls>24)return finishTransfer("Плата не завершила поиск сетей. Повторите.",session)
            main.postDelayed({
                if(connection===session && !g.readCharacteristic(c))
                    finishTransfer("Не удалось получить список сетей",session)
            },500)
        }
        private fun readNetworks(g:BluetoothGatt,c:BluetoothGattCharacteristic,value:ByteArray?){
            if(value==null || value.size<2 || value[0] !in byteArrayOf(50,51))
                return finishTransfer("Для выбора SSID обновите прошивку USB Ethernet или DPass Wi-Fi до 0.6.1.",session)
            if(!scanSent){
                scanSent=true
                session.stage="поиск сетей 2,4 ГГц"
                show("ESP32 ищет сети 2,4 ГГц…",session)
                c.value=byteArrayOf('?'.code.toByte())
                if(!g.writeCharacteristic(c))finishTransfer("Не удалось начать поиск сетей",session)
                return
            }
            when(value[1].toInt().toChar()){
                'W'->pollNetworks(g,c)
                'L'->{
                    val results=runCatching{decodeNetworks(value)}.getOrNull()
                        ?:return finishTransfer("Неполный список сетей. Повторите поиск.",session)
                    val text=if(results.isEmpty())"Сети 2,4 ГГц не найдены. Можно ввести SSID вручную." else "Найдено сетей: ${results.size}"
                    finishTransfer(text,session,networks=results)
                }
                'E'->finishTransfer("Плата занята или поиск не удался. Повторите после подключения.",session)
                else->finishTransfer("Для выбора SSID обновите прошивку до 0.6.1.",session)
            }
        }
        private fun readStatus(g:BluetoothGatt,delay:Long=0){
            main.postDelayed({
                if(connection===session){
                    session.stage="чтение статуса"
                    val c=g.getService(netService)?.getCharacteristic(netState)
                    if(c==null || !g.readCharacteristic(c))finishTransfer("Нет статуса DP-NET",session)
                }
            },delay)
        }
        private fun writeSettings(g:BluetoothGatt,c:BluetoothGattCharacteristic){
            val data=routerData?:return finishTransfer("Повторите ввод сети",session)
            val start=session.sentSettings
            if(start==data.size){
                data.fill(0);routerData=null
                session.statusOnly=true
                show("Ожидание адреса от роутера…",session)
                readStatus(g,1200)
                return
            }
            val end=minOf(start+19,data.size)
            session.stage="настройки ${start/19+1}/${(data.size+18)/19}"
            c.value=byteArrayOf(start.toByte())+data.copyOfRange(start,end)
            session.sentSettings=end
            // If the last ACK is lost, query status instead of restarting Wi-Fi.
            if(end==data.size)session.statusOnly=true
            if(!g.writeCharacteristic(c))finishTransfer("Не удалось отправить настройки",session)
        }
        private fun read(g:BluetoothGatt,c:BluetoothGattCharacteristic,value:ByteArray?,code:Int){
            if(connection!==session)return
            if(code!=0){adapterError(session,g,code);return}
            if(c.uuid==netConfig){
                if(command=="NET:SCAN"){readNetworks(g,c,value);return}
                val version=value?.firstOrNull()
                if(((routerData?.getOrNull(1)?.toInt()?:0) and 24)!=0 && value?.getOrNull(3)!='D'.code.toByte()){
                    finishTransfer("Для настройки DNS обновите USB Ethernet или DPass Wi-Fi до 0.6.5 через OTA.",session);return
                }
                if(routerData?.getOrNull(1)?.toInt()?.and(4)==4 && value?.getOrNull(2)!='I'.code.toByte()){
                    finishTransfer("Для прямого ping обновите прошивку до 0.6.4 через OTA.",session);return
                }
                val autoGateway=routerData?.getOrNull(1)?.toInt()?.and(2)==2
                if((version!=50.toByte() && version!=51.toByte()) || (autoGateway && version!=51.toByte())){
                    finishTransfer("Для этих настроек обновите прошивку USB Ethernet или DPass Wi-Fi до 0.6.2 через OTA.",session);return
                }
                writeSettings(g,c);return
            }
            if(c.uuid!=netState)return
            val raw=value?.toString(Charsets.UTF_8)?.substringBefore('\u0000').orEmpty()
            val s=raw.substringBefore('|')
            val usb=when(raw.substringAfter('|',"").substringBefore('|')){
                "R"->" • RNDIS: запросы ПК получены"
                "U"->" • USB: ПК подключён, нет запросов RNDIS"
                "W"->" • USB: ожидание ПК"
                "F"->" • USB не запущен"
                "A"->" • DPass Wi-Fi"
                else->""
            }
            if(s=="CONNECTING" && command!="NET:STATUS"){readStatus(g,1500);return}
            val apPrefix=runCatching{apCredentials(this@MainActivity).prefix}.getOrDefault("esp32s3")
            val msg=when(s){
                "OTA"->if(usb.contains("DPass Wi-Fi"))"OTA включено • $apPrefix-Link" else "OTA включено • $apPrefix-Net"
                "HIDDEN"->if(usb.contains("DPass Wi-Fi"))"OTA включено • скрытая $apPrefix-Link" else "OTA включено • скрытая $apPrefix-Net"
                "OFF"->"Адаптер и точка выключены"
                "CLEARED"->"Настройки сети удалены"
                "CONNECTING"->"Подключение к роутеру…"
                "DELAY"->"Ожидание включения раздачи…"
                "WIFI FAILED"->"Не удалось подключиться: проверьте SSID, пароль и 2,4 ГГц"
                "USB FAILED"->"Ошибка запуска USB Ethernet"
                "NO CONFIG"->"После RESET передайте настройки роутера"
                "NEED AP"->"Для DPass Wi-Fi включите раздачу DPass-Share и задайте пароль."
                "AP FAILED"->"Не удалось запустить точку доступа."
                "PROXY ADDRESS"->"Адрес SOCKS5 указывает на саму плату или недоступен. Выберите шлюз / телефон либо адрес другого сервера."
                else->if(s.startsWith("IP "))"Адрес платы: ${s.drop(3)}" else "DP-NET: $s"
            }
            val diagnostics=raw.substringAfter('|',"").substringAfter('|',"")
            finishTransfer(msg+usb,session,diagnostics)
        }
        override fun onCharacteristicRead(g:BluetoothGatt,c:BluetoothGattCharacteristic,value:ByteArray,status:Int)=read(g,c,value,status)
        @Deprecated("API 26–32")
        override fun onCharacteristicRead(g:BluetoothGatt,c:BluetoothGattCharacteristic,status:Int)=read(g,c,c.value,status)
        @Suppress("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (connection !== session) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if(command?.startsWith("NET:")==true){
                    session.stage="поиск сервиса"
                    main.postDelayed({
                        if(connection===session && !g.discoverServices())adapterError(session,g,133)
                    },600)
                    return
                }
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (!g.discoverServices()) finishTransfer("Не удалось начать поиск BLE-сервиса", session)
            } else {
                if(command?.startsWith("NET:")==true){
                    adapterError(session,g,status);return
                }
                session.events.offer(Event("disconnect"))
                finishTransfer("Связь BLE прервана: $status", session)
            }
        }

        @Suppress("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (connection !== session) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if(command?.startsWith("NET:")==true)adapterError(session,g,status)
                else finishTransfer("Сервис BLE недоступен",session)
                return
            }
            command?.let { cmd ->
                val net=g.getService(netService)
                if(cmd=="NET:STATUS" || session.statusOnly){readStatus(g);return}
                if(cmd=="NET:CONFIG" || cmd=="NET:SCAN"){
                    val config=net?.getCharacteristic(netConfig)
                    session.stage="проверка шифрования"
                    show("Проверяю защищённое соединение…",session)
                    if(config==null || !g.readCharacteristic(config))finishTransfer("Нет защищённого канала DP-NET",session)
                    return
                }
                val c=g.getService(wifiService)?.getCharacteristic(wifiControl)
                    ?:g.getService(serviceId)?.getCharacteristic(wifiControl)
                    ?:net?.getCharacteristic(wifiControl)
                if(c==null){finishTransfer("Обновите текущую прошивку через OTA для управления Wi-Fi",session);return}
                c.value=cmd.removePrefix("NET:").toByteArray()
                session.stage="команда адаптера"
                session.statusOnly=net!=null
                if(!g.writeCharacteristic(c)) finishTransfer("Не удалось передать команду",session)
                return
            }
            session.rx = g.getService(serviceId)?.getCharacteristic(rxId)
            if (session.rx == null || g.getService(serviceId)?.getCharacteristic(txId) == null) {
                finishTransfer("Неверная прошивка ESP32", session); return
            }
            if (!g.requestMtu(247)) enableNotifications(g)
        }

        @Suppress("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) {
            if (connection !== session || session.workerStarted || command!=null) return
            if (status == BluetoothGatt.GATT_SUCCESS) session.mtu = value
            enableNotifications(g)
        }

        @Suppress("MissingPermission", "DEPRECATION")
        private fun enableNotifications(g: BluetoothGatt) {
            if (connection !== session || session.notificationsRequested) return
            val tx = g.getService(serviceId)?.getCharacteristic(txId) ?: return
            val descriptor = tx.getDescriptor(cccdId) ?: run { finishTransfer("Нет BLE CCCD", session); return }
            if (!g.setCharacteristicNotification(tx, true)) { finishTransfer("Не включились BLE-уведомления", session); return }
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            session.notificationsRequested = true
            val ok = if (Build.VERSION.SDK_INT >= 33)
                g.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
            else { descriptor.value = value; g.writeDescriptor(descriptor) }
            if (!ok) finishTransfer("Не удалось подписаться на уведомления", session)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (connection !== session || descriptor.uuid != cccdId || session.workerStarted) return
            if (status != BluetoothGatt.GATT_SUCCESS) { finishTransfer("Не удалось подписаться: $status", session); return }
            session.workerStarted = true
            Thread({ if (session.downloading) download(session) else transfer(session) }, "dpass-transfer").start()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if(connection===session && characteristic.uuid==netConfig){
                if(command=="NET:SCAN"){
                    if(status==0)pollNetworks(g,characteristic) else adapterError(session,g,status)
                    return
                }
                if(status==0)writeSettings(g,characteristic) else {
                    if(status==5 || status==15)session.statusOnly=false
                    adapterError(session,g,status)
                }
                return
            }
            if(connection===session && characteristic.uuid==wifiControl){
                if(status==0 && g.getService(netService)!=null){readStatus(g,1000);return}
                val mode=when(command){"OFF"->"выключить";"SHOW"->"видимая сеть";else->"скрытая сеть"}
                finishTransfer(if(status==0) "Wi-Fi: команда принята • $mode" else "Ошибка BLE: $status",session)
                return
            }
            if (connection === session && characteristic.uuid == rxId) session.events.offer(Event("write", status))
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (connection !== session || characteristic.uuid != txId) return
            if (value.size < 6 || value[0] != 0x0a.toByte()) {
                session.events.offer(Event("legacy")); return
            }
            val sequence = ByteBuffer.wrap(value, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            session.events.offer(Event("ack", value[5].toInt() and 255, value.copyOfRange(6, value.size), sequence))
        }

        @Deprecated("For compatibility with API 26")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            onCharacteristicChanged(g, characteristic, characteristic.value ?: byteArrayOf())
        }
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun sendPacket(session: Connection, value: ByteArray): ByteArray {
        val g = session.gatt ?: error("Нет соединения")
        val characteristic = session.rx ?: error("Нет BLE RX")
        val sequence = ++session.sequence
        val packet = ByteBuffer.allocate(value.size + 5).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x0a.toByte()).putInt(sequence).put(value).array()
        repeat(3) { attempt ->
            check(connection === session) { "Соединение закрыто" }
            val ok = if (Build.VERSION.SDK_INT >= 33)
                g.writeCharacteristic(characteristic, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
            else {
                characteristic.value = packet
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                g.writeCharacteristic(characteristic)
            }
            if (!ok) {
                if (attempt == 2) error("BLE не принял пакет $sequence")
                Thread.sleep(100)
                return@repeat
            }
            var written = false; var acknowledged = false
            var response = byteArrayOf()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(13)
            while (!written || !acknowledged) {
                val remaining = deadline - System.nanoTime()
                val event = if (remaining > 0) session.events.poll(remaining, TimeUnit.NANOSECONDS) else null
                if (event == null) {
                    // Never overlap two Android GATT operations. Only retry after
                    // the write callback has released the previous operation.
                    check(written) { "Нет подтверждения BLE-записи пакета $sequence" }
                    break
                }
                when (event.type) {
                    "write" -> { check(event.code == BluetoothGatt.GATT_SUCCESS) { "BLE запись: ${event.code}" }; written = true }
                    "ack" -> if (event.sequence == sequence) {
                        check(event.code == 0) {
                            when (event.code) {
                                1 -> "ПК отклонил пакет $sequence (см. консоль DPass.exe)"
                                2 -> "Пакет №$sequence: плата не получила полный ответ ПК по USB. Проверьте журнал DPass и прошивку BLE USB63."
                                3 -> "Ошибка записи в USB (пакет $sequence)"
                                else -> "Ошибка моста: ${event.code}, пакет $sequence"
                            }
                        }
                        response = event.data; acknowledged = true
                    }
                    "legacy" -> error("Обновите прошивку ESP32: требуется поддержка надёжной передачи")
                    "disconnect" -> error("Соединение разорвано")
                }
            }
            if (written && acknowledged) return response
            show("Повтор подтверждения пакета $sequence (${attempt + 1}/3)…", session)
        }
        error("ESP32 не подтвердил пакет $sequence после трёх попыток")
    }

    private fun download(session: Connection) {
        val uri = session.uri ?: run { finishTransfer("Не выбран файл назначения", session); return }
        var complete = false
        try {
            sendPacket(session, byteArrayOf(9)) // Reset any unfinished transfer on the PC.
            val chunk = (session.mtu - 9).coerceIn(14, 238)
            session.requestedPath.toByteArray(Charsets.UTF_8).asList().chunked(chunk).forEach {
                sendPacket(session, byteArrayOf(6) + it)
            }
            val sizeBytes = sendPacket(session, byteArrayOf(8))
            require(sizeBytes.size == 8) { "Неверный ответ ПК на запрос файла" }
            val size = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).long
            require(size in 0..16L * 1024 * 1024) { "Размер файла вне допустимого диапазона" }
            var received = 0L
            contentResolver.openOutputStream(uri, "w")!!.use { output ->
                while (received < size) {
                    val count = minOf(chunk.toLong(), size - received).toInt()
                    val bytes = sendPacket(session, byteArrayOf(7, count.toByte(), (count shr 8).toByte()))
                    require(bytes.size in 1..count) { "Неверный блок файла от ПК" }
                    output.write(bytes)
                    received += bytes.size
                    if (received % 16384 < bytes.size) show("Получено $received / $size байт", session)
                }
                output.flush()
            }
            complete = true
            finishTransfer("Готово: $received байт сохранено на телефоне.", session)
        } catch (e: Exception) {
            finishTransfer("Ошибка загрузки: ${e.message}", session)
        } finally {
            if (!complete) try { contentResolver.delete(uri, null, null) } catch (_: Exception) { }
        }
    }

    private fun transfer(session: Connection) {
        val uri = session.uri ?: run { finishTransfer("Не выбран файл", session); return }
        try {
            val meta = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) null else {
                    val n = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = cursor.getColumnIndex(OpenableColumns.SIZE)
                    Pair(if (n >= 0) cursor.getString(n) ?: "file.bin" else "file.bin",
                        if (s >= 0 && !cursor.isNull(s)) cursor.getLong(s) else -1L)
                }
            } ?: Pair("file.bin", -1L)
            val size = if (meta.second >= 0) meta.second else contentResolver.openInputStream(uri)!!.use { countBytes(it) }
            require(size <= 16L * 1024 * 1024) { "Файл больше 16 МБ" }
            sendPacket(session, ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).put(1).putLong(size).array())
            val chunk = (session.mtu - 9).coerceIn(14, 238)
            val name = meta.first.toByteArray(Charsets.UTF_8).take(200).toByteArray()
            name.asList().chunked(chunk).forEach { part -> sendPacket(session, byteArrayOf(2) + part) }
            var total = 0L
            contentResolver.openInputStream(uri)!!.use { input ->
                val bytes = ByteArray(chunk)
                while (true) {
                    val n = input.read(bytes)
                    if (n < 0) break
                    if (n == 0) continue
                    sendPacket(session, byteArrayOf(3) + bytes.copyOf(n))
                    total += n
                    if (total % 16384 < n) show("Передано $total / $size байт", session)
                }
            }
            require(total == size) { "Размер файла изменился во время передачи" }
            sendPacket(session, byteArrayOf(4))
            finishTransfer("Готово: $total байт сохранено на ПК.", session)
        } catch (e: Exception) {
            finishTransfer("Ошибка: ${e.message}", session)
        }
    }

    private fun countBytes(input: InputStream): Long {
        var total = 0L; val buf = ByteArray(8192)
        while (true) { val n = input.read(buf); if (n < 0) return total; total += n }
    }

    @Suppress("MissingPermission")
    private fun finishTransfer(message: String, session: Connection? = connection,diagnostics:String="",
                               networks:List<Pair<String,Int>> = emptyList()): Unit = runOnUiThread {
        if (stopped || connection !== session) return@runOnUiThread
        stopped = true; busy = false
        routerData?.fill(0);routerData=null
        if(command?.startsWith("NET:")==true)ethernet.report(if(diagnostics.isEmpty())message else "$message\n$diagnostics")
        connection = null // Ignore late callbacks BEFORE disconnect/close.
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        session?.events?.offer(Event("disconnect"))
        if (scanning) {
            session?.scannerCallback?.let {
                getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner?.stopScan(it)
            }
            scanning = false
        }
        if (downloading) {
            if (!message.startsWith("Готово:")) discardTarget() else target = null
        }
        send.isEnabled = selected != null
        pick.isEnabled = true
        receive.isEnabled = true
        pathInput.isEnabled = true
        firmwareButton.isEnabled = true
        status.text = message
        session?.gatt?.disconnect(); session?.gatt?.close(); session?.gatt = null
        if(networks.isNotEmpty())ethernet.chooseNetwork(networks)
    }

    override fun onStop(){
        PasswordToggle.hideAll(window.decorView)
        firmwareSwitcher.hidePasswords()
        super.onStop()
        ethernet.save()
    }

    @Suppress("MissingPermission")
    override fun onDestroy() {
        super.onDestroy()
        firmwareSwitcher.close()
        boardProfile.close()
        routerData?.fill(0);routerData=null
        wifi.close()
        storage.close()
        val session = connection
        connection = null
        if (scanning) session?.scannerCallback?.let {
            getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner?.stopScan(it)
        }
        session?.events?.offer(Event("disconnect"))
        session?.gatt?.disconnect(); session?.gatt?.close()
    }
}
