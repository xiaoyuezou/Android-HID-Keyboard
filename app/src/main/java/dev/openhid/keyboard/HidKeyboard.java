package dev.openhid.keyboard;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Keeps a paired computer connected as a Bluetooth HID keyboard. */
public final class HidKeyboard {
    public interface Listener {
        void onStatus(String status);
        void onTextSent(String description);
        void onSendError(String message);
    }

    private static final String PREFS = "hid_settings";
    private static final String HOST_ADDRESS = "host_address";
    private static final String HOST_NAME = "host_name";
    private static final int KEY_DELAY_MS = 18;
    private static final int ENTER_DELAY_MS = 120;
    private static final int MAX_PENDING = 16;

    // Standard eight-byte, six-key rollover keyboard report, without a report ID.
    private static final byte[] KEYBOARD_DESCRIPTOR = {
            0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01,
            0x05, 0x07, 0x19, (byte) 0xE0, 0x29, (byte) 0xE7,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, (byte) 0x95, 0x08,
            (byte) 0x81, 0x02, (byte) 0x95, 0x01, 0x75, 0x08,
            (byte) 0x81, 0x01, (byte) 0x95, 0x05, 0x75, 0x01,
            0x05, 0x08, 0x19, 0x01, 0x29, 0x05, (byte) 0x91, 0x02,
            (byte) 0x95, 0x01, 0x75, 0x03, (byte) 0x91, 0x01,
            (byte) 0x95, 0x06, 0x75, 0x08, 0x15, 0x00,
            0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65,
            (byte) 0x81, 0x00, (byte) 0xC0
    };

    private final Context context;
    private final SharedPreferences preferences;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;
    private final ArrayDeque<PendingText> queue = new ArrayDeque<>();

    private BluetoothHidDevice hid;
    private BluetoothDevice connected;
    private boolean active;
    private boolean profileRequested;
    private boolean registered;
    private boolean registrationRequested;
    private boolean retryScheduled;
    private boolean sending;
    private boolean releasePending;
    private PendingText current;
    private int keyIndex;

    private final Runnable retry = () -> {
        retryScheduled = false;
        if (active) {
            if (hid == null) {
                profileRequested = false;
                start();
            } else {
                attemptConnect();
            }
        }
    };
    private final Runnable sendNext = this::sendStep;

    private final BluetoothProfile.ServiceListener profileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile != BluetoothProfile.HID_DEVICE) return;
            main.post(() -> {
                if (!active) {
                    adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy);
                    return;
                }
                hid = (BluetoothHidDevice) proxy;
                registerHid();
            });
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile != BluetoothProfile.HID_DEVICE) return;
            main.post(() -> {
                if (!active) return;
                hid = null;
                registered = false;
                registrationRequested = false;
                connected = null;
                profileRequested = false;
                abortSending();
                listener.onStatus("蓝牙：服务断开，正在重连");
                scheduleRetry();
            });
        }
    };

    private final BluetoothHidDevice.Callback hidCallback = new BluetoothHidDevice.Callback() {
        @Override
        public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            if (hid == null) return;
            try {
                if (id != 0) {
                    hid.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID);
                } else if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                    hid.replyReport(device, type, id, new byte[8]);
                } else if (type == BluetoothHidDevice.REPORT_TYPE_OUTPUT) {
                    hid.replyReport(device, type, id, new byte[1]);
                } else {
                    hid.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ);
                }
            } catch (RuntimeException ignored) {
                // A disconnect may race this host request.
            }
        }

        @Override
        public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
            if (hid == null) return;
            if (type == BluetoothHidDevice.REPORT_TYPE_OUTPUT && id == 0
                    && data != null && data.length == 1) return; // Keyboard LEDs.
            try {
                hid.reportError(device, id != 0
                        ? BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID
                        : BluetoothHidDevice.ERROR_RSP_INVALID_PARAM);
            } catch (RuntimeException ignored) { }
        }

        @Override
        public void onVirtualCableUnplug(BluetoothDevice device) {
            String selected = preferences.getString(HOST_ADDRESS, null);
            if (device != null && selected != null && selected.equals(device.getAddress())) {
                preferences.edit().remove(HOST_ADDRESS).remove(HOST_NAME).apply();
                connected = null;
                abortSending();
                listener.onStatus("蓝牙：电脑已取消配对，请重新选择设备");
            }
        }

        @Override
        public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean isRegistered) {
            registrationRequested = false;
            registered = isRegistered;
            if (!active) return;
            if (isRegistered) {
                attemptConnect();
            } else {
                connected = null;
                abortSending();
                listener.onStatus("蓝牙：键盘服务已停止");
                scheduleRetry();
            }
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice device, int state) {
            if (!active) return;
            String selected = preferences.getString(HOST_ADDRESS, null);
            if (device == null || selected == null || !selected.equals(device.getAddress())) return;
            if (state == BluetoothProfile.STATE_CONNECTED) {
                connected = device;
                main.removeCallbacks(retry);
                retryScheduled = false;
                try {
                    hid.sendReport(device, 0, new byte[8]);
                } catch (RuntimeException ignored) {
                    // The first input will report a send failure if the connection is unusable.
                }
                listener.onStatus("蓝牙：已连接 " + selectedName());
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                connected = null;
                abortSending();
                listener.onStatus("蓝牙：连接断开，正在重连 " + selectedName());
                scheduleRetry();
            } else {
                listener.onStatus("蓝牙：正在连接 " + selectedName());
            }
        }
    };

    public HidKeyboard(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.preferences = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        BluetoothManager manager = this.context.getSystemService(BluetoothManager.class);
        this.adapter = manager == null ? null : manager.getAdapter();
    }

    public void start() {
        active = true;
        if (adapter == null) {
            listener.onStatus("蓝牙：此设备不支持蓝牙");
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                listener.onStatus("蓝牙：请开启手机蓝牙");
                return;
            }
            if (profileRequested) return;
            profileRequested = adapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE);
            listener.onStatus(profileRequested ? "蓝牙：正在启动键盘服务" : "蓝牙：无法启动键盘服务");
            if (!profileRequested) scheduleRetry();
        } catch (RuntimeException error) {
            listener.onStatus("蓝牙：缺少权限或服务不可用");
        }
    }

    public void stop() {
        active = false;
        main.removeCallbacks(retry);
        main.removeCallbacks(sendNext);
        retryScheduled = false;
        abortSending();
        if (hid != null) {
            try {
                if (registered) hid.unregisterApp();
                adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid);
            } catch (RuntimeException ignored) {
                // The OS may already have released this profile while stopping.
            }
        }
        hid = null;
        connected = null;
        registered = false;
        registrationRequested = false;
        profileRequested = false;
    }

    public List<BluetoothDevice> bondedDevices() {
        List<BluetoothDevice> devices = new ArrayList<>();
        if (adapter == null) return devices;
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) devices.addAll(bonded);
            devices.sort(Comparator.comparing(device -> {
                String name = device.getName();
                return name == null ? device.getAddress() : name;
            }));
        } catch (SecurityException ignored) {
            listener.onStatus("蓝牙：请授予附近设备权限");
        }
        return devices;
    }

    public void selectDevice(BluetoothDevice device) {
        String name;
        try {
            name = device.getName();
            if (name == null || name.isEmpty()) name = device.getAddress();
            preferences.edit().putString(HOST_ADDRESS, device.getAddress())
                    .putString(HOST_NAME, name).apply();
            if (connected != null && hid != null && !connected.getAddress().equals(device.getAddress())) {
                abortSending();
                hid.disconnect(connected);
                connected = null;
            }
            listener.onStatus("蓝牙：已选择 " + name + "，正在连接");
            attemptConnect();
        } catch (RuntimeException error) {
            listener.onStatus("蓝牙：无法选择该设备");
        }
    }

    public void reconnect() {
        if (hid == null) start();
        else attemptConnect();
    }

    public boolean isConnected() {
        return hid != null && registered && connected != null;
    }

    public boolean isRegistered() {
        return hid != null && registered;
    }

    /** Returns null when queued; otherwise returns an error message. */
    public String sendText(String text, String description, boolean appendEnter) {
        List<KeyboardMapper.KeyStroke> strokes;
        try {
            strokes = KeyboardMapper.encode(text, appendEnter);
        } catch (IllegalArgumentException error) {
            return error.getMessage();
        }
        if (!isConnected()) return "蓝牙未连接，请连接电脑后重试";
        if (queue.size() >= MAX_PENDING) return "待发送内容过多，请稍后重试";
        queue.add(new PendingText(strokes, appendEnter ? description + " + 回车" : description));
        if (!sending) {
            sending = true;
            main.post(sendNext);
        }
        return null;
    }

    private void attemptConnect() {
        if (!active || hid == null || adapter == null) return;
        if (!registered) {
            registerHid();
            return;
        }
        String address = preferences.getString(HOST_ADDRESS, null);
        if (address == null) {
            listener.onStatus("蓝牙：请先配对电脑，然后点“选择电脑”");
            return;
        }
        try {
            BluetoothDevice device = adapter.getRemoteDevice(address);
            if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
                listener.onStatus("蓝牙：已保存的电脑不再配对，请重新选择");
                return;
            }
            int state = hid.getConnectionState(device);
            if (state == BluetoothProfile.STATE_CONNECTED) {
                connected = device;
                listener.onStatus("蓝牙：已连接 " + selectedName());
                return;
            }
            if (state != BluetoothProfile.STATE_CONNECTING) {
                if (!hid.connect(device)) listener.onStatus("蓝牙：连接请求失败，稍后重试");
                else listener.onStatus("蓝牙：正在连接 " + selectedName());
            }
            scheduleRetry();
        } catch (RuntimeException error) {
            listener.onStatus("蓝牙：连接失败，请检查配对与权限");
            scheduleRetry();
        }
    }

    private void registerHid() {
        if (!active || hid == null || registered || registrationRequested) return;
        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                "Android HID Keyboard", "NFC and text input", "Open HID",
                BluetoothHidDevice.SUBCLASS1_KEYBOARD, KEYBOARD_DESCRIPTOR);
        try {
            registrationRequested = hid.registerApp(sdp, null, null,
                    command -> main.post(command), hidCallback);
            listener.onStatus(registrationRequested
                    ? "蓝牙：正在注册键盘服务" : "蓝牙：键盘服务注册失败");
            if (!registrationRequested) scheduleRetry();
        } catch (RuntimeException error) {
            registrationRequested = false;
            listener.onStatus("蓝牙：键盘服务不可用");
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        if (!active || retryScheduled) return;
        retryScheduled = true;
        main.postDelayed(retry, 5000);
    }

    private void sendStep() {
        if (current == null) {
            current = queue.poll();
            keyIndex = 0;
            releasePending = false;
            if (current == null) {
                sending = false;
                return;
            }
        }
        if (!isConnected()) {
            abortSending();
            return;
        }
        byte[] report = new byte[8];
        if (!releasePending) {
            KeyboardMapper.KeyStroke stroke = current.strokes.get(keyIndex);
            report[0] = (byte) stroke.modifier;
            report[2] = (byte) stroke.usage;
        }
        try {
            if (!hid.sendReport(connected, 0, report)) {
                abortSending();
                return;
            }
        } catch (RuntimeException error) {
            abortSending();
            return;
        }
        int delay = KEY_DELAY_MS;
        if (releasePending) {
            releasePending = false;
            keyIndex++;
            if (keyIndex == current.strokes.size()) {
                listener.onTextSent(current.description);
                current = null;
            } else if (current.strokes.get(keyIndex).usage == KeyboardMapper.ENTER) {
                // Keep Enter in this job, after the last character and its modifiers are released.
                delay = ENTER_DELAY_MS;
            }
        } else {
            releasePending = true;
        }
        main.postDelayed(sendNext, delay);
    }

    private void abortSending() {
        boolean hadPending = current != null || !queue.isEmpty();
        main.removeCallbacks(sendNext);
        if (hid != null && connected != null) {
            try { hid.sendReport(connected, 0, new byte[8]); }
            catch (RuntimeException ignored) { }
        }
        current = null;
        queue.clear();
        sending = false;
        releasePending = false;
        if (hadPending && active) {
            listener.onSendError("发送中断：请检查电脑输入框，再手动重试或重新扫描");
        }
    }

    private String selectedName() {
        return preferences.getString(HOST_NAME, "电脑");
    }

    private static final class PendingText {
        final List<KeyboardMapper.KeyStroke> strokes;
        final String description;

        PendingText(List<KeyboardMapper.KeyStroke> strokes, String description) {
            this.strokes = strokes;
            this.description = description;
        }
    }
}
