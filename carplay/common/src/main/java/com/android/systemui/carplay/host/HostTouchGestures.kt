// SPDX-License-Identifier: AGPL-3.0-only
package com.android.systemui.carplay.host

import android.view.MotionEvent
import android.view.View
import com.android.systemui.carplay.CarPlayHostActivity
import com.android.systemui.carplay.media.CarPlayTouchMapper
import com.android.systemui.carplay.util.AppLog

/**
 * CarPlay touch mapping for the Host gesture overlay.
 *
 * 多指手势（三指回主页 / 左滑飞屏 / 上滑呼出状态栏）已去掉：这块屏幕只把触点原样送进
 * iPhone，返回壳层走悬浮球与顶栏按钮，仪表投屏也不再由手势触发。
 * Keeps [CarPlayHostActivity.onHostTouch] thin while preserving KitKat letterbox handling.
 */
internal class HostTouchGestures(private val activity: CarPlayHostActivity) {

    fun onHostTouch(view: View, event: MotionEvent): Boolean {
        if (activity.systemAppsOpen) return true

        val content = activity.contentRect(view.width, view.height)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            activity.touchOutsideContent = !content.contains(event.x, event.y)
        }
        if (activity.touchOutsideContent) {
            // Ignore the entire touch sequence when it starts in a letterbox bar.
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                activity.touchOutsideContent = false
            }
            return true
        }
        val contacts = CarPlayTouchMapper.contacts(event, content)
        val queued = activity.controller?.sendTouch(
            contacts,
            coalesceMove = event.actionMasked == MotionEvent.ACTION_MOVE,
        ) ?: false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_CANCEL -> AppLog.i(
                CarPlayHostActivity.TAG,
                "touch action=${MotionEvent.actionToString(event.actionMasked)} " +
                    "pointers=${event.pointerCount} queued=$queued",
            )
        }
        return true
    }
}
