package com.yibo.dualspace;

import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * v2.0 视觉组件库（纯 framework，无 AndroidX）：
 * 圆角卡片、渐变页眉、底部导航、底部抽屉式确认框/菜单。
 * 刻意不用 AlertDialog 的 setItems 菜单——v1.x 已证实在小米
 * 系统上会被吞掉；所有菜单都是自绘抽屉。
 */
final class Ui {
    final Context context;
    final boolean dark;
    final int bg;
    final int card;
    final int cardStroke;
    final int text;
    final int subText;
    final int accent;
    final int accentText;
    final int accentDark;
    final int danger;
    final int success;
    final int warning;
    final int pillBg;

    Ui(Context context) {
        this.context = context;
        int night = context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        dark = night == Configuration.UI_MODE_NIGHT_YES;
        bg = dark ? 0xFF0F1116 : 0xFFF4F6FB;
        card = dark ? 0xFF1B1F2A : 0xFFFFFFFF;
        cardStroke = dark ? 0xFF2A2F3D : 0xFFE4E8F2;
        text = dark ? 0xFFF2F4F8 : 0xFF14181F;
        subText = dark ? 0xFF9AA3B5 : 0xFF687386;
        accent = 0xFF3B6FE0;
        // v2.1 对比度：深色下 accent 作文字太暗，单独提亮；
        // danger/warning 浅色加深到 WCAG AA。
        accentText = dark ? 0xFF9DB9FF : 0xFF2F5FD0;
        accentDark = 0xFF7C4DFF;
        danger = dark ? 0xFFFF8589 : 0xFFC92A2A;
        success = dark ? 0xFF4ADE80 : 0xFF137A4B;
        warning = dark ? 0xFFFFC766 : 0xFFB45309;
        pillBg = dark ? 0xFF2A2F3D : 0xFFE8EDF7;
    }

    int dp(float value) {
        return Math.round(value * context.getResources()
                .getDisplayMetrics().density);
    }

    GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    GradientDrawable cardBg(float radiusDp) {
        GradientDrawable d = rounded(card, radiusDp);
        d.setStroke(Math.max(1, dp(0.7f)), cardStroke);
        return d;
    }

    GradientDrawable headerBg() {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF2E5CE6, 0xFF7C4DFF});
        d.setCornerRadii(new float[]{0, 0, 0, 0,
                dp(28), dp(28), dp(28), dp(28)});
        return d;
    }

    StateListDrawable pressable(GradientDrawable normal) {
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(dark ? 0xFF262C3B : 0xFFE9EEF9);
        pressed.setCornerRadius(dp(18));
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(card);
        focused.setCornerRadius(dp(18));
        focused.setStroke(dp(2), accentText);
        GradientDrawable disabled = new GradientDrawable();
        disabled.setColor(dark ? 0xFF232733 : 0xFFE3E7F0);
        disabled.setCornerRadius(dp(18));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled},
                disabled);
        states.addState(new int[]{android.R.attr.state_pressed},
                pressed);
        states.addState(new int[]{android.R.attr.state_focused},
                focused);
        states.addState(new int[]{}, normal);
        return states;
    }

    TextView text(String s, float sizeSp, int color, boolean bold) {
        TextView tv = new TextView(context);
        tv.setText(s);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        tv.setIncludeFontPadding(true);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    Button primaryButton(String label) {
        Button b = new Button(context);
        b.setText(label);
        b.setTextSize(16);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        GradientDrawable bgd = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{accent, accentDark});
        bgd.setCornerRadius(dp(16));
        GradientDrawable focused = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{accent, accentDark});
        focused.setCornerRadius(dp(16));
        focused.setStroke(dp(2), Color.WHITE);
        GradientDrawable disabled = rounded(
                dark ? 0xFF2A2F3D : 0xFFC9D2E4, 16);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled},
                disabled);
        states.addState(new int[]{android.R.attr.state_focused},
                focused);
        states.addState(new int[]{}, bgd);
        b.setBackground(states);
        b.setPadding(dp(18), dp(13), dp(18), dp(13));
        b.setMinHeight(dp(52));
        return b;
    }

    Button secondaryButton(String label) {
        Button b = new Button(context);
        b.setText(label);
        b.setTextSize(15);
        b.setTextColor(accentText);
        b.setAllCaps(false);
        b.setBackground(pressable(cardBg(16)));
        b.setPadding(dp(16), dp(11), dp(16), dp(11));
        b.setMinHeight(dp(48));
        return b;
    }

    Button dangerButton(String label) {
        Button b = secondaryButton(label);
        b.setTextColor(danger);
        return b;
    }

    LinearLayout column(int paddingDp) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(paddingDp), dp(paddingDp),
                dp(paddingDp), dp(paddingDp));
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    View spacer(int heightDp) {
        View v = new View(context);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)));
        return v;
    }

    TextView pill(String label, int bgColor, int fgColor) {
        TextView tv = text(label, 11, fgColor, true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(8), dp(3), dp(8), dp(3));
        tv.setBackground(rounded(bgColor, 999));
        return tv;
    }

    private static java.lang.ref.WeakReference<Dialog> currentSheet;

    /** 底部抽屉容器：调用方往 content 里加视图，返回 Dialog。
     *  全局只保留一个抽屉，避免多弹窗叠加。 */
    Dialog sheet(LinearLayout content) {
        if (currentSheet != null) {
            Dialog old = currentSheet.get();
            if (old != null && old.isShowing()) {
                try { old.dismiss(); } catch (Exception ignored) {}
            }
        }
        Dialog dialog = new Dialog(context);
        currentSheet = new java.lang.ref.WeakReference<Dialog>(dialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        GradientDrawable sheetBg = rounded(card, 24);
        sheetBg.setCornerRadii(new float[]{dp(24), dp(24), dp(24), dp(24),
                0, 0, 0, 0});
        scroll.setBackground(sheetBg);
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(scroll);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM);
            WindowManager.LayoutParams params = window.getAttributes();
            params.width = WindowManager.LayoutParams.MATCH_PARENT;
            params.height = WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(params);
        }
        return dialog;
    }

    interface MenuAction {
        void run();
    }

    static final class MenuItem {
        final String label;
        final String hint;
        final int color;
        final MenuAction action;

        MenuItem(String label, String hint, int color, MenuAction action) {
            this.label = label;
            this.hint = hint;
            this.color = color;
            this.action = action;
        }
    }

    /** 自绘底部菜单（替代 AlertDialog setItems）。 */
    void showMenu(String title, List<MenuItem> items) {
        if (context instanceof android.app.Activity) {
            android.app.Activity a = (android.app.Activity) context;
            if (a.isFinishing() || a.isDestroyed()) {
                return;
            }
        }
        LinearLayout content = column(20);
        content.addView(text(title, 18, text, true));
        content.addView(spacer(8));
        final Dialog dialog = sheet(content);
        for (final MenuItem item : items) {
            LinearLayout rowLayout = column(0);
            rowLayout.setPadding(dp(16), dp(14), dp(16), dp(14));
            rowLayout.setBackground(pressable(cardBg(14)));
            rowLayout.addView(text(item.label, 16, item.color, false));
            if (item.hint != null && item.hint.length() > 0) {
                TextView hint = text(item.hint, 13, subText, false);
                hint.setPadding(0, dp(2), 0, 0);
                rowLayout.addView(hint);
            }
            rowLayout.setFocusable(true);
            rowLayout.setContentDescription(item.label
                    + (item.hint != null && item.hint.length() > 0
                            ? "，" + item.hint : ""));
            rowLayout.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    if (item.action != null) {
                        item.action.run();
                    }
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            content.addView(rowLayout, lp);
        }
        Button cancel = secondaryButton("取消");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        content.addView(cancel, lp);
        dialog.show();
    }

    /** 简单确认抽屉：标题 + 说明 + 主按钮 + 取消。 */
    void confirm(String title, String message, String positiveLabel,
                 boolean destructive, final MenuAction onPositive) {
        confirm(title, message, positiveLabel, destructive, onPositive, null);
    }

    void confirm(String title, String message, String positiveLabel,
                 boolean destructive, final MenuAction onPositive,
                 final MenuAction onCancel) {
        if (context instanceof android.app.Activity) {
            android.app.Activity a = (android.app.Activity) context;
            if (a.isFinishing() || a.isDestroyed()) {
                return;
            }
        }
        LinearLayout content = column(22);
        content.addView(text(title, 19, text, true));
        TextView msg = text(message, 15, subText, false);
        msg.setPadding(0, dp(10), 0, 0);
        msg.setLineSpacing(dp(3), 1f);
        content.addView(msg);
        final Dialog dialog = sheet(content);
        Button positive = destructive
                ? dangerButton(positiveLabel) : primaryButton(positiveLabel);
        positive.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                if (onPositive != null) {
                    onPositive.run();
                }
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(20);
        content.addView(positive, lp);
        Button cancel = secondaryButton("取消");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                if (onCancel != null) {
                    onCancel.run();
                }
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = dp(10);
        content.addView(cancel, lp2);
        dialog.setOnCancelListener(
                new android.content.DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(
                            android.content.DialogInterface d) {
                        if (onCancel != null) {
                            onCancel.run();
                        }
                    }
                });
        dialog.show();
    }
}
