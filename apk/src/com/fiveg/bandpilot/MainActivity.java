package com.fiveg.bandpilot;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.telephony.SubscriptionManager;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

public class MainActivity extends Activity {
    private static final int RUNTIME_PERMISSION_REQUEST = 9001;

    private WebView webView;
    private FrameLayout root;
    ShizukuManager shizuku;
    final SpeedTest speedTest = new SpeedTest();
    private volatile int dataSubId = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DebugLog.init(this);
        DebugLog.step("MainActivity.onCreate start");
        try {
            setupWindow();
            DebugLog.step("window ready");

            shizuku = new ShizukuManager(this);
            shizuku.init();
            DebugLog.step("Shizuku manager initialised");

            root = new FrameLayout(this);
            root.setBackgroundColor(Color.parseColor("#f4f6fb"));
            webView = new WebView(this);
            DebugLog.step("WebView constructed");
            webView.setBackgroundColor(Color.parseColor("#f4f6fb"));
            WebSettings s = webView.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setDatabaseEnabled(true);
            s.setAllowFileAccess(true);
            s.setAllowContentAccess(false);
            s.setAllowFileAccessFromFileURLs(false);
            s.setAllowUniversalAccessFromFileURLs(false);
            s.setMediaPlaybackRequiresUserGesture(true);
            s.setSupportZoom(false);
            s.setBuiltInZoomControls(false);
            s.setDisplayZoomControls(false);
            s.setCacheMode(WebSettings.LOAD_DEFAULT);
            s.setTextZoom(100);
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                    // App only loads its own asset HTML; block all external navigation so the
                    // JavaScript bridge can never be reached from remote content.
                    return true;
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    DebugLog.step("page finished: " + url);
                }

                @Override
                public void onReceivedError(WebView view, android.webkit.WebResourceRequest request,
                                            android.webkit.WebResourceError error) {
                    DebugLog.step("page error: " + error.getDescription() + " " + request.getUrl());
                }
            });
            webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
            webView.addJavascriptInterface(new NativeBridge(this), "Native");
            root.addView(webView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            setContentView(root);

            applyInsets();
            requestRuntimePermissions();
            webView.loadUrl("file:///android_asset/index.html");
            DebugLog.step("loadUrl called");
        } catch (Throwable t) {
            DebugLog.log("MainActivity.onCreate FAILED", t);
            showFatal(t);
        }
    }

    private void showFatal(Throwable t) {
        try {
            android.widget.TextView tv = new android.widget.TextView(this);
            tv.setText("5G Band Pilot start nahi hua:\n\n" + BandProtocol.rootMessage(t)
                    + "\n\nDebug log: Download/5G-Band-Pilot-debug.txt");
            tv.setTextSize(15f);
            tv.setTextColor(Color.parseColor("#b91c1c"));
            tv.setBackgroundColor(Color.parseColor("#f4f6fb"));
            int pad = (int) (24 * getResources().getDisplayMetrics().density);
            tv.setPadding(pad, pad * 3, pad, pad);
            setContentView(tv);
        } catch (Throwable ignored) {}
    }

    private void setupWindow() {
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.parseColor("#f4f6fb"));
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            w.setNavigationBarContrastEnforced(false);
            try {
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.setSystemBarsAppearance(
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            } catch (Throwable ignored) {}
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            }
            w.getDecorView().setSystemUiVisibility(flags);
        }
    }

    private void applyInsets() {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                left = i.left;
                top = i.top;
                right = i.right;
                bottom = i.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(left, top, right, bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    private void requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            requestPermissions(new String[]{
                    Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.ACCESS_FINE_LOCATION
            }, RUNTIME_PERMISSION_REQUEST);
        } catch (Throwable ignored) {}
    }

    /** Matches Android system bars / root background with the WebView theme. */
    void setAppTheme(final String theme) {
        runOnUiThread(() -> {
            try {
                boolean dark = "Dark".equals(theme) || "AMOLED".equals(theme);
                int bg = "AMOLED".equals(theme)
                        ? Color.BLACK
                        : (dark ? Color.parseColor("#0f172a") : Color.parseColor("#f4f6fb"));
                if (root != null) root.setBackgroundColor(bg);
                Window w = getWindow();
                w.setNavigationBarColor(bg);
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowInsetsController c = w.getInsetsController();
                    if (c != null) {
                        int appearance = dark ? 0
                                : (WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                   | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                        c.setSystemBarsAppearance(appearance,
                                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    }
                }
            } catch (Throwable ignored) {}
        });
    }

    /** Writes the exported signal CSV to Download/5G-Band-Pilot-signal-log.csv via MediaStore. */
    static void saveCsv(Context ctx, String csv) {
        final String name = "5G-Band-Pilot-signal-log.csv";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentResolver cr = ctx.getContentResolver();
                android.net.Uri col = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                android.net.Uri uri = null;
                try (android.database.Cursor c = cr.query(col,
                        new String[]{android.provider.MediaStore.MediaColumns._ID},
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME + " = ?",
                        new String[]{name}, null)) {
                    if (c != null && c.moveToNext()) {
                        uri = android.content.ContentUris.withAppendedId(col, c.getLong(0));
                    }
                }
                if (uri == null) {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/csv");
                    v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS);
                    uri = cr.insert(col, v);
                }
                if (uri != null) {
                    java.io.OutputStream os = null;
                    try { os = cr.openOutputStream(uri, "wt"); } catch (Throwable ignored) {}
                    if (os == null) os = cr.openOutputStream(uri);
                    if (os != null) {
                        try {
                            os.write(csv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            os.flush();
                        } finally { os.close(); }
                    }
                    return;
                }
            }
            java.io.File f = new java.io.File(
                    android.os.Environment.getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS), name);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false)) {
                fos.write(csv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    void evalJs(final String script) {
        runOnUiThread(() -> {
            try { if (webView != null) webView.evaluateJavascript(script, null); }
            catch (Throwable ignored) {}
        });
    }

    int getDataSubId() {
        int cached = dataSubId;
        if (cached > 0) return cached;
        try {
            int id = SubscriptionManager.getDefaultDataSubscriptionId();
            if (id > 0) {
                dataSubId = id;
                return id;
            }
        } catch (Throwable ignored) {}
        try {
            int id = SubscriptionManager.getDefaultSubscriptionId();
            if (id > 0) {
                dataSubId = id;
                return id;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != RUNTIME_PERMISSION_REQUEST) return;
        boolean denied = false;
        if (grantResults != null) {
            for (int r : grantResults) if (r != android.content.pm.PackageManager.PERMISSION_GRANTED) { denied = true; break; }
        }
        if (denied) {
            DebugLog.step("Runtime phone/location permission denied");
            if (webView != null) {
                try {
                    webView.evaluateJavascript(
                            "if (window.__bandPilotPermDenied) window.__bandPilotPermDenied();", null);
                } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        dataSubId = -1; // refresh default data SIM if user switched slots
    }

    @Override
    protected void onDestroy() {
        try { speedTest.cancel(); } catch (Throwable ignored) {}
        try { shizuku.destroy(); } catch (Throwable ignored) {}
        if (webView != null) {
            try {
                webView.removeJavascriptInterface("Native");
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        super.onDestroy();
    }
}
