package com.strengthlog.app;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

final class Ui {
    final Activity activity;
    final boolean dark;
    final int background, surface, text, secondary, line, accent, onAccent, soft, alert;

    Ui(Activity activity, boolean dark) {
        this.activity = activity;
        this.dark = dark;
        background = color(dark ? "#131A16" : "#F4F5EF");
        surface = color(dark ? "#1C2720" : "#FFFFFF");
        text = color(dark ? "#F0F5EF" : "#17281D");
        secondary = color(dark ? "#A7BBAD" : "#526659");
        line = color(dark ? "#374A3D" : "#DEE5DA");
        accent = color(dark ? "#A5D5B1" : "#2F6241");
        onAccent = color(dark ? "#142D1E" : "#FFFFFF");
        soft = color(dark ? "#273A2D" : "#E6EFE4");
        alert = color(dark ? "#FFB6A9" : "#A03930");
    }

    static void watch(EditText field, Consumer<String> handler) {
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                handler.accept(s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    int dp(float value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    LinearLayout card() {
        LinearLayout layout = column();
        padding(layout, 15, 14, 15, 14);
        layout.setBackground(shape(surface, line, 16));
        return layout;
    }

    TextView text(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    TextView button(String value, int fill, int foreground, Runnable action) {
        TextView view = text(value, 15, foreground, true);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(48));
        padding(view, 10, 6, 10, 6);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(dark ? 0x20FFFFFF : 0x25002812),
            shape(fill, fill == surface ? line : Color.TRANSPARENT, 12), null));
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return view;
    }

    EditText field(String hint, String value, int input, boolean multiline) {
        EditText edit = new EditText(activity);
        edit.setTextColor(text);
        edit.setHintTextColor(secondary);
        edit.setTextSize(16);
        edit.setHint(hint);
        edit.setInputType(input);
        edit.setSingleLine(!multiline);
        edit.setText(value);
        edit.setMinHeight(dp(48));
        if (multiline) {
            edit.setGravity(Gravity.TOP | Gravity.START);
            edit.setMinLines(3);
        }
        padding(edit, 12, 10, 12, 10);
        edit.setBackground(shape(surface, line, 11));
        return edit;
    }

    GradientDrawable shape(int fill, int stroke, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) shape.setStroke(dp(1), stroke);
        return shape;
    }

    void padding(View view, int left, int top, int right, int bottom) {
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom));
    }

    void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    void weight(LinearLayout parent, View child, int left) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        params.leftMargin = dp(left);
        parent.addView(child, params);
    }

    void width(LinearLayout parent, View child, int width) {
        parent.addView(child, new LinearLayout.LayoutParams(dp(width), ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static int color(String value) {
        return Color.parseColor(value);
    }
}
