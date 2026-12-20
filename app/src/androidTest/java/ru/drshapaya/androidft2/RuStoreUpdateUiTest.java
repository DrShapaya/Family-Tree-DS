package ru.drshapaya.androidft2;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.function.BooleanSupplier;

import kotlin.Pair;
import kotlin.Unit;
import kotlin.jvm.internal.DefaultConstructorMarker;
import ru.rustore.sdk.appupdate.errors.RuStoreInstallException;
import ru.rustore.sdk.appupdate.listener.InstallStateUpdateListener;
import ru.rustore.sdk.appupdate.manager.RuStoreAppUpdateManager;
import ru.rustore.sdk.appupdate.model.AppUpdateInfo;
import ru.rustore.sdk.appupdate.model.AppUpdateOptions;
import ru.rustore.sdk.appupdate.model.AppUpdateType;
import ru.rustore.sdk.appupdate.model.InstallState;
import ru.rustore.sdk.appupdate.model.InstallStatus;
import ru.rustore.sdk.appupdate.model.UpdateAvailability;
import ru.rustore.sdk.core.tasks.Task;
import ru.vk.store.sdk.lib.errors.InstallErrorCode;

public final class RuStoreUpdateUiTest extends InstrumentationTestCase {
    private Context context;
    private MainActivity activity;
    private RuStoreUpdates originalUpdates;
    private String originalLanguage;
    private boolean hadTrainingOffer;
    private boolean trainingOfferHandled;
    private FakeStore store;

    @Override protected void setUp() throws Exception {
        super.setUp();
        context = getInstrumentation().getTargetContext();
        originalLanguage = AppLanguage.mode(context);
        AppLanguage.setMode(context, AppLanguage.RUSSIAN);
        var prefs = context.getSharedPreferences("androidft-ui", Context.MODE_PRIVATE);
        hadTrainingOffer = prefs.contains("training_offer_handled");
        trainingOfferHandled = prefs.getBoolean("training_offer_handled", false);
        prefs.edit().putBoolean("training_offer_handled", true).commit();
        originalUpdates = (RuStoreUpdates) field(RuStoreUpdates.class, "instance").get(null);
        activity = (MainActivity) getInstrumentation().startActivitySync(new Intent(context, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        TestStartup.await(getInstrumentation(), activity);
    }

    @Override protected void tearDown() throws Exception {
        if (activity != null) main(() -> activity.finish());
        getInstrumentation().waitForIdleSync();
        field(RuStoreUpdates.class, "instance").set(null, originalUpdates);
        AppLanguage.setMode(context, originalLanguage);
        var edit = context.getSharedPreferences("androidft-ui", Context.MODE_PRIVATE).edit();
        if (hadTrainingOffer) edit.putBoolean("training_offer_handled", trainingOfferHandled);
        else edit.remove("training_offer_handled");
        edit.commit();
        super.tearDown();
    }

    public void testUpdateConfirmationDownloadInstallAndRetry() throws Exception {
        useFakeStore();
        openAbout();
        expectButton("Проверить обновления", true);
        assertEquals(0, store.checkCount);
        screenshot("check");

        tap();
        expectButton("Проверяем…", false);
        tap();
        assertEquals(1, store.checkCount);
        answer(UpdateAvailability.UPDATE_AVAILABLE, InstallStatus.UNKNOWN);
        expectButton("Обновить", true);
        assertEquals("Доступна версия 2.8.4", status());
        screenshot("available");

        tap();
        expectButton("Открываем RuStore…", false);
        main(() -> store.confirm.getSecond().setTaskSuccessResult(Activity.RESULT_CANCELED));
        expectButton("Проверить обновления", true);
        assertNull(store.listener);

        tap();
        answer(UpdateAvailability.UPDATE_AVAILABLE, InstallStatus.UNKNOWN);
        tap();
        main(() -> store.confirm.getSecond().setTaskSuccessResult(Activity.RESULT_OK));
        expectButton("Скачивается…", false);

        closeAbout();
        InstallState downloaded = installState(InstallStatus.DOWNLOADED);
        main(() -> store.listener.onStateUpdated(downloaded));
        assertNull(store.listener);
        openAbout();
        expectButton("Установить", true);
        assertEquals("Доступна версия 2.8.4", status());

        tap();
        expectButton("Установка…", false);
        main(() -> store.install.getSecond().setTaskErrorResult(
            new RuStoreInstallException(InstallErrorCode.ERROR_ABORTED)));
        expectButton("Установить", true);
        tap();
        main(() -> store.install.getSecond().setTaskSuccessResult(Unit.INSTANCE));
        expectButton("Проверить обновления", true);
    }

    public void testLateResponseAndNetworkRetry() throws Exception {
        useFakeStore();
        openAbout();
        tap();
        closeAbout();
        openAbout();
        expectButton("Проверяем…", false);
        assertEquals(1, store.checkCount);
        main(() -> store.check.getSecond().setTaskErrorResult(new IOException("Offline")));
        expectButton("Проверить обновления", true);
        assertEquals("Не удалось проверить обновления. Попробуйте ещё раз.", status());
        tap();
        answer(UpdateAvailability.UPDATE_NOT_AVAILABLE, InstallStatus.UNKNOWN);
        expectButton("Проверить обновления", true);
        assertEquals("У вас последняя версия", status());
    }

    public void testDarkAboutUpdateAction() throws Exception {
        useFakeStore();
        boolean dark = AppThemePalette.isDark();
        boolean clean = AppThemePalette.isClean();
        main(() -> {
            AppThemePalette.setClean(false);
            AppThemePalette.setDark(true);
        });
        try {
            openAbout();
            expectButton("Проверить обновления", true);
            tap();
            answer(UpdateAvailability.UPDATE_AVAILABLE, InstallStatus.UNKNOWN);
            expectButton("Обновить", true);
            assertEquals("Доступна версия 2.8.4", status());
            screenshot("available-dark");
        } finally {
            main(() -> {
                AppThemePalette.setDark(dark);
                AppThemePalette.setClean(clean);
            });
        }
    }

    public void testRealSdkWithoutRuStoreOpensWebCard() throws Exception {
        try {
            context.getPackageManager().getPackageInfo("ru.vk.store", 0);
            return; // This scenario requires a device without the store.
        } catch (PackageManager.NameNotFoundException expected) {
            field(RuStoreUpdates.class, "instance").set(null, null);
        }
        openAbout();
        tap();
        expectButton("Открыть в RuStore", true);

        Intent[] web = {null};
        Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getPackage() != null) return null;
                web[0] = intent;
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        getInstrumentation().addMonitor(monitor);
        try {
            tap();
            assertNotNull(web[0]);
            assertEquals(MainActivityAbout.STORE_URL, web[0].getDataString());
        } finally {
            getInstrumentation().removeMonitor(monitor);
        }
    }

    private void useFakeStore() throws Exception {
        store = new FakeStore();
        field(RuStoreUpdates.class, "instance").set(null,
            new RuStoreUpdates(context.getPackageName(), () -> store, Runnable::run));
    }

    private void openAbout() throws Exception {
        MainActivityAbout about = (MainActivityAbout) field(MainActivity.class, "aboutModule").get(activity);
        main(about::open);
        await(() -> button() != null);
    }

    private void closeAbout() {
        TestWindowRoots.pressBack(getInstrumentation());
        await(() -> button() == null);
    }

    private void tap() {
        main(() -> {
            Button view = button();
            if (view.isEnabled()) view.performClick();
        });
    }

    private void answer(int availability, int status) throws Exception {
        AppUpdateInfo info = AppUpdateInfo.class.getConstructor(long.class, String.class, String.class,
            long.class, String.class, String.class, long.class, int.class, int.class, int.class,
            String.class, boolean.class, String.class, DefaultConstructorMarker.class)
            .newInstance(1L, "Family Tree DS", "", 100L, context.getPackageName(), "2.8.4", 312L,
                status, availability, 0, "", false, "", null);
        main(() -> store.check.getSecond().setTaskSuccessResult(info));
    }

    private InstallState installState(int status) throws Exception {
        return InstallState.class.getConstructor(int.class, String.class, long.class, long.class, int.class,
            DefaultConstructorMarker.class).newInstance(status, context.getPackageName(), 100L, 100L, 0, null);
    }

    private void expectButton(String label, boolean enabled) {
        await(() -> button() != null && label.contentEquals(button().getText()) && button().isEnabled() == enabled);
        main(() -> {
            Rect bounds = new Rect();
            assertTrue(button().getGlobalVisibleRect(bounds));
            assertEquals(button().getWidth(), bounds.width());
            assertEquals(button().getHeight(), bounds.height());
            assertEquals(enabled, button().getCompoundDrawablesRelative()[0] != null);
            for (int line = 0; line < button().getLineCount(); line++) {
                assertEquals(0, button().getLayout().getEllipsisCount(line));
            }
        });
    }

    private String status() {
        String[] result = {""};
        main(() -> result[0] = ((TextView) find("about.updateStatus")).getText().toString());
        return result[0];
    }

    private Button button() {
        return (Button) find("about.update");
    }

    private View find(String tag) {
        for (View root : TestWindowRoots.views()) {
            View view = root.findViewWithTag(tag);
            if (view != null) return view;
        }
        return null;
    }

    private void await(BooleanSupplier condition) {
        long deadline = SystemClock.uptimeMillis() + 10_000L;
        boolean[] ready = {false};
        do {
            main(() -> ready[0] = condition.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        fail("Timed out waiting for About update action");
    }

    private void main(Runnable work) {
        getInstrumentation().runOnMainSync(work);
    }

    private void screenshot(String name) throws IOException {
        getInstrumentation().waitForIdleSync();
        // The text has changed on the main thread, but the window still needs to present that frame.
        SystemClock.sleep(300);
        Bitmap bitmap = getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull(bitmap);
        try (FileOutputStream stream = new FileOutputStream(new File(context.getFilesDir(), "update-" + name + ".png"))) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream));
        } finally {
            bitmap.recycle();
        }
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static final class FakeStore implements RuStoreAppUpdateManager {
        int checkCount;
        Pair<Task<AppUpdateInfo>, Task<AppUpdateInfo>.TaskResultProvider> check;
        Pair<Task<Integer>, Task<Integer>.TaskResultProvider> confirm;
        Pair<Task<Unit>, Task<Unit>.TaskResultProvider> install;
        InstallStateUpdateListener listener;

        @Override public Task<AppUpdateInfo> getAppUpdateInfo() {
            checkCount++;
            check = Task.Companion.create();
            return check.getFirst();
        }

        @Override public Task<Integer> startUpdateFlow(AppUpdateInfo info, AppUpdateOptions options) {
            assertEquals(AppUpdateType.FLEXIBLE, options.getAppUpdateType());
            confirm = Task.Companion.create();
            return confirm.getFirst();
        }

        @Override public Task<Unit> completeUpdate(AppUpdateOptions options) {
            assertEquals(AppUpdateType.FLEXIBLE, options.getAppUpdateType());
            install = Task.Companion.create();
            return install.getFirst();
        }

        @Override public void registerListener(InstallStateUpdateListener listener) {
            assertNull(this.listener);
            this.listener = listener;
        }

        @Override public void unregisterListener(InstallStateUpdateListener listener) {
            assertSame(this.listener, listener);
            this.listener = null;
        }
    }
}
