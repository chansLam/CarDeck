package com.android.systemui.softsettings;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.carplay.CarPlayCore;
import com.android.systemui.carplay.CarPlayTransport;
import com.android.systemui.ui.CarDeckSettings;

/**
 * Tab 2 — 「CarPlay」: borderless two-column single-screen Liquid Glass layout modeled directly
 * after CarDeck, exposing strictly the 10 CarPlay settings:
 * <ol>
 *   <li>显示尺寸（大 / 中 / 小 → 250 / 300 / 350 mm）</li>
 *   <li>缩放（50% / 75% / 100% / 125% / 150%）</li>
 *   <li>帧率（15 fps（最省） / 30 fps（较省））</li>
 *   <li>程序栏（自动 / 驾驶员一侧 / 底部）</li>
 *   <li>媒体声道（声道 0..10，默认 3）</li>
 *   <li>导航声道（声道 0..10，默认 10）</li>
 *   <li>通话声道（声道 0..10，默认 5）</li>
 *   <li>通话回声消除（开关，默认关）</li>
 *   <li>开机自动连接（开关，默认开）</li>
 *   <li>平滑视频（开关，默认关）</li>
 * </ol>
 */
final class CarPlayTabController {

    private static final String ACTION_CONNECTED = "com.android.systemui.carplay.CONNECTED";
    private static final String ACTION_CONNECT_CANCEL = "com.android.systemui.carplay.CONNECT_CANCEL";
    private static final String ACTION_CONNECT_FAILED = "com.android.systemui.carplay.CONNECT_FAILED";
    private static final String ACTION_S311_STATE = "com.s311.carplay.action.STATE";

    private static final String[] SCALE_LABELS = {"50%", "75%", "100%", "125%", "150%"};
    private static final String[] FPS_LABELS = {"15 fps（最省）", "30 fps（较省）", "60 fps（性能不足自动降 30）"};
    private static final String[] CHANNEL_LABELS = buildChannelLabels();

    private final Activity mActivity;
    private final SettingsUiKit mUi;

    private SettingsUiKit.DropdownTrigger mConnectionModeDropdown;
    private SettingsUiKit.DropdownTrigger mSizeDropdown;
    private SettingsUiKit.DropdownTrigger mScaleDropdown;
    private SettingsUiKit.DropdownTrigger mFpsDropdown;
    private SettingsUiKit.DropdownTrigger mDockDropdown;
    private SettingsUiKit.DropdownTrigger mMediaChannelDropdown;
    private SettingsUiKit.DropdownTrigger mNavChannelDropdown;
    private SettingsUiKit.DropdownTrigger mCallChannelDropdown;
    private SettingsUiKit.Pill mCallEchoPill;
    private SettingsUiKit.Pill mAutoConnectPill;
    private SettingsUiKit.Pill mSmoothVideoPill;
    private TextView mSessionStatusText;
    private TextView mOpenCarPlayBtn;

    private boolean mActive;
    private boolean mSessionConnected;
    private boolean mSessionConnecting;
    private String mSessionStage = "";
    private boolean mReceiverRegistered;

    private final BroadcastReceiver mStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (ACTION_CONNECTED.equals(action)) {
                mSessionConnected = true;
                mSessionConnecting = false;
                mSessionStage = "";
                updateSessionStatusUi();
            } else if ("com.android.systemui.carplay.CONNECT_PROGRESS".equals(action)) {
                mSessionConnected = false;
                mSessionConnecting = true;
                String stage = intent.getStringExtra("connect_stage");
                mSessionStage = stage == null ? "" : stage;
                updateSessionStatusUi();
            } else if (ACTION_CONNECT_CANCEL.equals(action) || ACTION_CONNECT_FAILED.equals(action)) {
                mSessionConnected = false;
                mSessionConnecting = false;
                mSessionStage = "";
                updateSessionStatusUi();
            } else if (ACTION_S311_STATE.equals(action)) {
                String state = intent.getStringExtra("state");
                mSessionConnected = "connected".equals(state);
                mSessionConnecting = "connecting".equals(state);
                updateSessionStatusUi();
            }
        }
    };

    CarPlayTabController(Activity activity, SettingsUiKit ui) {
        mActivity = activity;
        mUi = ui;
    }

    private static String[] buildChannelLabels() {
        int count = CarDeckSettings.CARPLAY_CHANNEL_MAX - CarDeckSettings.CARPLAY_CHANNEL_MIN + 1;
        String[] labels = new String[count];
        for (int i = 0; i < count; i++) {
            labels[i] = "声道 " + (CarDeckSettings.CARPLAY_CHANNEL_MIN + i);
        }
        return labels;
    }

    View buildView() {
        LinearLayout outer = new LinearLayout(mActivity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(mUi.dp(8), mUi.dp(8), mUi.dp(12), mUi.dp(8));

        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.HORIZONTAL);

        // Left column: 连接方式 / 显示尺寸 / 缩放 / 帧率 / 程序栏 / 平滑视频
        LinearLayout leftCol = new LinearLayout(mActivity);
        leftCol.setOrientation(LinearLayout.VERTICAL);

        SettingsUiKit.DropdownTrigger[] connOut = new SettingsUiKit.DropdownTrigger[1];
        leftCol.addView(mUi.flatDropdownRow(
                "连接方式", CarDeckSettings.CARPLAY_CONN_NAMES, mUi.dp(240), mUi.dp(46), 19, connOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        if (index < 0 || index >= CarDeckSettings.CARPLAY_CONN_KEYS.length) return;
                        final String targetMode = CarDeckSettings.CARPLAY_CONN_KEYS[index];
                        final String prevMode = CarDeckSettings.getCarPlayConnectionMode(mActivity);
                        if (targetMode.equals(prevMode)) return;
                        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_CARPLAY_CONNECTION_MODE, targetMode);
                        refresh();
                        try {
                            CarPlayCore.switchConnectionMode(mActivity, targetMode, true);
                        } catch (Throwable ignored) {
                        }
                    }
                }), rowLp());
        mConnectionModeDropdown = connOut[0];
        leftCol.addView(mUi.divider(), hDivLp());

        SettingsUiKit.DropdownTrigger[] sizeOut = new SettingsUiKit.DropdownTrigger[1];
        leftCol.addView(mUi.flatDropdownRow(
                "显示尺寸", CarDeckSettings.CARPLAY_SIZE_NAMES, mUi.dp(240), mUi.dp(46), 19, sizeOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        if (index < 0 || index >= CarDeckSettings.CARPLAY_SIZE_OPTIONS.length) return;
                        final int targetMm = CarDeckSettings.CARPLAY_SIZE_OPTIONS[index];
                        final int prevMm = CarDeckSettings.getCarPlayDisplaySize(mActivity);
                        if (targetMm == prevMm) return;
                        applyWithOptionalReconnect(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_DISPLAY_SIZE, targetMm);
                                    }
                                },
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        refresh();
                                    }
                                });
                    }
                }), rowLp());
        mSizeDropdown = sizeOut[0];
        leftCol.addView(mUi.divider(), hDivLp());

        SettingsUiKit.DropdownTrigger[] scaleOut = new SettingsUiKit.DropdownTrigger[1];
        leftCol.addView(mUi.flatDropdownRow(
                "缩放", SCALE_LABELS, mUi.dp(240), mUi.dp(46), 19, scaleOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        if (index < 0 || index >= CarDeckSettings.CARPLAY_SCALE_OPTIONS.length) return;
                        final int targetScale = CarDeckSettings.CARPLAY_SCALE_OPTIONS[index];
                        final int prevScale = CarDeckSettings.getCarPlayDisplayScale(mActivity);
                        if (targetScale == prevScale) return;
                        applyWithOptionalReconnect(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_DISPLAY_SCALE, targetScale);
                                    }
                                },
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        refresh();
                                    }
                                });
                    }
                }), rowLp());
        mScaleDropdown = scaleOut[0];
        leftCol.addView(mUi.divider(), hDivLp());

        SettingsUiKit.DropdownTrigger[] fpsOut = new SettingsUiKit.DropdownTrigger[1];
        leftCol.addView(mUi.flatDropdownRow(
                "帧率", FPS_LABELS, mUi.dp(240), mUi.dp(46), 19, fpsOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        if (index < 0 || index >= CarDeckSettings.CARPLAY_FPS_OPTIONS.length) return;
                        final int targetFps = CarDeckSettings.CARPLAY_FPS_OPTIONS[index];
                        final int prevFps = CarDeckSettings.getCarPlayFps(mActivity);
                        if (targetFps == prevFps) return;
                        applyWithOptionalReconnect(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_FPS, targetFps);
                                    }
                                },
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        refresh();
                                    }
                                });
                    }
                }), rowLp());
        mFpsDropdown = fpsOut[0];
        leftCol.addView(mUi.divider(), hDivLp());

        SettingsUiKit.DropdownTrigger[] dockOut = new SettingsUiKit.DropdownTrigger[1];
        leftCol.addView(mUi.flatDropdownRow(
                "程序栏", CarDeckSettings.CARPLAY_DOCK_NAMES, mUi.dp(240), mUi.dp(46), 19, dockOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        if (index < 0 || index >= CarDeckSettings.CARPLAY_DOCK_KEYS.length) return;
                        final String targetDock = CarDeckSettings.CARPLAY_DOCK_KEYS[index];
                        final String prevDock = CarDeckSettings.getCarPlayDock(mActivity);
                        if (targetDock.equals(prevDock)) return;
                        applyWithOptionalReconnect(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_CARPLAY_DOCK, targetDock);
                                    }
                                },
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        refresh();
                                    }
                                });
                    }
                }), rowLp());
        mDockDropdown = dockOut[0];
        leftCol.addView(mUi.divider(), hDivLp());

        mSmoothVideoPill = new SettingsUiKit.Pill(mActivity);
        mSmoothVideoPill.setOnToggle(new SettingsUiKit.Pill.OnToggle() {
            @Override
            public void onToggle(final boolean on) {
                if (on == CarDeckSettings.isCarPlaySmoothVideo(mActivity)) return;
                applyWithOptionalReconnect(
                        new Runnable() {
                            @Override
                            public void run() {
                                CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_SMOOTH_VIDEO, on ? 1 : 0);
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                mSmoothVideoPill.setChecked(CarDeckSettings.isCarPlaySmoothVideo(mActivity), true);
                            }
                        });
            }
        });
        leftCol.addView(mUi.flatCustomToggleRow("平滑视频", 19, mUi.dp(76), mUi.dp(38), mSmoothVideoPill), rowLp());

        root.addView(leftCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        // Center vertical hairline divider
        View vDiv = mUi.divider();
        LinearLayout.LayoutParams vDivLp = new LinearLayout.LayoutParams(
                mUi.dp(1), ViewGroup.LayoutParams.MATCH_PARENT);
        vDivLp.leftMargin = mUi.dp(32);
        vDivLp.rightMargin = mUi.dp(32);
        vDivLp.topMargin = mUi.dp(8);
        vDivLp.bottomMargin = mUi.dp(8);
        root.addView(vDiv, vDivLp);

        // Right column: 媒体声道 / 导航声道 / 通话声道 / 通话回声消除 / 开机自动连接
        LinearLayout rightCol = new LinearLayout(mActivity);
        rightCol.setOrientation(LinearLayout.VERTICAL);

        SettingsUiKit.DropdownTrigger[] mediaOut = new SettingsUiKit.DropdownTrigger[1];
        rightCol.addView(mUi.flatDropdownRow(
                "媒体声道", CHANNEL_LABELS, mUi.dp(240), mUi.dp(46), 19, mediaOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        final int ch = CarDeckSettings.CARPLAY_CHANNEL_MIN + index;
                        if (ch == CarDeckSettings.getCarPlayMediaChannel(mActivity)) return;
                        applyWithOptionalReconnect(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_MEDIA_CHANNEL, ch);
                                    }
                                },
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        refresh();
                                    }
                                });
                    }
                }), rowLp());
        mMediaChannelDropdown = mediaOut[0];
        rightCol.addView(mUi.divider(), hDivLp());

        SettingsUiKit.DropdownTrigger[] navOut = new SettingsUiKit.DropdownTrigger[1];
        rightCol.addView(mUi.flatDropdownRow(
                "导航声道", CHANNEL_LABELS, mUi.dp(240), mUi.dp(46), 19, navOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        final int ch = CarDeckSettings.CARPLAY_CHANNEL_MIN + index;
                        if (ch == CarDeckSettings.getCarPlayNavChannel(mActivity)) return;
                        applyWithOptionalReconnect(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_NAV_CHANNEL, ch);
                                    }
                                },
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        refresh();
                                    }
                                });
                    }
                }), rowLp());
        mNavChannelDropdown = navOut[0];
        rightCol.addView(mUi.divider(), hDivLp());

        SettingsUiKit.DropdownTrigger[] callOut = new SettingsUiKit.DropdownTrigger[1];
        rightCol.addView(mUi.flatDropdownRow(
                "通话声道", CHANNEL_LABELS, mUi.dp(240), mUi.dp(46), 19, callOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        final int ch = CarDeckSettings.CARPLAY_CHANNEL_MIN + index;
                        if (ch == CarDeckSettings.getCarPlayCallChannel(mActivity)) return;
                        applyWithOptionalReconnect(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_CALL_CHANNEL, ch);
                                    }
                                },
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        refresh();
                                    }
                                });
                    }
                }), rowLp());
        mCallChannelDropdown = callOut[0];
        rightCol.addView(mUi.divider(), hDivLp());

        mCallEchoPill = new SettingsUiKit.Pill(mActivity);
        mCallEchoPill.setOnToggle(new SettingsUiKit.Pill.OnToggle() {
            @Override
            public void onToggle(final boolean on) {
                if (on == CarDeckSettings.isCarPlayCallEcho(mActivity)) return;
                applyWithOptionalReconnect(
                        new Runnable() {
                            @Override
                            public void run() {
                                CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_CALL_ECHO, on ? 1 : 0);
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                mCallEchoPill.setChecked(CarDeckSettings.isCarPlayCallEcho(mActivity), true);
                            }
                        });
            }
        });
        rightCol.addView(mUi.flatCustomToggleRow("通话回声消除", 19, mUi.dp(76), mUi.dp(38), mCallEchoPill), rowLp());
        rightCol.addView(mUi.divider(), hDivLp());

        mAutoConnectPill = new SettingsUiKit.Pill(mActivity);
        mAutoConnectPill.setOnToggle(new SettingsUiKit.Pill.OnToggle() {
            @Override
            public void onToggle(boolean on) {
                CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_AUTOCONNECT, on ? 1 : 0);
                // The boot path reads this flag. Also mirror it into the CarPlay process store
                // so a later apply and the diagnostic report show the same choice.
                try {
                    com.android.systemui.carplay.AirPlayPersistence.INSTANCE
                            .saveAutoStartOnBoot(mActivity, on);
                } catch (Throwable ignored) {
                }
                syncToCarPlay(false);
            }
        });
        rightCol.addView(mUi.flatCustomToggleRow("开机自动连接", 19, mUi.dp(76), mUi.dp(38), mAutoConnectPill), rowLp());

        root.addView(rightCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        outer.addView(root, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom status + explicit CarPlay launch/connect bar (entering this tab NEVER auto-launches CarPlay)
        outer.addView(mUi.divider(), hDivLp());
        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(0, mUi.dp(10), 0, mUi.dp(2));

        mSessionStatusText = mUi.secondaryText("CarPlay 状态：未连接", 15);
        footer.addView(mSessionStatusText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mOpenCarPlayBtn = mUi.actionChip("打开 CarPlay 界面");
        mOpenCarPlayBtn.setPadding(mUi.dp(22), 0, mUi.dp(22), 0);
        mOpenCarPlayBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmOpenCarPlayUi();
            }
        });
        footer.addView(mOpenCarPlayBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(42)));

        outer.addView(footer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        refresh();
        return outer;
    }

    private void confirmOpenCarPlayUi() {
        String title = mSessionConnected ? "进入 CarPlay 投屏界面" : "打开 CarPlay 界面";
        String msg = mSessionConnected
                ? "当前 CarPlay 已连接，确认切换到 CarPlay 投屏界面？"
                : "当前尚未建立投屏会话，确认尝试打开或连接 CarPlay 界面？";
        mUi.showConfirmDialog(
                title,
                msg,
                "立即打开",
                "取消",
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (mSessionConnected) {
                                CarPlayCore.openHost(mActivity);
                            } else {
                                CarPlayCore.connectByPolicy(mActivity, CarDeckSettings.getCarPlayConnectionMode(mActivity));
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                },
                null);
    }

    private void updateSessionStatusUi() {
        if (mSessionStatusText == null) return;
        if (mSessionConnected) {
            mSessionStatusText.setText("CarPlay 状态：已连接（可点击右侧按钮进入投屏）");
        } else if (mSessionConnecting) {
            mSessionStatusText.setText(mSessionStage.isEmpty()
                    ? "CarPlay 状态：正在连接…"
                    : ("CarPlay 状态：正在连接 · " + mSessionStage));
        } else {
            mSessionStatusText.setText("CarPlay 状态：未连接（仅配置参数，不会自动跳转）");
        }
    }

    /** Exposed for unit tests. */
    TextView getOpenCarPlayButtonForTest() {
        return mOpenCarPlayBtn;
    }

    /** Exposed for unit tests. */
    boolean isSessionConnectedForTest() {
        return mSessionConnected;
    }

    private LinearLayout.LayoutParams rowLp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
    }

    private LinearLayout.LayoutParams hDivLp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1));
    }

    void setActive(boolean active) {
        if (mActive == active) return;
        mActive = active;
        if (active) {
            registerStateReceiver();
            refresh();
            try {
                CarPlayCore.queryState(mActivity);
            } catch (Throwable ignored) {
            }
        } else {
            unregisterStateReceiver();
        }
    }

    void refresh() {
        if (mConnectionModeDropdown != null) {
            int connIdx = indexOfString(CarDeckSettings.CARPLAY_CONN_KEYS,
                    CarDeckSettings.getCarPlayConnectionMode(mActivity), 0);
            mConnectionModeDropdown.setValue(CarDeckSettings.CARPLAY_CONN_NAMES[connIdx], connIdx);
        }
        if (mSizeDropdown != null) {
            int sizeIdx = indexOfInt(CarDeckSettings.CARPLAY_SIZE_OPTIONS,
                    CarDeckSettings.getCarPlayDisplaySize(mActivity), 1);
            mSizeDropdown.setValue(CarDeckSettings.CARPLAY_SIZE_NAMES[sizeIdx], sizeIdx);
        }
        if (mScaleDropdown != null) {
            int scaleIdx = indexOfInt(CarDeckSettings.CARPLAY_SCALE_OPTIONS,
                    CarDeckSettings.getCarPlayDisplayScale(mActivity), 2);
            mScaleDropdown.setValue(SCALE_LABELS[scaleIdx], scaleIdx);
        }
        if (mFpsDropdown != null) {
            int fpsIdx = indexOfInt(CarDeckSettings.CARPLAY_FPS_OPTIONS,
                    CarDeckSettings.getCarPlayFps(mActivity), 1);
            mFpsDropdown.setValue(FPS_LABELS[fpsIdx], fpsIdx);
        }
        if (mDockDropdown != null) {
            int dockIdx = indexOfString(CarDeckSettings.CARPLAY_DOCK_KEYS,
                    CarDeckSettings.getCarPlayDock(mActivity), 0);
            mDockDropdown.setValue(CarDeckSettings.CARPLAY_DOCK_NAMES[dockIdx], dockIdx);
        }
        if (mMediaChannelDropdown != null) {
            int idx = CarDeckSettings.getCarPlayMediaChannel(mActivity) - CarDeckSettings.CARPLAY_CHANNEL_MIN;
            mMediaChannelDropdown.setValue(CHANNEL_LABELS[idx], idx);
        }
        if (mNavChannelDropdown != null) {
            int idx = CarDeckSettings.getCarPlayNavChannel(mActivity) - CarDeckSettings.CARPLAY_CHANNEL_MIN;
            mNavChannelDropdown.setValue(CHANNEL_LABELS[idx], idx);
        }
        if (mCallChannelDropdown != null) {
            int idx = CarDeckSettings.getCarPlayCallChannel(mActivity) - CarDeckSettings.CARPLAY_CHANNEL_MIN;
            mCallChannelDropdown.setValue(CHANNEL_LABELS[idx], idx);
        }
        if (mCallEchoPill != null) {
            mCallEchoPill.setChecked(CarDeckSettings.isCarPlayCallEcho(mActivity), false);
        }
        if (mAutoConnectPill != null) {
            mAutoConnectPill.setChecked(CarDeckSettings.isCarPlayAutoConnect(mActivity), false);
        }
        if (mSmoothVideoPill != null) {
            mSmoothVideoPill.setChecked(CarDeckSettings.isCarPlaySmoothVideo(mActivity), false);
        }
        updateSessionStatusUi();
    }

    private void applyWithOptionalReconnect(final Runnable persist, final Runnable revert) {
        if (!mSessionConnected) {
            persist.run();
            syncToCarPlay(false);
            return;
        }
        mUi.showConfirmDialog(
                "需要重新连接 CarPlay",
                "此设置需重新连接 CarPlay 后生效。是否保存并重新连接？",
                "保存并重连",
                "取消",
                new Runnable() {
                    @Override
                    public void run() {
                        persist.run();
                        syncToCarPlay(true);
                    }
                },
                revert);
    }

    private void syncToCarPlay(boolean reconnect) {
        try {
            CarPlayCore.applySettings(
                    mActivity,
                    CarDeckSettings.getCarPlayDisplaySize(mActivity),
                    CarDeckSettings.getCarPlayDisplayScale(mActivity),
                    CarDeckSettings.getCarPlayFps(mActivity),
                    CarDeckSettings.getCarPlayDock(mActivity),
                    CarDeckSettings.getCarPlayMediaChannel(mActivity),
                    CarDeckSettings.getCarPlayNavChannel(mActivity),
                    CarDeckSettings.getCarPlayCallChannel(mActivity),
                    CarDeckSettings.isCarPlayCallEcho(mActivity),
                    CarDeckSettings.isCarPlayAutoConnect(mActivity),
                    CarDeckSettings.isCarPlaySmoothVideo(mActivity),
                    reconnect,
                    CarDeckSettings.getCarPlayConnectionMode(mActivity));
        } catch (Throwable ignored) {
        }
    }

    private void registerStateReceiver() {
        if (mReceiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_CONNECTED);
        filter.addAction("com.android.systemui.carplay.CONNECT_PROGRESS");
        filter.addAction(ACTION_CONNECT_CANCEL);
        filter.addAction(ACTION_CONNECT_FAILED);
        filter.addAction(ACTION_S311_STATE);
        mReceiverRegistered = com.android.systemui.core.perf.MainThreadAndObservers
                .registerReceiverSafe(mActivity, mStateReceiver, filter);
    }

    private void unregisterStateReceiver() {
        if (!mReceiverRegistered) return;
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterReceiverSafe(mActivity, mStateReceiver);
        mReceiverRegistered = false;
    }

    private static int indexOfInt(int[] arr, int target, int fallback) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == target) return i;
        }
        return fallback;
    }

    private static int indexOfString(String[] arr, String target, int fallback) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equalsIgnoreCase(target)) return i;
        }
        return fallback;
    }
}
