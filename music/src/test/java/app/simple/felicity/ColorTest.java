package app.simple.felicity;

import android.app.Application;

import androidx.core.graphics.ColorUtils;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Runs under Robolectric because ColorUtils touches android.graphics.Color, which is a
 * stubbed no-op on the plain JVM. A bare Application is configured so the production app
 * class is not initialized for a color conversion check.
 */
@RunWith (RobolectricTestRunner.class)
@Config (application = Application.class)
public class ColorTest {
    @Test
    public void testColors() {
        double tone = 6.0;
        double chroma = 4.0;
        double hue = 120.0; // Greenish
        double hueRad = Math.toRadians(hue);
        double a = chroma * Math.cos(hueRad);
        double b = chroma * Math.sin(hueRad);
        int color = ColorUtils.LABToColor(tone, a, b);
        System.out.printf("L=%.1f, chroma=%.1f, hue=%.1f -> R=%d G=%d B=%d\n", tone, a, b, (color >> 16) & 0xFF, (color >> 8) & 0xFF, color & 0xFF);
    }
}
