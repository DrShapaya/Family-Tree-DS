package ru.drshapaya.androidft2;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Serializes and writes immutable tree copies outside the UI thread.
 */
final class TreeSaveCoordinator {
    interface Listener {
        void onSaveError();
        default void onSaved(TreeState snapshot) {}
        default void onStatusChanged() {}
    }

    private static final long DEBOUNCE_MILLIS = 500L;

    private final TreeStore store;
    private final Supplier<TreeState> stateProvider;
    private final Runnable beforeSnapshot;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "tree-current-writer");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });

    private long requestedRevision = 0L;
    private long dispatchedRevision = 0L;
    private volatile long savedRevision = 0L;
    private volatile long failedRevision = -1L;
    private final AtomicReference<PendingSave> pending = new AtomicReference<>();
    private final AtomicBoolean writing = new AtomicBoolean();
    private Runnable scheduled;
    private boolean closed = false;
    private boolean replacing;

    TreeSaveCoordinator(
        TreeStore store,
        Supplier<TreeState> stateProvider,
        Runnable beforeSnapshot,
        Listener listener
    ) {
        this.store = store;
        this.stateProvider = stateProvider;
        this.beforeSnapshot = beforeSnapshot;
        this.listener = listener;
    }

    void requestDebounced() {
        request(DEBOUNCE_MILLIS);
    }

    void requestImmediate() {
        request(0L);
    }

    private void request(long delayMillis) {
        if (closed || replacing || store.recoveryRequired()) return;
        requestedRevision++;
        if (scheduled != null) main.removeCallbacks(scheduled);
        long revision = requestedRevision;
        scheduled = () -> dispatch(revision);
        main.postDelayed(scheduled, Math.max(0L, delayMillis));
        if (listener != null) listener.onStatusChanged();
    }

    void flush() {
        if (closed || replacing || requestedRevision <= savedRevision) return;
        if (scheduled != null) main.removeCallbacks(scheduled);
        dispatch(requestedRevision);
    }

    void close() {
        if (closed) return;
        flush();
        closed = true;
        writer.execute(writer::shutdown);
    }

    private void dispatch(long revision) {
        if (closed || revision < requestedRevision || revision <= savedRevision
                || (revision <= dispatchedRevision && writing.get() && revision > failedRevision)) return;
        scheduled = null;
        beforeSnapshot.run();
        TreeState source = stateProvider.get();
        if (source == null) return;
        TreeState snapshot = TreeStateCopier.copy(source);
        dispatchedRevision = revision;
        pending.set(new PendingSave(revision, snapshot));
        startWriter();
    }

    private void startWriter() {
        if (!writing.compareAndSet(false, true)) return;
        writer.execute(() -> {
            try {
                PendingSave next;
                while ((next = pending.getAndSet(null)) != null) {
                    if (store.save(next.snapshot)) {
                        savedRevision = next.revision;
                        if (listener != null) listener.onSaved(next.snapshot);
                    } else {
                        failedRevision = next.revision;
                        if (listener != null) main.post(listener::onSaveError);
                    }
                    if (listener != null) main.post(listener::onStatusChanged);
                }
            } finally {
                writing.set(false);
                if (pending.get() != null) startWriter();
            }
        });
    }

    private static final class PendingSave {
        final long revision;
        final TreeState snapshot;
        PendingSave(long revision, TreeState snapshot) { this.revision = revision; this.snapshot = snapshot; }
    }

    void saveThen(java.util.function.Consumer<Boolean> completion) {
        if (closed || replacing || store.recoveryRequired()) { completion.accept(false); return; }
        requestImmediate(); flush();
        long revision=requestedRevision;
        writer.execute(new Runnable() {
            @Override public void run() {
                if (writing.get() || pending.get()!=null) { writer.execute(this); return; }
                main.post(() -> { if (!closed) completion.accept(savedRevision == revision && requestedRevision == revision); });
            }
        });
    }

    String statusText() {
        if (store.recoveryRequired()) return "Требуется восстановление";
        if (failedRevision == requestedRevision && savedRevision < requestedRevision)
            return "Не удалось сохранить. Повторить";
        return replacing || requestedRevision > savedRevision
            ? "Сохраняем на устройстве…" : "Сохранено на устройстве";
    }

    boolean saveFailed() { return failedRevision == requestedRevision && savedRevision < requestedRevision; }
    long revision() { return requestedRevision; }

    void replaceThen(TreeState previous, TreeState replacement, boolean newDocument,
                     java.util.function.Consumer<Boolean> completion) {
        replaceThen(previous, replacement, newDocument, true, completion);
    }

    void acceptRemoteThen(TreeState previous, TreeState replacement, java.util.function.Consumer<Boolean> completion) {
        replaceThen(previous, replacement, false, false, completion);
    }

    private void replaceThen(TreeState previous, TreeState replacement, boolean newDocument,
                             boolean localReplacement, java.util.function.Consumer<Boolean> completion) {
        if (closed || replacing || store.recoveryRequired()) { completion.accept(false); return; }
        if (!TreeStore.beginReplacement()) { completion.accept(false); return; }
        flush();
        replacing = true;
        long revision = ++requestedRevision;
        if (listener != null) listener.onStatusChanged();
        TreeState oldSnapshot = TreeStateCopier.copy(previous);
        TreeState newSnapshot = TreeStateCopier.copy(replacement);
        writer.execute(() -> {
            boolean result = false;
            try {
                pending.getAndSet(null);
                boolean previousSaved = savedRevision >= revision - 1;
                if (!previousSaved) {
                    previousSaved = store.save(oldSnapshot);
                    if (previousSaved) savedRevision = revision - 1;
                    else failedRevision = revision - 1;
                }
                result = previousSaved && (!localReplacement || store.protectVersion(oldSnapshot))
                    && store.saveReplacement(newSnapshot, newDocument);
                if (result) {
                    savedRevision = revision;
                    if (listener != null && localReplacement) listener.onSaved(newSnapshot);
                }
            } finally {
                TreeStore.endReplacement();
            }
            boolean saved = result;
            main.post(() -> {
                replacing = false;
                // A failed replacement leaves the previous document active.
                if (!saved) requestedRevision = Math.max(savedRevision, revision - 1);
                if (!closed) completion.accept(saved);
                if (listener != null) listener.onStatusChanged();
            });
        });
    }
}
