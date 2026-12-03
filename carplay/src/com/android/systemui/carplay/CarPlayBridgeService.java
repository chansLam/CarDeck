package com.android.systemui.carplay;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;
import com.android.systemui.CarDeckApplication;

public class CarPlayBridgeService extends Service {
    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(CarDeckApplication.TAG, "CarPlayBridgeService onCreate");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}