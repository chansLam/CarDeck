package com.android.systemui.statusbar.utils;

import java.util.HashMap;
import java.util.Map;

/** Buried-point ids used by the status bar / panels; values match the factory constants. */
public class BuriedPointUtil {
    public static final String AIRTEM_SET_L = "AirTem_Set_L";
    public static final String AIRTEM_SET_R = "AirTem_Set_R";
    public static final String AIR_CLEANER_SET = "Air cleaner_Set";
    public static final String AIR_CONDITIONER_SET = "Air conditioner_Set";
    public static final String AIR_CONDITIONER_SYNC = "Air conditioner_SYNC";
    public static final String BASIC_DATA = "System_Ver";
    public static final String BLUETOOTH = "WS_BT";
    public static final String BLUETOOTH_LONG_CLICK = "WS_BT_Open";
    public static final String BRIGHTNESS_VOL = "WS_LightS";
    public static final String DOCK_CHANGE = "Dock_change";
    public static final String MEDIA_VOL = "WS_MediaS";
    public static final String MESSAGE_DELALL = "Message_DelALL";
    public static final String MUTE = "WS_Mute";
    public static final String NAV_VOL = "WS_NavS";
    public static final String PHONE_VOL = "WS_PhoneS";
    public static final String SCREEN_OFF = "WS_Screen off";
    public static final String SEAT_HEATING_L = "Seat_heating_L";
    public static final String SEAT_HEATING_R = "Seat_heating_R";
    public static final String SEAT_VENTILATION_L = "Seat_ventilation_L";
    public static final String SEAT_VENTILATION_R = "Seat_ventilation_R";
    public static final String SLIDING_CLOSE = "WS_Packup";
    public static final String SLIDING_OPEN = "WS_Spread";
    public static final String WIFI = "WS_Wifi";
    public static final String WIFI_LONG_CLICK = "WS_Wifi_Open";

    public interface AccState {
        String ACC_OFF = "System_Stop";
        String ACC_ON = "System_Start";
    }

    public interface Position {
        String START_POSITION = "System_Start_Location";
        String STOP_POSITION = "System_Stop_Location";
    }

    public static Map<String, String> getEventMap() {
        return new HashMap<String, String>();
    }
}
