package gh.remowashere.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.text.InputType;
import android.util.TypedValue;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

/**
 * A single-line text field in the MP02 menu style: white text on the dark screen, a thin dimmed
 * underline, and the device's T9 keyboard. It is an ordinary {@link EditText}, so callers use all
 * the usual methods; this class only sets the look and adds keyboard show/hide convenience.
 *
 * Original implementation. Licensed MIT with the rest of repunkt.
 */
public final class Input extends EditText {

    public Input(Context c, String hint) {
        super(c);
        setSingleLine(true);
        setTypeface(Ui.FONT);
        setTextSize(TypedValue.COMPLEX_UNIT_PX, Ui.ROW_T * Ui.scale(c));
        setTextColor(Ui.FG);
        setHint(hint);
        setHintTextColor(Ui.DIM);
        setBackgroundTintList(ColorStateList.valueOf(Ui.DIM)); // tint the default underline, not a box
        setDefaultFocusHighlightEnabled(false);
        setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        setImeOptions(EditorInfo.IME_ACTION_DONE);
    }

    private InputMethodManager imm() {
        return (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
    }

    /** Take focus and raise the keyboard. */
    public void showKeyboard() {
        requestFocus();
        imm().showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
    }

    /** Drop the keyboard. */
    public void hideKeyboard() {
        imm().hideSoftInputFromWindow(getWindowToken(), 0);
    }
}
