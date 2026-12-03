package com.android.systemui.launcher.home;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 「选择蓝牙设备」弹窗：顶栏（标题 + 输入 MAC）/ 状态行（扫描状态 + 重新扫描）/ 设备列表 / 底栏（提示 + 取消）。
 * 点行 = {@link PhoneLinkSource#connect}（未配对先经典配对，再发起 CarPlay 无线连接）；
 * 「输入 MAC」打开二级弹窗，校验通过后 {@link PhoneLinkSource#connectByMac} 并关闭两个弹窗。
 *
 * <p>{@link #show()} 时 {@code source.start()}（并开一轮扫描），{@link #dismiss()} 时 {@code source.stop()}。
 */
public final class BtPickerDialog extends Dialog implements PhoneLinkSource.Listener {

    private static final String TAG = "CarDeck.BtPicker";

    private static final int PANEL_FILL = 0xFA1B2431;
    private static final int PANEL_STROKE = 0x33FFFFFF;
    private static final int DIVIDER = 0x1FFFFFFF;
    private static final int WHITE = 0xFFFFFFFF;
    private static final int TEXT_SUB = 0xCCFFFFFF;
    private static final int TEXT_DIM = 0x80FFFFFF;
    private static final int TEXT_HINT = 0x66FFFFFF;
    private static final int MAC_BUTTON = 0x99BBE8FF;
    private static final int BLUE = CarDeckTheme.SEMANTIC_INFO;
    private static final int GREEN = CarDeckTheme.SEMANTIC_OK;
    private static final int ERROR = CarDeckTheme.SEMANTIC_DANGER;
    private static final int CONNECT_FILL = 0xFF3D6BFF;

    private static final String MAC_PATTERN = "^([0-9A-F]{2}:){5}[0-9A-F]{2}$";

    private final PhoneLinkSource mSource;
    /** true 表示在已连接态用于切换当前蓝牙设备（选中后不立刻拉起 CarPlay）。 */
    private final boolean mSelectOnly;
    private final float mDensity;
    private final CarDeckTheme.Palette mPalette;
    private final DeviceAdapter mAdapter = new DeviceAdapter();
    private final List<PhoneLinkSource.Device> mDevices = new ArrayList<PhoneLinkSource.Device>();

    private TextView mStatus;
    private TextView mEmpty;
    private FrameLayout mListBox;
    private boolean mScanning;
    /** 正在连接的 MAC（大写）；非空时忽略行点击。 */
    private String mConnectingAddress;
    private boolean mStarted;
    private Dialog mMacDialog;

    public BtPickerDialog(Context context, PhoneLinkSource source) {
        this(context, source, false);
    }

    public BtPickerDialog(Context context, PhoneLinkSource source, boolean selectOnly) {
        super(context);
        mSource = source;
        mSelectOnly = selectOnly;
        mDensity = 1f; // 设计基准=物理像素, 不再乘 density
        mPalette = CarDeckTheme.current(context);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCanceledOnTouchOutside(true);
        setContentView(buildContent(context));
        setupWindow(getWindow(), dp(520));
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void show() {
        if (isShowing()) {
            return;
        }
        super.show();
        if (!mStarted) {
            mStarted = true;
            mSource.addListener(this);
            mSource.start();
            mSource.rescan();
        }
    }

    @Override
    public void dismiss() {
        if (mMacDialog != null && mMacDialog.isShowing()) {
            try {
                mMacDialog.dismiss();
            } catch (Throwable ignored) {
                // window already gone
            }
        }
        mMacDialog = null;
        if (mStarted) {
            mStarted = false;
            mSource.removeListener(this);
            mSource.stop();
        }
        try {
            super.dismiss();
        } catch (Throwable t) {
            Log.w(TAG, "dismiss failed: " + t);
        }
    }

    // ------------------------------------------------------------------ PhoneLinkSource.Listener

    @Override
    public void onDevices(List<PhoneLinkSource.Device> devices, boolean scanning) {
        mDevices.clear();
        if (devices != null) {
            mDevices.addAll(devices);
        }
        mScanning = scanning;
        updateStatus();
        updateEmpty();
        mAdapter.notifyDataSetChanged();
    }

    @Override
    public void onCarPlayState(String state, String detail) {
        // 弹窗只关心配对 / 发起结果；CarPlay 进度由卡片显示。
    }

    @Override
    public void onConnectResult(boolean ok, String message) {
        mConnectingAddress = null;
        mAdapter.notifyDataSetChanged();
        if (ok) {
            dismiss();
            return;
        }
        if (mStatus != null && message != null) {
            mStatus.setText(message);
            mStatus.setTextColor(ERROR);
        }
    }

    // ------------------------------------------------------------------ content

    private View buildContent(final Context context) {
        final int maxHeight = dp(600);
        LinearLayout root = new LinearLayout(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int capped = mode == MeasureSpec.UNSPECIFIED ? maxHeight : Math.min(size, maxHeight);
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped,
                        mode == MeasureSpec.EXACTLY ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST));
            }
        };
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundDrawable(panelBackground());
        root.setPadding(0, 0, 0, 0);

        // 1. 顶栏
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(24), 0, dp(24), 0);
        root.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(60)));
        TextView title = text(context, mSelectOnly ? "切换蓝牙设备" : "选择蓝牙设备", 20, mPalette.textPrimary);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView macButton = outlineButton(context, "输入 MAC", 14, mPalette.textPrimary, mPalette.accent, 10, 14, 7);
        macButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showMacDialog();
            }
        });
        top.addView(macButton);

        // 2. 分割线
        root.addView(divider(context), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // 3. 状态行
        LinearLayout statusRow = new LinearLayout(context);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(dp(24), 0, dp(24), 0);
        root.addView(statusRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34)));
        mStatus = text(context, "正在扫描…", 13, mPalette.textSecondary);
        mStatus.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(mStatus, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView rescan = text(context, "重新扫描", 13, mPalette.accent);
        rescan.setGravity(Gravity.CENTER_VERTICAL);
        rescan.setPadding(dp(8), 0, 0, 0);
        rescan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mSource.rescan();
            }
        });
        statusRow.addView(rescan, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 4. 列表 + 5. 空态（列表区内居中）。高度按条数自适应：3 行起、最多 6 行可见。
        FrameLayout listBox = new FrameLayout(context);
        mListBox = listBox;
        root.addView(listBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(380)));
        ListView list = new ListView(context);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setSelector(new ColorDrawable(0x00000000));
        list.setCacheColorHint(0x00000000);
        list.setPadding(dp(12), 0, dp(12), 0);
        list.setClipToPadding(false);
        list.setVerticalFadingEdgeEnabled(false);
        list.setAdapter(mAdapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                onDeviceClicked(position);
            }
        });
        listBox.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mEmpty = new TextView(context);
        mEmpty.setTextColor(mPalette.textMuted);
        mEmpty.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13));
        mEmpty.setGravity(Gravity.CENTER);
        mEmpty.setLineSpacing(dp(4), 1f);
        listBox.addView(mEmpty, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        list.setEmptyView(mEmpty);
        updateEmpty();

        // 6. 底栏
        LinearLayout bottom = new LinearLayout(context);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(24), 0, dp(24), 0);
        root.addView(bottom, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        bottom.addView(text(context, "CarPlay 需要 iPhone", 12, mPalette.textMuted),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView cancel = outlineButton(context, "取消", 14, mPalette.textPrimary, mPalette.cardStroke, 12, 14, 7);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        });
        bottom.addView(cancel);
        return root;
    }

    private void onDeviceClicked(int position) {
        if (mConnectingAddress != null || mSource.isConnecting()) {
            return;
        }
        if (position < 0 || position >= mDevices.size()) {
            return;
        }
        PhoneLinkSource.Device device = mDevices.get(position);
        mConnectingAddress = device.address == null ? null
                : device.address.toUpperCase(Locale.US);
        mAdapter.notifyDataSetChanged();
        if (mSelectOnly) {
            mSource.selectDevice(device);
        } else {
            mSource.connect(device);
        }
    }

    private void updateStatus() {
        if (mStatus == null) {
            return;
        }
        mStatus.setTextColor(mPalette.textSecondary);
        mStatus.setText(mScanning ? "正在扫描…" : "已发现 " + mDevices.size() + " 台设备");
        // 列表区随条数收放：3 行起、6 行封顶，避免底下留一大块空。
        if (mListBox != null) {
            int rows = Math.max(3, Math.min(6, mDevices.size()));
            ViewGroup.LayoutParams lp = mListBox.getLayoutParams();
            int height = dp(rows * 64);
            if (lp != null && lp.height != height) {
                lp.height = height;
                mListBox.setLayoutParams(lp);
            }
        }
    }

    private void updateEmpty() {
        if (mEmpty == null) {
            return;
        }
        mEmpty.setText(mSource.isBluetoothAvailable()
                ? "正在搜索附近的设备…\n请打开手机蓝牙并保持可被发现"
                : "蓝牙不可用\n请检查车机蓝牙模块");
    }

    // ------------------------------------------------------------------ 输入 MAC

    private void showMacDialog() {
        if (mMacDialog != null && mMacDialog.isShowing()) {
            return;
        }
        final Context context = getContext();
        final Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundDrawable(panelBackground());
        root.setPadding(dp(24), dp(20), dp(24), dp(20));

        root.addView(text(context, "输入设备 MAC", 18, mPalette.textPrimary));

        final EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        input.setSingleLine(true);
        input.setHint("AA:BB:CC:DD:EE:FF");
        input.setHintTextColor(mPalette.textMuted);
        input.setTextColor(mPalette.textPrimary);
        input.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(18));
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setBackgroundDrawable(GlassSurface.forInset(mPalette, dp(16)));
        input.setPadding(dp(16), 0, dp(16), 0);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(17)});
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        inputParams.topMargin = dp(16);
        root.addView(input, inputParams);

        final TextView error = text(context, "MAC 格式应为 AA:BB:CC:DD:EE:FF", 13, ERROR);
        error.setVisibility(View.GONE);
        LinearLayout.LayoutParams errorParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errorParams.topMargin = dp(8);
        root.addView(error, errorParams);

        input.addTextChangedListener(new MacFormatter(input, error));

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams buttonsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonsParams.topMargin = dp(20);
        root.addView(buttons, buttonsParams);

        TextView cancel = outlineButton(context, "取消", 14, mPalette.textPrimary, mPalette.cardStroke, 12, 14, 0);
        cancel.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(0, dp(44), 1f);
        cancelParams.rightMargin = dp(12);
        buttons.addView(cancel, cancelParams);

        TextView connect = text(context, "连接", 16, WHITE);
        connect.setGravity(Gravity.CENTER);
        connect.setBackgroundDrawable(GlassSurface.pillButtonDrawable(mPalette, true, dp(22)));
        buttons.addView(connect, new LinearLayout.LayoutParams(0, dp(44), 1f));

        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        connect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String mac = input.getText().toString().trim().toUpperCase(Locale.US);
                if (!mac.matches(MAC_PATTERN)) {
                    error.setVisibility(View.VISIBLE);
                    return;
                }
                error.setVisibility(View.GONE);
                if (mSelectOnly) {
                    mSource.selectDeviceByMac(mac);
                } else {
                    mSource.connectByMac(mac);
                }
                dialog.dismiss();
                BtPickerDialog.this.dismiss();
            }
        });

        dialog.setContentView(root);
        setupWindow(dialog.getWindow(), dp(460));
        Window window = dialog.getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        }
        mMacDialog = dialog;
        try {
            dialog.show();
            input.requestFocus();
        } catch (Throwable t) {
            Log.w(TAG, "show mac dialog failed: " + t);
            mMacDialog = null;
        }
    }

    /** 只保留 0-9A-F（小写转大写），每 2 位插一个 {@code :}，最多 12 位十六进制 = 17 字符。 */
    private static final class MacFormatter implements TextWatcher {
        private final EditText mInput;
        private final TextView mError;
        private boolean mSelf;

        MacFormatter(EditText input, TextView error) {
            mInput = input;
            mError = error;
        }

        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }

        @Override
        public void afterTextChanged(Editable s) {
            if (mSelf) {
                return;
            }
            StringBuilder hex = new StringBuilder(12);
            for (int i = 0; i < s.length() && hex.length() < 12; i++) {
                char c = Character.toUpperCase(s.charAt(i));
                if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F')) {
                    hex.append(c);
                }
            }
            StringBuilder out = new StringBuilder(17);
            for (int i = 0; i < hex.length(); i++) {
                if (i > 0 && i % 2 == 0) {
                    out.append(':');
                }
                out.append(hex.charAt(i));
            }
            String formatted = out.toString();
            if (!formatted.equals(s.toString())) {
                mSelf = true;
                s.replace(0, s.length(), formatted);
                mSelf = false;
                mInput.setSelection(s.length());
            }
            if (mError.getVisibility() == View.VISIBLE) {
                mError.setVisibility(View.GONE);
            }
        }
    }

    // ------------------------------------------------------------------ list adapter

    private final class DeviceAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return mDevices.size();
        }

        @Override
        public Object getItem(int position) {
            return mDevices.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row;
            if (convertView == null || !(convertView.getTag() instanceof Row)) {
                row = new Row(parent.getContext());
                convertView = row.root;
                convertView.setTag(row);
            } else {
                row = (Row) convertView.getTag();
            }
            row.bind(mDevices.get(position));
            return convertView;
        }
    }

    private final class Row {
        final LinearLayout root;
        final TextView name;
        final TextView mac;
        final TextView chip;
        final GradientDrawable chipBg;

        Row(Context context) {
            root = new LinearLayout(context);
            root.setOrientation(LinearLayout.HORIZONTAL);
            root.setGravity(Gravity.CENTER_VERTICAL);
            root.setPadding(dp(12), 0, dp(12), 0);
            root.setLayoutParams(new ListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));
            root.setMinimumHeight(dp(64));

            LinearLayout column = new LinearLayout(context);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setGravity(Gravity.CENTER_VERTICAL);
            root.addView(column, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            name = text(context, "", 18, mPalette.textPrimary);
            name.setEllipsize(TextUtils.TruncateAt.END);
            column.addView(name, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            mac = text(context, "", 13, mPalette.textSecondary);
            LinearLayout.LayoutParams macParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            macParams.topMargin = dp(2);
            column.addView(mac, macParams);

            chip = text(context, "", 12, TEXT_HINT);
            chip.setGravity(Gravity.CENTER);
            chipBg = new GradientDrawable();
            chipBg.setCornerRadius(dp(8));
            chip.setBackgroundDrawable(chipBg);
            chip.setPadding(dp(8), dp(3), dp(8), dp(3));
            LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chipParams.leftMargin = dp(12);
            root.addView(chip, chipParams);
        }

        void bind(PhoneLinkSource.Device d) {
            String addr = d.address == null ? "" : d.address.toUpperCase(Locale.US);
            String currentAddr = mSource.selectedPhoneAddress();
            boolean isCurrent = mSelectOnly && currentAddr != null && currentAddr.equalsIgnoreCase(addr);
            name.setText(d.name == null || d.name.length() == 0 ? addr : d.name);
            mac.setText(addr);
            if (mConnectingAddress != null && mConnectingAddress.equals(addr)) {
                chip.setText(mSelectOnly ? "切换中…" : "连接中…");
                chip.setTextColor(mPalette.accentBright);
                chipBg.setColor(mPalette.accentSoft);
                chipBg.setStroke(1, android.graphics.Color.argb(0x70,
                        android.graphics.Color.red(mPalette.accentBright),
                        android.graphics.Color.green(mPalette.accentBright),
                        android.graphics.Color.blue(mPalette.accentBright)));
            } else if (isCurrent) {
                chip.setText("当前设备");
                chip.setTextColor(GREEN);
                chipBg.setColor(0x2E3DD68C);
                chipBg.setStroke(1, 0x663DD68C);
            } else if (d.connected) {
                chip.setText("已连接");
                chip.setTextColor(GREEN);
                chipBg.setColor(0x2E3DD68C);
                chipBg.setStroke(1, 0x663DD68C);
            } else if (d.bonded) {
                chip.setText("已配对");
                chip.setTextColor(mPalette.accentBright);
                chipBg.setColor(mPalette.accentSoft);
                chipBg.setStroke(1, android.graphics.Color.argb(0x55,
                        android.graphics.Color.red(mPalette.accent),
                        android.graphics.Color.green(mPalette.accent),
                        android.graphics.Color.blue(mPalette.accent)));
            } else {
                chip.setText("未配对");
                chip.setTextColor(mPalette.textMuted);
                chipBg.setColor(mPalette.chipFill);
                chipBg.setStroke(1, 0x33FFFFFF);
            }
            boolean busy = mConnectingAddress != null;
            root.setAlpha(busy && !mConnectingAddress.equals(addr) ? 0.5f : 1f);
            root.setContentDescription(name.getText() + " " + addr + " " + chip.getText());
        }
    }

    // ------------------------------------------------------------------ helpers

    private void setupWindow(Window window, int widthPx) {
        if (window == null) {
            return;
        }
        // KitKat 的 Dialog 主题会把 windowBackground 画在 DecorView 上（直角深色矩形），
        // 面板自己的圆角描边压不住它，四个角会露出方角。这里把 window 与 DecorView 都清成透明，
        // 只让根布局的圆角背景可见。
        window.setBackgroundDrawable(new ColorDrawable(0x00000000));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.45f);
        window.setGravity(Gravity.CENTER);
        window.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT);
        View decor = window.getDecorView();
        if (decor != null) {
            decor.setBackgroundDrawable(null);
        }
    }

    private Drawable panelBackground() {
        return GlassSurface.forDialog(mPalette, dp(GlassSurface.RADIUS_DIALOG));
    }

    private View divider(Context context) {
        View v = new View(context);
        int c = mPalette.cardStroke;
        v.setBackgroundColor(android.graphics.Color.argb(0x40,
                android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c)));
        return v;
    }

    private TextView text(Context context, String value, int sizeDp, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(sizeDp));
        view.setSingleLine(true);
        return view;
    }

    private TextView outlineButton(Context context, String label, int sizeDp, int textColor,
            int strokeColor, int radiusDp, int padH, int padV) {
        TextView button = text(context, label, sizeDp, textColor);
        button.setGravity(Gravity.CENTER);
        button.setBackgroundDrawable(GlassSurface.pillButtonDrawable(mPalette, false, dp(22)));
        button.setPadding(dp(padH + 4), dp(padV), dp(padH + 4), dp(padV));
        button.setClickable(true);
        return button;
    }

    private int dp(float value) {
        return Math.round(value * mDensity);
    }
}
