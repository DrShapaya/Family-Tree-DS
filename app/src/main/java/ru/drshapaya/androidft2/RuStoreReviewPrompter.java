package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import ru.rustore.sdk.review.RuStoreReviewManager;
import ru.rustore.sdk.review.RuStoreReviewManagerFactory;

/** Process-wide owner: activity recreation cannot create concurrent SDK requests. */
final class RuStoreReviewPrompter {
    static final String PREFERENCES = "androidft-review";
    private static RuStoreReviewPrompter instance;
    private static final java.util.concurrent.atomic.AtomicInteger operations =
        new java.util.concurrent.atomic.AtomicInteger();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ReviewPromptCoordinator coordinator;
    private MainActivity activity;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (activity == null) return;
            coordinator.tick();
            if (coordinator.state.flowCompleted) return;
            handler.postDelayed(this, coordinator.state.imported
                || coordinator.state.foregroundMs >= ReviewPromptCoordinator.FOREGROUND_TARGET_MS
                ? 1000L : Math.min(30_000L,
                    ReviewPromptCoordinator.FOREGROUND_TARGET_MS - coordinator.state.foregroundMs));
        }
    };

    static RuStoreReviewPrompter get(Context context) {
        if (instance == null) instance = new RuStoreReviewPrompter(context.getApplicationContext());
        return instance;
    }

    private RuStoreReviewPrompter(Context context) {
        this(context, sdkBackend(context));
    }

    RuStoreReviewPrompter(Context context, ReviewPromptCoordinator.Backend backend) {
        SharedPreferences prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        coordinator = new ReviewPromptCoordinator(new ReviewPromptCoordinator.Clock() {
            @Override public long elapsed() { return SystemClock.elapsedRealtime(); }
            @Override public long wallTime() { return System.currentTimeMillis(); }
        }, new ReviewPromptCoordinator.Store() {
            @Override public ReviewPromptCoordinator.State load() {
                ReviewPromptCoordinator.State state = new ReviewPromptCoordinator.State();
                state.foregroundMs = prefs.getLong("foreground_ms", 0);
                state.imported = prefs.getBoolean("imported", false);
                state.flowCompleted = prefs.getBoolean("flow_completed", false);
                state.retryAfter = prefs.getLong("retry_after", 0);
                return state;
            }
            @android.annotation.SuppressLint("ApplySharedPref")
            @Override public void save(ReviewPromptCoordinator.State state) {
                if (prefs.getLong("foreground_ms", -1) == state.foregroundMs
                    && prefs.getBoolean("imported", false) == state.imported
                    && prefs.getBoolean("flow_completed", false) == state.flowCompleted
                    && prefs.getLong("retry_after", 0) == state.retryAfter) return;
                SharedPreferences.Editor editor = prefs.edit()
                    .putLong("foreground_ms", state.foregroundMs)
                    .putBoolean("imported", state.imported)
                    .putBoolean("flow_completed", state.flowCompleted)
                    .putLong("retry_after", state.retryAfter);
                // A rare successful flow must survive immediate process termination.
                if (state.flowCompleted) editor.commit(); else editor.apply();
            }
        }, () -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            && operations.get() == 0
            && activity != null && activity.canPromptReview(), backend);
    }

    private static ReviewPromptCoordinator.Backend sdkBackend(Context context) {
        Handler main = new Handler(Looper.getMainLooper());
        return (success, failure) -> {
            // Lazy construction: Android 7 never initializes the SDK.
            RuStoreReviewManager manager = RuStoreReviewManagerFactory.INSTANCE.create(context);
            manager.requestReviewFlow()
                .addOnSuccessListener(info -> main.post(() -> success.accept((done, failed) ->
                    manager.launchReviewFlow(info)
                        .addOnSuccessListener(unit -> main.post(done))
                        .addOnFailureListener(error -> main.post(failed)))))
                .addOnFailureListener(error -> main.post(failure));
        };
    }

    void resume(MainActivity current) {
        activity = current;
        coordinator.resume();
        handler.removeCallbacks(poll);
        handler.post(poll);
    }

    void pause(MainActivity current) {
        if (activity != current) return;
        coordinator.pause();
        activity = null;
        handler.removeCallbacks(poll);
    }

    void imported() {
        coordinator.imported();
        if (activity != null) {
            handler.removeCallbacks(poll);
            handler.postDelayed(poll, 1600L);
        }
    }

    static Runnable operation(Runnable work) {
        return new Operation(work);
    }

    static void cancelOperation(Runnable work) {
        if (work instanceof Operation) ((Operation) work).finish();
    }

    private static final class Operation implements Runnable {
        private final Runnable work;
        private final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();

        Operation(Runnable work) {
            this.work = work;
            operations.incrementAndGet();
        }

        @Override public void run() {
            if (finished.get()) return;
            try { work.run(); }
            finally { finish(); }
        }

        void finish() {
            if (finished.compareAndSet(false, true)) {
                // Apply queued UI results before allowing a review.
                new Handler(Looper.getMainLooper()).post(() -> operations.decrementAndGet());
            }
        }
    }
}
