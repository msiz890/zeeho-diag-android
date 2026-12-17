package com.zeeho.diag;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * WifiBridge — 车辆 WiFi（DoIP over TCP）原生传输桥（对应 iOS 的 WIFIBridge.swift）。
 * 命令：wifiConnect（"host:port"）/ wifiSend（hex）/ wifiClose / wifiSelfCheck / wifiPortScan
 * 事件：window.onWifiEvent({type:'connected'|'recv'|'closed'|'error', data:'HEX或说明'})
 */
public class WifiBridge {
    private final Context ctx;
    private final Bridge bridge;

    private Socket socket;
    private OutputStream out;
    private volatile boolean connected = false;
    private volatile boolean manualClose = false;

    public WifiBridge(Context c, Bridge b) {
        this.ctx = c.getApplicationContext();
        this.bridge = b;
    }

    // ================= 连接 =================

    public void connect(String hostPort) {
        closeInternal(true);
        String host = "192.168.49.1";
        int port = 13400;
        if (hostPort != null && !hostPort.trim().isEmpty()) {
            String[] p = hostPort.trim().split(":");
            if (p.length > 0 && !p[0].isEmpty()) host = p[0];
            if (p.length > 1) {
                try { port = Integer.parseInt(p[1].trim()); } catch (Exception e) { }
            }
        }
        if (port <= 0 || port > 65535) { emitError("端口无效"); return; }
        final String fh = host;
        final int fp = port;
        manualClose = false;
        new Thread(() -> {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(fh, fp), 5000);
                synchronized (WifiBridge.this) {
                    if (manualClose) { try { s.close(); } catch (Exception e) { } return; }
                    socket = s;
                    out = s.getOutputStream();
                    connected = true;
                }
                emitEvent("connected", fh + ":" + fp);
                InputStream in = s.getInputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    emitEvent("recv", BleBridge.bytesToHex(buf, n));
                }
                if (!manualClose) emitEvent("closed", "");
            } catch (Exception e) {
                if (!manualClose) {
                    if (connected) emitEvent("closed", humanError(e));
                    else emitError(humanError(e));
                }
            } finally {
                cleanup(s);
            }
        }, "zeeho-wifi").start();
    }

    private void cleanup(Socket s) {
        synchronized (this) {
            connected = false;
            if (s != null && socket == s) { socket = null; out = null; }
            if (s != null) { try { s.close(); } catch (Exception e) { } }
        }
    }

    private void closeInternal(boolean emit) {
        Socket s;
        boolean wasConnected;
        synchronized (this) {
            wasConnected = connected;
            connected = false;
            s = socket;
            socket = null;
            out = null;
        }
        if (s != null) { try { s.close(); } catch (Exception e) { } }
        if (emit && wasConnected) emitEvent("closed", "");
    }

    public void close() {
        manualClose = true;
        closeInternal(true);
    }

    // ================= 发送 =================

    public boolean send(String hex) {
        if (hex == null) return false;
        String clean = hex.replace(" ", "").replace("\n", "").replace("\r", "");
        List<Byte> bytes = new ArrayList<>();
        int i = 0;
        while (i + 1 < clean.length()) {
            String pair = clean.substring(i, i + 2);
            i += 2;
            try { bytes.add((byte) Integer.parseInt(pair, 16)); } catch (Exception e) { }
        }
        if (bytes.isEmpty()) return false;
        byte[] arr = new byte[bytes.size()];
        for (int k = 0; k < arr.length; k++) arr[k] = bytes.get(k);
        synchronized (this) {
            if (out == null) return false;
            try {
                out.write(arr);
                out.flush();
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    // ================= 自检 / 端口扫描 =================

    public void selfCheck(String portStr) {
        int port = 13400;
        try {
            if (portStr != null && !portStr.trim().isEmpty()) port = Integer.parseInt(portStr.trim());
        } catch (Exception e) { }
        final int fp = port;
        new Thread(() -> {
            String ip = localWifiIp();
            List<String> hosts = new ArrayList<>();
            if (ip != null && ip.contains(".")) {
                if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                    String[] p = ip.split("\\.");
                    if (p.length == 4) hosts.add(p[0] + "." + p[1] + "." + p[2] + ".1");
                }
            }
            for (String c : new String[]{"192.168.49.1", "192.168.0.1", "192.168.1.1", "192.168.4.1", "10.0.0.1"}) {
                if (!hosts.contains(c)) hosts.add(c);
            }
            int n = hosts.size();
            String[] status = new String[n];
            ExecutorService ex = Executors.newFixedThreadPool(n);
            List<Future<?>> fs = new ArrayList<>();
            for (int k = 0; k < n; k++) {
                final int idx = k;
                final String h = hosts.get(k);
                fs.add(ex.submit(() -> { status[idx] = probeOne(h, fp, 1200); }));
            }
            for (Future<?> f : fs) { try { f.get(); } catch (Exception e) { } }
            ex.shutdown();
            try {
                JSONObject r = new JSONObject();
                r.put("localIP", ip == null ? "" : ip);
                r.put("port", fp);
                JSONArray arr = new JSONArray();
                String found = null;
                for (int k = 0; k < n; k++) {
                    JSONObject o = new JSONObject();
                    o.put("host", hosts.get(k));
                    o.put("status", status[k] == null ? "timeout" : status[k]);
                    arr.put(o);
                    if (found == null && "open".equals(status[k])) found = hosts.get(k);
                }
                r.put("results", arr);
                if (found != null) r.put("found", found);
                bridge.emitWifiSelfCheck(r);
            } catch (Exception e) { }
        }, "zeeho-selfcheck").start();
    }

    public void portScan(String hostStr) {
        final String host = (hostStr == null || hostStr.trim().isEmpty()) ? "192.168.49.1" : hostStr.trim();
        final int[] ports = {22, 23, 80, 443, 3000, 5000, 7000, 8000, 8080, 8443, 8888, 9000, 10950, 13400};
        new Thread(() -> {
            int n = ports.length;
            String[] status = new String[n];
            ExecutorService ex = Executors.newFixedThreadPool(n);
            List<Future<?>> fs = new ArrayList<>();
            for (int k = 0; k < n; k++) {
                final int idx = k;
                fs.add(ex.submit(() -> { status[idx] = probeOne(host, ports[idx], 1200); }));
            }
            for (Future<?> f : fs) { try { f.get(); } catch (Exception e) { } }
            ex.shutdown();
            try {
                JSONObject r = new JSONObject();
                r.put("host", host);
                JSONArray arr = new JSONArray();
                JSONArray open = new JSONArray();
                for (int k = 0; k < n; k++) {
                    JSONObject o = new JSONObject();
                    o.put("port", String.valueOf(ports[k]));
                    o.put("status", status[k] == null ? "timeout" : status[k]);
                    arr.put(o);
                    if ("open".equals(status[k])) open.put(String.valueOf(ports[k]));
                }
                r.put("results", arr);
                r.put("open", open);
                bridge.emitWifiPortScan(r);
            } catch (Exception e) { }
        }, "zeeho-portscan").start();
    }

    private static String probeOne(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return "open";
        } catch (SocketTimeoutException e) {
            return "timeout";
        } catch (Exception e) {
            return "fail";
        } finally {
            try { s.close(); } catch (Exception e) { }
        }
    }

    // ================= 工具 =================

    private String localWifiIp() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "";
            for (Network net : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    LinkProperties lp = cm.getLinkProperties(net);
                    if (lp != null) {
                        for (LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress a = la.getAddress();
                            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                                return a.getHostAddress();
                            }
                        }
                    }
                }
            }
        } catch (Exception e) { }
        return "";
    }

    private static String humanError(Exception e) {
        if (e instanceof ConnectException) return "端口未开放/连接被拒绝：车辆诊断网关应为 192.168.49.1，或先点「网络自检」确认网关";
        if (e instanceof SocketTimeoutException) return "连接超时：手机可能不在车辆热点网段（先点「网络自检」看本机 IP）";
        if (e instanceof NoRouteToHostException) return "网络不可达：检查是否连着车辆热点";
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m != null ? ("：" + m) : "");
    }

    private void emitEvent(String type, String data) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            o.put("data", data == null ? "" : data);
            bridge.emitWifiEvent(o);
        } catch (Exception e) { }
    }

    private void emitError(String msg) { emitEvent("error", msg); }
}