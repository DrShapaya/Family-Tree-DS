package ru.drshapaya.androidft2;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/** Deliver real picker results before asynchronous tree/module initialization. */
public final class ActivityResultStartupTest extends InstrumentationTestCase {
    public void testCancelledAndSelectedFileResultsWaitForStartup() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        Application application = (Application) context.getApplicationContext();
        SharedPreferences prefs = context.getSharedPreferences("androidft-ui", 0);
        boolean hadTraining = prefs.contains("training_offer_handled");
        boolean training = prefs.getBoolean("training_offer_handled", false);
        prefs.edit().putBoolean("training_offer_handled", true).commit();
        TreeState imported = new TreeState();
        imported.addPerson("Startup import fixture", 4000, 3000);
        File input = new File(context.getCacheDir(), "startup-result.json");
        try (FileOutputStream stream = new FileOutputStream(input)) {
            stream.write(new TreeStore(context).exportText(imported).getBytes(StandardCharsets.UTF_8));
        }
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<MainActivity> created = new AtomicReference<>();
        Application.ActivityLifecycleCallbacks callbacks = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity candidate, Bundle saved) {
                if (!(candidate instanceof MainActivity)) return;
                MainActivity activity = (MainActivity) candidate;
                created.set(activity);
                try {
                    assertNull("Result must arrive before the tree loads", activity.state);
                    activity.onActivityResult(MainActivity.REQ_IMPORT, Activity.RESULT_CANCELED, null);
                    activity.onActivityResult(MainActivity.REQ_IMPORT, Activity.RESULT_OK,
                        new Intent().setData(Uri.fromFile(input)));
                } catch (Throwable error) { failure.set(error); }
            }
            @Override public void onActivityStarted(Activity a) { }
            @Override public void onActivityResumed(Activity a) { }
            @Override public void onActivityPaused(Activity a) { }
            @Override public void onActivityStopped(Activity a) { }
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) { }
            @Override public void onActivityDestroyed(Activity a) { }
        };
        Dialog[] confirmation = {null};
        application.registerActivityLifecycleCallbacks(callbacks);
        try {
            MainActivity activity = (MainActivity) getInstrumentation().startActivitySync(
                new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            if (failure.get() != null) throw new AssertionError("Early picker result failed", failure.get());
            TestStartup.await(getInstrumentation(), activity);
            long deadline = SystemClock.uptimeMillis() + 10_000;
            while (confirmation[0] == null && SystemClock.uptimeMillis() < deadline) {
                getInstrumentation().runOnMainSync(() -> {
                    try {
                        Field files = MainActivity.class.getDeclaredField("filesModule"); files.setAccessible(true);
                        Field dialog = MainActivityFiles.class.getDeclaredField("importConfirmation"); dialog.setAccessible(true);
                        confirmation[0] = (Dialog) dialog.get(files.get(activity));
                    } catch (Exception error) { throw new AssertionError(error); }
                });
                if (confirmation[0] == null) SystemClock.sleep(25);
            }
            assertNotNull("Selected file must still reach import confirmation after startup", confirmation[0]);
            getInstrumentation().runOnMainSync(() -> assertTrue(confirmation[0].isShowing()));
        } finally {
            application.unregisterActivityLifecycleCallbacks(callbacks);
            getInstrumentation().runOnMainSync(() -> {
                if (confirmation[0] != null) confirmation[0].dismiss();
                if (created.get() != null) created.get().finish();
            });
            SharedPreferences.Editor restore = prefs.edit();
            if (hadTraining) restore.putBoolean("training_offer_handled", training);
            else restore.remove("training_offer_handled");
            restore.commit(); input.delete();
        }
    }
}
