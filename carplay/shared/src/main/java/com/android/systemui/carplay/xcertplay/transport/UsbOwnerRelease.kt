package com.android.systemui.carplay.xcertplay.transport

import android.app.ActivityManager
import android.content.Context

/**
 * Drops the userspace owners that hold the iPhone's current USB configuration.
 *
 * <p>`USBDEVFS_SETCONFIGURATION` refuses to move an authorized device while any interface is bound.
 * The kernel reports a userspace claimant as the `usbfs` driver in `USBDEVFS_GETDRIVER`, which is
 * exactly what the diagnostic report shows on this head unit: the wired session settles in the
 * phone's default configuration (3, PTP) and every attempt to switch to the CarPlay NCM
 * configuration (6) returns EBUSY(16), so the UI ends on "iPhone 忙".
 *
 * <p>Two processes can own that claim on this platform:
 *
 * 1. the platform MTP/PTP host inside `com.android.providers.media`, which attaches to any
 *    still-image device the moment it enumerates — an iPhone in configuration 3 is one;
 * 2. a projecting app such as AutoLink/亿连 (`com.eryanet.vlink`), which claims the same port for
 *    its own wired link and is only hidden from the desktop, not stopped.
 *
 * <p>Both are stopped with a single `forceStopPackage` and restarted by the platform on demand, so
 * nothing is disabled permanently and media scanning recovers by itself.
 */
internal object UsbOwnerRelease {

    /** `ActivityManager.forceStopPackage` is hidden API; SystemUI runs as the system uid. */
    private val KNOWN_OWNERS = listOf(
        "com.android.providers.media",
        "com.eryanet.vlink",
    )

    /**
     * Stops every known owner that is currently running and returns how many were stopped. Never
     * throws: a failed release only means the caller keeps the old "busy" path.
     */
    fun release(context: Context, onDiagnostic: (String) -> Unit): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 0
        val running = runCatching {
            val names = HashSet<String>()
            am.runningAppProcesses?.forEach { proc ->
                proc.processName?.let { names.add(it) }
                // MediaProvider's process is android.process.media, not its package name.
                proc.pkgList?.forEach { pkg -> if (!pkg.isNullOrEmpty()) names.add(pkg) }
            }
            names
        }.getOrDefault(emptySet())
        var released = 0
        for (pkg in KNOWN_OWNERS) {
            if (pkg !in running) continue
            val stopped = runCatching {
                ActivityManager::class.java
                    .getMethod("forceStopPackage", String::class.java)
                    .invoke(am, pkg)
                true
            }.getOrDefault(false)
            if (stopped) {
                released++
                onDiagnostic("usb released competing usbfs owner pkg=$pkg")
            } else {
                onDiagnostic("usb could not release usbfs owner pkg=$pkg")
            }
        }
        return released
    }
}
