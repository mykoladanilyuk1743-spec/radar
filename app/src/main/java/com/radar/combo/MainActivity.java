package com.radar.combo;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity implements SensorEventListener {
    private static class Target { String id, kind, name; int rssi; double angle; long seen; }
    private final ConcurrentHashMap<String, Target> targets = new ConcurrentHashMap<String, Target>();
    private SharedPreferences prefs;
    private SensorManager sm;
    private float heading = 0f;
    private boolean started = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("radar_aliases", MODE_PRIVATE);
        WebView web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sm != null) {
            Sensor rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (rot != null) sm.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI);
        }
        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{
                "android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT",
                "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"
            }, 101);
        }
        startScanners();
    }

    private void upsert(String kind, String addr, String name, int rssi) {
        if (addr == null || addr.isEmpty()) return;
        String uid = kind + ":" + addr.toLowerCase();
        Target t = targets.get(uid);
        if (t == null) {
            t = new Target(); t.id = uid; t.kind = kind;
            t.angle = Math.abs(uid.hashCode() % 3600) / 10.0; t.rssi = rssi;
        } else { t.rssi = (int) Math.round(t.rssi * 0.6 + rssi * 0.4); }
        if (name != null && !name.trim().isEmpty() && !name.equals("<hidden>")) t.name = name.trim();
        t.seen = System.currentTimeMillis();
        targets.put(uid, t);
    }

    private void startScanners() {
        if (started) return;
        started = true;
        try {
            BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            if (ba != null && ba.isEnabled()) {
                BluetoothLeScanner ble = ba.getBluetoothLeScanner();
                if (ble != null) {
                    ble.startScan(new ScanCallback() {
                        @Override
                        public void onScanResult(int cbType, android.bluetooth.le.ScanResult res) {
                            try { BluetoothDevice d = res.getDevice(); upsert("B", d.getAddress(), d.getName(), res.getRssi()); } catch (Throwable ignored) {}
                        }
                    });
                }
                registerReceiver(new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent i) {
                        if (BluetoothDevice.ACTION_FOUND.equals(i.getAction())) {
                            try {
                                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                                if (d != null) upsert("B", d.getAddress(), d.getName(), i.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) -70));
                            } catch (Throwable ignored) {}
                        }
                    }
                }, new IntentFilter(BluetoothDevice.ACTION_FOUND));
                ba.startDiscovery();
            }
        } catch (Throwable ignored) { started = false; }

        handler.post(new Runnable() {
            @Override
            public void run() {
                try { BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter(); if (ba != null && ba.isEnabled() && !ba.isDiscovering()) ba.startDiscovery(); } catch (Throwable ignored) {}
                try {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                    if (wm != null) {
                        wm.startScan();
                        List<android.net.wifi.ScanResult> list = wm.getScanResults();
                        if (list != null) for (android.net.wifi.ScanResult sr : list) upsert("F", sr.BSSID, sr.SSID, sr.level);
                    }
                } catch (Throwable ignored) {}
                handler.postDelayed(this, 2500);
            }
        });
    }

    @Override public void onRequestPermissionsResult(int r, String[] p, int[] g) { started = false; startScanners(); }
    @Override public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
            float[] rmat = new float[9], orient = new float[3];
            SensorManager.getRotationMatrixFromVector(rmat, e.values);
            SensorManager.getOrientation(rmat, orient);
            float deg = (float) ((Math.toDegrees(orient[0]) + 360.0) % 360.0);
            float diff = ((deg - heading + 540f) % 360f) - 180f;
            heading = (heading + diff * 0.25f) % 360f;
        }
    }
    @Override public void onAccuracyChanged(Sensor s, int a) {}

    public class Bridge {
        @JavascriptInterface
        public String getState() {
            try {
                JSONObject root = new JSONObject(); root.put("heading", heading);
                JSONArray arr = new JSONArray(); long now = System.currentTimeMillis();
                for (Target t : targets.values()) {
                    if (now - t.seen > 25000) continue;
                    JSONObject o = new JSONObject();
                    o.put("id", t.id); o.put("kind", t.kind);
                    String alias = prefs.getString(t.id, null);
                    o.put("name", alias != null ? alias : (t.name != null ? t.name : ""));
                    o.put("rssi", t.rssi); o.put("angle", t.angle);
                    arr.put(o);
                }
                root.put("items", arr); return root.toString();
            } catch (Throwable e) { return "{\"heading\":0,\"items\":[]}"; }
        }
        @JavascriptInterface
        public void setAlias(String id, String name) {
            if (name == null || name.trim().isEmpty()) prefs.edit().remove(id).apply();
            else prefs.edit().putString(id, name.trim()).apply();
        }
    }
}
