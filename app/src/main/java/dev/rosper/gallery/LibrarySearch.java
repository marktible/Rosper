package dev.rosper.gallery;

import android.content.Context;
import android.content.res.ColorStateList;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import androidx.appcompat.widget.PopupMenu;
import com.google.android.material.button.MaterialButton;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

final class LibrarySearch {
  private static final String[] TYPES = {"All", "Images", "Videos", "Bursts", "JPEG XL"};
  final LinearLayout view;
  private final MainActivity a;
  private final EditText field;
  private final View clear;
  private final MaterialButton mediaType;
  private int filter;
  private String lastQuery;

  LibrarySearch(
      MainActivity a,
      int selected,
      String query,
      Consumer<String> searchChanged,
      IntConsumer filterChanged) {
    this.a = a;
    int ink = a.color(R.color.ink);
    int muted = a.color(R.color.muted);
    view = Ui.row(a);
    Ui.pad(view, 10, 2, 10, 6);
    var search = Ui.row(a);
    search.setBackground(Ui.shape(a.color(R.color.tile), a.dp(24)));
    var icon = new ImageView(a);
    icon.setImageResource(R.drawable.ic_search);
    icon.setImageTintList(ColorStateList.valueOf(muted));
    icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var iconParams = new LinearLayout.LayoutParams(a.dp(20), a.dp(20));
    iconParams.setMarginStart(a.dp(14));
    iconParams.setMarginEnd(a.dp(8));
    search.addView(icon, iconParams);

    field = new androidx.appcompat.widget.AppCompatEditText(a);
    field.setHint("Search library");
    field.setTextColor(ink);
    field.setHintTextColor(muted);
    field.setTextSize(16);
    field.setSingleLine();
    field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
    field.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
    field.setBackground(null);
    field.setPaddingRelative(0, 0, a.dp(8), 0);
    lastQuery = query == null ? "" : query;
    field.setText(lastQuery);
    field.setOnEditorActionListener(
        (text, action, event) -> {
          if (action != EditorInfo.IME_ACTION_SEARCH) return false;
          finishEditing();
          return true;
        });
    search.addView(field, new LinearLayout.LayoutParams(0, -1, 1));
    clear = Ui.icon(a, R.drawable.ic_clear, "Clear search", muted, this::clear);
    boolean hasInitialQuery = !lastQuery.isEmpty();
    clear.setVisibility(hasInitialQuery ? View.VISIBLE : View.GONE);
    clear.setClickable(hasInitialQuery);
    clear.setAlpha(hasInitialQuery ? 1f : 0f);
    search.addView(clear, a.dp(48), -1);
    field.addTextChangedListener(
        new TextWatcher() {
          @Override
          public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

          @Override
          public void onTextChanged(CharSequence text, int start, int before, int count) {
            setClearVisible(text.length() > 0);
            if (text.length() == lastQuery.length() && TextUtils.equals(text, lastQuery)) return;
            lastQuery = text.toString();
            searchChanged.accept(lastQuery);
          }

          @Override
          public void afterTextChanged(Editable text) {}
        });
    view.addView(search, new LinearLayout.LayoutParams(0, a.dp(48), 1));

    mediaType =
        new MaterialButton(a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    mediaType.setAllCaps(false);
    mediaType.setSingleLine();
    mediaType.setEllipsize(TextUtils.TruncateAt.END);
    mediaType.setMinWidth(0);
    mediaType.setIconResource(R.drawable.ic_dropdown);
    mediaType.setIconGravity(MaterialButton.ICON_GRAVITY_END);
    mediaType.setInsetTop(0);
    mediaType.setInsetBottom(0);
    mediaType.setGravity(Gravity.CENTER);
    mediaType.setPaddingRelative(a.dp(10), 0, a.dp(8), 0);
    filter = Math.max(0, Math.min(selected, TYPES.length - 1));
    updateLabel();
    mediaType.setOnClickListener(
        v -> {
          finishEditing();
          var menu = new PopupMenu(a, v, Gravity.END);
          for (int i = 0; i < TYPES.length; i++)
            menu.getMenu().add(0, i, i, TYPES[i]).setChecked(i == filter);
          menu.getMenu().setGroupCheckable(0, true, true);
          menu.setOnMenuItemClickListener(
              item -> {
                filter = item.getItemId();
                updateLabel();
                filterChanged.accept(filter);
                return true;
              });
          menu.show();
        });
    var params = new LinearLayout.LayoutParams(-2, a.dp(48));
    params.setMarginStart(a.dp(8));
    view.addView(mediaType, params);
  }

  private void updateLabel() {
    mediaType.setText(TYPES[filter]);
    mediaType.setContentDescription("Media type, " + TYPES[filter]);
  }

  void clear() {
    if (field.length() > 0) field.setText("");
  }

  void resetFilter() {
    if (filter != 0) {
      filter = 0;
      updateLabel();
    }
  }

  private void setClearVisible(boolean visible) {
    boolean currentlyVisible = clear.getVisibility() == View.VISIBLE && clear.isClickable();
    if (visible == currentlyVisible) return;
    clear.animate().cancel();
    clear.setClickable(visible);
    int dur = a.settings.duration(visible ? 140 : 110);
    if (visible) {
      clear.setVisibility(View.VISIBLE);
      if (dur == 0) {
        clear.setAlpha(1f);
        clear.setScaleX(1f);
        clear.setScaleY(1f);
      } else {
        if (clear.getAlpha() <= .05f) {
          clear.setScaleX(.6f);
          clear.setScaleY(.6f);
        }
        clear
            .animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(dur)
            .setInterpolator(Motion.EMPHASIZED_DECELERATE)
            .start();
      }
    } else if (dur == 0) {
      clear.setAlpha(0f);
      clear.setScaleX(.6f);
      clear.setScaleY(.6f);
      clear.setVisibility(View.GONE);
    } else {
      clear
          .animate()
          .alpha(0f)
          .scaleX(.6f)
          .scaleY(.6f)
          .setDuration(dur)
          .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
          .withEndAction(
              () -> {
                if (!clear.isClickable()) clear.setVisibility(View.GONE);
              })
          .start();
    }
  }

  void setEnabled(boolean enabled) {
    field.setEnabled(enabled);
    clear.setEnabled(enabled);
    mediaType.setEnabled(enabled);
    float targetAlpha = enabled ? 1f : .55f;
    view.animate().cancel();
    int dur = a.settings.duration(150);
    if (dur == 0 || Math.abs(view.getAlpha() - targetAlpha) < .005f) {
      view.setAlpha(targetAlpha);
    } else {
      view.animate().alpha(targetAlpha).setDuration(dur).setInterpolator(Motion.DECELERATE).start();
    }
  }

  void finishEditing() {
    if (!field.hasFocus()) return;
    var keyboard = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
    keyboard.hideSoftInputFromWindow(field.getWindowToken(), 0);
    field.clearFocus();
  }
}
