package com.android.systemui.launcher.home;

import android.content.ContentResolver;
import android.content.Context;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import com.android.systemui.carplay.AirPlayPersistence;
import com.android.systemui.carplay.connect.ShellNetworkActions;
import com.android.systemui.carplay.model.WirelessHotspotMode;
import com.android.systemui.carplay.network.CarHotspotStatus;
import com.android.systemui.carplay.network.WifiP2pChannels;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 手机卡状态 3（已连接、非 USB）面板的数据源：无线模式 / Wi‑Fi Direct 信道 / 车机热点凭据与开关 /
 * 当前连接的 Wi‑Fi / Wi‑Fi 扫描与连接。
 *
 * <p>所有公开方法可在主线程调用；阻塞操作（开关热点、扫描等待、连接）自建后台线程，结果回主线程。
 *
 * <p>AVD 模拟键（{@code Settings.System}，每次读、不缓存）：
 * <ul>
 *   <li>{@link #SIM_SCAN_KEY} = {@code ssid|level|sec;...}（level 0–4，sec 0/1）：有值即作为扫描结果；</li>
 *   <li>{@link #SIM_CUR_KEY} = 当前连接的 SSID（空串 = 未连接）：有该键即覆盖 {@link #currentSsid()}。</li>
 * </ul>
 * 模拟键存在时 {@link #connectAsync} 直接改写 {@link #SIM_CUR_KEY} 并回成功。
 *
 * <p>Kotlin 侧 object 没有 {@code @JvmStatic}，一律经 {@code INSTANCE} 调用。
 */
public final class PhoneWifiSource {

    private static final String TAG = "CarDeck.PhoneWifi";

    public static final String SIM_SCAN_KEY = "cardeck_phone_wifi_sim";
    public static final String SIM_CUR_KEY = "cardeck_phone_wifi_cur";
    /** AVD 演示用：直接指定当前模式（WIFI_P2P / MANUAL / EXISTING_WIFI），空则读持久化。 */
    public static final String SIM_MODE_KEY = "cardeck_phone_mode";
    /** AVD 演示用：车机热点开关（0/1），有值即覆盖真实 SoftAP 状态。 */
    public static final String SIM_HOTSPOT_KEY = "cardeck_phone_hotspot_on";
    /** AVD 演示用：车机 Wi-Fi 开关（0/1），有值即覆盖真实 {@link WifiManager#isWifiEnabled()}。 */
    public static final String SIM_WIFI_KEY = "cardeck_phone_wifi_enabled";

    private static final long SCAN_WAIT_MS = 600L;

    /** 一条扫描结果。{@code level} 为原始 dBm（模拟键给 0–4 时换算成 dBm）。 */
    public static final class Net {
        public final String ssid;
        public final int level;
        public final boolean secured;

        public Net(String ssid, int level, boolean secured) {
            this.ssid = ssid;
            this.level = level;
            this.secured = secured;
        }
    }

    public interface ScanCallback {
        void onScan(List<Net> nets);
    }

    public interface ResultCallback {
        void onResult(boolean ok);
    }

    public interface DetailedResultCallback {
        void onResult(boolean ok, String diagnostic);
    }

    private final Context mContext;
    private final List<ScanCallback> mScanCallbacks = new ArrayList<>();
    private boolean mScanPending;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    public PhoneWifiSource(Context context) {
        Context app = context.getApplicationContext();
        mContext = app != null ? app : context;
    }

    public Context context() {
        return mContext;
    }

    // ------------------------------------------------------------------ 模式 / 信道

    public WirelessHotspotMode mode() {
        String sim = readSim(SIM_MODE_KEY);
        if (sim != null && sim.trim().length() > 0) {
            for (WirelessHotspotMode m : WirelessHotspotMode.values()) {
                if (m.name().equalsIgnoreCase(sim.trim())) {
                    return m;
                }
            }
        }
        try {
            return AirPlayPersistence.INSTANCE.loadWirelessHotspotMode(mContext);
        } catch (Throwable t) {
            Log.w(TAG, "load mode failed: " + t);
            return WirelessHotspotMode.WIFI_P2P;
        }
    }

    public void setMode(WirelessHotspotMode mode) {
        try {
            // AVD 演示键存在时同步写回，否则下一次 refresh 会被旧模拟值盖回去。
            String sim = readSim(SIM_MODE_KEY);
            if (sim != null && sim.trim().length() > 0) {
                Settings.System.putString(resolver(), SIM_MODE_KEY, mode.name());
            }
            AirPlayPersistence.INSTANCE.saveWirelessHotspotMode(mContext, mode);
            Log.i(TAG, "mode -> " + mode);
        } catch (Throwable t) {
            Log.w(TAG, "save mode failed: " + t);
        }
    }

    public int channel() {
        try {
            return AirPlayPersistence.INSTANCE.loadWifiP2pPreferredChannel(mContext);
        } catch (Throwable t) {
            return WifiP2pChannels.AUTO;
        }
    }

    public void setChannel(int channel) {
        try {
            AirPlayPersistence.INSTANCE.saveWifiP2pPreferredChannel(mContext, channel);
            Log.i(TAG, "p2p channel -> " + channel);
        } catch (Throwable t) {
            Log.w(TAG, "save channel " + channel + " failed: " + t);
        }
    }

    /** 自动 + {@code WifiP2pChannels.channels}。 */
    public static List<Integer> channelChoices() {
        List<Integer> out = new ArrayList<Integer>();
        out.add(WifiP2pChannels.AUTO);
        out.addAll(WifiP2pChannels.INSTANCE.getChannels());
        return out;
    }

    /** 与 CarDeck 一致：AUTO →「自动」，≤11 → 2.4GHz，其余 5GHz。 */
    public static String channelLabel(int channel) {
        if (channel == WifiP2pChannels.AUTO) {
            return "自动";
        }
        return "信道 " + channel + (channel <= 11 ? " · 2.4GHz" : " · 5GHz");
    }

    // ------------------------------------------------------------------ 车机热点

    public String hotspotSsid() {
        String v = "";
        try {
            v = AirPlayPersistence.INSTANCE.loadManualHotspotSsid(mContext);
        } catch (Throwable ignored) {
            // fall through to ROM / default
        }
        if (v == null || v.length() == 0) {
            // 照 CarDeck openCarHotspot 的取值顺序：持久化 → ROM 已保存的 SoftAP → 内置默认。
            try {
                CarHotspotStatus.SavedSoftAp ap = CarHotspotStatus.INSTANCE.savedSoftAp(mContext);
                if (ap != null && ap.getSsid() != null) {
                    v = ap.getSsid();
                }
            } catch (Throwable ignored) {
                // keep default
            }
        }
        return v == null || v.length() == 0 ? ShellNetworkActions.DEFAULT_HOTSPOT_SSID : v;
    }

    public String hotspotPass() {
        String v = "";
        try {
            v = AirPlayPersistence.INSTANCE.loadManualHotspotPassphrase(mContext);
        } catch (Throwable ignored) {
            // fall through to ROM / default
        }
        if (v == null || v.length() == 0) {
            try {
                CarHotspotStatus.SavedSoftAp ap = CarHotspotStatus.INSTANCE.savedSoftAp(mContext);
                if (ap != null && ap.getPassphrase() != null) {
                    v = ap.getPassphrase();
                }
            } catch (Throwable ignored) {
                // keep default
            }
        }
        return v == null || v.length() == 0 ? ShellNetworkActions.DEFAULT_HOTSPOT_PASS : v;
    }

    /**
     * 保存凭据并重开热点（固件在热点已开时 enable 不生效，必须 close → open）。
     * {@code done} 在主线程回调，参数为 open 结果。
     */
    public void saveHotspot(final String ssid, final String pass, final ResultCallback done) {
        try {
            AirPlayPersistence.INSTANCE.saveManualHotspotSsid(mContext, ssid);
            AirPlayPersistence.INSTANCE.saveManualHotspotPassphrase(mContext, pass);
        } catch (Throwable t) {
            Log.w(TAG, "save hotspot creds failed: " + t);
        }
        Log.i(TAG, "hotspot creds saved ssid=" + ssid + ", reopening");
        runAsync("cardeck-hotspot-reopen", new Runnable() {
            @Override
            public void run() {
                boolean closed = false;
                boolean ok = false;
                try {
                    closed = ShellNetworkActions.INSTANCE.closeCarHotspot(mContext);
                    ok = ShellNetworkActions.INSTANCE.openCarHotspot(mContext, ssid, pass);
                } catch (Throwable t) {
                    Log.w(TAG, "hotspot reopen failed: " + t);
                }
                Log.i(TAG, "hotspot reopen close=" + closed + " open=" + ok);
                postResult(done, ok);
            }
        });
    }

    /** 后台开热点；已开则不重复。{@code done} 在主线程回调（可为 null）。 */
    public void openHotspotAsync(final Runnable done) {
        openHotspotAsync("panel_manual", new DetailedResultCallback() {
            @Override
            public void onResult(boolean ok, String diagnostic) {
                if (done != null) {
                    done.run();
                }
            }
        });
    }

    /** 后台开热点并返回成功状态与诊断原因（同步写入 HOTSPOT.auto 报告）。 */
    public void openHotspotAsync(final String source, final DetailedResultCallback done) {
        String sim = readSim(SIM_HOTSPOT_KEY);
        if (sim != null && sim.trim().length() > 0) {
            boolean ok = false;
            try {
                ok = Settings.System.putString(resolver(), SIM_HOTSPOT_KEY, "1");
            } catch (Throwable t) {
                Log.w(TAG, "sim hotspot enable write failed: " + t);
            }
            ShellNetworkActions.recordHotspotAutoEvent(
                    mContext, source, ok, ok ? "sim_enabled" : "sim_write_failed", hotspotSsid());
            postDetailedResult(done, ok, ok ? "sim_enabled" : "sim_write_failed");
            return;
        }
        runAsync("cardeck-hotspot-open", new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String diag = "unknown";
                try {
                    if (ShellNetworkActions.INSTANCE.isCarHotspotEnabled(mContext)) {
                        Log.i(TAG, "hotspot already enabled, skip open");
                        ok = true;
                        diag = "already_on";
                    } else {
                        String ssid = AirPlayPersistence.INSTANCE.loadManualHotspotSsid(mContext);
                        String pass = AirPlayPersistence.INSTANCE.loadManualHotspotPassphrase(mContext);
                        com.android.systemui.carplay.network.CarHotspotEnable.Result res =
                                ShellNetworkActions.INSTANCE.openCarHotspotWithResult(
                                        mContext, ssid, pass, source);
                        ok = res.getOk();
                        diag = res.getDiagnostic();
                        Log.i(TAG, "HOTSPOT.auto source=" + source + " ok=" + ok + " reason=" + diag);
                    }
                } catch (Throwable t) {
                    diag = "exception:" + t.getClass().getSimpleName() + ":" + t.getMessage();
                    ShellNetworkActions.recordHotspotAutoEvent(mContext, source, false, diag, "");
                    Log.w(TAG, "hotspot open failed: " + t);
                }
                postDetailedResult(done, ok, diag);
            }
        });
    }

    public void closeHotspot() {
        runAsync("cardeck-hotspot-close", new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = ShellNetworkActions.INSTANCE.closeCarHotspot(mContext);
                } catch (Throwable t) {
                    Log.w(TAG, "hotspot close failed: " + t);
                }
                Log.i(TAG, "hotspot close result=" + ok);
            }
        });
    }

    /** 车机热点是否已开（{@code WIFI_AP_STATE} / SoftAP 探测）。 */
    public boolean isHotspotEnabled() {
        String sim = readSim(SIM_HOTSPOT_KEY);
        if (sim != null && sim.trim().length() > 0) {
            return "1".equals(sim.trim());
        }
        try {
            return ShellNetworkActions.INSTANCE.isCarHotspotEnabled(mContext);
        } catch (Throwable t) {
            Log.w(TAG, "isCarHotspotEnabled failed: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------ 车机 Wi‑Fi + 模式编排

    /** 车机 Wi‑Fi 是否开启。 */
    public boolean isWifiEnabled() {
        String sim = readSim(SIM_WIFI_KEY);
        if (sim != null && sim.trim().length() > 0) {
            return "1".equals(sim.trim());
        }
        WifiManager wm = wifi();
        return wm != null && wm.isWifiEnabled();
    }

    /** 后台开 Wi‑Fi，主线程回调结果。 */
    public void enableWifiAsync(final ResultCallback done) {
        String sim = readSim(SIM_WIFI_KEY);
        if (sim != null && sim.trim().length() > 0) {
            boolean ok = false;
            try {
                ok = Settings.System.putString(resolver(), SIM_WIFI_KEY, "1");
            } catch (Throwable t) {
                Log.w(TAG, "sim wifi enable write failed: " + t);
            }
            Log.i(TAG, "wifi enabled (sim) ok=" + ok);
            postResult(done, ok);
            return;
        }
        runAsync("cardeck-wifi-enable", new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    WifiManager wm = wifi();
                    ok = wm != null && wm.setWifiEnabled(true);
                } catch (Throwable t) {
                    Log.w(TAG, "enable wifi failed: " + t);
                }
                Log.i(TAG, "wifi enable result=" + ok);
                postResult(done, ok);
            }
        });
    }

    /**
     * 照 CarDeck {@code ShellNetworkActions.saveHomeConnectionTab}：切 tab 必须同时写
     * hotspot mode 与 {@code wireless_enabled}，否则残留模式会让连接走错传输。
     */
    public void saveHomeTab(String tab) {
        try {
            ShellNetworkActions.INSTANCE.saveHomeConnectionTab(mContext, tab);
            Log.i(TAG, "saveHomeTab -> " + tab);
        } catch (Throwable t) {
            Log.w(TAG, "saveHomeConnectionTab failed: " + t);
        }
    }

    /**
     * 照 CarDeck {@code prepareHomeConnectionRadio}：热点 tab 开热点；直连/局域网 tab 先关掉热点
     * （释放射频，否则 direct 会报 "open hotspot"）再确保 Wi‑Fi 打开。后台执行，主线程回调。
     */
    public void prepareRadio(final String tab, final Runnable done) {
        runAsync("cardeck-home-radio", new Runnable() {
            @Override
            public void run() {
                try {
                    if ("hotspot".equals(tab)) {
                        String ssid = AirPlayPersistence.INSTANCE.loadManualHotspotSsid(mContext);
                        String pass = AirPlayPersistence.INSTANCE.loadManualHotspotPassphrase(mContext);
                        com.android.systemui.carplay.network.CarHotspotEnable.Result res =
                                ShellNetworkActions.INSTANCE.openCarHotspotWithResult(
                                        mContext, ssid, pass, "panel_tab_hotspot");
                        Log.i(TAG, "HOTSPOT.auto radio tab=hotspot ok=" + res.getOk()
                                + " reason=" + res.getDiagnostic());
                    } else {
                        if (isHotspotEnabled()) {
                            boolean closed = ShellNetworkActions.INSTANCE.closeCarHotspot(mContext);
                            Log.i(TAG, "radio tab=" + tab + " closeHotspot=" + closed);
                        }
                        WifiManager wm = wifi();
                        if (wm != null && !wm.isWifiEnabled()) {
                            boolean on = wm.setWifiEnabled(true);
                            Log.i(TAG, "radio tab=" + tab + " enableWifi=" + on);
                        }
                        Log.i(TAG, "radio tab=" + tab + " ready");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "prepare radio failed: " + t);
                }
                if (done != null) {
                    mMain.post(done);
                }
            }
        });
    }

    /**
     * 照 CarDeck：连接失败只清掉"刚刚保存的那条密码"，若该 SSID 正是在线网络则不误伤。
     */
    public void clearSavedPass(String ssid) {
        String target = ssid == null ? "" : ssid;
        if (target.length() > 0 && target.equals(currentSsid())) {
            Log.i(TAG, "keep saved pass for online network " + target);
            return;
        }
        try {
            AirPlayPersistence.INSTANCE.saveExistingWifiCredentials(mContext, target, "");
            Log.i(TAG, "clear saved pass for " + target);
        } catch (Throwable t) {
            Log.w(TAG, "clear saved pass failed: " + t);
        }
    }

    // ------------------------------------------------------------------ 局域网 Wi‑Fi

    public String savedExistingSsid() {
        try {
            return AirPlayPersistence.INSTANCE.loadExistingWifiSsid(mContext);
        } catch (Throwable t) {
            return "";
        }
    }

    public String savedExistingPass() {
        try {
            return AirPlayPersistence.INSTANCE.loadExistingWifiPassphrase(mContext);
        } catch (Throwable t) {
            return "";
        }
    }

    /** 当前连接的 SSID；未连接返回空串。模拟键优先。 */
    public String currentSsid() {
        String sim = readSim(SIM_CUR_KEY);
        if (sim != null) {
            return sim.trim();
        }
        WifiManager wm = wifi();
        if (wm == null) {
            return "";
        }
        try {
            WifiInfo info = wm.getConnectionInfo();
            String ssid = info == null ? null : info.getSSID();
            ssid = unquote(ssid);
            if (ssid.length() == 0 || "<unknown ssid>".equalsIgnoreCase(ssid)
                    || "0x".equals(ssid)) {
                return "";
            }
            return ssid;
        } catch (Throwable t) {
            Log.w(TAG, "getConnectionInfo failed: " + t);
            return "";
        }
    }

    /** AVD 模拟键是否有扫描列表（有则列表是静态的，不需要真扫描/广播）。 */
    public boolean hasScanSim() {
        String sim = readSim(SIM_SCAN_KEY);
        return sim != null && sim.trim().length() > 0;
    }

    /** 扫描缓存（已扫描到的结果，不触发新扫描）——照 CarDeck「先画缓存再刷新」。主线程可调。 */
    public List<Net> cachedScanResults() {
        String sim = readSim(SIM_SCAN_KEY);
        if (sim != null && sim.trim().length() > 0) {
            return sortDedupe(parseSim(sim));
        }
        WifiManager wm = wifi();
        if (wm == null) {
            return new ArrayList<Net>();
        }
        List<Net> nets = new ArrayList<Net>();
        try {
            List<ScanResult> results = wm.getScanResults();
            if (results != null) {
                for (ScanResult r : results) {
                    if (r == null || r.SSID == null || r.SSID.length() == 0) {
                        continue;
                    }
                    nets.add(new Net(r.SSID, r.level, isSecured(r.capabilities)));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "cached scan results failed: " + t);
        }
        return sortDedupe(nets);
    }

    /** 后台发起一次扫描（不等待结果）；结果由 {@code SCAN_RESULTS_AVAILABLE_ACTION} 通知。 */
    public void requestScan() {
        String sim = readSim(SIM_SCAN_KEY);
        if (sim != null && sim.trim().length() > 0) {
            return;
        }
        final WifiManager wm = wifi();
        if (wm == null) {
            return;
        }
        runAsync("cardeck-wifi-request-scan", new Runnable() {
            @Override
            public void run() {
                try {
                    if (wm.isWifiEnabled()) {
                        boolean ok = wm.startScan();
                        Log.i(TAG, "requestScan ok=" + ok);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "requestScan failed: " + t);
                }
            }
        });
    }

    /** 扫描：模拟键优先；否则 startScan，600ms 后取结果。按 SSID 去重、按 level 降序。主线程回调。 */
    public void scan(final ScanCallback cb) {
        final String sim = readSim(SIM_SCAN_KEY);
        if (sim != null && sim.trim().length() > 0) {
            List<Net> nets = sortDedupe(parseSim(sim));
            Log.i(TAG, "scan (sim) count=" + nets.size());
            postScan(cb, nets);
            return;
        }
        final WifiManager wm = wifi();
        if (wm == null) {
            Log.i(TAG, "scan: no WifiManager, count=0");
            postScan(cb, new ArrayList<Net>());
            return;
        }
        synchronized (mScanCallbacks) {
            if (cb != null) mScanCallbacks.add(cb);
            if (mScanPending) return;
            mScanPending = true;
        }
        runAsync("cardeck-wifi-scan", () -> {
            boolean started = false;
            try {
                if (!wm.isWifiEnabled()) wm.setWifiEnabled(true);
                started = wm.startScan();
            } catch (RuntimeException e) {
                Log.w(TAG, "scan start failed: " + e);
            }
            // Release the serial radio worker while the hardware scans.
            mMain.postDelayed(() -> runAsync("cardeck-wifi-results",
                    () -> finishScan(wm)), started ? SCAN_WAIT_MS : 0L);
        });
    }

    private void finishScan(WifiManager wm) {
        List<Net> nets = new ArrayList<>();
        try {
            List<ScanResult> results = wm.getScanResults();
            if (results != null) {
                for (ScanResult r : results) {
                    if (r != null && r.SSID != null && r.SSID.length() > 0) {
                        nets.add(new Net(r.SSID, r.level, isSecured(r.capabilities)));
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "scan results failed: " + e);
        }
        List<ScanCallback> callbacks;
        synchronized (mScanCallbacks) {
            callbacks = new ArrayList<>(mScanCallbacks);
            mScanCallbacks.clear();
            mScanPending = false;
        }
        List<Net> sorted = sortDedupe(nets);
        for (ScanCallback callback : callbacks) postScan(callback, new ArrayList<>(sorted));
    }

    /**
     * 连接（API 19 经典方式）。模拟键存在时直接改写 {@link #SIM_CUR_KEY} 并回成功。
     * 成功后保存凭据 + 模式切到 EXISTING_WIFI。主线程回调。
     */
    public void connectAsync(final String ssid, final String pass, final boolean secured,
            final ResultCallback cb) {
        final String simCur = readSim(SIM_CUR_KEY);
        final String simScan = readSim(SIM_SCAN_KEY);
        if (simCur != null || (simScan != null && simScan.trim().length() > 0)) {
            boolean ok = false;
            try {
                ok = Settings.System.putString(resolver(), SIM_CUR_KEY, ssid);
            } catch (Throwable t) {
                Log.w(TAG, "sim connect write failed: " + t);
            }
            Log.i(TAG, "connect (sim) ssid=" + ssid + " ok=" + ok);
            if (ok) {
                onConnected(ssid, pass);
            }
            postResult(cb, ok);
            return;
        }
        final WifiManager wm = wifi();
        if (wm == null) {
            Log.i(TAG, "connect ssid=" + ssid + " ok=false (no WifiManager)");
            postResult(cb, false);
            return;
        }
        runAsync("cardeck-wifi-connect", new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    if (!wm.isWifiEnabled()) {
                        wm.setWifiEnabled(true);
                    }
                    String quoted = "\"" + ssid + "\"";
                    List<WifiConfiguration> configs = wm.getConfiguredNetworks();
                    if (configs != null) {
                        for (WifiConfiguration c : configs) {
                            if (c != null && quoted.equals(c.SSID)) {
                                wm.removeNetwork(c.networkId);
                            }
                        }
                    }
                    WifiConfiguration cfg = new WifiConfiguration();
                    cfg.SSID = quoted;
                    if (secured) {
                        cfg.preSharedKey = "\"" + pass + "\"";
                    } else {
                        cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                    }
                    int id = wm.addNetwork(cfg);
                    if (id >= 0) {
                        wm.saveConfiguration();
                        wm.disconnect();
                        ok = wm.enableNetwork(id, true);
                        wm.reconnect();
                    }
                    Log.i(TAG, "connect ssid=" + ssid + " netId=" + id + " ok=" + ok);
                } catch (Throwable t) {
                    Log.w(TAG, "connect ssid=" + ssid + " failed: " + t);
                    ok = false;
                }
                if (ok) {
                    onConnected(ssid, secured ? pass : "");
                }
                postResult(cb, ok);
            }
        });
    }

    private void onConnected(String ssid, String pass) {
        try {
            AirPlayPersistence.INSTANCE.saveExistingWifiCredentials(mContext, ssid,
                    pass == null ? "" : pass);
        } catch (Throwable t) {
            Log.w(TAG, "save existing wifi failed: " + t);
        }
        // 照 CarDeck：选网成功即把模式锁到 EXISTING_WIFI，并保证 wireless_enabled=true。
        saveHomeTab("lan");
    }

    // ------------------------------------------------------------------ helpers

    private WifiManager wifi() {
        try {
            return (WifiManager) mContext.getSystemService(Context.WIFI_SERVICE);
        } catch (Throwable t) {
            return null;
        }
    }

    private ContentResolver resolver() {
        return mContext.getContentResolver();
    }

    /** 读模拟键；键不存在返回 null（空串表示存在但为空）。 */
    private String readSim(String key) {
        try {
            return Settings.System.getString(resolver(), key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static List<Net> parseSim(String sim) {
        List<Net> out = new ArrayList<Net>();
        String[] items = sim.split(";");
        for (String item : items) {
            if (item == null || item.trim().length() == 0) {
                continue;
            }
            String[] f = item.split("\\|");
            String ssid = f[0].trim();
            if (ssid.length() == 0) {
                continue;
            }
            int bars = 3;
            boolean sec = true;
            try {
                if (f.length > 1) {
                    bars = Integer.parseInt(f[1].trim());
                }
                if (f.length > 2) {
                    sec = !"0".equals(f[2].trim());
                }
            } catch (NumberFormatException ignored) {
                // keep defaults
            }
            bars = Math.max(0, Math.min(4, bars));
            // 0–4 格 → 近似 dBm，经 calculateSignalLevel(level, 4) 回到 0–3。
            int dbm = -100 + bars * 12;
            out.add(new Net(ssid, dbm, sec));
        }
        return out;
    }

    private static List<Net> sortDedupe(List<Net> in) {
        Map<String, Net> best = new HashMap<String, Net>();
        for (Net n : in) {
            Net prev = best.get(n.ssid);
            if (prev == null || n.level > prev.level) {
                best.put(n.ssid, n);
            }
        }
        List<Net> out = new ArrayList<Net>(best.values());
        Collections.sort(out, new Comparator<Net>() {
            @Override
            public int compare(Net a, Net b) {
                return b.level - a.level;
            }
        });
        return out;
    }

    private static boolean isSecured(String caps) {
        if (caps == null) {
            return false;
        }
        return caps.contains("WPA") || caps.contains("WEP") || caps.contains("PSK")
                || caps.contains("EAP");
    }

    private static String unquote(String s) {
        if (s == null) {
            return "";
        }
        String v = s.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1);
        }
        return v;
    }

    private void postScan(final ScanCallback cb, final List<Net> nets) {
        if (cb == null) {
            return;
        }
        mMain.post(new Runnable() {
            @Override
            public void run() {
                cb.onScan(nets);
            }
        });
    }

    private void postResult(final ResultCallback cb, final boolean ok) {
        if (cb == null) {
            return;
        }
        mMain.post(new Runnable() {
            @Override
            public void run() {
                cb.onResult(ok);
            }
        });
    }

    private void postDetailedResult(final DetailedResultCallback cb, final boolean ok,
            final String diagnostic) {
        if (cb == null) {
            return;
        }
        mMain.post(new Runnable() {
            @Override
            public void run() {
                cb.onResult(ok, diagnostic);
            }
        });
    }

    private static final java.util.concurrent.Executor RADIO_EXECUTOR =
            com.android.systemui.perf.CarDeckBgPool.newSerialExecutor();

    private static void runAsync(String name, Runnable r) {
        RADIO_EXECUTOR.execute(r);
    }
}
