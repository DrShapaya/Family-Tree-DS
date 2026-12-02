package ru.drshapaya.androidft2;

import android.content.Context;
import android.os.Build;
import android.util.TypedValue;
import android.widget.TextView;

/** Shared decisions for narrow screens and accessibility font sizes. */
final class UiSizing {
    private UiSizing() {}

    static boolean stack(Context context) {
        android.content.res.Configuration config = context.getResources().getConfiguration();
        float appFontScale = LocalizedViews.scaledTextSize(context, 11f) / 11f;
        return config.screenWidthDp < 380 || config.fontScale * appFontScale >= 1.2f
            || appFontScale > 1.05f;
    }

    static void singleLine(TextView text, int minSp, int maxSp) {
        text.setSingleLine(true);
        text.setHorizontallyScrolling(false);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            text.setAutoSizeTextTypeUniformWithConfiguration(minSp, maxSp, 1, TypedValue.COMPLEX_UNIT_SP);
        } else text.setTextSize(maxSp);
    }
}
