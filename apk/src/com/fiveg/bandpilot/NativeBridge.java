package com.fiveg.bandpilot;

import android.webkit.JavascriptInterface;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** JavaScript bridge exposed as window.Native inside the WebView. */
final class NativeBridge {
    private final MainActivity activity;
    // Shizuku/modem calls run off the WebView JS thread so band changes never freeze the UI.
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    NativeBridge(MainActivity activity) {
        this.activity = activity;
    }

    private void deliver(String kind, String raw) {
        try {
            String script = "if (window.__bandPilotCb) window.__bandPilotCb("
                    + JSONObject.quote(kind) + ", " + JSONObject.quote(raw == null ? "{}" : raw) + ");";
            activity.evalJs(script);
        } catch (Throwable ignored) {}
    }

    private String callSafe(String cmd, String payload) {
        try { return activity.shizuku.callLock(cmd, payload); }
        catch (Throwable t) { return "{\"ok\":false,\"error\":\"Shizuku helper error\"}"; }
    }

    @JavascriptInterface
    public void applyLockAsync(String payloadJson) {
        exec.execute(() -> deliver("apply", callSafe("apply", payloadJson)));
    }

    @JavascriptInterface
    public void unlockAllAsync() {
        exec.execute(() -> deliver("unlock", callSafe("unlock", "{}")));
    }

    @JavascriptInterface
    public void setModeAsync(String mode) {
        exec.execute(() -> {
            try {
                JSONObject o = new JSONObject();
                o.put("mode", mode == null ? "auto" : mode);
                deliver("mode", callSafe("set_mode", o.toString()));
            } catch (Throwable t) { deliver("mode", "{\"ok\":false}"); }
        });
    }

    @JavascriptInterface
    public void registerNetworkAsync(boolean on) {
        exec.execute(() -> deliver("register", callSafe(on ? "register" : "register_auto", "{}")));
    }

    @JavascriptInterface
    public String getStatus() {
        return activity.shizuku.getStatus();
    }

    @JavascriptInterface
    public void requestShizukuPermission() {
        activity.shizuku.requestPermission();
    }

    @JavascriptInterface
    public void reconnect() {
        activity.shizuku.reconnect();
    }

    @JavascriptInterface
    public String applyLock(String payloadJson) {
        return activity.shizuku.callLock("apply", payloadJson);
    }

    @JavascriptInterface
    public String unlockAll() {
        return activity.shizuku.callLock("unlock", "{}");
    }

    @JavascriptInterface
    public String setMode(String mode) {
        try {
            JSONObject o = new JSONObject();
            o.put("mode", mode == null ? "auto" : mode);
            return activity.shizuku.callLock("set_mode", o.toString());
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"Mode request galat hai\"}";
        }
    }

    @JavascriptInterface
    public String registerNetwork(boolean pinJio) {
        return activity.shizuku.callLock(pinJio ? "register" : "register_auto", "{}");
    }

    @JavascriptInterface
    public String getSignal() {
        return SignalReader.read(activity);
    }

    @JavascriptInterface
    public void speedStart(int durationSec, String type) {
        activity.speedTest.start(durationSec, type);
    }

    @JavascriptInterface
    public String speedPoll() {
        return activity.speedTest.poll();
    }

    @JavascriptInterface
    public void speedCancel() {
        activity.speedTest.cancel();
    }

    @JavascriptInterface
    public void setTheme(String theme) {
        activity.setAppTheme(theme);
    }

    @JavascriptInterface
    public void saveSignalLog(String csv) {
        MainActivity.saveCsv(activity, csv == null ? "" : csv);
    }

    @JavascriptInterface
    public String setKeepalive(boolean on) {
        try {
            JSONObject o = new JSONObject();
            o.put("on", on);
            return activity.shizuku.callLock("keepalive", o.toString());
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }
}
