package dev.dpass.ota;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.WindowManager;
import android.widget.*;
import dev.dpass.PasswordToggle;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Local, app-scoped Wi-Fi OTA. Never binds or redirects the phone's global network. */
public final class FirmwareSwitcher {
    public interface BusyListener { void changed(boolean busy); }
    private static final int PERMISSION = 4102;
    private final Activity activity;
    private final BusyListener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback callback;
    private Network heldNetwork;
    private String heldPassword;
    private AlertDialog progress;
    private volatile HttpURLConnection http;
    private volatile boolean busy, uploading, destroyed;
    private static final String[] MODES={"ESP32S3 BLE","HID","ESP32S3 Wi-Fi","USB Storage","USB Ethernet"};
    private static final String[] TARGETS={"ESP32S3 BLE · USB63","HID","ESP32S3 Wi-Fi","USB Storage","USB Ethernet"};
    private static final String[] IMAGES={"ESP32S3-USB63-OTA","ESP32S3-HID-OTA","ESP32S3-WiFi-OTA","ESP32S3-Storage-OTA","ESP32S3-Adapter-OTA"};
    private static final String[] SSID={"DPass-Update","ESP32Keyboard","DPass-Link","DPass-USB","DPass-Net"};
    private static final String[] PASSWORD={"DPassUpdate-32","12345678","DPassLink-32","DPassUSB-32","DPassNet-32"};
    private static final boolean[] HIDDEN={true,false,false,false,false};
    private static final String[] SUFFIX={"Update","HID","Link","USB","Net"};
    private String prefix="esp32s3", password="esp32s3Hub-32";
    private String sourceSsid,sourcePassword,httpPassword;
    public void setApProfile(String prefix,String password){
        this.prefix=prefix;this.password=password;
    }
    private boolean hidden;
    private AlertDialog credentialsDialog;
    private int source, target;
    private int generation;

    public FirmwareSwitcher(Activity activity, BusyListener listener) {
        this.activity = activity;
        this.listener = listener;
        connectivity = activity.getSystemService(ConnectivityManager.class);
    }

    public boolean isBusy() { return busy; }

    private boolean boardAddress(Network network) {
        if (network == null) return false;
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
        LinkProperties links = connectivity.getLinkProperties(network);
        if (caps == null || links == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false;
        for (android.net.LinkAddress address : links.getLinkAddresses()) {
            byte[] ip = address.getAddress().getAddress();
            if (ip.length == 4 && (ip[0]&255)==192 && (ip[1]&255)==168 && ip[2]==4 &&
                    (ip[3]&255)>1 && (ip[3]&255)<255) return true;
        }
        return false;
    }

    public Network boardNetwork() {
        if (boardAddress(heldNetwork)) return heldNetwork;
        for (Network n : connectivity.getAllNetworks()) if (boardAddress(n)) return n;
        return null;
    }

    public String boardPassword(Network network) {
        return network.equals(heldNetwork) ? heldPassword : password;
    }

    public void show() {
        if (busy || destroyed) return;
        new AlertDialog.Builder(activity).setTitle("Что установить на ESP32-S3?")
            .setItems(TARGETS, (d,i) -> {
                target=i;
                Network current=boardNetwork();
                if(current==null){chooseSource();return;}
                new AlertDialog.Builder(activity).setTitle("Установить "+MODES[target]+"?")
                    .setMessage("Телефон уже в сети 192.168.4.x. Если это Wi-Fi платы, используйте его без переподключения. Извлеките USB-диск на ПК и не отключайте питание.")
                    .setPositiveButton("Установить", (dialog,which)->{
                        if(!boardAddress(current)){chooseSource();return;}
                        httpPassword=boardPassword(current);
                        startRun();
                        useNetwork(current,generation);
                    })
                    .setNeutralButton("Другая сеть",(dialog,which)->chooseSource())
                    .setNegativeButton("Отмена",null).show();
            }).setNegativeButton("Отмена",null).show();
    }

    public void connectOnly() {
        if(busy || destroyed)return;
        target=-1;
        Network current=boardNetwork();
        if(current==null){chooseSource();return;}
        new AlertDialog.Builder(activity).setTitle("Wi-Fi уже подключён")
            .setMessage("Использовать текущую сеть 192.168.4.x для проверки платы?")
            .setPositiveButton("Проверить",(d,w)->{
                if(!boardAddress(current)){chooseSource();return;}
                sourceSsid="192.168.4.1";
                httpPassword=boardPassword(current);
                startRun();
                useNetwork(current,generation);
            })
            .setNeutralButton("Другая сеть",(d,w)->chooseSource())
            .setNegativeButton("Отмена",null).show();
    }

    private void chooseSource(){
        new AlertDialog.Builder(activity).setTitle("К какой точке платы подключиться?")
            .setItems(MODES, (d,i) -> {source=i;confirm();})
            .setNegativeButton("Отмена", null).show();
    }

    private void confirm() {
        String note = "Включите точку платы по BLE. Android запросит подключение по указанному паролю.";
        if(source==3)note="Сначала извлеките диск на ПК. "+note;
        if(source==4)note="Сначала нажмите «Сеть → Включить OTA» или RESET. Подключение ПК к роутеру отключится. "+note;
        android.widget.LinearLayout fields=new android.widget.LinearLayout(activity);
        fields.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.widget.CheckBox legacy=new android.widget.CheckBox(activity);
        legacy.setText("Сейчас старая прошивка DPass (0.6.6 или ниже)");
        android.widget.EditText ssid=new android.widget.EditText(activity);
        ssid.setSingleLine(true);ssid.setHint("Текущий SSID платы");ssid.setText(prefix+"-"+SUFFIX[source]);
        android.widget.EditText pass=new android.widget.EditText(activity);
        pass.setSingleLine(true);pass.setHint("Текущий пароль Wi-Fi");pass.setInputType(129);pass.setText(password);pass.setSaveEnabled(false);
        legacy.setOnCheckedChangeListener((b,on)->{
            ssid.setText(on?SSID[source]:prefix+"-"+SUFFIX[source]);
            pass.setText(on?PASSWORD[source]:password);
        });
        android.widget.CheckBox visibility=new android.widget.CheckBox(activity);
        visibility.setText("Текущая сеть скрытая");
        visibility.setChecked(HIDDEN[source]);
        fields.setPadding(40,12,40,12);
        fields.addView(legacy);fields.addView(ssid);fields.addView(pass);fields.addView(new PasswordToggle(pass));fields.addView(visibility);
        ScrollView scroll=new ScrollView(activity);scroll.addView(fields);
        AlertDialog dialog=new AlertDialog.Builder(activity).setTitle(target<0?"Wi-Fi платы":"Установить "+MODES[target]+"?")
            .setMessage(note+(target<0?"":" Не отключайте питание при обновлении."))
            .setView(scroll)
            .setPositiveButton(target<0?"Подключиться":"Подключить и установить",null)
            .setNegativeButton("Отмена", null).show();
        credentialsDialog=dialog;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            sourceSsid=ssid.getText().toString();sourcePassword=pass.getText().toString();
            if(sourceSsid.getBytes(StandardCharsets.UTF_8).length>32 || sourceSsid.isEmpty()){
                ssid.setError("SSID: 1–32 байта");return;
            }
            if(!sourcePassword.matches("[ -~]{8,63}")){
                pass.setError("Пароль Wi-Fi: 8–63 печатных ASCII");return;
            }
            httpPassword=legacy.isChecked()?"DPassUpdate-32":sourcePassword;
            hidden=visibility.isChecked();
            dialog.dismiss();
            begin();
        });
    }

    private void startRun() {
        busy = true;
        uploading = false;
        ++generation;
        listener.changed(true);
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progress = new AlertDialog.Builder(activity).setTitle(target<0?"Wi-Fi платы":"Смена прошивки")
            .setMessage("Подключение к плате…").setCancelable(false).show();
    }

    private void begin() {
        if (busy || destroyed) return;
        releaseNetwork();
        startRun();
        if (Build.VERSION.SDK_INT >= 29) {
            String permission = Build.VERSION.SDK_INT >= 33 && activity.getApplicationInfo().targetSdkVersion >= 33
                ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
            if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(new String[]{permission}, PERMISSION);
                return;
            }
        }
        connect();
    }

    public boolean onPermissionsResult(int code, int[] grants) {
        if (code != PERMISSION) return false;
        if (!busy || destroyed) return true;
        if (grants.length == 0 || grants[0] != PackageManager.PERMISSION_GRANTED)
            finish(false, "Не разрешено подключение к Wi-Fi. Дайте приложению разрешение и повторите.");
        else connect();
        return true;
    }

    private void connect() {
        if (!busy || destroyed) return;
        final int run = generation;
        if (Build.VERSION.SDK_INT < 29) {
            if(connectLegacy(run))return;
            manualPrompt(run);
            return;
        }
        try {
            requestBoard(run);
        } catch (RuntimeException error) { finish(false, message(error)); }
    }

    @SuppressWarnings("deprecation")
    private boolean connectLegacy(int run) {
        android.net.wifi.WifiManager wifi=activity.getApplicationContext().getSystemService(android.net.wifi.WifiManager.class);
        if(wifi==null || !wifi.isWifiEnabled())return false;
        try {
            android.net.wifi.WifiConfiguration config=new android.net.wifi.WifiConfiguration();
            config.SSID=org.json.JSONObject.quote(sourceSsid);
            config.preSharedKey=org.json.JSONObject.quote(sourcePassword);
            config.hiddenSSID=hidden;
            config.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK);
            int id=wifi.addNetwork(config);
            if(id<0 || !wifi.enableNetwork(id,true))return false;
            ui.postDelayed(new Runnable(){
                int attempts=0;
                @Override public void run(){
                    if(!active(run) || uploading)return;
                    Network network=boardNetwork();
                    android.net.wifi.WifiInfo info;
                    try{info=wifi.getConnectionInfo();}
                    catch(SecurityException denied){manualPrompt(run);return;}
                    if(network!=null && info!=null && info.getNetworkId()==id){
                        useNetwork(network,run);
                    }else if(++attempts>=40)manualPrompt(run);
                    else ui.postDelayed(this,500);
                }
            },500);
            return true;
        }catch(RuntimeException error){return false;}
    }

    private void manualPrompt(int run){
            new AlertDialog.Builder(activity).setTitle("Подключитесь к Wi-Fi платы")
                .setMessage("Сеть: "+sourceSsid+(hidden?" (скрытая сеть)":""))
                .setPositiveButton("Настройки Wi-Fi", (d, w) -> {
                    activity.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                    manualConnection(run);
                }).setNegativeButton("Отмена", (d, w) -> finish(false, "Отменено до записи прошивки."))
                .setCancelable(false).show();
    }

    private void requestBoard(int run){
        WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder()
            .setSsid(sourceSsid)
            .setWpa2Passphrase(sourcePassword)
            .setIsHiddenSsid(hidden).build();
        NetworkRequest request = new NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier).build();
        callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                useNetwork(network,run);
            }
            @Override public void onLinkPropertiesChanged(Network network,LinkProperties links){
                useNetwork(network,run);
            }
            @Override public void onUnavailable() {
                if (active(run) && !uploading) connectionFailed(run);
            }
            @Override public void onLost(Network network) {
                // During OTA the HTTP result, not a network callback, decides
                // success: the board is expected to reboot and lose Wi-Fi.
                if (active(run) && !uploading) finish(false, "Связь с платой потеряна до начала записи.");
            }
        };
        connectivity.requestNetwork(request, callback, ui, 45000);
        ui.postDelayed(()->{if(active(run) && !uploading)connectionFailed(run);},47000);
    }

    private void connectionFailed(int run){
        if(active(run))finish(false,"Не удалось подключиться к "+sourceSsid+". Проверьте пароль, видимость точки и разрешения Wi-Fi.");
    }

    private void useNetwork(Network network,int run){
        if(!active(run) || uploading || !boardAddress(network))return;
        uploading=true;
        upload(network,run);
    }

    private void manualConnection(int run) {
        new AlertDialog.Builder(activity).setTitle("Wi-Fi платы")
            .setMessage("После подключения к сети без интернета нажмите «Подключился».")
            .setPositiveButton("Подключился", (d, w) -> {
                if (!active(run)) return;
                Network network=boardNetwork();
                if(network!=null){useNetwork(network,run);return;}
                finish(false, "Нет подключения к Wi-Fi платы.");
            }).setNegativeButton("Отмена", (d, w) -> finish(false, "Отменено до записи прошивки."))
            .setCancelable(false).show();
    }

    private boolean active(int run) { return !destroyed && busy && generation == run; }

    private void retryAuth(Network network,int run){
        if(!active(run))return;
        ++generation; // invalidate timeout and callbacks for the first check
        if(progress!=null)progress.hide();
        EditText pass=new EditText(activity);
        pass.setInputType(129);pass.setSingleLine(true);pass.setHint("Пароль веб-OTA");
        pass.setText(httpPassword);
        LinearLayout form=new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);form.setPadding(40,12,40,12);
        form.addView(pass);form.addView(new PasswordToggle(pass));
        credentialsDialog=new AlertDialog.Builder(activity).setTitle("Плата отклонила пароль OTA")
            .setMessage("Wi-Fi уже подключён. Введите только пароль веб-OTA. Для старых прошивок: DPassUpdate-32.")
            .setView(form).setCancelable(false)
            .setPositiveButton("Повторить",(d,w)->{
                if(destroyed)return;
                httpPassword=pass.getText().toString();
                if(!boardAddress(network)){finish(false,"Связь с платой потеряна.");return;}
                progress.show();
                upload(network,generation);
            })
            .setNegativeButton("Отмена",(d,w)->finish(false,"Отменено до записи.")).show();
    }

    private void upload(Network network, int run) {
        ui.postDelayed(() -> {
            if (active(run)) {
                HttpURLConnection connection = http;
                if (connection != null) connection.disconnect();
                finish(false, "Превышено время обновления. Результат не подтверждён: проверьте, какая прошивка запустилась, прежде чем повторять.");
            }
        }, 120000);
        worker.execute(() -> {
            try {
                if (!active(run)) return;
                updateMessage(run, "Проверка OTA на плате…");
                HttpURLConnection check = open(network, "/update");
                try {
                    int code = check.getResponseCode();
                    if(code==401){
                        ui.post(()->retryAuth(network,run));
                        return;
                    }
                    if(code!=200 || !body(check,code).contains("<title>ESP32-S3 OTA</title>"))
                        throw new Exception("В этой сети не найдена плата с OTA (HTTP "+code+").");
                } finally { check.disconnect(); http = null; }
                if(target<0){
                    ui.post(()->{
                        if(!active(run))return;
                        heldNetwork=network;heldPassword=httpPassword;
                        finish(true,"Соединение с "+sourceSsid+" проверено. Можно выбрать прошивку или записать профиль AP.");
                    });
                    return;
                }
                byte[] image = readAsset("firmware/" + IMAGES[target] + ".bin", 0x140000);
                if (image.length < 24 || (image[0] & 255) != 0xe9 || image[12] != 9 || image[13] != 0)
                    throw new Exception("В приложении нет корректного образа ESP32-S3. Пересоберите комплект.");
                String expected = new String(readAsset("firmware/" + IMAGES[target] + ".sha256", 128), StandardCharsets.US_ASCII).trim();
                StringBuilder hash = new StringBuilder();
                for (byte b : MessageDigest.getInstance("SHA-256").digest(image)) hash.append(String.format("%02x", b & 255));
                if (!expected.equals(hash.toString())) throw new Exception("Контрольная сумма встроенной прошивки не совпадает.");
                if (!active(run)) return;
                String boundary = "DPassOTA" + System.nanoTime();
                byte[] start = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"firmware\"; filename=\"firmware.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                byte[] end = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
                HttpURLConnection connection = open(network, "/update?size=" + image.length);
                try {
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                    connection.setFixedLengthStreamingMode(start.length + image.length + end.length);
                    try (OutputStream out = connection.getOutputStream()) {
                        out.write(start);
                        for (int position = 0; position < image.length;) {
                            if (!active(run)) throw new Exception("Обновление прервано.");
                            int count = Math.min(16384, image.length - position);
                            out.write(image, position, count);
                            position += count;
                            int percent = position * 100 / image.length;
                            updateMessage(run, "Передача " + MODES[target] + ": " + percent + "%\nДождитесь подтверждения записи. Не отключайте питание.");
                        }
                        out.write(end);
                    }
                    int code = connection.getResponseCode();
                    String response = body(connection, code);
                    if (code != 200 || !response.contains("Прошивка записана"))
                        throw new Exception("OTA: HTTP " + code + ": " + response);
                } finally { connection.disconnect(); http = null; }
                ui.post(() -> { if (active(run)) finish(true, "Прошивка " + MODES[target] + " записана. Плата перезагружается.\n" +
                    "Новая AP: "+prefix+"-"+SUFFIX[target]+". Если профиль ещё не записан на плату: esp32s3-"+
                    SUFFIX[target]+", пароль esp32s3Hub-32. Для настройки имени/пароля откройте «Настройки»."); });
            } catch (Exception error) {
                ui.post(() -> { if (active(run)) finish(false, message(error) + (target<0?"":"\nЕсли связь пропала во время записи, проверьте, какая прошивка запустилась.")); });
            }
        });
    }

    private HttpURLConnection open(Network network, String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) network.openConnection(new URL("http://192.168.4.1" + path));
        http = connection;
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(15000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(("admin:"+httpPassword).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        return connection;
    }

    private byte[] readAsset(String name, int maximum) throws Exception {
        try (InputStream input = activity.getAssets().open(name)) { return read(input, maximum); }
    }
    private byte[] read(InputStream input, int maximum) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (output.size() + count > maximum) throw new Exception("Недопустимый размер данных OTA.");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
    private String body(HttpURLConnection connection, int code) throws Exception {
        InputStream input = code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream();
        if (input == null) return "";
        try (InputStream stream = input) { return new String(read(stream, 32768), StandardCharsets.UTF_8); }
    }
    private String message(Exception error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }
    private void updateMessage(int run, String text) { ui.post(() -> { if (active(run) && progress != null) progress.setMessage(text); }); }

    private void finish(boolean success, String text) {
        if (destroyed || !busy) return;
        busy = false;
        if(!success || target>=0)releaseNetwork();
        if (progress != null) { progress.dismiss(); progress = null; }
        activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        listener.changed(false);
        AlertDialog.Builder result = new AlertDialog.Builder(activity).setTitle(success ? "Готово" : target<0?"Нет связи с платой":"Смена прошивки не завершена").setMessage(text);
        result.setPositiveButton("OK", null);
        if(!success)result.setNeutralButton("Подключиться",(d,w)->connectOnly());
        result.show();
    }

    private void releaseNetwork() {
        heldNetwork=null;heldPassword=null;
        if (callback != null) {
            try { connectivity.unregisterNetworkCallback(callback); } catch (IllegalArgumentException ignored) { }
            callback = null;
        }
    }
    public void hidePasswords(){
        if(credentialsDialog!=null && credentialsDialog.isShowing())
            PasswordToggle.hideAll(credentialsDialog.getWindow().getDecorView());
    }
    public void close() {
        if(credentialsDialog!=null)credentialsDialog.dismiss();
        destroyed = true;
        busy = false;
        releaseNetwork();
        HttpURLConnection connection = http;
        if (connection != null) connection.disconnect();
        worker.shutdownNow();
        if (progress != null) { progress.dismiss(); progress = null; }
    }
}
