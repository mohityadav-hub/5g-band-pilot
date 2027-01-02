package com.fiveg.bandpilot;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

/**
 * Shizuku UserService running as shell (or root, depending on how Shizuku was started).
 * Hand-written Binder instead of AIDL so the build needs no aidl tool.
 */
public class ShizukuUserService extends Binder {
    static final String DESCRIPTOR = "com.fiveg.bandpilot.IShizukuUserService";
    static final int TRANSACTION_CALL = IBinder.FIRST_CALL_TRANSACTION;
    // Shizuku stops a user service through AIDL method id 16777114.
    static final int TRANSACTION_DESTROY = IBinder.FIRST_CALL_TRANSACTION + 16777114;

    public ShizukuUserService() {
        attachInterface(null, DESCRIPTOR);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
        if (code == TRANSACTION_DESTROY) {
            PduKeepalive.stop();
            System.exit(0);
            return true;
        }
        if (code == TRANSACTION_CALL) {
            data.enforceInterface(DESCRIPTOR);
            String request = data.readString();
            String response;
            try {
                response = BandProtocol.handle(request);
            } catch (Throwable t) {
                response = "{\"ok\":false,\"error\":\"" + escape(BandProtocol.rootMessage(t)) + "\"}";
            }
            if (reply != null) {
                reply.writeNoException();
                reply.writeString(response);
            }
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    private static String escape(String s) {
        if (s == null) return "error";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    /** Client-side proxy: sends a JSON command string, receives a JSON reply string. */
    static final class Proxy {
        private final IBinder remote;

        Proxy(IBinder remote) {
            this.remote = remote;
        }

        boolean alive() {
            try { return remote != null && remote.pingBinder(); } catch (Throwable t) { return false; }
        }

        String call(String request) throws Exception {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(request);
                if (!remote.transact(TRANSACTION_CALL, data, reply, 0)) {
                    throw new IllegalStateException("Shizuku helper ne jawab nahi diya");
                }
                reply.readException();
                return reply.readString();
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
    }
}
