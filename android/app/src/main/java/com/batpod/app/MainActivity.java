package com.batpod.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shows the same page as the web app (bundled in the APK) and hands its buttons to Core,
 * which does the Bluetooth work natively.
 */
public class MainActivity extends Activity implements Core.Ui {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE = "https://" + HOST + "/web/";
    private static final int BG = 0xFF141516;

    private WebView web;
    private boolean connectAfterPermission;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        web = new WebView(this);
        web.setBackgroundColor(BG);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return asset(req.getUrl());
            }
        });
        web.addJavascriptInterface(new Bridge(), "BatpodNative");
        Core.get(this).setUi(this);
        web.loadUrl(BASE + "index.html");
        askPermissions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Core.get(this).setUiVisible(true);
    }

    @Override
    protected void onPause() {
        Core.get(this).setUiVisible(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        Core.get(this).setUi(null);
        web.destroy();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        moveTaskToBack(true); // keep running; Stop is the way to end the connection
    }

    // ---------- the page's files, served from the APK ----------

    private WebResourceResponse asset(Uri url) {
        if (!HOST.equals(url.getHost()) || url.getPath() == null || !url.getPath().startsWith("/web/")) return null;
        String path = url.getPath().substring(1);
        try {
            InputStream in = getAssets().open(path);
            return new WebResourceResponse(mime(path), "utf-8", in);
        } catch (Exception e) {
            WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8", null);
            r.setStatusCodeAndReasonPhrase(404, "Not found");
            return r;
        }
    }

    private static String mime(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "text/javascript";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".json") || path.endsWith(".webmanifest")) return "application/json";
        return "application/octet-stream";
    }

    // ---------- Core -> page ----------

    @Override
    public void onUpdate(String json) {
        runOnUiThread(() -> web.evaluateJavascript("window.batpodUpdate&&batpodUpdate(" + json + ")", null));
    }

    @Override
    public void onLog(String line) {
        String js = "window.batpodLog&&batpodLog(" + JSONObject.quote(line) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    // ---------- permissions ----------

    private List<String> missingPermissions() {
        List<String> want = new ArrayList<>();
        Collections.addAll(want, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 31) {
            Collections.addAll(want, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS);
        List<String> missing = new ArrayList<>();
        for (String p : want) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        return missing;
    }

    private boolean bluetoothAllowed() {
        if (Build.VERSION.SDK_INT < 31) {
            return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void askPermissions() {
        List<String> missing = missingPermissions();
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        Core core = Core.get(this);
        core.permissionsChanged();
        if (connectAfterPermission) {
            connectAfterPermission = false;
            if (bluetoothAllowed()) core.connect();
            else core.log("Batpod needs the Nearby devices (Bluetooth) permission to talk to the Tripper."
                    + " Allow it in Settings > Apps > Batpod > Permissions.");
        }
    }

    private void openSettingsPage(String kind) {
        Intent i;
        if ("location".equals(kind)) {
            i = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
        } else if ("notifications".equals(kind)) {
            if (Build.VERSION.SDK_INT >= 30) {
                i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS);
                i.putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        new ComponentName(this, NavListener.class).flattenToString());
            } else {
                i = new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS");
            }
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
        }
        try {
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity("notifications".equals(kind)
                        ? new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                        : new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
                Core.get(this).log("Could not open Settings on this phone.");
            }
        }
    }

    // ---------- page -> Core (called on a background thread) ----------

    private final class Bridge {
        @JavascriptInterface
        public void connect() {
            runOnUiThread(() -> {
                if (!bluetoothAllowed()) {
                    connectAfterPermission = true;
                    askPermissions();
                    return;
                }
                Core.get(MainActivity.this).connect();
            });
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> Core.get(MainActivity.this).stop());
        }

        @JavascriptInterface
        public void submitPin(String pin) {
            runOnUiThread(() -> Core.get(MainActivity.this).submitPin(pin));
        }

        @JavascriptInterface
        public void forgetPairing() {
            runOnUiThread(() -> Core.get(MainActivity.this).forgetPairing());
        }

        @JavascriptInterface
        public void setSettings(String json) {
            runOnUiThread(() -> Core.get(MainActivity.this).setSettings(json));
        }

        @JavascriptInterface
        public String snapshot() {
            return Core.get(MainActivity.this).snapshot();
        }

        @JavascriptInterface
        public String logHistory() {
            return Core.get(MainActivity.this).logHistory();
        }

        @JavascriptInterface
        public void setHome() {
            runOnUiThread(() -> Core.get(MainActivity.this).setHome());
        }

        /** kind: "app" (App info: permissions, restricted settings), "location", "notifications". */
        @JavascriptInterface
        public void openSettings(String kind) {
            runOnUiThread(() -> openSettingsPage(kind));
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Batpod log", text));
            });
        }
    }
}
