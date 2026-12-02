package ru.drshapaya.androidft2;

import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Small canvas actions. The starter card keeps its own, unobstructed canvas above them. */
final class TreeStartActions {
    private final MainActivity activity;
    private final ScrollView host;
    private final TextView heading;
    private final TextView hint;

    TreeStartActions(MainActivity activity) {
        this.activity = activity;
        host = new ScrollView(activity);
        host.setTag("treeStart.actions");
        host.setFillViewport(false);
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setPadding(activity.dp(12), activity.dp(12), activity.dp(12), activity.dp(12));
        heading = new LocalizedTextView(activity);
        heading.setText("Начните семейное древо");
        heading.setTextSize(20);
        heading.setTypeface(activity.uiBold());
        heading.setTextColor(AppThemePalette.text(Color.rgb(28, 34, 38)));
        heading.setGravity(Gravity.CENTER);
        body.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        hint = new LocalizedTextView(activity);
        hint.setText("Или заполните эту карточку");
        hint.setTextSize(13);
        hint.setTextColor(AppThemePalette.text(Color.rgb(101, 113, 122)));
        hint.setGravity(Gravity.CENTER);
        body.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        Button start = activity.actionButton("Быстрый старт", v -> activity.quickStart());
        start.setTextColor(Color.WHITE);
        start.setBackground(activity.tealGradientBg(activity.dp(11)));
        start.setTextSize(15);
        start.setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8));
        start.setMinHeight(activity.dp(50));
        LinearLayout.LayoutParams primary = new LinearLayout.LayoutParams(-1, -2);
        primary.topMargin = activity.dp(16);
        body.addView(start, primary);
        Button importTree = activity.actionButton("Импортировать дерево", v -> activity.openImport());
        importTree.setTextSize(14);
        importTree.setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8));
        importTree.setMinHeight(activity.dp(48));
        LinearLayout.LayoutParams secondary = new LinearLayout.LayoutParams(-1, -2);
        secondary.topMargin = activity.dp(8);
        body.addView(importTree, secondary);
        host.addView(body);
        host.setVisibility(View.GONE);
        activity.stage.addView(host, new FrameLayout.LayoutParams(-1, -2));
        activity.stage.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> refresh());
    }

    void refresh() {
        boolean visible = activity.state != null && activity.state.needsTreeStart()
            && !activity.editingBlocked() && activity.activePanel.isEmpty();
        host.setVisibility(visible ? View.VISIBLE : View.GONE);
        int bottomInset = 0;
        if (visible && activity.stage.getWidth() > 0 && activity.stage.getHeight() > 0) {
            boolean placeholder = !activity.state.people.isEmpty();
            heading.setVisibility(placeholder ? View.GONE : View.VISIBLE);
            hint.setVisibility(placeholder ? View.VISIBLE : View.GONE);
            int width = Math.min(activity.dp(320), activity.stage.getWidth() - activity.dp(88));
            int left = Math.max(activity.dp(12), (activity.stage.getWidth() - activity.dp(64) - width) / 2);
            int bottom = activity.dp(activity.isLandscapeLayout() ? 16 : 104);
            int available = activity.stage.getHeight() - bottom - activity.dp(76);
            int maxHeight = Math.max(activity.dp(100), placeholder ? available - activity.dp(120) : available);
            host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST));
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) host.getLayoutParams();
            int height = host.getMeasuredHeight();
            int gravity = Gravity.LEFT | (placeholder ? Gravity.BOTTOM : Gravity.CENTER_VERTICAL);
            if (params.width != width || params.height != height || params.gravity != gravity
                || params.leftMargin != left || params.bottomMargin != (placeholder ? bottom : activity.dp(40))) {
                params.width = width;
                params.height = height;
                params.gravity = gravity;
                params.leftMargin = left;
                params.bottomMargin = placeholder ? bottom : activity.dp(40);
                host.setLayoutParams(params);
            }
            if (placeholder) bottomInset = bottom + height;
        }
        activity.treeView.setStartBottomInset(bottomInset);
    }
}
