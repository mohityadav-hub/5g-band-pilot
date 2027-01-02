package com.fiveg.bandpilot;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Band lock protocol for this Motorola phone via Shizuku (shell UID 2000).
 *
 * Uses Android's ITelephony.setSystemSelectionChannels(List<RadioAccessSpecifier>, subId,
 * IBooleanConsumer) — the same shell-writable path NetMonster uses. Motorola's own
 * motoexttelephony OEM RIL setters reject ADB shell UID 2000 (MODIFY_PHONE_STATE /
 * "ADB Shell is not allowed to call this API"), so they are not used on shell.
 *
 * Runs inside the Shizuku UserService process (uid 2000 shell or root).
 */
final class BandProtocol {
    static final String OEM_SERVICE = "motoexttelephony";
    static final String STUB_CLASS = "com.motorola.android.internal.telephony.IMotoExtTelephony$Stub";
    static final String FRAMEWORK_JAR = "/system/framework/moto-telephony.jar";
    static final int REQ_GET = 0x5002b;
    static final int REQ_SET = 0x5002c;

    static final String DIR = "/data/local/tmp/5g-band-pilot";
    static final String[] LTE_KEYS = {"b5", "b3", "b40"};
    static final int[] LTE_BANDS = {5, 3, 40};
    static final String[] NR_KEYS = {"n28", "n78"};
    static final int[] NR_BANDS = {28, 78};
    static final int[] JIO_LTE = {5, 3, 40};
    static final int[] JIO_NR = {28, 78};

    // RadioAccessSpecifier radio access network ids on this firmware.
    static final int RAN_GERAN = 1;
    static final int RAN_UTRAN = 2;
    static final int RAN_EUTRAN = 3;
    static final int RAN_NGRAN = 6;

    // TelephonyManager NETWORK_TYPE_BITMASK_* values: bit index = networkType - 1.
    static final long MASK_GSM_2G = (1L << 0) | (1L << 1) | (1L << 15);
    static final long MASK_WCDMA_3G = (1L << 2) | (1L << 7) | (1L << 8) | (1L << 9) | (1L << 14);
    static final long MASK_LTE = (1L << 12) | (1L << 18);
    static final long MASK_NR = (1L << 19);
    static final long MASK_LTE_ONLY = MASK_GSM_2G | MASK_WCDMA_3G | MASK_LTE; // 316295
    static final long MASK_AUTO = MASK_LTE_ONLY | MASK_NR; // 840583

    private static Object sMotoIface;
    private static Method sMotoInvoke;
    private static Constructor<?> sRasCtor;
    private static Field sFldRan, sFldBands, sFldChannels;

    private BandProtocol() {}

    /* ------------------------------------------------------------------ entry point */

    static String handle(String request) {
        try {
            JSONObject req = new JSONObject(request == null ? "{}" : request);
            String cmd = req.optString("cmd", "");
            int subId = req.optInt("subId", -1);
            if (subId <= 0) subId = resolveSubId();

            if ("hello".equals(cmd) || "status".equals(cmd)) return status(subId).toString();
            if ("apply".equals(cmd)) return apply(req, subId).toString();
            if ("unlock".equals(cmd)) return unlock(req, subId).toString();
            if ("set_mode".equals(cmd)) return setMode(req, subId).toString();
            if ("register".equals(cmd)) return register(req, subId).toString();
            if ("register_auto".equals(cmd)) return registerAuto(subId).toString();
            if ("keepalive".equals(cmd)) {
                PduKeepalive.setEnabled(req.optBoolean("on", true));
                return ok().put("keepalive", PduKeepalive.status()).toString();
            }
            return error("Unknown command: " + cmd).toString();
        } catch (Throwable t) {
            return error(rootMessage(t)).toString();
        }
    }

    private static JSONObject error(String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", message == null ? "Unknown error" : message);
        } catch (Throwable ignored) {}
        return o;
    }

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        try { o.put("ok", true); } catch (Throwable ignored) {}
        return o;
    }

    /** Runs inside the shell UserService, where SubscriptionManager defaults are readable. */
    private static int resolveSubId() {
        String[] methods = {"getDefaultDataSubscriptionId", "getDefaultSubscriptionId"};
        for (String name : methods) {
            try {
                Class<?> sm = Class.forName("android.telephony.SubscriptionManager");
                Object v = sm.getMethod(name).invoke(null);
                int id = ((Number) v).intValue();
                if (id > 0) return id;
            } catch (Throwable ignored) {}
        }
        return 1;
    }

    static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur instanceof InvocationTargetException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        if (msg == null || msg.trim().isEmpty()) msg = cur.getClass().getSimpleName();
        return msg;
    }

    /* ------------------------------------------------------------------ system selection channels (Shizuku) */

    private static Object phoneInterface() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "phone");
        if (binder == null) throw new IllegalStateException("phone service nahi mila");
        Class<?> stub = Class.forName("com.android.internal.telephony.ITelephony$Stub");
        Object iface = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        if (iface == null) throw new IllegalStateException("ITelephony interface null");
        return iface;
    }

    private static Method findMethod(Class<?> cls, String name, int argCount) {
        Method best = null;
        for (Method m : cls.getMethods()) {
            if (!m.getName().equals(name)) continue;
            int n = m.getParameterTypes().length;
            if (n == argCount) return m;
            if (n > argCount && (best == null || n < best.getParameterTypes().length)) best = m;
        }
        return best;
    }

    private static synchronized void initRas() throws Exception {
        if (sRasCtor != null) return;
        Class<?> c = Class.forName("android.telephony.RadioAccessSpecifier");
        sRasCtor = c.getConstructor(int.class, int[].class, int[].class);
        sFldRan = c.getDeclaredField("mRadioAccessNetwork"); sFldRan.setAccessible(true);
        sFldBands = c.getDeclaredField("mBands"); sFldBands.setAccessible(true);
        sFldChannels = c.getDeclaredField("mChannels"); sFldChannels.setAccessible(true);
    }

    private static Object spec(int ran, int[] bands, int[] channels) throws Exception {
        initRas();
        return sRasCtor.newInstance(ran,
                bands == null ? new int[0] : bands,
                channels == null ? new int[0] : channels);
    }

    private static int ranOf(Object s) throws Exception {
        initRas();
        return sFldRan.getInt(s);
    }

    private static int[] bandsOf(Object s) throws Exception {
        initRas();
        int[] v = (int[]) sFldBands.get(s);
        return v == null ? new int[0] : v;
    }

    private static int[] channelsOf(Object s) throws Exception {
        initRas();
        int[] v = (int[]) sFldChannels.get(s);
        return v == null ? new int[0] : v;
    }

    private static final class BoolCb extends Binder {
        static final String DESCRIPTOR = "com.android.internal.telephony.IBooleanConsumer";
        final CountDownLatch latch = new CountDownLatch(1);
        volatile Boolean result;

        BoolCb() { attachInterface(null, DESCRIPTOR); }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(DESCRIPTOR);
                return true;
            }
            if (code == FIRST_CALL_TRANSACTION) {
                data.enforceInterface(DESCRIPTOR);
                result = data.readInt() != 0;
                if (reply != null) reply.writeNoException();
                latch.countDown();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    private static Object boolConsumer(final BoolCb cb) throws Exception {
        Class<?> ibc = Class.forName("com.android.internal.telephony.IBooleanConsumer");
        return Proxy.newProxyInstance(ibc.getClassLoader(), new Class<?>[]{ibc}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String n = method.getName();
                if ("asBinder".equals(n)) return cb;
                if ("toString".equals(n)) return "BandPilotBoolConsumer";
                if ("hashCode".equals(n)) return System.identityHashCode(proxy);
                if ("equals".equals(n)) return proxy == args[0];
                return null;
            }
        });
    }

    private static List<Object> getChannels(int subId) throws Exception {
        Object ph = phoneInterface();
        Method g = findMethod(ph.getClass(), "getSystemSelectionChannels", 1);
        if (g == null) throw new IllegalStateException("getSystemSelectionChannels phone par nahi mila");
        Object r = g.invoke(ph, subId);
        if (!(r instanceof List)) throw new IllegalStateException("Selection channels read nahi hue");
        List<Object> out = new ArrayList<>();
        for (Object o : (List<?>) r) out.add(o);
        return out;
    }

    private static void setChannels(int subId, List<Object> specs) throws Exception {
        Object ph = phoneInterface();
        Method m = findMethod(ph.getClass(), "setSystemSelectionChannels", 3);
        if (m == null) throw new IllegalStateException("setSystemSelectionChannels phone par nahi mila");
        BoolCb cb = new BoolCb();
        Object consumer = boolConsumer(cb);
        m.invoke(ph, specs, subId, consumer);
        if (!cb.latch.await(7, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Modem ne band selection ka jawab nahi diya (timeout)");
        }
        if (cb.result == null || !cb.result) {
            throw new IllegalStateException("Modem ne band selection reject kiya");
        }
    }

    private static String joinInts(int[] a) {
        if (a == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(a[i]);
        }
        return sb.toString();
    }

    private static int[] parseInts(String s) {
        if (s == null || s.trim().isEmpty()) return new int[0];
        String[] parts = s.trim().split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = Integer.parseInt(parts[i].trim());
        return out;
    }

    static String encodeChannels(List<Object> specs) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Object s : specs) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(ranOf(s)).append('|')
              .append(joinInts(bandsOf(s))).append('|')
              .append(joinInts(channelsOf(s)));
        }
        return sb.toString();
    }

    private static List<Object> decodeChannels(String text) throws Exception {
        List<Object> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.trim().split(";")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] p = line.split("\\|", -1);
            int ran = Integer.parseInt(p[0].trim());
            int[] bands = parseInts(p.length > 1 ? p[1] : "");
            int[] channels = parseInts(p.length > 2 ? p[2] : "");
            out.add(spec(ran, bands, channels));
        }
        return out;
    }

    private static int[] sorted(int[] a) {
        int[] b = a == null ? new int[0] : a.clone();
        Arrays.sort(b);
        return b;
    }

    private static boolean specsMatch(List<Object> want, List<Object> got) throws Exception {
        if (want.size() != got.size()) return false;
        for (Object w : want) {
            int ran = ranOf(w);
            Object match = null;
            for (Object g : got) if (ranOf(g) == ran) { match = g; break; }
            if (match == null) return false;
            if (!Arrays.equals(sorted(bandsOf(w)), sorted(bandsOf(match)))) return false;
        }
        return true;
    }

    private static JSONArray intersect(List<Object> specs, int ran, int[] wanted) throws Exception {
        JSONArray arr = new JSONArray();
        for (Object s : specs) {
            if (ranOf(s) != ran) continue;
            int[] bands = bandsOf(s);
            for (int b : wanted) {
                for (int x : bands) if (x == b) { arr.put(b); break; }
            }
        }
        return arr;
    }

    private static String modeFromChannels(List<Object> specs) throws Exception {
        boolean hasLte = false, hasNr = false;
        for (Object s : specs) {
            int ran = ranOf(s);
            if (ran == RAN_EUTRAN) hasLte = true;
            if (ran == RAN_NGRAN) hasNr = true;
        }
        if (hasNr && !hasLte) return "nr";
        if (hasLte && !hasNr) return "lte";
        return "auto";
    }

    /* ------------------------------------------------------------------ allowed network types (framework RAT gate) */

    private static Object defaultValue(Class<?> type) {
        if (type == String.class) return "com.android.shell";
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == boolean.class) return false;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    private static Object invokeWithDefaults(Object target, Method m, Object... args) throws Exception {
        Class<?>[] types = m.getParameterTypes();
        Object[] invokeArgs = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            if (i < args.length) {
                Object a = args[i];
                if (a instanceof Number && types[i] == long.class) a = ((Number) a).longValue();
                else if (a instanceof Number && types[i] == int.class) a = ((Number) a).intValue();
                invokeArgs[i] = a;
            } else {
                invokeArgs[i] = defaultValue(types[i]);
            }
        }
        try {
            return m.invoke(target, invokeArgs);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException(rootMessage(cause));
        }
    }

    private static long readAllowedTypes(Object phone, int subId) {
        try {
            Method g = findMethod(phone.getClass(), "getAllowedNetworkTypesForReason", 2);
            if (g == null) return -1L;
            Object r = invokeWithDefaults(phone, g, subId, 0);
            if (r instanceof Number) return ((Number) r).longValue();
        } catch (Throwable ignored) {}
        return -1L;
    }

    /** Keeps 2G/3G/4G/5G allowed at framework level so selection channels alone decide bands/RAT. */
    private static void ensureAllowedTypesAuto(int subId) {
        try {
            Object phone = phoneInterface();
            long cur = readAllowedTypes(phone, subId);
            if ((cur & MASK_AUTO) == MASK_AUTO) return;
            Method set = findMethod(phone.getClass(), "setAllowedNetworkTypesForReason", 3);
            if (set == null) set = findMethod(phone.getClass(), "setAllowedNetworkTypes", 2);
            if (set == null) return;
            Object r = set.getParameterTypes().length >= 3
                    ? invokeWithDefaults(phone, set, subId, 0, MASK_AUTO)
                    : invokeWithDefaults(phone, set, subId, MASK_AUTO);
            if (r instanceof Boolean && !((Boolean) r)) {
                // Some modems reject non-NR masks; selection channels still apply, so do not fail.
            }
        } catch (Throwable ignored) {}
    }

    static String modeFromMask(long mask) {
        if (mask == MASK_NR) return "nr";
        if (mask == MASK_LTE_ONLY) return "lte";
        return "auto";
    }

    /* ------------------------------------------------------------------ persistent original + selection */

    private static File originalChannelsFile(int subId) {
        return new File(DIR, "channels-" + subId + ".txt");
    }

    private static File selectionFile(int subId) {
        return new File(DIR, "selection-" + subId + ".json");
    }

    private static File fallbackFile(int subId) {
        return new File(DIR, "fallback-" + subId + ".flag");
    }

    private static void setFallbackMarker(int subId, boolean on) {
        try {
            if (on) writeFile(fallbackFile(subId), "1".getBytes(StandardCharsets.US_ASCII));
            else fallbackFile(subId).delete();
        } catch (Throwable ignored) {}
    }

    private static void writeFile(File f, byte[] data) {
        try {
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            try { out.write(data); } finally { out.close(); }
        } catch (Throwable ignored) {}
    }

    private static byte[] readFile(File f) {
        try {
            if (!f.exists() || f.length() <= 0 || f.length() > 4096) return null;
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[(int) f.length()];
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n < 0) break;
                    off += n;
                }
                return off == buf.length ? buf : Arrays.copyOf(buf, off);
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readOriginalChannels(int subId) {
        byte[] raw = readFile(originalChannelsFile(subId));
        return raw == null ? null : new String(raw, StandardCharsets.UTF_8).trim();
    }

    private static void saveOriginalChannels(int subId, String encoded) {
        writeFile(originalChannelsFile(subId), encoded.getBytes(StandardCharsets.UTF_8));
    }

    /** Counts enabled bands for a RAN across the given spec list. */
    private static int bandCount(List<Object> specs, int ran) throws Exception {
        int n = 0;
        for (Object s : specs) if (ranOf(s) == ran) n += bandsOf(s).length;
        return n;
    }

    private static List<Object> baselineChannels(int subId) throws Exception {
        String saved = readOriginalChannels(subId);
        if (saved != null && !saved.isEmpty()) {
            try { return decodeChannels(saved); } catch (Throwable ignored) {}
        }
        List<Object> cur = getChannels(subId);
        // If another app (e.g. NetMonster) left a narrow lock active, lift it first
        // so we never save someone else's restriction as our "original" baseline.
        if (bandCount(cur, RAN_EUTRAN) < 3 || bandCount(cur, RAN_NGRAN) < 3) {
            try {
                setChannels(subId, Collections.<Object>emptyList());
                cur = getChannels(subId);
            } catch (Throwable ignored) {}
        }
        saveOriginalChannels(subId, encodeChannels(cur));
        return cur;
    }

    private static void saveSelection(int subId, JSONObject bands, String mode) {
        try {
            JSONObject sel = new JSONObject();
            sel.put("bands", bands);
            sel.put("mode", mode);
            writeFile(selectionFile(subId), sel.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private static JSONObject readSelection(int subId) {
        byte[] raw = readFile(selectionFile(subId));
        if (raw == null) return null;
        try {
            JSONObject o = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            if (o.optJSONObject("bands") == null) return null;
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void clearSelection(int subId) {
        try { selectionFile(subId).delete(); } catch (Throwable ignored) {}
    }

    static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    static byte[] hexToBytes(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty() || (s.length() & 1) != 0) return null;
        try {
            byte[] out = new byte[s.length() / 2];
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /* ------------------------------------------------------------------ spec builder */

    private static void normalizeMode(String mode) {
        if (!"auto".equals(mode) && !"lte".equals(mode) && !"nr".equals(mode)) {
            throw new IllegalArgumentException("Mode galat hai: " + mode);
        }
    }

    private static int[] toArray(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    private static int[] bandsForRan(List<Object> specs, int ran) throws Exception {
        for (Object s : specs) if (ranOf(s) == ran) return bandsOf(s);
        return new int[0];
    }

    /** True if the spec list allows 5G NR (keepalive needed for Jio NR SA PDU). */
    private static boolean hasNrSpec(List<Object> specs) throws Exception {
        for (Object s : specs) if (ranOf(s) == RAN_NGRAN) return true;
        return false;
    }

    /**
     * Builds RadioAccessSpecifier list matching NetMonster's system-selection-channels semantics.
     * auto + NR-only selection keeps baseline LTE bands so weak-5G fallback can still work.
     * lte / nr mode names only that RAN, switching the radio to LTE / NR.
     */
    private static List<Object> buildSpecs(List<Object> baseline, List<Integer> selLte,
                                           List<Integer> selNr, String mode, int arfcn) throws Exception {
        List<Object> specs = new ArrayList<>();
        if ("lte".equals(mode)) {
            int[] lb = selLte.isEmpty() ? JIO_LTE : toArray(selLte);
            specs.add(spec(RAN_EUTRAN, lb, null));
            return specs;
        }
        if ("nr".equals(mode)) {
            int[] nb = selNr.isEmpty() ? JIO_NR : toArray(selNr);
            int[] ch = (arfcn > 0 && selNr.size() == 1) ? new int[]{arfcn} : null;
            specs.add(spec(RAN_NGRAN, nb, ch));
            return specs;
        }
        boolean any = !selLte.isEmpty() || !selNr.isEmpty();
        if (!any) return new ArrayList<>(baseline);

        if (!selLte.isEmpty()) specs.add(spec(RAN_EUTRAN, toArray(selLte), null));
        else specs.add(spec(RAN_EUTRAN, bandsForRan(baseline, RAN_EUTRAN), null));

        if (!selNr.isEmpty()) {
            int[] ch = (arfcn > 0 && selNr.size() == 1) ? new int[]{arfcn} : null;
            specs.add(spec(RAN_NGRAN, toArray(selNr), ch));
        }
        for (Object b : baseline) {
            int ran = ranOf(b);
            if (ran == RAN_GERAN || ran == RAN_UTRAN) specs.add(b);
        }
        return specs;
    }

    /* ------------------------------------------------------------------ commands */

    private static JSONObject status(int subId) throws Exception {
        JSONObject out = ok();
        out.put("subId", subId);
        out.put("inFallback", fallbackFile(subId).exists());
        try {
            List<Object> cur = getChannels(subId);
            PduKeepalive.sync(hasNrSpec(cur));
            out.put("keepalive", PduKeepalive.status());
            String enc = encodeChannels(cur);
            String orig = readOriginalChannels(subId);
            out.put("channelApi", true);
            out.put("currentChannels", enc);
            out.put("currentLte", intersect(cur, RAN_EUTRAN, LTE_BANDS));
            out.put("currentNr", intersect(cur, RAN_NGRAN, NR_BANDS));
            out.put("hasOriginal", orig != null);
            out.put("locked", orig != null && !orig.equals(enc));
            out.put("mode", modeFromChannels(cur));
        } catch (Throwable t) {
            out.put("channelApi", false);
            out.put("motorola", false);
            out.put("motorolaError", rootMessage(t));
        }
        try {
            long mask = readAllowedTypes(phoneInterface(), subId);
            if (mask >= 0) {
                out.put("allowedTypes", mask);
                out.put("ratMode", modeFromMask(mask));
            }
        } catch (Throwable ignored) {}
        JSONObject sel = readSelection(subId);
        if (sel != null) out.put("selection", sel);
        return out;
    }

    private static JSONObject apply(JSONObject req, int subId) {
        try {
            JSONObject bands = req.optJSONObject("bands");
            if (bands == null) bands = new JSONObject();
            boolean temp = req.optBoolean("temp", false);
            String mode = req.optString("mode", "auto");
            normalizeMode(mode);
            int arfcn = req.optInt("arfcn", 0);

            List<Integer> selLte = new ArrayList<>();
            List<Integer> selNr = new ArrayList<>();
            for (int i = 0; i < LTE_KEYS.length; i++) {
                if (bands.optBoolean(LTE_KEYS[i], false)) selLte.add(LTE_BANDS[i]);
            }
            for (int i = 0; i < NR_KEYS.length; i++) {
                if (bands.optBoolean(NR_KEYS[i], false)) selNr.add(NR_BANDS[i]);
            }
            if (selLte.size() + selNr.size() > 4) {
                throw new IllegalArgumentException("Max 4 bands ek waqt me");
            }
            boolean none = selLte.isEmpty() && selNr.isEmpty();
            if (none && !temp) return unlock(req, subId);

            List<Object> baseline = baselineChannels(subId);
            List<Object> target = buildSpecs(baseline, selLte, selNr, mode, arfcn);

            ensureAllowedTypesAuto(subId);
            setChannels(subId, target);

            List<Object> after = null;
            boolean match = false;
            for (int attempt = 0; attempt < 2 && !match; attempt++) {
                if (attempt > 0) {
                    try { Thread.sleep(350); } catch (InterruptedException ignored) {}
                }
                after = getChannels(subId);
                match = specsMatch(target, after);
            }
            if (!match) {
                throw new IllegalStateException("Modem ne lock verify nahi kiya (readback mismatch)");
            }
            PduKeepalive.sync(hasNrSpec(after));

            if (!temp) saveSelection(subId, bands, mode);
            setFallbackMarker(subId, temp);

            JSONObject out = ok();
            out.put("verified", true);
            out.put("mode", mode);
            out.put("lte", intersect(after, RAN_EUTRAN, LTE_BANDS));
            out.put("nr", intersect(after, RAN_NGRAN, NR_BANDS));
            out.put("currentChannels", encodeChannels(after));
            return out;
        } catch (Throwable t) {
            return error(rootMessage(t));
        }
    }

    private static JSONObject unlock(JSONObject req, int subId) {
        try {
            String orig = readOriginalChannels(subId);
            boolean hadLock = orig != null || readSelection(subId) != null || fallbackFile(subId).exists();
            ensureAllowedTypesAuto(subId);
            if (!hadLock) {
                JSONObject out = ok();
                out.put("verified", false);
                out.put("mode", "auto");
                out.put("message", "Koi band lock saved nahi tha — mode Auto set");
                return out;
            }
            List<Object> target = (orig != null && !orig.isEmpty())
                    ? decodeChannels(orig) : Collections.<Object>emptyList();
            setChannels(subId, target);
            List<Object> after = getChannels(subId);
            if (!target.isEmpty() && !specsMatch(target, after)) {
                throw new IllegalStateException("Modem ne unlock verify nahi kiya (readback mismatch)");
            }
            PduKeepalive.sync(hasNrSpec(after));
            clearSelection(subId);
            setFallbackMarker(subId, false);
            JSONObject out = ok();
            out.put("verified", true);
            out.put("mode", "auto");
            out.put("message", "Sab bands Auto · original channels restore");
            return out;
        } catch (Throwable t) {
            return error(rootMessage(t));
        }
    }

    private static JSONObject setMode(JSONObject req, int subId) {
        try {
            String mode = req.optString("mode", "auto");
            normalizeMode(mode);
            JSONObject sel = readSelection(subId);
            JSONObject bands = (sel != null && sel.optJSONObject("bands") != null)
                    ? sel.optJSONObject("bands") : new JSONObject();
            List<Integer> selLte = new ArrayList<>();
            List<Integer> selNr = new ArrayList<>();
            for (int i = 0; i < LTE_KEYS.length; i++) {
                if (bands.optBoolean(LTE_KEYS[i], false)) selLte.add(LTE_BANDS[i]);
            }
            for (int i = 0; i < NR_KEYS.length; i++) {
                if (bands.optBoolean(NR_KEYS[i], false)) selNr.add(NR_BANDS[i]);
            }
            List<Object> baseline = baselineChannels(subId);
            List<Object> target;
            if ("auto".equals(mode) && selLte.isEmpty() && selNr.isEmpty()) {
                target = baseline;
            } else {
                target = buildSpecs(baseline, selLte, selNr, mode, 0);
            }
            ensureAllowedTypesAuto(subId);
            setChannels(subId, target);
            List<Object> after = getChannels(subId);
            if (!specsMatch(target, after)) {
                throw new IllegalStateException("Modem ne mode verify nahi kiya (readback mismatch)");
            }
            PduKeepalive.sync(hasNrSpec(after));
            if (sel != null) saveSelection(subId, bands, mode);
            setFallbackMarker(subId, false);
            return ok().put("mode", mode);
        } catch (Throwable t) {
            return error(rootMessage(t));
        }
    }

    /* ------------------------------------------------------------------ manual operator registration (Jio pin) */

    private static JSONObject register(JSONObject req, int subId) {
        try {
            String alpha = req.optString("alpha", "JIO");
            String shortName = req.optString("short", "JIO");
            String numeric = req.optString("numeric", "405858");
            Object ph = phoneInterface();
            Class<?> oi = Class.forName("com.android.internal.telephony.OperatorInfo");
            Constructor<?> ctor = oi.getConstructor(String.class, String.class, String.class, int.class);
            Object info = ctor.newInstance(alpha, shortName, numeric, 0);
            Method m = findMethod(ph.getClass(), "setNetworkSelectionModeManual", 3);
            if (m == null) throw new IllegalStateException("Manual network selection phone par nahi mila");
            Object r = m.invoke(ph, subId, info, true);
            if (r instanceof Boolean && !((Boolean) r)) {
                throw new IllegalStateException("Jio (" + numeric + ") par register nahi ho saka");
            }
            return ok().put("mode", "manual").put("numeric", numeric);
        } catch (Throwable t) {
            return error(rootMessage(t));
        }
    }

    private static JSONObject registerAuto(int subId) {
        try {
            Object ph = phoneInterface();
            Method m = findMethod(ph.getClass(), "setNetworkSelectionModeAutomatic", 1);
            if (m == null) throw new IllegalStateException("Automatic network selection phone par nahi mila");
            m.invoke(ph, subId);
            return ok().put("mode", "automatic");
        } catch (Throwable t) {
            return error(rootMessage(t));
        }
    }

    /* ------------------------------------------------------------------ legacy Motorola OEM RIL codec (root path / tests) */

    static final class Payload {
        int version;
        long flags;
        long[] lte;
        long[] sa;
        long[] nsa;
    }

    static Payload parse(byte[] payload) {
        if (payload == null || (payload.length != 168 && payload.length != 40)) {
            throw new IllegalArgumentException("Band payload length " + (payload == null ? -1 : payload.length));
        }
        ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        Payload p = new Payload();
        p.version = payload.length == 168 ? 3 : 2;
        p.flags = bb.getLong();
        p.lte = readLongs(bb, 4);
        if (p.version >= 3) {
            p.sa = readLongs(bb, 8);
            p.nsa = readLongs(bb, 8);
        } else {
            p.sa = new long[8];
            p.nsa = new long[8];
        }
        return p;
    }

    private static long[] readLongs(ByteBuffer bb, int n) {
        long[] out = new long[n];
        for (int i = 0; i < n; i++) out[i] = bb.getLong();
        return out;
    }

    static byte[] build(long flags, int version, long[] lte, long[] sa, long[] nsa) {
        int len = version >= 3 ? 168 : 40;
        ByteBuffer bb = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN);
        bb.putLong(flags);
        for (int i = 0; i < 4; i++) bb.putLong(lte[i]);
        if (version >= 3) {
            for (int i = 0; i < 8; i++) bb.putLong(sa[i]);
            for (int i = 0; i < 8; i++) bb.putLong(nsa[i]);
        }
        return bb.array();
    }

    static long[] mask(int words, List<Integer> bands) {
        long[] out = new long[words];
        for (int b : bands) {
            int idx = b - 1;
            if (idx < 0 || idx >= words * 64) continue;
            out[idx / 64] |= (1L << (idx % 64));
        }
        return out;
    }

    static boolean hasBand(long[] words, int band) {
        int idx = band - 1;
        if (idx < 0 || idx >= words.length * 64) return false;
        return (words[idx / 64] & (1L << (idx % 64))) != 0L;
    }

    private static synchronized Object motoIface() throws Exception {
        if (sMotoIface != null && sMotoInvoke != null) return sMotoIface;
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, OEM_SERVICE);
        if (binder == null) throw new IllegalStateException("Motorola " + OEM_SERVICE + " service nahi mila");
        PathClassLoader pcl = new PathClassLoader(FRAMEWORK_JAR, ClassLoader.getSystemClassLoader());
        Class<?> stub = Class.forName(STUB_CLASS, false, pcl);
        Object iface = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        if (iface == null) throw new IllegalStateException("MotoExtTelephony interface null");
        Method invoke = iface.getClass().getMethod(
                "vendorInvokeOemRilRequestRawSync", int.class, byte[].class, byte[].class);
        sMotoIface = iface;
        sMotoInvoke = invoke;
        return iface;
    }
}
