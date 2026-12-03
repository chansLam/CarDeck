package com.wt.common;

import android.content.Context;
import android.util.Log;

/**
 * Factory statistics SDK switch. The factory foregrounds a cloud reporting pipeline
 * (token / server config / event upload); CarDeck keeps the same call surface but defaults to
 * <b>disabled</b> and never uploads anything. Only local debug logging happens, and only when
 * {@code persist.sys.cardeck.wt_stats=1} is set on the device.
 */
public class WTConfigure {
    private static final String TAG = "WTConfigure";
    private static final String PROP_ENABLE = "persist.sys.cardeck.wt_stats";

    private static boolean sLogEnabled = false;
    private static boolean sSdkDisabled = true;

    public static void init(Context context) {
        init(context, "", "");
    }

    public static void init(Context context, String appId, String channelId) {
        if (context == null) {
            return;
        }
        sSdkDisabled = !readProp(PROP_ENABLE);
        Log.i(TAG, "init appId=" + appId + " channel=" + channelId
                + " disabled=" + sSdkDisabled);
    }

    public static boolean isSdkDisabled() {
        return sSdkDisabled;
    }

    public static void setSdkDisabled(boolean disabled) {
        sSdkDisabled = disabled;
    }

    public static void setLogEnabled(boolean enabled) {
        sLogEnabled = enabled;
    }

    public static boolean isLogEnabled() {
        return sLogEnabled;
    }

    public static boolean isEncryptEnabled() {
        return false;
    }

    public static void setEncryptEnabled(boolean enabled) {
    }

    private static boolean readProp(String key) {
        return "1".equals(com.android.systemui.core.ipc.HiddenApiBridge.getSystemProperty(key, "0"));
    }
}
