package com.zeeho.diag;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * BleBridge — RS485 蓝牙透传模块 / ESP32-CAN 桥 的 BLE 原生桥（对应 iOS 的 RS485BLE.swift）。
 * 默认 GATT：Service 0xFFE0 / 0xFFE1 = Write(NoResponse) 下行 / 0xFFE2 = Notify 上行；
 * 找不到时回退到第一个可写 + 第一个可通知特征。
 */
public class BleBridge {
    private static final String TAG = "ZeehoDiag";
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Activity act;
    private final Bridge bridge;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BluetoothManager bm;
    private final BluetoothAdapter adapter;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar, notifyChar;
    private String currentAddr = "";
    private String connectedAddr = "";
    private String deviceName = "";
    private String scanFilter = null;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCb;
    private boolean scanning = false;
    private int mtu = 23;
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();
    private boolean writing = false;
    private final Map<String, Long> lastSeen = new HashMap<>();
    private String lastNotifyHex = "";
    private long lastNotifyAt = 0;

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                emitState();
                int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (st != BluetoothAdapter.STATE_ON && scanning) {
                    stopScanInternal();
                    bridge.emitEvent("{\"type\":\"scanStopped\"}");
                }
            }
        }
    };

    public BleBridge(Activity a, Bridge b) {
        this.act = a;
        this.bridge = b;
        this.bm = (BluetoothManager) a.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = this.bm != null ? this.bm.getAdapter() : null;
        try {
            IntentFilter f = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(btReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            else a.registerReceiver(btReceiver, f);
        } catch (Exception e) { Log.w(TAG, "registerReceiver", e); }
    }

    public void destroy() {
        try { stopScanInternal(); } catch (Exception e) { }
        try { if (gatt != null) gatt.close(); } catch (Exception e) { }
        try { act.unregisterReceiver(btReceiver); } catch (Exception e) { }
    }

    /** 权限弹窗结束后由 Activity 调用，刷新状态药丸 */
    public void onPermsChanged() { emitState(); }

    // ================= 状态 =================

    private boolean hasPerms() {
        if (Build.VERSION.SDK_INT >= 31) {
            return act.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && act.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return act.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private String stateName() {
        if (adapter == null) return "unsupported";
        if (!hasPerms()) return "unauthorized";
        try {
            if (!adapter.isEnabled()) return "poweredOff";
        } catch (SecurityException e) {
            return "unauthorized";
        }
        return "poweredOn";
    }

    public String stateJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "state");
            o.put("state", stateName());
            return o.toString();
        } catch (Exception e) {
            return "{\"type\":\"state\",\"state\":\"unknown\"}";
        }
    }

    public void emitState() { bridge.emitEvent(stateJson()); }

    private String errJson(String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "error");
            o.put("error", msg);
            return o.toString();
        } catch (Exception e) {
            return "{\"type\":\"error\",\"error\":\"error\"}";
        }
    }

    // ================= 扫描 =================

    public void startScan(String filter) {
        scanFilter = (filter == null || filter.trim().isEmpty()) ? null : filter.trim();
        String st = stateName();
        if (!"poweredOn".equals(st)) {
            bridge.emitEvent(errJson("蓝牙不可用：" + st));
            return;
        }
        try {
            if (scanner == null) scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) { bridge.emitEvent(errJson("蓝牙扫描器不可用")); return; }
            if (scanning && scanCb != null) { try { scanner.stopScan(scanCb); } catch (Exception e) { } scanning = false; }
            lastSeen.clear();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanCb = new ScanCallback() {
                @Override public void onScanResult(int callbackType, ScanResult result) {
                    handleScanResult(result);
                }
                @Override public void onBatchScanResults(List<ScanResult> results) {
                    for (ScanResult r : results) handleScanResult(r);
                }
                @Override public void onScanFailed(int errorCode) {
                    scanning = false;
                    Log.w(TAG, "scan failed code=" + errorCode);
                    bridge.emitEvent(errJson("扫描失败 code=" + errorCode));
                }
            };
            scanner.startScan(null, settings, scanCb);
            scanning = true;
            bridge.emitEvent("{\"type\":\"scanStarted\"}");
        } catch (SecurityException e) {
            bridge.emitEvent(errJson("无蓝牙权限"));
            emitState();
        } catch (Exception e) {
            bridge.emitEvent(errJson("扫描失败：" + e.getMessage()));
        }
    }

    private void handleScanResult(ScanResult r) {
        try {
            BluetoothDevice d = r.getDevice();
            if (d == null) return;
            String addr = d.getAddress();
            String name = null;
            ScanRecord rec = r.getScanRecord();
            if (rec != null) name = rec.getDeviceName();
            if (name == null) {
                try { name = d.getName(); } catch (SecurityException e) { }
            }
            if (scanFilter != null) {
                if (name == null || !name.toLowerCase(Locale.ROOT).contains(scanFilter.toLowerCase(Locale.ROOT))) return;
            }
            long now = System.currentTimeMillis();
            Long t = lastSeen.get(addr);
            if (t != null && now - t < 500) return;
            lastSeen.put(addr, now);
            JSONObject o = new JSONObject();
            o.put("type", "device");
            o.put("id", addr);
            o.put("name", name == null ? "(未命名)" : name);
            o.put("rssi", r.getRssi());
            bridge.emitEvent(o.toString());
        } catch (Exception e) { Log.w(TAG, "scanResult", e); }
    }

    private void stopScanInternal() {
        if (scanning && scanner != null && scanCb != null) {
            try { scanner.stopScan(scanCb); } catch (Exception e) { }
        }
        scanning = false;
    }

    public void stopScan() {
        stopScanInternal();
        bridge.emitEvent("{\"type\":\"scanStopped\"}");
    }

    // ================= 连接 =================

    public void connect(String id) {
        stopScan(); // 与 iOS bleConnect 一致：先停扫并发 scanStopped
        if (id == null || id.trim().isEmpty()) {
            bridge.emitEvent(errJson("找不到设备（请先扫描）"));
            return;
        }
        id = id.trim();
        if (adapter == null || !hasPerms()) { bridge.emitEvent(errJson("找不到设备（请先扫描）")); return; }
        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(id);
        } catch (Exception e) {
            bridge.emitEvent(errJson("找不到设备（请先扫描）"));
            return;
        }
        if (dev == null) { bridge.emitEvent(errJson("找不到设备（请先扫描）")); return; }
        String name = "";
        try { name = dev.getName(); } catch (Exception e) { }
        if (name == null) name = "";
        deviceName = name;
        currentAddr = id;
        connectedAddr = "";
        writeChar = null;
        notifyChar = null;
        mtu = 23;
        writing = false;
        writeQueue.clear();
        try { if (gatt != null) { gatt.close(); gatt = null; } } catch (Exception e) { }
        try {
            JSONObject c = new JSONObject();
            c.put("type", "connecting");
            c.put("id", id);
            c.put("name", name);
            bridge.emitEvent(c.toString());
            gatt = dev.connectGatt(act, false, gattCb, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) bridge.emitEvent(errJson("连接失败"));
        } catch (SecurityException e) {
            bridge.emitEvent(errJson("无蓝牙权限"));
        } catch (Exception e) {
            bridge.emitEvent(errJson("连接失败：" + e.getMessage()));
        }
    }

    public void disconnect() {
        if (gatt != null) {
            try { gatt.disconnect(); } catch (Exception e) { }
        }
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                mtu = 23;
                writeChar = null;
                notifyChar = null;
                connectedAddr = currentAddr;
                String nm = deviceName;
                try { if (g.getDevice() != null && g.getDevice().getName() != null) nm = g.getDevice().getName(); } catch (Exception e) { }
                try {
                    JSONObject o = new JSONObject();
                    o.put("type", "connected");
                    o.put("id", currentAddr);
                    o.put("name", nm == null ? "" : nm);
                    bridge.emitEvent(o.toString());
                } catch (Exception e) { }
                try { g.discoverServices(); } catch (Exception e) { }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                boolean wasConnected = !connectedAddr.isEmpty();
                connectedAddr = "";
                writeChar = null;
                notifyChar = null;
                writing = false;
                writeQueue.clear();
                try {
                    JSONObject o = new JSONObject();
                    o.put("type", wasConnected || newState == BluetoothProfile.STATE_DISCONNECTED ? "disconnected" : "connectFailed");
                    o.put("error", status == BluetoothGatt.GATT_SUCCESS ? "" : ("status=" + status));
                    bridge.emitEvent(o.toString());
                } catch (Exception e) { }
                try { g.close(); } catch (Exception e) { }
                if (gatt == g) gatt = null;
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                bridge.emitEvent(errJson("服务发现失败：status=" + status));
                return;
            }
            try {
                JSONArray list = new JSONArray();
                for (BluetoothGattService s : g.getServices()) {
                    JSONObject so = new JSONObject();
                    so.put("uuid", s.getUuid().toString().toUpperCase(Locale.ROOT));
                    JSONArray chars = new JSONArray();
                    for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                        JSONObject co = new JSONObject();
                        co.put("uuid", c.getUuid().toString().toUpperCase(Locale.ROOT));
                        int p = c.getProperties();
                        co.put("write", (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0);
                        co.put("notify", (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0);
                        chars.put(co);
                    }
                    so.put("chars", chars);
                    list.put(so);
                }
                JSONObject ev = new JSONObject();
                ev.put("type", "services");
                ev.put("list", list);
                bridge.emitEvent(ev.toString());
            } catch (Exception e) { }
            pickCharacteristics(g);
            try { g.requestMtu(247); } catch (Exception e) { }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtuValue, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = mtuValue;
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            handleNotify(ch, ch.getValue());
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            handleNotify(ch, value);
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            try {
                if (descriptor != null && descriptor.getCharacteristic() != null) {
                    JSONObject o = new JSONObject();
                    o.put("type", "notifyState");
                    o.put("uuid", descriptor.getCharacteristic().getUuid().toString().toUpperCase(Locale.ROOT));
                    o.put("on", status == BluetoothGatt.GATT_SUCCESS);
                    bridge.emitEvent(o.toString());
                }
            } catch (Exception e) { }
        }
    };

    private void handleNotify(BluetoothGattCharacteristic ch, byte[] value) {
        if (value == null || value.length == 0) return;
        String hex = bytesToHex(value, value.length);
        long now = System.currentTimeMillis();
        if (hex.equals(lastNotifyHex) && now - lastNotifyAt < 30) return; // 防 2-arg/3-arg 双回调重复
        lastNotifyHex = hex;
        lastNotifyAt = now;
        try {
            JSONObject o = new JSONObject();
            o.put("type", "data");
            o.put("hex", hex);
            o.put("len", value.length);
            bridge.emitEvent(o.toString());
        } catch (Exception e) { }
    }

    /** 特征选择：优先 FFE1(写)/FFE2(通知)，否则回退第一个可用特征 */
    private void pickCharacteristics(BluetoothGatt g) {
        BluetoothGattCharacteristic w = null, n = null;
        for (BluetoothGattService s : g.getServices()) {
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                String u = c.getUuid().toString().toUpperCase(Locale.ROOT);
                int p = c.getProperties();
                boolean wr = (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
                boolean nf = (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0;
                if (u.contains("FFE1") && wr) w = c;
                if (u.contains("FFE2") && nf) n = c;
            }
        }
        if (w == null || n == null) {
            for (BluetoothGattService s : g.getServices()) {
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    int p = c.getProperties();
                    boolean wr = (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
                    boolean nf = (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0;
                    if (w == null && wr) w = c;
                    if (n == null && nf) n = c;
                }
            }
        }
        writeChar = w;
        notifyChar = n;
        if (n != null) {
            try {
                g.setCharacteristicNotification(n, true);
                BluetoothGattDescriptor d = n.getDescriptor(CCCD);
                if (d != null) {
                    byte[] val = (n.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                            ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                    d.setValue(val);
                    g.writeDescriptor(d);
                }
            } catch (Exception e) { Log.w(TAG, "enable notify", e); }
        }
        try {
            JSONObject o = new JSONObject();
            o.put("type", "ready");
            o.put("write", w != null ? w.getUuid().toString().toUpperCase(Locale.ROOT) : "");
            o.put("notify", n != null ? n.getUuid().toString().toUpperCase(Locale.ROOT) : "");
            o.put("ok", w != null && n != null);
            bridge.emitEvent(o.toString());
        } catch (Exception e) { }
    }

    // ================= 发送 =================

    public boolean sendHex(String hex) {
        if (gatt == null || connectedAddr.isEmpty() || adapter == null) {
            bridge.emitEvent(errJson("未连接设备"));
            return false;
        }
        if (writeChar == null) {
            bridge.emitEvent(errJson("未找到可写特征（0xFFE1）"));
            return false;
        }
        String clean = hex == null ? "" : hex.replaceAll("[^0-9a-fA-F]", "").toUpperCase(Locale.ROOT);
        if (clean.length() < 2) return false;
        int n = (clean.length() / 2) * 2;
        byte[] data = new byte[n / 2];
        for (int i = 0; i < n; i += 2) {
            data[i / 2] = (byte) Integer.parseInt(clean.substring(i, i + 2), 16);
        }
        int maxLen = Math.max(20, Math.min(mtu - 3, 180));
        for (int off = 0; off < data.length; off += maxLen) {
            int len = Math.min(maxLen, data.length - off);
            byte[] chunk = new byte[len];
            System.arraycopy(data, off, chunk, 0, len);
            writeQueue.add(chunk);
        }
        processQueue();
        try {
            JSONObject o = new JSONObject();
            o.put("type", "tx");
            o.put("hex", clean.substring(0, n));
            o.put("len", data.length);
            bridge.emitEvent(o.toString());
        } catch (Exception e) { }
        return true;
    }

    private void processQueue() {
        if (writing) return;
        if (gatt == null || writeChar == null) { writeQueue.clear(); return; }
        byte[] chunk = writeQueue.poll();
        if (chunk == null) return;
        writing = true;
        int type = ((writeChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(writeChar, chunk, type);
            } else {
                writeChar.setWriteType(type);
                writeChar.setValue(chunk);
                gatt.writeCharacteristic(writeChar);
            }
        } catch (Exception e) { Log.w(TAG, "write", e); }
        main.postDelayed(() -> { writing = false; processQueue(); }, 30);
    }

    // ================= 官方 VCI（实验） =================

    public String vciProbeJson() {
        try {
            JSONObject r = new JSONObject();
            r.put("probeVersion", 2);
            r.put("platform", "android");
            r.put("note", "Android 平台没有 iOS 的私有 BluetoothManager：官方 VCI 是蓝牙经典 SPP 设备，在系统蓝牙里配对后，用「② 列出已配对设备」查看即可；本 App 的 BLE 透传模块走「蓝牙连接」页。");
            r.put("sppSupported", true);
            boolean en = false, perms = hasPerms();
            int bonded = 0;
            if (adapter != null && perms) {
                try { en = adapter.isEnabled(); } catch (Exception e) { }
                try { bonded = adapter.getBondedDevices() != null ? adapter.getBondedDevices().size() : 0; } catch (Exception e) { }
            }
            r.put("bluetoothEnabled", en);
            r.put("hasPermission", perms);
            r.put("bondedCount", bonded);
            return r.toString(2);
        } catch (Exception e) {
            return "{\"error\":\"probe failed\"}";
        }
    }

    public String vciPairedJson() {
        try {
            JSONObject r = new JSONObject();
            if (adapter == null) { r.put("error", "本机不支持蓝牙"); return r.toString(2); }
            if (!hasPerms()) { r.put("error", "无蓝牙权限（请在系统弹窗中允许「附近的设备」）"); return r.toString(2); }
            JSONArray arr = new JSONArray();
            java.util.Set<BluetoothDevice> set = adapter.getBondedDevices();
            if (set != null) {
                for (BluetoothDevice d : set) {
                    JSONObject o = new JSONObject();
                    String nm = null;
                    try { nm = d.getName(); } catch (Exception e) { }
                    o.put("name", nm == null ? "(未命名)" : nm);
                    o.put("address", d.getAddress());
                    int t = 0;
                    try { t = d.getType(); } catch (Exception e) { }
                    o.put("type", t == BluetoothDevice.DEVICE_TYPE_CLASSIC ? "classic"
                            : (t == BluetoothDevice.DEVICE_TYPE_LE ? "ble"
                            : (t == BluetoothDevice.DEVICE_TYPE_DUAL ? "dual" : "unknown")));
                    arr.put(o);
                }
            }
            r.put("source", "bondedDevices");
            r.put("count", arr.length());
            r.put("devices", arr);
            return r.toString(2);
        } catch (Exception e) {
            return "{\"error\":\"paired failed\"}";
        }
    }

    static String bytesToHex(byte[] data, int len) {
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = 0; i < len; i++) {
            sb.append(String.format(Locale.ROOT, "%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }
}