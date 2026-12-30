package dev.openhid.keyboard;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.TagLostException;
import android.nfc.tech.MifareClassic;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends Activity implements HidKeyboard.Listener {
    private static final int BLUETOOTH_PERMISSION_REQUEST = 100;
    private static final int ADVERTISE_PERMISSION_REQUEST = 101;
    private static final int DISCOVERABLE_REQUEST = 102;
    private static final long NFC_DEBOUNCE_MS = 1500;
    private static final int READ_ALL = 0;
    private static final int UID_REVERSED = 2;
    private static final String[] NFC_MODES = {"全读非零块", "UID 正序", "UID 逆序"};

    private EditText manualInput;
    private TextView bluetoothStatus;
    private TextView nfcStatus;
    private TextView lastEvent;
    private Button nfcModeButton;
    private CheckBox appendEnter;
    private int nfcMode;
    private NfcAdapter nfcAdapter;
    private final ExecutorService nfcWorker = Executors.newSingleThreadExecutor();
    private Future<?> activeScan;
    private AlertDialog blockPicker;
    private int readerSession;
    private HidKeyboard keyboard;
    private ToneGenerator tone;
    private Vibrator vibrator;
    private boolean foreground;
    private boolean permissionRequested;
    private String lastUid;
    private long lastUidAt;
    private String lastManual;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setContentView(R.layout.activity_main);

        bluetoothStatus = findViewById(R.id.bluetoothStatus);
        nfcStatus = findViewById(R.id.nfcStatus);
        lastEvent = findViewById(R.id.lastEvent);
        manualInput = findViewById(R.id.manualInput);
        nfcModeButton = findViewById(R.id.nfcMode);
        Button chooseDevice = findViewById(R.id.chooseDevice);
        Button pairDevice = findViewById(R.id.pairDevice);
        Button reconnect = findViewById(R.id.reconnect);
        Button sendText = findViewById(R.id.sendText);
        Button restoreText = findViewById(R.id.restoreText);

        nfcMode = getPreferences(MODE_PRIVATE).getInt("nfc_mode", READ_ALL);
        nfcModeButton.setText(NFC_MODES[nfcMode]);
        nfcModeButton.setOnClickListener(view -> chooseNfcMode());
        appendEnter = findViewById(R.id.appendEnter);
        appendEnter.setChecked(getPreferences(MODE_PRIVATE).getBoolean("append_enter", false));
        appendEnter.setOnCheckedChangeListener((button, checked) -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean("append_enter", checked).apply();
            if (checked) {
                Toast.makeText(this, "手动和 NFC 输入后都会按一次回车，可能提交网页表单",
                        Toast.LENGTH_LONG).show();
            }
        });
        chooseDevice.setOnClickListener(view -> showDeviceChooser());
        pairDevice.setOnClickListener(view -> startPairing());
        reconnect.setOnClickListener(view -> {
            if (hasBluetoothPermission()) keyboard.reconnect();
            else requestBluetoothPermission();
        });
        sendText.setOnClickListener(view -> sendManual());
        restoreText.setOnClickListener(view -> {
            if (lastManual != null) {
                manualInput.setText(lastManual);
                manualInput.setSelection(manualInput.length());
                showPhoneKeyboard();
            }
        });
        manualInput.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        manualInput.setOnEditorActionListener((view, actionId, event) -> {
            boolean confirmed = actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN);
            if (confirmed) {
                sendManual();
                return true;
            }
            return false;
        });

        keyboard = new HidKeyboard(this, this);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70);
        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        enableNfc();
        if (hasBluetoothPermission()) keyboard.start();
        else requestBluetoothPermission();
        manualInput.postDelayed(this::showPhoneKeyboard, 250);
    }

    @Override
    protected void onPause() {
        foreground = false;
        disableNfc();
        super.onPause();
    }

    @Override
    protected void onStop() {
        keyboard.stop();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        nfcWorker.shutdownNow();
        keyboard.stop();
        tone.release();
        super.onDestroy();
    }

    private void chooseNfcMode() {
        new AlertDialog.Builder(this)
                .setTitle("NFC 输入模式")
                .setSingleChoiceItems(NFC_MODES, nfcMode, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == nfcMode) return;
                    disableNfc();
                    nfcMode = which;
                    lastUid = null;
                    getPreferences(MODE_PRIVATE).edit().putInt("nfc_mode", which).apply();
                    nfcModeButton.setText(NFC_MODES[which]);
                    if (foreground) enableNfc();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void disableNfc() {
        // Ignore old reader callbacks and results after a pause or a mode change.
        readerSession++;
        if (activeScan != null) {
            activeScan.cancel(true);
            activeScan = null;
        }
        if (blockPicker != null) {
            blockPicker.dismiss();
            blockPicker = null;
        }
        if (nfcAdapter != null) nfcAdapter.disableReaderMode(this);
    }

    private void enableNfc() {
        if (nfcAdapter == null) {
            nfcStatus.setText("NFC：此手机不支持，仍可手动输入");
            return;
        }
        if (!nfcAdapter.isEnabled()) {
            nfcStatus.setText("NFC：已关闭，请在系统设置中开启");
            return;
        }
        int flags = NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
                | NfcAdapter.FLAG_READER_NFC_F | NfcAdapter.FLAG_READER_NFC_V
                | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK;
        int session = readerSession;
        nfcAdapter.enableReaderMode(this, tag ->
                runOnUiThread(() -> onTagDiscovered(tag, session)), flags, null);
        nfcStatus.setText("NFC：等待标签 · " + NFC_MODES[nfcMode]);
    }

    private void onTagDiscovered(Tag tag, int session) {
        if (!foreground || session != readerSession || activeScan != null || blockPicker != null) return;
        String uid;
        try {
            uid = UidFormatter.format(tag.getId(), nfcMode == UID_REVERSED);
        } catch (IllegalArgumentException error) {
            showError(error.getMessage());
            return;
        }
        if (uid.equals(lastUid) && SystemClock.elapsedRealtime() - lastUidAt < NFC_DEBOUNCE_MS) return;
        if (nfcMode != READ_ALL) {
            sendNfc(uid, uid, "NFC UID " + uid);
            return;
        }
        nfcStatus.setText("NFC：正在读取全部数据块，请保持贴卡");
        activeScan = nfcWorker.submit(() -> readClassic(tag, uid, session));
    }

    private void readClassic(Tag tag, String uid, int session) {
        List<ClassicScan.TextBlock> candidates;
        try (MifareClassic card = MifareClassic.get(tag)) {
            if (card == null) {
                throw new ClassicScan.ScanException("手机或标签不支持 MIFARE Classic，可切换到 UID 模式");
            }
            card.connect();
            candidates = ClassicScan.readAll(card.getSectorCount(), card::getBlockCountInSector,
                    sector -> card.authenticateSectorWithKeyA(sector, MifareClassic.KEY_DEFAULT),
                    card::readBlock);
        } catch (TagLostException error) {
            finishScan(session, () -> showError("标签已移开，未发送，请重新贴卡"));
            return;
        } catch (ClassicScan.ScanException error) {
            finishScan(session, () -> showError(error.getMessage()));
            return;
        } catch (IOException | RuntimeException error) {
            finishScan(session, () -> showError("NFC 读取中断，未发送，请重新贴卡"));
            return;
        }
        finishScan(session, () -> chooseBlock(uid, candidates));
    }

    private void finishScan(int session, Runnable result) {
        runOnUiThread(() -> {
            if (!foreground || session != readerSession) return;
            activeScan = null;
            nfcStatus.setText("NFC：等待标签 · " + NFC_MODES[nfcMode]);
            result.run();
        });
    }

    private void chooseBlock(String uid, List<ClassicScan.TextBlock> candidates) {
        if (candidates.size() == 1) {
            sendBlock(uid, candidates.get(0));
            return;
        }
        String[] labels = new String[candidates.size()];
        for (int i = 0; i < labels.length; i++) {
            ClassicScan.TextBlock block = candidates.get(i);
            labels[i] = block.label() + "    " + block.text;
        }
        blockPicker = new AlertDialog.Builder(this)
                .setTitle("发现多个文本块，选择要发送的内容")
                .setItems(labels, (dialog, which) -> {
                    if (foreground && dialog == blockPicker) sendBlock(uid, candidates.get(which));
                })
                .setNegativeButton("取消", null)
                .setOnDismissListener(dialog -> {
                    if (dialog == blockPicker) blockPicker = null;
                })
                .show();
    }

    private void sendBlock(String uid, ClassicScan.TextBlock block) {
        sendNfc(uid, block.text, "NFC " + block.label() + "（" + block.text.length() + " 字符）");
    }

    private void sendNfc(String uid, String text, String description) {
        String error = keyboard.sendText(text, description, appendEnter.isChecked());
        if (error != null) {
            showError(description + "：" + error);
            return;
        }
        lastUid = uid;
        lastUidAt = SystemClock.elapsedRealtime();
        lastEvent.setText(description + "，正在输入电脑");
        playFeedback(false);
    }

    private void sendManual() {
        String text = manualInput.getText().toString();
        String error = keyboard.sendText(text, "手动输入（" + text.length() + " 字符）",
                appendEnter.isChecked());
        if (error != null) {
            manualInput.setError(error);
            showError(error);
            return;
        }
        manualInput.setError(null);
        manualInput.setText("");
        lastManual = text;
        lastEvent.setText("手动文本已排队，正在输入电脑");
        showPhoneKeyboard();
    }

    private void showPhoneKeyboard() {
        if (!foreground) return;
        manualInput.requestFocus();
        InputMethodManager inputMethod = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (inputMethod != null) inputMethod.showSoftInput(manualInput, InputMethodManager.SHOW_IMPLICIT);
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBluetoothPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        if (permissionRequested) {
            bluetoothStatus.setText("蓝牙：请授予附近设备权限");
            return;
        }
        permissionRequested = true;
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, BLUETOOTH_PERMISSION_REQUEST);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == ADVERTISE_PERMISSION_REQUEST) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startPairing();
            } else {
                showError("配对需要附近设备权限，请在系统设置中授权");
            }
            return;
        }
        if (requestCode != BLUETOOTH_PERMISSION_REQUEST) return;
        permissionRequested = false;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (foreground) keyboard.start();
        } else {
            bluetoothStatus.setText("蓝牙：缺少附近设备权限，可在系统设置中授权");
        }
    }

    private void showDeviceChooser() {
        if (!hasBluetoothPermission()) {
            requestBluetoothPermission();
            return;
        }
        List<BluetoothDevice> devices = keyboard.bondedDevices();
        if (devices.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("还没有已配对设备")
                    .setMessage("请点“配对电脑”让手机暂时可被发现，再从电脑端发起配对。")
                    .setPositiveButton("配对电脑", (dialog, which) -> startPairing())
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            BluetoothDevice device = devices.get(i);
            String name = device.getName();
            labels[i] = (name == null ? "未命名设备" : name) + "（" + device.getAddress() + "）";
        }
        new AlertDialog.Builder(this)
                .setTitle("选择已配对的电脑")
                .setItems(labels, (dialog, which) -> keyboard.selectDevice(devices.get(which)))
                .setPositiveButton("配对新设备", (dialog, which) -> startPairing())
                .setNegativeButton("取消", null)
                .show();
    }

    private void startPairing() {
        if (!hasBluetoothPermission()) {
            requestBluetoothPermission();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_ADVERTISE},
                    ADVERTISE_PERMISSION_REQUEST);
            return;
        }
        if (!keyboard.isRegistered()) {
            keyboard.start();
            showError("请等待蓝牙键盘服务注册完成，再点“配对电脑”");
            return;
        }
        Intent intent = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
        intent.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
        try {
            startActivityForResult(intent, DISCOVERABLE_REQUEST);
        } catch (RuntimeException error) {
            showError("无法启用蓝牙可发现模式");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != DISCOVERABLE_REQUEST) return;
        if (resultCode == RESULT_CANCELED) {
            showError("蓝牙配对已取消");
        } else {
            lastEvent.setText("手机已暂时可被发现。请从电脑端发起配对，然后点“选择电脑”");
        }
    }

    private void showError(String message) {
        lastEvent.setText(message);
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        playFeedback(true);
    }

    private void playFeedback(boolean error) {
        tone.startTone(error ? ToneGenerator.TONE_PROP_NACK : ToneGenerator.TONE_PROP_BEEP, 100);
        if (vibrator != null && vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createOneShot(error ? 120 : 40,
                    VibrationEffect.DEFAULT_AMPLITUDE));
        }
    }

    @Override
    public void onStatus(String status) {
        bluetoothStatus.setText(status);
    }

    @Override
    public void onTextSent(String description) {
        lastEvent.setText(description + "：按键已发出，请检查电脑输入框");
    }

    @Override
    public void onSendError(String message) {
        showError(message);
    }
}
