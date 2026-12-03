package com.android.systemui.carplay.host

/** CarPlay action for a steering-wheel key name (legacy key-test mapping). */
enum class SwcCarPlayAction {
    TRACK_NEXT,
    TRACK_PREV,
    ANSWER_CALL,
    END_CALL,
    SIRI,
}

/** What to do with one steering-wheel key name in key-test mode (legacy mapping table). */
enum class SwcWheelOutcome {
    TRACK_NEXT,
    TRACK_PREV,
    ANSWER_CALL,
    END_CALL,
    SIRI,
    /** Volume up. In key-test mode the firmware's volume interrupt is skipped. */
    VOLUME_UP,
    /** Volume down. See [VOLUME_UP]. */
    VOLUME_DOWN,
    /** Mute toggle. See [VOLUME_UP]. */
    MUTE,
    /** Tap the map-view control. SRC is consumed here instead of being returned to the head unit. */
    MAP_VIEW,
    /** Not a CarPlay key and not a volume key: hand the original notice back to the head unit. */
    RELEASE,
}

/** What the source hand-off listener sends into the session for one wheel key name. */
enum class SwcSourceOutcome {
    TRACK_NEXT,
    TRACK_PREV,
    ANSWER_CALL,
    END_CALL,
    MAP_VIEW,
}

/**
 * CarPlay 方控按键表，只做「键名 → 动作」的纯映射，不碰任何系统开关。
 *
 * 真正收键的是 [SwcSourceKeys]：CarPlay 前台时向 `coagent.source` 要 `CARLIFE`，
 * 车机 `WT_MusicKeyManager` 看到该源就不再处理 NEXT / PRE / SRC，普通 `KEY_CHANGED`
 * 通知落到我们手里。这里因此没有 receiver、没有 key-test mode、没有学习表。
 */
object SwcCarPlayKeys {

    /** The CarPlay action for [name], or null when the key is not sent to the session. */
    internal fun actionFor(name: String?): SwcCarPlayAction? = when (name?.trim()?.uppercase()) {
        "NEXT" -> SwcCarPlayAction.TRACK_NEXT
        "PRE" -> SwcCarPlayAction.TRACK_PREV
        "TEL" -> SwcCarPlayAction.ANSWER_CALL
        "HANDUP" -> SwcCarPlayAction.END_CALL
        "VR" -> SwcCarPlayAction.SIRI
        else -> null
    }

    /** 旧 key-test 模式下的完整分配表（保留给既有单元测试，宿主已不再使用该模式）。 */
    internal fun outcomeFor(name: String?): SwcWheelOutcome? {
        when (actionFor(name)) {
            SwcCarPlayAction.TRACK_NEXT -> return SwcWheelOutcome.TRACK_NEXT
            SwcCarPlayAction.TRACK_PREV -> return SwcWheelOutcome.TRACK_PREV
            SwcCarPlayAction.ANSWER_CALL -> return SwcWheelOutcome.ANSWER_CALL
            SwcCarPlayAction.END_CALL -> return SwcWheelOutcome.END_CALL
            SwcCarPlayAction.SIRI -> return SwcWheelOutcome.SIRI
            null -> Unit
        }
        when (name?.trim()?.uppercase()) {
            "VOLUP", "KEY_SWC_VOL_INC" -> return SwcWheelOutcome.VOLUME_UP
            "VOLDOWN", "KEY_SWC_VOL_DEC" -> return SwcWheelOutcome.VOLUME_DOWN
            "MUTE" -> return SwcWheelOutcome.MUTE
        }
        when (name?.trim()?.uppercase()) {
            "SRC", "KEY_SWC_SRC" -> return SwcWheelOutcome.MAP_VIEW
        }
        name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return SwcWheelOutcome.RELEASE
    }

    /**
     * Source hand-off mapping. Volume / mute / VR stay with the head unit, so they are not here:
     * the factory volume curve, mute and voice key must keep working untouched.
     */
    internal fun sourceOutcomeFor(name: String?): SwcSourceOutcome? = when (name?.trim()?.uppercase()) {
        "NEXT" -> SwcSourceOutcome.TRACK_NEXT
        "PRE" -> SwcSourceOutcome.TRACK_PREV
        "TEL" -> SwcSourceOutcome.ANSWER_CALL
        "HANDUP" -> SwcSourceOutcome.END_CALL
        // SRC 在车机上就是切源键，CARLIFE 源下它不再被车机消费，正好用来切地图视图。
        "SRC", "KEY_SWC_SRC" -> SwcSourceOutcome.MAP_VIEW
        else -> null
    }
}
