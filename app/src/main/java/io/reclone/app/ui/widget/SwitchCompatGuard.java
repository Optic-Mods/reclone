package io.reclone.app.ui.widget;

import androidx.appcompat.widget.SwitchCompat;

import io.reclone.app.R;

/**
 * Keeps {@link SwitchCompat} (and its subclasses such as {@code MaterialSwitch}) safe to measure.
 *
 * <p>{@code SwitchCompat.onMeasure()} builds a {@code StaticLayout} from the transformed
 * on/off text whenever {@code showText} is true. A null {@code CharSequence} therefore
 * crashes during measurement with:
 *
 * <pre>
 * java.lang.NullPointerException: Attempt to invoke interface method
 * 'int java.lang.CharSequence.length()' on a null object reference
 *     at android.text.StaticLayout.&lt;init&gt;
 *     at androidx.appcompat.widget.SwitchCompat.makeLayout
 *     at androidx.appcompat.widget.SwitchCompat.onMeasure
 * </pre>
 *
 * <p>The style-level fix ({@code Widget.ReClone.CompoundButton.MaterialSwitch}) covers every
 * switch inflated from a layout. This class covers switches created in code, where a missing
 * style or a theme change could reintroduce the null text: it installs real non-null on/off
 * text and only leaves {@code showText} enabled when both values are usable.
 *
 * <p>The visible label ({@code android:text}) and accessibility semantics are untouched.
 */
public final class SwitchCompatGuard {

    private SwitchCompatGuard() {
    }

    /**
     * Installs non-null on/off text and keeps {@code showText} consistent with it.
     * Safe to call more than once and before the first measurement pass.
     */
    public static void applyDefaults(SwitchCompat view) {
        if (view == null) {
            return;
        }
        CharSequence textOn = view.getTextOn();
        CharSequence textOff = view.getTextOff();
        if (textOn == null) {
            textOn = view.getContext().getString(R.string.switch_on);
        }
        if (textOff == null) {
            textOff = view.getContext().getString(R.string.switch_off);
        }
        view.setTextOn(textOn);
        view.setTextOff(textOff);
        alignShowText(view);
    }

    /**
     * Disables on/off text rendering unless both values are present, which is the only
     * state in which {@code SwitchCompat.makeLayout()} can safely run.
     */
    public static void alignShowText(SwitchCompat view) {
        if (view == null) {
            return;
        }
        boolean usable = view.getTextOn() != null && view.getTextOff() != null;
        view.setShowText(view.getShowText() && usable);
    }
}
