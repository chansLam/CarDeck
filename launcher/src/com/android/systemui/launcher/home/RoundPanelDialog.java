package com.android.systemui.launcher.home;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * 手机卡状态 3 三个弹窗的公共底座：视觉与窗口处理照 {@link BtPickerDialog}。
 * 面板填充 {@code 0xFA121518}、1dp 描边 {@code 0x33FFFFFF}、圆角 24dp；
 * window 与 DecorView 双层清透明（否则 KitKat 的 Dialog 主题会在四角露出方角）。
 * 顶栏：标题 15sp 白左对齐 + 右上文字按钮（默认 13sp {@code 0xA8FFFFFF}）。
 */
abstract class RoundPanelDialog extends Dialog {

    private static final String TAG = "CarDeck.PanelDialog";

    static final int PANEL_FILL = 0xFA1B2431;
    static final int PANEL_STROKE = 0x33FFFFFF;
    static final int WHITE = 0xFFFFFFFF;
    static final int TEXT_ACTION = 0xA8FFFFFF;
    static final int TEXT_EMPTY = 0x8AFFFFFF;
    static final int BLUE = CarDeckTheme.SEMANTIC_INFO;
    static final int GREEN = CarDeckTheme.SEMANTIC_OK;
    static final int WARN = CarDeckTheme.SEMANTIC_WARN;
    static final int ERROR = CarDeckTheme.SEMANTIC_DANGER;

    protected final float mDensity;
    protected final CarDeckTheme.Palette mPalette;
    private TextView mAction;

    RoundPanelDialog(Context context) {
        super(context);
        mDensity = 1f; // 设计基准=物理像素, 不再乘 density
        mPalette = CarDeckTheme.current(context);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCanceledOnTouchOutside(true);
    }

    /** 子类构造完内容后调用：设置内容并做窗口透明处理。 */
    protected void install(View content, int widthDp) {
        setContentView(content);
        setupWindow(getWindow(), dp(widthDp));
    }

    /** 安全 show（宿主不是 Activity 等异常不崩）。 */
    public void showSafely() {
        try {
            show();
        } catch (Throwable t) {
            Log.w(TAG, "show " + getClass().getSimpleName() + " failed: " + t);
        }
    }

    @Override
    public void dismiss() {
        try {
            super.dismiss();
        } catch (Throwable t) {
            Log.w(TAG, "dismiss failed: " + t);
        }
    }

    // ------------------------------------------------------------------ building blocks

    protected LinearLayout panelRoot(Context context) {
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundDrawable(panelBackground());
        return root;
    }

    /**
     * 顶栏（高 56dp，左右 24dp 内边距）：标题 + 右上文字按钮。
     * {@code actionColor}/{@code actionSp} 控制右上按钮样式；{@code action} 为 null 时不加按钮。
     */
    protected LinearLayout header(Context context, String title, String action, int actionSp,
            int actionColor, View.OnClickListener onAction) {
        LinearLayout top = headerBar(context, title);
        if (action != null) {
            mAction = text(context, action, actionSp, actionColor);
            mAction.setGravity(Gravity.CENTER);
            mAction.setPadding(dp(8), 0, dp(8), 0);
            mAction.setClickable(true);
            mAction.setOnClickListener(onAction);
            top.addView(mAction, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return top;
    }

    /** 顶栏（高 56dp，左右 24dp 内边距）：标题 + 右上任意图标按钮。 */
    protected LinearLayout header(Context context, String title, View actionView) {
        LinearLayout top = headerBar(context, title);
        if (actionView != null) {
            top.addView(actionView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return top;
    }

    private LinearLayout headerBar(Context context, String title) {
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(24), 0, dp(16), 0);
        top.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        TextView t = text(context, title, 15, mPalette.textPrimary);
        t.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return top;
    }

    protected TextView headerAction() {
        return mAction;
    }

    protected View divider(Context context) {
        View v = new View(context);
        int c = mPalette.cardStroke;
        v.setBackgroundColor(android.graphics.Color.argb(0x40,
                android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c)));
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return v;
    }

    protected TextView text(Context context, String value, float sizeDp, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(sizeDp));
        view.setSingleLine(true);
        return view;
    }

    protected TextView filledButton(Context context, String label, int fill, int stroke) {
        boolean accent = stroke == 0 && fill != 0;
        TextView b = text(context, label, 15, accent ? WHITE : mPalette.textPrimary);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundDrawable(GlassSurface.pillButtonDrawable(mPalette, accent, dp(22)));
        b.setClickable(true);
        return b;
    }

    /** Unified translucent frosted-glass dialog surface ({@link GlassSurface}, overlay tier 0.16). */
    protected Drawable panelBackground() {
        return GlassSurface.forDialog(mPalette, dp(GlassSurface.RADIUS_DIALOG));
    }

    protected static void setupWindow(Window window, int widthPx) {
        if (window == null) {
            return;
        }
        // 与 BtPickerDialog.setupWindow 相同：window + DecorView 都清透明，只让圆角面板可见。
        window.setBackgroundDrawable(new ColorDrawable(0x00000000));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.45f);
        window.setGravity(Gravity.CENTER);
        window.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT);
        View decor = window.getDecorView();
        if (decor != null) {
            decor.setBackgroundDrawable(null);
        }
    }

    protected int dp(float value) {
        return Math.round(value * mDensity);
    }
}
