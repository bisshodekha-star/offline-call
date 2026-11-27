package com.offlinecall.app;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class MainActivity extends Activity {

    private static final UUID APP_UUID =
            UUID.fromString("6b92a546-11cf-4a0d-ae32-c6ea55561742");

    private static final int REQUEST_PERMISSIONS = 100;
    private static final int TYPE_TEXT = 1;
    private static final int TYPE_AUDIO = 2;
    private static final int MAX_FRAME = 8192;
    private static final int SAMPLE_RATE = 8000;

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothServerSocket serverSocket;
    private BluetoothSocket socket;
    private DataOutputStream output;
    private final Object outputLock = new Object();

    private volatile boolean running = true;
    private volatile boolean voiceEnabled = false;

    private AudioRecord audioRecord;
    private AudioTrack audioTrack;

    private SharedPreferences preferences;
    private LinearLayout root;
    private TextView statusView;
    private TextView chatView;
    private ScrollView chatScroll;
    private ListView deviceList;
    private Button voiceButton;

    private final List<BluetoothDevice> devices = new ArrayList<>();
    private final List<String> deviceNames = new ArrayList<>();
    private ArrayAdapter<String> deviceAdapter;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("offline_call", MODE_PRIVATE);
        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();

        if (bluetoothAdapter == null) {
            Toast.makeText(this, "এই ফোনে Bluetooth নেই", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        showLogin();
    }

    private LinearLayout newRoot() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        layout.setPadding(pad, pad, pad, pad);
        setContentView(layout);
        return layout;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private TextView label(String text, int size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        return view;
    }

    private EditText field(String hint) {
        EditText view = new EditText(this);
        view.setHint(hint);
        view.setSingleLine(true);
        return view;
    }

    private Button button(String text) {
        Button view = new Button(this);
        view.setText(text);
        return view;
    }

    private void showLogin() {
        root = newRoot();

        boolean registered = preferences.contains("pin_hash");
        root.addView(label("Offline Call", 28));
        root.addView(label(
                registered ? "স্থানীয় PIN দিয়ে লগইন করুন"
                           : "প্রথমে একটি স্থানীয় প্রোফাইল তৈরি করুন",
                16));

        EditText nameInput = field("আপনার নাম");
        if (!registered) {
            root.addView(nameInput);
        }

        EditText pinInput = field("কমপক্ষে ৪ সংখ্যার PIN");
        pinInput.setInputType(
                InputType.TYPE_CLASS_NUMBER |
                InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        root.addView(pinInput);

        Button loginButton = button(registered ? "লগইন" : "প্রোফাইল তৈরি");
        root.addView(loginButton);

        loginButton.setOnClickListener(v -> {
            String pin = pinInput.getText().toString();

            if (pin.length() < 4 || !pin.matches("[0-9]+")) {
                toast("কমপক্ষে ৪ সংখ্যার PIN দিন");
                return;
            }

            try {
                if (!registered) {
                    String name = nameInput.getText().toString().trim();

                    if (name.isEmpty()) {
                        toast("নাম লিখুন");
                        return;
                    }

                    byte[] salt = new byte[16];
                    new SecureRandom().nextBytes(salt);
                    byte[] hash = derivePin(pin, salt);

                    preferences.edit()
                            .putString("name", name)
                            .putString("pin_salt",
                                    Base64.encodeToString(salt, Base64.NO_WRAP))
                            .putString("pin_hash",
                                    Base64.encodeToString(hash, Base64.NO_WRAP))
                            .apply();
                } else {
                    byte[] salt = Base64.decode(
                            preferences.getString("pin_salt", ""),
                            Base64.NO_WRAP);
                    byte[] stored = Base64.decode(
                            preferences.getString("pin_hash", ""),
                            Base64.NO_WRAP);

                    if (!MessageDigest.isEqual(stored, derivePin(pin, salt))) {
                        toast("PIN সঠিক নয়");
                        return;
                    }
                }

                showMain();
                requestNeededPermissions();
            } catch (Exception e) {
                toast("লগইন করা যায়নি");
            }
        });
    }

    private byte[] derivePin(String pin, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(
                pin.toCharArray(), salt, 100_000, 256);
        try {
            return SecretKeyFactory
                    .getInstance("PBKDF2WithHmacSHA1")
                    .generateSecret(spec)
                    .getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private void showMain() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        root = newRoot();

        root.addView(label(
                "Offline Call — " + preferences.getString("name", "User"),
                22));

        statusView = label("Bluetooth সংযোগ নেই", 15);
        root.addView(statusView);

        LinearLayout topButtons = new LinearLayout(this);
        topButtons.setOrientation(LinearLayout.HORIZONTAL);

        Button settingsButton = button("Bluetooth সেটিংস");
        Button refreshButton = button("Paired ফোন দেখুন");

        topButtons.addView(settingsButton,
                new LinearLayout.LayoutParams(0, -2, 1));
        topButtons.addView(refreshButton,
                new LinearLayout.LayoutParams(0, -2, 1));

        root.addView(topButtons);

        root.addView(label("সংযোগ করতে paired ফোনে চাপুন:", 14));

        deviceList = new ListView(this);
        deviceAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_list_item_1, deviceNames);
        deviceList.setAdapter(deviceAdapter);

        root.addView(deviceList,
                new LinearLayout.LayoutParams(-1, dp(120)));

        root.addView(label("চ্যাট:", 16));

        chatScroll = new ScrollView(this);
        chatView = label("", 15);
        chatScroll.addView(chatView);

        root.addView(chatScroll,
                new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout messageRow = new LinearLayout(this);
        EditText messageInput = field("মেসেজ লিখুন");
        Button sendButton = button("পাঠান");

        messageRow.addView(messageInput,
                new LinearLayout.LayoutParams(0, -2, 1));
        messageRow.addView(sendButton);
        root.addView(messageRow);

        LinearLayout callRow = new LinearLayout(this);
        voiceButton = button("ভয়েস চালু");
        Button disconnectButton = button("সংযোগ বন্ধ");

        callRow.addView(voiceButton,
                new LinearLayout.LayoutParams(0, -2, 1));
        callRow.addView(disconnectButton,
                new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(callRow);

        settingsButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            } catch (Exception e) {
                toast("Bluetooth সেটিংস খোলা যায়নি");
            }
        });

        refreshButton.setOnClickListener(v -> refreshDevices());

        deviceList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < devices.size()) {
                connectToDevice(devices.get(position));
            }
        });

        sendButton.setOnClickListener(v -> {
            String text = messageInput.getText().toString().trim();
            if (text.isEmpty()) return;

            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_FRAME) {
                toast("মেসেজটি অনেক বড়");
                return;
            }

            if (sendFrame(TYPE_TEXT, data, data.length)) {
                appendChat("আমি: " + text);
                messageInput.setText("");
            } else {
                toast("প্রথমে ফোন সংযুক্ত করুন");
            }
        });

        voiceButton.setOnClickListener(v -> {
            if (voiceEnabled) {
                stopVoice();
            } else {
                startVoice();
            }
        });

        disconnectButton.setOnClickListener(v -> {
            disconnect();
            setStatus("সংযোগ বন্ধ");
        });
    }

    private void requestNeededPermissions() {
        List<String> permissions = new ArrayList<>();

        if (Build.VERSION.SDK_INT >= 31 &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT);
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO);
        }

        if (permissions.isEmpty()) {
            startServer();
            refreshDevices();
        } else {
            requestPermissions(
                    permissions.toArray(new String[0]),
                    REQUEST_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == REQUEST_PERMISSIONS) {
            if (hasBluetoothPermission()) {
                startServer();
                refreshDevices();
            } else {
                toast("Bluetooth অনুমতি প্রয়োজন");
            }
        }
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private void refreshDevices() {
        if (!hasBluetoothPermission()) {
            requestNeededPermissions();
            return;
        }

        try {
            if (!bluetoothAdapter.isEnabled()) {
                toast("আগে Bluetooth চালু করুন");
                return;
            }

            devices.clear();
            deviceNames.clear();

            Set<BluetoothDevice> bonded = bluetoothAdapter.getBondedDevices();
            for (BluetoothDevice device : bonded) {
                devices.add(device);
                String name = device.getName();
                deviceNames.add(
                        (name == null ? "নামহীন ফোন" : name)
                                + "\n" + device.getAddress());
            }

            deviceAdapter.notifyDataSetChanged();

            if (devices.isEmpty()) {
                toast("আগে Bluetooth সেটিংস থেকে দুই ফোন pair করুন");
            }

            startServer();
        } catch (SecurityException e) {
            toast("Bluetooth অনুমতি প্রয়োজন");
        }
    }

    private synchronized void startServer() {
        if (!running || serverSocket != null || !hasBluetoothPermission()) {
            return;
        }

        try {
            if (!bluetoothAdapter.isEnabled()) return;

            serverSocket =
                    bluetoothAdapter.listenUsingRfcommWithServiceRecord(
                            "OfflineCall", APP_UUID);

            BluetoothServerSocket localServer = serverSocket;

            new Thread(() -> {
                while (running) {
                    try {
                        BluetoothSocket incoming = localServer.accept();
                        if (incoming != null) {
                            attachSocket(incoming);
                        }
                    } catch (IOException | SecurityException e) {
                        break;
                    }
                }

                synchronized (MainActivity.this) {
                    if (serverSocket == localServer) {
                        serverSocket = null;
                    }
                }
            }, "bluetooth-server").start();

        } catch (IOException | SecurityException e) {
            setStatus("Bluetooth server চালু হয়নি");
        }
    }

    private void connectToDevice(BluetoothDevice device) {
        if (!hasBluetoothPermission()) {
            toast("Bluetooth অনুমতি প্রয়োজন");
            return;
        }

        setStatus("সংযোগ করা হচ্ছে...");

        new Thread(() -> {
            BluetoothSocket candidate = null;
            try {
                candidate = device.createRfcommSocketToServiceRecord(APP_UUID);
                candidate.connect();
                attachSocket(candidate);
            } catch (IOException | SecurityException e) {
                if (candidate != null) {
                    try {
                        candidate.close();
                    } catch (IOException ignored) {}
                }
                setStatus("সংযোগ ব্যর্থ। অন্য ফোনে অ্যাপ খোলা আছে কি দেখুন।");
            }
        }, "bluetooth-connect").start();
    }

    private synchronized void attachSocket(BluetoothSocket newSocket) {
        disconnect();

        try {
            socket = newSocket;
            output = new DataOutputStream(newSocket.getOutputStream());

            String peerName = "অন্য ফোন";
            try {
                String name = newSocket.getRemoteDevice().getName();
                if (name != null) peerName = name;
            } catch (SecurityException ignored) {}

            setStatus("সংযুক্ত: " + peerName);
            appendChat("সংযোগ হয়েছে।");

            new Thread(() -> readLoop(newSocket),
                    "bluetooth-reader").start();

        } catch (IOException e) {
            try {
                newSocket.close();
            } catch (IOException ignored) {}
            socket = null;
            output = null;
            setStatus("সংযোগ চালু করা যায়নি");
        }
    }

    private void readLoop(BluetoothSocket activeSocket) {
        try {
            DataInputStream input =
                    new DataInputStream(activeSocket.getInputStream());

            while (running && !activeSocket.isClosed()) {
                int type = input.readUnsignedByte();
                int length = input.readInt();

                if (length < 0 || length > MAX_FRAME) {
                    throw new IOException("Invalid frame");
                }

                byte[] data = new byte[length];
                input.readFully(data);

                if (type == TYPE_TEXT) {
                    String text = new String(data, StandardCharsets.UTF_8);
                    appendChat("অন্যজন: " + text);
                } else if (type == TYPE_AUDIO && voiceEnabled) {
                    AudioTrack track = audioTrack;
                    if (track != null) {
                        try {
                            track.write(data, 0, data.length);
                        } catch (IllegalStateException ignored) {
                            // ভয়েস বন্ধ হওয়ার মুহূর্তে হতে পারে, সংযোগ কাটবে না
                        }
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            synchronized (this) {
                if (socket == activeSocket) {
                    disconnect();
                    setStatus("সংযোগ বিচ্ছিন্ন");
                }
            }
        }
    }

    private boolean sendFrame(int type, byte[] data, int length) {
        synchronized (outputLock) {
            if (output == null || length > MAX_FRAME) return false;

            try {
                output.writeByte(type);
                output.writeInt(length);
                output.write(data, 0, length);
                output.flush();
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    private void startVoice() {
        if (socket == null || !socket.isConnected()) {
            toast("প্রথমে অন্য ফোনের সঙ্গে সংযোগ করুন");
            return;
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    REQUEST_PERMISSIONS);
            toast("মাইক্রোফোন অনুমতি দিন, তারপর আবার চেষ্টা করুন");
            return;
        }

        int recordMin = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);

        int playMin = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);

        if (recordMin <= 0 || playMin <= 0) {
            toast("এই ফোনে অডিও সেটআপ সমর্থিত নয়");
            return;
        }

        AudioRecord recorder = null;
        AudioTrack player = null;

        try {
            recorder = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(recordMin, 2048));

            player = new AudioTrack(
                    AudioManager.STREAM_VOICE_CALL,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(playMin, 2048),
                    AudioTrack.MODE_STREAM);

            if (recorder.getState() != AudioRecord.STATE_INITIALIZED ||
                    player.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("Audio init failed");
            }

            audioRecord = recorder;
            audioTrack = player;

            player.play();
            recorder.startRecording();

            voiceEnabled = true;
            voiceButton.setText("ভয়েস বন্ধ");
            appendChat("ভয়েস চালু। অন্য ফোনেও ভয়েস চালু করতে হবে।");

            AudioRecord localRecorder = recorder;
            new Thread(() -> {
                byte[] buffer = new byte[1024];

                while (voiceEnabled && running) {
                    int count;
                    try {
                        count = localRecorder.read(buffer, 0, buffer.length);
                    } catch (IllegalStateException e) {
                        break;
                    }

                    if (count > 0 &&
                            !sendFrame(TYPE_AUDIO, buffer, count)) {
                        runOnUiThread(() -> {
                            stopVoice();
                            toast("ভয়েস সংযোগ বন্ধ হয়েছে");
                        });
                        break;
                    }
                }
            }, "voice-recorder").start();

        } catch (Exception e) {
            voiceEnabled = false;
            audioRecord = null;
            audioTrack = null;

            if (recorder != null) {
                try { recorder.release(); } catch (Exception ignored) {}
            }
            if (player != null) {
                try { player.release(); } catch (Exception ignored) {}
            }

            toast("ভয়েস চালু করা যায়নি");
        }
    }

    private synchronized void stopVoice() {
        voiceEnabled = false;

        AudioRecord recorder = audioRecord;
        AudioTrack player = audioTrack;

        audioRecord = null;
        audioTrack = null;

        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
        }

        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
        }

        runOnUiThread(() -> {
            if (voiceButton != null) {
                voiceButton.setText("ভয়েস চালু");
            }
        });
    }

    private synchronized void disconnect() {
        stopVoice();

        BluetoothSocket oldSocket = socket;
        socket = null;

        synchronized (outputLock) {
            output = null;
        }

        if (oldSocket != null) {
            try {
                oldSocket.close();
            } catch (IOException ignored) {}
        }
    }

    private void setStatus(String text) {
        runOnUiThread(() -> {
            if (statusView != null) statusView.setText(text);
        });
    }

    private void appendChat(String text) {
        runOnUiThread(() -> {
            if (chatView != null) {
                chatView.append(text + "\n\n");
                chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        running = false;
        disconnect();

        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {}
            serverSocket = null;
        }

        super.onDestroy();
    }
}
