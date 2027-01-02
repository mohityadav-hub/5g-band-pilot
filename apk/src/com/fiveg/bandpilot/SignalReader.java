package com.fiveg.bandpilot;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityNr;
import android.telephony.CellSignalStrength;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import java.lang.reflect.Method;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Reads the live serving cell (RAT, band, RSRP/SINR, PCI, bandwidth) from TelephonyManager. */
final class SignalReader {
    private static final Pattern ARFCN_PATTERN = Pattern.compile("(?:nrArfcn|arfcn|earfcn|nrarfcn)=(\\d+)", Pattern.CASE_INSENSITIVE);

    private SignalReader() {}

    static String read(Context context) {
        JSONObject out = new JSONObject();
        try {
            boolean hasLoc = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            boolean okPerm = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
                    && hasLoc;
            if (!okPerm) {
                out.put("ok", false);
                out.put("error", "Phone + location permission chahiye");
                return out.toString();
            }
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) {
                out.put("ok", false);
                out.put("error", "TelephonyManager available nahi");
                return out.toString();
            }
            int type = TelephonyManager.NETWORK_TYPE_UNKNOWN;
            try { type = tm.getDataNetworkType(); } catch (Throwable ignored) {}
            if (type == TelephonyManager.NETWORK_TYPE_UNKNOWN) {
                try { type = tm.getNetworkType(); } catch (Throwable ignored) {}
            }
            boolean wantNr = type == TelephonyManager.NETWORK_TYPE_NR;
            // 19 = NETWORK_TYPE_LTE_CA (hidden constant, not in the public SDK stubs)
            boolean wantLte = type == TelephonyManager.NETWORK_TYPE_LTE || type == 19;

            List<CellInfo> cells = null;
            try { cells = tm.getAllCellInfo(); } catch (Throwable ignored) {}

            JSONObject best = null;
            if (cells != null) {
                // Prefer a registered cell of the wanted RAT; keep the strongest fallback.
                JSONObject bestNr = null, bestLte = null;
                for (CellInfo ci : cells) {
                    try {
                        if (!ci.isRegistered()) continue;
                        JSONObject c;
                        if (ci instanceof CellInfoNr) {
                            c = readNr((CellInfoNr) ci);
                            if (c != null && (bestNr == null || c.optInt("rsrp", -999) > bestNr.optInt("rsrp", -999))) bestNr = c;
                        } else if (ci instanceof CellInfoLte) {
                            c = readLte((CellInfoLte) ci);
                            if (c != null && (bestLte == null || c.optInt("rsrp", -999) > bestLte.optInt("rsrp", -999))) bestLte = c;
                        }
                    } catch (Throwable ignored) {}
                }
                if (wantNr && bestNr != null) best = bestNr;
                else if (wantLte && bestLte != null) best = bestLte;
                else if (bestNr != null && (bestLte == null || bestNr.optInt("rsrp", -999) >= bestLte.optInt("rsrp", -999))) best = bestNr;
                else best = bestLte;
            }

            if (best == null) {
                // Fallback: SignalStrength without cell identity.
                try {
                    SignalStrength ss = tm.getSignalStrength();
                    if (ss != null) {
                        for (CellSignalStrength css : ss.getCellSignalStrengths()) {
                            if (css instanceof CellSignalStrengthNr) {
                                CellSignalStrengthNr nr = (CellSignalStrengthNr) css;
                                int rsrp = nr.getSsRsrp();
                                if (rsrp != Integer.MAX_VALUE) {
                                    best = new JSONObject();
                                    best.put("tech", "nr");
                                    best.put("rat", "5G NR");
                                    best.put("rsrp", rsrp);
                                    best.put("sinr", validSinr(nr.getSsSinr()) ? nr.getSsSinr() : JSONObject.NULL);
                                    // AllCellInfo can be transiently empty on weak NR; recover
                                    // band/ARFCN/PCI/BW from ServiceState's registered NR identity.
                                    JSONObject idObj = serviceNrIdentity(tm);
                                    best.put("bandLabel", idObj.optString("bandLabel", "5G NR"));
                                    best.put("bandKey", idObj.optString("bandKey", ""));
                                    best.put("bw", idObj.optString("bw", "—"));
                                    Object pciVal = idObj.opt("pci");
                                    best.put("pci", pciVal == null ? JSONObject.NULL : pciVal);
                                    Object arfcnVal = idObj.opt("arfcn");
                                    if (arfcnVal != null) best.put("arfcn", arfcnVal);
                                    break;
                                }
                            } else if (css instanceof CellSignalStrengthLte) {
                                CellSignalStrengthLte lte = (CellSignalStrengthLte) css;
                                int rsrp = lte.getRsrp();
                                if (rsrp != Integer.MAX_VALUE) {
                                    best = new JSONObject();
                                    best.put("tech", "lte");
                                    best.put("rat", "4G LTE");
                                    best.put("rsrp", rsrp);
                                    best.put("sinr", validLteSinr(lte.getRssnr()) ? lte.getRssnr() : JSONObject.NULL);
                                    JSONObject lteId = serviceLteIdentity(tm);
                                    best.put("bandLabel", lteId.optString("bandLabel", "4G LTE"));
                                    best.put("bandKey", lteId.optString("bandKey", ""));
                                    best.put("bw", lteId.optString("bw", "—"));
                                    Object ltePci = lteId.opt("pci");
                                    best.put("pci", ltePci == null ? JSONObject.NULL : ltePci);
                                    Object earfcnVal = lteId.opt("earfcn");
                                    if (earfcnVal != null) best.put("earfcn", earfcnVal);
                                    break;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }

            if (best == null) {
                out.put("ok", true);
                out.put("noSignal", true);
                out.put("rat", "No signal");
                out.put("bandLabel", "—");
                out.put("bandKey", "");
                out.put("tech", "");
                out.put("bw", "—");
                return out.toString();
            }
            best.put("ok", true);
            best.put("networkType", type);
            return best.toString();
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", BandProtocol.rootMessage(t));
            } catch (Throwable ignored) {}
            return out.toString();
        }
    }

    private static boolean validSinr(int v) {
        return v != Integer.MAX_VALUE && v > -50 && v < 100;
    }

    /** Qualcomm often reports 0 or -1 for RSSNR when SNR is unavailable. */
    private static boolean validLteSinr(int v) {
        return v != Integer.MAX_VALUE && v != 0 && v != -1 && v > -30 && v < 40;
    }

    private static JSONObject readNr(CellInfoNr ci) throws Exception {
        CellSignalStrength cssRaw = ci.getCellSignalStrength();
        if (!(cssRaw instanceof CellSignalStrengthNr)) return null;
        CellSignalStrengthNr ss = (CellSignalStrengthNr) cssRaw;
        int rsrp = ss.getSsRsrp();
        if (rsrp == Integer.MAX_VALUE) return null;
        JSONObject o = new JSONObject();
        o.put("tech", "nr");
        o.put("rat", "5G NR");
        o.put("rsrp", rsrp);
        o.put("sinr", validSinr(ss.getSsSinr()) ? ss.getSsSinr() : JSONObject.NULL);

        CellIdentityNr id = null;
        try { id = (CellIdentityNr) ci.getCellIdentity(); } catch (Throwable ignored) {}
        JSONObject ident = nrIdentity(id, 0);
        o.put("bandKey", ident.optString("bandKey", ""));
        o.put("bandLabel", ident.optString("bandLabel", "5G NR"));
        Object pciVal = ident.opt("pci");
        o.put("pci", pciVal == null ? JSONObject.NULL : pciVal);
        Object arfcnVal = ident.opt("arfcn");
        o.put("arfcn", arfcnVal == null ? JSONObject.NULL : arfcnVal);
        o.put("bw", ident.optString("bw", "—"));
        return o;
    }

    /** Extracts NR band label, ARFCN, PCI and bandwidth from CellIdentityNr and/or ServiceState channel. */
    private static JSONObject nrIdentity(CellIdentityNr id, int channelHint) throws Exception {
        int pci = -1, arfcn = channelHint > 0 ? channelHint : 0;
        String bandKey = "", bandLabel = "5G NR", bw = "—";
        if (id != null) {
            try { pci = id.getPci(); } catch (Throwable ignored) {}
            long a = reflectLong(id, "getNrArfcn");
            if (a <= 0) a = reflectLong(id, "getArfcn");
            if (a <= 0) {
                Matcher m = ARFCN_PATTERN.matcher(String.valueOf(id));
                if (m.find()) {
                    try { a = Long.parseLong(m.group(1)); } catch (Throwable ignored) {}
                }
            }
            if (a > 0) arfcn = (int) a;
        }
        if (arfcn >= 151600 && arfcn <= 161200) bandKey = "n28";
        else if (arfcn >= 620000 && arfcn <= 653333) bandKey = "n78";
        else if (id != null) {
            int[] bands = reflectBands(id);
            if (bands != null && bands.length > 0) bandKey = "n" + bands[0];
        }
        if ("n28".equals(bandKey)) { bandLabel = "n28 · 700 MHz"; bw = "10 MHz"; }
        else if ("n78".equals(bandKey)) { bandLabel = "n78 · 3.5 GHz"; bw = "100 MHz"; }
        else if (bandKey.startsWith("n")) bandLabel = bandKey + " · 5G";
        JSONObject o = new JSONObject();
        o.put("bandKey", bandKey);
        o.put("bandLabel", bandLabel);
        // NR PCI valid range is 0..1007; Integer.MAX_VALUE is Android's "unavailable" sentinel.
        o.put("pci", (pci >= 0 && pci <= 1007) ? pci : JSONObject.NULL);
        o.put("arfcn", arfcn > 0 ? arfcn : JSONObject.NULL);
        o.put("bw", bw);
        return o;
    }

    /** Reads registered NR identity/channel from ServiceState when getAllCellInfo() is empty. */
    private static JSONObject serviceNrIdentity(TelephonyManager tm) {
        try {
            Object svc = reflectObject(tm, "getServiceState");
            if (svc == null) return nrIdentity(null, 0);
            int channel = 0;
            try {
                Object c = svc.getClass().getMethod("getChannelNumber").invoke(svc);
                if (c instanceof Number) channel = ((Number) c).intValue();
            } catch (Throwable ignored) {}
            CellIdentityNr id = null;
            try {
                Object nri = svc.getClass().getMethod("getNetworkRegistrationInfo", int.class, int.class)
                        .invoke(svc, 2, 1); // DOMAIN_PS, TRANSPORT_TYPE_WWAN
                if (nri != null) {
                    Object ci = nri.getClass().getMethod("getCellIdentity").invoke(nri);
                    if (ci instanceof CellIdentityNr) id = (CellIdentityNr) ci;
                }
            } catch (Throwable ignored) {}
            return nrIdentity(id, channel);
        } catch (Throwable t) {
            try { return nrIdentity(null, 0); } catch (Throwable ignored) { return new JSONObject(); }
        }
    }

    private static Object reflectObject(Object target, String name) {
        try { return target.getClass().getMethod(name).invoke(target); }
        catch (Throwable t) { return null; }
    }

    private static JSONObject readLte(CellInfoLte ci) throws Exception {
        CellSignalStrength cssRaw = ci.getCellSignalStrength();
        if (!(cssRaw instanceof CellSignalStrengthLte)) return null;
        CellSignalStrengthLte ss = (CellSignalStrengthLte) cssRaw;
        int rsrp = ss.getRsrp();
        if (rsrp == Integer.MAX_VALUE) return null;
        JSONObject o = new JSONObject();
        o.put("tech", "lte");
        o.put("rat", "4G LTE");
        o.put("rsrp", rsrp);
        int sinr = ss.getRssnr();
        // RSRQ is a different metric from SINR/SNR; 0/-1 are Qualcomm "unavailable" sentinels.
        o.put("sinr", validLteSinr(sinr) ? sinr : JSONObject.NULL);

        CellIdentityLte id = null;
        try { id = (CellIdentityLte) ci.getCellIdentity(); } catch (Throwable ignored) {}
        JSONObject ident = lteIdentity(id, 0);
        o.put("bandKey", ident.optString("bandKey", ""));
        o.put("bandLabel", ident.optString("bandLabel", "4G LTE"));
        Object pciVal = ident.opt("pci");
        o.put("pci", pciVal == null ? JSONObject.NULL : pciVal);
        Object earfcnVal = ident.opt("earfcn");
        o.put("earfcn", earfcnVal == null ? JSONObject.NULL : earfcnVal);
        o.put("bw", ident.optString("bw", "—"));
        return o;
    }

    private static JSONObject lteIdentity(CellIdentityLte id, int channelHint) throws Exception {
        int pci = -1, earfcn = channelHint > 0 ? channelHint : 0;
        String bandKey = "", bandLabel = "4G LTE", bw = "—";
        if (id != null) {
            try { pci = id.getPci(); } catch (Throwable ignored) {}
            try { earfcn = id.getEarfcn(); } catch (Throwable ignored) {}
            long khz = reflectLong(id, "getBandwidth");
            if (khz > 0) bw = (khz / 1000) + " MHz";
        }
        if (earfcn >= 38650 && earfcn <= 39649) {
            bandKey = "b40"; bandLabel = "B40 · 2.3 GHz";
        } else if (earfcn >= 1200 && earfcn <= 1949) {
            bandKey = "b3"; bandLabel = "B3 · 1800 MHz";
        } else if (earfcn >= 2400 && earfcn <= 2649) {
            bandKey = "b5"; bandLabel = "B5 · 850 MHz";
        }
        JSONObject o = new JSONObject();
        o.put("bandKey", bandKey);
        o.put("bandLabel", bandLabel);
        // LTE PCI valid range is 0..503; MAX_VALUE is Android's "unavailable" sentinel.
        o.put("pci", (pci >= 0 && pci <= 503) ? pci : JSONObject.NULL);
        o.put("earfcn", earfcn > 0 ? earfcn : JSONObject.NULL);
        o.put("bw", bw);
        return o;
    }

    private static JSONObject serviceLteIdentity(TelephonyManager tm) {
        try {
            Object svc = reflectObject(tm, "getServiceState");
            if (svc == null) return lteIdentity(null, 0);
            int channel = 0;
            try {
                Object c = svc.getClass().getMethod("getChannelNumber").invoke(svc);
                if (c instanceof Number) channel = ((Number) c).intValue();
            } catch (Throwable ignored) {}
            CellIdentityLte id = null;
            try {
                Object nri = svc.getClass().getMethod("getNetworkRegistrationInfo", int.class, int.class)
                        .invoke(svc, 2, 1);
                if (nri != null) {
                    Object ci = nri.getClass().getMethod("getCellIdentity").invoke(nri);
                    if (ci instanceof CellIdentityLte) id = (CellIdentityLte) ci;
                }
            } catch (Throwable ignored) {}
            return lteIdentity(id, channel);
        } catch (Throwable t) {
            try { return lteIdentity(null, 0); } catch (Throwable ignored) { return new JSONObject(); }
        }
    }

    private static long reflectLong(Object target, String name) {
        try {
            Method m = target.getClass().getMethod(name);
            Object r = m.invoke(target);
            return r instanceof Number ? ((Number) r).longValue() : -1L;
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static int[] reflectBands(Object target) {
        try {
            Method m = target.getClass().getMethod("getBands");
            Object r = m.invoke(target);
            if (r instanceof int[]) return (int[]) r;
        } catch (Throwable ignored) {}
        return null;
    }
}
