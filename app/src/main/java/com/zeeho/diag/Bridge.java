package com.zeeho.diag;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

/**
 * Bridge — 网页侧 window.r485(cmd, data, cb) 的安卓端实现。
 * 网页层由 diag.html 自带逻辑构造 {command, data, id} 并 postMessage 到 AndroidBridge。
 * 事件回传：window.__r485Event(json字符串)；命令回调：window.__r485Cb(id, 值)。
 * 注意 diag.html 的约定：
 *  - BLE 事件/ state 回调：JSON.parse(json) 需要字符串 → 用 replyString（加引号传 JS 字符串）
 *  - send 回调：res.ok → 需对象 → 用 replyRaw 传 {"ok":true} 字面量
 *  - vciProbe/vciPaired：vciShow 支持字符串，传字符串即可
 */
public class Bridge {
    private static final String TAG = "ZeehoDiag";
    private final WebView webView;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BleBridge ble;
    private final WifiBridge wifi;

    public Bridge(MainActivity act, WebView wv) {
        this.webView = wv;
        this.ble = new BleBridge(act, this);
        this.wifi = new WifiBridge(act, this);
    }

    public BleBridge ble() { return ble; }

    public void evalJs(String js) {
        main.post(() -> {
            try { webView.evaluateJavascript(js, null); } catch (Exception e) { }
        });
    }

    /** BLE 事件（JSON 字符串）→ window.__r485Event(...) */
    public void emitEvent(String json) {
        evalJs("window.__r485Event&&window.__r485Event(" + JSONObject.quote(json) + ");");
    }

    /** 回命令结果：JSON 文本字符串 */
    public void replyString(String id, String json) {
        if (id == null || id.isEmpty()) return;
        String arg = (json == null) ? "null" : JSONObject.quote(json);
        evalJs("window.__r485Cb&&window.__r485Cb(" + JSONObject.quote(id) + "," + arg + ");");
    }

    /** 回命令结果：JSON 字面量（对象/数组） */
    public void replyRaw(String id, String jsonLiteral) {
        if (id == null || id.isEmpty()) return;
        evalJs("window.__r485Cb&&window.__r485Cb(" + JSONObject.quote(id) + "," + jsonLiteral + ");");
    }

    public void emitWifiEvent(JSONObject obj) {
        evalJs("window.onWifiEvent&&window.onWifiEvent(" + obj.toString() + ");");
    }

    public void emitWifiSelfCheck(JSONObject obj) {
        evalJs("window.onWiFiSelfCheck&&window.onWiFiSelfCheck(" + obj.toString() + ");");
    }

    public void emitWifiPortScan(JSONObject obj) {
        evalJs("window.onWifiPortScan&&window.onWifiPortScan(" + obj.toString() + ");");
    }

    @JavascriptInterface
    public void postMessage(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String cmd = o.optString("command", "");
            String data = o.optString("data", "");
            String id = o.optString("id", "");
            Log.i(TAG, "cmd=" + cmd + (data.isEmpty() ? "" : (" data=" + (data.length() > 60 ? data.substring(0, 60) + "…" : data))));
            switch (cmd) {
                case "state":
                    replyString(id, ble.stateJson());
                    break;
                case "scan":
                    ble.startScan(data);
                    replyString(id, null);
                    break;
                case "stopScan":
                    ble.stopScan();
                    replyString(id, null);
                    break;
                case "connect":
                    ble.connect(data);
                    replyString(id, null);
                    break;
                case "disconnect":
                    ble.disconnect();
                    replyString(id, null);
                    break;
                case "send":
                    replyRaw(id, ble.sendHex(data) ? "{\"ok\":true}" : "{\"ok\":false}");
                    break;
                case "vciProbe":
                    replyString(id, ble.vciProbeJson());
                    break;
                case "vciPaired":
                    replyString(id, ble.vciPairedJson());
                    break;
                case "wifiConnect":
                    wifi.connect(data);
                    replyString(id, null);
                    break;
                case "wifiSend":
                    replyRaw(id, wifi.send(data) ? "{\"ok\":true}" : "{\"ok\":false}");
                    break;
                case "wifiClose":
                    wifi.close();
                    replyString(id, null);
                    break;
                case "wifiSelfCheck":
                    wifi.selfCheck(data);
                    replyString(id, null);
                    break;
                case "wifiPortScan":
                    wifi.portScan(data);
                    replyString(id, null);
                    break;
                default:
                    replyString(id, null);
                    break;
            }
        } catch (Exception e) {
            Log.w(TAG, "postMessage error", e);
        }
    }
}