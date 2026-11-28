package dev.rosper.gallery;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import com.google.android.material.button.MaterialButton;

final class Ui {
  static int dp(Context c, float n) {
    return Math.round(n * c.getResources().getDisplayMetrics().density);
  }

  static GradientDrawable shape(int color, int radius) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(radius);
    return d;
  }

  static TextView label(Context c, String text, int sp, int color) {
    TextView v = new TextView(c);
    v.setText(text);
    v.setTextSize(sp);
    v.setTextColor(color);
    v.setIncludeFontPadding(false);
    return v;
  }

  static void pad(View v, int l, int t, int r, int b) {
    Context c = v.getContext();
    v.setPadding(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
  }

  static ImageButton icon(Context c, int res, String description, int color, Runnable click) {
    ImageButton v = new ImageButton(c);
    v.setImageResource(res);
    v.setContentDescription(description);
    v.setImageTintList(ColorStateList.valueOf(color));
    TypedValue attr = new TypedValue();
    c.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, attr, true);
    v.setBackgroundResource(attr.resourceId);
    v.setOnClickListener(x -> click.run());
    v.setTooltipText(description);
    return v;
  }

  static MaterialButton button(Context c, String label, Runnable click) {
    MaterialButton b = new MaterialButton(c);
    b.setText(label);
    b.setAllCaps(false);
    b.setOnClickListener(v -> click.run());
    return b;
  }

  static LinearLayout column(Context c) {
    LinearLayout v = new LinearLayout(c);
    v.setOrientation(LinearLayout.VERTICAL);
    return v;
  }

  static LinearLayout row(Context c) {
    LinearLayout v = new LinearLayout(c);
    v.setGravity(Gravity.CENTER_VERTICAL);
    return v;
  }

  static LinearLayout.LayoutParams weight() {
    return new LinearLayout.LayoutParams(0, -2, 1);
  }
}
