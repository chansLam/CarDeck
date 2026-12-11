package com.android.systemui.car;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Makes this package the default HOME on API 19, where {@code RoleManager} does not exist.
 *
 * <p>Two separate things have to be true for the desktop to win on a factory head unit:</p>
 * <ul>
 *   <li>the HOME probe must resolve to this package's {@code HomeActivity};</li>
 *   <li>the factory launcher must not be re-fronted by its own boot service afterwards, which
 *       {@link com.android.systemui.DesktopWatchdogService} covers.</li>
 * </ul>
 *
 * <p>The preferred-activity write is best effort: some factory builds route the home key through
 * their own component and ignore PackageManager preferences entirely, so the result is logged to
 * {@code /sdcard/CarDeck/boot.log} to tell the two cases apart.</p>
 */
public final class HomeRole {
    private static final String TAG = "CarDeck.HomeRole";

    /** {@code IntentFilter.MATCH_CATEGORY_EMPTY}. */
    private static final int MATCH_CATEGORY_HOME = 0x01000000;
    /** {@code MATCH_CATEGORY_EMPTY | MATCH_ADJUSTMENT_NORMAL}, the value AOSP stores itself. */
    private static final int MATCH_CATEGORY_HOME_NORMAL = 0x01008000;

    /** Keeps resume-time re-claims from writing to PackageManager on every single resume. */
    private static final long RECLAIM_INTERVAL_MS = 5000L;
    private static long sLastReclaimMs;

    private static final String PREFS = "home_role";
    private static final String KEY_DISABLED = "disabled_components";
    /** The platform's own last-resort home, kept enabled so the unit is never left without one. */
    private static final String FALLBACK_HOME_PKG = "com.android.settings";
    /** The factory desktop. Named explicitly: this firmware keeps a preferred record for it. */
    private static final String FACTORY_LAUNCHER_PKG = "com.android.launcherWT";
    private static final String FACTORY_LAUNCHER_ACTIVITY = "com.android.launcherWT.MainActivity";

    private HomeRole() {}

    /**
     * Boot-time takeover: first try the PackageManager record, and when this firmware keeps
     * resolving HOME to the factory launcher anyway, disable that launcher's home components.
     *
     * <p>The disable step is reversible and is undone by {@link #restoreCompetingHomes} when
     * disabling would leave the unit without any home, so a desktop that cannot stay up never
     * leaves the driver stranded.</p>
     */
    public static boolean takeOver(Context context) {
        if (context == null) {
            return false;
        }
        boolean claimed = claim(context);
        if (claimed) {
            return true;
        }
        boolean disabled = disableCompetingHomes(context);
        ComponentName after = resolveHome(context.getPackageManager());
        boolean ok = after != null && context.getPackageName().equals(after.getPackageName());
        String detail = "HomeRole takeover self=" + context.getPackageName()
                + " home=" + (after == null ? "NONE" : after.flattenToShortString())
                + " claim=" + claimed + " disable=" + disabled + " ok=" + ok;
        Log.i(TAG, detail);
        com.android.systemui.CarDeckApplication.note(context, detail);
        return ok;
    }

    /** Disables every foreign HOME candidate except the settings fallback (last-resort home). */
    private static boolean disableCompetingHomes(Context context) {
        StringBuilder done = new StringBuilder();
        try {
            PackageManager pm = context.getPackageManager();
            String self = context.getPackageName();
            ArrayList<ComponentName> targets = new ArrayList<ComponentName>();
            // The factory desktop first: even when PM no longer lists it as a plain HOME
            // candidate, its preferred record keeps the home key pointed at it.
            targets.add(new ComponentName(FACTORY_LAUNCHER_PKG, FACTORY_LAUNCHER_ACTIVITY));
            List<ResolveInfo> homes = pm.queryIntentActivities(homeIntent(), 0);
            for (int i = 0; homes != null && i < homes.size(); i++) {
                ResolveInfo info = homes.get(i);
                if (info.activityInfo == null) {
                    continue;
                }
                String pkg = info.activityInfo.packageName;
                if (self.equals(pkg) || FALLBACK_HOME_PKG.equals(pkg)) {
                    continue;
                }
                ComponentName cn = new ComponentName(pkg, info.activityInfo.name);
                if (!targets.contains(cn)) {
                    targets.add(cn);
                }
            }
            for (int i = 0; i < targets.size(); i++) {
                ComponentName cn = targets.get(i);
                try {
                    pm.setComponentEnabledSetting(cn,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                            PackageManager.DONT_KILL_APP);
                    done.append(cn.flattenToString()).append(';');
                } catch (Throwable t) {
                    Log.w(TAG, "disable " + cn.flattenToShortString() + " failed: " + t);
                }
            }
            if (done.length() == 0) {
                Log.w(TAG, "no competing home could be disabled");
                return false;
            }
            // Record before verifying: the rollback path reads this list.
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_DISABLED, done.toString()).apply();
            ComponentName after = resolveHome(pm);
            boolean won = after != null && self.equals(after.getPackageName());
            String detail = "HomeRole disabled competitors=" + done + " won=" + won
                    + " home=" + (after == null ? "NONE" : after.flattenToShortString());
            Log.i(TAG, detail);
            com.android.systemui.CarDeckApplication.note(context, detail);
            if (!won) {
                // Disabling left nothing resolvable (or something else won): give the factory
                // desktop its home component back instead of leaving the unit without one.
                com.android.systemui.CarDeckApplication.note(context,
                        "HomeRole disable did not win, restoring competitors");
                restoreCompetingHomes(context);
            }
            return won;
        } catch (Throwable t) {
            Log.w(TAG, "disableCompetingHomes failed: " + t);
            com.android.systemui.CarDeckApplication.note(context, "HomeRole disable failed " + t);
            return false;
        }
    }

    /** Re-enables the home components {@link #disableCompetingHomes} switched off. */
    public static void restoreCompetingHomes(Context context) {
        if (context == null) {
            return;
        }
        try {
            String stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_DISABLED, null);
            if (stored == null || stored.length() == 0) {
                return;
            }
            PackageManager pm = context.getPackageManager();
            String[] items = stored.split(";");
            for (int i = 0; i < items.length; i++) {
                ComponentName cn = ComponentName.unflattenFromString(items[i]);
                if (cn == null) {
                    continue;
                }
                try {
                    pm.setComponentEnabledSetting(cn,
                            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                            PackageManager.DONT_KILL_APP);
                } catch (Throwable t) {
                    Log.w(TAG, "restore " + cn.flattenToShortString() + " failed: " + t);
                }
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_DISABLED).apply();
            com.android.systemui.CarDeckApplication.note(context,
                    "HomeRole restored competitors=" + stored);
        } catch (Throwable t) {
            Log.w(TAG, "restoreCompetingHomes failed: " + t);
        }
    }

    /**
     * Cheap resume-time guard: only touches PackageManager when the HOME probe no longer resolves
     * here (for example after the factory launcher rewrote the preference) and at most once every
     * few seconds.
     */
    public static void ensureClaimed(Context context) {
        if (context == null) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastReclaimMs < RECLAIM_INTERVAL_MS) {
            return;
        }
        sLastReclaimMs = now;
        try {
            ComponentName current = resolveHome(context.getPackageManager());
            if (current != null && context.getPackageName().equals(current.getPackageName())) {
                return;
            }
        } catch (Throwable ignored) {
            // fall through to the full claim
        }
        claim(context);
    }

    /** No-op when this package is already the resolved HOME. */
    public static void claimIfNeeded(Context context) {
        claim(context);
    }

    /**
     * Ensures the HOME probe resolves to this package.
     *
     * @return {@code true} when the probe resolves to this package after the attempt.
     */
    public static boolean claim(Context context) {
        if (context == null) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            String self = context.getPackageName();
            ComponentName current = resolveHome(pm);
            if (current != null && self.equals(current.getPackageName())) {
                Log.i(TAG, "already default HOME: " + current.flattenToShortString());
                return true;
            }
            List<ResolveInfo> homes = pm.queryIntentActivities(homeIntent(), 0);
            if (homes == null || homes.isEmpty()) {
                Log.w(TAG, "no HOME candidates at all");
                return false;
            }
            ArrayList<ComponentName> set = new ArrayList<ComponentName>();
            ComponentName ours = null;
            for (int i = 0; i < homes.size(); i++) {
                ResolveInfo info = homes.get(i);
                if (info.activityInfo == null) {
                    continue;
                }
                ComponentName name = new ComponentName(
                        info.activityInfo.packageName, info.activityInfo.name);
                set.add(name);
                if (self.equals(info.activityInfo.packageName)) {
                    ours = name;
                }
            }
            if (ours == null) {
                Log.w(TAG, "this package is not a HOME candidate");
                return false;
            }
            // A factory launcher usually carries a preferred-activity record written during
            // provisioning; clear it for every other candidate before writing ours.
            for (int i = 0; i < set.size(); i++) {
                ComponentName other = set.get(i);
                if (self.equals(other.getPackageName())) {
                    continue;
                }
                try {
                    pm.clearPackagePreferredActivities(other.getPackageName());
                } catch (Throwable t) {
                    Log.w(TAG, "clear preferred for " + other.getPackageName() + " failed: " + t);
                }
            }
            IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
            filter.addCategory(Intent.CATEGORY_HOME);
            filter.addCategory(Intent.CATEGORY_DEFAULT);
            ComponentName[] candidates = set.toArray(new ComponentName[set.size()]);
            // The "match" argument is compared against the platform's own match value; a wrong one
            // is accepted silently but never selects the preferred record. Try the known encodings
            // and keep the first one that actually changes the probe result.
            int[] matches = { MATCH_CATEGORY_HOME, MATCH_CATEGORY_HOME_NORMAL };
            boolean written = false;
            for (int i = 0; i < matches.length && !written; i++) {
                written = invokePreferred(pm, "addPreferredActivity", filter, matches[i], candidates, ours);
                if (!written) {
                    // replacePreferredActivity insists on a single category, so it is a last resort.
                    written = invokePreferred(pm, "replacePreferredActivity", filter, matches[i],
                            candidates, ours);
                }
                if (written) {
                    ComponentName probe = resolveHome(pm);
                    if (probe != null && self.equals(probe.getPackageName())) {
                        Log.i(TAG, "preferred accepted with match=0x"
                                + Integer.toHexString(matches[i]));
                        break;
                    }
                }
            }
            ComponentName after = resolveHome(pm);
            boolean won = after != null && self.equals(after.getPackageName());
            String detail = "HomeRole claim written=" + written + " won=" + won
                    + " home=" + (after == null ? "NONE" : after.flattenToShortString())
                    + " candidates=" + set.size();
            Log.i(TAG, detail);
            com.android.systemui.CarDeckApplication.note(context, detail);
            return won;
        } catch (Throwable t) {
            Log.w(TAG, "claim default HOME failed: " + t);
            com.android.systemui.CarDeckApplication.note(context, "HomeRole failed " + t);
            return false;
        }
    }

    /** The component the platform currently resolves for the HOME probe, or {@code null}. */
    public static ComponentName resolveHome(PackageManager pm) {
        try {
            ResolveInfo ri = pm.resolveActivity(homeIntent(), PackageManager.MATCH_DEFAULT_ONLY);
            if (ri == null || ri.activityInfo == null) {
                return null;
            }
            return new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Intent homeIntent() {
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
    }

    private static boolean invokePreferred(PackageManager pm, String method, IntentFilter filter,
            int match, ComponentName[] candidates, ComponentName ours) {
        try {
            Method call = pm.getClass().getMethod(method,
                    IntentFilter.class, int.class, ComponentName[].class, ComponentName.class);
            call.invoke(pm, filter, match, candidates, ours);
            return true;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            Log.w(TAG, method + " failed: " + cause);
            return false;
        }
    }
}
