package com.android.systemui.statusbar.phone;

import android.app.ActivityManager;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.android.systemui.R;
import com.android.systemui.car.AppCatalog;
import com.android.systemui.car.CarApp;
import com.android.systemui.car.CarAppLauncher;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * User-editable CarPlay sidebar: the bottom slot always returns to the app list, the slots above
 * it are whatever the driver added through the "+" picker. Empty by default, capped at
 * {@link #MAX_APPS} (the cap hides the plus), drag to reorder, long-press to remove.
 *
 * <p>State lives in {@code Settings.System} because the rail window is re-inflated on every
 * re-attach (and the SystemUI process may be restarted independently of the launcher).
 */
public final class RailController {
    private static final String TAG = "CarDeck.Rail";

    private static final String KEY_APPS = "cardeck_rail_apps";
    private static final String KEY_ACTIVE = "cardeck_rail_active_pkg";
    private static final String KEY_HOME_FOREGROUND = "cardeck_home_foreground";
    /** Five slots stay comfortable in the 720 px column; the cap also hides the plus. */
    public static final int MAX_APPS = 5;
    /** Frosted capsule width (px) centered inside the 144 px left rail column. */
    public static final int PLATE_WIDTH_PX = 116;
    /** Individual icon slot size (px). */
    public static final int SLOT_SIZE_PX = 84;
    /** Vertical margin (px) above and below the floating capsule. */
    public static final int PLATE_VERTICAL_INSET_PX = 10;

    private final Context mContext;
    private final android.os.Handler mMainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private LinearLayout mPlate;
    private final List<String> mPkgs = new ArrayList<>();
    private String mActivePkg;
    private Dialog mDialog;
    private int mPickerGen;
    private boolean mPickerLoading;
    private SettingsObserver mObserver;
    private CarDeckTheme.Watcher mThemeWatcher;
    private GlassSurface mPlateGlass;

    public RailController(Context context) {
        mContext = context;
    }

    // ------------------------------------------------------------------ build

    public void bind(LinearLayout plate) {
        bind(plate, true);
    }

    /** Hosts that already propagate theme changes can share their existing observer. */
    public void bind(LinearLayout plate, boolean watchTheme) {
        mPlate = plate;
        stylePlate(plate);
        loadState();
        render();
        observeApps();
        if (watchTheme) {
            startThemeWatcher();
        }
        mPlate.post(new Runnable() {
            @Override
            public void run() {
                if (mPlate != null) {
                    Log.i(TAG, "plate laid out " + mPlate.getWidth() + "x" + mPlate.getHeight());
                }
            }
        });
    }

    /** Re-reads {@code cardeck_rail_apps} and {@code cardeck_rail_active_pkg} and refreshes UI if changed. */
    public void refresh() {
        if (mPlate == null) {
            return;
        }
        String beforeApps = String.valueOf(mPkgs);
        String beforeActive = mActivePkg;
        loadState();
        boolean appsChanged = !beforeApps.equals(String.valueOf(mPkgs));
        boolean activeChanged = beforeActive == null ? mActivePkg != null : !beforeActive.equals(mActivePkg);
        if (appsChanged) {
            render();
        } else if (activeChanged) {
            updateActiveHighlight();
        }
    }

    /** Returns an immutable snapshot of the pinned package names. */
    public List<String> getPinnedPackages() {
        return new ArrayList<>(mPkgs);
    }

    /** Returns the currently active package name, or {@code null}. */
    public String getActivePackage() {
        return mActivePkg;
    }

    /** Updates the rail glass capsule tint and stroke live when theme/day-night changes. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.current(mContext);
        if (mPlateGlass != null) {
            mPlateGlass.applyTheme(p);
        }
        if (mPlate != null) {
            for (int i = 0; i < mPlate.getChildCount(); i++) {
                View child = mPlate.getChildAt(i);
                if (child instanceof ImageView) {
                    Object tag = child.getTag();
                    boolean active = tag instanceof String && tag.equals(mActivePkg);
                    tintSlotBackground(child, active, p);
                }
            }
            mPlate.invalidate();
        }
    }

    /**
     * Borderless sidebar icon slot styling: transparent at rest, luminous HUD accent tile
     * (accentSoft fill + 2 px vertical accent gradient border + soft inner radial glow + 1 px inner
     * white highlight) when active, glass hover tint when pressed, keeping the resource ID stub
     * intact for Robolectric tests where drawables are {@link ColorDrawable}.
     */
    private void tintSlotBackground(View slot, boolean active, CarDeckTheme.Palette palette) {
        if (slot == null) {
            return;
        }
        Drawable bg = slot.getBackground();
        if (bg instanceof android.graphics.drawable.GradientDrawable
                || bg instanceof GlassSurface
                || bg instanceof android.graphics.drawable.StateListDrawable) {
            CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.current(mContext);
            android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
            if (active) {
                sld.addState(new int[]{android.R.attr.state_pressed},
                        GlassSurface.forTile(p, true, true, dp(20)));
                sld.addState(new int[]{},
                        GlassSurface.forTile(p, true, false, dp(20)));
            } else {
                sld.addState(new int[]{android.R.attr.state_pressed},
                        GlassSurface.forTile(p, false, true, dp(20)));
                sld.addState(new int[]{}, new ColorDrawable(0x00000000));
            }
            slot.setBackgroundDrawable(sld);
        }
    }

    /** Releases the Settings observer and any open picker dialog when the rail is detached. */
    public void unbind() {
        dismissPicker();
        if (mThemeWatcher != null) {
            mThemeWatcher.stop();
            mThemeWatcher = null;
        }
        if (mObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(mContext, mObserver);
            mObserver = null;
        }
        mPlateGlass = null;
        mPlate = null;
    }

    /** Floating capsule centred inside the 144 px left rail column (144 + 1776 = 1920). */
    private void stylePlate(LinearLayout plate) {
        int vInset = dp(PLATE_VERTICAL_INSET_PX);
        android.widget.FrameLayout.LayoutParams params =
                new android.widget.FrameLayout.LayoutParams(dp(PLATE_WIDTH_PX),
                        ViewGroup.LayoutParams.MATCH_PARENT);
        params.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
        params.topMargin = vInset;
        params.bottomMargin = vInset;
        plate.setLayoutParams(params);
        mPlateGlass = GlassSurface.forCapsule(CarDeckTheme.current(mContext), dp(36));
        plate.setBackgroundDrawable(mPlateGlass);
        plate.setOrientation(LinearLayout.VERTICAL);
        plate.setGravity(Gravity.CENTER_HORIZONTAL);
        plate.setPadding(0, 0, 0, 0);
    }

    private void startThemeWatcher() {
        if (mThemeWatcher != null) {
            return;
        }
        mThemeWatcher = CarDeckTheme.watch(mContext,
                new android.os.Handler(android.os.Looper.getMainLooper()),
                new Runnable() {
                    @Override
                    public void run() {
                        applyTheme(CarDeckTheme.current(mContext));
                    }
                });
        mThemeWatcher.start();
    }

    private void render() {
        if (mPlate == null) {
            return;
        }
        mPlate.removeAllViews();
        CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        int count = Math.min(mPkgs.size(), MAX_APPS);
        for (int i = 0; i < count; i++) {
            mPlate.addView(weightSpacer());
            mPlate.addView(buildAppSlot(mPkgs.get(i), palette));
        }
        if (count < MAX_APPS) {
            mPlate.addView(weightSpacer());
            mPlate.addView(buildAddSlot(palette));
        }
        mPlate.addView(weightSpacer());
        Log.i(TAG, "rail rendered: " + count + "/" + MAX_APPS + " apps=" + mPkgs);
    }

    /** Equal-weight gap: n slots + n+1 gaps spread the slots evenly over the whole column. */
    private View weightSpacer() {
        View spacer = new View(mContext);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1f));
        return spacer;
    }

    private LinearLayout.LayoutParams slotParams() {
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(dp(SLOT_SIZE_PX), dp(SLOT_SIZE_PX));
        params.gravity = Gravity.CENTER_HORIZONTAL;
        return params;
    }

    private void styleSlot(ImageView slot, CarDeckTheme.Palette palette) {
        slot.setLayoutParams(slotParams());
        slot.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        slot.setPadding(dp(6), dp(6), dp(6), dp(6));
        try {
            slot.setBackgroundResource(R.drawable.cardeck_rail_slot);
        } catch (Throwable ignored) {
        }
        tintSlotBackground(slot, false, palette);
        slot.setClickable(true);
    }

    private View buildAppSlot(String pkg, CarDeckTheme.Palette palette) {
        ImageView slot = new ImageView(mContext);
        styleSlot(slot, palette);
        PackageManager pm = mContext.getPackageManager();
        ApplicationInfo info = null;
        String appLabel = pkg;
        Drawable pmIcon = null;
        try {
            info = pm.getApplicationInfo(pkg, 0);
            appLabel = AppCatalog.sanitizeLabel(pm.getApplicationLabel(info), pkg);
        } catch (Throwable ignored) {
        }
        // Explicit OEM artwork wins, so avoid decoding a package icon that would be discarded.
        if (info != null && com.android.systemui.car.OemAppIcons.iconResFor(pkg) == 0) {
            try {
                pmIcon = pm.getApplicationIcon(info);
            } catch (Throwable ignored) {
            }
        }
        slot.setImageDrawable(com.android.systemui.car.OemAppIcons.resolve(
                mContext, pkg, appLabel, pmIcon));
        slot.setTag(pkg);
        slot.setContentDescription(appLabel);
        if (pkg.equals(mActivePkg)) {
            try {
                slot.setBackgroundResource(R.drawable.cardeck_rail_slot_active);
            } catch (Throwable ignored) {
            }
            tintSlotBackground(slot, true, palette);
        }
        attachGestures(slot, pkg);
        return slot;
    }

    private View buildAddSlot(CarDeckTheme.Palette palette) {
        ImageView slot = new ImageView(mContext);
        styleSlot(slot, palette);
        try {
            slot.setImageResource(R.drawable.cardeck_rail_plus);
        } catch (Throwable ignored) {
        }
        slot.setContentDescription("添加应用");
        slot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPicker();
            }
        });
        return slot;
    }

    // ------------------------------------------------------------------ gestures

    /**
     * Click launches, vertical movement past the slop drags, a 480 ms hold opens the replace/remove
     * picker for that slot.
     *
     * <p>Drag only <b>translates</b> the slot while the finger is down: removing and re-adding the
     * touch target mid-gesture makes {@code ViewRootImpl} send ACTION_CANCEL and drops the drag.
     * The order is committed on ACTION_UP, after the gesture has ended.
     */
    private void attachGestures(final ImageView slot, final String pkg) {
        final int slop = ViewConfiguration.get(mContext).getScaledTouchSlop() * 2;
        slot.setOnTouchListener(new View.OnTouchListener() {
            private float downY;
            private boolean dragging;
            private boolean longPressed;

            private final Runnable longPress = new Runnable() {
                @Override
                public void run() {
                    if (!dragging) {
                        longPressed = true;
                        showPickerForReplace(pkg);
                    }
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = event.getRawY();
                        dragging = false;
                        longPressed = false;
                        v.setPressed(true);
                        v.postDelayed(longPress, 480);
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = event.getRawY() - downY;
                        if (!dragging && Math.abs(dy) > slop) {
                            dragging = true;
                            v.removeCallbacks(longPress);
                            v.bringToFront();
                            v.setAlpha(0.95f);
                            v.setScaleX(1.08f);
                            v.setScaleY(1.08f);
                        }
                        if (dragging) {
                            v.setTranslationY(dy);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        v.removeCallbacks(longPress);
                        boolean wasDragging = dragging;
                        dragging = false;
                        v.setAlpha(1f);
                        v.setScaleX(1f);
                        v.setScaleY(1f);
                        v.setTranslationY(0f);
                        v.setPressed(false);
                        if (wasDragging) {
                            dropAt(pkg, event.getRawY());
                        } else if (!longPressed && event.getActionMasked() == MotionEvent.ACTION_UP) {
                            launch(pkg);
                        }
                        return true;
                    }
                    default:
                        return false;
                }
            }
        });
    }

    /** Counts how many other slots sit above {@code rawY}, then moves the package there. */
    private void dropAt(String pkg, float rawY) {
        if (mPlate == null) {
            return;
        }
        int appCount = Math.min(mPkgs.size(), MAX_APPS);
        int index = 0;
        for (int i = 0; i < mPlate.getChildCount(); i++) {
            View child = mPlate.getChildAt(i);
            Object tag = child.getTag();
            if (!(tag instanceof String) || pkg.equals(tag)) {
                continue;
            }
            if (index >= appCount) {
                break;
            }
            int[] location = new int[2];
            child.getLocationInWindow(location);
            if (rawY > location[1] + child.getHeight() / 2) {
                index++;
            }
        }
        if (!mPkgs.remove(pkg)) {
            return;
        }
        if (index > mPkgs.size()) {
            index = mPkgs.size();
        }
        mPkgs.add(index, pkg);
        saveApps();
        render();
        Log.i(TAG, "rail dropped " + pkg + " at " + index + " -> " + mPkgs);
    }

    // ------------------------------------------------------------------ add / remove

    private void removePackage(String pkg) {
        if (!mPkgs.remove(pkg)) {
            return;
        }
        if (pkg.equals(mActivePkg)) {
            mActivePkg = null;
            putString(KEY_ACTIVE, "");
        }
        saveApps();
        render();
        Toast.makeText(mContext, "已移除 " + label(pkg), Toast.LENGTH_SHORT).show();
    }

    private void addPackage(String pkg) {
        if (mPkgs.contains(pkg) || mPkgs.size() >= MAX_APPS) {
            return;
        }
        mPkgs.add(pkg);
        saveApps();
        render();
        Toast.makeText(mContext, "已添加 " + label(pkg), Toast.LENGTH_SHORT).show();
    }

    private void replacePackage(String oldPkg, String newPkg) {
        if (oldPkg == null || newPkg == null || oldPkg.equals(newPkg) || mPkgs.contains(newPkg)) {
            return;
        }
        int idx = mPkgs.indexOf(oldPkg);
        if (idx < 0) {
            return;
        }
        mPkgs.set(idx, newPkg);
        if (oldPkg.equals(mActivePkg)) {
            mActivePkg = newPkg;
            putString(KEY_ACTIVE, newPkg);
        }
        saveApps();
        render();
        Toast.makeText(mContext, "已更换为 " + label(newPkg), Toast.LENGTH_SHORT).show();
    }

    private void showPicker() {
        showPickerDialog(null);
    }

    private void showPickerForReplace(String replacePkg) {
        showPickerDialog(replacePkg);
    }

    private void showPickerDialog(final String replacePkg) {
        if ((mDialog != null && mDialog.isShowing()) || mPickerLoading) {
            return;
        }
        mPickerLoading = true;
        final int gen = ++mPickerGen;
        final Set<String> pinnedSnapshot = new HashSet<String>(mPkgs);
        com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                final List<Candidate> loaded = loadCandidates(pinnedSnapshot);
                final String replaceLabel = replacePkg != null ? label(replacePkg) : null;
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != mPickerGen) {
                            return;
                        }
                        mPickerLoading = false;
                        if (mPlate == null) {
                            return;
                        }
                        if (mContext instanceof android.app.Activity
                                && ((android.app.Activity) mContext).isFinishing()) {
                            return;
                        }
                        presentPickerDialog(replacePkg, replaceLabel, loaded);
                    }
                });
            }
        });
    }

    private void presentPickerDialog(final String replacePkg, final String replaceLabel,
            final List<Candidate> candidates) {
        if (mDialog != null && mDialog.isShowing()) {
            return;
        }
        final boolean isReplace = replacePkg != null;
        final String resolvedLabel = replaceLabel != null ? replaceLabel : replacePkg;
        final CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        LinearLayout root = new LinearLayout(mContext);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundDrawable(GlassSurface.forDialog(palette, dp(GlassSurface.RADIUS_DIALOG)));

        TextView title = new TextView(mContext);
        title.setText(isReplace ? "更换侧栏应用（" + resolvedLabel + "）" : "添加应用到侧栏");
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 28);
        title.setTextColor(palette.textPrimary);
        title.setPadding(dp(24), dp(18), dp(24), dp(6));
        root.addView(title);

        TextView hint = new TextView(mContext);
        if (isReplace) {
            hint.setText(candidates.isEmpty() ? "没有其他可更换的应用" :
                    "点击下方应用替换当前槽位，或点击下方按钮移除");
        } else {
            hint.setText(candidates.isEmpty() ? "没有可添加的应用" :
                    "长按侧栏图标可更换或移除，拖动可排序（最多 " + MAX_APPS + " 个）");
        }
        hint.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 20);
        hint.setTextColor(palette.textSecondary);
        hint.setPadding(dp(24), 0, dp(24), dp(10));
        root.addView(hint);

        if (isReplace) {
            TextView removeBtn = new TextView(mContext);
            removeBtn.setText("移除此应用（" + resolvedLabel + "）");
            removeBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 22);
            removeBtn.setTextColor(CarDeckTheme.SEMANTIC_DANGER);
            removeBtn.setGravity(Gravity.CENTER);
            removeBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(palette, false, dp(24)));
            LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
            btnParams.leftMargin = dp(24);
            btnParams.rightMargin = dp(24);
            btnParams.bottomMargin = dp(10);
            removeBtn.setLayoutParams(btnParams);
            removeBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismissPicker();
                    removePackage(replacePkg);
                }
            });
            root.addView(removeBtn);
        }

        if (!candidates.isEmpty()) {
            ListView list = new ListView(mContext);
            list.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(340)));
            list.setDivider(null);
            list.setSelector(new ColorDrawable(0x00000000));
            list.setAdapter(new PickerAdapter(candidates));
            list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(android.widget.AdapterView<?> parent, View view, int position,
                        long id) {
                    if (position < 0 || position >= candidates.size()) {
                        return;
                    }
                    String pkg = candidates.get(position).pkg;
                    dismissPicker();
                    if (isReplace) {
                        replacePackage(replacePkg, pkg);
                    } else {
                        addPackage(pkg);
                    }
                }
            });
            root.addView(list);
        }

        mDialog = new Dialog(mContext, R.style.wt_VolumeTheme) {
            @Override
            public boolean onTouchEvent(MotionEvent event) {
                if (isShowing() && event.getAction() == MotionEvent.ACTION_OUTSIDE) {
                    dismiss();
                    return true;
                }
                return false;
            }
        };
        mDialog.setContentView(root);
        Window window = mDialog.getWindow();
        // Same plate family as the HUDs: 720 px wide, top-centred, shared 20 px radius.
        window.setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        window.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        window.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams params = window.getAttributes();
        params.format = android.graphics.PixelFormat.TRANSLUCENT;
        params.width = HudMetrics.HUD_WIDTH;
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        // Inside an Activity (HomeActivity desktop rail), use a normal attached dialog window so
        // no system overlay window type is required; keep type 2010 only for non-Activity contexts.
        if (!(mContext instanceof android.app.Activity)) {
            params.token = null;
            params.type = WindowManager.LayoutParams.TYPE_SYSTEM_ERROR;
        }
        params.y = HudMetrics.HUD_TOP;
        window.setAttributes(params);
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        try {
            mDialog.show();
            HudMetrics.animateIn(mDialog.getWindow().getDecorView());
        } catch (Throwable t) {
            Log.w(TAG, "show picker dialog failed: " + t);
            return;
        }
        com.android.systemui.Diag.data(mContext, "PANEL RAILPICKER",
                "mode=" + (isReplace ? "replace" : "add")
                        + " w=" + HudMetrics.HUD_WIDTH + " h=wrap x="
                        + HudMetrics.centeredX(mContext, HudMetrics.HUD_WIDTH)
                        + " y=" + HudMetrics.HUD_TOP + " radius=20");
    }

    private void dismissPicker() {
        mPickerGen++;
        mPickerLoading = false;
        if (mDialog != null) {
            try {
                if (mDialog.isShowing()) {
                    mDialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
            mDialog = null;
        }
    }

    private List<Candidate> loadCandidates(Set<String> pinned) {
        // Share the exact same unfiltered launchable app catalog and sanitized labels as DesktopApps.
        List<CarApp> apps = com.android.systemui.car.AppCatalog.loadLaunchableApps(mContext, null);
        List<Candidate> out = new ArrayList<>(apps.size());
        for (CarApp app : apps) {
            if (pinned.contains(app.pkg)) {
                continue;
            }
            Drawable icon = app.iconDrawable != null ? app.iconDrawable : iconFor(app);
            out.add(new Candidate(app.pkg, app.label, icon, true));
        }
        return out;
    }

    private final class PickerAdapter extends BaseAdapter {
        private final List<Candidate> mItems;

        PickerAdapter(List<Candidate> items) {
            mItems = items;
        }

        @Override
        public int getCount() {
            return mItems.size();
        }

        @Override
        public Object getItem(int position) {
            return mItems.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            if (convertView instanceof LinearLayout) {
                row = (LinearLayout) convertView;
            } else {
                row = new LinearLayout(mContext);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(24), dp(10), dp(24), dp(10));
                CarDeckTheme.Palette p = CarDeckTheme.current(mContext);
                row.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, dp(18)));
                ImageView icon = new ImageView(mContext);
                icon.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
                icon.setId(android.R.id.icon);
                row.addView(icon);
                LinearLayout texts = new LinearLayout(mContext);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams textsParams = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                textsParams.leftMargin = dp(16);
                texts.setLayoutParams(textsParams);
                TextView label = new TextView(mContext);
                label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 24);
                label.setTextColor(p.textPrimary);
                label.setId(android.R.id.title);
                texts.addView(label);
                TextView tag = new TextView(mContext);
                tag.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 18);
                tag.setTextColor(p.textSecondary);
                tag.setId(android.R.id.text1);
                texts.addView(tag);
                row.addView(texts);
            }
            Candidate item = mItems.get(position);
            ImageView icon = (ImageView) row.findViewById(android.R.id.icon);
            icon.setImageDrawable(item.icon);
            TextView label = (TextView) row.findViewById(android.R.id.title);
            label.setText(item.label);
            TextView tag = (TextView) row.findViewById(android.R.id.text1);
            tag.setText(item.installed ? "已安装" : "未安装");
            return row;
        }
    }

    private static final class Candidate {
        final String pkg;
        final String label;
        final Drawable icon;
        final boolean installed;

        Candidate(String pkg, String label, Drawable icon, boolean installed) {
            this.pkg = pkg;
            this.label = label;
            this.icon = icon;
            this.installed = installed;
        }
    }

    /**
     * Recomputes the active slot highlight purely from live foreground state:
     * <ul>
     *   <li>If {@code cardeck_home_foreground == 1}, Home is in the foreground so no pinned app is
     *       highlighted (and any stale {@code cardeck_rail_active_pkg} is cleared).</li>
     *   <li>Otherwise queries {@link ActivityManager#getRunningTasks(int)} for the top task;
     *       if the platform reports a top package, highlights it only when it is in {@link #mPkgs}
     *       and clears any stale {@code cardeck_rail_active_pkg} if it is not.</li>
     *   <li>Only when {@code cardeck_home_foreground == 0} AND {@code getRunningTasks(1)} is empty
     *       (e.g. restricted sandbox or unit tests without ShadowActivityManager tasks) does it
     *       honor a non-empty {@code cardeck_rail_active_pkg} that belongs to {@link #mPkgs}.</li>
     * </ul>
     */
    public void recomputeActiveFromForeground() {
        int homeFg = com.android.systemui.ui.CarDeckSettings.getInt(mContext, KEY_HOME_FOREGROUND, 0);
        String resolved = resolveForegroundActivePkg(homeFg);
        String prev = mActivePkg;
        mActivePkg = resolved;

        String stored = getString(KEY_ACTIVE);
        String desiredStored = resolved == null ? "" : resolved;
        if (!desiredStored.equals(stored == null ? "" : stored)) {
            putString(KEY_ACTIVE, desiredStored);
        }
        boolean changed = prev == null ? mActivePkg != null : !prev.equals(mActivePkg);
        if (changed) {
            updateActiveHighlight();
            if (mPlate != null) {
                mPlate.invalidate();
            }
        }
        String logPkg = mActivePkg == null ? "none" : mActivePkg;
        Log.i(TAG, "RAIL.active pkg=" + logPkg + " home_foreground=" + homeFg);
        com.android.systemui.Diag.data(mContext, "RAIL.active",
                "pkg=" + logPkg + " home_foreground=" + homeFg);
    }

    private String resolveForegroundActivePkg(int homeFg) {
        if (homeFg != 0) {
            return null;
        }
        String topPkg = queryTopForegroundPackage();
        if (topPkg != null && !topPkg.isEmpty()) {
            if (topPkg.equals(mContext.getPackageName())) {
                return null;
            }
            return mPkgs.contains(topPkg) ? topPkg : null;
        }
        // Fallback when ActivityManager returns no running tasks (e.g. restricted/test env):
        // only highlight if cardeck_rail_active_pkg is explicitly set AND pinned.
        String stored = getString(KEY_ACTIVE);
        if (stored != null && !stored.isEmpty() && mPkgs.contains(stored)) {
            return stored;
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private String queryTopForegroundPackage() {
        try {
            ActivityManager am = (ActivityManager) mContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return null;
            }
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks != null && !tasks.isEmpty()) {
                ActivityManager.RunningTaskInfo top = tasks.get(0);
                ComponentName cn = top != null ? top.topActivity : null;
                if (cn != null && cn.getPackageName() != null) {
                    return cn.getPackageName();
                }
            }
        } catch (Throwable ignored) {
            // Fall through to null when GET_TASKS is unavailable.
        }
        return null;
    }

    // ------------------------------------------------------------------ launch

    private void launch(String pkg) {
        boolean ok = CarAppLauncher.launch(mContext, pkg, null, label(pkg), "rail");
        if (!ok) {
            return;
        }
        // Do NOT write sticky cardeck_rail_active_pkg on click — active highlight is strictly derived
        // from live foreground state via recomputeActiveFromForeground().
        recomputeActiveFromForeground();
    }

    private void updateActiveHighlight() {
        if (mPlate == null) {
            return;
        }
        CarDeckTheme.Palette p = CarDeckTheme.current(mContext);
        for (int i = 0; i < mPlate.getChildCount(); i++) {
            View child = mPlate.getChildAt(i);
            Object tag = child.getTag();
            if (tag instanceof String) {
                boolean active = tag.equals(mActivePkg);
                child.setBackgroundResource(active
                        ? R.drawable.cardeck_rail_slot_active : R.drawable.cardeck_rail_slot);
                tintSlotBackground(child, active, p);
            }
        }
    }

    private Drawable appIcon(String pkg) {
        return appIcon(pkg, label(pkg));
    }

    private Drawable appIcon(String pkg, String appLabel) {
        Drawable pmIcon = null;
        try {
            pmIcon = mContext.getPackageManager().getApplicationIcon(pkg);
        } catch (Throwable ignored) {
            pmIcon = null;
        }
        return com.android.systemui.car.OemAppIcons.resolve(mContext, pkg, appLabel, pmIcon);
    }

    /**
     * Reference rail is monochrome line art plus one accent; factory app icons are colourful, so
     * flatten them to neutral light grey (luminance + offset) keeping the shape but dropping the hue.
     */
    private static Drawable monochrome(Drawable d) {
        if (d == null) return null;
        try {
            Drawable m = d.mutate();
            m.setColorFilter(new android.graphics.ColorMatrixColorFilter(new float[]{
                    0.30f, 0.59f, 0.11f, 0f, 122f,
                    0.30f, 0.59f, 0.11f, 0f, 128f,
                    0.30f, 0.59f, 0.11f, 0f, 138f,
                    0f, 0f, 0f, 1f, 0f}));
            return m;
        } catch (Throwable t) {
            return d;
        }
    }

    private Drawable iconFor(CarApp app) {
        if (app.iconDrawable != null
                && !com.android.systemui.car.OemAppIcons.isDefaultActivityIcon(mContext, app.iconDrawable)) {
            return app.iconDrawable;
        }
        if (app.icon != 0) {
            try {
                Drawable d = mContext.getResources().getDrawable(app.icon);
                if (d != null && !com.android.systemui.car.OemAppIcons.isDefaultActivityIcon(mContext, d)) {
                    return d;
                }
            } catch (Throwable ignored) {
                // fall through to the package icon
            }
        }
        return appIcon(app.pkg, app.label);
    }

    private String label(String pkg) {
        try {
            PackageManager pm = mContext.getPackageManager();
            CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            return com.android.systemui.car.AppCatalog.sanitizeLabel(label, pkg);
        } catch (Throwable t) {
            return pkg;
        }
    }

    private boolean installed(String pkg) {
        try {
            mContext.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ state

    /**
     * The desktop settings page edits {@code cardeck_rail_apps} straight through
     * {@code Settings.System}, which the rail window itself never sees. Watch the key so a change
     * made there re-renders the plate instead of waiting for the next re-attach.
     */
    private void observeApps() {
        if (mObserver != null) {
            return;
        }
        try {
            mObserver = new SettingsObserver();
            com.android.systemui.ui.CarDeckSettings.registerObserver(mContext, KEY_APPS, mObserver);
            com.android.systemui.ui.CarDeckSettings.registerObserver(mContext, KEY_ACTIVE, mObserver);
            com.android.systemui.ui.CarDeckSettings.registerObserver(mContext, KEY_HOME_FOREGROUND, mObserver);
        } catch (Throwable t) {
            Log.w(TAG, "observe rail apps failed: " + t);
        }
    }

    private final class SettingsObserver extends android.database.ContentObserver {

        SettingsObserver() {
            super(new android.os.Handler(android.os.Looper.getMainLooper()));
        }

        @Override
        public void onChange(boolean selfChange) {
            refresh();
        }
    }

    private void loadState() {
        mPkgs.clear();
        String raw = getString(KEY_APPS);
        if (raw != null && raw.length() > 0) {
            for (String pkg : raw.split("\\|")) {
                if (pkg.length() > 0 && !mPkgs.contains(pkg) && mPkgs.size() < MAX_APPS) {
                    mPkgs.add(pkg);
                }
            }
        }
        int homeFg = com.android.systemui.ui.CarDeckSettings.getInt(mContext, KEY_HOME_FOREGROUND, 0);
        mActivePkg = resolveForegroundActivePkg(homeFg);
        String stored = getString(KEY_ACTIVE);
        String desiredStored = mActivePkg == null ? "" : mActivePkg;
        if (!desiredStored.equals(stored == null ? "" : stored)) {
            putString(KEY_ACTIVE, desiredStored);
        }
        String logPkg = mActivePkg == null ? "none" : mActivePkg;
        Log.i(TAG, "RAIL.active pkg=" + logPkg + " home_foreground=" + homeFg);
        com.android.systemui.Diag.data(mContext, "RAIL.active",
                "pkg=" + logPkg + " home_foreground=" + homeFg);
    }

    private void saveApps() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < mPkgs.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(mPkgs.get(i));
        }
        putString(KEY_APPS, sb.toString());
    }

    private String getString(String key) {
        return com.android.systemui.ui.CarDeckSettings.getString(mContext, key);
    }

    private void putString(String key, String value) {
        com.android.systemui.ui.CarDeckSettings.putString(mContext, key, value);
    }

    private int dp(int value) {
        return value;
    }
}
