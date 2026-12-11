package com.android.systemui.media;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The installed apps the media card can be pointed at.
 *
 * <p>The 4.4-era car head unit has no {@code MediaSession} API, so a player is recognised by the
 * contracts a player of that vintage still speaks. Several independent signals are scored instead
 * of trusting one, because the two car builds users actually install differ:
 *
 * <ul>
 *   <li>{@code android.intent.action.MUSIC_PLAYER} / {@code category.APP_MUSIC} launcher entry —
 *       what 酷狗 3.x, 酷我车机版 and the AOSP player declare, strong signal;</li>
 *   <li>an {@code ACTION_MEDIA_BUTTON} receiver — how the steering wheel keys reach the player,
 *       strong signal;</li>
 *   <li>an {@code ACTION_VIEW audio/*} activity — weak on its own (file managers answer it too);</li>
 *   <li>package name / app label containing a known music token (kugou, kuwo, qqmusic, 音乐...),</li>
 *   <li>the package was already seen posting a media notification to {@link MediaNoticeHub}.</li>
 * </ul>
 *
 * <p>A candidate is offered when its score reaches {@link #THRESHOLD}, so an app that merely opens
 * audio files never shows up, while a player with only one manifest signal plus a music-ish name
 * does. Everything must also have a launcher entry we can jump back to.
 */
public final class MusicApps {

    /** Signals below this weighted sum are not a music player. */
    public static final int THRESHOLD = 3;
    /** A declaration only players make (music launcher entry / media-button receiver). */
    static final int SCORE_STRONG = 3;
    /** Indirect evidence: a media notification was seen, or a music-ish package name. */
    static final int SCORE_MEDIUM = 2;
    /** Evidence that only proves "can play something", such as an audio/* viewer. */
    static final int SCORE_WEAK = 1;

    private static final String ACTION_MUSIC_PLAYER = "android.intent.action.MUSIC_PLAYER";
    private static final String CATEGORY_APP_MUSIC = "android.intent.category.APP_MUSIC";

    /**
     * Package-name fragments that only music apps use. Avoid short generic fragments: "ting" would
     * also hit com.android.settings, and a false positive here shows a wrong app in the dropdown.
     */
    private static final String[] PKG_TOKENS = {
            "kugou", "kuwo", "kwmusic", "qqmusic", "cloudmusic", "xiami", "douban",
            "music", "player", "qianqian", "yinyue",
    };
    /** A name fragment is not enough when it means the opposite of a player. */
    private static final String[] PKG_EXCLUDES = {
            "musicfx", "audiofx", "videofx", "videoplayer", "videoplayer",
    };
    /** Words car players put in their launcher label. */
    private static final String[] LABEL_TOKENS = {
            "音乐", "酷我", "酷狗", "播放器", "music", "player",
    };

    /** One selectable player: package, label for the dropdown, and its own icon for the card. */
    public static final class App {
        public final String pkg;
        public final String label;
        public final Drawable icon;

        App(String pkg, String label, Drawable icon) {
            this.pkg = pkg == null ? "" : pkg;
            this.label = label == null ? pkg : label;
            this.icon = icon;
        }
    }

    private MusicApps() {
    }

    /**
     * Weighted evidence that a package/label pair is a music player. Pure so the JVM tests can
     * pin the recognition rules without a live PackageManager.
     */
    static int nameScore(String pkg, String label) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.US);
        String l = label == null ? "" : label.toLowerCase(Locale.US);
        for (String bad : PKG_EXCLUDES) {
            if (p.contains(bad)) {
                return 0;
            }
        }
        for (String token : PKG_TOKENS) {
            if (p.contains(token)) {
                return SCORE_MEDIUM;
            }
        }
        for (String token : LABEL_TOKENS) {
            if (l.contains(token.toLowerCase(Locale.US))) {
                return SCORE_WEAK;
            }
        }
        return 0;
    }

    /** True when the accumulated score is enough to offer the app in the dropdown. */
    static boolean accepted(int totalScore) {
        return totalScore >= THRESHOLD;
    }

    /** Every candidate player, sorted by label; never null, possibly empty. */
    public static List<App> installed(Context context) {
        ArrayList<App> result = new ArrayList<App>();
        if (context == null) {
            return result;
        }
        PackageManager pm = context.getPackageManager();
        if (pm == null) {
            return result;
        }
        String self = context.getPackageName();
        Map<String, Integer> scores = new HashMap<String, Integer>();

        // Strong: declares a music launcher entry.
        Intent music = new Intent(ACTION_MUSIC_PLAYER);
        bump(scores, packagesOfActivities(pm, music), SCORE_STRONG);
        Intent appMusic = new Intent(Intent.ACTION_MAIN);
        appMusic.addCategory(CATEGORY_APP_MUSIC);
        bump(scores, packagesOfActivities(pm, appMusic), SCORE_STRONG);

        // Strong: receives the steering-wheel media keys.
        bump(scores, packagesOfReceivers(pm, new Intent(Intent.ACTION_MEDIA_BUTTON)), SCORE_STRONG);

        // Weak: answers ACTION_VIEW audio/*.
        Intent audio = new Intent(Intent.ACTION_VIEW);
        audio.setType("audio/*");
        bump(scores, packagesOfActivities(pm, audio), SCORE_WEAK);

        // Medium: we have literally seen a media notification from it.
        try {
            bump(scores, MediaNoticeHub.seenPackages(), SCORE_MEDIUM);
        } catch (Throwable ignored) {
            // Hub is optional; without it the other signals still decide.
        }

        for (Map.Entry<String, Integer> entry : scores.entrySet()) {
            String pkg = entry.getKey();
            if (pkg == null || pkg.length() == 0 || pkg.equals(self)) {
                continue;
            }
            ApplicationInfo info;
            try {
                info = pm.getApplicationInfo(pkg, 0);
            } catch (Throwable ignored) {
                continue;   // uninstalled or hidden between the query and the lookup
            }
            if (pm.getLaunchIntentForPackage(pkg) == null) {
                continue;   // no way back to the player UI from the card
            }
            CharSequence label = pm.getApplicationLabel(info);
            String name = label == null ? pkg : label.toString();
            int total = entry.getValue() + nameScore(pkg, name);
            if (!accepted(total)) {
                continue;
            }
            try {
                result.add(new App(pkg, name, pm.getApplicationIcon(info)));
            } catch (Throwable ignored) {
                result.add(new App(pkg, name, null));
            }
        }
        Collections.sort(result, new Comparator<App>() {
            @Override
            public int compare(App a, App b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return result;
    }

    /** Finds the label/icon of one package without re-enumerating everything. */
    public static App byPackage(Context context, String pkg) {
        if (context == null || pkg == null || pkg.length() == 0) {
            return null;
        }
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(info);
            return new App(pkg, label == null ? pkg : label.toString(), pm.getApplicationIcon(info));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void bump(Map<String, Integer> scores, List<String> pkgs, int points) {
        if (pkgs == null || points <= 0) {
            return;
        }
        for (String pkg : pkgs) {
            if (pkg == null || pkg.length() == 0) {
                continue;
            }
            Integer old = scores.get(pkg);
            scores.put(pkg, (old == null ? 0 : old) + points);
        }
    }

    private static List<String> packagesOfActivities(PackageManager pm, Intent intent) {
        ArrayList<String> out = new ArrayList<String>();
        try {
            addPackages(pm.queryIntentActivities(intent, 0), out);
        } catch (Throwable ignored) {
            // A query the platform rejects just yields no candidate.
        }
        return out;
    }

    private static List<String> packagesOfReceivers(PackageManager pm, Intent intent) {
        ArrayList<String> out = new ArrayList<String>();
        try {
            addPackages(pm.queryBroadcastReceivers(intent, 0), out);
        } catch (Throwable ignored) {
            // Same here: one failing lookup must not drop the other signals.
        }
        return out;
    }

    private static void addPackages(List<ResolveInfo> list, List<String> out) {
        if (list == null) {
            return;
        }
        for (ResolveInfo ri : list) {
            String pkg = null;
            if (ri.activityInfo != null) {
                pkg = ri.activityInfo.packageName;
            } else if (ri.serviceInfo != null) {
                pkg = ri.serviceInfo.packageName;
            }
            // Receivers resolve into activityInfo on this framework generation, so no extra branch.
            if (pkg != null && pkg.length() > 0 && !out.contains(pkg)) {
                out.add(pkg);
            }
        }
    }
}
