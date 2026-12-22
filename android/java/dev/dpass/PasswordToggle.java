package dev.dpass;

import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;

/** Change only the transformation, keeping the password IME and selection. */
public final class PasswordToggle extends CheckBox {
    public PasswordToggle(EditText field) {
        super(field.getContext());
        setText("Показать пароль");
        setSaveEnabled(false);
        field.setSaveEnabled(false);
        setOnCheckedChangeListener((button, visible) -> {
            int start = field.getSelectionStart(), end = field.getSelectionEnd();
            field.setTransformationMethod(visible ? null : PasswordTransformationMethod.getInstance());
            if (start >= 0 && end >= 0) field.setSelection(start, end);
        });
    }

    public static void hideAll(View view) {
        if (view instanceof PasswordToggle) ((PasswordToggle)view).setChecked(false);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i=0; i<group.getChildCount(); ++i) hideAll(group.getChildAt(i));
        }
    }
}
