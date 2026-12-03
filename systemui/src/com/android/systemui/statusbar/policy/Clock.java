package com.android.systemui.statusbar.policy;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.widget.TextView;

import com.android.systemui.R;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Status bar clock. Mirrors the factory behaviour: 12/24h follows
 * {@code Settings.System.TIME_12_24}, seconds are not shown, and the label refreshes on
 * {@code ACTION_TIME_TICK} / time zone or time changes.
 */
public class Clock extends TextView {
    private static final String TAG = "CarDeck.Clock";
    private static volatile Typeface sMediumTypeface;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Date mDate = new Date();
    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent != null ? intent.getAction() : null;
            if (Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                    || Intent.ACTION_LOCALE_CHANGED.equals(action)) {
                mFormatDirty = true;
            }
            updateClock();
        }
    };
    private final ContentObserver mFormatObserver = new ContentObserver(mHandler) {
        @Override
        public void onChange(boolean selfChange) {
            mFormatDirty = true;
            updateClock();
        }
    };
    private SimpleDateFormat mFormat;
    private boolean mFormatDirty = true;
    private String mLastText;
    private boolean mRegistered;

    public Clock(Context context) {
        this(context, null);
    }

    public Clock(Context context, AttributeSet attrs) {
        super(context, attrs);
        // CarDeck design system: caption type scale on the primary text colour.
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                getResources().getDimensionPixelSize(R.dimen.cardeck_text_caption));
        setTextColor(getResources().getColor(R.color.cardeck_text_primary));
        Typeface tf = sMediumTypeface;
        if (tf == null) {
            tf = Typeface.create("sans-serif-medium", Typeface.NORMAL);
            sMediumTypeface = tf;
        }
        setTypeface(tf);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!mRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_TIME_TICK);
            filter.addAction(Intent.ACTION_TIME_CHANGED);
            filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            filter.addAction(Intent.ACTION_LOCALE_CHANGED);
            com.android.systemui.core.perf.MainThreadAndObservers.registerReceiverSafe(
                    getContext(), mReceiver, filter);
            com.android.systemui.core.perf.MainThreadAndObservers.registerObserverSafe(
                    getContext(), Settings.System.getUriFor(Settings.System.TIME_12_24),
                    false, mFormatObserver);
            mRegistered = true;
        }
        mFormatDirty = true;
        updateClock();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mRegistered) {
            com.android.systemui.core.perf.MainThreadAndObservers.unregisterReceiverSafe(
                    getContext(), mReceiver);
            com.android.systemui.core.perf.MainThreadAndObservers.unregisterObserverSafe(
                    getContext(), mFormatObserver);
            mRegistered = false;
        }
        super.onDetachedFromWindow();
    }

    private void updateClock() {
        if (mFormat == null || mFormatDirty) {
            mFormat = buildFormat();
            mFormatDirty = false;
        }
        mDate.setTime(System.currentTimeMillis());
        String formatted = mFormat.format(mDate);
        if (!formatted.equals(mLastText)) {
            mLastText = formatted;
            setText(formatted);
        }
    }

    private SimpleDateFormat buildFormat() {
        String value = null;
        try {
            value = Settings.System.getString(getContext().getContentResolver(),
                    Settings.System.TIME_12_24);
        } catch (Throwable ignored) {
            // provider unavailable in early boot
        }
        String pattern = TextUtils.isEmpty(value)
                ? "HH:mm"
                : ("12".equals(value) ? "h:mm" : "HH:mm");
        SimpleDateFormat sdf = new SimpleDateFormat(pattern, Locale.getDefault());
        sdf.setTimeZone(TimeZone.getDefault());
        return sdf;
    }
}
