package com.android.systemui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.android.systemui.car.AppCatalog;
import com.android.systemui.perf.CarDeckBgPool;

/** Invalidates the persisted launcher catalog when PackageManager changes its inputs. */
public final class WarmCachePackageReceiver extends BroadcastReceiver {

    private static final String TAG = "CarDeck.WarmCache";

    @Override
    public void onReceive(final Context context, Intent intent) {
        final String action = intent == null ? "unknown" : intent.getAction();
        final String packageName = intent == null || intent.getData() == null
                ? "" : intent.getData().getSchemeSpecificPart();
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    AppCatalog.invalidateDiskCache(context,
                            action + (packageName.length() == 0 ? "" : " package=" + packageName));
                } catch (Throwable t) {
                    Log.w(TAG, "package cache invalidation failed", t);
                }
            }
        });
    }
}
