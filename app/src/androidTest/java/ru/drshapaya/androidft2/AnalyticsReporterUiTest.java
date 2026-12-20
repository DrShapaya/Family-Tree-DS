package ru.drshapaya.androidft2;

import android.app.Application;
import android.test.InstrumentationTestCase;
import java.lang.reflect.Field;

/** Debug app startup must not activate the production analytics counter. */
public final class AnalyticsReporterUiTest extends InstrumentationTestCase {
    public void testDebugStartupLeavesAnalyticsInactive() throws Exception {
        assertTrue("Run this check against the debug application", BuildConfig.DEBUG);
        Application application = (Application) getInstrumentation().getTargetContext()
            .getApplicationContext();
        AnalyticsReporter.initialize(application);
        Field active = AnalyticsReporter.class.getDeclaredField("active");
        active.setAccessible(true);
        assertFalse("Debug startup activated production analytics", active.getBoolean(null));
    }
}
