package com.android.systemui.perf;

import android.content.Context;
import android.os.Debug;
import android.util.Log;

import com.android.systemui.Diag;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Per-module PSS memory budget monitor (hardware budget 2.1: 1.66 GB RAM, no swap).
 *
 * <p>Budgets (MB):
 * <ul>
 *   <li>{@code launcher}: 30 MB</li>
 *   <li>{@code systemui}: 20 MB</li>
 *   <li>{@code carplay}: 40 MB</li>
 *   <li>{@code tv}: 25 MB</li>
 *   <li>{@code softsettings}: 30 MB</li>
 * </ul>
 *
 * <p>Whenever a sampled process exceeds its module budget, logs {@code MEM.<module> pss=<mb>} via
 * {@link Log#w} and {@link Diag#data} so field logs flag regressions immediately.
 */
public final class MemoryBudgetMonitor {

    private static final String TAG = "CarDeck.Mem";

    public static final String MODULE_LAUNCHER = "launcher";
    public static final String MODULE_SYSTEMUI = "systemui";
    public static final String MODULE_CARPLAY = "carplay";
    public static final String MODULE_TV = "tv";
    public static final String MODULE_SOFTSETTINGS = "softsettings";

    public static final int BUDGET_LAUNCHER_MB = 30;
    public static final int BUDGET_SYSTEMUI_MB = 20;
    public static final int BUDGET_CARPLAY_MB = 40;
    public static final int BUDGET_TV_MB = 25;
    public static final int BUDGET_SOFTSETTINGS_MB = 30;
    public static final int DEFAULT_BUDGET_MB = 30;

    /**
     * KitKat/Dalvik safety note (field crash, 2026-11-29 20:20:17):
     *
     * <p>This class is reached from {@code SystemUIService.onStartCommand}, i.e. in the default
     * {@code com.android.systemui} process. Because the app enables core library desugaring, R8
     * rewrites {@code Collections.unmodifiableMap(...)} into
     * {@code j$.util.DesugarCollections.unmodifiableMap(...)}, and the {@code j$.*} runtime itself
     * only lives in {@code classes2.dex}. When secondary dexes are unavailable (UID-mismatched
     * {@code /data/data} leftovers make {@code code_cache} unwritable) the verifier cannot resolve
     * {@code j$.util.DesugarCollections} and this static initialiser throws
     * {@code NoClassDefFoundError}, killing the whole SystemUI process:
     *
     * <pre>
     * I dalvikvm: Could not find method j$.util.DesugarCollections.unmodifiableMap ...
     * W dalvikvm: VFY: unable to resolve static method ... Lj$/util/DesugarCollections;
     * I CarDeck    : boot FATAL thread=main java.lang.NoClassDefFoundError: j$.util.DesugarCollections
     * </pre>
     *
     * <p>Therefore the budget table must never depend on a desugared API. A plain immutable
     * {@code final} field filled in the static initialiser gives identical semantics with no
     * {@code j$.*} reference at all, so this class always loads even in degraded primary-dex mode.
     */
    private static final Map<String, Integer> BUDGETS = newBudgetTable();

    private static Map<String, Integer> newBudgetTable() {
        Map<String, Integer> m = new LinkedHashMap<String, Integer>();
        m.put(MODULE_LAUNCHER, Integer.valueOf(BUDGET_LAUNCHER_MB));
        m.put(MODULE_SYSTEMUI, Integer.valueOf(BUDGET_SYSTEMUI_MB));
        m.put(MODULE_CARPLAY, Integer.valueOf(BUDGET_CARPLAY_MB));
        m.put(MODULE_TV, Integer.valueOf(BUDGET_TV_MB));
        m.put(MODULE_SOFTSETTINGS, Integer.valueOf(BUDGET_SOFTSETTINGS_MB));
        return m;
    }

    public static final class Sample {
        public final String module;
        public final int pssKb;
        public final int pssMb;
        public final int limitMb;
        public final boolean exceeded;

        public Sample(String module, int pssKb, int limitMb) {
            this.module = normalizeModule(module);
            this.pssKb = Math.max(0, pssKb);
            this.pssMb = (this.pssKb + 512) / 1024;
            this.limitMb = limitMb;
            this.exceeded = this.pssMb > limitMb;
        }

        /** Formats {@code MEM.<module> pss=<mb> limit=<mb> pssKb=<kb>}. */
        public String formatLogLine() {
            return String.format(Locale.US, "MEM.%s pss=%d limit=%d pssKb=%d",
                    module, pssMb, limitMb, pssKb);
        }
    }

    private MemoryBudgetMonitor() {
    }

    /** Returns the configured PSS limit in MB for {@code module}. */
    public static int budgetMb(String module) {
        Integer v = BUDGETS.get(normalizeModule(module));
        return v != null ? v.intValue() : DEFAULT_BUDGET_MB;
    }

    public static Map<String, Integer> allBudgets() {
        return BUDGETS;
    }

    /** Pure evaluation helper for unit tests and telemetry formatters. */
    public static Sample evaluate(String module, int pssKb) {
        return new Sample(module, pssKb, budgetMb(module));
    }

    /**
     * Reads current process total PSS via {@link Debug#getMemoryInfo(Debug.MemoryInfo)} and emits
     * {@code MEM.<module> pss=<mb>} when over budget (or INFO when requested).
     */
    public static Sample check(Context context, String module) {
        return check(context, module, false);
    }

    public static Sample check(Context context, String module, boolean alwaysLog) {
        int totalPssKb = sampleCurrentProcessPssKb();
        Sample sample = evaluate(module, totalPssKb);
        if (sample.exceeded) {
            String line = sample.formatLogLine();
            Log.w(TAG, line);
            if (context != null) {
                Diag.data(context, "MEM." + sample.module,
                        "pss=" + sample.pssMb + " limit=" + sample.limitMb + " pssKb=" + sample.pssKb);
            }
        } else if (alwaysLog) {
            Log.i(TAG, sample.formatLogLine());
            if (context != null) {
                Diag.data(context, "MEM." + sample.module,
                        "pss=" + sample.pssMb + " limit=" + sample.limitMb + " ok=true");
            }
        }
        return sample;
    }

    /** Schedules an asynchronous memory budget check on {@link CarDeckBgPool}. */
    public static void checkAsync(final Context context, final String module, long delayMs) {
        final Context app = context != null ? context.getApplicationContext() : null;
        CarDeckBgPool.scheduleDelayed(new Runnable() {
            @Override
            public void run() {
                check(app, module, false);
            }
        }, Math.max(0L, delayMs));
    }

    public static int sampleCurrentProcessPssKb() {
        try {
            Debug.MemoryInfo info = new Debug.MemoryInfo();
            Debug.getMemoryInfo(info);
            int pss = info.getTotalPss();
            if (pss > 0) {
                return pss;
            }
        } catch (Throwable ignored) {
            // Robolectric / host JVM may return 0.
        }
        Runtime rt = Runtime.getRuntime();
        long usedBytes = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        return (int) (usedBytes / 1024L);
    }

    private static String normalizeModule(String module) {
        if (module == null || module.trim().isEmpty()) {
            return "unknown";
        }
        return module.trim().toLowerCase(Locale.US);
    }
}
