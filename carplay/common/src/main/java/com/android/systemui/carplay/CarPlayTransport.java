package com.android.systemui.carplay;

public final class CarPlayTransport {
    public enum Mode { USB, DIRECT, HOTSPOT, LAN }

    private CarPlayTransport() {}

    public static boolean wirelessEnabled(Mode mode) {
        return mode != Mode.USB;
    }

    /** USB 返回 null，表示不要 saveHomeConnectionTab。 */
    public static String homeTab(Mode mode) {
        switch (mode) {
            case DIRECT: return "direct";
            case HOTSPOT: return "hotspot";
            case LAN: return "lan";
            default: return null;
        }
    }

    public static String wireName(Mode mode) {
        switch (mode) {
            case USB: return "usb";
            case DIRECT: return "direct";
            case HOTSPOT: return "hotspot";
            case LAN: return "lan";
            default: return "usb";
        }
    }
}
