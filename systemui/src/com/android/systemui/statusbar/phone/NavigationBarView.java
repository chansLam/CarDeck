package com.android.systemui.statusbar.phone;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import com.android.systemui.ChooseMapActivity;
import com.android.systemui.R;
import com.android.systemui.bridge.InputBridge;
import com.android.systemui.car.CarAppLauncher;
import com.android.systemui.car.CarApps;
import com.android.systemui.car.CarPackages;
import com.android.systemui.statusbar.policy.DeadZone;
import com.android.systemui.statusbar.policy.KeyButtonView;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * Root of {@code layout/navigation_bar.xml}.
 *
 * <p>Rotation mapping follows the factory exactly: {@code mRotatedViews[0]=mRotatedViews[2]=
 * mRotatedViews[3]=rot90}, {@code [1]=rot0}. A car panel reports rotation 0 even though it is
 * physically landscape, so the factory picks <b>rot90</b> — the 80 px vertical rail on the left
 * with map / music / FM / phone / home slots. The 3-key {@code rot0} strip is only for rotation 1.
 *
 * <p>Rail slots reuse the factory intents (navi_app switch for the map, wecarnews for FM,
 * com.wt.music for music, launcherWT for home) with a graceful fallback when the target app is
 * not installed (AVD).
 */
public class NavigationBarView extends LinearLayout {
    private static final String TAG = "CarDeck.NavBarView";

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            try {
                getContext().sendBroadcast(new Intent(CarPackages.SPEECH + ".action.RECEIVE_EXIT_SPEECH")
                        .setPackage(CarPackages.SPEECH)
                        .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY));
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "Speech overlay dismissal unavailable", unavailable);
            }
        }
        return super.onInterceptTouchEvent(event);
    }

    // StatusBarManager disable bits (API 19 values)
    public static final int DISABLE_HOME = 0x00200000;
    public static final int DISABLE_RECENT = 0x01000000;
    public static final int DISABLE_BACK = 0x00400000;
    public static final int DISABLE_SEARCH = 0x02000000;

    /** SystemUiVisibility bits the factory reacts to (API 19 values). */
    private static final int FLAG_LOW_PROFILE = 0x00000001;
    private static final int FLAG_HIDE_NAVIGATION = 0x00000002;

    private final View[] mRotatedViews = new View[4];
    private View mCurrentView;
    private BarTransitions mBarTransitions;
    private DeadZone mDeadZone;
    private boolean mSlippery;
    private boolean mVertical;
    private RailController mRail;
    private GlassSurface mStripGlass;

    private ImageView mMapButton;
    private ImageView mMusicButton;
    private ImageView mFmButton;
    private ImageView mHomeButton;
    private ImageView mPhoneButton;

    public NavigationBarView(Context context) {
        this(context, null);
    }

    public NavigationBarView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        // Factory mapping: index 0/2/3 share the vertical rail, index 1 is the 3-key strip.
        mRotatedViews[0] = findViewById(R.id.rot90);
        mRotatedViews[1] = findViewById(R.id.rot0);
        mRotatedViews[2] = findViewById(R.id.rot90);
        mRotatedViews[3] = findViewById(R.id.rot90);
        mBarTransitions = new BarTransitions(this);
        reorient();
        setOnSystemUiVisibilityChangeListener(new OnSystemUiVisibilityChangeListener() {
            @Override
            public void onSystemUiVisibilityChange(int visibility) {
                applySystemUiVisibility(visibility);
            }
        });
        Log.i(TAG, "inflated: swDp=" + getResources().getConfiguration().smallestScreenWidthDp
                + " wDp=" + getResources().getConfiguration().screenWidthDp
                + " rail=" + (mRotatedViews[0] != null)
                + " strip=" + (mRotatedViews[1] != null));
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mRail != null) {
            mRail.unbind();
        }
        super.onDetachedFromWindow();
    }

    private int getDisplayRotation() {
        WindowManager wm = (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            return 0;
        }
        Display display = wm.getDefaultDisplay();
        return display == null ? 0 : display.getRotation();
    }

    /** Factory {@code NavigationBarView.reorient()}: show the view for the current rotation. */
    public void reorient() {
        int rot = getDisplayRotation() & 3;
        for (View view : mRotatedViews) {
            if (view != null) {
                view.setVisibility(GONE);
            }
        }
        View target = mRotatedViews[rot];
        if (target == null) {
            target = mRotatedViews[1];
        }
        if (target != null) {
            target.setVisibility(VISIBLE);
        }
        mCurrentView = target;
        mVertical = target == mRotatedViews[0];
        bindCurrentView();
        Log.i(TAG, "reorient rot=" + rot + " vertical=" + mVertical);
    }

    private void bindCurrentView() {
        if (mCurrentView == null) {
            return;
        }
        if (mVertical) {
            // The frosted plate lives on cardeck_rail_plate (RailController); root stays clear.
            setBackgroundColor(android.graphics.Color.TRANSPARENT);
        } else {
            // Translucent glass strip with a top hairline, updated to the active theme.
            CarDeckTheme.Palette palette = CarDeckTheme.current(getContext());
            if (mStripGlass == null) {
                mStripGlass = GlassSurface.forStrip(palette, GlassSurface.EDGE_TOP);
            } else {
                mStripGlass.applyTheme(palette);
            }
            setBackgroundDrawable(mStripGlass);
        }

        mDeadZone = (DeadZone) mCurrentView.findViewById(R.id.deadzone);
        if (mDeadZone != null) {
            mDeadZone.setVisibility(mSlippery ? VISIBLE : GONE);
        }

        if (mVertical) {
            // User-managed rail: the factory five fixed slots are replaced by the editable
            // sidebar (bottom = app list, above = added apps, "+" while there is room).
            LinearLayout plate = (LinearLayout) mCurrentView.findViewById(R.id.cardeck_rail_plate);
            if (plate != null) {
                if (mRail == null) {
                    mRail = new RailController(getContext());
                }
                mRail.bind(plate);
            }
            com.android.systemui.Diag.data(getContext(), "RAIL.view",
                    "vertical=" + mVertical + " rot=" + getDisplayRotation()
                            + " plate=" + (plate != null)
                            + " children=" + (plate == null ? 0 : plate.getChildCount()));
            wireKeys(mCurrentView);
            return;
        }
        com.android.systemui.Diag.data(getContext(), "RAIL.view",
                "vertical=" + mVertical + " rot=" + getDisplayRotation() + " plate=false");

        mMapButton = (ImageView) mCurrentView.findViewById(R.id.img_map);
        mMusicButton = (ImageView) mCurrentView.findViewById(R.id.img_music);
        mFmButton = (ImageView) mCurrentView.findViewById(R.id.img_fm);
        mHomeButton = (ImageView) mCurrentView.findViewById(R.id.img_home);
        mPhoneButton = (ImageView) mCurrentView.findViewById(R.id.img_phone);

        if (mMapButton != null) {
            mMapButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    openMap();
                }
            });
        }
        if (mMusicButton != null) {
            mMusicButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    openMusic();
                }
            });
        }
        if (mFmButton != null) {
            mFmButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    openFm();
                }
            });
        }
        if (mHomeButton != null) {
            mHomeButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    goHome();
                }
            });
        }
        if (mPhoneButton != null) {
            mPhoneButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    openPhone();
                }
            });
        }

        wireKeys(mCurrentView);
    }

    // ------------------------------------------------------------------ rail slots

    private void openMap() {
        int naviApp = Settings.System.getInt(getContext().getContentResolver(), "navi_app", -1);
        if (naviApp == 0) {
            if (CarAppLauncher.launch(getContext(), CarApps.RAIL_NAVI_AMAP, "navigationbar")) {
                Log.i(TAG, "rail map launched (amap)");
            }
        } else if (naviApp == 1) {
            if (CarAppLauncher.launch(getContext(), CarApps.RAIL_NAVI_TENCENT, "navigationbar")) {
                Log.i(TAG, "rail map launched (tencent)");
            }
        } else {
            Intent intent = new Intent();
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.setComponent(new ComponentName(getContext(), ChooseMapActivity.class));
            try {
                getContext().startActivity(intent);
            } catch (Throwable t) {
                Log.w(TAG, "openMap(choose) failed: " + t);
            }
        }
    }

    private void openMusic() {
        CarAppLauncher.launch(getContext(), CarApps.RAIL_MUSIC, "navigationbar");
    }

    private void openFm() {
        CarAppLauncher.launch(getContext(), CarApps.RAIL_RADIO, "navigationbar");
    }

    private void goHome() {
        CarAppLauncher.launchHome(getContext());
    }

    private void openPhone() {
        try {
            Intent intent = new Intent(Intent.ACTION_DIAL);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "openPhone failed: " + t);
            toast("未安装电话应用");
        }
    }

    private void toast(String message) {
        Toast.makeText(getContext(), message, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ key strip

    private void wireKeys(View root) {
        KeyButtonView recent = (KeyButtonView) root.findViewById(R.id.recent_apps);
        if (recent != null) {
            recent.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    // Factory: PhoneStatusBar.toggleRecentApps()
                    inject(android.view.KeyEvent.KEYCODE_APP_SWITCH);
                }
            });
            recent.setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    inject(android.view.KeyEvent.KEYCODE_MENU);
                    return true;
                }
            });
        }
        KeyButtonView home = (KeyButtonView) root.findViewById(R.id.home);
        if (home != null) {
            home.setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    inject(android.view.KeyEvent.KEYCODE_SEARCH);
                    return true;
                }
            });
        }
    }

    private void inject(int keyCode) {
        long now = android.os.SystemClock.uptimeMillis();
        InputBridge.injectKeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode, 0, now, 0);
        InputBridge.injectKeyEvent(android.view.KeyEvent.ACTION_UP, keyCode, 0, now, 0);
    }

    // ------------------------------------------------------------------ state

    public void applySystemUiVisibility(int visibility) {
        boolean hidden = (visibility & FLAG_HIDE_NAVIGATION) != 0;
        boolean lowProfile = (visibility & FLAG_LOW_PROFILE) != 0;
        setVisibility(hidden ? GONE : VISIBLE);
        setAlpha(lowProfile ? 0.5f : 1f);
    }

    public BarTransitions getBarTransitions() {
        return mBarTransitions;
    }

    public void setDisabledFlags(int flags) {
        if (mCurrentView == null) {
            return;
        }
        setKeyEnabled((KeyButtonView) mCurrentView.findViewById(R.id.back),
                (flags & DISABLE_BACK) == 0);
        setKeyEnabled((KeyButtonView) mCurrentView.findViewById(R.id.home),
                (flags & DISABLE_HOME) == 0);
        setKeyEnabled((KeyButtonView) mCurrentView.findViewById(R.id.recent_apps),
                (flags & DISABLE_RECENT) == 0);
    }

    private void setKeyEnabled(KeyButtonView key, boolean enabled) {
        if (key == null) {
            return;
        }
        key.setEnabled(enabled);
        key.setAlpha(enabled ? 1f : 0.3f);
    }

    public void setSlippery(boolean slippery) {
        mSlippery = slippery;
        if (mCurrentView == null) {
            return;
        }
        float alpha = slippery ? 0.5f : 0.7f;
        setQuiescentAlpha((KeyButtonView) mCurrentView.findViewById(R.id.home), alpha);
        setQuiescentAlpha((KeyButtonView) mCurrentView.findViewById(R.id.back), alpha);
        setQuiescentAlpha((KeyButtonView) mCurrentView.findViewById(R.id.recent_apps), alpha);
        setQuiescentAlpha((KeyButtonView) mCurrentView.findViewById(R.id.menu), alpha);
        if (mDeadZone != null) {
            mDeadZone.setVisibility(slippery ? VISIBLE : GONE);
        }
    }

    private void setQuiescentAlpha(KeyButtonView key, float alpha) {
        if (key != null) {
            key.setQuiescentAlpha(alpha, true);
        }
    }

    public void notifyScreenOn(boolean screenOn) {
        View navButtons = mCurrentView == null ? null : mCurrentView.findViewById(R.id.nav_buttons);
        if (navButtons != null) {
            navButtons.setVisibility(screenOn ? VISIBLE : INVISIBLE);
        }
        View lightsOut = mCurrentView == null ? null : mCurrentView.findViewById(R.id.lights_out);
        if (lightsOut != null) {
            lightsOut.setVisibility(screenOn ? GONE : VISIBLE);
        }
    }

    public void setBarMode(int mode, boolean animate) {
        if (mBarTransitions != null) {
            mBarTransitions.setMode(mode, animate);
        }
    }

    public boolean isVertical() {
        return mVertical;
    }

    public boolean isSlippery() {
        return mSlippery;
    }
}
