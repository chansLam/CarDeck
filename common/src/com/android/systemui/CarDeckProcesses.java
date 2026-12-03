package com.android.systemui;

public final class CarDeckProcesses {
    private CarDeckProcesses() {}

    public static boolean isDefaultProcess(String processName, String packageName) {
        return processName != null && processName.equals(packageName);
    }
}