package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.ContextWrapper;
import android.test.InstrumentationTestCase;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public final class TreeStorageRecoveryTest extends InstrumentationTestCase {
    public void testCorruptCurrentAndVersionRemainUntouchedUntilRecovery() throws Exception {
        File directory = profile();
        File current = new File(directory, "androidft2-current.ftree");
        File versions = new File(directory, "androidft2-versions");
        assertTrue(versions.mkdir());
        File previous = new File(versions, "version-1.ftree");
        write(current, "bad-current");
        write(previous, "bad-version");

        TreeStore store = store(directory);
        assertTrue(store.load().people.isEmpty());
        assertTrue(store.recoveryRequired());
        assertFalse(store.save(new TreeState()));
        assertEquals("bad-current", read(current));
        assertEquals("bad-version", read(previous));

        TreeState recovered = new TreeState();
        recovered.addPerson("Synthetic recovery", 0, 0);
        assertTrue(store.recoverWith(recovered));
        assertFalse(store.recoveryRequired());
        assertEquals(1, store(directory).load().people.size());
        assertEquals("bad-version", read(previous));
        File[] originals = versions.listFiles((dir, name) -> name.startsWith("recovery-original-"));
        assertNotNull(originals);
        assertTrue(originals.length > 0);
    }

    public void testDocumentIdentityAndProtectedVersionSurviveReplacement() throws Exception {
        File directory = profile();
        TreeStore store = store(directory);
        TreeState initial = new TreeState();
        initial.addPerson("Synthetic first tree", 0, 0);
        assertTrue(store.save(initial));
        String oldId = store.documentId();
        TreeStore reopened = store(directory);
        TreeState loaded = reopened.load();
        assertEquals(oldId, reopened.documentId());
        assertFalse(reopened.exportText(loaded).contains("localDocument"));
        assertTrue(reopened.protectVersion(loaded));

        TreeState replacement = new TreeState();
        replacement.addPerson("Synthetic replacement", 0, 0);
        assertTrue(reopened.saveReplacement(replacement, true));
        assertFalse(oldId.equals(reopened.documentId()));
        for (int i = 0; i < 20; i++) assertTrue(reopened.save(replacement));
        File[] protectedFiles = new File(directory, "androidft2-versions")
            .listFiles((dir, name) -> name.startsWith("version-protected-") && name.endsWith(".ftree"));
        assertNotNull(protectedFiles);
        assertEquals(1, protectedFiles.length);
        assertTrue(read(protectedFiles[0]).contains("Synthetic first tree"));
    }

    public void testFailedWriteKeepsTheLastCommittedRevision() throws Exception {
        File directory = profile();
        TreeStore store = store(directory);
        TreeState tree = new TreeState();
        Person person = tree.addPerson("Before failed write", 0, 0);
        assertTrue(store.save(tree));
        File current = new File(directory, "androidft2-current.ftree");
        String committed = read(current);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            File obstruction = new File(directory, current.getName() + ".new");
            assertTrue(obstruction.mkdir());
            person.name = "Uncommitted change";
            assertFalse(store.save(tree));
            assertEquals(committed, read(current));
            assertTrue(obstruction.delete());
        }
        File blockedProfile = profile();
        write(new File(blockedProfile, "androidft2-versions"), "not a directory");
        File blockedCurrent = new File(blockedProfile, current.getName());
        write(blockedCurrent, committed);
        assertFalse(store(blockedProfile).protectVersion(tree));
        assertEquals(committed, read(blockedCurrent));
    }

    public void testCancelledImportStageNeverPublishesMedia() throws Exception {
        TreeStore destination = store(profile());
        String id;
        try (TreeStore.ImportStage stage = new TreeStore.ImportStage(destination)) {
            id = stage.store.mediaStore().importAttachment(
                new ByteArrayInputStream(new byte[] {1, 2, 3}), "sample.txt", "text/plain").id;
            assertTrue(stage.store.mediaStore().exists(id));
            assertFalse(destination.mediaStore().exists(id));
        }
        assertFalse(destination.mediaStore().exists(id));
    }

    public void testOnlineJournalsAreIsolatedByDocumentAndRepository() throws Exception {
        File directory = profile();
        Context context = new ContextWrapper(getInstrumentation().getTargetContext()) {
            private final String prefix = "synthetic-" + UUID.randomUUID() + "-";
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return directory; }
            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(prefix + name, mode);
            }
        };
        java.util.concurrent.atomic.AtomicReference<String> document = new java.util.concurrent.atomic.AtomicReference<>("a");
        OnlineTreeConfig config = new OnlineTreeConfig(context, document::get);
        config.setIdentity("tester", "account-a");
        config.setTree("owner-a", "family", "tree-a", "", "", false, "sha-a");
        config.writeBase("{\"tree\":\"a\"}");
        config.writePending("{\"pending\":\"a\"}");
        config.clearTree();
        config.setTree("owner-b", "family", "tree-b", "", "", false, "sha-b");
        assertEquals("", config.readPending());
        config.writePending("{\"pending\":\"b\"}");
        document.set("b");
        assertEquals("", config.readPending());
        assertFalse(config.documentMatches());
        config.clearTree();
        document.set("a");
        config.setTree("owner-a", "family", "tree-a", "", "", false, "sha-a");
        assertEquals("{\"pending\":\"a\"}", config.readPending());
    }

    private File profile() {
        File directory = new File(getInstrumentation().getTargetContext().getCacheDir(), "synthetic-storage-" + UUID.randomUUID());
        assertTrue(directory.mkdirs());
        return directory;
    }

    private TreeStore store(File directory) {
        return new TreeStore(new ContextWrapper(getInstrumentation().getTargetContext()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return directory; }
        });
    }

    private static void write(File file, String text) throws Exception {
        try (FileOutputStream stream = new FileOutputStream(file)) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String read(File file) throws Exception {
        try (java.io.FileInputStream stream = new java.io.FileInputStream(file)) {
            return TreeStore.readAll(stream);
        }
    }
}
