package com.android.systemui.launcher.home;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import com.android.systemui.carplay.CarPlayCore;
import com.android.systemui.carplay.CarPlayTransport;
import com.android.systemui.carplay.compat.BluetoothCompat;
import com.android.systemui.Diag;
import com.android.systemui.ui.CarDeckSettings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 手机卡 / 蓝牙选择弹窗的数据源：蓝牙设备列表（已配对 + 扫描）、CarPlay 连接状态广播、USB iPhone
 * 探测，以及「选中设备 → 经典配对 → CarPlay 无线连接」。
 *
 * <p>多个使用方（{@link PhoneCard} 与 {@link BtPickerDialog}）共用一个实例：监听器可挂多个，
 * {@link #start()} / {@link #stop()} 按引用计数，最后一个 stop 才注销接收器；任一 stop 都会停扫描。
 *
 * <p>模拟：{@code Settings.System "cardeck_phone_sim"} 非空时整份替换列表，格式
 * {@code name|mac|bonded|connected;...}（bonded/connected 为 1/0）；扫描态前 3 秒报 true。
 *
 * <p>所有回调都在主线程。
 */
public final class PhoneLinkSource {

    private static final String TAG = "CarDeck.PhoneLink";

    public static final String SIM_KEY = "cardeck_phone_sim";
    /** USB 模拟：{@code "1"} = USB 上有 iPhone，{@code "0"}/空 = 没有；有值时为唯一真源。 */
    public static final String USB_SIM_KEY = "cardeck_phone_usb_sim";
    public static final String PREFS = "cardeck_phone";
    public static final String PREF_ADDRESS = "phone_address";
    public static final String PREF_NAME = "phone_name";

    public static final String STATE_CONNECTING = "connecting";
    public static final String STATE_CONNECTED = "connected";
    public static final String STATE_DISCONNECTED = "disconnected";

    // 与 carplay/common ConnectBroadcasts 保持一致（字符串协议，不跨模块引用 Kotlin 常量）。
    private static final String ACTION_CONNECTED = "com.android.systemui.carplay.CONNECTED";
    private static final String ACTION_CONNECT_FAILED = "com.android.systemui.carplay.CONNECT_FAILED";
    private static final String ACTION_CONNECT_PROGRESS = "com.android.systemui.carplay.CONNECT_PROGRESS";
    private static final String ACTION_CONNECT_CANCEL = "com.android.systemui.carplay.CONNECT_CANCEL";
    private static final String ACTION_S311_STATE = "com.s311.carplay.action.STATE";
    private static final String EXTRA_FAILURE_MESSAGE = "failure_message";
    private static final String EXTRA_CONNECT_STAGE = "connect_stage";

    private static final int APPLE_VENDOR_ID = 1452;
    private static final int MAX_SCAN_ROUNDS = 3;
    private static final long RESCAN_DELAY_MS = 1000L;
    private static final long SIM_SCAN_MS = 3000L;
    private static final long BOND_TIMEOUT_MS = 25000L;
    private static final long SIM_BOND_MS = 1000L;
    private static final String BT_HOST_SERVICE = "coagent.bluetooth";
    private static final String BT_HOST_DESCRIPTOR =
            "com.coagent.proxy.binder.service.IBluetoothHostInterface";
    private static final String BT_PHONE_DESCRIPTOR = "com.coagent.proxy.bt.IBtPhone";
    private static final int TX_BT_HOST_GET_CLIENT = 1;
    private static final int TX_BT_GET_CONNECTED_DEVICE = 25;
    private static final int TX_BT_GET_HFP_STATUS = 39;

    public interface Listener {
        void onDevices(List<Device> devices, boolean scanning);

        void onCarPlayState(String state, String detail);   // "connecting"/"connected"/"disconnected"

        void onConnectResult(boolean ok, String message);
    }

    /**
     * USB iPhone 插拔回调（主线程）。作为 {@link Listener} 的扩展接口：已注册的监听者若同时实现本接口，
     * 在 USB 有无变化时（以及首次 {@link #start()} 时）收到 {@link #onUsbChanged(boolean)}。
     */
    public interface UsbListener {
        void onUsbChanged(boolean present);
    }

    /**
     * 蓝牙侧「已连接」回调（主线程）。沿用 CarDeck 的判定：只要存在已配对设备就视为已连接，
     * 优先已连接（ACL）的那一台。只在值变化时回调，首次 {@link #start()} 也会回调一次。
     */
    public interface PairedListener {
        void onBtLinked(boolean linked);
    }

    /** Real connected handset name from {@code coagent.bluetooth} (main thread, on change). */
    public interface NameListener {
        void onBtName(String name, boolean connected);
    }

    public static final class Device {
        public final String name, address;
        public final boolean bonded, connected;

        public Device(String name, String address, boolean bonded, boolean connected) {
            this.name = name;
            this.address = address;
            this.bonded = bonded;
            this.connected = connected;
        }

        /** 名字是否只是 MAC 兜底（排序时排最后）。 */
        boolean hasRealName() {
            return name != null && name.length() > 0 && !name.equalsIgnoreCase(address);
        }
    }

    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final List<Listener> mListeners = new ArrayList<Listener>();

    /** 扫描到的设备：MAC 大写 → 名字（可能为空）。 */
    private final Map<String, String> mFound = new LinkedHashMap<String, String>();
    /** ACL 已连接的 MAC（大写）。 */
    private final Set<String> mConnected = new HashSet<String>();

    private BluetoothAdapter mAdapter;
    private int mStartCount;
    private boolean mReceiverRegistered;
    private boolean mScanning;
    private int mScanRounds;
    private long mSimScanUntil;
    private boolean mAvailable;
    private List<Device> mDevices = new ArrayList<Device>();

    // USB iPhone 状态：mUsbKnown=false 时下一次 refresh 必定回调 onUsbChanged。
    private boolean mUsbPresent;
    private boolean mUsbKnown;
    private boolean mUsbObserverRegistered;

    // 蓝牙侧「已连接」状态：mBtLinkedKnown=false 时下一次 refresh 必定回调 onBtLinked。
    private boolean mBtLinked;
    private boolean mBtLinkedKnown;
    private String mBtName = "";
    private String mBtAddress = "";
    private boolean mBtNameKnown;
    private boolean mBtQueryRunning;

    /** 模拟键 {@link #USB_SIM_KEY} 变化时立刻 refresh（AVD 调试用）。 */
    private final ContentObserver mUsbSimObserver = new ContentObserver(mMain) {
        @Override
        public void onChange(boolean selfChange) {
            refresh();
        }
    };

    // 配对等待（主线程状态）。
    private Device mPending;
    /** 本次配对/选择完成后是否立刻发起 CarPlay 连接（true = 连接手机，false = 仅切换设备）。 */
    private boolean mPendingAutoCarPlay = true;
    private BroadcastReceiver mBondReceiver;
    private HandlerThread mWorkerThread;
    private Handler mWorker;

    private final Runnable mRestartDiscovery = new Runnable() {
        @Override
        public void run() {
            startDiscoveryInternal();
        }
    };

    private final Runnable mSimScanEnd = new Runnable() {
        @Override
        public void run() {
            refresh();
        }
    };

    private final Runnable mBondTimeout = new Runnable() {
        @Override
        public void run() {
            Device d = mPending;
            if (d != null) {
                Log.w(TAG, "bond timeout " + d.address);
                finishBond(false);
            }
        }
    };

    private final Runnable mDeferredCarPlayQuery = new Runnable() {
        @Override
        public void run() {
            if (mStartCount <= 0) {
                return;
            }
            try {
                CarPlayCore.queryState(mContext);
            } catch (Throwable t) {
                Log.w(TAG, "CarPlayCore.queryState failed: " + t);
            }
        }
    };

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleBroadcast(intent);
        }
    };

    public PhoneLinkSource(Context context) {
        Context app = context.getApplicationContext();
        mContext = app != null ? app : context;
    }

    public void addListener(Listener listener) {
        if (listener != null && !mListeners.contains(listener)) {
            mListeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        mListeners.remove(listener);
    }

    // ------------------------------------------------------------------ lifecycle

    /** 注册接收器（首个使用方）并立刻 {@link #refresh()}。 */
    public void start() {
        mStartCount++;
        if (!mReceiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_FOUND);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            filter.addAction(ACTION_CONNECT_PROGRESS);
            filter.addAction(ACTION_CONNECTED);
            filter.addAction(ACTION_CONNECT_FAILED);
            filter.addAction(ACTION_CONNECT_CANCEL);
            filter.addAction(ACTION_S311_STATE);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            mReceiverRegistered = com.android.systemui.core.perf.MainThreadAndObservers
                    .registerReceiverSafe(mContext, mReceiver, filter);
        }
        if (!mUsbObserverRegistered) {
            mUsbObserverRegistered = com.android.systemui.core.perf.MainThreadAndObservers
                    .registerObserverSafe(mContext, Settings.System.getUriFor(USB_SIM_KEY),
                            false, mUsbSimObserver);
        }
        if (mStartCount == 1) {
            mUsbKnown = false; // 首次 start：无论有无变化都回调一次当前 USB 值
            mBtLinkedKnown = false;
        }
        ensureBluetoothEnabled();
        refresh();
    }

    /** Refreshes CarPlay state after the user enters the phone/CarPlay feature. */
    public void requestCarPlayState() {
        if (mStartCount <= 0) {
            return;
        }
        mMain.removeCallbacks(mDeferredCarPlayQuery);
        mMain.post(mDeferredCarPlayQuery);
    }

    /**
     * 蓝牙被关时自动打开（对应 CarDeck 的 {@code ensureEnabledAsync()}）。{@code enable()} 本身是
     * 异步 API，这里直接调用并吞掉异常；开关结果由 {@code ACTION_STATE_CHANGED} 回到 refresh。
     */
    // KitKat uses manifest BLUETOOTH and BLUETOOTH_ADMIN for these adapter calls.
    @android.annotation.SuppressLint("MissingPermission")
    public void ensureBluetoothEnabled() {
        BluetoothAdapter adapter = adapter();
        if (adapter == null) {
            return;
        }
        try {
            if (adapter.isEnabled()) {
                return;
            }
            Log.i(TAG, "bluetooth off, enabling");
            if (!adapter.enable()) {
                Log.w(TAG, "bluetooth enable() returned false");
            }
        } catch (Throwable t) {
            Log.w(TAG, "bluetooth enable failed: " + t);
        }
    }

    /** 停扫描；最后一个使用方 stop 时注销接收器。 */
    @android.annotation.SuppressLint("MissingPermission")
    public void stop() {
        if (mStartCount > 0) {
            mStartCount--;
        }
        mMain.removeCallbacks(mRestartDiscovery);
        mMain.removeCallbacks(mSimScanEnd);
        if (mStartCount == 0) {
            mMain.removeCallbacks(mDeferredCarPlayQuery);
            mMain.removeCallbacks(mBondTimeout);
            mMain.removeCallbacks(mFoundRefreshDebounce);
            unregisterBondReceiver();
            mPending = null;
            mPendingAutoCarPlay = true;
        }
        mScanRounds = MAX_SCAN_ROUNDS;
        mSimScanUntil = 0;
        mScanning = false;
        BluetoothAdapter adapter = adapter();
        if (adapter != null && BluetoothCompat.canScan(mContext)) {
            try {
                adapter.cancelDiscovery();
            } catch (Throwable t) {
                Log.w(TAG, "cancelDiscovery failed: " + t);
            }
        }
        if (mStartCount == 0 && mReceiverRegistered) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(mContext, mReceiver);
            mReceiverRegistered = false;
        }
        if (mStartCount == 0 && mUsbObserverRegistered) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(mContext, mUsbSimObserver);
            mUsbObserverRegistered = false;
            mUsbKnown = false;
            mBtLinkedKnown = false;
        }
        if (mStartCount == 0 && mWorkerThread != null) {
            mWorkerThread.quit();
            mWorkerThread = null;
            mWorker = null;
            mBtQueryRunning = false;
        }
    }

    /** 重新扫描：重置轮数，蓝牙关着时先尝试打开。 */
    public void rescan() {
        mScanRounds = 0;
        mMain.removeCallbacks(mRestartDiscovery);
        if (simSpec() != null) {
            mSimScanUntil = SystemClock.uptimeMillis() + SIM_SCAN_MS;
            mMain.removeCallbacks(mSimScanEnd);
            mMain.postDelayed(mSimScanEnd, SIM_SCAN_MS + 20);
            refresh();
            return;
        }
        if (!BluetoothCompat.canConnect(mContext) || !BluetoothCompat.canScan(mContext)) {
            mScanning = false;
            refresh();
            notifyResult(false, "请在系统设置中允许访问附近设备");
            return;
        }
        BluetoothAdapter adapter = adapter();
        if (adapter == null) {
            refresh();
            return;
        }
        if (!ensureEnabled(adapter)) {
            refresh();
            notifyResult(false, "请先打开蓝牙");
            return;
        }
        startDiscoveryInternal();
        refresh();
    }

    // ------------------------------------------------------------------ state

    public List<Device> getDevices() {
        return new ArrayList<Device>(mDevices);
    }

    public boolean isScanning() {
        return mScanning || SystemClock.uptimeMillis() < mSimScanUntil;
    }

    /** 有蓝牙适配器或处于模拟模式；false 时弹窗显示「蓝牙不可用」空态。 */
    public boolean isBluetoothAvailable() {
        return mAvailable;
    }

    /** 当前已连接或已配对设备的蓝牙 MAC（大写），没有则返回 null。 */
    public String selectedPhoneAddress() {
        try {
            String saved = mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(PREF_ADDRESS, null);
            if (saved != null && saved.trim().length() > 0) {
                return upper(saved.trim());
            }
        } catch (Throwable ignored) {
            // fall through to live/device list
        }
        if (mBtAddress != null && mBtAddress.length() > 0) {
            return mBtAddress;
        }
        for (Device d : mDevices) {
            if ((d.connected || d.bonded) && d.address != null && d.address.length() > 0) {
                return upper(d.address);
            }
        }
        return null;
    }

    /** 当前已连接或已配对设备的名称，没有则返回 null。 */
    public String selectedPhoneName() {
        try {
            String saved = mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(PREF_NAME, null);
            if (saved != null && saved.trim().length() > 0) {
                return saved.trim();
            }
        } catch (Throwable ignored) {
            // fall through to live/device list
        }
        if (mBtName != null && mBtName.length() > 0) {
            return mBtName;
        }
        for (Device d : mDevices) {
            if ((d.connected || d.bonded) && d.name != null && d.name.length() > 0) {
                return d.name;
            }
        }
        return null;
    }

    public boolean isConnecting() {
        return mPending != null;
    }

    /** 兼容旧名：转调 {@link #isUsbPhonePresent()}。 */
    public boolean hasUsbPhone() {
        return isUsbPhonePresent();
    }

    /**
     * USB 上是否插着 iPhone：模拟键 {@link #USB_SIM_KEY} 有值时以它为准（{@code "1"} = 有），
     * 否则遍历 {@link UsbManager#getDeviceList()} 找 vendorId 1452（Apple）。
     */
    public boolean isUsbPhonePresent() {
        String sim = usbSimValue();
        if (sim != null) {
            return "1".equals(sim);
        }
        try {
            UsbManager usb = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (usb == null) {
                return false;
            }
            Map<String, UsbDevice> list = usb.getDeviceList();
            if (list == null) {
                return false;
            }
            for (UsbDevice device : list.values()) {
                if (device != null && device.getVendorId() == APPLE_VENDOR_ID) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "usb query failed: " + t);
        }
        return false;
    }

    /** 重建合并列表并通知 {@link Listener#onDevices}。 */
    public void refresh() {
        String sim = simSpec();
        List<Device> list;
        boolean scanning;
        if (sim != null) {
            list = parseSim(sim);
            scanning = SystemClock.uptimeMillis() < mSimScanUntil;
            mAvailable = true;
        } else {
            BluetoothAdapter adapter = adapter();
            mAvailable = adapter != null;
            list = adapter == null ? new ArrayList<Device>() : collect(adapter);
            scanning = adapter != null && mScanning;
        }
        sort(list);
        mDevices = list;
        List<Device> copy = Collections.unmodifiableList(new ArrayList<Device>(list));
        for (Listener l : snapshotListeners()) {
            l.onDevices(copy, scanning);
        }
        updateUsb();
        updateBtLinked();
        queryBtNameAsync();
    }

    /**
     * CarDeck 判定：存在已配对设备即视为「已连接」（优先 ACL 已连接的那台）。
     * 模拟模式下看 {@link Device} 的 bonded / connected 字段。
     */
    private boolean isBtLinked() {
        for (Device d : mDevices) {
            if (d.connected || d.bonded) {
                return true;
            }
        }
        return false;
    }

    /** 比较上次蓝牙已连接值，变化（或首次）时回调 {@link PairedListener#onBtLinked}；保证在主线程。 */
    private void updateBtLinked() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(new Runnable() {
                @Override
                public void run() {
                    updateBtLinked();
                }
            });
            return;
        }
        boolean linked = isBtLinked();
        if (mBtLinkedKnown && linked == mBtLinked) {
            return;
        }
        mBtLinkedKnown = true;
        mBtLinked = linked;
        Log.i(TAG, "bt linked=" + linked);
        for (Listener l : snapshotListeners()) {
            if (l instanceof PairedListener) {
                ((PairedListener) l).onBtLinked(linked);
            }
        }
    }

    /** USB 插入自动连接开关（1 = 允许，0 = 关闭，默认 1）。 */
    public static final String KEY_CARPLAY_USB_AUTO = CarDeckSettings.KEY_CARPLAY_USB_AUTO;
    /** 上车/配对后自动连接上次设备开关（1 = 允许，0 = 关闭，默认 1）。 */
    public static final String KEY_CARPLAY_AUTOCONNECT = CarDeckSettings.KEY_CARPLAY_AUTOCONNECT;

    public static boolean isAutoConnectEnabled(Context context) {
        return CarDeckSettings.isCarPlayAutoConnect(context);
    }

    public static boolean isUsbAutoConnectEnabled(Context context) {
        return CarDeckSettings.isCarPlayUsbAuto(context);
    }

    /** 忘记上次保存的设备（清 cardeck_phone SharedPreferences 的 phone_address / phone_name）。 */
    public static void forgetLastDevice(Context context) {
        if (context == null) return;
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(PREF_ADDRESS)
                    .remove(PREF_NAME)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "forgetLastDevice failed: " + t);
        }
    }

    /** USB 状态是否已有已知且为在位（仅在 {@link #updateUsb()} 探测后更新）。 */
    public boolean isUsbKnownPresent() {
        return mUsbKnown && mUsbPresent;
    }

    /** 比较上次 USB 值，变化（或首次）时回调 {@link UsbListener#onUsbChanged}；保证在主线程。 */
    private void updateUsb() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(new Runnable() {
                @Override
                public void run() {
                    updateUsb();
                }
            });
            return;
        }
        boolean wasKnown = mUsbKnown;
        boolean wasPresent = mUsbPresent;
        boolean present = isUsbPhonePresent();
        if (mUsbKnown && present == mUsbPresent) {
            return;
        }
        mUsbKnown = true;
        mUsbPresent = present;
        Log.i(TAG, "usb iPhone present=" + present);
        for (Listener l : snapshotListeners()) {
            if (l instanceof UsbListener) {
                ((UsbListener) l).onUsbChanged(present);
            }
        }
        // USB 插入自动连接判断点：仅在从无到有（且不是冷启动首次快照）且 cardeck_carplay_usb_auto != 0 时自动发起。
        if (present && wasKnown && !wasPresent) {
            if (isUsbAutoConnectEnabled(mContext)) {
                Log.i(TAG, "usb attached & cardeck_carplay_usb_auto=1 -> auto connect USB");
                connectUsb();
            } else {
                Log.i(TAG, "usb attached but cardeck_carplay_usb_auto=0 -> skip auto connect");
            }
        }
    }

    // ------------------------------------------------------------------ real connected device name

    /**
     * {@code coagent.bluetooth} → {@code IBluetoothHostInterface.getBtServiceClient()} (tx1) →
     * {@code IBtPhone.getConnectedDevice()} (tx25, [present][name][address][cod]) plus
     * {@code getHfpConnectStatus()} (tx39, 2 = connected). Runs off the main thread so a dead
     * binder can never freeze the desktop; the name is persisted to {@link #PREF_NAME} and pushed
     * to {@link NameListener}s. Missing client/binder clears the name → the card shows 未连接.
     */
    private void queryBtNameAsync() {
        if (mBtQueryRunning || simSpec() != null) {
            return;
        }
        mBtQueryRunning = true;
        worker().post(new Runnable() {
            @Override
            public void run() {
                final String[] result = readBtPhone();
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        mBtQueryRunning = false;
                        applyBtName(result[0], result[1], "1".equals(result[2]));
                    }
                });
            }
        });
    }

    private String[] readBtPhone() {
        IBinder host = null;
        IBinder phone = null;
        try {
            host = com.android.systemui.core.ipc.HiddenApiBridge.getService(BT_HOST_SERVICE);
            if (host == null || !host.isBinderAlive()) {
                Diag.data(mContext, "PHONE.bt", BT_HOST_SERVICE + " missing -> adapter fallback");
                return readBtPhoneFromAdapter();
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(BT_HOST_DESCRIPTOR);
                host.transact(TX_BT_HOST_GET_CLIENT, data, reply, 0);
                reply.readException();
                phone = reply.readStrongBinder();
            } finally {
                reply.recycle();
                data.recycle();
            }
            if (phone == null || !phone.isBinderAlive()) {
                Diag.data(mContext, "PHONE.bt", "getBtServiceClient null -> adapter fallback");
                return readBtPhoneFromAdapter();
            }
            String name = "";
            String address = "";
            boolean present = false;
            data = Parcel.obtain();
            reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(BT_PHONE_DESCRIPTOR);
                phone.transact(TX_BT_GET_CONNECTED_DEVICE, data, reply, 0);
                reply.readException();
                present = reply.readInt() != 0;
                if (present) {
                    name = reply.readString();
                    address = reply.readString();
                    reply.readInt(); // cod
                }
            } finally {
                reply.recycle();
                data.recycle();
            }
            int hfp;
            data = Parcel.obtain();
            reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(BT_PHONE_DESCRIPTOR);
                phone.transact(TX_BT_GET_HFP_STATUS, data, reply, 0);
                reply.readException();
                hfp = reply.readInt();
            } catch (Throwable ignored) {
                hfp = -1;
            } finally {
                reply.recycle();
                data.recycle();
            }
            boolean connected = present && (hfp == 2 || hfp < 0);
            String coagentName = name == null ? "" : name.trim();
            String coagentAddr = upper(address == null ? "" : address.trim());
            if (connected) {
                // 若用户在切换弹窗中明确选择了另一台已配对设备，且它不在 HFP 当前连接设备上，
                // 仍优先保留用户选择（除非当前 coagent 连接的正是那台设备或用户尚未选过）。
                String savedAddr = readSavedAddress();
                if (savedAddr != null && !savedAddr.equals(coagentAddr)) {
                    String[] adapterResult = readBtPhoneFromAdapter();
                    if ("1".equals(adapterResult[2]) && savedAddr.equals(upper(adapterResult[1]))) {
                        Diag.data(mContext, "PHONE.bt", "saved override name=" + adapterResult[0]
                                + " addr=" + adapterResult[1]
                                + " (coagent=" + coagentAddr + ")");
                        return adapterResult;
                    }
                }
            }
            if (!connected) {
                String[] adapterResult = readBtPhoneFromAdapter();
                if ("1".equals(adapterResult[2])) {
                    return adapterResult;
                }
            }
            Diag.data(mContext, "PHONE.bt", "present=" + present + " hfp=" + hfp
                    + " name=" + coagentName
                    + " addr=" + (coagentAddr == null ? "" : coagentAddr)
                    + " connected=" + connected);
            return new String[]{coagentName,
                    coagentAddr == null ? "" : coagentAddr, connected ? "1" : "0"};
        } catch (Throwable t) {
            Diag.data(mContext, "PHONE.bt", "query failed: " + t.getClass().getSimpleName());
            return readBtPhoneFromAdapter();
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private String[] readBtPhoneFromAdapter() {
        BluetoothAdapter adapter = adapter();
        if (adapter != null) {
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    List<Device> candidates = new ArrayList<Device>();
                    for (BluetoothDevice d : bonded) {
                        String addr = upper(d.getAddress());
                        if (addr == null) {
                            continue;
                        }
                        String name = d.getName();
                        if (name == null || name.trim().length() == 0) {
                            name = addr;
                        } else {
                            name = name.trim();
                        }
                        boolean connected = isTrackedConnected(addr) || isAclConnected(d);
                        candidates.add(new Device(name, addr, true, connected));
                    }
                    String savedAddr = readSavedAddress();
                    Device picked = pickPreferredBondedDevice(candidates, savedAddr);
                    if (picked != null) {
                        Diag.data(mContext, "PHONE.bt", "adapter selected name=" + picked.name
                                + " addr=" + picked.address
                                + " acl=" + picked.connected
                                + " saved=" + (savedAddr == null ? "" : savedAddr));
                        return new String[]{picked.name, picked.address, "1"};
                    }
                }
            } catch (Throwable t) {
                Diag.data(mContext, "PHONE.bt", "adapter fallback failed: "
                        + t.getClass().getSimpleName());
            }
        }
        return new String[]{"", "", "0"};
    }

    /**
     * 在已配对蓝牙设备中选出当前展示/使用的设备（无 {@code coagent.bluetooth} 时的回退策略）：
     * <ol>
     *   <li>若用户主动选过某台已配对设备（{@code savedAddress}），优先尊重该选择；</li>
     *   <li>否则优先 ACL 已连接的设备；</li>
     *   <li>否则取第一台有真实名字的已配对设备（或首台）。</li>
     * </ol>
     */
    static Device pickPreferredBondedDevice(List<Device> bondedDevices, String savedAddress) {
        if (bondedDevices == null || bondedDevices.isEmpty()) {
            return null;
        }
        String saved = upper(savedAddress);
        if (saved != null && saved.length() > 0) {
            for (Device d : bondedDevices) {
                if (d != null && d.bonded && saved.equals(upper(d.address))) {
                    return d;
                }
            }
        }
        for (Device d : bondedDevices) {
            if (d != null && d.bonded && d.connected) {
                return d;
            }
        }
        Device fallback = null;
        for (Device d : bondedDevices) {
            if (d != null && d.bonded) {
                if (d.hasRealName()) {
                    return d;
                }
                if (fallback == null) {
                    fallback = d;
                }
            }
        }
        return fallback;
    }

    private String readSavedAddress() {
        try {
            String saved = mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(PREF_ADDRESS, null);
            return saved == null || saved.trim().length() == 0 ? null : upper(saved.trim());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void applyBtName(String name, String address, boolean connected) {
        String cleanName = connected && name != null ? name.trim() : "";
        String cleanAddress = connected ? upper(address) : "";
        if (cleanAddress == null) {
            cleanAddress = "";
        }
        boolean changed = !mBtNameKnown || !cleanName.equals(mBtName)
                || !cleanAddress.equals(mBtAddress);
        mBtName = cleanName;
        mBtAddress = cleanAddress;
        mBtNameKnown = true;
        try {
            if (cleanName.length() > 0) {
                mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(PREF_NAME, cleanName)
                        .putString(PREF_ADDRESS, cleanAddress)
                        .apply();
            } else {
                mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .remove(PREF_NAME)
                        .remove(PREF_ADDRESS)
                        .apply();
            }
        } catch (Throwable t) {
            Log.w(TAG, "save bt name failed: " + t);
        }
        if (!changed) {
            return;
        }
        Diag.data(mContext, "PHONE.name", "name=" + cleanName + " connected=" + connected);
        for (Listener l : snapshotListeners()) {
            if (l instanceof NameListener) {
                ((NameListener) l).onBtName(cleanName, connected);
            }
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private List<Device> collect(BluetoothAdapter adapter) {
        Map<String, Device> merged = new LinkedHashMap<String, Device>();
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    String addr = upper(d.getAddress());
                    if (addr == null) {
                        continue;
                    }
                    String name = d.getName();
                    if (name == null || name.length() == 0) {
                        name = addr;
                    }
                    merged.put(addr, new Device(name, addr, true,
                            isTrackedConnected(addr) || isAclConnected(d)));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getBondedDevices failed: " + t);
        }
        for (Map.Entry<String, String> e : mFound.entrySet()) {
            String addr = e.getKey();
            if (merged.containsKey(addr)) {
                continue;
            }
            boolean bonded = false;
            try {
                bonded = adapter.getRemoteDevice(addr).getBondState() == BluetoothDevice.BOND_BONDED;
            } catch (Throwable ignored) {
                bonded = false;
            }
            String name = e.getValue();
            if (name == null || name.length() == 0) {
                name = addr;
            }
            merged.put(addr, new Device(name, addr, bonded, isTrackedConnected(addr)));
        }
        return new ArrayList<Device>(merged.values());
    }

    private static void sort(List<Device> list) {
        Collections.sort(list, new Comparator<Device>() {
            @Override
            public int compare(Device a, Device b) {
                if (a.connected != b.connected) {
                    return a.connected ? -1 : 1;
                }
                if (a.bonded != b.bonded) {
                    return a.bonded ? -1 : 1;
                }
                boolean an = a.hasRealName();
                boolean bn = b.hasRealName();
                if (an != bn) {
                    return an ? -1 : 1;
                }
                String x = a.name == null ? "" : a.name;
                String y = b.name == null ? "" : b.name;
                int c = x.compareToIgnoreCase(y);
                return c != 0 ? c : String.valueOf(a.address).compareTo(String.valueOf(b.address));
            }
        });
    }

    private static List<Device> parseSim(String spec) {
        Map<String, Device> merged = new LinkedHashMap<String, Device>();
        String[] entries = spec.split(";");
        for (String entry : entries) {
            if (entry == null || entry.trim().length() == 0) {
                continue;
            }
            String[] f = entry.split("\\|", -1);
            if (f.length < 2) {
                continue;
            }
            String addr = upper(f[1].trim());
            if (addr == null || addr.length() == 0) {
                continue;
            }
            String name = f[0].trim();
            if (name.length() == 0) {
                name = addr;
            }
            boolean bonded = f.length > 2 && "1".equals(f[2].trim());
            boolean connected = f.length > 3 && "1".equals(f[3].trim());
            merged.put(addr, new Device(name, addr, bonded, connected));
        }
        return new ArrayList<Device>(merged.values());
    }

    // ------------------------------------------------------------------ connect

    /** 连接设备：未配对先经典配对（异步等广播，最多 25s），然后保存选择并发起 CarPlay 无线连接。 */
    public void connect(final Device device) {
        connect(device, true);
    }

    /** 切换蓝牙设备：未配对先经典配对，成功后保存选择并更新面板显示，不立刻拉起 CarPlay。 */
    public void selectDevice(final Device device) {
        connect(device, false);
    }

    /**
     * 选择或连接设备。
     *
     * @param autoCarPlay {@code true} 表示配对/选中后立即发起 CarPlay 连接；
     *                    {@code false} 表示仅配对并切换当前蓝牙设备，回到状态 3 面板。
     */
    public void connect(final Device device, final boolean autoCarPlay) {
        if (device == null || device.address == null) {
            notifyResult(false, "设备无效");
            return;
        }
        if (mPending != null) {
            Log.i(TAG, "connect ignored, already connecting " + mPending.address);
            return;
        }
        mPending = device;
        mPendingAutoCarPlay = autoCarPlay;
        final BluetoothAdapter adapter = adapter();
        if (simSpec() != null) {
            // 模拟：未配对的模拟 1s 配对，随后照常保存选择（并按需发起 CarPlay）。
            if (device.bonded) {
                finishBond(true);
            } else {
                mMain.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (mPending == device) {
                            finishBond(true);
                        }
                    }
                }, SIM_BOND_MS);
            }
            return;
        }
        if (adapter == null) {
            mPending = null;
            notifyResult(false, "蓝牙不可用");
            return;
        }
        worker().post(new Runnable() {
            @Override
            public void run() {
                connectOnWorker(adapter, device);
            }
        });
    }

    /** 直接以 USB（有线）方式发起 CarPlay。主线程调用。 */
    public void connectUsb() {
        try {
            CarPlayCore.connect(mContext, CarPlayTransport.Mode.USB);
        } catch (Throwable t) {
            Log.w(TAG, "CarPlayCore.connect(USB) failed: " + t);
            notifyResult(false, "CarPlay 启动失败");
        }
    }

    /** 按 MAC 连接：转成 {@link Device} 后走 {@link #connect(Device)}。 */
    public void connectByMac(String mac) {
        connectByMac(mac, true);
    }

    /** 按 MAC 切换蓝牙设备（仅配对并保存，不自动发起 CarPlay）。 */
    public void selectDeviceByMac(String mac) {
        connectByMac(mac, false);
    }

    @android.annotation.SuppressLint("MissingPermission")
    private void connectByMac(String mac, boolean autoCarPlay) {
        String addr = upper(mac == null ? null : mac.trim());
        if (addr == null || !BluetoothAdapter.checkBluetoothAddress(addr)) {
            notifyResult(false, "MAC 地址无效");
            return;
        }
        boolean bonded = false;
        BluetoothAdapter adapter = adapter();
        if (adapter != null) {
            try {
                bonded = adapter.getRemoteDevice(addr).getBondState() == BluetoothDevice.BOND_BONDED;
            } catch (Throwable t) {
                Log.w(TAG, "getRemoteDevice failed: " + t);
            }
        }
        connect(new Device(addr, addr, bonded, false), autoCarPlay);
    }

    @android.annotation.SuppressLint("MissingPermission")
    private void connectOnWorker(BluetoothAdapter adapter, final Device device) {
        if (!ensureEnabled(adapter)) {
            postFinish(false, "请先打开蓝牙");
            return;
        }
        try {
            if (BluetoothCompat.canScan(mContext)) adapter.cancelDiscovery();
        } catch (Throwable ignored) {
            // discovery may not be running
        }
        final BluetoothDevice remote;
        try {
            remote = adapter.getRemoteDevice(device.address);
        } catch (Throwable t) {
            Log.w(TAG, "getRemoteDevice failed: " + t);
            postFinish(false, "MAC 地址无效");
            return;
        }
        int bond = BluetoothDevice.BOND_NONE;
        try {
            bond = remote.getBondState();
        } catch (Throwable ignored) {
            bond = BluetoothDevice.BOND_NONE;
        }
        if (bond == BluetoothDevice.BOND_BONDED) {
            mMain.post(new Runnable() {
                @Override
                public void run() {
                    if (mPending == device) {
                        finishBond(true);
                    }
                }
            });
            return;
        }
        // 先在主线程挂好接收器与超时，确认注册完成后再回工作线程发起 createBond，避免漏掉快速完成的广播。
        mMain.post(new Runnable() {
            @Override
            public void run() {
                if (mPending != device || mStartCount <= 0) {
                    return;
                }
                registerBondReceiver(device.address);
                mMain.removeCallbacks(mBondTimeout);
                mMain.postDelayed(mBondTimeout, BOND_TIMEOUT_MS);
                Handler w = mWorker;
                if (w != null) {
                    w.post(new Runnable() {
                        @Override
                        public void run() {
                            startBondOnWorker(remote, device);
                        }
                    });
                } else {
                    finishBond(false);
                }
            }
        });
    }

    @android.annotation.SuppressLint("MissingPermission")
    private void startBondOnWorker(BluetoothDevice remote, final Device device) {
        boolean started;
        try {
            // 隐藏 API：1 = TRANSPORT_BREDR（经典配对）；公开 createBond() 可能只配 LE。
            Object r = remote.getClass().getMethod("createBond", int.class).invoke(remote, 1);
            started = Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            try {
                started = remote.createBond();
            } catch (Throwable t2) {
                Log.w(TAG, "createBond failed: " + t2);
                started = false;
            }
        }
        int now = BluetoothDevice.BOND_NONE;
        try {
            now = remote.getBondState();
        } catch (Throwable ignored) {
            now = BluetoothDevice.BOND_NONE;
        }
        final int stateNow = now;
        final boolean ok = started;
        mMain.post(new Runnable() {
            @Override
            public void run() {
                if (mPending != device) {
                    return;
                }
                if (stateNow == BluetoothDevice.BOND_BONDED) {
                    finishBond(true);
                } else if (!ok && stateNow != BluetoothDevice.BOND_BONDING) {
                    finishBond(false);
                }
            }
        });
    }

    private void registerBondReceiver(final String address) {
        unregisterBondReceiver();
        mBondReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) {
                    return;
                }
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null || !address.equalsIgnoreCase(d.getAddress())) {
                    return;
                }
                int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,
                        BluetoothDevice.BOND_NONE);
                if (state == BluetoothDevice.BOND_BONDED) {
                    finishBond(true);
                } else if (state == BluetoothDevice.BOND_NONE) {
                    finishBond(false);
                }
            }
        };
        if (!com.android.systemui.core.perf.MainThreadAndObservers.registerReceiverSafe(
                mContext, mBondReceiver,
                new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))) {
            mBondReceiver = null;
        }
    }

    private void unregisterBondReceiver() {
        if (mBondReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(mContext, mBondReceiver);
            mBondReceiver = null;
        }
    }

    private void postFinish(final boolean ok, final String message) {
        mMain.post(new Runnable() {
            @Override
            public void run() {
                if (mPending == null) {
                    return;
                }
                mMain.removeCallbacks(mBondTimeout);
                unregisterBondReceiver();
                mPending = null;
                notifyResult(ok, message);
            }
        });
    }

    /** 主线程：配对结束。成功 → 保存选择、刷新面板显示，按需发起 CarPlay 连接。 */
    private void finishBond(boolean bonded) {
        Device device = mPending;
        boolean autoCarPlay = mPendingAutoCarPlay;
        mMain.removeCallbacks(mBondTimeout);
        unregisterBondReceiver();
        mPending = null;
        mPendingAutoCarPlay = true;
        if (device == null) {
            return;
        }
        if (!bonded) {
            notifyResult(false, "配对失败");
            refresh();
            return;
        }
        String addr = upper(device.address);
        String name = device.name == null || device.name.length() == 0 ? addr : device.name;
        applyBtName(name, addr, true);
        // connect() / connectByMac() are explicit user-initiated taps from BtPickerDialog:
        // always honour user intent even when boot/on-entry auto-connect is disabled.
        if (autoCarPlay) {
            try {
                CarPlayCore.connect(mContext, CarPlayTransport.Mode.DIRECT, addr, name);
            } catch (Throwable t) {
                Log.w(TAG, "CarPlayCore.connect failed: " + t);
                notifyResult(false, "CarPlay 启动失败");
                return;
            }
        }
        notifyResult(true, null);
        refresh();
    }

    private static final long ACTION_FOUND_DEBOUNCE_MS = 250L;
    private final Runnable mFoundRefreshDebounce = new Runnable() {
        @Override
        public void run() {
            if (mStartCount > 0) {
                refresh();
            }
        }
    };

    // ------------------------------------------------------------------ broadcasts

    @android.annotation.SuppressLint("MissingPermission")
    private void handleBroadcast(Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) {
            return;
        }
        if (BluetoothDevice.ACTION_FOUND.equals(action)) {
            if (!BluetoothCompat.canScan(mContext) || !BluetoothCompat.canConnect(mContext)) return;
            BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String addr = d == null ? null : upper(d.getAddress());
            if (addr != null) {
                String name = null;
                try {
                    name = d.getName();
                } catch (Throwable ignored) {
                    name = null;
                }
                if (name == null || name.length() == 0) {
                    name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
                }
                String old = mFound.get(addr);
                if (name == null || name.length() == 0) {
                    name = old;
                }
                mFound.put(addr, name);
                mMain.removeCallbacks(mFoundRefreshDebounce);
                mMain.postDelayed(mFoundRefreshDebounce, ACTION_FOUND_DEBOUNCE_MS);
            }
        } else if (BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(action)) {
            mScanning = true;
            refresh();
        } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
            mScanning = false;
            mMain.removeCallbacks(mRestartDiscovery);
            if (mScanRounds < MAX_SCAN_ROUNDS && mStartCount > 0) {
                mMain.postDelayed(mRestartDiscovery, RESCAN_DELAY_MS);
            }
            refresh();
        } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                || BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
            BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String addr = d == null ? null : upper(d.getAddress());
            if (addr != null) {
                synchronized (mConnected) {
                    if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                        mConnected.add(addr);
                    } else {
                        mConnected.remove(addr);
                    }
                }
            }
            refresh();
        } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)
                || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_OFF) {
                    mScanning = false;
                    synchronized (mConnected) {
                        mConnected.clear();
                    }
                }
            }
            refresh();
        } else if (ACTION_CONNECT_PROGRESS.equals(action)) {
            notifyCarPlay(STATE_CONNECTING, intent.getStringExtra(EXTRA_CONNECT_STAGE));
        } else if (ACTION_CONNECTED.equals(action)) {
            boolean queryOnly = intent.getBooleanExtra("state_query_only", false);
            notifyCarPlay(STATE_CONNECTED, queryOnly ? "query_only" : null);
        } else if (ACTION_CONNECT_FAILED.equals(action)) {
            // 先让状态回到未连接（图标复位），再把失败原因交给卡片做 3 秒红字提示。
            String message = intent.getStringExtra(EXTRA_FAILURE_MESSAGE);
            notifyCarPlay(STATE_DISCONNECTED, message);
            notifyResult(false, message);
        } else if (ACTION_CONNECT_CANCEL.equals(action)) {
            notifyCarPlay(STATE_DISCONNECTED, null);
        } else if (ACTION_S311_STATE.equals(action)) {
            String state = intent.getStringExtra("state");
            String detail = intent.getStringExtra("detail");
            if (STATE_DISCONNECTED.equals(state)) {
                notifyCarPlay(STATE_DISCONNECTED, detail);
            }
        } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)
                || UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
            refresh(); // refresh 末尾比较 USB 值，变化时回调 onUsbChanged
        }
    }

    // ------------------------------------------------------------------ helpers

    @android.annotation.SuppressLint("MissingPermission")
    private void startDiscoveryInternal() {
        if (!BluetoothCompat.canScan(mContext)) return;
        BluetoothAdapter adapter = adapter();
        if (adapter == null || mStartCount <= 0 || mScanRounds >= MAX_SCAN_ROUNDS) {
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                return;
            }
            if (adapter.isDiscovering()) {
                mScanning = true;
                return;
            }
            mScanRounds++;
            boolean ok = adapter.startDiscovery();
            if (ok) {
                mScanning = true;
            }
            Log.i(TAG, "startDiscovery round " + mScanRounds + " ok=" + ok);
        } catch (Throwable t) {
            Log.w(TAG, "startDiscovery failed: " + t);
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private boolean ensureEnabled(BluetoothAdapter adapter) {
        try {
            if (adapter.isEnabled()) {
                return true;
            }
            int state = adapter.getState();
            if (state == BluetoothAdapter.STATE_TURNING_ON) {
                return true;
            }
            return adapter.enable();
        } catch (Throwable t) {
            Log.w(TAG, "enable bluetooth failed: " + t);
            return false;
        }
    }

    private static boolean isAclConnected(BluetoothDevice device) {
        try {
            Object r = device.getClass().getMethod("isConnected").invoke(device);
            return Boolean.TRUE.equals(r);
        } catch (Throwable ignored) {
            return false; // hidden before API 21
        }
    }

    private BluetoothAdapter adapter() {
        if (!BluetoothCompat.canConnect(mContext)) return null;
        if (mAdapter == null) {
            try {
                mAdapter = BluetoothAdapter.getDefaultAdapter();
            } catch (Throwable t) {
                mAdapter = null;
            }
        }
        return mAdapter;
    }

    private String simSpec() {
        try {
            String s = Settings.System.getString(mContext.getContentResolver(), SIM_KEY);
            return s == null || s.trim().length() == 0 ? null : s.trim();
        } catch (Throwable t) {
            return null;
        }
    }

    /** {@link #USB_SIM_KEY} 的值（trim 后）；未设置或为空返回 null。 */
    private String usbSimValue() {
        try {
            String s = Settings.System.getString(mContext.getContentResolver(), USB_SIM_KEY);
            return s == null || s.trim().length() == 0 ? null : s.trim();
        } catch (Throwable t) {
            return null;
        }
    }

    private Handler worker() {
        if (mWorker == null) {
            mWorkerThread = new HandlerThread("cardeck-phone-link");
            mWorkerThread.start();
            mWorker = new Handler(mWorkerThread.getLooper());
        }
        return mWorker;
    }

    private List<Listener> snapshotListeners() {
        return new ArrayList<Listener>(mListeners);
    }

    private void notifyCarPlay(String state, String detail) {
        for (Listener l : snapshotListeners()) {
            l.onCarPlayState(state, detail);
        }
    }

    private void notifyResult(boolean ok, String message) {
        for (Listener l : snapshotListeners()) {
            l.onConnectResult(ok, message);
        }
    }

    private boolean isTrackedConnected(String addr) {
        synchronized (mConnected) {
            return mConnected.contains(addr);
        }
    }

    private static String upper(String s) {
        return s == null ? null : s.toUpperCase(Locale.US);
    }
}
