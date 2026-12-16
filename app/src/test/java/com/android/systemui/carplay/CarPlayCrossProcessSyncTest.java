package com.android.systemui.carplay;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;

import com.android.systemui.carplay.model.ManualHotspotSecurity;
import com.android.systemui.carplay.model.WirelessHotspotMode;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE, application = android.app.Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CarPlayCrossProcessSyncTest {
    private Context context;

    // Capture only calls made through this context. Other background services
    // may start concurrently and share Robolectric's application-wide queue.
    private static final class RoutingContext extends ContextWrapper {
        private Intent started;

        RoutingContext(Context base) {
            super(base);
        }

        @Override public Context getApplicationContext() {
            return this;
        }

        @Override public ComponentName startService(Intent intent) {
            if (started != null) throw new AssertionError("Unexpected second service start");
            started = intent;
            return intent.getComponent();
        }

        Intent takeStartedService() {
            Intent result = started;
            started = null;
            return result;
        }
    }

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("cardeck_phone", Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    public void buildStartIntentCarriesModeCredentialsAndPhoneMac() {
        AirPlayPersistence.INSTANCE.saveWifiP2pPreferredChannel(context, 149);
        AirPlayPersistence.INSTANCE.saveManualHotspotSsid(context, "CS75-AP");
        AirPlayPersistence.INSTANCE.saveManualHotspotPassphrase(context, "pass12345");
        AirPlayPersistence.INSTANCE.saveManualHotspotSecurity(context, ManualHotspotSecurity.WPA2);
        AirPlayPersistence.INSTANCE.saveExistingWifiCredentials(context, "HomeWifi", "secret88");
        context.getSharedPreferences("cardeck_phone", Context.MODE_PRIVATE).edit()
                .putString("phone_address", "AA:BB:CC:DD:EE:FF")
                .putString("phone_name", "My iPhone")
                .commit();

        Intent intent = CarPlayCore.buildStartIntent(context, CarPlayTransport.Mode.LAN, null, null);

        assertEquals(CarPlayConnectService.ACTION_START, intent.getAction());
        assertTrue(intent.getBooleanExtra(CarPlayConnectService.EXTRA_USER_INITIATED, false));
        assertEquals("lan", intent.getStringExtra(CarPlayConnectService.EXTRA_MODE));
        assertEquals(149, intent.getIntExtra(CarPlayConnectService.EXTRA_P2P_CHANNEL, -1));
        assertEquals("CS75-AP", intent.getStringExtra(CarPlayConnectService.EXTRA_HOTSPOT_SSID));
        assertEquals("pass12345", intent.getStringExtra(CarPlayConnectService.EXTRA_HOTSPOT_PASS));
        assertEquals("HomeWifi", intent.getStringExtra(CarPlayConnectService.EXTRA_EXISTING_WIFI_SSID));
        assertEquals("secret88", intent.getStringExtra(CarPlayConnectService.EXTRA_EXISTING_WIFI_PASS));
        assertEquals("AA:BB:CC:DD:EE:FF", intent.getStringExtra(CarPlayConnectService.EXTRA_PHONE_ADDRESS));
        assertEquals("My iPhone", intent.getStringExtra(CarPlayConnectService.EXTRA_PHONE_NAME));
    }

    @Test
    public void applyCrossProcessExtrasHydratesPersistenceAndPhoneAddress() {
        Intent intent = new Intent(CarPlayConnectService.ACTION_START)
                .putExtra(CarPlayConnectService.EXTRA_MODE, "hotspot")
                .putExtra(CarPlayConnectService.EXTRA_P2P_CHANNEL, 36)
                .putExtra(CarPlayConnectService.EXTRA_HOTSPOT_SSID, "CarAP")
                .putExtra(CarPlayConnectService.EXTRA_HOTSPOT_PASS, "87654321")
                .putExtra(CarPlayConnectService.EXTRA_HOTSPOT_SECURITY, ManualHotspotSecurity.WPA2.name())
                .putExtra(CarPlayConnectService.EXTRA_EXISTING_WIFI_SSID, "OfficeWifi")
                .putExtra(CarPlayConnectService.EXTRA_EXISTING_WIFI_PASS, "office99")
                .putExtra(CarPlayConnectService.EXTRA_PHONE_ADDRESS, "11:22:33:44:55:66")
                .putExtra(CarPlayConnectService.EXTRA_PHONE_NAME, "Driver iPhone");

        CarPlayConnectService.applyCrossProcessExtras(context, intent);

        assertTrue(AirPlayPersistence.INSTANCE.loadWirelessEnabled(context));
        assertEquals(WirelessHotspotMode.MANUAL, AirPlayPersistence.INSTANCE.loadWirelessHotspotMode(context));
        assertEquals(36, AirPlayPersistence.INSTANCE.loadWifiP2pPreferredChannel(context));
        assertEquals("CarAP", AirPlayPersistence.INSTANCE.loadManualHotspotSsid(context));
        assertEquals("87654321", AirPlayPersistence.INSTANCE.loadManualHotspotPassphrase(context));
        assertEquals(ManualHotspotSecurity.WPA2, AirPlayPersistence.INSTANCE.loadManualHotspotSecurity(context));
        assertEquals("OfficeWifi", AirPlayPersistence.INSTANCE.loadExistingWifiSsid(context));
        assertEquals("office99", AirPlayPersistence.INSTANCE.loadExistingWifiPassphrase(context));
        assertEquals("11:22:33:44:55:66",
                context.getSharedPreferences("diplay", Context.MODE_PRIVATE).getString("phone_address", null));
        assertEquals("Driver iPhone",
                context.getSharedPreferences("diplay", Context.MODE_PRIVATE).getString("phone_name", null));
    }

    @Test
    public void applyCrossProcessExtrasSwitchesToUsbMode() {
        AirPlayPersistence.INSTANCE.saveWirelessEnabled(context, true);
        Intent intent = new Intent(CarPlayConnectService.ACTION_START)
                .putExtra(CarPlayConnectService.EXTRA_MODE, "usb");

        CarPlayConnectService.applyCrossProcessExtras(context, intent);

        assertFalse(AirPlayPersistence.INSTANCE.loadWirelessEnabled(context));
    }

    @Test
    public void crossProcessActionsRouteThroughCarPlayConnectService() {
        RoutingContext routing = new RoutingContext(context);
        CarPlayCore.openHost(routing);
        Intent openIntent = routing.takeStartedService();
        assertNotNull(openIntent);
        assertEquals(CarPlayConnectService.class.getName(), openIntent.getComponent().getClassName());
        assertEquals(CarPlayConnectService.ACTION_OPEN_HOST, openIntent.getAction());

        CarPlayCore.disconnect(routing);
        Intent disconnectIntent = routing.takeStartedService();
        assertNotNull(disconnectIntent);
        assertEquals(CarPlayConnectService.class.getName(), disconnectIntent.getComponent().getClassName());
        assertEquals(CarPlayConnectService.ACTION_DISCONNECT, disconnectIntent.getAction());

        CarPlayCore.queryState(routing);
        Intent queryIntent = routing.takeStartedService();
        assertNotNull(queryIntent);
        assertEquals(CarPlayConnectService.class.getName(), queryIntent.getComponent().getClassName());
        assertEquals(CarPlayConnectService.ACTION_QUERY_STATE, queryIntent.getAction());
    }

    @Test
    public void connectionModeDefaultsToAutoAndSwitchesCrossProcess() {
        // Legacy missing key migrates to AUTO.
        assertEquals(
                com.android.systemui.carplay.orchestration.CarPlayConnectionMode.AUTO,
                AirPlayPersistence.INSTANCE.loadConnectionMode(context));
        assertEquals(
                com.android.systemui.ui.CarDeckSettings.CARPLAY_CONN_AUTO,
                com.android.systemui.ui.CarDeckSettings.getCarPlayConnectionMode(context));

        // Switch to wired cross-process via CarPlayCore.switchConnectionMode.
        RoutingContext routing = new RoutingContext(context);
        CarPlayCore.switchConnectionMode(routing, "wired", true);
        Intent switchIntent = routing.takeStartedService();
        assertNotNull(switchIntent);
        assertEquals(CarPlayConnectService.class.getName(), switchIntent.getComponent().getClassName());
        assertEquals(CarPlayConnectService.ACTION_SWITCH_CONNECTION_MODE, switchIntent.getAction());
        assertEquals("wired", switchIntent.getStringExtra(CarPlayConnectService.EXTRA_CONNECTION_MODE));

        // Applying 13-arg settings intent updates connection_mode in :carplay persistence.
        Intent applyIntent = CarPlayCore.buildApplySettingsIntent(
                context, 300, 100, 30,
                com.android.systemui.ui.CarDeckSettings.CARPLAY_DOCK_AUTOMATIC,
                3, 10, 5, false, true, false, false, "wireless");
        CarPlayConnectService.applySettingsExtras(context, applyIntent);
        assertEquals(
                com.android.systemui.carplay.orchestration.CarPlayConnectionMode.WIRELESS,
                AirPlayPersistence.INSTANCE.loadConnectionMode(context));
        assertTrue(AirPlayPersistence.INSTANCE.loadWirelessEnabled(context));
    }
}
