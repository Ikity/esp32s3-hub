package com.elysium.keyboardcontroller;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.HashSet;
import java.util.Set;

public class MainActivity extends Activity {
    private static final int BACKGROUND = Color.rgb(250, 250, 250);
    private static final int SURFACE = Color.rgb(245, 245, 245);
    private static final int SURFACE_ALT = Color.rgb(224, 224, 224);
    private static final int ACCENT = Color.rgb(0, 121, 112);
    private static final int TEXT = Color.rgb(20, 20, 20);
    private static final int MUTED = Color.rgb(80, 80, 80);

    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private EditText addressInput;
    private TextView connectionStatus;
    private boolean ctrlActive;
    private boolean shiftActive;
    private boolean altActive;
    private boolean guiActive;
    private Button ctrlButton;
    private Button shiftButton;
    private Button altButton;
    private Button guiButton;
    private LinearLayout tabContent;
    private Button keyboardTab;
    private Button touchpadTab;
    private Button mediaTab;
    private final Object mouseLock = new Object();
    private int pendingMouseX;
    private int pendingMouseY;
    private boolean mouseRequestInFlight;
    private int pendingScroll;
    private boolean scrollRequestInFlight;
    private boolean leftButtonHeld;
    private Button holdLeftButton;
    private final Set<Integer> heldKeyUsages = new HashSet<>();
    protected LinearLayout hidPanel;
    private boolean firmwareUpdating;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(28));
        root.setBackgroundColor(BACKGROUND);

        TextView title = text("ESP32 Keyboard", 28, TEXT, Typeface.BOLD);
        root.addView(title);
        TextView subtitle = text("WiFi HID controller", 14, ACCENT, Typeface.NORMAL);
        root.addView(subtitle, margin(0, 2, 0, 18));

        root.addView(connectionCard());
        root.addView(tabs(), margin(0, 18, 0, 0));

        ScrollView pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        tabContent = new LinearLayout(this);
        tabContent.setOrientation(LinearLayout.VERTICAL);
        pageScroll.addView(tabContent);
        root.addView(pageScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        hidPanel = root;
        showKeyboardTab();
    }

    private View tabs() {
        LinearLayout tabs = new LinearLayout(this);
        keyboardTab = button("KEYBOARD", false);
        touchpadTab = button("TOUCHPAD", false);
        mediaTab = button("MEDIA & APPS", false);
        keyboardTab.setOnClickListener(view -> showKeyboardTab());
        touchpadTab.setOnClickListener(view -> showTouchpadTab());
        mediaTab.setOnClickListener(view -> showMediaTab());
        tabs.addView(keyboardTab, new LinearLayout.LayoutParams(0, dp(46), 1));
        tabs.addView(touchpadTab, weightedMarginParams(0, dp(46), 1, 4, 0, 4, 0));
        tabs.addView(mediaTab, new LinearLayout.LayoutParams(0, dp(46), 1));
        return tabs;
    }

    private void showKeyboardTab() {
        tabContent.removeAllViews();
        selectTab(keyboardTab);
        addSection("Type Text", textCard());
        addSection("Shortcuts", shortcuts());
        addSection("Navigation", navigation());
        addSection("Editing Keys", editingKeys());
        addSection("Modifiers", modifiers());
        addSection("Function Keys", functionKeys());
        addSection("System Keys", systemKeys());
        addSection("Symbols", symbols());
        addSection("Keyboard", keyboard());
        addSection("Numpad", numpad());
    }

    private void showTouchpadTab() {
        tabContent.removeAllViews();
        selectTab(touchpadTab);
        addSection("Touchpad", mouseControls());
    }

    private void showMediaTab() {
        tabContent.removeAllViews();
        selectTab(mediaTab);
        addSection("Media", mediaControls());
        addSection("Application Keys", applicationControls());
        addSection("Quick Shortcuts", quickShortcuts());
    }

    private void addSection(String title, View content) {
        tabContent.addView(sectionTitle(title), margin(0, 22, 0, 8));
        tabContent.addView(content);
    }

    private void selectTab(Button selected) {
        Button[] tabs = {keyboardTab, touchpadTab, mediaTab};
        for (Button tab : tabs) {
            tab.setTextColor(tab == selected ? BACKGROUND : TEXT);
            tab.setBackgroundColor(tab == selected ? ACCENT : SURFACE_ALT);
        }
    }

    private View connectionCard() {
        LinearLayout card = card();
        TextView heading = text("Controller Address", 15, TEXT, Typeface.BOLD);
        card.addView(heading);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, 0);
        addressInput = input("192.168.4.1", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addressInput.setText("192.168.4.1");
        row.addView(addressInput, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button check = button("CHECK", true);
        check.setOnClickListener(view -> checkConnection());
        row.addView(check, marginParams(dp(92), dp(48), dp(8), 0, 0, 0));
        card.addView(row);

        connectionStatus = text("Join ESP32Keyboard before checking.", 13, MUTED, Typeface.NORMAL);
        card.addView(connectionStatus, margin(0, 10, 0, 0));
        return card;
    }

    private View textCard() {
        LinearLayout card = card();
        EditText message = input("Text to type on the computer", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        message.setMinLines(3);
        message.setGravity(Gravity.TOP | Gravity.START);
        card.addView(message, new LinearLayout.LayoutParams(-1, dp(104)));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, 0);
        EditText wpm = input("80", InputType.TYPE_CLASS_NUMBER);
        wpm.setText("80");
        row.addView(wpm, new LinearLayout.LayoutParams(dp(72), dp(46)));
        TextView wpmLabel = text("WPM", 13, MUTED, Typeface.BOLD);
        row.addView(wpmLabel, marginParams(dp(42), dp(46), dp(8), 0, 0, 0));
        Button setSpeed = button("SET", false);
        setSpeed.setOnClickListener(view -> sendCommand("WPM:" + wpm.getText().toString()));
        row.addView(setSpeed, marginParams(dp(70), dp(46), dp(10), 0, 0, 0));
        Button send = button("SEND TEXT", true);
        send.setOnClickListener(view -> {
            String value = message.getText().toString();
            if (!value.isEmpty()) {
                sendCommand("TEXT:" + value);
            }
        });
        row.addView(send, marginParams(dp(120), dp(46), dp(10), 0, 0, 0));
        card.addView(row);
        return card;
    }

    private View shortcuts() {
        GridLayout grid = grid(3);
        addKey(grid, "COPY", "CMD:ctrl:0x06");
        addKey(grid, "PASTE", "CMD:ctrl:0x19");
        addKey(grid, "CUT", "CMD:ctrl:0x1B");
        addKey(grid, "UNDO", "CMD:ctrl:0x1D");
        addKey(grid, "SAVE", "CMD:ctrl:0x16");
        addKey(grid, "SELECT ALL", "CMD:ctrl:0x04");
        return grid;
    }

    private View mouseControls() {
        LinearLayout card = card();
        TouchpadView touchpad = new TouchpadView();
        card.addView(touchpad, new LinearLayout.LayoutParams(-1, dp(420)));

        GridLayout buttons = grid(4);
        addKey(buttons, "LEFT CLICK", "CLICK:left");
        holdLeftButton = button("HOLD LMB", false);
        holdLeftButton.setTextSize(12);
        holdLeftButton.setOnClickListener(view -> toggleLeftButtonHold());
        addGridButton(buttons, holdLeftButton);
        addKey(buttons, "RIGHT CLICK", "CLICK:right");
        addKey(buttons, "MIDDLE", "CLICK:middle");
        addKey(buttons, "DOUBLE CLICK", "DOUBLE:left");
        card.addView(buttons, margin(0, 10, 0, 0));
        return card;
    }

    private View modifiers() {
        GridLayout grid = grid(3);
        ctrlButton = modifierButton("CTRL", () -> ctrlActive = !ctrlActive);
        shiftButton = modifierButton("SHIFT", () -> shiftActive = !shiftActive);
        altButton = modifierButton("ALT", () -> altActive = !altActive);
        guiButton = modifierButton("WIN", () -> guiActive = !guiActive);
        addGridButton(grid, ctrlButton);
        addGridButton(grid, shiftButton);
        addGridButton(grid, altButton);
        addGridButton(grid, guiButton);
        addKey(grid, "MENU", "KEY:0x65");
        Button clear = button("CLEAR", true);
        clear.setTextSize(12);
        clear.setOnClickListener(view -> clearModifiers());
        addGridButton(grid, clear);
        return grid;
    }

    private View functionKeys() {
        GridLayout grid = grid(4);
        for (int key = 1; key <= 12; key++) {
            addKey(grid, "F" + key, String.format("KEY:0x%02X", 0x39 + key));
        }
        return grid;
    }

    private View systemKeys() {
        GridLayout grid = grid(2);
        addKey(grid, "PRINT SCREEN", "KEY:0x46");
        addKey(grid, "PAUSE", "KEY:0x48");
        return grid;
    }

    private View symbols() {
        GridLayout grid = grid(6);
        String[] values = {"!", "@", "#", "$", "%", "^", "&", "*", "(", ")", "_", "+", "-", "=", "\\", "|", "'", "\"", ";", ":", ",", ".", "/", "<", ">", "`", "~", "{", "}", "[", "]"};
        for (String value : values) {
            addKey(grid, value, "TEXT:" + value);
        }
        return grid;
    }

    private View mediaControls() {
        GridLayout grid = grid(3);
        addKey(grid, "PLAY / PAUSE", "CONSUMER:play");
        addKey(grid, "PREVIOUS", "CONSUMER:previous");
        addKey(grid, "NEXT", "CONSUMER:next");
        addKey(grid, "MUTE", "CONSUMER:mute");
        addKey(grid, "VOLUME -", "CONSUMER:volume_down");
        addKey(grid, "VOLUME +", "CONSUMER:volume_up");
        return grid;
    }

    private View applicationControls() {
        GridLayout grid = grid(3);
        addKey(grid, "CALCULATOR", "CONSUMER:calculator");
        addKey(grid, "BROWSER", "CONSUMER:browser");
        addKey(grid, "EMAIL", "CONSUMER:email");
        addKey(grid, "SEARCH", "CONSUMER:search");
        addKey(grid, "HOME", "CONSUMER:home");
        addKey(grid, "BACK", "CONSUMER:back");
        addKey(grid, "FORWARD", "CONSUMER:forward");
        addKey(grid, "REFRESH", "CONSUMER:refresh");
        addKey(grid, "BOOKMARKS", "CONSUMER:bookmarks");
        return grid;
    }

    private View quickShortcuts() {
        GridLayout grid = grid(2);
        addKey(grid, "WIN + R", "CMD:gui:0x15");
        addKey(grid, "ALT + TAB", "CMD:alt:0x2B");
        addKey(grid, "CTRL + ALT + DEL", "CMD:ctrl+alt:0x4C");
        addKey(grid, "WIN + TAB", "CMD:gui:0x2B");
        addKey(grid, "WIN + D", "CMD:gui:0x07");
        addKey(grid, "ALT + F4", "CMD:alt:0x3D");
        return grid;
    }

    private View keyboard() {
        LinearLayout keyboard = new LinearLayout(this);
        keyboard.setOrientation(LinearLayout.VERTICAL);
        keyboard.setPadding(dp(8), dp(8), dp(8), dp(8));
        keyboard.setBackgroundColor(SURFACE);
        addKeyboardRow(keyboard, "QWERTYUIOP");
        addKeyboardRow(keyboard, "ASDFGHJKL");
        addKeyboardRow(keyboard, "ZXCVBNM");

        return keyboard;
    }

    private View editingKeys() {
        GridLayout special = grid(4);
        addKey(special, "ESC", "KEY:0x29");
        addKey(special, "TAB", "KEY:0x2B");
        addKey(special, "SPACE", "KEY:0x2C");
        addKey(special, "ENTER", "KEY:0x28");
        addKey(special, "BACKSPACE", "KEY:0x2A");
        return special;
    }

    private View numpad() {
        GridLayout grid = grid(3);
        // Visual numpad order; commands deliberately use the top-row digit usages.
        addKey(grid, "7", "KEY:0x24");
        addKey(grid, "8", "KEY:0x25");
        addKey(grid, "9", "KEY:0x26");
        addKey(grid, "4", "KEY:0x21");
        addKey(grid, "5", "KEY:0x22");
        addKey(grid, "6", "KEY:0x23");
        addKey(grid, "1", "KEY:0x1E");
        addKey(grid, "2", "KEY:0x1F");
        addKey(grid, "3", "KEY:0x20");
        addBlank(grid);
        addKey(grid, "0", "KEY:0x27");
        addBlank(grid);
        return grid;
    }

    private View navigation() {
        GridLayout grid = grid(3);
        addKey(grid, "INSERT", "KEY:0x49");
        addKey(grid, "HOME", "KEY:0x4A");
        addKey(grid, "PG UP", "KEY:0x4B");
        addKey(grid, "DELETE", "KEY:0x4C");
        addKey(grid, "END", "KEY:0x4D");
        addKey(grid, "PG DOWN", "KEY:0x4E");
        addBlank(grid);
        addKey(grid, "UP", "KEY:0x52");
        addBlank(grid);
        addKey(grid, "LEFT", "KEY:0x50");
        addKey(grid, "DOWN", "KEY:0x51");
        addKey(grid, "RIGHT", "KEY:0x4F");
        return grid;
    }

    private void addKeyboardRow(LinearLayout parent, String letters) {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(4), 0, dp(4));
        for (int index = 0; index < letters.length(); index++) {
            char letter = letters.charAt(index);
            int usage = letter - 'A' + 0x04;
            Button key = button(String.valueOf(letter), false);
            configureHidKey(key, usage);
            row.addView(key, marginParams(dp(46), dp(46), 0, 0, dp(4), 0));
        }
        scroll.addView(row);
        parent.addView(scroll);
    }

    private GridLayout grid(int columns) {
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(columns);
        grid.setUseDefaultMargins(false);
        return grid;
    }

    private void addKey(GridLayout grid, String label, String command) {
        Button key = button(label, false);
        key.setTextSize(12);
        key.setOnClickListener(view -> {
            if (command.startsWith("KEY:")) {
                sendKey(command.substring(4));
            } else {
                sendCommand(command);
            }
        });
        if (command.startsWith("KEY:")) {
            configureHeldKey(key, Integer.decode(command.substring(4)));
        }
        addGridButton(grid, key);
    }

    private void configureHidKey(Button key, int usage) {
        key.setOnClickListener(view -> sendKey(String.format("0x%02X", usage)));
        configureHeldKey(key, usage);
    }

    private void configureHeldKey(Button key, int usage) {
        updateHeldKeyButton(key, usage);
        key.setOnLongClickListener(view -> {
            boolean held = heldKeyUsages.contains(usage);
            if (held) {
                heldKeyUsages.remove(usage);
                sendCommand(String.format("KEYUP:0x%02X", usage));
            } else {
                heldKeyUsages.add(usage);
                sendCommand(String.format("KEYDOWN:0x%02X", usage));
            }
            updateHeldKeyButton(key, usage);
            return true;
        });
    }

    private void updateHeldKeyButton(Button key, int usage) {
        boolean held = heldKeyUsages.contains(usage);
        key.setTextColor(held ? BACKGROUND : TEXT);
        key.setBackgroundColor(held ? ACCENT : SURFACE_ALT);
    }

    private void addBlank(GridLayout grid) {
        View blank = new View(this);
        GridLayout.LayoutParams params = new GridLayout.LayoutParams();
        params.width = 0;
        params.height = dp(48);
        params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        grid.addView(blank, params);
    }

    private void addGridButton(GridLayout grid, Button key) {
        GridLayout.LayoutParams params = new GridLayout.LayoutParams();
        params.width = 0;
        params.height = dp(48);
        params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        grid.addView(key, params);
    }

    private Button modifierButton(String label, Runnable toggle) {
        Button key = button(label, false);
        key.setTextSize(12);
        key.setOnClickListener(view -> {
            toggle.run();
            updateModifierButtons();
        });
        return key;
    }

    private void clearModifiers() {
        ctrlActive = false;
        shiftActive = false;
        altActive = false;
        guiActive = false;
        updateModifierButtons();
    }

    private void updateModifierButtons() {
        updateModifierButton(ctrlButton, ctrlActive);
        updateModifierButton(shiftButton, shiftActive);
        updateModifierButton(altButton, altActive);
        updateModifierButton(guiButton, guiActive);
    }

    private void updateModifierButton(Button button, boolean active) {
        button.setTextColor(active ? BACKGROUND : TEXT);
        button.setBackgroundColor(active ? ACCENT : SURFACE_ALT);
    }

    private void sendKey(String usage) {
        String modifiers = activeModifiers();
        if (modifiers.isEmpty()) {
            sendCommand("KEY:" + usage);
        } else {
            sendCommand("CMD:" + modifiers + ":" + usage);
        }
    }

    private String activeModifiers() {
        StringBuilder modifiers = new StringBuilder();
        if (ctrlActive) modifiers.append("ctrl+");
        if (shiftActive) modifiers.append("shift+");
        if (altActive) modifiers.append("alt+");
        if (guiActive) modifiers.append("gui+");
        if (modifiers.length() > 0) {
            modifiers.setLength(modifiers.length() - 1);
        }
        return modifiers.toString();
    }

    private void checkConnection() {
        connectionStatus.setTextColor(MUTED);
        connectionStatus.setText("Checking controller...");
        request("/status", response -> {
            connectionStatus.setTextColor(ACCENT);
            connectionStatus.setText("Connected: " + response);
        }, error -> {
            connectionStatus.setTextColor(Color.rgb(255, 144, 144));
            connectionStatus.setText("Not connected: " + error);
        });
    }

    private void sendCommand(String command) {
        String path = "/?command=" + Uri.encode(command);
        request(path, response -> {
            connectionStatus.setTextColor(ACCENT);
            connectionStatus.setText("Sent: " + command);
        }, error -> {
            connectionStatus.setTextColor(Color.rgb(255, 144, 144));
            connectionStatus.setText("Send failed: " + error);
        });
    }

    private void sendMouseMove(int x, int y) {
        if (x == 0 && y == 0) {
            return;
        }
        synchronized (mouseLock) {
            pendingMouseX += x;
            pendingMouseY += y;
            if (mouseRequestInFlight) {
                return;
            }
            mouseRequestInFlight = true;
        }
        sendPendingMouseMove();
    }

    private void sendPendingMouseMove() {
        final int x;
        final int y;
        synchronized (mouseLock) {
            x = pendingMouseX;
            y = pendingMouseY;
            pendingMouseX = 0;
            pendingMouseY = 0;
            if (x == 0 && y == 0) {
                mouseRequestInFlight = false;
                return;
            }
        }
        String path = "/?command=" + Uri.encode("MOUSE:" + x + ":" + y);
        request(path, response -> sendPendingMouseMove(), error -> {
            synchronized (mouseLock) {
                pendingMouseX = 0;
                pendingMouseY = 0;
                mouseRequestInFlight = false;
            }
            connectionStatus.setTextColor(Color.rgb(255, 144, 144));
            connectionStatus.setText("Mouse send failed: " + error);
        });
    }

    private void toggleLeftButtonHold() {
        leftButtonHeld = !leftButtonHeld;
        sendCommand(leftButtonHeld ? "MOUSEDOWN:left" : "MOUSEUP:left");
        holdLeftButton.setText(leftButtonHeld ? "RELEASE LMB" : "HOLD LMB");
        holdLeftButton.setTextColor(leftButtonHeld ? BACKGROUND : TEXT);
        holdLeftButton.setBackgroundColor(leftButtonHeld ? ACCENT : SURFACE_ALT);
    }

    private void sendScroll(int amount) {
        if (amount == 0) {
            return;
        }
        synchronized (mouseLock) {
            pendingScroll += amount;
            if (scrollRequestInFlight) {
                return;
            }
            scrollRequestInFlight = true;
        }
        sendPendingScroll();
    }

    private void sendPendingScroll() {
        final int amount;
        synchronized (mouseLock) {
            amount = pendingScroll;
            pendingScroll = 0;
            if (amount == 0) {
                scrollRequestInFlight = false;
                return;
            }
        }
        request("/?command=" + Uri.encode("SCROLL:" + amount), response -> sendPendingScroll(), error -> {
            synchronized (mouseLock) {
                pendingScroll = 0;
                scrollRequestInFlight = false;
            }
            connectionStatus.setTextColor(Color.rgb(255, 144, 144));
            connectionStatus.setText("Scroll send failed: " + error);
        });
    }

    private void request(String path, Result success, Result failure) {
        if (firmwareUpdating) return;
        String address = addressInput.getText().toString().trim();
        network.execute(() -> {
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL("http://" + address + path).openConnection();
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(3000);
                connection.setRequestMethod("GET");
                int code = connection.getResponseCode();
                BufferedReader reader = new BufferedReader(new InputStreamReader(
                        code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream()));
                String response = reader.readLine();
                reader.close();
                connection.disconnect();
                if (code >= 200 && code < 300) {
                    ui.post(() -> success.accept(response == null ? "OK" : response));
                } else {
                    ui.post(() -> failure.accept("HTTP " + code));
                }
            } catch (Exception error) {
                ui.post(() -> failure.accept(error.getMessage() == null ? "network error" : error.getMessage()));
            }
        });
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackgroundColor(SURFACE);
        return card;
    }

    private TextView sectionTitle(String value) {
        return text(value, 16, TEXT, Typeface.BOLD);
    }

    private TextView text(String value, int size, int color, int style) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.DEFAULT, style);
        return view;
    }

    private EditText input(String hint, int inputType) {
        EditText view = new EditText(this);
        view.setHint(hint);
        view.setHintTextColor(MUTED);
        view.setTextColor(TEXT);
        view.setTextSize(15);
        view.setSingleLine(false);
        view.setInputType(inputType);
        view.setPadding(dp(12), 0, dp(12), 0);
        view.setBackgroundColor(SURFACE_ALT);
        return view;
    }

    private Button button(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(13);
        button.setTextColor(primary ? BACKGROUND : TEXT);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setPadding(dp(6), 0, dp(6), 0);
        button.setAllCaps(false);
        button.setBackgroundColor(primary ? ACCENT : SURFACE_ALT);
        return button;
    }

    private LinearLayout.LayoutParams margin(int left, int top, int right, int bottom) {
        return marginParams(-1, -2, left, top, right, bottom);
    }

    private LinearLayout.LayoutParams marginParams(int width, int height, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    private LinearLayout.LayoutParams weightedMarginParams(int width, int height, float weight, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height, weight);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    protected void pauseHid(boolean updating) {
        for (int usage : new HashSet<>(heldKeyUsages)) sendCommand("KEYUP:" + usage);
        heldKeyUsages.clear();
        if (leftButtonHeld) { sendCommand("MOUSEUP:left"); leftButtonHeld = false; }
        firmwareUpdating = updating;
        synchronized (mouseLock) {
            pendingMouseX = pendingMouseY = pendingScroll = 0;
            mouseRequestInFlight = scrollRequestInFlight = false;
        }
        enableControls(hidPanel, !updating);
    }

    private void enableControls(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); ++i) enableControls(group.getChildAt(i), enabled);
        }
    }

    @Override
    protected void onDestroy() {
        network.shutdownNow();
        super.onDestroy();
    }

    private interface Result {
        void accept(String value);
    }

    private class TouchpadView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float lastX;
        private float lastY;
        private float remainderX;
        private float remainderY;
        private float lastTwoFingerY;
        private boolean moved;
        private boolean multiTouchGesture;
        private boolean twoFingerClickSent;

        TouchpadView() {
            super(MainActivity.this);
            setBackgroundColor(SURFACE_ALT);
            setContentDescription("Touchpad: drag to move the mouse, tap to left click");
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            paint.setColor(MUTED);
            paint.setTextSize(dp(14));
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("One finger: move and tap to click", getWidth() / 2f, getHeight() / 2f - dp(16), paint);
            paint.setTextSize(dp(12));
            canvas.drawText("Two fingers: scroll, or tap for right click", getWidth() / 2f, getHeight() / 2f + dp(12), paint);
            canvas.drawText("Use HOLD LMB for drag selection", getWidth() / 2f, getHeight() / 2f + dp(36), paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    lastX = event.getX();
                    lastY = event.getY();
                    remainderX = 0;
                    remainderY = 0;
                    moved = false;
                    multiTouchGesture = false;
                    twoFingerClickSent = false;
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (event.getPointerCount() == 2) {
                        multiTouchGesture = true;
                        lastTwoFingerY = averageY(event);
                        moved = false;
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    if (event.getPointerCount() >= 2) {
                        float deltaY = averageY(event) - lastTwoFingerY;
                        int scroll = Math.round(-deltaY * 0.35f);
                        lastTwoFingerY = averageY(event);
                        if (scroll != 0) {
                            moved = true;
                            sendScroll(scroll);
                        }
                        return true;
                    }
                    if (multiTouchGesture) {
                        return true;
                    }
                    float deltaX = (event.getX() - lastX) * 1.35f + remainderX;
                    float deltaY = (event.getY() - lastY) * 1.35f + remainderY;
                    int moveX = Math.round(deltaX);
                    int moveY = Math.round(deltaY);
                    remainderX = deltaX - moveX;
                    remainderY = deltaY - moveY;
                    lastX = event.getX();
                    lastY = event.getY();
                    if (moveX != 0 || moveY != 0) {
                        moved = true;
                        sendMouseMove(moveX, moveY);
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_UP:
                    if (event.getPointerCount() == 2 && !moved && !twoFingerClickSent) {
                        sendCommand("CLICK:right");
                        twoFingerClickSent = true;
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    getParent().requestDisallowInterceptTouchEvent(false);
                    if (!moved && !multiTouchGesture) {
                        sendCommand("CLICK:left");
                        performClick();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    getParent().requestDisallowInterceptTouchEvent(false);
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }

        private float averageY(MotionEvent event) {
            return (event.getY(0) + event.getY(1)) / 2f;
        }
    }
}
