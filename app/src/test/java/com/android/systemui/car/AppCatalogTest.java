package com.android.systemui.car;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowPackageManager;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AppCatalogTest {

    @Test
    public void sanitizeLabelStripsActivityAndLegacySuffixes() {
        assertEquals("腾讯地图", AppCatalog.sanitizeLabel("腾讯地图 · pop", "com.tencent.wecar"));
        assertEquals("高德地图", AppCatalog.sanitizeLabel("高德地图.MainActivity", "com.autonavi.amapauto"));
        assertEquals("Media", AppCatalog.sanitizeLabel(".MainActivity", "com.example.media"));
        assertEquals("Radar", AppCatalog.sanitizeLabel("com.vendor.radar.RadarActivity", "com.vendor.radar"));
        assertEquals("Player", AppCatalog.sanitizeLabel("", "com.vendor.player"));
        assertEquals("Player", AppCatalog.sanitizeLabel(null, "com.vendor.player"));
        assertEquals("QQ音乐", AppCatalog.sanitizeLabel("QQ音乐", "com.tencent.qqmusiccar"));
    }

    @Test
    public void loadLaunchableAppsReturnsAllThirdPartyAppsWithoutWhitelist() {
        Context context = RuntimeEnvironment.getApplication();
        ShadowPackageManager spm = Shadows.shadowOf(context.getPackageManager());

        addLauncherApp(spm, "com.thirdparty.customdash", "com.thirdparty.customdash.HomeActivity", "自定义仪表");
        addLauncherApp(spm, "com.vendor.obdtool", "com.vendor.obdtool.MainActivity", ".MainActivity");
        addLauncherApp(spm, "com.another.podcast", "com.another.podcast.Entry", "播客 · 车机");
        // Host package itself must be excluded.
        addLauncherApp(spm, context.getPackageName(), context.getPackageName() + ".ShellActivity", "SystemUI");

        List<CarApp> apps = AppCatalog.loadLaunchableApps(context, null);
        Set<String> pkgs = new HashSet<String>();
        for (CarApp app : apps) {
            pkgs.add(app.pkg);
            if ("com.vendor.obdtool".equals(app.pkg)) {
                assertEquals("Obdtool", app.label);
            } else if ("com.another.podcast".equals(app.pkg)) {
                assertEquals("播客", app.label);
            } else if ("com.thirdparty.customdash".equals(app.pkg)) {
                assertEquals("自定义仪表", app.label);
            }
        }

        assertTrue("unlisted third-party app must appear", pkgs.contains("com.thirdparty.customdash"));
        assertTrue("obd app must appear", pkgs.contains("com.vendor.obdtool"));
        assertTrue("podcast app must appear", pkgs.contains("com.another.podcast"));
        assertFalse("host SystemUI package must be excluded", pkgs.contains(context.getPackageName()));
    }

    @Test
    public void loadLaunchableAppsWithDiagnosticsIncludesEsChromeAmapAndRecordsSkipReasons() {
        Context context = RuntimeEnvironment.getApplication();
        ShadowPackageManager spm = Shadows.shadowOf(context.getPackageManager());

        // Real-world third-party apps reported missing or required on head unit
        addLauncherApp(spm, "com.estrongs.android.pop", "com.estrongs.android.pop.view.FileExplorerActivity", "ES 文件浏览器");
        addLauncherApp(spm, "com.android.chrome", "com.google.android.apps.chrome.Main", "Chrome");
        addLauncherApp(spm, "com.autonavi.amapauto", "com.autonavi.amapauto.MainMapActivity", "高德地图");

        // Disabled app -> skipped with reason "disabled"
        PackageInfo disabledPi = new PackageInfo();
        disabledPi.packageName = "com.vendor.disabled";
        ApplicationInfo disabledAi = new ApplicationInfo();
        disabledAi.packageName = "com.vendor.disabled";
        disabledAi.nonLocalizedLabel = "已停用应用";
        disabledAi.enabled = false;
        disabledPi.applicationInfo = disabledAi;
        spm.installPackage(disabledPi);

        // No launcher intent app -> skipped with reason "no_launcher_intent"
        PackageInfo serviceOnlyPi = new PackageInfo();
        serviceOnlyPi.packageName = "com.vendor.daemon";
        ApplicationInfo serviceOnlyAi = new ApplicationInfo();
        serviceOnlyAi.packageName = "com.vendor.daemon";
        serviceOnlyAi.nonLocalizedLabel = "后台服务";
        serviceOnlyAi.enabled = true;
        serviceOnlyPi.applicationInfo = serviceOnlyAi;
        spm.installPackage(serviceOnlyPi);

        // Null-returning normalizer must still preserve placeholder icon so no app is dropped
        AppCatalog.LoadResult res = AppCatalog.loadLaunchableAppsWithDiagnostics(context, null);
        Set<String> pkgs = new HashSet<String>();
        for (CarApp app : res.apps) {
            pkgs.add(app.pkg);
            assertTrue("every launchable app must have iconDrawable or placeholder resId: " + app.pkg,
                    app.iconDrawable != null || app.icon != 0);
        }
        assertTrue("ES File Explorer must be visible", pkgs.contains("com.estrongs.android.pop"));
        assertTrue("Chrome must be visible", pkgs.contains("com.android.chrome"));
        assertTrue("Amap must be visible", pkgs.contains("com.autonavi.amapauto"));
        for (CarApp app : res.apps) {
            if ("com.estrongs.android.pop".equals(app.pkg)) {
                assertEquals("ES File Explorer must keep its own label (not hijacked as map)",
                        "ES 文件浏览器", app.label);
            }
        }

        java.util.Map<String, String> skippedReasons = new java.util.HashMap<String, String>();
        for (AppCatalog.SkippedApp s : res.skipped) {
            skippedReasons.put(s.pkg, s.reason);
        }
        assertEquals("disabled", skippedReasons.get("com.vendor.disabled"));
        assertEquals("no_launcher_intent", skippedReasons.get("com.vendor.daemon"));
    }

    @Test
    public void explicitOemIconsMapOnlyTheFourOemAppsAndLeaveOthersRaw() {
        Context context = RuntimeEnvironment.getApplication();
        ShadowPackageManager spm = Shadows.shadowOf(context.getPackageManager());

        addLauncherApp(spm, "com.coagent.update", "com.coagent.update.Main", "升级");
        addLauncherApp(spm, "com.incall.apps.softmanager", "com.incall.apps.softmanager.Main", "系统升级");
        addLauncherApp(spm, "com.coagent.tool", "com.coagent.tool.ToolActivity", "工程模式");
        addLauncherApp(spm, "com.coagent.logs", "com.coagent.logs.LogActivity", "系统日志");
        addLauncherApp(spm, "com.wt.music", "com.wt.music.activity.MainActivity", "QQ音乐");
        addLauncherApp(spm, "com.estrongs.android.pop", "com.estrongs.android.pop.view.FileExplorerActivity", "ES 文件浏览器");
        addLauncherApp(spm, "com.autonavi.amapauto", "com.autonavi.amapauto.MainMapActivity", "高德地图");

        List<CarApp> apps = AppCatalog.loadLaunchableApps(context, null);
        java.util.Map<String, CarApp> byPkg = new java.util.HashMap<String, CarApp>();
        for (CarApp app : apps) {
            byPkg.put(app.pkg, app);
        }

        assertEquals(com.android.systemui.R.drawable.ic_oem_update,
                byPkg.get("com.coagent.update").icon);
        assertEquals(com.android.systemui.R.drawable.ic_oem_update,
                byPkg.get("com.incall.apps.softmanager").icon);
        assertEquals(com.android.systemui.R.drawable.ic_oem_engineering,
                byPkg.get("com.coagent.tool").icon);
        assertEquals(com.android.systemui.R.drawable.ic_oem_syslogs,
                byPkg.get("com.coagent.logs").icon);
        assertEquals(com.android.systemui.R.drawable.ic_oem_qqmusic,
                byPkg.get("com.wt.music").icon);

        // Non-OEM apps must NOT be overridden by factory CarApps icons or theme icons
        assertEquals(0, OemAppIcons.iconResFor("com.estrongs.android.pop"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_map,
                OemAppIcons.iconResFor("com.autonavi.amapauto"));
        assertEquals("ES 文件浏览器", byPkg.get("com.estrongs.android.pop").label);
        assertEquals("高德地图", byPkg.get("com.autonavi.amapauto").label);
        assertTrue("ES must not receive classic_icon_map",
                byPkg.get("com.estrongs.android.pop").icon != com.android.systemui.R.drawable.classic_icon_map);
    }

    @Test
    public void oemAppIconsCoverPackagesLabelFallbackAndEliminateDefaultGreenRobot() {
        // 1. Package mappings
        assertEquals(com.android.systemui.R.drawable.ic_oem_ac,
                OemAppIcons.iconResFor("com.incall.apps.airconditioner"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_comfort,
                OemAppIcons.iconResFor("com.incall.apps.comfortcockpit"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_vehicle,
                OemAppIcons.iconResFor("com.incall.apps.vehiclesetting"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_gear,
                OemAppIcons.iconResFor("com.incall.apps.setting"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_files,
                OemAppIcons.iconResFor("com.incall.apps.filemanager"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_phone,
                OemAppIcons.iconResFor("com.incall.apps.btphone"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_phone,
                OemAppIcons.iconResFor("com.incall.apps.callcenter"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_dvr,
                OemAppIcons.iconResFor("com.coagent.dvr"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_link,
                OemAppIcons.iconResFor("com.eryanet.vlink"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_radio,
                OemAppIcons.iconResFor("com.tencent.wecarnews"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_speech,
                OemAppIcons.iconResFor("com.tencent.wecarspeech"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_map,
                OemAppIcons.iconResFor("com.autonavi.amapauto"));

        // 2. Label fallback (longest keyword first: 车辆设置 vs 系统设置, QQ音乐 vs 音乐)
        assertEquals(com.android.systemui.R.drawable.ic_oem_vehicle,
                OemAppIcons.iconResFor("com.unknown.pkg", "车辆设置"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_gear,
                OemAppIcons.iconResFor("com.unknown.pkg", "系统设置"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_qqmusic,
                OemAppIcons.iconResFor("com.unknown.pkg", "QQ音乐车机版"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_music,
                OemAppIcons.iconResFor("com.unknown.pkg", "本地音乐"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_applet,
                OemAppIcons.iconResFor("com.unknown.pkg", "长安一点通"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_monitor,
                OemAppIcons.iconResFor("com.unknown.pkg", "RemoteMonitor"));
        assertEquals(com.android.systemui.R.drawable.ic_oem_dvr,
                OemAppIcons.iconResFor("com.unknown.pkg", "360全景环视"));

        // 3. Unknown package + null or default activity icon returns non-default LabelIcon
        Context context = RuntimeEnvironment.getApplication();
        android.graphics.drawable.Drawable defIcon =
                context.getPackageManager().getDefaultActivityIcon();
        android.graphics.drawable.Drawable resolvedNull =
                OemAppIcons.resolve(context, "com.mystery.widget", "神秘工具", null);
        android.graphics.drawable.Drawable resolvedDef =
                OemAppIcons.resolve(context, "com.mystery.widget", "神秘工具", defIcon);
        assertTrue(resolvedNull instanceof LabelIcon);
        assertTrue(resolvedDef instanceof LabelIcon);
        assertEquals("神", ((LabelIcon) resolvedDef).getGlyph());
        assertFalse(OemAppIcons.isDefaultActivityIcon(context, resolvedDef));
    }

    private static void addLauncherApp(ShadowPackageManager spm, String pkg, String cls, String label) {
        PackageInfo pi = new PackageInfo();
        pi.packageName = pkg;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = pkg;
        ai.nonLocalizedLabel = label;
        pi.applicationInfo = ai;
        spm.installPackage(pi);

        ActivityInfo act = new ActivityInfo();
        act.packageName = pkg;
        act.name = cls;
        act.applicationInfo = ai;

        ResolveInfo ri = new ResolveInfo();
        ri.activityInfo = act;
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        spm.addResolveInfoForIntent(main, ri);
    }
}
