package fr.video.mobile;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.widget.Button;
import android.widget.TextView;

final class ClideoStyle {
    static final int BACKGROUND = Color.rgb(15, 20, 29);
    static final int PANEL = Color.rgb(25, 35, 50);
    static final int BORDER = Color.rgb(43, 57, 76);
    static final int TEXT = Color.rgb(242, 245, 252);
    static final int MUTED = Color.rgb(168, 181, 201);
    static final int ACCENT = Color.rgb(174, 235, 112);
    static final int ACCENT_TEXT = Color.rgb(22, 39, 16);

    private ClideoStyle() {}

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable surface(Context context, int color, int corners) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, corners));
        return drawable;
    }

    static Drawable action(Context context, int color, int corners) {
        int ripple = color == ACCENT ? 0x28162710 : 0x28F2F5FC;
        return new RippleDrawable(ColorStateList.valueOf(ripple), surface(context, color, corners),
            surface(context, Color.WHITE, corners));
    }

    static TextView label(Context context, String value, int size, int color, boolean bold) {
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    static Button button(Context context, String value) {
        Button button = new Button(context);
        button.setText(value);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setStateListAnimator(null);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        return button;
    }

    static void paintButton(Button button, int background, int foreground) {
        int[][] states = { { -android.R.attr.state_enabled }, {} };
        button.setTextColor(new ColorStateList(states, new int[] { MUTED, foreground }));
        button.setBackground(action(button.getContext(), background, 13));
    }
}
