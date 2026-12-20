package ru.drshapaya.androidft2;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;

import ru.rustore.sdk.appupdate.errors.RuStoreInstallException;
import ru.rustore.sdk.appupdate.listener.InstallStateUpdateListener;
import ru.rustore.sdk.appupdate.manager.RuStoreAppUpdateManager;
import ru.rustore.sdk.appupdate.manager.factory.RuStoreAppUpdateManagerFactory;
import ru.rustore.sdk.appupdate.model.AppUpdateInfo;
import ru.rustore.sdk.appupdate.model.AppUpdateOptions;
import ru.rustore.sdk.appupdate.model.AppUpdateType;
import ru.rustore.sdk.appupdate.model.InstallState;
import ru.rustore.sdk.appupdate.model.InstallStatus;
import ru.rustore.sdk.appupdate.model.UpdateAvailability;
import ru.rustore.sdk.core.exception.RuStoreApplicationBannedException;
import ru.rustore.sdk.core.exception.RuStoreFeatureAvailabilityException;
import ru.rustore.sdk.core.exception.RuStoreNotInstalledException;
import ru.rustore.sdk.core.exception.RuStoreOutdatedException;
import ru.rustore.sdk.core.exception.RuStoreServiceUnavailableException;
import ru.rustore.sdk.core.exception.RuStoreUserBannedException;
import ru.rustore.sdk.core.exception.RuStoreUserUnauthorizedException;
import ru.rustore.sdk.core.presentation.ActivityResult;
import ru.rustore.sdk.core.tasks.TaskCancellationException;
import ru.vk.store.sdk.lib.errors.InstallErrorCode;

/** Main-thread owner of the voluntary update flow, including while About is closed. */
final class RuStoreUpdates {
    enum State {
        CHECK, CHECKING, CURRENT, CHECK_FAILED, STORE, UPDATE, STARTING,
        DOWNLOADING, INSTALL, INSTALLING, UPDATE_FAILED, INSTALL_FAILED
    }

    private static final String TAG = "RuStoreUpdates";
    private static RuStoreUpdates instance;

    private final String packageName;
    private final Supplier<RuStoreAppUpdateManager> createManager;
    private final Executor main;
    private RuStoreAppUpdateManager manager;
    private Consumer<State> observer;
    private State state = State.CHECK;
    private int operation;
    private String version = "";
    private AppUpdateInfo available;
    private InstallStateUpdateListener downloadListener;
    private InstallState statusBeforeConfirmation;

    static RuStoreUpdates get(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            Handler handler = new Handler(Looper.getMainLooper());
            instance = new RuStoreUpdates(app.getPackageName(), () ->
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? RuStoreAppUpdateManagerFactory.INSTANCE.create(app) : null, handler::post);
        }
        return instance;
    }

    RuStoreUpdates(String packageName, Supplier<RuStoreAppUpdateManager> createManager, Executor main) {
        this.packageName = packageName;
        this.createManager = createManager;
        this.main = main;
    }

    void observe(Consumer<State> observer) {
        this.observer = observer;
        observer.accept(state);
    }

    void stopObserving(Consumer<State> observer) {
        if (this.observer != observer) return;
        this.observer = null;
        switch (state) {
            case CURRENT, CHECK_FAILED, STORE, UPDATE, UPDATE_FAILED -> finish(State.CHECK);
            default -> { }
        }
    }

    String version() {
        return version;
    }

    void activate(Runnable openStore) {
        switch (state) {
            case CHECK, CURRENT, CHECK_FAILED, UPDATE_FAILED -> check();
            case STORE -> openStore.run();
            case UPDATE -> startUpdate();
            case INSTALL, INSTALL_FAILED -> install();
            default -> { }
        }
    }

    private void check() {
        int request = ++operation;
        show(State.CHECKING);
        try {
            if (manager == null) manager = createManager.get();
            if (manager == null) {
                finish(State.STORE);
                return;
            }
            manager.getAppUpdateInfo()
                .addOnSuccessListener(main, info -> {
                    if (request != operation) return;
                    try {
                        acceptInfo(request, info);
                    } catch (RuntimeException error) {
                        fail(request, State.CHECK_FAILED, error);
                    }
                })
                .addOnFailureListener(main, error -> fail(request, State.CHECK_FAILED, error));
        } catch (RuntimeException error) {
            fail(request, State.CHECK_FAILED, error);
        }
    }

    private void acceptInfo(int request, AppUpdateInfo info) {
        switch (info.getUpdateAvailability()) {
            case UpdateAvailability.UPDATE_NOT_AVAILABLE -> finish(State.CURRENT);
            case UpdateAvailability.UPDATE_AVAILABLE, UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> {
                String name = info.getAvailableVersionName();
                version = name == null ? "" : name.trim();
                int status = info.getInstallStatus();
                if (status == InstallStatus.DOWNLOADED) {
                    finish(State.INSTALL);
                } else if (info.getUpdateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS) {
                    show(status == InstallStatus.INSTALLING ? State.INSTALLING : State.DOWNLOADING);
                    listenForDownload(request);
                } else if (info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)) {
                    available = info;
                    show(State.UPDATE);
                } else {
                    finish(State.STORE);
                }
            }
            default -> finish(State.STORE);
        }
    }

    private void startUpdate() {
        AppUpdateInfo info = available;
        available = null; // RuStore accepts each AppUpdateInfo only once.
        int request = ++operation;
        show(State.STARTING);
        try {
            listenForDownload(request);
            manager.startUpdateFlow(info, options())
                .addOnSuccessListener(main, result -> {
                    if (request != operation) return;
                    if (result == Activity.RESULT_OK) {
                        InstallState earlyStatus = statusBeforeConfirmation;
                        statusBeforeConfirmation = null;
                        show(State.DOWNLOADING);
                        if (earlyStatus != null) onInstallStatus(earlyStatus);
                    } else if (result == Activity.RESULT_CANCELED) {
                        finish(State.CHECK);
                    } else {
                        finish(result == ActivityResult.ACTIVITY_NOT_FOUND ? State.STORE : State.UPDATE_FAILED);
                    }
                })
                .addOnFailureListener(main, error -> fail(request, State.UPDATE_FAILED, error));
        } catch (RuntimeException error) {
            fail(request, State.UPDATE_FAILED, error);
        }
    }

    private void listenForDownload(int request) {
        downloadListener = status -> main.execute(() -> {
            if (request != operation || !packageName.equals(status.getPackageName())) return;
            if (state == State.STARTING) {
                // The listener can deliver the first progress event before the confirmation result.
                if (status.getInstallStatus() != InstallStatus.UNKNOWN || statusBeforeConfirmation != null) {
                    statusBeforeConfirmation = status;
                }
            } else {
                onInstallStatus(status);
            }
        });
        manager.registerListener(downloadListener);
    }

    private void onInstallStatus(InstallState status) {
        switch (status.getInstallStatus()) {
            case InstallStatus.PENDING, InstallStatus.DOWNLOADING -> show(State.DOWNLOADING);
            case InstallStatus.INSTALLING -> show(State.INSTALLING);
            case InstallStatus.DOWNLOADED -> finish(State.INSTALL);
            case InstallStatus.DOWNLOAD_INTERRUPTED, InstallStatus.UNKNOWN -> finish(State.CHECK);
            case InstallStatus.FAILED -> fail(operation,
                state == State.INSTALLING ? State.INSTALL_FAILED : State.UPDATE_FAILED,
                new RuStoreInstallException(status.getInstallErrorCode()));
            default -> { }
        }
    }

    private void install() {
        int request = ++operation;
        show(State.INSTALLING);
        try {
            manager.completeUpdate(options())
                .addOnSuccessListener(main, unused -> {
                    if (request == operation) finish(State.CHECK);
                })
                .addOnFailureListener(main, error -> fail(request, State.INSTALL_FAILED, error));
        } catch (RuntimeException error) {
            fail(request, State.INSTALL_FAILED, error);
        }
    }

    private AppUpdateOptions options() {
        return new AppUpdateOptions.Builder().appUpdateType(AppUpdateType.FLEXIBLE).build();
    }

    private void fail(int request, State failure, Throwable error) {
        if (request != operation) return;
        int code = error instanceof RuStoreInstallException installError ? installError.getCode() : 0;
        if (error instanceof TaskCancellationException || code == InstallErrorCode.ERROR_ABORTED
            || code == InstallErrorCode.ERROR_DOWNLOAD_INTERRUPTED) {
            finish(failure == State.INSTALL_FAILED ? State.INSTALL : State.CHECK);
            return;
        }
        Log.w(TAG, "RuStore update request failed", error);
        if (error instanceof RuStoreNotInstalledException || error instanceof RuStoreOutdatedException
            || error instanceof RuStoreUserUnauthorizedException || error instanceof RuStoreFeatureAvailabilityException
            || error instanceof RuStoreServiceUnavailableException
            || error instanceof RuStoreApplicationBannedException || error instanceof RuStoreUserBannedException
            || error instanceof SecurityException || code == InstallErrorCode.ERROR_EXTERNAL_SOURCE_DENIED
            || code == InstallErrorCode.ERROR_APP_NOT_OWNED) {
            finish(State.STORE);
        } else {
            finish(code == InstallErrorCode.ERROR_APK_NOT_FOUND ? State.UPDATE_FAILED : failure);
        }
    }

    private void finish(State next) {
        ++operation;
        if (downloadListener != null) {
            InstallStateUpdateListener listener = downloadListener;
            downloadListener = null;
            try {
                manager.unregisterListener(listener);
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not remove RuStore update listener", error);
            }
        }
        statusBeforeConfirmation = null;
        available = null;
        if (next != State.INSTALL && next != State.INSTALL_FAILED) version = "";
        show(next);
    }

    private void show(State next) {
        state = next;
        if (observer != null) observer.accept(next);
    }
}
