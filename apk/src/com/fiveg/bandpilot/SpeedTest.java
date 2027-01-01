package com.fiveg.bandpilot;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Smooth, strictly time-bounded speed test: ping + download + optional upload. */
final class SpeedTest {
    private static final String PING_URL = "https://speed.cloudflare.com/__down?bytes=0";
    // Cloudflare's 100 MB URL returns 403 on some Jio IPv6 routes; 50 MB + mirrors work.
    private static final String[] DOWN_URLS = {
        "https://speed.cloudflare.com/__down?bytes=50000000",
        "https://proof.ovh.net/files/100Mb.dat",
        "https://speed.cloudflare.com/__down?bytes=10000000"
    };
    private static final String UP_URL = "https://speed.cloudflare.com/__up";
    private static final int CONNECT_TIMEOUT_MS = 2500;
    private static final int PING_READ_TIMEOUT_MS = 1500;
    private static final int DOWN_READ_TIMEOUT_MS = 2500;
    private static final int UP_READ_TIMEOUT_MS = 2500;
    private static final long MAX_DOWN_BYTES = 30L * 1024 * 1024;
    private static final long MAX_UP_BYTES = 4L * 1024 * 1024;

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
    private volatile Thread uploader;
    private volatile long upBytes = 0;
    private Thread worker;

    synchronized void start(int durationSec, String type) {
        cancel();
        final int g = ++gen;
        cancelled = false;
        state = "running";
        phase = "ping";
        live = -1; down = -1; up = -1; ping = -1; jitter = -1; progress = 0;
        error = null; server = ""; upBytes = 0;
        final int duration = Math.max(3, Math.min(20, durationSec));
        final boolean withUpload = !"down".equals(type);
        worker = new Thread(() -> run(g, duration, withUpload), "bandpilot-speedtest");
        worker.setDaemon(true);
        worker.start();
    }

    synchronized void cancel() {
        gen++;
        cancelled = true;
        Thread u = uploader;
        if (u != null) {
            try { u.interrupt(); } catch (Throwable ignored) {}
        }
        HttpURLConnection c = activeConn;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
        uploader = null;
        activeConn = null;
        state = "idle";
        phase = "idle";
    }

    private boolean alive(int g) {
        return !cancelled && gen == g;
    }

    private void run(int g, int durationSec, boolean withUpload) {
        HttpURLConnection conn = null;
        final long startAll = System.nanoTime();
        final long totalDeadlineNanos = startAll + (durationSec + 6L) * 1_000_000_000L;
        try {
            // 1) ping: warm-up + 3 tiny requests, each strictly bounded; failures never abort the test.
            if (!alive(g)) return;
            double[] samples = new double[3];
            int got = 0;
            for (int i = -1; i < 3; i++) {
                if (!alive(g)) return;
                long t0 = System.nanoTime();
                conn = null;
                try {
                    conn = open(PING_URL, "GET", CONNECT_TIMEOUT_MS, PING_READ_TIMEOUT_MS);
                    activeConn = conn;
                    conn.getResponseCode();
                    InputStream in = conn.getInputStream();
                    drainFully(in);
                    in.close();
                    if (i >= 0) samples[got++] = (System.nanoTime() - t0) / 1_000_000.0;
                } catch (Throwable ignored) {
                    // Keep going: ping is informational, download still runs.
                    if (i >= 0) samples[got++] = -1;
                } finally {
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Throwable ignored) {}
                    }
                    activeConn = null;
                }
                if (i >= 0) progress = 0.06 * (i + 1) / 3.0;
            }
            double sum = 0, jsum = 0;
            int valid = 0;
            for (int i = 0; i < 3; i++) if (samples[i] >= 0) { sum += samples[i]; valid++; }
            if (valid > 0) {
                ping = sum / valid;
                if (valid == 3) jitter = (Math.abs(samples[1] - samples[0]) + Math.abs(samples[2] - samples[1])) / 2.0;
            }

            // 2) download: hard deadline + mirror fallback + EMA-smoothed live readout.
            phase = "down";
            live = 0;
            long downNanos = (long) (Math.max(2.5, durationSec * 0.6) * 1_000_000_000L);
            conn = null;
            String mirrorError = null;
            for (String url : DOWN_URLS) {
                if (!alive(g) || System.nanoTime() >= totalDeadlineNanos) return;
                try {
                    conn = open(url, "GET", CONNECT_TIMEOUT_MS, DOWN_READ_TIMEOUT_MS);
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
            byte[] buf = new byte[48 * 1024];
            long start = System.nanoTime();
            long prevT = start, prevBytes = 0, total = 0;
            double ema = -1;
            while (true) {
                if (!alive(g)) return;
                int n;
                try {
                    n = in.read(buf);
                } catch (Throwable readErr) {
                    break; // keep whatever was already downloaded
                }
                if (n < 0) break;
                long now = System.nanoTime();
                total += n;
                long dt = now - prevT;
                if (dt >= 100_000_000L && dt > 0) {
                    double inst = (total - prevBytes) * 8.0 / (dt / 1e9) / 1e6;
                    ema = ema < 0 ? inst : ema * 0.55 + inst * 0.45;
                    live = ema;
                    prevT = now;
                    prevBytes = total;
                    double frac = Math.min(0.95, (double) (now - start) / downNanos);
                    progress = 0.06 + 0.64 * frac;
                }
                if (now - start >= downNanos || now >= totalDeadlineNanos || total >= MAX_DOWN_BYTES) break;
            }
            try { in.close(); } catch (Throwable ignored) {}
            long elapsed = Math.max(1L, System.nanoTime() - start);
            conn.disconnect();
            activeConn = null;
            if (total <= 0) {
                throw new IllegalStateException("Download data nahi mila");
            }
            down = total * 8.0 / (elapsed / 1e9) / 1e6;
            live = down;
            progress = 0.70;

            // 3) upload: fixed-size payload + watchdog thread so a slow uplink can never hang the test.
            if (withUpload) {
                if (!alive(g) || System.nanoTime() >= totalDeadlineNanos) return;
                phase = "up";
                live = 0;
                final int targetBytes = (int) Math.min(MAX_UP_BYTES,
                        Math.max(512 * 1024L, (long) (durationSec * 0.4 * 2_000_000)));
                final long upDeadlineMs = Math.min(3000L, Math.max(1800L, durationSec * 300L));
                final CountDownLatch done = new CountDownLatch(1);
                final long startU = System.nanoTime();
                final double[] measured = new double[1];
                final String[] upError = new String[1];
                final HttpURLConnection[] ref = new HttpURLConnection[1];
                upBytes = 0;
                Thread u = new Thread(() -> {
                    HttpURLConnection upConn = null;
                    try {
                        upConn = open(UP_URL, "POST", CONNECT_TIMEOUT_MS, UP_READ_TIMEOUT_MS);
                        ref[0] = upConn;
                        activeConn = upConn;
                        upConn.setDoOutput(true);
                        upConn.setFixedLengthStreamingMode(targetBytes);
                        upConn.setRequestProperty("Content-Type", "application/octet-stream");
                        upConn.connect();
                        OutputStream os = upConn.getOutputStream();
                        byte[] chunk = new byte[32 * 1024];
                        for (int i = 0; i < chunk.length; i++) chunk[i] = (byte) (i * 31 + 7);
                        long sent = 0, prevTU = System.nanoTime(), prevBU = 0;
                        double emaU = -1;
                        while (sent < targetBytes && !Thread.currentThread().isInterrupted()) {
                            int n = (int) Math.min(chunk.length, targetBytes - sent);
                            os.write(chunk, 0, n);
                            sent += n;
                            upBytes = sent;
                            long now = System.nanoTime();
                            long dt = now - prevTU;
                            if (dt >= 100_000_000L && dt > 0) {
                                double inst = (sent - prevBU) * 8.0 / (dt / 1e9) / 1e6;
                                emaU = emaU < 0 ? inst : emaU * 0.55 + inst * 0.45;
                                live = emaU;
                                prevTU = now;
                                prevBU = sent;
                                progress = 0.70 + 0.28 * ((double) sent / targetBytes);
                            }
                        }
                        os.flush();
                        long used = Math.max(1L, System.nanoTime() - startU);
                        measured[0] = sent * 8.0 / (used / 1e9) / 1e6;
                        try { os.close(); } catch (Throwable ignored) {}
                        int code = upConn.getResponseCode();
                        if (code / 100 != 2) upError[0] = "Upload HTTP " + code;
                    } catch (Throwable t) {
                        upError[0] = BandProtocol.rootMessage(t);
                        if (upBytes > 0) {
                            long used = Math.max(1L, System.nanoTime() - startU);
                            measured[0] = upBytes * 8.0 / (used / 1e9) / 1e6;
                        }
                    } finally {
                        if (activeConn == upConn) activeConn = null;
                        if (upConn != null) {
                            try { upConn.disconnect(); } catch (Throwable ignored) {}
                        }
                        done.countDown();
                    }
                }, "bandpilot-upload");
                uploader = u;
                u.setDaemon(true);
                u.start();
                boolean finished = done.await(upDeadlineMs + 1000L, TimeUnit.MILLISECONDS);
                if (!finished) {
                    // Watchdog: stop the stalled socket and keep bytes measured so far.
                    upError[0] = "Upload timeout";
                    if (upBytes > 0) {
                        long used = Math.max(1L, System.nanoTime() - startU);
                        measured[0] = upBytes * 8.0 / (used / 1e9) / 1e6;
                    }
                    try { u.interrupt(); } catch (Throwable ignored) {}
                    HttpURLConnection rc = ref[0];
                    if (rc != null) {
                        try { rc.disconnect(); } catch (Throwable ignored) {}
                    }
                }
                uploader = null;
                activeConn = null;
                if (!alive(g)) return;
                if (measured[0] > 0 && upError[0] == null) {
                    up = measured[0];
                    live = up;
                } else if (measured[0] > 0) {
                    // Best-effort upload reading (timeout / non-2xx after data was sent):
                    // don't discard the download, and never show an unvalidated fake number.
                    up = -1;
                    live = -1;
                    error = upError[0];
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
            uploader = null;
            activeConn = null;
        }
    }

    private static HttpURLConnection open(String url, String method, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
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
