package dev.dpass.ota;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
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
    private AlertDialog progress;
    private volatile HttpURLConnection http;
    private volatile boolean busy, uploading, destroyed;
    private static final String[] MODES={"ESP32S3 BLE","HID","ESP32S3 Wi-Fi","USB Storage","USB Ethernet"};
    private static final String[] TARGETS={"ESP32S3 BLE · USB63","HID","ESP32S3 Wi-Fi","USB Storage","USB Ethernet"};
    private static final String[] IMAGES={"ESP32S3-USB63-OTA","ESP32S3-HID-OTA","ESP32S3-WiFi-OTA","ESP32S3-Storage-OTA","ESP32S3-Adapter-OTA"};
    private static final String[] SSID={"DPass-Update","ESP32Keyboard","DPass-Link","DPass-USB","DPass-Net"};
    private static final String[] PASSWORD={"DPassUpdate-32","12345678","DPassLink-32","DPassUSB-32","DPassNet-32"};
    private static final boolean[] HIDDEN={true,false,true,false,false};
    private static final String[] SUFFIX={"Update","HID","Link","USB","Net"};
    private String prefix="esp32s3", password="esp32s3Hub-32";
    private String sourceSsid,sourcePassword,httpPassword;
    public void setApProfile(String prefix,String password){
        this.prefix=prefix;this.password=password;
    }
    private boolean hidden;
    private int source, target;
    private int generation;

    public FirmwareSwitcher(Activity activity, BusyListener listener) {
        this.activity = activity;
        this.listener = listener;
        connectivity = activity.getSystemService(ConnectivityManager.class);
    }

    public boolean isBusy() { return busy; }

    public void show() {
        if (busy || destroyed) return;
        new AlertDialog.Builder(activity).setTitle("Что сейчас на плате?")
            .setItems(MODES, (d,i) -> {
                source=i;
                new AlertDialog.Builder(activity).setTitle("Что установить?")
                    .setItems(TARGETS,(dialog,which)->confirm(which)).show();
            })
            .setNegativeButton("Отмена", null).show();
    }

    private void confirm(int destination) {
        target=destination;
        String note = "Включите OTA по BLE. Проверьте текущий SSID и пароль. Для первой установки поверх 0.6.6 и старее выберите старую прошивку ниже.";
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
        android.widget.EditText admin=new android.widget.EditText(activity);
        admin.setSingleLine(true);admin.setHint("Текущий пароль OTA");admin.setInputType(129);admin.setText(password);admin.setSaveEnabled(false);
        legacy.setOnCheckedChangeListener((b,on)->{
            ssid.setText(on?SSID[source]:prefix+"-"+SUFFIX[source]);
            pass.setText(on?PASSWORD[source]:password);
            admin.setText(on?"DPassUpdate-32":password);
        });
        android.widget.CheckBox visibility=new android.widget.CheckBox(activity);
        visibility.setText("Текущая сеть скрытая");
        visibility.setChecked(HIDDEN[source]);
        fields.addView(legacy);fields.addView(ssid);fields.addView(pass);fields.addView(admin);fields.addView(visibility);
        new AlertDialog.Builder(activity).setTitle("Установить " + MODES[target] + "?")
            .setMessage(note + "\n\nГотовый образ уже включён в приложение. Android попросит подтвердить подключение к Wi-Fi без интернета. Не отключайте питание; управление и передача файлов будут недоступны до перезагрузки.")
            .setView(fields)
            .setPositiveButton("Продолжить", (dialog, which) -> {
                sourceSsid=ssid.getText().toString();sourcePassword=pass.getText().toString();httpPassword=admin.getText().toString();
                if(sourceSsid.getBytes(StandardCharsets.UTF_8).length>32 || sourceSsid.isEmpty() ||
                   sourcePassword.length()<8 || sourcePassword.length()>63 || httpPassword.isEmpty()){
                    new AlertDialog.Builder(activity).setMessage("Проверьте SSID и пароли").setPositiveButton("OK",null).show();return;
                }
                hidden=visibility.isChecked();begin();
            })
            .setNegativeButton("Отмена", null).show();
    }

    private void begin() {
        if (busy || destroyed) return;
        busy = true;
        uploading = false;
        ++generation;
        listener.changed(true);
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progress = new AlertDialog.Builder(activity).setTitle("Смена прошивки")
            .setMessage("Подключение к плате…").setCancelable(false).show();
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
            new AlertDialog.Builder(activity).setTitle("Подключитесь к Wi-Fi платы")
                .setMessage("Сеть: "+sourceSsid+(hidden?" (скрытая сеть)":""))
                .setPositiveButton("Настройки Wi-Fi", (d, w) -> {
                    activity.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                    manualConnection(run);
                }).setNegativeButton("Отмена", (d, w) -> finish(false, "Отменено до записи прошивки."))
                .setCancelable(false).show();
            return;
        }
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
                if (!active(run) || uploading) return;
                uploading = true;
                upload(network, run);
            }
            @Override public void onUnavailable() {
                if (active(run)) finish(false, "Wi-Fi платы недоступен или подключение отменено. Включите точку по BLE и проверьте флажок скрытой сети. На Android 10–12 также проверьте, включена ли геолокация.");
            }
            @Override public void onLost(Network network) {
                // During OTA the HTTP result, not a network callback, decides
                // success: the board is expected to reboot and lose Wi-Fi.
                if (active(run) && !uploading) finish(false, "Связь с платой потеряна до начала записи.");
            }
        };
        try { connectivity.requestNetwork(request, callback, ui, 45000); }
        catch (Exception error) { finish(false, message(error)); }
    }

    private void manualConnection(int run) {
        new AlertDialog.Builder(activity).setTitle("Wi-Fi платы")
            .setMessage("После подключения к сети без интернета нажмите «Подключился».")
            .setPositiveButton("Подключился", (d, w) -> {
                if (!active(run)) return;
                for (Network network : connectivity.getAllNetworks()) {
                    NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        uploading = true; upload(network, run); return;
                    }
                }
                finish(false, "Нет подключения к Wi-Fi платы.");
            }).setNegativeButton("Отмена", (d, w) -> finish(false, "Отменено до записи прошивки."))
            .setCancelable(false).show();
    }

    private boolean active(int run) { return !destroyed && busy && generation == run; }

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
                byte[] image = readAsset("firmware/" + IMAGES[target] + ".bin", 0x140000);
                if (image.length < 24 || (image[0] & 255) != 0xe9 || image[12] != 9 || image[13] != 0)
                    throw new Exception("В приложении нет корректного образа ESP32-S3. Пересоберите комплект.");
                String expected = new String(readAsset("firmware/" + IMAGES[target] + ".sha256", 128), StandardCharsets.US_ASCII).trim();
                StringBuilder hash = new StringBuilder();
                for (byte b : MessageDigest.getInstance("SHA-256").digest(image)) hash.append(String.format("%02x", b & 255));
                if (!expected.equals(hash.toString())) throw new Exception("Контрольная сумма встроенной прошивки не совпадает.");
                if (!active(run)) return;
                updateMessage(run, "Проверка OTA на плате…");
                HttpURLConnection check = open(network, "/update");
                try {
                    int code = check.getResponseCode();
                    String page = body(check, code);
                    if (code != 200 || !page.contains("<title>ESP32-S3 OTA</title>"))
                        throw new Exception("Плата не подтвердила поддержку OTA (HTTP " + code + "). Проверьте прошивку, пароль и 5-минутное окно DPass.");
                } finally { check.disconnect(); http = null; }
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
                ui.post(() -> { if (active(run)) finish(false, message(error) + "\nЕсли связь пропала во время записи, результат не подтверждён. Проверьте, какая прошивка запустилась; не считайте потерю Wi-Fi признаком успеха."); });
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
        releaseNetwork();
        if (progress != null) { progress.dismiss(); progress = null; }
        activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        listener.changed(false);
        AlertDialog.Builder result = new AlertDialog.Builder(activity).setTitle(success ? "Готово" : "Смена прошивки не завершена").setMessage(text);
        result.setPositiveButton("OK", null);
        result.show();
    }

    private void releaseNetwork() {
        if (callback != null) {
            try { connectivity.unregisterNetworkCallback(callback); } catch (IllegalArgumentException ignored) { }
            callback = null;
        }
    }
    public void close() {
        destroyed = true;
        busy = false;
        releaseNetwork();
        HttpURLConnection connection = http;
        if (connection != null) connection.disconnect();
        worker.shutdownNow();
        if (progress != null) { progress.dismiss(); progress = null; }
    }
}
