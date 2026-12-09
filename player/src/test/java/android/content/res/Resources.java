package android.content.res;

import java.util.Locale;

/**
 * JVM unit-test shadow of the Android framework class (the mockable android.jar returns null
 * from getSystem()). Media3's DefaultTrackSelector reads the system locale through it; tests
 * that care about the device language set track-selection preferences explicitly instead.
 */
public class Resources {
    private static final Resources SYSTEM = new Resources();

    public static Resources getSystem() {
        return SYSTEM;
    }

    public Configuration getConfiguration() {
        Configuration configuration = new Configuration();
        configuration.locale = Locale.US;
        return configuration;
    }
}
