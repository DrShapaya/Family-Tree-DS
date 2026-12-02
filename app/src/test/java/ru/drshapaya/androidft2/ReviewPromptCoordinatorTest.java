package ru.drshapaya.androidft2;

import org.junit.Test;
import java.util.function.Consumer;
import static org.junit.Assert.*;

public final class ReviewPromptCoordinatorTest {
    private final FakeClock clock = new FakeClock();
    private final MemoryStore store = new MemoryStore();
    private final FakeBackend backend = new FakeBackend();
    private boolean safe = true;
    private ReviewPromptCoordinator coordinator = create();

    private ReviewPromptCoordinator create() {
        return new ReviewPromptCoordinator(clock, store, () -> safe, backend);
    }

    @Test public void restoredStartupAndCancelledOrFailedImportDoNotRequest() {
        coordinator.resume();
        for (int i = 0; i < 10; i++) coordinator.tick();
        coordinator.pause();
        coordinator = create();
        coordinator.resume();
        coordinator.tick();
        assertEquals(0, backend.requests);
    }

    @Test public void importWaitsForNormalScreenThenRequestsOnlyOnce() {
        coordinator.resume(); safe = false;
        coordinator.imported(); coordinator.tick();
        assertEquals(0, backend.requests);
        safe = true; coordinator.tick();
        assertEquals(1, backend.requests);
        backend.prepared();
        assertEquals(1, backend.launches);
        backend.success.run();
        assertTrue(store.value.flowCompleted);
        coordinator.imported(); coordinator.tick();
        coordinator = create(); coordinator.resume(); coordinator.tick();
        assertEquals(1, backend.requests);
    }

    @Test public void fifteenMinutesAccumulateAcrossSessionsWithoutBackground() {
        coordinator.resume(); clock.advance(7 * 60_000); coordinator.pause();
        clock.advance(10 * 60 * 60_000);
        coordinator = create(); coordinator.resume();
        clock.advance(8 * 60_000 - 1); coordinator.tick();
        assertEquals(0, backend.requests);
        clock.advance(1); coordinator.tick(); backend.prepared();
        assertEquals(1, backend.launches);
        assertEquals(15 * 60_000, store.value.foregroundMs);
    }

    @Test public void importAndTimerShareSingleInFlightRequest() {
        coordinator.resume(); clock.advance(15 * 60_000);
        coordinator.imported(); coordinator.tick(); coordinator.tick(); coordinator.imported();
        assertEquals(1, backend.requests);
        backend.prepared(); coordinator.tick();
        assertEquals(1, backend.launches);
    }

    @Test public void thresholdDuringOperationOrDialogWaits() {
        coordinator.resume(); safe = false;
        clock.advance(15 * 60_000); coordinator.tick();
        assertEquals(0, backend.requests);
        safe = true; coordinator.tick();
        safe = false; backend.prepared();
        assertEquals(0, backend.launches);
        safe = true; coordinator.tick();
        assertEquals(1, backend.launches);
    }

    @Test public void requestReturningInBackgroundCannotLaunch() {
        coordinator.resume(); coordinator.imported(); coordinator.tick();
        coordinator.pause(); backend.prepared();
        assertEquals(0, backend.launches);
        clock.advance(60_000); coordinator.resume(); coordinator.tick();
        assertEquals(1, backend.launches);
    }

    @Test public void expiredReviewInfoIsRefreshedAfterLongOperation() {
        coordinator.resume(); coordinator.imported(); coordinator.tick();
        safe = false; backend.prepared();
        clock.advance(ReviewPromptCoordinator.INFO_TTL_MS + 1);
        coordinator.tick(); assertEquals(1, backend.requests);
        safe = true; coordinator.tick(); assertEquals(2, backend.requests);
        backend.prepared(); assertEquals(1, backend.launches);
    }

    @Test public void requestFailureIsSilentAndRetryRequiresNewProcessAndDay() {
        coordinator.resume(); coordinator.imported(); coordinator.tick(); backend.failure.run();
        for (int i = 0; i < 20; i++) { coordinator.imported(); coordinator.tick(); }
        assertFalse(store.value.flowCompleted); assertEquals(1, backend.requests);
        coordinator.pause(); coordinator = create(); coordinator.resume(); coordinator.tick();
        assertEquals(1, backend.requests);
        clock.advance(ReviewPromptCoordinator.RETRY_DELAY_MS); coordinator.tick();
        assertEquals(2, backend.requests);
    }

    @Test public void launchFailureAndSynchronousExceptionsDoNotMarkSuccess() {
        coordinator.resume(); coordinator.imported(); coordinator.tick(); backend.prepared();
        backend.failure.run(); coordinator.tick();
        assertFalse(store.value.flowCompleted); assertEquals(1, backend.launches);
        ReviewPromptCoordinator throwing = new ReviewPromptCoordinator(clock, new MemoryStore(),
            () -> true, (ready, failed) -> { throw new IllegalStateException("unavailable"); });
        throwing.resume(); throwing.imported(); throwing.tick(); throwing.tick();
        assertFalse(throwing.state.flowCompleted);
    }

    @Test public void duplicateResumeAndPauseDoNotDoubleCount() {
        coordinator.resume(); clock.advance(1000); coordinator.resume();
        clock.advance(1000); coordinator.pause(); coordinator.pause();
        clock.advance(1000); coordinator.tick();
        assertEquals(2000, store.value.foregroundMs);
    }

    private static final class FakeClock implements ReviewPromptCoordinator.Clock {
        long time;
        void advance(long ms) { time += ms; }
        @Override public long elapsed() { return time; }
        @Override public long wallTime() { return 1_800_000_000_000L + time; }
    }
    private static final class MemoryStore implements ReviewPromptCoordinator.Store {
        ReviewPromptCoordinator.State value = new ReviewPromptCoordinator.State();
        @Override public ReviewPromptCoordinator.State load() {
            ReviewPromptCoordinator.State copy = new ReviewPromptCoordinator.State();
            copy.foregroundMs = value.foregroundMs; copy.imported = value.imported;
            copy.flowCompleted = value.flowCompleted; copy.retryAfter = value.retryAfter;
            return copy;
        }
        @Override public void save(ReviewPromptCoordinator.State state) { value = state; }
    }
    private static final class FakeBackend implements ReviewPromptCoordinator.Backend {
        int requests, launches;
        Consumer<ReviewPromptCoordinator.Flow> ready;
        Runnable success, failure;
        @Override public void prepare(Consumer<ReviewPromptCoordinator.Flow> ready, Runnable failure) {
            requests++; this.ready = ready; this.failure = failure;
        }
        void prepared() {
            ready.accept((success, failure) -> {
                launches++; this.success = success; this.failure = failure;
            });
        }
    }
}
