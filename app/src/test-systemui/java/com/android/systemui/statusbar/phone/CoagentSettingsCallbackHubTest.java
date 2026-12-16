package com.android.systemui.statusbar.phone;

import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

/**
 * One shared {@code coagent.settings} callback for volume and brightness (single-slot ROMs).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CoagentSettingsCallbackHubTest {

    /** Fake ISettingInterface recording register / unregister transactions. */
    private static final class FakeSettings extends Binder {
        boolean dieOnLink;

        @Override
        public void linkToDeath(IBinder.DeathRecipient recipient, int flags) {
            if (dieOnLink) recipient.binderDied();
        }

        final List<IBinder> registered = new ArrayList<IBinder>();
        final List<IBinder> unregistered = new ArrayList<IBinder>();

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == CoagentSettingsCallbackHub.TX_REGISTER_CALLBACK) {
                data.enforceInterface(CoagentSettingsCallbackHub.IFACE_DESCRIPTOR);
                registered.add(data.readStrongBinder());
                if (reply != null) reply.writeNoException();
                return true;
            }
            if (code == CoagentSettingsCallbackHub.TX_UNREGISTER_CALLBACK) {
                data.enforceInterface(CoagentSettingsCallbackHub.IFACE_DESCRIPTOR);
                unregistered.add(data.readStrongBinder());
                if (reply != null) reply.writeNoException();
                return true;
            }
            return false;
        }
    }

    private FakeSettings mService;
    private CoagentSettingsCallbackHub mHub;

    @Before
    public void setUp() {
        mService = new FakeSettings();
        Executor direct = new Executor() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
        mHub = new CoagentSettingsCallbackHub(new Handler(Looper.getMainLooper()), direct,
                new CoagentSettingsCallbackHub.ServiceLocator() {
                    @Override
                    public IBinder find() {
                        return mService;
                    }
                });
    }

    @Test
    public void deathDuringLinkDoesNotPublishStaleRegistration() {
        mService.dieOnLink = true;
        mHub.addVolumeListener(new RecordingVolume());
        assertFalse(mHub.isRegisteredForTest());
        mService = new FakeSettings();
        shadowOf(Looper.getMainLooper()).idleFor(
                CoagentSettingsCallbackHub.RETRY_MIN_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertTrue(mHub.isRegisteredForTest());
        assertEquals(1, mService.registered.size());
    }

    @Test
    public void volumeAndBrightnessShareOneRegistration() {
        mHub.addVolumeListener(new RecordingVolume());
        mHub.addBrightnessListener(new RecordingBrightness());
        assertEquals(1, mService.registered.size());
        assertSame(mHub.callbackBinder(), mService.registered.get(0));
        assertTrue(mHub.isRegisteredForTest());
    }

    @Test
    public void dispatchesCodeOneToBrightnessAndCodeTwoToVolume() throws Exception {
        RecordingVolume volume = new RecordingVolume();
        RecordingBrightness brightness = new RecordingBrightness();
        mHub.addVolumeListener(volume);
        mHub.addBrightnessListener(brightness);

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        data.writeInterfaceToken(CoagentSettingsCallbackHub.CALLBACK_DESCRIPTOR);
        data.writeInt(14);
        data.setDataPosition(0);
        assertTrue(mHub.callbackBinder().transact(CoagentSettingsCallbackHub.CB_BRIGHTNESS,
                data, reply, 0));
        data.recycle();
        reply.recycle();

        data = Parcel.obtain();
        reply = Parcel.obtain();
        data.writeInterfaceToken(CoagentSettingsCallbackHub.CALLBACK_DESCRIPTOR);
        data.writeInt(SettingVolumeContract.INDEX_NAVI);
        data.writeInt(23);
        data.writeInt(1);
        data.setDataPosition(0);
        assertTrue(mHub.callbackBinder().transact(CoagentSettingsCallbackHub.CB_VOLUME,
                data, reply, 0));
        data.recycle();
        reply.recycle();

        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, brightness.values.size());
        assertEquals(14, (int) brightness.values.get(0));
        assertEquals(1, volume.calls);
        assertEquals(23, volume.lastVolume);
        assertTrue(volume.lastShow);
    }

    @Test
    public void unregistersOnlyAfterLastListenerLeaves() {
        RecordingVolume volume = new RecordingVolume();
        RecordingBrightness brightness = new RecordingBrightness();
        mHub.addVolumeListener(volume);
        mHub.addBrightnessListener(brightness);
        mHub.removeBrightnessListener(brightness);
        assertTrue(mService.unregistered.isEmpty());
        mHub.removeVolumeListener(volume);
        assertEquals(1, mService.unregistered.size());
        assertFalse(mHub.isRegisteredForTest());
    }

    private static final class RecordingVolume implements CoagentSettingsCallbackHub.VolumeListener {
        int calls;
        int lastVolume;
        boolean lastShow;

        @Override
        public void onVolumeNotify(int index, int volume, boolean needShow) {
            calls++;
            lastVolume = volume;
            lastShow = needShow;
        }
    }

    private static final class RecordingBrightness
            implements CoagentSettingsCallbackHub.BrightnessListener {
        final List<Integer> values = new ArrayList<Integer>();

        @Override
        public void onBrightnessNotify(int hwValue) {
            values.add(hwValue);
        }
    }
}
