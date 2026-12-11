// SPDX-License-Identifier: AGPL-3.0-only
package com.android.systemui.carplay

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache

/**
 * Launchable head-unit apps for the CarPlay OEM app list (excludes DiPlay itself).
 *
 * Tuned for KitKat / 2 GB head units (e.g. Freescale i.MX6Q): enumeration keeps labels and
 * intents only; icons are loaded lazily and downsampled into a small LRU cache.
 */
object CarAppCatalog {
    interface DesktopSource {
        fun desktopApps(): DesktopSnapshot
        fun logCarPlayApps(message: String)
    }

    data class DesktopSnapshot(val apps: List<App>, val hidden: Int)

    @Volatile
    private var lastDesktopSnapshot: DesktopSnapshot? = null

    fun cachedDesktopApps(): DesktopSnapshot? = lastDesktopSnapshot

    fun loadDesktopApps(context: Context): DesktopSnapshot? {
        return try {
            (context.applicationContext as DesktopSource).desktopApps().also {
                lastDesktopSnapshot = it
            }
        } catch (failure: Exception) {
            android.util.Log.w("CarDeck.CP", "CP.apps enumeration failed count=" +
                (lastDesktopSnapshot?.apps?.size ?: 0), failure)
            lastDesktopSnapshot
        }
    }

    fun logDesktopApps(context: Context, snapshot: DesktopSnapshot?, source: String) {
        val message = "count=${snapshot?.apps?.size ?: 0} hidden=${snapshot?.hidden ?: 0} source=$source"
        (context.applicationContext as? DesktopSource)?.logCarPlayApps(message)
    }

    private const val ICON_CACHE_ENTRIES = 28

    data class App(
        val label: String,
        val launch: Intent,
        val packageName: String,
        /** Fully-qualified activity name when known; used for ResolveInfo-quality icons. */
        val activityName: String? = null,
    )

    private val iconCache = object : LruCache<String, Drawable>(ICON_CACHE_ENTRIES) {}

    /** True when the package is a preinstalled / updated system app. */
    fun isSystemApp(context: Context, packageName: String): Boolean = try {
        val flags = context.packageManager.getApplicationInfo(packageName, 0).flags
        flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
            flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
    } catch (_: Exception) {
        false
    }

    /** Downsampled icon for [app]; safe to call from the UI thread (cache hit) or a worker. */
    fun icon(context: Context, app: App, sizePx: Int): Drawable? {
        val key = "${app.packageName}/${app.activityName.orEmpty()}@$sizePx"
        synchronized(iconCache) {
            iconCache.get(key)?.let { return it }
        }
        val scaled = loadScaledIcon(context.applicationContext, app, sizePx.coerceAtLeast(24)) ?: return null
        synchronized(iconCache) { iconCache.put(key, scaled) }
        return scaled
    }

    private fun loadScaledIcon(context: Context, app: App, sizePx: Int): Drawable? {
        val pm = context.packageManager
        val raw = try {
            val component = app.launch.component
            if (component != null) pm.getActivityIcon(component) else pm.getApplicationIcon(app.packageName)
        } catch (_: Exception) {
            try {
                pm.getApplicationIcon(app.packageName)
            } catch (_: Exception) {
                null
            }
        } ?: return null

        val bitmap = drawableToBitmap(raw, sizePx) ?: return raw
        return BitmapDrawable(context.resources, bitmap)
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap? {
        return try {
            if (drawable is BitmapDrawable) {
                val src = drawable.bitmap ?: return null
                if (src.width == sizePx && src.height == sizePx) src
                else Bitmap.createScaledBitmap(src, sizePx, sizePx, true)
            } else {
                val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(canvas)
                bmp
            }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }


}
