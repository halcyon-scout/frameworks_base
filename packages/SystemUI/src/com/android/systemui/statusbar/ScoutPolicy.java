// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.statusbar;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Stateless notification checks and a proximity recognizer with no Android dependencies. */
final class ScoutPolicy {
    private static final Pattern TEMPERATURE =
            Pattern.compile("(?<![0-9.+-])([+-]?[0-9]{1,3})\\s*°\\s*([CFcf])\\b");

    static String temperature(CharSequence text) {
        if (text == null) return null;
        Matcher hit = TEMPERATURE.matcher(text.subSequence(0, Math.min(text.length(), 120)));
        if (!hit.find()) return null;
        int value = Integer.parseInt(hit.group(1));
        boolean celsius = "C".equalsIgnoreCase(hit.group(2));
        if (value < (celsius ? -90 : -130) || value > (celsius ? 60 : 140)) return null;
        return value + (celsius ? "°C" : "°F");
    }

    static boolean canShow(boolean unlocked, boolean interactive, boolean intercepted,
            boolean hidden, boolean ongoing, int importance) {
        return unlocked && interactive && !intercepted && !hidden && !ongoing && importance == 3;
    }

    static final class Wave {
        private boolean ready;
        private long nearAt = -1;
        private long firstEnd = -1;
        private long quietUntil;

        void reset() {
            ready = false;
            nearAt = firstEnd = -1;
            quietUntil = 0;
        }

        boolean sample(long now, boolean near) {
            if (now < quietUntil) return false;
            if (near) {
                if (ready && nearAt == -1) nearAt = now;
                return false;
            }
            ready = true; // A pocket exit alone must never trigger a shortcut.
            if (nearAt == -1) return false;
            long start = nearAt;
            nearAt = -1;
            if (now - start < 65 || now - start > 480) {
                firstEnd = -1;
                return false;
            }
            long gap = start - firstEnd;
            if (firstEnd >= 0 && gap >= 85 && gap <= 550) {
                firstEnd = -1;
                quietUntil = now + 2400;
                return true;
            }
            firstEnd = now;
            return false;
        }
    }
}
