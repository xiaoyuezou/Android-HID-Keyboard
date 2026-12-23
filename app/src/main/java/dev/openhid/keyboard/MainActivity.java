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
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.InputFilter;
import android.text.InputType;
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
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class MainActivity extends Activity implements HidKeyboard.Listener {
    private static final int BLUETOOTH_PERMISSION_REQUEST = 100;
    private static final int ADVERTISE_PERMISSION_REQUEST = 101;
    private static final int DISCOVERABLE_REQUEST = 102;
    private static final int IMPORT_MAPPINGS_REQUEST = 103;
    private static final int EXPORT_MAPPINGS_REQUEST = 104;
    private static final long NFC_DEBOUNCE_MS = 1500;

    private EditText manualInput;
    private TextView bluetoothStatus;
    private TextView nfcStatus;
    private TextView lastEvent;
    private CheckBox reverseUid;
    private Button mappingSettings;
    private NfcAdapter nfcAdapter;
    private HidKeyboard keyboard;
    private TagMappingStore tagMappings;
    private ToneGenerator tone;
    private Vibrator vibrator;
    private boolean foreground;
    private boolean permissionRequested;
    private String lastUid;
    private String lastScannedUid;
    private long lastUidAt;
    private String lastManual;
    private boolean mappingEnabled;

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
        reverseUid = findViewById(R.id.reverseUid);
        mappingSettings = findViewById(R.id.mappingSettings);
        Button chooseDevice = findViewById(R.id.chooseDevice);
        Button pairDevice = findViewById(R.id.pairDevice);
        Button reconnect = findViewById(R.id.reconnect);
        Button sendText = findViewById(R.id.sendText);
        Button restoreText = findViewById(R.id.restoreText);

        reverseUid.setChecked(getPreferences(MODE_PRIVATE).getBoolean("reverse_uid", false));
        reverseUid.setOnCheckedChangeListener((button, checked) ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("reverse_uid", checked).apply());
        mappingEnabled = getPreferences(MODE_PRIVATE).getBoolean("mapping_enabled", false);
        tagMappings = new TagMappingStore(this);
        updateMappingButton();
        mappingSettings.setOnClickListener(view -> showMappingSettings());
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
        if (nfcAdapter != null) nfcAdapter.disableReaderMode(this);
        super.onPause();
    }

    @Override
    protected void onStop() {
        keyboard.stop();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        keyboard.stop();
        tone.release();
        super.onDestroy();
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
        nfcAdapter.enableReaderMode(this, this::onTagDiscovered, flags, null);
        nfcStatus.setText("NFC：等待标签");
    }

    private void onTagDiscovered(Tag tag) {
        byte[] id = tag.getId();
        runOnUiThread(() -> {
            if (!foreground) return;
            String rawUid;
            try {
                rawUid = UidFormatter.format(id, false);
            } catch (IllegalArgumentException error) {
                showError(error.getMessage());
                return;
            }
            lastScannedUid = rawUid;
            long now = SystemClock.elapsedRealtime();
            String scanKey = (mappingEnabled ? "mapped:" : "uid:") + rawUid;
            if (scanKey.equals(lastUid) && now - lastUidAt < NFC_DEBOUNCE_MS) return;
            lastUid = scanKey;
            lastUidAt = now;
            nfcStatus.setText("NFC：已读取 " + rawUid);

            String output;
            if (mappingEnabled) {
                try {
                    output = tagMappings.get(rawUid);
                } catch (RuntimeException error) {
                    showError("映射数据库读取失败");
                    return;
                }
                if (output == null) {
                    lastEvent.setText("标签 " + rawUid + " 未绑定；点“NFC 映射”录入输出值");
                    Toast.makeText(this, "未绑定标签：" + rawUid, Toast.LENGTH_LONG).show();
                    playFeedback(true);
                    return;
                }
            } else {
                output = UidFormatter.format(id, reverseUid.isChecked());
            }
            String error = keyboard.sendText(output,
                    mappingEnabled ? "NFC 映射值 " + output : "NFC UID " + output);
            if (error != null) {
                showError("NFC " + rawUid + "：" + error);
                return;
            }
            lastEvent.setText("NFC 已读取 " + rawUid + "，正在输入 " + output);
            playFeedback(false);
        });
    }

    private void sendManual() {
        String text = manualInput.getText().toString();
        String error = keyboard.sendText(text, "手动输入（" + text.length() + " 字符）");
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

    private void updateMappingButton() {
        mappingSettings.setText(mappingEnabled ? "NFC 映射：开" : "NFC 映射：关");
        reverseUid.setEnabled(!mappingEnabled);
    }

    private void showMappingSettings() {
        int count;
        try {
            count = tagMappings.count();
        } catch (RuntimeException error) {
            showError("映射数据库读取失败");
            return;
        }
        String[] actions = {
                mappingEnabled ? "关闭映射模式，发送原始 UID"
                        : "开启映射模式（未绑定标签不发送）",
                lastScannedUid == null ? "绑定标签（请先扫描）"
                        : "绑定或修改 " + lastScannedUid,
                "导出映射备份",
                "导入映射备份"
        };
        new AlertDialog.Builder(this)
                .setTitle("NFC 输出映射 · 已绑定 " + count + " 个")
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) {
                        mappingEnabled = !mappingEnabled;
                        getPreferences(MODE_PRIVATE).edit()
                                .putBoolean("mapping_enabled", mappingEnabled).apply();
                        lastUid = null;
                        updateMappingButton();
                        lastEvent.setText(mappingEnabled
                                ? "映射模式已开启：请扫描标签并绑定输出值"
                                : "映射模式已关闭：扫描时发送原始 UID");
                    } else if (which == 1) {
                        bindLastTag();
                    } else if (which == 2) {
                        chooseExportFile();
                    } else if (which == 3) {
                        chooseImportFile();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void bindLastTag() {
        if (lastScannedUid == null) {
            showError("请先用 NFC 扫描标签");
            return;
        }
        final String uidToBind = lastScannedUid;
        String previous;
        try {
            previous = tagMappings.get(uidToBind);
        } catch (RuntimeException error) {
            showError("映射数据库读取失败");
            return;
        }
        EditText valueInput = new EditText(this);
        valueInput.setSingleLine(true);
        valueInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        valueInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        valueInput.setHint("标签对应的输出值，例如 00000123");
        if (previous != null) {
            valueInput.setText(previous);
            valueInput.selectAll();
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("绑定标签输出值")
                .setMessage("UID：" + uidToBind + "\n保存后再次扫描标签即可发送。")
                .setView(valueInput)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null);
        if (previous != null) builder.setNeutralButton("删除绑定", null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String value = valueInput.getText().toString();
                try {
                    TagMappingTsv.validateValue(value);
                    tagMappings.put(uidToBind, value);
                } catch (IllegalArgumentException error) {
                    valueInput.setError(error.getMessage());
                    return;
                } catch (RuntimeException error) {
                    showError("保存绑定失败");
                    return;
                }
                lastUid = null;
                lastEvent.setText("已绑定 " + uidToBind + " → " + value
                        + "；再次扫描即可发送");
                Toast.makeText(this, "标签绑定已保存", Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            });
            if (previous != null) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                    try {
                        tagMappings.remove(uidToBind);
                    } catch (RuntimeException error) {
                        showError("删除绑定失败");
                        return;
                    }
                    lastEvent.setText("已删除 " + uidToBind + " 的绑定");
                    dialog.dismiss();
                });
            }
        });
        dialog.show();
    }

    private void chooseExportFile() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, "android-hid-mappings.tsv");
        startActivityForResult(intent, EXPORT_MAPPINGS_REQUEST);
    }

    private void chooseImportFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, IMPORT_MAPPINGS_REQUEST);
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
        if (requestCode == EXPORT_MAPPINGS_REQUEST || requestCode == IMPORT_MAPPINGS_REQUEST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                if (requestCode == EXPORT_MAPPINGS_REQUEST) exportMappings(data.getData());
                else importMappings(data.getData());
            }
            return;
        }
        if (requestCode != DISCOVERABLE_REQUEST) return;
        if (resultCode == RESULT_CANCELED) {
            showError("蓝牙配对已取消");
        } else {
            lastEvent.setText("手机已暂时可被发现。请从电脑端发起配对，然后点“选择电脑”");
        }
    }

    private void exportMappings(Uri uri) {
        new Thread(() -> {
            try (OutputStream stream = getContentResolver().openOutputStream(uri)) {
                if (stream == null) throw new IOException("无法打开保存位置");
                List<TagMappingTsv.Entry> entries = tagMappings.all();
                try (OutputStreamWriter writer = new OutputStreamWriter(stream,
                        StandardCharsets.UTF_8)) {
                    TagMappingTsv.write(writer, entries);
                }
                showFileResult("已导出 " + entries.size() + " 条映射", false);
            } catch (Exception error) {
                showFileResult("导出映射失败：" + error.getMessage(), true);
            }
        }, "mapping-export").start();
    }

    private void importMappings(Uri uri) {
        new Thread(() -> {
            try (InputStream stream = getContentResolver().openInputStream(uri)) {
                if (stream == null) throw new IOException("无法打开映射文件");
                List<TagMappingTsv.Entry> entries = TagMappingTsv.read(
                        new InputStreamReader(stream, StandardCharsets.UTF_8));
                int count = tagMappings.importEntries(entries);
                showFileResult("已导入 " + count + " 条映射；相同 UID 的旧值已更新", false);
            } catch (Exception error) {
                showFileResult("导入映射失败：" + error.getMessage(), true);
            }
        }, "mapping-import").start();
    }

    private void showFileResult(String message, boolean error) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            if (error) showError(message);
            else {
                lastEvent.setText(message);
                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            }
        });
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
