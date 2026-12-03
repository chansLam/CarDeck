// SPDX-License-Identifier: AGPL-3.0-only
package com.android.systemui.carplay.host

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.android.systemui.carplay.host.R

/**
 * Failure cover for CarPlay. Opening the screen does not show a loading animation; the video
 * surface stays visible until the first frame. A glass failure panel appears only when the
 * connection has actually failed.
 */
internal class CarPlayLoadingLayer(context: Context) : FrameLayout(context) {
    private data class VisualTokens(
        val night: Boolean,
        val glassFill: Int,
        val cardStroke: Int,
        val cardSheenTop: Int,
        val chipFill: Int,
        val accent: Int,
        val accentBright: Int,
        val accentActive: Int,
        val textPrimary: Int,
        val textSecondary: Int,
    )

    val status: TextView
    private val titleView: TextView
    private val actionsRow: LinearLayout
    private val retryButton: TextView
    private val backHomeButton: TextView
    private val panelColumn: LinearLayout
    private val panelDrawable: GlassCardDrawable
    private var tokens: VisualTokens
    @Volatile private var failureShown = false

    init {
        tokens = resolveThemeTokens(context)
        setBackgroundColor(GLASS_FILL_18)
        visibility = View.GONE
        titleView = TextView(context).apply {
            setTextColor(tokens.textPrimary)
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            if (Build.VERSION.SDK_INT >= 21) {
                letterSpacing = 0.02f
            }
            gravity = Gravity.CENTER
            text = "CarPlay"
            visibility = View.GONE
        }
        status = TextView(context).apply {
            setTextColor(tokens.textSecondary)
            textSize = 18f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        retryButton = makeButton(context, "重试", accent = true)
        backHomeButton = makeButton(context, "返回桌面", accent = false)
        actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(retryButton, LinearLayout.LayoutParams(dp(168), dp(52)))
            addView(backHomeButton, LinearLayout.LayoutParams(dp(168), dp(52)).apply {
                leftMargin = dp(20)
            })
        }
        panelDrawable = GlassCardDrawable(tokens, radiusPx = 24f)
        panelColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = panelDrawable
            addView(titleView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) })
            addView(status, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) })
            addView(actionsRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(24) })
        }
        addView(panelColumn, LayoutParams(
            LayoutParams.MATCH_PARENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))
        val pad = dp(32)
        setPadding(pad, pad, pad, pad)
    }

    private fun refreshTokens() {
        tokens = resolveThemeTokens(context)
        panelDrawable.update(tokens, failureShown)
        status.setTextColor(tokens.textSecondary)
        styleButton(retryButton, accent = true)
        styleButton(backHomeButton, accent = false)
    }

    fun showLoading(stageMessage: String? = null) {
        failureShown = false
        isClickable = false
        titleView.visibility = View.GONE
        status.visibility = View.GONE
        if (!stageMessage.isNullOrBlank()) {
            status.text = stageMessage
        }
        actionsRow.visibility = View.GONE
        retryButton.setOnClickListener(null)
        backHomeButton.setOnClickListener(null)
        visibility = View.GONE
    }

    fun showFailure(reason: String, onRetry: () -> Unit, onBackHome: () -> Unit) {
        failureShown = true
        isClickable = true
        refreshTokens()
        titleView.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
        titleView.setTextColor(SEMANTIC_DANGER)
        titleView.text = "连接失败"
        status.text = if (reason.isBlank()) "CarPlay 连接失败，请检查连接后重试" else "连接失败：$reason"
        actionsRow.visibility = View.VISIBLE
        retryButton.setOnClickListener { onRetry() }
        backHomeButton.setOnClickListener { onBackHome() }
        visibility = View.VISIBLE
    }

    fun hideOverlay() {
        failureShown = false
        isClickable = false
        actionsRow.visibility = View.GONE
        retryButton.setOnClickListener(null)
        backHomeButton.setOnClickListener(null)
        visibility = View.GONE
    }

    fun isFailureVisible(): Boolean = failureShown && visibility == View.VISIBLE

    internal fun getRetryButtonForTest(): View = retryButton

    internal fun getBackHomeButtonForTest(): View = backHomeButton

    private fun makeButton(context: Context, label: String, accent: Boolean): TextView {
        return TextView(context).apply {
            text = label
            textSize = 18f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            styleButton(this, accent)
        }
    }

    private fun styleButton(button: TextView, accent: Boolean) {
        button.setTextColor(if (accent) Color.WHITE else tokens.textPrimary)
        button.background = GlassButtonDrawable(tokens, accent, dp(26).toFloat())
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Primary / Secondary HUD glass button drawable (#6):
     * Primary = 135 deg accentBright -> accent gradient + 1 px white 55% inner highlight + radial glow;
     * Secondary = vertical glass gradient + 1 px accent 30% border. All shaders cached.
     */
    private class GlassButtonDrawable(
        private val tokens: VisualTokens,
        private val primary: Boolean,
        private val radiusPx: Float,
    ) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = if (primary) 1.5f else 1.0f
        }
        private val innerHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f
            color = 0x8CFFFFFF.toInt() // white 55% (#6)
        }
        private val rect = RectF()
        private val strokeRect = RectF()
        private val innerRect = RectF()
        private val fillColors = IntArray(3)
        private val glowColors = IntArray(3)
        private var dirty = true

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            dirty = true
        }

        private fun ensureShaders(b: Rect) {
            if (!dirty) return
            dirty = false
            val w = b.width().toFloat().coerceAtLeast(1f)
            val h = b.height().toFloat().coerceAtLeast(1f)
            if (primary) {
                fillPaint.shader = LinearGradient(
                    b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
                    tokens.accentBright, tokens.accent, Shader.TileMode.CLAMP,
                )
                val r = Color.red(tokens.accentBright)
                val g = Color.green(tokens.accentBright)
                val bl = Color.blue(tokens.accentBright)
                glowColors[0] = Color.argb(0x66, r, g, bl)
                glowColors[1] = Color.argb(0x24, r, g, bl)
                glowColors[2] = Color.argb(0x00, r, g, bl)
                glowPaint.shader = RadialGradient(
                    b.exactCenterX(), b.exactCenterY(), maxOf(w, h) * 0.55f,
                    glowColors, GLOW_STOPS, Shader.TileMode.CLAMP,
                )
                strokePaint.color = Color.argb(0x99, r, g, bl)
            } else {
                val ar = Color.red(tokens.accent)
                val ag = Color.green(tokens.accent)
                val ab = Color.blue(tokens.accent)
                fillColors[0] = 0x26FFFFFF
                fillColors[1] = 0x1A000000
                fillColors[2] = Color.argb(0x40, (ar * 0.16f).toInt(), (ag * 0.16f).toInt(), (ab * 0.16f).toInt())
                fillPaint.shader = LinearGradient(
                    0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                    fillColors, GRAD_STOPS, Shader.TileMode.CLAMP,
                )
                strokePaint.color = Color.argb(0x4D, ar, ag, ab) // accent 30% (#6)
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            ensureShaders(b)
            rect.set(b)
            val r = minOf(radiusPx, minOf(rect.width(), rect.height()) * 0.5f)
            canvas.drawRoundRect(rect, r, r, fillPaint)
            if (primary) {
                canvas.drawRoundRect(rect, r, r, glowPaint)
                innerRect.set(rect.left + 1.5f, rect.top + 1.5f, rect.right - 1.5f, rect.bottom - 1.5f)
                canvas.drawRoundRect(innerRect, maxOf(0f, r - 1.5f), maxOf(0f, r - 1.5f), innerHighlightPaint)
            }
            val half = strokePaint.strokeWidth * 0.5f
            strokeRect.set(rect.left + half, rect.top + half, rect.right - half, rect.bottom - half)
            canvas.drawRoundRect(strokeRect, maxOf(0f, r - half), maxOf(0f, r - half), strokePaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            glowPaint.alpha = alpha
            strokePaint.alpha = alpha
            innerHighlightPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class GlassCardDrawable(
        private var tokens: VisualTokens,
        private val radiusPx: Float,
    ) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val topHairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = 0x99FFFFFF.toInt() // white 60% (#3)
        }
        private val rect = RectF()
        private val strokeRect = RectF()
        private val sheenClip = RectF()
        private val fillColors = IntArray(3)
        private val strokeColors = IntArray(3)
        private val glowColors = IntArray(3)
        private var isFailure = false
        private var dirty = true

        fun update(next: VisualTokens, failure: Boolean = false) {
            tokens = next
            isFailure = failure
            dirty = true
            invalidateSelf()
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            dirty = true
        }

        private fun ensureShaders(b: Rect) {
            if (!dirty) return
            dirty = false
            val baseAccent = if (isFailure) SEMANTIC_DANGER else tokens.accent
            val brightAccent = if (isFailure) SEMANTIC_DANGER else tokens.accentBright
            val ar = Color.red(baseAccent)
            val ag = Color.green(baseAccent)
            val ab = Color.blue(baseAccent)
            val br = Color.red(brightAccent)
            val bg = Color.green(brightAccent)
            val bb = Color.blue(brightAccent)

            // Vertical 3-stop glass gradient (#1)
            fillColors[0] = 0x29FFFFFF
            fillColors[1] = 0x1A000000
            fillColors[2] = Color.argb(0x42, (ar * 0.19f).toInt(), (ag * 0.19f).toInt(), (ab * 0.19f).toInt())
            fillPaint.shader = LinearGradient(
                0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                fillColors, GRAD_STOPS, Shader.TileMode.CLAMP,
            )

            // Vertical 3-stop gradient border (#2)
            strokeColors[0] = Color.argb(0x99, br, bg, bb)
            strokeColors[1] = Color.argb(0x59, ar, ag, ab)
            strokeColors[2] = Color.argb(0x2E, ar, ag, ab)
            strokePaint.shader = LinearGradient(
                0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                strokeColors, GRAD_STOPS, Shader.TileMode.CLAMP,
            )

            // 8 px top highlight band (#3)
            sheenPaint.shader = LinearGradient(
                0f, b.top.toFloat() + 1f, 0f, b.top.toFloat() + 9f,
                0x99FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP,
            )

            if (isFailure) {
                glowColors[0] = Color.argb(0x36, br, bg, bb)
                glowColors[1] = Color.argb(0x14, br, bg, bb)
                glowColors[2] = Color.argb(0x00, br, bg, bb)
                glowPaint.shader = RadialGradient(
                    b.exactCenterX(), b.top.toFloat() + b.height() * 0.25f,
                    maxOf(b.width(), b.height()) * 0.55f,
                    glowColors, GLOW_STOPS, Shader.TileMode.CLAMP,
                )
            } else {
                glowPaint.shader = null
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            ensureShaders(b)
            rect.set(b)
            strokeRect.set(b.left + 1f, b.top + 1f, b.right - 1f, b.bottom - 1f)
            val r = minOf(radiusPx, minOf(rect.width(), rect.height()) * 0.5f)
            canvas.drawRoundRect(rect, r, r, fillPaint)
            if (isFailure && glowPaint.shader != null) {
                canvas.drawRoundRect(rect, r, r, glowPaint)
            }
            // 8 px top highlight band + 1 px top hairline
            sheenClip.set(rect.left + 1f, rect.top + 1f, rect.right - 1f, minOf(rect.bottom - 1f, rect.top + 9f))
            val save = canvas.save()
            canvas.clipRect(sheenClip)
            canvas.drawRoundRect(rect, r, r, sheenPaint)
            canvas.restoreToCount(save)
            if (rect.width() > r * 2f + 2f) {
                canvas.drawLine(rect.left + r, rect.top + 1.5f, rect.right - r, rect.top + 1.5f, topHairlinePaint)
            }
            canvas.drawRoundRect(strokeRect, maxOf(0f, r - 1f), maxOf(0f, r - 1f), strokePaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            glowPaint.alpha = alpha
            strokePaint.alpha = alpha
            sheenPaint.alpha = alpha
            topHairlinePaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
            sheenPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val GLASS_FILL_18 = 0x2E000000
        private const val SEMANTIC_DANGER = 0xFFF25555.toInt()
        private val GRAD_STOPS = floatArrayOf(0f, 0.5f, 1f)
        private val GLOW_STOPS = floatArrayOf(0f, 0.55f, 1f)

        private fun resolveThemeTokens(context: Context): VisualTokens {
            val cr = context.contentResolver
            val themeId = try {
                val explicit = Settings.System.getInt(cr, "cardeck_theme_id", -1)
                if (explicit in 0..2) {
                    explicit
                } else {
                    val factory = Settings.System.getInt(cr, "coagent_theme", 1)
                    when (factory) {
                        2 -> 1 // Sport
                        3 -> 2 // Simple
                        else -> 0 // Classic
                    }
                }
            } catch (_: Throwable) {
                0
            }
            val night = try {
                val mode = Settings.System.getInt(cr, "cardeck_theme_mode", 0)
                when (mode) {
                    1 -> false
                    2 -> true
                    else -> Settings.System.getInt(cr, "coagent_theme_mode", 2) != 1
                }
            } catch (_: Throwable) {
                true
            }
            val sheenTop = if (night) 0x59FFFFFF else 0x8CFFFFFF.toInt()
            return when (themeId) {
                1 -> VisualTokens( // Sport
                    night = night,
                    glassFill = GLASS_FILL_18,
                    cardStroke = if (night) 0x38FFFFFF else 0x47FFFFFF,
                    cardSheenTop = sheenTop,
                    chipFill = if (night) 0x24FFFFFF else 0x1F1A1410,
                    accent = 0xFFB73F0B.toInt(),
                    accentBright = 0xFFF1530F.toInt(),
                    accentActive = if (night) 0xFFF1530F.toInt() else 0xFFB73F0B.toInt(),
                    textPrimary = 0xFFF7F4EE.toInt(),
                    textSecondary = if (night) 0xB8F5EFE6.toInt() else 0xCCF5EFE6.toInt(),
                )
                2 -> VisualTokens( // Simple
                    night = night,
                    glassFill = GLASS_FILL_18,
                    cardStroke = if (night) 0x38FFFFFF else 0x47FFFFFF,
                    cardSheenTop = sheenTop,
                    chipFill = if (night) 0x24FFFFFF else 0x1F0E1820,
                    accent = 0xFF096683.toInt(),
                    accentBright = 0xFF0D93BC.toInt(),
                    accentActive = if (night) 0xFF0D93BC.toInt() else 0xFF096683.toInt(),
                    textPrimary = 0xFFF4F7FC.toInt(),
                    textSecondary = if (night) 0xB8E6EDF5.toInt() else 0xCCE6EDF5.toInt(),
                )
                else -> VisualTokens( // Classic
                    night = night,
                    glassFill = GLASS_FILL_18,
                    cardStroke = if (night) 0x38FFFFFF else 0x47FFFFFF,
                    cardSheenTop = sheenTop,
                    chipFill = if (night) 0x24FFFFFF else 0x1F141820,
                    accent = 0xFF4A86B9.toInt(),
                    accentBright = 0xFF76A4CA.toInt(),
                    accentActive = if (night) 0xFF76A4CA.toInt() else 0xFF4A86B9.toInt(),
                    textPrimary = 0xFFF4F7FC.toInt(),
                    textSecondary = if (night) 0xB8E6EDF5.toInt() else 0xCCE6EDF5.toInt(),
                )
            }
        }
    }
}
