package com.android.systemui.screenshot;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

/**
 * Factory {@code TakeScreenshotService}. PhoneWindowManager binds this service and sends
 * {@code what = 1} when the system asks for a screenshot. {@code arg1}/{@code arg2} are the
 * status-bar and navigation-bar visibility flags; the capture itself is the full display.
 */
public class TakeScreenshotService extends Service {
    private static final String TAG = "CarDeck.TakeScreenshot";

    private final Handler mHandler = new Handler() {
        @Override
        public void handleMessage(Message msg) {
            if (msg.what != 1) {
                return;
            }
            final Messenger callback = msg.replyTo;
            ScreenshotTaker.capture(TakeScreenshotService.this);
            if (callback != null) {
                try {
                    callback.send(Message.obtain(null, 1));
                } catch (Throwable ignored) {
                }
            }
        }
    };

    private IBinder mGuardedBinder;

    @Override
    public IBinder onBind(Intent intent) {
        if (mGuardedBinder == null) {
            final IBinder target = new Messenger(mHandler).getBinder();
            mGuardedBinder = new Binder() {
                @Override
                public String getInterfaceDescriptor() {
                    try {
                        return target.getInterfaceDescriptor();
                    } catch (Throwable t) {
                        return "android.os.IMessenger";
                    }
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                        throws RemoteException {
                    if (code != INTERFACE_TRANSACTION && code != PING_TRANSACTION) {
                        int callingUid = Binder.getCallingUid();
                        if (callingUid != Process.SYSTEM_UID && callingUid != Process.myUid()) {
                            Log.w(TAG, "Rejecting screenshot request from uid=" + callingUid);
                            throw new SecurityException(
                                    "Unauthorized screenshot caller uid=" + callingUid);
                        }
                    }
                    return target.transact(code, data, reply, flags);
                }
            };
        }
        return mGuardedBinder;
    }
}
