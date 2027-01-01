package com.fiveg.bandpilot;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/** Owns the Shizuku permission flow and the helper UserService connection. */
final class ShizukuManager {
    static final int PERMISSION_REQUEST_CODE = 7811;
    private static final String PREFS = "bandpilot_native";

    private final MainActivity activity;
    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final SharedPreferences prefs;

    private volatile ShizukuUserService.Proxy proxy;
    private ServiceConnection connection;
    private Shizuku.UserServiceArgs args;
    private CountDownLatch bindLatch;
    private boolean binding;
    private long bindStartedAt;
    private String lastBindError;
    private boolean permissionListenerAdded;
    private int bindSeq;

    ShizukuManager(MainActivity activity) {
        this.activity = activity;
        this.appContext = activity.getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Must be called on the main thread (Activity.onCreate). */
    void init() {
        if (permissionListenerAdded) return;
        permissionListenerAdded = true;
        try {
            Shizuku.addRequestPermissionResultListener((requestCode, grantResult) -> {
                if (requestCode != PERMISSION_REQUEST_CODE) return;
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    requestBind();
                }
            });
        } catch (Throwable ignored) {}
        try {
            Shizuku.addBinderDeadListener(() -> {
                synchronized (lock) {
                    proxy = null;
                    binding = false;
                }
            });
        } catch (Throwable ignored) {}
    }

    void destroy() {
        synchronized (lock) {
            ServiceConnection c = connection;
            Shizuku.UserServiceArgs a = args;
            connection = null;
            args = null;
            proxy = null;
            binding = false;
            if (c != null && a != null) {
                try { Shizuku.unbindUserService(a, c, true); } catch (Throwable ignored) {}
            }
        }
    }

    private boolean shizukuAlive() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }

    private boolean hasPermission() {
        try { return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED; } catch (Throwable t) { return false; }
    }

    private boolean ready() {
        ShizukuUserService.Proxy p = proxy;
        return p != null && p.alive();
    }

    void requestPermission() {
        main.post(() -> {
            try {
                if (!shizukuAlive()) return;
                if (hasPermission()) { requestBind(); return; }
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE);
            } catch (Throwable ignored) {}
        });
    }

    void reconnect() {
        main.post(() -> {
            synchronized (lock) {
                ServiceConnection c = connection;
                Shizuku.UserServiceArgs a = args;
                connection = null;
                args = null;
                proxy = null;
                binding = false;
                if (c != null && a != null) {
                    try { Shizuku.unbindUserService(a, c, true); } catch (Throwable ignored) {}
                }
            }
            if (shizukuAlive() && hasPermission()) requestBind();
        });
    }

    private void requestBind() {
        synchronized (lock) {
            if (binding) {
                if (System.currentTimeMillis() - bindStartedAt < 9000) return;
                binding = false; // stale bind attempt; a late callback from it is ignored
            }
            if (ready()) return;
            binding = true;
            bindStartedAt = System.currentTimeMillis();
            lastBindError = null;
            bindLatch = new CountDownLatch(1);
        }
        main.post(() -> {
            try {
                if (!shizukuAlive()) throw new IllegalStateException("Shizuku service running nahi hai");
                if (!hasPermission()) throw new IllegalStateException("Shizuku permission granted nahi hai");
                String pkg = appContext.getPackageName();
                int version = 1;
                try {
                    version = (int) (appContext.getPackageManager()
                            .getPackageInfo(pkg, 0).lastUpdateTime / 1000L);
                } catch (Throwable ignored) {}
                if (version == 0) version = 1;
                int seq;
                synchronized (lock) { seq = ++bindSeq; }
                Shizuku.UserServiceArgs a = new Shizuku.UserServiceArgs(
                        new ComponentName(pkg, ShizukuUserService.class.getName()))
                        .daemon(false)
                        .processNameSuffix("bands")
                        .tag("bandpilot-" + seq)
                        .version(version);
                UserServiceConn c = new UserServiceConn();
                synchronized (lock) {
                    args = a;
                    connection = c;
                }
                Shizuku.bindUserService(a, c);
            } catch (Throwable t) {
                synchronized (lock) {
                    binding = false;
                    lastBindError = BandProtocol.rootMessage(t);
                    if (bindLatch != null) bindLatch.countDown();
                }
            }
        });
    }

    private final class UserServiceConn implements ServiceConnection {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            synchronized (lock) {
                if (connection != this) return;
                proxy = service == null ? null : new ShizukuUserService.Proxy(service);
                binding = false;
                lastBindError = proxy == null ? "Shizuku helper binder null" : null;
                if (bindLatch != null) bindLatch.countDown();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (lock) {
                if (connection != this) return;
                proxy = null;
                binding = false;
            }
        }
    }

    private boolean ensureService(long timeoutMs) {
        if (ready()) return true;
        requestBind();
        CountDownLatch latch;
        synchronized (lock) {
            latch = bindLatch;
        }
        if (latch != null) {
            try { latch.await(timeoutMs, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
        return ready();
    }

    private int subId() {
        try {
            int id = activity.getDataSubId();
            return id > 0 ? id : -1; // helper resolves the default data subId itself
        } catch (Throwable t) {
            return -1;
        }
    }

    private JSONObject send(JSONObject request, long timeoutMs, boolean cacheOriginal) throws Exception {
        ShizukuUserService.Proxy p = proxy;
        if (p == null || !p.alive()) {
            requestBind();
            p = proxy;
        }
        if (p == null || !p.alive()) {
            throw new IllegalStateException("Shizuku helper connect nahi hua");
        }
        int sid = subId();
        request.put("subId", sid);
        String savedOriginal = prefs.getString("orig_" + sid, "");
        if (savedOriginal != null && !savedOriginal.isEmpty() && !request.has("originalHex")) {
            request.put("originalHex", savedOriginal);
        }
        String raw;
        try {
            raw = p.call(request.toString());
        } catch (Throwable t) {
            synchronized (lock) { proxy = null; binding = false; }
            throw t;
        }
        JSONObject reply = new JSONObject(raw == null ? "{}" : raw);
        if (cacheOriginal && reply.optBoolean("ok", false)) {
            String orig = reply.optString("originalHex", "");
            if (!orig.isEmpty()) prefs.edit().putString("orig_" + sid, orig).apply();
        }
        return reply;
    }

    String getStatus() {
        JSONObject o = new JSONObject();
        try {
            boolean alive = shizukuAlive();
            o.put("shizuku", alive);
            if (!alive) {
                o.put("ok", false);
                o.put("error", "Shizuku service running nahi hai");
                return o.toString();
            }
            boolean perm = hasPermission();
            o.put("permission", perm);
            if (!perm) {
                o.put("ok", false);
                o.put("needPermission", true);
                o.put("error", "Shizuku permission chahiye");
                return o.toString();
            }
            if (!ensureService(800)) {
                o.put("ok", false);
                o.put("starting", true);
                o.put("error", lastBindError != null ? lastBindError : "Shizuku helper connect ho raha hai");
                return o.toString();
            }
            try {
                JSONObject reply = send(new JSONObject().put("cmd", "status"), 1500, false);
                reply.put("shizuku", true);
                reply.put("permission", true);
                reply.put("ok", true);
                return reply.toString();
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("starting", false);
                o.put("error", BandProtocol.rootMessage(t));
                return o.toString();
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", BandProtocol.rootMessage(t));
            } catch (Throwable ignored) {}
            return o.toString();
        }
    }

    String callLock(String command, String payloadJson) {
        try {
            if (!shizukuAlive()) return err("Shizuku service running nahi hai — Shizuku app kholein");
            if (!hasPermission()) return err("Shizuku permission nahi mili — status par tap karke grant karein");
            if (!ensureService(6000)) {
                return err(lastBindError != null ? lastBindError : "Shizuku helper connect nahi hua (timeout)");
            }
            JSONObject request;
            try { request = new JSONObject(payloadJson == null ? "{}" : payloadJson); }
            catch (Throwable t) { return err("Request galat hai"); }
            request.put("cmd", command);
            // Must be longer than BandProtocol's 7s modem-callback latch.
            JSONObject reply = send(request, 10000, "apply".equals(command) || "unlock".equals(command));
            return reply.toString();
        } catch (Throwable t) {
            return err(BandProtocol.rootMessage(t));
        }
    }

    private static String err(String message) {
        try {
            return new JSONObject().put("ok", false).put("error", message == null ? "Unknown error" : message).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"Unknown error\"}";
        }
    }
}
