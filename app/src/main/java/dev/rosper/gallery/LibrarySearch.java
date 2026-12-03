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
    clear.setVisibility(lastQuery.isEmpty() ? View.GONE : View.VISIBLE);
    search.addView(clear, a.dp(48), -1);
    field.addTextChangedListener(
        new TextWatcher() {
          @Override
          public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

          @Override
          public void onTextChanged(CharSequence text, int start, int before, int count) {
            int visibility = text.length() == 0 ? View.GONE : View.VISIBLE;
            if (clear.getVisibility() != visibility) clear.setVisibility(visibility);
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

  void setEnabled(boolean enabled) {
    field.setEnabled(enabled);
    clear.setEnabled(enabled);
    mediaType.setEnabled(enabled);
    view.setAlpha(enabled ? 1f : .55f);
  }

  void finishEditing() {
    if (!field.hasFocus()) return;
    var keyboard = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
    keyboard.hideSoftInputFromWindow(field.getWindowToken(), 0);
    field.clearFocus();
  }
}
