package com.android.systemui.softsettings;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;
import com.android.systemui.ui.ImeLayoutPolicy;

import java.util.ArrayList;
import java.util.List;

/**
 * Shared iOS 26 Liquid Glass component factory and live-theme tracker for {@link SettingsActivity}
 * and its four tab controllers. All dimensions are 1920x720 physical pixels (no density scaling)
 * and strictly API 19 compatible.
 */
final class SettingsUiKit {

    private static final String TAG = "CarDeck.Settings";
    private static final int DANGER_CRIMSON = CarDeckTheme.SEMANTIC_DANGER;

    final Activity activity;
    CarDeckTheme.Palette palette;

    private final List<GlassSurface> mGlassSurfaces = new ArrayList<GlassSurface>();
    private final List<TextView> mPrimaryTexts = new ArrayList<TextView>();
    private final List<TextView> mSecondaryTexts = new ArrayList<TextView>();
    private final List<TextView> mMutedTexts = new ArrayList<TextView>();
    private final List<TextView> mActionChips = new ArrayList<TextView>();
    private final List<DropdownTrigger> mDropdowns = new ArrayList<DropdownTrigger>();
    private final List<GlassSlider> mSliders = new ArrayList<GlassSlider>();
    private final List<Pill> mPills = new ArrayList<Pill>();
    private final List<EditText> mInputs = new ArrayList<EditText>();
    private final List<View> mDividers = new ArrayList<View>();
    private final List<ToggleBinding> mToggleBindings = new ArrayList<ToggleBinding>();

    static final class ToggleBinding {
        final Pill pill;
        final String key;
        final int defaultValue;

        ToggleBinding(Pill pill, String key, int defaultValue) {
            this.pill = pill;
            this.key = key;
            this.defaultValue = defaultValue;
        }
    }

    SettingsUiKit(Activity activity, CarDeckTheme.Palette palette) {
        this.activity = activity;
        this.palette = palette;
    }

    int dp(int px) {
        return px;
    }

    void applyTheme(CarDeckTheme.Palette p) {
        if (p == null) return;
        this.palette = p;
        for (GlassSurface s : mGlassSurfaces) {
            s.applyTheme(p);
        }
        for (TextView tv : mPrimaryTexts) {
            tv.setTextColor(p.textPrimary);
        }
        for (TextView tv : mSecondaryTexts) {
            tv.setTextColor(p.textSecondary);
        }
        for (TextView tv : mMutedTexts) {
            tv.setTextColor(p.textMuted);
        }
        for (TextView tv : mActionChips) {
            tv.setTextColor(p.textPrimary);
            tv.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 999f));
        }
        for (DropdownTrigger dd : mDropdowns) {
            dd.applyTheme(p);
        }
        for (GlassSlider slider : mSliders) {
            slider.applyTheme(p);
        }
        for (Pill pill : mPills) {
            pill.applyTheme(p);
        }
        for (EditText et : mInputs) {
            et.setTextColor(p.textPrimary);
            et.setHintTextColor(p.textMuted);
            et.setBackgroundDrawable(GlassSurface.forInset(p, GlassSurface.RADIUS_LARGE_CARD));
        }
        int divColor = dividerColor(p);
        for (View div : mDividers) {
            div.setBackgroundColor(divColor);
        }
    }

    void syncAllToggles() {
        for (ToggleBinding b : mToggleBindings) {
            boolean on = CarDeckSettings.getInt(activity, b.key, b.defaultValue) != 0;
            b.pill.setChecked(on, false);
        }
    }

    LinearLayout card() {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(24), dp(20), dp(24), dp(20));
        card.setBackgroundDrawable(glass(GlassSurface.RADIUS_LARGE_CARD));
        return card;
    }

    GlassSurface glass(int radiusPx) {
        GlassSurface surface = GlassSurface.forCard(palette, radiusPx);
        mGlassSurfaces.add(surface);
        return surface;
    }

    GlassSurface insetGlass(int radiusPx) {
        GlassSurface surface = GlassSurface.forInset(palette, radiusPx);
        mGlassSurfaces.add(surface);
        return surface;
    }

    View divider() {
        View v = new View(activity);
        v.setBackgroundColor(dividerColor(palette));
        mDividers.add(v);
        return v;
    }

    private static int dividerColor(CarDeckTheme.Palette p) {
        if (p == null) return 0x404A86B9;
        int c = p.cardStroke;
        return Color.argb(0x40, Color.red(c), Color.green(c), Color.blue(c));
    }

    TextView sectionTitle(String title) {
        TextView tv = primaryText(title, 24);
        tv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            tv.setLetterSpacing(0.02f); // ~0.5 px at 24 px title (#12, API 21+ guard)
        }
        return tv;
    }

    TextView primaryText(String value, int sizePx) {
        TextView v = text(value, sizePx, palette.textPrimary);
        mPrimaryTexts.add(v);
        return v;
    }

    TextView secondaryText(String value, int sizePx) {
        TextView v = text(value, sizePx, palette.textSecondary);
        mSecondaryTexts.add(v);
        return v;
    }

    TextView mutedText(String value, int sizePx) {
        TextView v = text(value, sizePx, palette.textMuted);
        mMutedTexts.add(v);
        return v;
    }

    TextView text(String value, int sizePx, int color) {
        TextView v = new TextView(activity);
        v.setText(value);
        v.setTextColor(color);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        v.setIncludeFontPadding(false);
        return v;
    }

    EditText input(String hint) {
        EditText et = new EditText(activity);
        et.setHint(hint);
        et.setTextColor(palette.textPrimary);
        et.setHintTextColor(palette.textMuted);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18);
        et.setSingleLine(true);
        et.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        et.setPadding(dp(18), dp(8), dp(18), dp(8));
        et.setBackgroundDrawable(GlassSurface.forInset(palette, GlassSurface.RADIUS_LARGE_CARD));
        et.setFocusableInTouchMode(false);
        et.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                EditText field = (EditText) v;
                field.setFocusableInTouchMode(true);
                field.requestFocus();
                ImeLayoutPolicy.logForContext(field.getContext(), "settings_input");
                InputMethodManager imm = (InputMethodManager) field.getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                }
            }
        });
        mInputs.add(et);
        return et;
    }

    TextView actionChip(String label) {
        TextView c = chip(label, false);
        c.setTextColor(palette.textPrimary);
        c.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(palette, false, 999f));
        mActionChips.add(c);
        return c;
    }

    TextView chip(String label, boolean selected) {
        TextView c = text(label, 18, selected ? Color.WHITE : palette.textSecondary);
        c.setGravity(Gravity.CENTER);
        c.setSingleLine(true);
        c.setEllipsize(TextUtils.TruncateAt.END);
        c.setPadding(dp(16), 0, dp(16), 0);
        styleSelectableChip(c, selected, palette);
        return c;
    }

    void styleSelectableChip(TextView chip, boolean selected, CarDeckTheme.Palette p) {
        if (chip == null || p == null) return;
        if (selected) {
            chip.setTextColor(Color.WHITE);
            chip.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 999f));
        } else {
            chip.setTextColor(p.textPrimary);
            chip.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 999f));
        }
    }

    void styleDangerChip(TextView chip, boolean armed, CarDeckTheme.Palette p) {
        if (chip == null || p == null) return;
        if (armed) {
            chip.setTextColor(Color.WHITE);
            chip.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, DANGER_CRIMSON, 999f));
        } else {
            chip.setTextColor(p.textPrimary);
            chip.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 999f));
        }
    }

    GradientDrawable roundRect(int fill, int radiusPx, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeColor != 0) {
            d.setStroke(dp(2), strokeColor);
        }
        return d;
    }

    /** Settings row with title, one-line hint, and Liquid Glass Pill switch. */
    LinearLayout toggleRow(String title, String hint, final String key, int def,
                           final Runnable after) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(18), dp(14));
        row.setBackgroundDrawable(insetGlass(GlassSurface.RADIUS_LARGE_CARD));

        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(primaryText(title, 20));
        if (hint != null && !hint.isEmpty()) {
            TextView hintView = secondaryText(hint, 14);
            hintView.setPadding(0, dp(4), 0, 0);
            texts.addView(hintView);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final Pill pill = new Pill(activity);
        pill.applyTheme(palette);
        pill.setChecked(CarDeckSettings.getInt(activity, key, def) != 0, false);
        pill.setOnToggle(new Pill.OnToggle() {
            @Override
            public void onToggle(boolean on) {
                CarDeckSettings.putInt(activity, key, on ? 1 : 0);
                Log.i(TAG, key + "=" + (on ? 1 : 0));
                if (after != null) {
                    after.run();
                }
            }
        });
        mPills.add(pill);
        mToggleBindings.add(new ToggleBinding(pill, key, def));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(dp(86), dp(42));
        pillLp.leftMargin = dp(12);
        row.addView(pill, pillLp);
        return row;
    }

    /** Custom toggle row where caller controls read/write behavior (e.g. radio/hotspot toggles). */
    LinearLayout customToggleRow(String title, String hint, Pill pill) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(18), dp(14));
        row.setBackgroundDrawable(insetGlass(GlassSurface.RADIUS_LARGE_CARD));

        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(primaryText(title, 20));
        if (hint != null && !hint.isEmpty()) {
            TextView hintView = secondaryText(hint, 14);
            hintView.setPadding(0, dp(4), 0, 0);
            texts.addView(hintView);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        pill.applyTheme(palette);
        mPills.add(pill);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(dp(86), dp(42));
        pillLp.leftMargin = dp(12);
        row.addView(pill, pillLp);
        return row;
    }

    /** Dropdown selection listener. */
    interface OnOptionSelected {
        void onSelected(int index);
    }

    /** Crisp vector down-chevron for dropdown triggers (consistent across API 19 and API 30). */
    private static final class ChevronView extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path mPath = new android.graphics.Path();

        ChevronView(Context context, int color) {
            super(context);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(2f);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
            mPaint.setStrokeJoin(Paint.Join.ROUND);
            mPaint.setColor(color);
        }

        void setColor(int color) {
            mPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float dx = w * 0.30f;
            float dy = h * 0.18f;
            mPath.reset();
            mPath.moveTo(cx - dx, cy - dy);
            mPath.lineTo(cx, cy + dy);
            mPath.lineTo(cx + dx, cy - dy);
            canvas.drawPath(mPath, mPaint);
        }
    }

    /** Tracks a Liquid Glass dropdown trigger and refreshes its theme colors live. */
    static final class DropdownTrigger {
        final LinearLayout container;
        final TextView valueView;
        final ChevronView chevronView;
        int selectedIndex;

        DropdownTrigger(LinearLayout container, TextView valueView, ChevronView chevronView) {
            this.container = container;
            this.valueView = valueView;
            this.chevronView = chevronView;
        }

        void setValue(String text, int index) {
            this.selectedIndex = index;
            valueView.setText(text);
        }

        void applyTheme(CarDeckTheme.Palette p) {
            if (p == null) return;
            valueView.setTextColor(p.textPrimary);
            chevronView.setColor(p.textSecondary);
            container.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 20));
        }
    }

    /**
     * Borderless-feeling inset row with title + optional hint on the left and a Liquid Glass
     * dropdown selector button on the right that opens an anchored Liquid Glass PopupWindow.
     */
    LinearLayout dropdownRow(String title, String hint, final String[] labels,
                             final DropdownTrigger[] outTrigger,
                             final OnOptionSelected listener) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(12), dp(16), dp(12));
        row.setBackgroundDrawable(insetGlass(GlassSurface.RADIUS_LARGE_CARD));

        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(primaryText(title, 20));
        if (hint != null && !hint.isEmpty()) {
            TextView hintView = secondaryText(hint, 14);
            hintView.setPadding(0, dp(4), 0, 0);
            texts.addView(hintView);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout triggerBox = new LinearLayout(activity);
        triggerBox.setOrientation(LinearLayout.HORIZONTAL);
        triggerBox.setGravity(Gravity.CENTER_VERTICAL);
        triggerBox.setPadding(dp(20), 0, dp(16), 0);
        triggerBox.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(palette, false, 20));
        triggerBox.setClickable(true);

        final TextView valueTv = text(labels.length > 0 ? labels[0] : "", 18, palette.textPrimary);
        valueTv.setSingleLine(true);
        valueTv.setEllipsize(TextUtils.TruncateAt.END);
        triggerBox.addView(valueTv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final ChevronView chevron = new ChevronView(activity, palette.textSecondary);
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        chevLp.leftMargin = dp(8);
        triggerBox.addView(chevron, chevLp);

        final DropdownTrigger trigger = new DropdownTrigger(triggerBox, valueTv, chevron);
        mDropdowns.add(trigger);
        if (outTrigger != null && outTrigger.length > 0) {
            outTrigger[0] = trigger;
        }

        triggerBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View anchor) {
                showDropdownPopup(anchor, labels, trigger, listener);
            }
        });

        LinearLayout.LayoutParams trigLp = new LinearLayout.LayoutParams(dp(220), dp(46));
        trigLp.leftMargin = dp(16);
        row.addView(triggerBox, trigLp);
        return row;
    }

    private void showDropdownPopup(View anchor, final String[] labels,
                                   final DropdownTrigger trigger,
                                   final OnOptionSelected listener) {
        if (labels == null || labels.length == 0) return;
        CarDeckTheme.Palette p = palette;
        int popupW = Math.max(dp(220), anchor.getWidth());

        LinearLayout menu = new LinearLayout(activity);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(dp(8), dp(8), dp(8), dp(8));

        final boolean scrollable = labels.length > 5;
        int itemHeight = dp(48);
        int itemGap = dp(6);
        int contentHeight = dp(16) + labels.length * itemHeight + Math.max(0, labels.length - 1) * itemGap;
        int maxHeight = dp(312);
        int popupHeight = scrollable ? Math.min(contentHeight, maxHeight) : ViewGroup.LayoutParams.WRAP_CONTENT;

        View popupContent;
        ScrollView scrollView = null;
        if (scrollable) {
            scrollView = new ScrollView(activity);
            scrollView.setVerticalScrollBarEnabled(true);
            scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            scrollView.setBackgroundDrawable(GlassSurface.forOverlay(p, GlassSurface.RADIUS_DIALOG));
            scrollView.addView(menu, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            popupContent = scrollView;
        } else {
            menu.setBackgroundDrawable(GlassSurface.forOverlay(p, GlassSurface.RADIUS_DIALOG));
            popupContent = menu;
        }

        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                popupContent, popupW, popupHeight, true);
        popup.setOutsideTouchable(true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));

        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean selected = (i == trigger.selectedIndex);
            LinearLayout item = new LinearLayout(activity);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(16), 0, dp(16), 0);
            item.setClickable(true);
            if (selected) {
                item.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 14));
            } else {
                item.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 14));
            }

            TextView labelTv = text(labels[i], 18, selected ? Color.WHITE : p.textPrimary);
            if (selected) {
                labelTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            }
            item.addView(labelTv, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (selected) {
                TextView check = text("\u2713", 18, Color.WHITE);
                item.addView(check, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    popup.dismiss();
                    trigger.setValue(labels[idx], idx);
                    if (listener != null) {
                        listener.onSelected(idx);
                    }
                }
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, itemHeight);
            if (i > 0) lp.topMargin = itemGap;
            menu.addView(item, lp);
        }

        popup.showAsDropDown(anchor, 0, dp(6));
        if (scrollView != null && trigger.selectedIndex > 2) {
            final ScrollView sv = scrollView;
            final int targetY = Math.max(0, (trigger.selectedIndex - 1) * (itemHeight + itemGap));
            sv.post(new Runnable() {
                @Override
                public void run() {
                    sv.scrollTo(0, targetY);
                }
            });
        }
    }

    /** Compact inline dropdown trigger (for dense two-column single-screen layouts). */
    DropdownTrigger compactDropdown(final String[] labels, final OnOptionSelected listener) {
        final LinearLayout triggerBox = new LinearLayout(activity);
        triggerBox.setOrientation(LinearLayout.HORIZONTAL);
        triggerBox.setGravity(Gravity.CENTER_VERTICAL);
        triggerBox.setPadding(dp(16), 0, dp(12), 0);
        triggerBox.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(palette, false, 18));
        triggerBox.setClickable(true);

        final TextView valueTv = text(labels.length > 0 ? labels[0] : "", 17, palette.textPrimary);
        valueTv.setSingleLine(true);
        valueTv.setEllipsize(TextUtils.TruncateAt.END);
        triggerBox.addView(valueTv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final ChevronView chevron = new ChevronView(activity, palette.textSecondary);
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        chevLp.leftMargin = dp(6);
        triggerBox.addView(chevron, chevLp);

        final DropdownTrigger trigger = new DropdownTrigger(triggerBox, valueTv, chevron);
        mDropdowns.add(trigger);
        triggerBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View anchor) {
                showDropdownPopup(anchor, labels, trigger, listener);
            }
        });
        return trigger;
    }

    /** Compact single-line toggle cell (label + smaller Pill switch) for dense layouts. */
    LinearLayout compactToggleCell(String title, final String key, int def, final Runnable after) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(6), dp(12), dp(6));
        row.setBackgroundDrawable(insetGlass(16));

        TextView label = primaryText(title, 16);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final Pill pill = new Pill(activity);
        pill.applyTheme(palette);
        pill.setChecked(CarDeckSettings.getInt(activity, key, def) != 0, false);
        pill.setOnToggle(new Pill.OnToggle() {
            @Override
            public void onToggle(boolean on) {
                CarDeckSettings.putInt(activity, key, on ? 1 : 0);
                Log.i(TAG, key + "=" + (on ? 1 : 0));
                if (after != null) {
                    after.run();
                }
            }
        });
        mPills.add(pill);
        mToggleBindings.add(new ToggleBinding(pill, key, def));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(dp(64), dp(32));
        pillLp.leftMargin = dp(8);
        row.addView(pill, pillLp);
        return row;
    }

    /** Flat left-title / right-dropdown setting row (no nested card border, separated by dividers). */
    LinearLayout flatDropdownRow(String title, final String[] labels,
                                 final DropdownTrigger[] outTrigger,
                                 final OnOptionSelected listener) {
        return flatDropdownRow(title, labels, dp(168), dp(38), 16, outTrigger, listener);
    }

    /** Flat left-title / right-dropdown row with configurable sizing for spacious tabs. */
    LinearLayout flatDropdownRow(String title, final String[] labels,
                                 int triggerWidthPx, int triggerHeightPx, int titleSizePx,
                                 final DropdownTrigger[] outTrigger,
                                 final OnOptionSelected listener) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = primaryText(title, titleSizePx);
        titleView.setSingleLine(true);
        row.addView(titleView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        DropdownTrigger trigger = compactDropdown(labels, listener);
        if (outTrigger != null && outTrigger.length > 0) {
            outTrigger[0] = trigger;
        }
        LinearLayout.LayoutParams trigLp = new LinearLayout.LayoutParams(triggerWidthPx, triggerHeightPx);
        trigLp.leftMargin = dp(12);
        row.addView(trigger.container, trigLp);
        return row;
    }

    /** Flat left-title / right-slider+value setting row (no nested card border). */
    LinearLayout flatSliderRow(String title, int min, int max, int initialValue,
                               final GlassSlider[] outSlider,
                               final TextView[] outValueView,
                               final GlassSlider.OnSlideListener listener) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = primaryText(title, 16);
        titleView.setSingleLine(true);
        row.addView(titleView, new LinearLayout.LayoutParams(dp(82),
                ViewGroup.LayoutParams.WRAP_CONTENT));

        GlassSlider slider = new GlassSlider(activity, min, max);
        slider.applyTheme(palette);
        slider.setValue(initialValue);
        slider.setOnSlideListener(listener);
        mSliders.add(slider);
        if (outSlider != null && outSlider.length > 0) {
            outSlider[0] = slider;
        }
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        sLp.leftMargin = dp(6);
        row.addView(slider, sLp);

        TextView valTv = secondaryText(String.valueOf(initialValue), 15);
        valTv.setSingleLine(true);
        valTv.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        if (outValueView != null && outValueView.length > 0) {
            outValueView[0] = valTv;
        }
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(dp(58),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        vLp.leftMargin = dp(6);
        row.addView(valTv, vLp);
        return row;
    }

    /** Flat left-title / right-Pill toggle row (no nested card border). */
    LinearLayout flatToggleRow(String title, final String key, int def, final Runnable after) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = primaryText(title, 16);
        label.setSingleLine(true);
        row.addView(label, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final Pill pill = new Pill(activity);
        pill.applyTheme(palette);
        pill.setChecked(CarDeckSettings.getInt(activity, key, def) != 0, false);
        pill.setOnToggle(new Pill.OnToggle() {
            @Override
            public void onToggle(boolean on) {
                CarDeckSettings.putInt(activity, key, on ? 1 : 0);
                Log.i(TAG, key + "=" + (on ? 1 : 0));
                if (after != null) {
                    after.run();
                }
            }
        });
        mPills.add(pill);
        mToggleBindings.add(new ToggleBinding(pill, key, def));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(dp(64), dp(32));
        pillLp.leftMargin = dp(8);
        row.addView(pill, pillLp);
        return row;
    }

    /** Flat left-title / right-Pill toggle row where the caller owns read/write behavior. */
    LinearLayout flatCustomToggleRow(String title, int titleSizePx, int pillWidthPx, int pillHeightPx,
                                     Pill pill) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = primaryText(title, titleSizePx);
        label.setSingleLine(true);
        row.addView(label, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        pill.applyTheme(palette);
        mPills.add(pill);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(pillWidthPx, pillHeightPx);
        pillLp.leftMargin = dp(12);
        row.addView(pill, pillLp);
        return row;
    }

    /** Liquid Glass confirmation dialog (translucent rounded window, no black square corners). */
    void showConfirmDialog(String title, String message, String confirmLabel, String cancelLabel,
                           final Runnable onConfirm, final Runnable onCancel) {
        final CarDeckTheme.Palette p = palette;
        final android.app.Dialog dialog = new android.app.Dialog(activity);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        }

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(28), dp(24), dp(28), dp(22));
        box.setBackgroundDrawable(GlassSurface.forOverlay(p, 24));
        box.setMinimumWidth(dp(520));

        TextView titleTv = text(title, 22, p.textPrimary);
        titleTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        box.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView msgTv = text(message, 17, p.textSecondary);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = dp(12);
        box.addView(msgTv, msgLp);

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);

        final boolean[] decided = {false};

        TextView cancelBtn = text(cancelLabel, 17, p.textPrimary);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(dp(22), 0, dp(22), 0);
        cancelBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 999f));
        cancelBtn.setClickable(true);
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                decided[0] = true;
                dialog.dismiss();
                if (onCancel != null) onCancel.run();
            }
        });
        actions.addView(cancelBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));

        TextView confirmBtn = text(confirmLabel, 17, Color.WHITE);
        confirmBtn.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        confirmBtn.setGravity(Gravity.CENTER);
        confirmBtn.setPadding(dp(24), 0, dp(24), 0);
        confirmBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 999f));
        confirmBtn.setClickable(true);
        confirmBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                decided[0] = true;
                dialog.dismiss();
                if (onConfirm != null) onConfirm.run();
            }
        });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        okLp.leftMargin = dp(12);
        actions.addView(confirmBtn, okLp);

        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(22);
        box.addView(actions, actLp);

        dialog.setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(android.content.DialogInterface d) {
                if (!decided[0] && onCancel != null) {
                    onCancel.run();
                }
            }
        });
        dialog.setContentView(box);
        dialog.show();
    }

    /** Liquid Glass single-choice dialog (e.g., USB vs Downloads destination picker). */
    android.app.Dialog showSingleChoiceDialog(String title, final String[] labels,
                                              int selectedIndex,
                                              final OnOptionSelected onSelect) {
        final CarDeckTheme.Palette p = palette;
        final android.app.Dialog dialog = new android.app.Dialog(activity);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        }

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(26), dp(22), dp(26), dp(20));
        box.setBackgroundDrawable(GlassSurface.forOverlay(p, 24));
        box.setMinimumWidth(dp(560));

        TextView titleTv = text(title, 22, p.textPrimary);
        titleTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        box.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean selected = (i == selectedIndex);
            LinearLayout item = new LinearLayout(activity);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(18), dp(12), dp(18), dp(12));
            item.setClickable(true);
            item.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, selected, 16));

            TextView labelTv = text(labels[i], 17, selected ? Color.WHITE : p.textPrimary);
            labelTv.setSingleLine(true);
            labelTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            if (selected) {
                labelTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            }
            item.addView(labelTv, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (selected) {
                TextView check = text("\u2713", 18, Color.WHITE);
                item.addView(check, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    if (onSelect != null) onSelect.onSelected(idx);
                }
            });
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) itemLp.topMargin = dp(8);
            list.addView(item, itemLp);
        }

        ScrollView sv = new ScrollView(activity);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listLp.topMargin = dp(14);
        box.addView(sv, listLp);

        LinearLayout footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        TextView cancelBtn = text("取消", 17, p.textPrimary);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(dp(24), 0, dp(24), 0);
        cancelBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 999f));
        cancelBtn.setClickable(true);
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        footer.addView(cancelBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));
        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footLp.topMargin = dp(16);
        box.addView(footer, footLp);

        dialog.setContentView(box);
        dialog.show();
        return dialog;
    }

    /**
     * CarDeck-style diagnostic export modal: landscape Liquid Glass dialog showing the local
     * one-time LAN download QR code on the left and saved path + download URL + action pills
     * (查看报告 / 复制路径 / 完成) on the right so everything fits cleanly in 1920x720.
     */
    android.app.Dialog showDiagnosticExportDialog(String title,
                                                  String savedSummary,
                                                  android.graphics.Bitmap qrBitmap,
                                                  String downloadUrl,
                                                  String scanHint,
                                                  final Runnable onViewReport,
                                                  final Runnable onCopyPath,
                                                  final Runnable onDismiss) {
        final CarDeckTheme.Palette p = palette;
        final android.app.Dialog dialog = new android.app.Dialog(activity);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        }

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(28), dp(22), dp(28), dp(22));
        box.setBackgroundDrawable(GlassSurface.forOverlay(p, 24));

        TextView titleTv = text(title, 22, p.textPrimary);
        titleTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        box.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setGravity(Gravity.CENTER_VERTICAL);

        if (qrBitmap != null) {
            LinearLayout qrFrame = new LinearLayout(activity);
            qrFrame.setOrientation(LinearLayout.VERTICAL);
            qrFrame.setGravity(Gravity.CENTER);
            qrFrame.setPadding(dp(10), dp(10), dp(10), dp(10));
            qrFrame.setBackgroundDrawable(roundRect(0xFFFFFFFF, dp(16), 0));

            android.widget.ImageView qrImg = new android.widget.ImageView(activity);
            qrImg.setImageBitmap(qrBitmap);
            qrImg.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            qrImg.setContentDescription(downloadUrl != null ? downloadUrl : title);
            qrFrame.addView(qrImg, new LinearLayout.LayoutParams(dp(208), dp(208)));

            LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            qrLp.rightMargin = dp(24);
            body.addView(qrFrame, qrLp);
        }

        LinearLayout info = new LinearLayout(activity);
        info.setOrientation(LinearLayout.VERTICAL);

        TextView savedTv = text(savedSummary, 16, p.textPrimary);
        savedTv.setLineSpacing(dp(4), 1f);
        info.addView(savedTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!TextUtils.isEmpty(scanHint)) {
            TextView hintTv = text(scanHint, 14, p.textSecondary);
            hintTv.setLineSpacing(dp(3), 1f);
            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hLp.topMargin = dp(12);
            info.addView(hintTv, hLp);
        }

        if (!TextUtils.isEmpty(downloadUrl)) {
            TextView urlTv = text(downloadUrl, 14, p.textPrimary);
            urlTv.setTypeface(Typeface.MONOSPACE);
            urlTv.setTextIsSelectable(true);
            urlTv.setPadding(dp(14), dp(10), dp(14), dp(10));
            urlTv.setBackgroundDrawable(GlassSurface.forInset(p, 14));
            LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            uLp.topMargin = dp(10);
            info.addView(urlTv, uLp);
        }

        body.addView(info, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = dp(16);
        box.addView(body, bodyLp);

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);

        if (onCopyPath != null) {
            TextView copyBtn = text("复制路径", 17, p.textPrimary);
            copyBtn.setGravity(Gravity.CENTER);
            copyBtn.setPadding(dp(22), 0, dp(22), 0);
            copyBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 999f));
            copyBtn.setClickable(true);
            copyBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onCopyPath.run();
                }
            });
            actions.addView(copyBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        }

        if (onViewReport != null) {
            TextView viewBtn = text("查看报告", 17, p.textPrimary);
            viewBtn.setGravity(Gravity.CENTER);
            viewBtn.setPadding(dp(22), 0, dp(22), 0);
            viewBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 999f));
            viewBtn.setClickable(true);
            viewBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onViewReport.run();
                }
            });
            LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
            vLp.leftMargin = dp(12);
            actions.addView(viewBtn, vLp);
        }

        TextView doneBtn = text("完成", 17, Color.WHITE);
        doneBtn.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        doneBtn.setGravity(Gravity.CENTER);
        doneBtn.setPadding(dp(26), 0, dp(26), 0);
        doneBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 999f));
        doneBtn.setClickable(true);
        doneBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        dLp.leftMargin = dp(12);
        actions.addView(doneBtn, dLp);

        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(20);
        box.addView(actions, actLp);

        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                if (onDismiss != null) onDismiss.run();
            }
        });
        dialog.setContentView(box);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(dp(qrBitmap != null ? 860 : 620),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        return dialog;
    }

    /** Scrollable monospace Liquid Glass modal for in-app diagnostic report preview (CarDeck style). */
    android.app.Dialog showReportPreviewDialog(String title, String copyHint, String previewText) {
        final CarDeckTheme.Palette p = palette;
        final android.app.Dialog dialog = new android.app.Dialog(activity);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        }

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(26), dp(20), dp(26), dp(18));
        box.setBackgroundDrawable(GlassSurface.forOverlay(p, 24));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = text(title, 22, p.textPrimary);
        titleTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        header.addView(titleTv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = text("关闭", 16, Color.WHITE);
        closeBtn.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setPadding(dp(22), 0, dp(22), 0);
        closeBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 999f));
        closeBtn.setClickable(true);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(closeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        box.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!TextUtils.isEmpty(copyHint)) {
            TextView hintTv = text(copyHint, 14, p.textSecondary);
            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hLp.topMargin = dp(8);
            box.addView(hintTv, hLp);
        }

        final ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setBackgroundDrawable(GlassSurface.forInset(p, 16));
        scroll.setClipToPadding(false);

        TextView bodyTv = text(previewText != null ? previewText : "", 13, p.textPrimary);
        bodyTv.setTypeface(Typeface.MONOSPACE);
        bodyTv.setLineSpacing(dp(3), 1f);
        bodyTv.setPadding(dp(16), dp(14), dp(16), dp(14));
        try {
            bodyTv.setTextIsSelectable(true);
        } catch (Throwable ignored) {
        }
        scroll.addView(bodyTv, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.post(new Runnable() {
            @Override
            public void run() {
                scroll.scrollTo(0, 0);
            }
        });

        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scLp.topMargin = dp(12);
        box.addView(scroll, scLp);

        dialog.setContentView(box);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(dp(1280), dp(600));
        }
        dialog.show();
        return dialog;
    }

    /** Key-value read-only info row inside a glass card. */
    LinearLayout kvRow(String label, TextView valueView) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.setBackgroundDrawable(insetGlass(GlassSurface.RADIUS_LARGE_CARD));

        TextView k = secondaryText(label, 17);
        row.addView(k, new LinearLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.WRAP_CONTENT));

        valueView.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        row.addView(valueView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** Borderless single-line key-value row for dense single-screen tabs (e.g., About). */
    LinearLayout flatKvRow(String label, TextView valueView) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView k = secondaryText(label, 16);
        k.setSingleLine(true);
        row.addView(k, new LinearLayout.LayoutParams(dp(128), ViewGroup.LayoutParams.WRAP_CONTENT));

        valueView.setSingleLine(true);
        valueView.setEllipsize(TextUtils.TruncateAt.END);
        valueView.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        vLp.leftMargin = dp(12);
        row.addView(valueView, vLp);
        return row;
    }

    LinearLayout.LayoutParams topMargin(int height, int marginTop) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height);
        lp.topMargin = dp(marginTop);
        return lp;
    }

    void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    /**
     * Advanced Glass HUD Switch (#7):
     * ON = accent gradient track + inner radial glow + white thumb with 1 px top white highlight;
     * OFF = dark glass gradient track + 1 px white 20% border + grey-white thumb.
     * Zero per-frame allocations.
     */
    static final class Pill extends View {

        interface OnToggle {
            void onToggle(boolean on);
        }

        private static final float[] TRACK_STOPS = {0f, 0.5f, 1f};
        private static final float[] GLOW_STOPS = {0f, 0.55f, 1f};

        private final Paint mOffTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mOnTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mOnGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mOffRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mOnRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mKnobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mKnobHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mKnobRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final RectF mKnobRect = new RectF();
        private final int[] mOffColors = new int[3];
        private final int[] mGlowColors = new int[3];

        private boolean mOn;
        private float mPos;
        private OnToggle mListener;
        private int mAccent = 0xFF4A86B9;
        private int mAccentBright = 0xFF76A4CA;
        private int mCardStroke = 0x8C4A86B9;
        private boolean mNight = true;
        private float mLastW = -1f;
        private float mLastH = -1f;
        private boolean mShadersDirty = true;

        Pill(Context context) {
            super(context);
            setClickable(true);
            mOffTrackPaint.setStyle(Paint.Style.FILL);
            mOnTrackPaint.setStyle(Paint.Style.FILL);
            mOnGlowPaint.setStyle(Paint.Style.FILL);
            mOffRimPaint.setStyle(Paint.Style.STROKE);
            mOffRimPaint.setStrokeWidth(1.0f);
            mOffRimPaint.setColor(0x33FFFFFF); // 1 px white 20% (#7)
            mOnRimPaint.setStyle(Paint.Style.STROKE);
            mOnRimPaint.setStrokeWidth(1.5f);
            mKnobPaint.setStyle(Paint.Style.FILL);
            mKnobHighlightPaint.setStyle(Paint.Style.STROKE);
            mKnobHighlightPaint.setStrokeWidth(1.0f);
            mKnobHighlightPaint.setColor(0xE6FFFFFF);
            mKnobRimPaint.setStyle(Paint.Style.STROKE);
            mKnobRimPaint.setStrokeWidth(1.0f);
            mKnobRimPaint.setColor(0x33FFFFFF);
        }

        void applyTheme(CarDeckTheme.Palette p) {
            if (p == null) return;
            mAccent = p.accent;
            mAccentBright = p.accentBright;
            mCardStroke = p.cardStroke;
            mNight = p.night;
            mOnRimPaint.setColor(Color.argb(0x99,
                    Color.red(mAccentBright), Color.green(mAccentBright), Color.blue(mAccentBright)));
            mShadersDirty = true;
            invalidate();
        }

        void setOnToggle(OnToggle listener) {
            mListener = listener;
        }

        boolean isChecked() {
            return mOn;
        }

        void setChecked(boolean on, boolean animate) {
            mOn = on;
            float target = on ? 1f : 0f;
            if (!animate) {
                mPos = target;
                invalidate();
                return;
            }
            android.animation.ValueAnimator animator =
                    android.animation.ValueAnimator.ofFloat(mPos, target);
            animator.setDuration(160);
            animator.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(android.animation.ValueAnimator animation) {
                    mPos = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
            animator.start();
        }

        private void ensureShaders(float w, float h) {
            if (!mShadersDirty && Math.abs(w - mLastW) <= 0.5f && Math.abs(h - mLastH) <= 0.5f) {
                return;
            }
            mLastW = w;
            mLastH = h;
            mShadersDirty = false;

            mOffColors[0] = 0x26FFFFFF;
            mOffColors[1] = 0x24000000;
            mOffColors[2] = 0x45000000;
            mOffTrackPaint.setShader(new LinearGradient(
                    0f, 0f, 0f, h, mOffColors, TRACK_STOPS, Shader.TileMode.CLAMP));

            mOnTrackPaint.setShader(new LinearGradient(
                    0f, 0f, w, h, mAccentBright, mAccent, Shader.TileMode.CLAMP));

            int r = Color.red(mAccentBright);
            int g = Color.green(mAccentBright);
            int b = Color.blue(mAccentBright);
            mGlowColors[0] = Color.argb(0x66, r, g, b);
            mGlowColors[1] = Color.argb(0x24, r, g, b);
            mGlowColors[2] = Color.argb(0x00, r, g, b);
            mOnGlowPaint.setShader(new android.graphics.RadialGradient(
                    w * 0.5f, h * 0.5f, Math.max(1f, w * 0.55f), mGlowColors, GLOW_STOPS,
                    Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;
            ensureShaders(w, h);

            float radius = h / 2f;
            mRect.set(1.0f, 1.0f, w - 1.0f, h - 1.0f);

            // OFF dark glass base track
            canvas.drawRoundRect(mRect, radius, radius, mOffTrackPaint);

            // ON accent gradient track + soft inner radial glow blended by mPos
            if (mPos > 0.01f) {
                int alpha = Math.round(255f * mPos);
                mOnTrackPaint.setAlpha(alpha);
                canvas.drawRoundRect(mRect, radius, radius, mOnTrackPaint);
                mOnGlowPaint.setAlpha(alpha);
                canvas.drawRoundRect(mRect, radius, radius, mOnGlowPaint);
            }

            // Border: OFF = 1 px white 20%, ON = accentBright 60%
            if (mPos < 0.99f) {
                mOffRimPaint.setAlpha(Math.round(0x33 * (1f - mPos)));
                canvas.drawRoundRect(mRect, Math.max(0f, radius - 0.5f), Math.max(0f, radius - 0.5f), mOffRimPaint);
            }
            if (mPos > 0.01f) {
                mOnRimPaint.setAlpha(Math.round(0x99 * mPos));
                canvas.drawRoundRect(mRect, Math.max(0f, radius - 0.75f), Math.max(0f, radius - 0.75f), mOnRimPaint);
            }

            // Circular thumb, the same knob as the component-library switches.
            float pad = Math.max(3f, h * 0.14f);
            float knob = Math.max(8f, h - pad * 2f);
            float travel = Math.max(0f, w - pad * 2f - knob);
            float cx = pad + knob * 0.5f + mPos * travel;
            float cy = h * 0.5f;
            float kr = knob * 0.5f;

            mKnobPaint.setColor(blendArgb(0xFFE8EEF4, 0xFFFFFFFF, mPos));
            canvas.drawCircle(cx, cy + 0.6f, kr, mKnobRimPaint);
            canvas.drawCircle(cx, cy, kr, mKnobPaint);
        }

        private static int blendArgb(int c0, int c1, float t) {
            float f = Math.max(0f, Math.min(1f, t));
            int a = Math.round(Color.alpha(c0) + (Color.alpha(c1) - Color.alpha(c0)) * f);
            int r = Math.round(Color.red(c0) + (Color.red(c1) - Color.red(c0)) * f);
            int g = Math.round(Color.green(c0) + (Color.green(c1) - Color.green(c0)) * f);
            int b = Math.round(Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * f);
            return Color.argb(a, r, g, b);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_UP && isEnabled()) {
                performClick();
            }
            return true;
        }

        @Override
        public boolean performClick() {
            mOn = !mOn;
            setChecked(mOn, true);
            if (mListener != null) {
                mListener.onToggle(mOn);
            }
            return true;
        }
    }

    /**
     * Advanced Glass HUD horizontal slider (#8):
     * 0..10 bottom short tick marks, accent gradient filled segment + 8 px radial end glow,
     * and luminous knob (dark core + 2 px accentBright ring + bright white center dot).
     * Zero per-frame allocations in {@link #onDraw(Canvas)}, strictly API 19 compatible.
     */
    static final class GlassSlider extends View {

        interface OnSlideListener {
            void onValueChanged(int value, boolean fromUser);
            void onStopTracking(int value);
        }

        private static final float[] GLOW_STOPS = {0f, 0.5f, 1f};

        private final int mMin;
        private final int mMax;
        private int mValue;
        private boolean mDragging;
        private OnSlideListener mListener;

        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mTrackRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mTrackRect = new RectF();
        private final RectF mFillRect = new RectF();
        private final int[] mGlowColors = new int[3];

        private int mAccent = 0xFF4A86B9;
        private int mAccentBright = 0xFF76A4CA;
        private int mMarkerInactive = 0x42FFFFFF;
        private int mCardStroke = 0x8C4A86B9;
        private float mLastW = -1f;
        private float mLastH = -1f;
        private boolean mShadersDirty = true;

        GlassSlider(Context context, int min, int max) {
            super(context);
            mMin = Math.min(min, max);
            mMax = Math.max(min, max);
            mValue = mMin;
            setClickable(true);
            mTrackRimPaint.setStyle(Paint.Style.STROKE);
            mTrackRimPaint.setStrokeWidth(1.0f);
            mTickPaint.setStyle(Paint.Style.STROKE);
            mTickPaint.setStrokeWidth(1.2f);
            mGlowPaint.setStyle(Paint.Style.FILL);
            mThumbCorePaint.setStyle(Paint.Style.FILL);
            mThumbCorePaint.setColor(0xCC0D141E);
            mThumbDotPaint.setStyle(Paint.Style.FILL);
            mThumbDotPaint.setColor(0xFFFFFFFF);
            mThumbRimPaint.setStyle(Paint.Style.STROKE);
            mThumbRimPaint.setStrokeWidth(2.0f);
            mThumbRimPaint.setColor(mAccentBright);
        }

        void applyTheme(CarDeckTheme.Palette p) {
            if (p == null) return;
            mAccent = p.accent;
            mAccentBright = p.accentBright;
            mMarkerInactive = p.markerInactive;
            mCardStroke = p.cardStroke;
            mThumbRimPaint.setColor(mAccentBright);
            mShadersDirty = true;
            invalidate();
        }

        void setOnSlideListener(OnSlideListener listener) {
            mListener = listener;
        }

        int getValue() {
            return mValue;
        }

        void setValue(int value) {
            int clamped = Math.max(mMin, Math.min(mMax, value));
            if (clamped != mValue) {
                mValue = clamped;
                invalidate();
            }
        }

        private void ensureShaders(float w, float h) {
            if (!mShadersDirty && Math.abs(w - mLastW) <= 0.5f && Math.abs(h - mLastH) <= 0.5f) {
                return;
            }
            mLastW = w;
            mLastH = h;
            mShadersDirty = false;
            mTrackPaint.setColor(mMarkerInactive);
            mTrackRimPaint.setColor(Color.argb(0x4D,
                    Color.red(mAccent), Color.green(mAccent), Color.blue(mAccent)));
            mFillPaint.setShader(new LinearGradient(
                    0f, 0f, Math.max(1f, w), 0f,
                    mAccent, mAccentBright, Shader.TileMode.CLAMP));
            int r = Color.red(mAccentBright);
            int g = Color.green(mAccentBright);
            int b = Color.blue(mAccentBright);
            mGlowColors[0] = Color.argb(0x78, r, g, b);
            mGlowColors[1] = Color.argb(0x2E, r, g, b);
            mGlowColors[2] = Color.argb(0x00, r, g, b);
            mGlowPaint.setShader(new android.graphics.RadialGradient(
                    0f, 0f, 12f, mGlowColors, GLOW_STOPS, Shader.TileMode.CLAMP));
        }

        private float thumbHalfW() {
            return 17f;
        }

        private float valueToX(float w) {
            float halfW = thumbHalfW();
            float usable = Math.max(1f, w - halfW * 2f);
            float frac = mMax > mMin ? (float) (mValue - mMin) / (float) (mMax - mMin) : 0f;
            return halfW + frac * usable;
        }

        private int xToValue(float x) {
            float w = getWidth();
            float halfW = thumbHalfW();
            float usable = Math.max(1f, w - halfW * 2f);
            float frac = Math.max(0f, Math.min(1f, (x - halfW) / usable));
            return mMin + Math.round(frac * (mMax - mMin));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;
            ensureShaders(w, h);

            float halfW = thumbHalfW();
            float cy = h * 0.44f;
            float trackH = 10f;
            float trackR = trackH * 0.5f;
            float trackL = halfW - 4f;
            float trackRgt = w - halfW + 4f;
            float span = Math.max(1f, trackRgt - trackL);

            // Glass track
            mTrackRect.set(trackL, cy - trackR, trackRgt, cy + trackR);
            canvas.drawRoundRect(mTrackRect, trackR, trackR, mTrackPaint);
            canvas.drawRoundRect(mTrackRect, trackR, trackR, mTrackRimPaint);

            // 0..10 short tick marks along bottom of track (#8)
            float thumbCx = valueToX(w);
            float tickTop = cy + trackR + 3.5f;
            float tickBot = Math.min(h - 1f, tickTop + 4.5f);
            if (tickBot > tickTop) {
                int tickCount = (mMax - mMin >= 1 && mMax - mMin <= 10) ? (mMax - mMin) : 10;
                for (int i = 0; i <= tickCount; i++) {
                    float tx = trackL + (span * i) / tickCount;
                    mTickPaint.setColor(tx <= thumbCx + 0.5f ? mAccentBright : 0x45FFFFFF);
                    canvas.drawLine(tx, tickTop, tx, tickBot, mTickPaint);
                }
            }

            // Accent gradient progress fill
            float fillRight = Math.max(trackL + trackH, Math.min(trackRgt, thumbCx));
            mFillRect.set(trackL, cy - trackR, fillRight, cy + trackR);
            canvas.drawRoundRect(mFillRect, trackR, trackR, mFillPaint);

            // White circular thumb with a soft accent halo, matching the HUD sliders.
            float glowR = Math.min(14f, Math.min(cy, h - cy));
            if (glowR > 2f) {
                canvas.save();
                canvas.translate(thumbCx, cy);
                canvas.drawCircle(0f, 0f, glowR, mGlowPaint);
                canvas.restore();
            }
            float thumbR = Math.min(mDragging ? 11f : 9.5f, Math.max(4f, cy - 1f));
            mThumbCorePaint.setColor(0xFFFFFFFF);
            mThumbRimPaint.setStrokeWidth(1.5f);
            canvas.drawCircle(thumbCx, cy, thumbR, mThumbCorePaint);
            canvas.drawCircle(thumbCx, cy, thumbR, mThumbRimPaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (!isEnabled()) return false;
            int action = event.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    mDragging = true;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    updateFromTouch(event.getX());
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    updateFromTouch(event.getX());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    updateFromTouch(event.getX());
                    mDragging = false;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    invalidate();
                    if (mListener != null) {
                        mListener.onStopTracking(mValue);
                    }
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        private void updateFromTouch(float x) {
            int next = xToValue(x);
            if (next != mValue) {
                mValue = next;
                invalidate();
                if (mListener != null) {
                    mListener.onValueChanged(mValue, true);
                }
            }
        }
    }
}
