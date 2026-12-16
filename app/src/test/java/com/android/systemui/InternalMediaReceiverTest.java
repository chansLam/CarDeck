package com.android.systemui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class InternalMediaReceiverTest {
    private static final class RecordingContext extends ContextWrapper {
        String permission;
        RecordingContext() {
            super(RuntimeEnvironment.getApplication());
        }

        @Override public Intent registerReceiver(BroadcastReceiver r, IntentFilter filter,
                String requiredPermission, Handler scheduler) {
            permission = requiredPermission;
            return null;
        }

    }

    @Test @Config(sdk = 30)
    public void legacyRegistrationRequiresVariantSpecificPermission() {
        RecordingContext context = new RecordingContext();
        CarDeckActions.registerInternalMediaReceiver(context, null, CarDeckActions.ACTION_MEDIA_CONTROL);
        assertEquals(context.getPackageName() + ".permission.INTERNAL_MEDIA", context.permission);
    }

    @Test @Config(sdk = 33)
    public void launcherRegistrationKeepsTheSignaturePermissionOnNewerHosts() {
        RecordingContext context = new RecordingContext();
        CarDeckActions.registerInternalReceiver(context, null, CarDeckActions.ACTION_SYSTEMUI_READY);
        assertEquals(context.getPackageName() + ".permission.INTERNAL_MEDIA", context.permission);
    }
}
