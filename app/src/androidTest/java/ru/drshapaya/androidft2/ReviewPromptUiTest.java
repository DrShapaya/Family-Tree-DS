package ru.drshapaya.androidft2;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.view.KeyEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Real activity/import/lifecycle gates with an injected SDK boundary; no fake rating UI. */
public final class ReviewPromptUiTest extends InstrumentationTestCase {
    private MainActivity activity;
    private TreeState original;
    private SharedPreferences prefs, uiPrefs;
    private Map<String, ?> savedPrefs;
    private boolean hadTraining, training;
    private Dialog dialog;
    private final FakeBackend backend = new FakeBackend();

    @Override protected void setUp() throws Exception {
        super.setUp();
        Context context = getInstrumentation().getTargetContext();
        prefs = context.getSharedPreferences(RuStoreReviewPrompter.PREFERENCES, Context.MODE_PRIVATE);
        savedPrefs = prefs.getAll(); prefs.edit().clear().commit();
        uiPrefs = context.getSharedPreferences("androidft-ui", Context.MODE_PRIVATE);
        hadTraining = uiPrefs.contains("training_offer_handled");
        training = uiPrefs.getBoolean("training_offer_handled", false);
        uiPrefs.edit().putBoolean("training_offer_handled", true).commit();
        onMain(() -> setInstance(new RuStoreReviewPrompter(context, backend)));
        activity = (MainActivity) getInstrumentation().startActivitySync(new Intent(context, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        TestStartup.await(getInstrumentation(), activity);
        onMain(() -> {
            original = TreeStateCopier.copy(activity.state);
            // A blank start screen intentionally blocks ratings; use a real record for policy tests.
            if (activity.state.needsTreeStart()) {
                activity.state = new TreeState();
                activity.state.addPerson("Review fixture", 4000, 3000);
                activity.bindState();
            }
        });
        await(() -> activity.canPromptReview());
    }

    @Override protected void tearDown() throws Exception {
        if (activity != null) {
            onMain(() -> {
                if (dialog != null) dialog.dismiss();
                activity.state = original; activity.saveOnly(); activity.finish();
            });
            getInstrumentation().waitForIdleSync();
        }
        onMain(() -> setInstance(null));
        SharedPreferences.Editor restore = prefs.edit().clear();
        for (Map.Entry<String, ?> entry : savedPrefs.entrySet()) {
            if (entry.getValue() instanceof Long) restore.putLong(entry.getKey(), (Long) entry.getValue());
            if (entry.getValue() instanceof Boolean) restore.putBoolean(entry.getKey(), (Boolean) entry.getValue());
        }
        restore.commit();
        SharedPreferences.Editor ui = uiPrefs.edit();
        if (hadTraining) ui.putBoolean("training_offer_handled", training); else ui.remove("training_offer_handled");
        ui.commit();
        super.tearDown();
    }

    public void testSuccessfulImportWaitsForConfirmationAndDrawAndNeverRepeats() throws Exception {
        TreeState imported = new TreeState();
        Person person = new Person("review-import"); person.name = "Review import";
        person.x = 100; person.y = 100;
        imported.people.put(person.id, person); imported.rootId = person.id;
        File input = new File(activity.getCacheDir(), "review-success.json");
        try (FileOutputStream stream = new FileOutputStream(input)) {
            stream.write(activity.store.exportText(imported).getBytes("UTF-8"));
        }
        onMain(() -> ((MainActivityFiles) files()).importFromUri(Uri.fromFile(input)));
        await(() -> field(files(), "importConfirmation") != null);
        SystemClock.sleep(1800);
        assertEquals(0, backend.requests);
        onMain(() -> {
            dialog = (Dialog) field(files(), "importConfirmation");
            assertTrue("Import confirmation must be visible", dialog.isShowing());
            dialog.getWindow().getDecorView().findViewWithTag("appDialog.action.1").performClick();
        });
        await(() -> backend.launches == 1);
        onMain(() -> {
            assertTrue(activity.hasWindowFocus()); assertTrue(activity.state.people.containsKey(person.id));
            assertTrue(activity.treeView.isShown()); assertTrue(prefs.getBoolean("imported", false));
            assertFalse(prefs.getBoolean("flow_completed", false));
            backend.success.run();
            activity.onTreeImportedForReview();
        });
        SystemClock.sleep(2100);
        assertEquals(1, backend.requests); assertEquals(1, backend.launches);
        assertTrue(prefs.getBoolean("flow_completed", false));
        // Simulate a fresh process loading persisted policy, while keeping the real UI.
        replacePrompter(ReviewPromptCoordinator.FOREGROUND_TARGET_MS, true);
        SystemClock.sleep(1800);
        assertEquals(1, backend.requests);
    }

    public void testCancelledAndMalformedImportAndStartupDoNotTrigger() throws Exception {
        assertEquals(0, backend.requests); assertFalse(prefs.getBoolean("imported", false));
        onMain(() -> {
            dialog = (Dialog) invoke(files(), "confirmImportedTree",
                new Class<?>[]{TreeState.class, String.class, String.class}, new TreeState(), "cancel.json", "");
            dialog.cancel();
        });
        File invalid = new File(activity.getCacheDir(), "review-invalid.json");
        try (FileOutputStream stream = new FileOutputStream(invalid)) { stream.write("{broken".getBytes("UTF-8")); }
        onMain(() -> ((MainActivityFiles) files()).importFromUri(Uri.fromFile(invalid)));
        await(() -> !(Boolean) field(files(), "importing") && !activity.hasWindowFocus());
        getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        await(() -> activity.canPromptReview());
        assertEquals(0, backend.requests); assertFalse(prefs.getBoolean("imported", false));
        onMain(() -> assertFalse(activity.state.needsTreeStart()));
    }

    public void testStartScreenAndWizardDeferPreparedReview() throws Exception {
        backend.deferPreparation = true;
        replacePrompter(ReviewPromptCoordinator.FOREGROUND_TARGET_MS, false);
        await(() -> backend.requests == 1);
        onMain(() -> {
            activity.state = new TreeState(); activity.bindState();
            backend.prepared();
        });
        SystemClock.sleep(1800); assertEquals(0, backend.launches);
        onMain(() -> {
            Person p=activity.state.addPerson("Первый человек",4000,3000);
            p.starterPlaceholder=true; activity.bindState();
        });
        SystemClock.sleep(1800); assertEquals(0, backend.launches);
        onMain(() -> activity.quickStart());
        SystemClock.sleep(400);
        onMain(() -> { activity.state.selectedPerson().notes="A real record"; activity.bindState(); });
        SystemClock.sleep(1800); assertEquals(0, backend.launches);
        getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        await(() -> backend.launches == 1);
    }

    public void testFifteenMinuteThresholdWaitsForDialogAndOperation() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try {
            onMain(() -> {
                Runnable cancelled = RuStoreReviewPrompter.operation(() -> fail("Cancelled queued work must not run"));
                RuStoreReviewPrompter.cancelOperation(cancelled);
                RuStoreReviewPrompter.cancelOperation(cancelled);
                cancelled.run();
                dialog = AppDialog.create(activity, R.drawable.ic_menu_file, "Review test").message("Busy");
                dialog.show();
                new Thread(RuStoreReviewPrompter.operation(() -> {
                    try { release.await(); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                }), "review-test-operation").start();
            });
            replacePrompter(ReviewPromptCoordinator.FOREGROUND_TARGET_MS, false);
            SystemClock.sleep(1800); assertEquals(0, backend.requests);
            onMain(() -> dialog.dismiss());
            SystemClock.sleep(2100); assertEquals(0, backend.requests);
            release.countDown();
            await(() -> backend.launches == 1);
            onMain(() -> backend.success.run());
            assertTrue(prefs.getBoolean("flow_completed", false));
        } finally { release.countDown(); }
    }

    public void testBackgroundDoesNotCountAndPreparedRequestCannotLaunchUntilResume() throws Exception {
        backend.deferPreparation = true;
        replacePrompter(ReviewPromptCoordinator.FOREGROUND_TARGET_MS, false);
        await(() -> backend.requests == 1);
        onMain(() -> activity.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)));
        await(() -> !activity.hasWindowFocus());
        long paused = prefs.getLong("foreground_ms", -1);
        onMain(() -> backend.prepared());
        SystemClock.sleep(1600);
        assertEquals(paused, prefs.getLong("foreground_ms", -1)); assertEquals(0, backend.launches);
        Intent resume = new Intent(activity, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        getInstrumentation().getTargetContext().startActivity(resume);
        await(() -> backend.launches == 1);
        onMain(() -> backend.success.run());
    }

    public void testSdkFailureDoesNotRepeatOnScreenReopen() throws Exception {
        backend.failPreparation = true;
        replacePrompter(ReviewPromptCoordinator.FOREGROUND_TARGET_MS, false);
        await(() -> backend.requests == 1);
        onMain(() -> { activity.showPanel("settings"); activity.showPanel(""); });
        SystemClock.sleep(2200);
        assertEquals(1, backend.requests); assertEquals(0, backend.launches);
        assertFalse(prefs.getBoolean("flow_completed", false));
        assertTrue(prefs.getLong("retry_after", 0) > System.currentTimeMillis());
    }

    public void testRealSdkWithoutRuStoreIsSilent() throws Exception {
        try {
            activity.getPackageManager().getPackageInfo("ru.vk.store", 0);
            fail("This smoke check requires a device without RuStore");
        } catch (android.content.pm.PackageManager.NameNotFoundException expected) { }
        onMain(() -> {
            RuStoreReviewPrompter.get(activity).pause(activity);
            prefs.edit().putLong("foreground_ms", ReviewPromptCoordinator.FOREGROUND_TARGET_MS).commit();
            setInstance(null);
            RuStoreReviewPrompter next = RuStoreReviewPrompter.get(activity);
            setField(activity, "reviewPrompter", next); next.resume(activity);
        });
        await(() -> prefs.getLong("retry_after", 0) > 0);
        await(() -> !(Boolean) field(field(RuStoreReviewPrompter.get(activity), "coordinator"), "preparing"));
        assertFalse(prefs.getBoolean("flow_completed", false));
        await(() -> activity.canPromptReview());
        assertEquals(0, backend.requests);
    }

    public void testBackgroundTimeIsExcludedBeforeThreshold() throws Exception {
        onMain(() -> activity.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)));
        await(() -> (Long) field(field(RuStoreReviewPrompter.get(activity), "coordinator"), "foregroundSince") < 0);
        long paused = prefs.getLong("foreground_ms", -1);
        assertTrue(paused > 0 && paused < ReviewPromptCoordinator.FOREGROUND_TARGET_MS);
        SystemClock.sleep(1600);
        assertEquals(paused, prefs.getLong("foreground_ms", -1));
        getInstrumentation().getTargetContext().startActivity(new Intent(activity, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        await(() -> activity.canPromptReview());
        assertEquals(0, backend.requests);
    }

    public void testFailedImportSaveCannotMakeReviewEligible() throws Exception {
        TreeSaveCoordinator originalSaver = (TreeSaveCoordinator) field(activity, "saveCoordinator");
        File parentFile = new File(activity.getCacheDir(), "review-blocked-parent");
        try (FileOutputStream stream = new FileOutputStream(parentFile)) { stream.write(1); }
        TreeStore failingStore = new TreeStore(activity);
        File destination = new File(parentFile, "tree.ftree");
        setField(failingStore, "file", destination);
        setField(failingStore, "atomicFile", new android.util.AtomicFile(destination));
        TreeSaveCoordinator failingSaver = new TreeSaveCoordinator(failingStore, () -> activity.state,
            () -> {}, new TreeSaveCoordinator.Listener() { @Override public void onSaveError() {} });
        try {
            onMain(() -> {
                setField(activity, "saveCoordinator", failingSaver);
                activity.onTreeImportedForReview();
            });
            await(() -> !(Boolean) field(activity, "reviewImportSaving"));
            SystemClock.sleep(1800);
            assertFalse(prefs.getBoolean("imported", false));
            assertEquals(0, backend.requests);
        } finally {
            onMain(() -> { failingSaver.close(); setField(activity, "saveCoordinator", originalSaver); });
        }
    }

    private void replacePrompter(long foreground, boolean completed) {
        onMain(() -> {
            RuStoreReviewPrompter.get(activity).pause(activity);
            prefs.edit().putLong("foreground_ms", foreground).putBoolean("flow_completed", completed).commit();
            RuStoreReviewPrompter next = new RuStoreReviewPrompter(activity.getApplicationContext(), backend);
            setInstance(next); setField(activity, "reviewPrompter", next); next.resume(activity);
        });
    }

    private final class FakeBackend implements ReviewPromptCoordinator.Backend {
        int requests, launches;
        boolean deferPreparation, failPreparation;
        Consumer<ReviewPromptCoordinator.Flow> ready;
        Runnable success;
        @Override public void prepare(Consumer<ReviewPromptCoordinator.Flow> ready, Runnable failure) {
            requests++; this.ready = ready;
            if (failPreparation) failure.run(); else if (!deferPreparation) prepared();
        }
        void prepared() {
            ready.accept((success, failure) -> {
                assertTrue("Launch must wait for the real activity gate", activity.canPromptReview());
                launches++; this.success = success;
            });
        }
    }

    private Object files() { return field(activity, "filesModule"); }
    private void await(BooleanSupplier condition) {
        long deadline = SystemClock.uptimeMillis() + 30_000;
        boolean[] ready = {false};
        while (SystemClock.uptimeMillis() < deadline) {
            onMain(() -> ready[0] = condition.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(50);
        }
        fail("Condition timed out");
    }
    private Object field(Object target, String name) {
        try { Field value = target.getClass().getDeclaredField(name); value.setAccessible(true); return value.get(target); }
        catch (Exception error) { throw new AssertionError(error); }
    }
    private void setField(Object target, String name, Object value) {
        try { Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value); }
        catch (Exception error) { throw new AssertionError(error); }
    }
    private void setInstance(RuStoreReviewPrompter value) {
        try { Field field = RuStoreReviewPrompter.class.getDeclaredField("instance"); field.setAccessible(true); field.set(null, value); }
        catch (Exception error) { throw new AssertionError(error); }
    }
    private Object invoke(Object target, String name, Class<?>[] types, Object... args) {
        try { Method method = target.getClass().getDeclaredMethod(name, types); method.setAccessible(true); return method.invoke(target, args); }
        catch (Exception error) { throw new AssertionError(error); }
    }
    private void onMain(Runnable action) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> { try { action.run(); } catch (Throwable failure) { error.set(failure); } });
        if (error.get() != null) throw new AssertionError(error.get());
    }
}
