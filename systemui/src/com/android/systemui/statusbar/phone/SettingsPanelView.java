package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.util.AttributeSet;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.android.systemui.R;
import com.android.systemui.glass.Frost;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * Root of {@code layout/quick_settings.xml}.
 *
 * <p>Composes the panel the way the factory {@code setting.xml} does: a brightness strip on
 * top of the scrollable quick settings grid. The rest of the panel (header, notification rows)
 * is owned by the status bar window in the next pass.
 */
public class SettingsPanelView extends FrameLayout {
    private static final String TAG = "CarDeck.SettingsPanel";

    private QuickSettingsModel mModel;
    private BrightnessController mBrightness;

    public SettingsPanelView(Context context) {
        this(context, null);
    }

    public SettingsPanelView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        setBackground(GlassSurface.forHud(CarDeckTheme.current(getContext()),
                GlassSurface.RADIUS_LARGE_CARD));
        Frost.bindAll(this);
        QuickSettingsContainerView container =
                (QuickSettingsContainerView) findViewById(R.id.quick_settings_container);
        if (container != null) {
            mModel = new QuickSettingsModel(getContext(), container);
            Log.i(TAG, "model built with " + container.getChildCount() + " tiles");
        } else {
            Log.w(TAG, "quick_settings_container missing");
        }
        composeBrightnessStrip();
    }

    private void composeBrightnessStrip() {
        QuickSettingsScrollView scroll = null;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof QuickSettingsScrollView) {
                scroll = (QuickSettingsScrollView) child;
                break;
            }
        }
        if (scroll == null) {
            Log.w(TAG, "quick settings scroll view missing, brightness strip skipped");
            return;
        }

        View brightness = LayoutInflater.from(getContext())
                .inflate(R.layout.normal_brightness, this, false);
        removeView(scroll);

        LinearLayout root = new LinearLayout(getContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(brightness, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        mBrightness = new BrightnessController(getContext(), brightness);
        Log.i(TAG, "brightness strip composed");
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        Frost.applyTheme(this, CarDeckTheme.current(getContext()));
        if (mModel != null) {
            mModel.attach();
        }
        if (mBrightness != null) {
            mBrightness.attach();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mModel != null) {
            mModel.detach();
        }
        if (mBrightness != null) {
            mBrightness.detach();
        }
        super.onDetachedFromWindow();
    }

    public QuickSettingsModel getModel() {
        return mModel;
    }
}
