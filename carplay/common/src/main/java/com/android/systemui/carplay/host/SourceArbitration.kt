package com.android.systemui.carplay.host

/** Pure decisions for the source hand-off, kept testable without a binder. */
internal object SourceArbitration {
    const val CARLIFE = "CARLIFE"

    /** The source to return to. `CARLIFE` itself needs no return, and blanks are ignored. */
    fun previousSource(current: String?): String? =
        current?.trim()?.takeIf { it.isNotEmpty() && !it.equals(CARLIFE, ignoreCase = true) }

    /**
     * The source that still has to be requested after releasing `CARLIFE`.
     *
     * A well-behaved source stack restores the previous entry itself, so requesting it again
     * would push a duplicate. Only ask when release left something else current.
     */
    fun restoreTarget(currentAfterRelease: String?, previous: String?): String? {
        val target = previous?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return target.takeIf { !it.equals(currentAfterRelease?.trim(), ignoreCase = true) }
    }
}

