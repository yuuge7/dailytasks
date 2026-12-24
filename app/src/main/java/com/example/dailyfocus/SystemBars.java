package com.example.dailyfocus;

import android.app.Activity;
import android.view.View;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

/**
 * De la Android 15 (targetSdk 35+) fereastra se întinde obligatoriu sub barele de sistem.
 * Fără spațiu rezervat, antetul ajunge sub bara de stare, iar butoanele de jos sub cea de
 * navigare. Pe versiunile mai vechi insets-urile ajung deja consumate, deci nu schimbă nimic.
 */
final class SystemBars {

    private SystemBars() {}

    static void padContent(Activity activity) {
        View content = activity.findViewById(android.R.id.content);
        ViewCompat.setOnApplyWindowInsetsListener(content, (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }
}
