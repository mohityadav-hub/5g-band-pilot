package com.fiveg.bandpilot;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;

/** Real speed test with ping + download + optional upload (Cloudflare with automatic mirrors). */
final class SpeedTest {
    // bytes=0 gives a ~0-byte response so ping is not inflated by payload transfer.
    private static final String PING_URL = "https://speed.cloudflare.com/__down?bytes=0";
    // Jio IPv6 returns HTTP 403 for Cloudflare's 100 MB URL; 50 MB + mirrors work reliably.
    private static final String[] DOWN_URLS = {
        "https://speed.cloudflare.com/__down?bytes=50000000",
        "https://proof.ovh.net/files/100Mb.dat",
        "https://speed.cloudflare.com/__down?bytes=10000000"
    };
    private static final String UP_URL = "https://speed.cloudflare.com/__up";
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 15000;

    private volatile int gen = 0;
    private volatile boolean cancelled = false;
    private volatile String state = "idle";
    private volatile String phase = "idle";
    private volatile double live = -1;
    private volatile double down = -1;
    private volatile double up = -1;
    private volatile double ping = -1;
    private volatile double jitter = -1;
    private volatile double progress = 0;
    private volatile String error = null;
    private volatile String server = "";
    private volatile HttpURLConnection activeConn;
    private Thread worker;

    synchronized void start(int durationSec, String type) {
        cancel();
        final int g = ++gen;
        cancelled = false;
        state = "running";
        phase = "ping";
        live = -1; down = -1; up = -1; ping = -1; jitter = -1; progress = 0;
        error = null; server = "";
        final int duration = Math.max(3, Math.min(30, durationSec));
        final boolean withUpload = !"down".equals(type);
        worker = new Thread(() -> run(g, duration, withUpload), "bandpilot-speedtest");
        worker.setDaemon(true);
        worker.start();
    }

    synchronized void cancel() {
        gen++;
        cancelled = true;
        HttpURLConnection c = activeConn;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
        activeConn = null;
        state = "idle";
        phase = "idle";
    }

    private boolean alive(int g) {
        return !cancelled && gen == g;
    }

    private void run(int g, int durationSec, boolean withUpload) {
        HttpURLConnection conn = null;
        try {
            // 1) ping: one warm-up request (TLS handshake) ignored, then three small requests
            if (!alive(g)) return;
            conn = open(PING_URL, "GET");
            activeConn = conn;
            conn.getResponseCode();
            InputStream warm = conn.getInputStream();
            drainFully(warm);
            warm.close();
            conn.disconnect();

            double[] samples = new double[3];
            for (int i = 0; i < 3; i++) {
                if (!alive(g)) return;
                long t0 = System.nanoTime();
                conn = open(PING_URL, "GET");
                activeConn = conn;
                conn.getResponseCode();
                InputStream in = conn.getInputStream();
                drainFully(in);
                in.close();
                conn.disconnect();
                samples[i] = (System.nanoTime() - t0) / 1_000_000.0;
                Thread.sleep(60);
            }
            double sum = 0, jsum = 0;
            for (int i = 0; i < 3; i++) sum += samples[i];
            jsum = Math.abs(samples[1] - samples[0]) + Math.abs(samples[2] - samples[1]);
            if (!alive(g)) return;
            ping = sum / 3.0;
            jitter = jsum / 2.0;
            progress = 0.06;

            // 2) download — try mirrors until one returns 2xx
            phase = "down";
            live = 0;
            long downNanos = (long) (Math.max(3.0, durationSec * 0.6) * 1_000_000_000L);
            conn = null;
            String mirrorError = null;
            for (String url : DOWN_URLS) {
                if (!alive(g)) return;
                try {
                    conn = open(url, "GET");
                    activeConn = conn;
                    int code = conn.getResponseCode();
                    if (code / 100 != 2) {
                        mirrorError = "Download HTTP " + code;
                        conn.disconnect();
                        conn = null;
                        continue;
                    }
                    server = url.contains("ovh.net") ? "ovh" : "cloudflare";
                    mirrorError = null;
                    break;
                } catch (Throwable e) {
                    mirrorError = BandProtocol.rootMessage(e);
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Throwable ignored) {}
                    }
                    conn = null;
                }
            }
            if (conn == null) {
                throw new IllegalStateException("Download server fail: " + (mirrorError == null ? "network" : mirrorError));
            }

            InputStream in = conn.getInputStream();
            byte[] buf = new byte[64 * 1024];
            long start = System.nanoTime();
            long winStart = start, winBytes = 0, total = 0;
            long lastUi = 0;
            boolean streamErr = false;
            while (true) {
                if (!alive(g)) return;
                int n;
                try {
                    n = in.read(buf);
                } catch (Throwable readErr) {
                    streamErr = true;
                    break;
                }
                if (n < 0) break;
                long now = System.nanoTime();
                total += n;
                if (now - start >= downNanos) break;
                if (now - lastUi > 150_000_000L) {
                    long dt = now - winStart;
                    if (dt > 0) live = (total - winBytes) * 8.0 / (dt / 1e9) / 1e6;
                    winStart = now;
                    winBytes = total;
                    lastUi = now;
                    double frac = Math.min(1.0, (double) (now - start) / downNanos);
                    progress = 0.06 + 0.64 * frac;
                }
            }
            try { in.close(); } catch (Throwable ignored) {}
            long elapsed = System.nanoTime() - start;
            conn.disconnect();
            if (total <= 0) {
                throw new IllegalStateException("Download data nahi mila" + (streamErr ? " (stream cut)" : ""));
            }
            down = total * 8.0 / (elapsed / 1e9) / 1e6;
            live = down;
            progress = 0.70;

            // 3) upload — a failed upload shouldn't discard a good download result
            if (withUpload) {
                if (!alive(g)) return;
                phase = "up";
                live = 0;
                long upNanos = (long) (Math.max(2.0, durationSec * 0.4) * 1_000_000_000L);
                HttpURLConnection upConn = null;
                try {
                    upConn = open(UP_URL, "POST");
                    activeConn = upConn;
                    upConn.setDoOutput(true);
                    upConn.setChunkedStreamingMode(64 * 1024);
                    upConn.setRequestProperty("Content-Type", "application/octet-stream");
                    upConn.connect();
                    OutputStream os = upConn.getOutputStream();
                    byte[] chunk = new byte[64 * 1024];
                    for (int i = 0; i < chunk.length; i++) chunk[i] = (byte) (i * 31 + 7);
                    long startU = System.nanoTime();
                    long winStartU = startU, winBytesU = 0, totalU = 0, lastUiU = 0;
                    final long maxUpBytes = 12L * 1024 * 1024; // bound socket buffer drain on bursty links
                    while (true) {
                        if (!alive(g)) return;
                        os.write(chunk);
                        long now = System.nanoTime();
                        totalU += chunk.length;
                        if (now - startU >= upNanos || totalU >= maxUpBytes) break;
                        if (now - lastUiU > 150_000_000L) {
                            long dt = now - winStartU;
                            if (dt > 0) live = (totalU - winBytesU) * 8.0 / (dt / 1e9) / 1e6;
                            winStartU = now;
                            winBytesU = totalU;
                            lastUiU = now;
                            double frac = Math.min(1.0, (double) (now - startU) / upNanos);
                            progress = 0.70 + 0.28 * frac;
                        }
                    }
                    os.flush();
                    long elapsedU = System.nanoTime() - startU;
                    try { os.close(); } catch (Throwable ignored) {}
                    int upCode = upConn.getResponseCode();
                    upConn.disconnect();
                    if (upCode / 100 != 2) throw new IllegalStateException("Upload HTTP " + upCode);
                    up = totalU * 8.0 / (elapsedU / 1e9) / 1e6;
                    live = up;
                } catch (Throwable upErr) {
                    if (!alive(g)) return;
                    up = -1;
                    live = -1;
                } finally {
                    if (upConn != null) {
                        try { upConn.disconnect(); } catch (Throwable ignored) {}
                    }
                    if (activeConn == upConn) activeConn = null;
                }
                progress = 0.98;
            }

            if (!alive(g)) return;
            progress = 1.0;
            phase = "done";
            state = "done";
        } catch (Throwable t) {
            if (!alive(g)) return;
            error = BandProtocol.rootMessage(t);
            if (error == null || error.isEmpty()) error = t.getClass().getSimpleName();
            state = "error";
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
            activeConn = null;
        }
    }

    private static HttpURLConnection open(String url, String method) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", "5GBandPilot/1.0");
        return c;
    }

    private static void drainFully(InputStream in) throws Exception {
        byte[] buf = new byte[4096];
        while (in.read(buf) >= 0) { /* discard */ }
    }

    String poll() {
        JSONObject o = new JSONObject();
        try {
            o.put("state", state);
            o.put("phase", phase);
            if (live >= 0) o.put("live", round1(live));
            if (down >= 0) o.put("down", round1(down));
            if (up >= 0) o.put("up", round1(up));
            if (ping >= 0) o.put("ping", round1(ping));
            if (jitter >= 0) o.put("jitter", round1(jitter));
            o.put("progress", Math.max(0, Math.min(1, progress)));
            if (server != null && !server.isEmpty()) o.put("server", server);
            if (error != null) o.put("error", error);
        } catch (Throwable ignored) {}
        return o.toString();
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
