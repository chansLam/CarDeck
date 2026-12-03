package com.android.systemui.carplay.host

import android.content.Context
import android.content.Intent

/** Leaves CarPlay and brings the system Home launcher to the foreground. */
internal object CarPlayHomeNavigator {
    fun returnToHome(context: Context) {
        runCatching {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
