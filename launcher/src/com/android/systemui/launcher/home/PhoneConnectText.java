package com.android.systemui.launcher.home;

/**
 * 连接失败文案映射（照 CarDeck {@code CarPlayConnectText.friendlyStage}）：把底层异常串
 * 映射成用户能看懂的一句话，认不出就原样返回，空串给"正在准备 CarPlay"。
 */
public final class PhoneConnectText {

    private PhoneConnectText() {}

    public static String friendly(String raw) {
        if (raw == null || raw.trim().length() == 0) {
            return "正在准备 CarPlay";
        }
        String s = raw;
        if (s.contains("Turn on Wi-Fi")) {
            return "请打开车机设置里的 Wi-Fi";
        }
        if (s.contains("Allow precise Location") || s.contains("Allow Nearby devices")) {
            return "去应用权限里给精确定位 / 附近设备";
        }
        if (s.contains("createGroup failed")) {
            return "车机无法启动 CarPlay Wi-Fi，请检查 Wi-Fi";
        }
        if (s.contains("needs a reset")) {
            return "上一次 Wi-Fi Direct 还占着，需重置";
        }
        if (s.contains("RFCOMM") || s.contains("socket")) {
            return "iPhone 不可用，解锁并检查蓝牙";
        }
        if (s.contains("Bluetooth is turned off")) {
            return "先打开车机蓝牙并配对 iPhone";
        }
        if (s.contains("openDevice returned null")
                || s.contains("framework refused the USB connection")
                || s.contains("could not open the iPhone")) {
            return "USB 设备打开失败，请检查 USB 权限、更换数据线或重新插拔（端口可能被占用）";
        }
        if (s.contains("EBUSY") || s.contains("busy")) {
            return "USB 上的 iPhone 忙/被占用";
        }
        if (s.contains("permission was not granted")) {
            return "未授予 USB 权限";
        }
        if (s.contains("unsupported") || s.contains("not supported")) {
            return "该车机可能不支持无线 CarPlay，请用 USB";
        }
        if (s.contains("authentication") || s.contains("Authentication")) {
            // The build ships no MFi credentials; there is nothing to retry and nothing for the
            // user to "install over". This mirrors the SDK's setup_error_auth wording.
            return "CarPlay 认证凭据未加载，当前版本暂不支持发起连接";
        }
        return s;
    }
}
