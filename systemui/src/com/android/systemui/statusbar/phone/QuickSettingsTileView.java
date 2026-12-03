package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.content.Intent;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.android.systemui.R;

/**
 * One quick settings cell (factory {@code quick_settings_tile.xml}).
 *
 * <p>Hosts an arbitrary tile content layout, exposes the standard {@code @id/image} and
 * {@code @id/text} children and forwards clicks to the model.
 */
public class QuickSettingsTileView extends FrameLayout {
    private View mContentView;
    private ImageView mImage;
    private TextView mText;

    public QuickSettingsTileView(Context context) {
        this(context, null);
    }

    public QuickSettingsTileView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public QuickSettingsTileView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        setClickable(true);
        setFocusable(true);
    }

    public void setContentView(int layoutResId) {
        setContentView(LayoutInflater.from(getContext()).inflate(layoutResId, this, false));
    }

    public void setContentView(View content) {
        removeAllViews();
        mContentView = content;
        addView(content, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        mImage = (ImageView) content.findViewById(R.id.image);
        mText = (TextView) content.findViewById(R.id.text);
    }

    public ImageView getImageView() {
        return mImage;
    }

    public TextView getTextView() {
        return mText;
    }

    public void setImageResource(int resId) {
        if (mImage != null) {
            mImage.setImageResource(resId);
        }
    }

    public void setLabel(CharSequence label) {
        if (mText != null) {
            mText.setText(label);
        }
    }

    /** Applies advanced glass HUD tile styling (#5): active = accentSoft + 2 px gradient border + accent icon + glow. */
    public void applyTileState(boolean active, com.android.systemui.ui.CarDeckTheme.Palette palette) {
        com.android.systemui.ui.CarDeckTheme.Palette p = palette != null
                ? palette : com.android.systemui.ui.CarDeckTheme.current(getContext());
        setBackground(com.android.systemui.glass.Frost.tileDrawable(p, active, 16f));
        if (mImage != null) {
            mImage.setColorFilter(active ? p.accentBright : p.textPrimary,
                    android.graphics.PorterDuff.Mode.SRC_IN);
        }
        if (mText != null) {
            mText.setTextColor(active ? p.textPrimary : p.textSecondary);
        }
    }

    public void setTileClickIntent(final Intent intent) {
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    getContext().startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Throwable ignored) {
                    // no activity for this intent on the panel
                }
            }
        });
    }
}
