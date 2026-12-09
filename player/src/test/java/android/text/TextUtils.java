package android.text;

/**
 * JVM unit-test shadow of the Android framework class with its real semantics (the mockable
 * android.jar returns false for isEmpty(null), which breaks Media3 language matching in tests).
 */
public class TextUtils {
    public static boolean isEmpty(CharSequence str) {
        return str == null || str.length() == 0;
    }

    public static boolean equals(CharSequence a, CharSequence b) {
        if (a == b) return true;
        if (a == null || b == null || a.length() != b.length()) return false;
        return a.toString().contentEquals(b);
    }
}
