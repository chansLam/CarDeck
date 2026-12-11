package com.android.systemui.softsettings;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;
import com.android.systemui.ui.ImeLayoutPolicy;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import jackpal.androidterm.ShellTermSession;
import jackpal.androidterm.emulatorview.ColorScheme;
import jackpal.androidterm.emulatorview.EmulatorView;
import jackpal.androidterm.emulatorview.TermSession;
import jackpal.androidterm.util.TermSettings;

/**
 * Interactive developer terminal modal rendered in CarDeck Liquid Glass style.
 *
 * <ul>
 *   <li><b>Real PTY mode</b> (on real ARMv7 head unit where {@code libjackpal-termexec2.so} and
 *       {@code libjackpal-androidterm5.so} are loaded): runs an interactive {@code /system/bin/sh}
 *       over {@link ShellTermSession} + {@link EmulatorView} with real mksh Tab completion,
 *       Ctrl+C, command history (↑/↓), and on-screen quick keys ({@code Tab / Ctrl+C / Esc / ↑ / ↓ / Clear}).</li>
 *   <li><b>Pure-Java interactive fallback</b> (e.g., x86 AVD emulator where ARM-only PTY libs are
 *       not present): provides a live {@code sh} session with persistent working directory,
 *       command history (↑/↓), real-time process cancellation ({@code Ctrl+C}), and full
 *       {@link TerminalTabCompleter} command &amp; path Tab completion (via both physical Tab key
 *       and the on-screen {@code Tab} button, plus clickable candidate chips).</li>
 * </ul>
 */
final class TerminalDialogController {

    private static final String TAG = "CarDeck.Terminal";
    private static final int MAX_TRANSCRIPT_CHARS = 64 * 1024;
    private static final int MAX_HISTORY = 64;
    private static final long TRANSCRIPT_FLUSH_DELAY_MS = 60L;

    private final Activity mActivity;
    private final SettingsUiKit mUi;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Executor mCmdExecutor = CarDeckBgPool.newSerialExecutor();

    private Dialog mDialog;
    private boolean mPtyMode;

    // PTY backend (ARMv7 real device)
    private ShellTermSession mPtySession;
    private EmulatorView mEmulatorView;

    // Pure-Java fallback backend (x86 emulator or PTY unavailable)
    private ScrollView mFallbackScroll;
    private TextView mFallbackOutput;
    private final StringBuilder mTranscript = new StringBuilder(4096);
    private final Object mTranscriptLock = new Object();
    private final StringBuilder mPendingOutput = new StringBuilder(1024);
    private boolean mFlushScheduled;
    private File mCwd = new File("/");
    private final Object mProcLock = new Object();
    private volatile java.lang.Process mRunningProc;
    private int mTabCompleteSeq;

    private final Runnable mScrollToBottomTask = new Runnable() {
        @Override
        public void run() {
            if (mFallbackScroll != null && mFallbackOutput != null) {
                int targetY = Math.max(0, mFallbackOutput.getBottom() - mFallbackScroll.getHeight());
                mFallbackScroll.scrollTo(0, targetY);
            }
        }
    };

    private final Runnable mFlushTranscriptTask = new Runnable() {
        @Override
        public void run() {
            flushPendingTranscript();
        }
    };

    // Shared controls
    private EditText mCommandInput;
    private LinearLayout mSuggestionsBar;
    private HorizontalScrollView mSuggestionsScroll;
    private TextView mModeBadge;
    private final List<String> mHistory = new ArrayList<String>();
    private int mHistoryCursor = -1;

    TerminalDialogController(Activity activity, SettingsUiKit ui) {
        mActivity = activity;
        mUi = ui;
    }

    void show() {
        if (mDialog != null && mDialog.isShowing()) {
            return;
        }
        final CarDeckTheme.Palette p = mUi.palette;
        final Dialog dialog = new Dialog(mActivity) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_TAB) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        onTabPressed();
                    }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(0x00000000));
            // Clear FLAG_FULLSCREEN on the dialog window so KitKat honours SOFT_INPUT_ADJUST_RESIZE
            // and never clips or overlays the system keyboard.
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                            | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        ImeLayoutPolicy.logForContext(mActivity, "terminal_dialog");

        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(mUi.dp(22), mUi.dp(16), mUi.dp(22), mUi.dp(16));
        box.setBackgroundDrawable(GlassSurface.forOverlay(p, 24));

        // ---- Header row: title + mode badge + close button ----
        LinearLayout header = new LinearLayout(mActivity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = mUi.text("系统终端", 21, p.textPrimary);
        titleTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        header.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mModeBadge = mUi.text("", 13, p.textSecondary);
        mModeBadge.setPadding(mUi.dp(10), mUi.dp(4), mUi.dp(10), mUi.dp(4));
        mModeBadge.setBackgroundDrawable(GlassSurface.forInset(p, 999));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.leftMargin = mUi.dp(12);
        header.addView(mModeBadge, badgeLp);

        header.addView(new View(mActivity), new LinearLayout.LayoutParams(0, 1, 1f));

        TextView closeBtn = mUi.text("关闭", 15, Color.WHITE);
        closeBtn.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setPadding(mUi.dp(22), 0, mUi.dp(22), 0);
        closeBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 999f));
        closeBtn.setClickable(true);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(closeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(38)));
        box.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- Terminal output viewport ----
        FrameLayout termFrame = new FrameLayout(mActivity);
        termFrame.setPadding(mUi.dp(3), mUi.dp(3), mUi.dp(3), mUi.dp(3));
        termFrame.setBackgroundDrawable(GlassSurface.forInset(p, 16));

        mPtyMode = tryAttachPty(termFrame);
        if (mPtyMode) {
            mModeBadge.setText("PTY · Tab 补全");
        } else {
            attachFallbackConsole(termFrame);
            mModeBadge.setText("Shell · Tab 补全");
        }

        LinearLayout.LayoutParams termLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        termLp.topMargin = mUi.dp(10);
        box.addView(termFrame, termLp);

        // ---- Candidate suggestions strip (shown when Tab has multiple matches) ----
        mSuggestionsBar = new LinearLayout(mActivity);
        mSuggestionsBar.setOrientation(LinearLayout.HORIZONTAL);
        mSuggestionsBar.setGravity(Gravity.CENTER_VERTICAL);

        mSuggestionsScroll = new HorizontalScrollView(mActivity);
        mSuggestionsScroll.setHorizontalScrollBarEnabled(false);
        mSuggestionsScroll.setVisibility(View.GONE);
        mSuggestionsScroll.addView(mSuggestionsBar, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sugLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(36));
        sugLp.topMargin = mUi.dp(8);
        box.addView(mSuggestionsScroll, sugLp);

        // ---- Quick keys + command input row ----
        LinearLayout controls = new LinearLayout(mActivity);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);

        controls.addView(quickKeyChip("Tab", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onTabPressed();
            }
        }), quickKeyLp(0));

        controls.addView(quickKeyChip("Ctrl+C", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendCtrlC();
            }
        }), quickKeyLp(8));

        controls.addView(quickKeyChip("↑", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                navigateHistory(-1);
            }
        }), quickKeyLp(8));

        controls.addView(quickKeyChip("↓", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                navigateHistory(1);
            }
        }), quickKeyLp(6));

        controls.addView(quickKeyChip("/", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                insertAtCursor("/");
            }
        }), quickKeyLp(6));

        controls.addView(quickKeyChip("清屏", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clearScreen();
            }
        }), quickKeyLp(8));

        mCommandInput = new EditText(mActivity);
        mCommandInput.setHint("输入命令，按 Tab 自动补全（支持路径与命令）");
        mCommandInput.setTextColor(p.textPrimary);
        mCommandInput.setHintTextColor(p.textSecondary);
        mCommandInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16);
        mCommandInput.setTypeface(Typeface.MONOSPACE);
        mCommandInput.setSingleLine(true);
        mCommandInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        mCommandInput.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        mCommandInput.setPadding(mUi.dp(14), 0, mUi.dp(14), 0);
        mCommandInput.setBackgroundDrawable(GlassSurface.forInset(p, 16));
        mCommandInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (event != null && event.getAction() != KeyEvent.ACTION_DOWN) {
                    return true;
                }
                executeCommandInput();
                return true;
            }
        });
        mCommandInput.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                boolean isDown = event.getAction() == KeyEvent.ACTION_DOWN;
                if (keyCode == KeyEvent.KEYCODE_TAB) {
                    if (isDown) onTabPressed();
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (isDown) executeCommandInput();
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    if (isDown) navigateHistory(-1);
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (isDown) navigateHistory(1);
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_C && event.isCtrlPressed()) {
                    if (isDown) sendCtrlC();
                    return true;
                }
                return false;
            }
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0, mUi.dp(42), 1f);
        inputLp.leftMargin = mUi.dp(10);
        controls.addView(mCommandInput, inputLp);

        TextView runBtn = mUi.text("执行", 16, Color.WHITE);
        runBtn.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        runBtn.setGravity(Gravity.CENTER);
        runBtn.setPadding(mUi.dp(22), 0, mUi.dp(22), 0);
        runBtn.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 999f));
        runBtn.setClickable(true);
        runBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                executeCommandInput();
            }
        });
        LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(42));
        runLp.leftMargin = mUi.dp(10);
        controls.addView(runBtn, runLp);

        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(42));
        ctrlLp.topMargin = mUi.dp(10);
        box.addView(controls, ctrlLp);

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                cleanup();
            }
        });

        // Wrap in a MATCH_PARENT transparent host so SOFT_INPUT_ADJUST_RESIZE shrinks the terminal
        // viewport cleanly when the soft keyboard opens, keeping the Tab bar and input always visible.
        FrameLayout host = new FrameLayout(mActivity);
        host.setPadding(0, mUi.dp(18), 0, mUi.dp(18));
        host.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dialog.setContentView(host);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(mUi.dp(1520), ViewGroup.LayoutParams.MATCH_PARENT);
        }
        mDialog = dialog;
        dialog.show();

        if (mEmulatorView != null) {
            mEmulatorView.onResume();
        }
    }

    void dismiss() {
        if (mDialog != null && mDialog.isShowing()) {
            try {
                mDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        cleanup();
    }

    private TextView quickKeyChip(String label, boolean accent, View.OnClickListener onClick) {
        CarDeckTheme.Palette p = mUi.palette;
        TextView tv = mUi.text(label, 14, accent ? Color.WHITE : p.textPrimary);
        if (accent) {
            tv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        }
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(mUi.dp(14), 0, mUi.dp(14), 0);
        tv.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, accent, 14f));
        tv.setClickable(true);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private LinearLayout.LayoutParams quickKeyLp(int leftMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(40));
        lp.leftMargin = mUi.dp(leftMarginDp);
        return lp;
    }

    // ------------------------------------------------------------------ Backend setup

    private boolean tryAttachPty(FrameLayout container) {
        try {
            TermSettings settings = new TermSettings(
                    mActivity.getResources(),
                    mActivity.getSharedPreferences("cardeck_term", Context.MODE_PRIVATE));
            ShellTermSession session = new ShellTermSession(settings, null);
            session.setColorScheme(new ColorScheme(0xFFE8EEF5, 0xFF0C1016));
            session.setFinishCallback(new TermSession.FinishCallback() {
                @Override
                public void onSessionFinish(TermSession s) {
                    mMain.post(new Runnable() {
                        @Override
                        public void run() {
                            if (mDialog != null && mDialog.isShowing()) {
                                mDialog.dismiss();
                            }
                        }
                    });
                }
            });
            session.initializeEmulator(110, 24);
            DisplayMetrics metrics = new DisplayMetrics();
            mActivity.getWindowManager().getDefaultDisplay().getMetrics(metrics);
            EmulatorView view = new EmulatorView(mActivity, session, metrics);
            view.setDensity(metrics);
            view.setTextSize(17);
            view.setColorScheme(new ColorScheme(0xFFE8EEF5, 0xFF0C1016));
            view.setBackgroundColor(0xFF0C1016);
            view.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.requestFocus();
                    InputMethodManager imm = (InputMethodManager) mActivity
                            .getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) {
                        imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT);
                    }
                }
            });
            mPtySession = session;
            mEmulatorView = view;
            container.addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "Native PTY unavailable (" + t.getClass().getSimpleName()
                    + "), falling back to interactive Java shell: " + t.getMessage());
            mPtySession = null;
            mEmulatorView = null;
            return false;
        }
    }

    private void attachFallbackConsole(FrameLayout container) {
        mCwd = pickInitialCwd();

        mFallbackScroll = new ScrollView(mActivity);
        GradientDrawable termBg = new GradientDrawable();
        termBg.setColor(0xFF0C1016);
        termBg.setCornerRadius(mUi.dp(13));
        mFallbackScroll.setBackgroundDrawable(termBg);
        mFallbackScroll.setFocusable(false);
        mFallbackScroll.setFocusableInTouchMode(false);
        mFallbackScroll.setVerticalScrollBarEnabled(true);
        mFallbackScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        mFallbackOutput = new TextView(mActivity);
        mFallbackOutput.setTextColor(0xFFE6EDF5);
        mFallbackOutput.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15);
        mFallbackOutput.setTypeface(Typeface.MONOSPACE);
        mFallbackOutput.setLineSpacing(mUi.dp(3), 1f);
        mFallbackOutput.setPadding(mUi.dp(14), mUi.dp(12), mUi.dp(14), mUi.dp(12));
        try {
            mFallbackOutput.setTextIsSelectable(true);
        } catch (Throwable ignored) {
        }
        mFallbackScroll.addView(mFallbackOutput, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        container.addView(mFallbackScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mTranscript.setLength(0);
        appendFallback("CarDeck Terminal · 支持命令与路径 Tab 补全 (输入命令后按 Tab 或点击左侧 Tab 键)\n");
        appendPrompt();
    }

    // ------------------------------------------------------------------ Tab completion & actions

    private void onTabPressed() {
        String current = mCommandInput != null ? mCommandInput.getText().toString() : "";
        if (mPtyMode && mPtySession != null) {
            if (current.isEmpty()) {
                // Direct PTY Tab (works when typing directly into EmulatorView)
                mPtySession.write(9);
                return;
            }
            // In command input bar: use local completer so the user sees immediate completion
            // inside the input box before pressing Enter, and can also double-tap Tab for candidates.
            applyInputCompletion(current);
            return;
        }
        applyInputCompletion(current);
    }

    private void applyInputCompletion(final String current) {
        final File cwd = mPtyMode ? new File("/") : mCwd;
        final String pathEnv = System.getenv("PATH");
        final int reqSeq = ++mTabCompleteSeq;
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                final TerminalTabCompleter.CompletionResult res =
                        TerminalTabCompleter.complete(current, cwd, pathEnv);
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (reqSeq != mTabCompleteSeq || mDialog == null || !mDialog.isShowing()
                                || mCommandInput == null) {
                            return;
                        }
                        if (!current.equals(mCommandInput.getText().toString())) {
                            return;
                        }
                        if (res.candidates.isEmpty()) {
                            hideSuggestions();
                            return;
                        }
                        if (res.changed) {
                            mCommandInput.setText(res.completedLine);
                            mCommandInput.setSelection(res.completedLine.length());
                        }
                        if (res.candidates.size() == 1) {
                            hideSuggestions();
                        } else {
                            showSuggestions(res.candidates);
                            if (!mPtyMode && !res.changed) {
                                appendFallback(current + "\n"
                                        + TerminalTabCompleter.formatCandidates(res.candidates) + "\n");
                                appendPrompt();
                            }
                        }
                    }
                });
            }
        });
    }

    private void showSuggestions(List<String> candidates) {
        if (mSuggestionsBar == null || mSuggestionsScroll == null) return;
        mSuggestionsBar.removeAllViews();
        final CarDeckTheme.Palette p = mUi.palette;
        int limit = Math.min(candidates.size(), 24);
        for (int i = 0; i < limit; i++) {
            final String item = candidates.get(i);
            TextView chip = mUi.text(item, 14, p.textPrimary);
            chip.setTypeface(Typeface.MONOSPACE);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(mUi.dp(12), 0, mUi.dp(12), 0);
            chip.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, false, 12f));
            chip.setClickable(true);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyPickedCandidate(item);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(32));
            if (i > 0) lp.leftMargin = mUi.dp(8);
            mSuggestionsBar.addView(chip, lp);
        }
        mSuggestionsScroll.setVisibility(View.VISIBLE);
        mSuggestionsScroll.scrollTo(0, 0);
    }

    private void applyPickedCandidate(String candidate) {
        if (mCommandInput == null) return;
        String current = mCommandInput.getText().toString();
        int tokenStart = TerminalTabCompleter.findLastTokenStart(current);
        String prefix = current.substring(0, tokenStart);
        String token = current.substring(tokenStart);
        int slash = token.lastIndexOf('/');
        String dirPart = slash >= 0 ? token.substring(0, slash + 1) : "";
        String trailing = candidate.endsWith("/") ? "" : " ";
        String updated = prefix + dirPart + candidate + trailing;
        mCommandInput.setText(updated);
        mCommandInput.setSelection(updated.length());
        hideSuggestions();
    }

    private void hideSuggestions() {
        if (mSuggestionsScroll != null) {
            mSuggestionsScroll.setVisibility(View.GONE);
        }
    }

    private void executeCommandInput() {
        if (mCommandInput == null) return;
        String cmd = mCommandInput.getText().toString();
        mCommandInput.setText("");
        hideSuggestions();

        if (!TextUtils.isEmpty(cmd.trim())) {
            if (mHistory.isEmpty() || !cmd.equals(mHistory.get(mHistory.size() - 1))) {
                mHistory.add(cmd);
                if (mHistory.size() > MAX_HISTORY) {
                    mHistory.remove(0);
                }
            }
            mHistoryCursor = mHistory.size();
        }

        if (mPtyMode && mPtySession != null) {
            mPtySession.write(cmd);
            mPtySession.write('\r');
            return;
        }
        executeFallbackCommand(cmd);
    }

    private void executeFallbackCommand(final String rawCmd) {
        String trimmed = rawCmd == null ? "" : rawCmd.trim();
        appendFallback(rawCmd + "\n");
        if (trimmed.isEmpty()) {
            appendPrompt();
            return;
        }
        if ("clear".equals(trimmed)) {
            clearFallbackBuffer();
            appendPrompt();
            return;
        }
        if ("exit".equals(trimmed)) {
            dismiss();
            return;
        }
        if ("cd".equals(trimmed) || trimmed.startsWith("cd ")) {
            String arg = trimmed.length() > 2 ? trimmed.substring(2).trim() : "";
            File target = TerminalTabCompleter.resolveCdTarget(mCwd, arg);
            if (target.isDirectory()) {
                mCwd = target;
            } else {
                appendFallback("cd: " + arg + ": No such directory\n");
            }
            appendPrompt();
            return;
        }

        // Cancel any previous running fallback command so commands never overlap or leak.
        cancelRunningProc();

        final File runDir = mCwd;
        mCmdExecutor.execute(new Runnable() {
            @Override
            public void run() {
                java.lang.Process proc = null;
                BufferedReader br = null;
                try {
                    ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", rawCmd);
                    if (runDir != null && runDir.isDirectory() && runDir.canExecute()) {
                        pb.directory(runDir);
                    }
                    pb.redirectErrorStream(true);
                    proc = pb.start();
                    synchronized (mProcLock) {
                        mRunningProc = proc;
                    }
                    br = new BufferedReader(
                            new InputStreamReader(proc.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = br.readLine()) != null) {
                        appendFallback(line + "\n");
                    }
                    proc.waitFor();
                } catch (final Throwable t) {
                    appendFallback("error: " + t.getMessage() + "\n");
                } finally {
                    closeQuietly(br);
                    if (proc != null) {
                        closeQuietly(proc.getInputStream());
                        closeQuietly(proc.getOutputStream());
                        closeQuietly(proc.getErrorStream());
                        try {
                            proc.destroy();
                        } catch (Throwable ignored) {
                        }
                    }
                    synchronized (mProcLock) {
                        if (mRunningProc == proc) {
                            mRunningProc = null;
                        }
                    }
                    mMain.post(new Runnable() {
                        @Override
                        public void run() {
                            if (mDialog != null && mDialog.isShowing()) {
                                appendPrompt();
                            }
                        }
                    });
                }
            }
        });
    }

    private void cancelRunningProc() {
        java.lang.Process p;
        synchronized (mProcLock) {
            p = mRunningProc;
            mRunningProc = null;
        }
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    private void sendCtrlC() {
        hideSuggestions();
        if (mPtyMode && mPtySession != null) {
            mPtySession.write(3); // ETX / ^C
            return;
        }
        java.lang.Process p;
        synchronized (mProcLock) {
            p = mRunningProc;
            mRunningProc = null;
        }
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
            appendFallback("^C\n");
        } else if (mCommandInput != null) {
            mCommandInput.setText("");
            appendFallback("^C\n");
            appendPrompt();
        }
    }

    private void navigateHistory(int delta) {
        if (mPtyMode && mPtySession != null && (mCommandInput == null || mCommandInput.getText().length() == 0)) {
            // Send VT100 Up/Down directly to PTY when input bar is empty
            mPtySession.write(delta < 0 ? "\033[A" : "\033[B");
            return;
        }
        if (mHistory.isEmpty() || mCommandInput == null) return;
        if (mHistoryCursor < 0) mHistoryCursor = mHistory.size();
        mHistoryCursor = Math.max(0, Math.min(mHistory.size(), mHistoryCursor + delta));
        if (mHistoryCursor == mHistory.size()) {
            mCommandInput.setText("");
        } else {
            String cmd = mHistory.get(mHistoryCursor);
            mCommandInput.setText(cmd);
            mCommandInput.setSelection(cmd.length());
        }
    }

    private void insertAtCursor(String text) {
        if (mCommandInput == null) return;
        int start = Math.max(0, mCommandInput.getSelectionStart());
        int end = Math.max(0, mCommandInput.getSelectionEnd());
        mCommandInput.getText().replace(Math.min(start, end), Math.max(start, end), text);
    }

    private void clearScreen() {
        hideSuggestions();
        if (mPtyMode && mPtySession != null) {
            mPtySession.write(12); // Ctrl+L
            return;
        }
        clearFallbackBuffer();
        appendPrompt();
    }

    private void clearFallbackBuffer() {
        synchronized (mTranscriptLock) {
            mPendingOutput.setLength(0);
            mFlushScheduled = false;
        }
        mMain.removeCallbacks(mFlushTranscriptTask);
        mTranscript.setLength(0);
        if (mFallbackOutput != null) {
            mFallbackOutput.setText("");
        }
    }

    private File pickInitialCwd() {
        File[] candidates = new File[]{
                new File("/sdcard"),
                mActivity.getFilesDir(),
                new File("/")
        };
        for (File dir : candidates) {
            if (dir != null && dir.isDirectory() && dir.canRead() && dir.canExecute()) {
                return dir;
            }
        }
        return new File("/");
    }

    private void appendPrompt() {
        String dir = mCwd != null ? mCwd.getAbsolutePath() : "/";
        appendFallback("cardeck:" + dir + " $ ");
    }

    private void appendFallback(String text) {
        if (text == null || text.isEmpty()) return;
        boolean schedule = false;
        synchronized (mTranscriptLock) {
            mPendingOutput.append(text);
            if (mPendingOutput.length() > MAX_TRANSCRIPT_CHARS) {
                mPendingOutput.delete(0, mPendingOutput.length() - MAX_TRANSCRIPT_CHARS);
            }
            if (!mFlushScheduled) {
                mFlushScheduled = true;
                schedule = true;
            }
        }
        if (schedule) {
            mMain.postDelayed(mFlushTranscriptTask, TRANSCRIPT_FLUSH_DELAY_MS);
        }
    }

    private void flushPendingTranscript() {
        String chunk;
        synchronized (mTranscriptLock) {
            mFlushScheduled = false;
            if (mPendingOutput.length() == 0) return;
            chunk = mPendingOutput.toString();
            mPendingOutput.setLength(0);
        }
        if (mFallbackOutput == null) return;
        mTranscript.append(chunk);
        if (mTranscript.length() > MAX_TRANSCRIPT_CHARS) {
            mTranscript.delete(0, mTranscript.length() - MAX_TRANSCRIPT_CHARS);
        }
        mFallbackOutput.setText(mTranscript.toString());
        if (mFallbackScroll != null) {
            mFallbackScroll.removeCallbacks(mScrollToBottomTask);
            mFallbackScroll.post(mScrollToBottomTask);
        }
    }

    private void cleanup() {
        mTabCompleteSeq++;
        mMain.removeCallbacksAndMessages(null);
        synchronized (mTranscriptLock) {
            mPendingOutput.setLength(0);
            mFlushScheduled = false;
        }
        if (mEmulatorView != null) {
            try {
                mEmulatorView.onPause();
            } catch (Throwable ignored) {
            }
            mEmulatorView = null;
        }
        if (mPtySession != null) {
            try {
                mPtySession.finish();
            } catch (Throwable ignored) {
            }
            mPtySession = null;
        }
        cancelRunningProc();
        mDialog = null;
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
