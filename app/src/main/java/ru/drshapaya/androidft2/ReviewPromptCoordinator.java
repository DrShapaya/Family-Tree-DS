package ru.drshapaya.androidft2;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Main-thread policy shared by both triggers. Success means flow completion, never a rating. */
final class ReviewPromptCoordinator {
    static final long FOREGROUND_TARGET_MS = 15 * 60 * 1000L;
    static final long RETRY_DELAY_MS = 24 * 60 * 60 * 1000L;
    static final long INFO_TTL_MS = 4 * 60 * 1000L;

    interface Clock {
        long elapsed();
        long wallTime();
    }
    interface Store {
        State load();
        void save(State state);
    }
    interface Flow { void launch(Runnable success, Runnable failure); }
    interface Backend { void prepare(Consumer<Flow> success, Runnable failure); }
    static final class State {
        long foregroundMs;
        boolean imported;
        boolean flowCompleted;
        long retryAfter;
    }

    private final Clock clock;
    private final Store store;
    private final BooleanSupplier safeToLaunch;
    private final Backend backend;
    final State state;
    private long foregroundSince = -1;
    private boolean attemptedThisProcess;
    private boolean preparing;
    private boolean launching;
    private Flow prepared;
    private long preparedAt;

    ReviewPromptCoordinator(Clock clock, Store store, BooleanSupplier safeToLaunch, Backend backend) {
        this.clock = clock;
        this.store = store;
        this.safeToLaunch = safeToLaunch;
        this.backend = backend;
        state = store.load();
    }

    void resume() {
        if (foregroundSince < 0) foregroundSince = clock.elapsed();
    }

    void pause() {
        checkpoint();
        foregroundSince = -1;
    }

    void imported() {
        state.imported = true;
        store.save(state);
    }

    void checkpoint() {
        if (state.flowCompleted) return;
        if (foregroundSince >= 0) {
            long now = clock.elapsed();
            state.foregroundMs = Math.min(FOREGROUND_TARGET_MS,
                state.foregroundMs + Math.max(0, now - foregroundSince));
            foregroundSince = now;
            store.save(state);
        }
    }

    void tick() {
        checkpoint();
        if (foregroundSince < 0 || state.flowCompleted || launching || !safeToLaunch.getAsBoolean()) return;
        if (prepared != null) {
            if (clock.elapsed() - preparedAt >= INFO_TTL_MS) {
                prepared = null;
                prepare(); // Refresh expired data only when back on the normal screen.
                return;
            }
            Flow flow = prepared;
            prepared = null;
            launching = true;
            try {
                flow.launch(() -> finish(true), () -> finish(false));
            } catch (RuntimeException error) { finish(false); }
            return;
        }
        if (preparing || attemptedThisProcess || clock.wallTime() < state.retryAfter
            || (!state.imported && state.foregroundMs < FOREGROUND_TARGET_MS)) return;
        attemptedThisProcess = true;
        state.retryAfter = clock.wallTime() + RETRY_DELAY_MS;
        store.save(state); // Reserve before async work, including process death/recreation.
        prepare();
    }

    private void prepare() {
        preparing = true;
        try {
            backend.prepare(flow -> {
                preparing = false;
                prepared = flow;
                preparedAt = clock.elapsed();
                tick(); // Recheck lifecycle, dialogs and operations after the async request.
            }, () -> { preparing = false; prepared = null; });
        } catch (RuntimeException error) { preparing = false; }
    }

    private void finish(boolean success) {
        launching = false;
        if (success) {
            state.flowCompleted = true;
            store.save(state);
        }
    }
}
