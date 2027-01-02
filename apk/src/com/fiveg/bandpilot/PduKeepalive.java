package com.fiveg.bandpilot;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;

/**
 * Keeps Jio's NR SA PDU/data bearer alive from the Shizuku shell process.
 *
 * On this Moto/Jio firmware an n78 NR SA data bearer is suspended after ~10-20s of
 * inactivity even though the radio stays registered with strong RSRP/SINR. A tiny
 * ~250-byte HTTP GET every 9s (~2 KB/min) prevents the idle-suspend; if 3 consecutive
 * probes fail, mobile data is toggled once via `svc data disable/enable` to re-establish
 * the PDU session (verified live to restore n78 throughput).
 */
final class PduKeepalive {
    private static final String PING_URL = "https://speed.cloudflare.com/__down?bytes=0";
    private static final long INTERVAL_MS = 9000L;

    private static volatile boolean enabled = true;
    private static volatile boolean nrActive = false;
    private static volatile int fails = 0;
    private static volatile int resets = 0;
    private static volatile long lastProbeAt = 0;
    private static volatile long lastResetAt = 0;
    private static Thread worker;

    private PduKeepalive() {}

    static synchronized void sync(boolean nrLocked) {
        nrActive = nrLocked;
        if (enabled && nrActive && (worker == null || !worker.isAlive())) {
            worker = new Thread(PduKeepalive::loop, "bandpilot-pdu-keepalive");
            worker.setDaemon(true);
            worker.start();
        }
    }

    static void setEnabled(boolean on) {
        enabled = on;
        if (!on) fails = 0;
        else sync(nrActive);
    }

    static synchronized void stop() {
        enabled = false;
        nrActive = false;
        Thread w = worker;
        worker = null;
        if (w != null) {
            try { w.interrupt(); } catch (Throwable ignored) {}
        }
    }

    static JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("enabled", enabled);
            o.put("nrActive", nrActive);
            o.put("fails", fails);
            o.put("resets", resets);
            o.put("lastProbeAt", lastProbeAt);
            o.put("lastResetAt", lastResetAt);
        } catch (Throwable ignored) {}
        return o;
    }

    private static void loop() {
        while (enabled && nrActive && !Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(INTERVAL_MS);
            } catch (InterruptedException e) {
                break;
            }
            if (!enabled || !nrActive) break;
            boolean ok = probe();
            lastProbeAt = System.currentTimeMillis();
            if (ok) {
                fails = 0;
            } else {
                fails++;
                if (fails >= 3) {
                    resetBearer();
                    fails = 0;
                }
            }
        }
    }

    private static boolean probe() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(PING_URL).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setRequestProperty("User-Agent", "5GBandPilot/1.0");
            int code = c.getResponseCode();
            InputStream in = c.getInputStream();
            byte[] buf = new byte[1024];
            while (in.read(buf) >= 0) { /* drain */ }
            in.close();
            return code / 100 == 2;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void resetBearer() {
        try {
            Process p = new ProcessBuilder("sh", "-c",
                    "svc data disable; sleep 1; svc data enable").start();
            p.waitFor();
            resets++;
            lastResetAt = System.currentTimeMillis();
        } catch (Throwable ignored) {}
    }
}
