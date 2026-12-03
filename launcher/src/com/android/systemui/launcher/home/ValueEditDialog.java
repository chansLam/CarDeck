package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 单行输入弹窗：宽 460dp；EditText 高 44dp（{@code 0x1AFFFFFF} 底、圆角 10dp、内边距 12dp、14sp 白）；
 * 错误行 12sp {@code 0xFFFF7B72}；底部「取消 / 确定」两个 44dp 高按钮。
 * 密码模式输入类型为 {@code TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD}，右上「显示/隐藏」切换明文。
 *
 * <p>「确定」先过 {@link Validator}（返回错误文案则显示红字不关闭），再回调 {@link OnConfirm}；
 * 回调返回 true 时关闭弹窗。
 */
public final class ValueEditDialog extends RoundPanelDialog {

    public interface Validator {
        /** @return 错误文案；合法返回 null。 */
        String validate(String value);
    }

    public interface OnConfirm {
        /** @return true 关闭弹窗。 */
        boolean onConfirm(String value);
    }

    private static final int INPUT_FILL = 0x1AFFFFFF;
    private static final int HINT = 0x4DFFFFFF;
    private static final int CANCEL_FILL = 0x00000000;
    private static final int CANCEL_STROKE = 0x33FFFFFF;
    private static final int OK_FILL = 0x666B9DFF;

    private final EditText mInput;
    private final TextView mError;
    private final boolean mPassword;
    private boolean mPlain;

    public ValueEditDialog(Context context, String title, String initial, String hint,
            boolean password, final Validator validator, final OnConfirm onConfirm) {
        super(context);
        mPassword = password;
        LinearLayout root = panelRoot(context);
        String action = password ? "显示" : "清空";
        root.addView(header(context, title, action, 13, mPalette.textSecondary, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onHeaderAction();
            }
        }));

        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(4), dp(24), dp(20));
        root.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mInput = new EditText(context);
        mInput.setSingleLine(true);
        mInput.setInputType(password
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT);
        mInput.setTextColor(mPalette.textPrimary);
        mInput.setHintTextColor(mPalette.textMuted);
        mInput.setHint(hint == null ? "" : hint);
        mInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(14));
        mInput.setGravity(Gravity.CENTER_VERTICAL);
        mInput.setBackgroundDrawable(com.android.systemui.ui.GlassSurface.forInset(mPalette, dp(16)));
        mInput.setPadding(dp(14), 0, dp(14), 0);
        if (initial != null) {
            mInput.setText(initial);
            mInput.setSelection(mInput.getText().length());
        }
        body.addView(mInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        mError = text(context, "", 12, ERROR);
        mError.setVisibility(View.GONE);
        LinearLayout.LayoutParams errParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errParams.topMargin = dp(8);
        body.addView(mError, errParams);

        mInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (mError.getVisibility() == View.VISIBLE) {
                    mError.setVisibility(View.GONE);
                }
            }
        });

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(16);
        body.addView(buttons, bp);

        TextView cancel = filledButton(context, "取消", CANCEL_FILL, mPalette.cardStroke);
        cancel.setTextColor(mPalette.textPrimary);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        cp.rightMargin = dp(12);
        buttons.addView(cancel, cp);
        TextView ok = filledButton(context, "确定", mPalette.accent, 0);
        buttons.addView(ok, new LinearLayout.LayoutParams(0, dp(44), 1f));

        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        });
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String value = mInput.getText().toString();
                String err = validator == null ? null : validator.validate(value);
                if (err != null) {
                    showError(err);
                    return;
                }
                if (onConfirm == null || onConfirm.onConfirm(value)) {
                    dismiss();
                }
            }
        });

        install(root, 460);
        Window window = getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        }
    }

    @Override
    public void show() {
        super.show();
        mInput.requestFocus();
    }

    public void showError(String message) {
        mError.setText(message);
        mError.setVisibility(View.VISIBLE);
    }

    private void onHeaderAction() {
        if (mPassword) {
            mPlain = !mPlain;
            int sel = mInput.getSelectionEnd();
            mInput.setInputType(mPlain
                    ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            mInput.setSelection(Math.max(0, Math.min(sel, mInput.getText().length())));
            TextView action = headerAction();
            if (action != null) {
                action.setText(mPlain ? "隐藏" : "显示");
            }
        } else {
            mInput.setText("");
        }
    }
}
