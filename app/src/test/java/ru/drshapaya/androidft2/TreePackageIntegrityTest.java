package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.ContextWrapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public final class TreePackageIntegrityTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void verifiesAndRestoresAttachmentOnSeparateProfile() throws Exception {
        TreeStore source = store(folder.newFolder("source"));
        TreeStore target = store(folder.newFolder("target"));
        byte[] content = "synthetic attachment".getBytes(StandardCharsets.UTF_8);
        TreeMediaStore.StoredMedia media = source.mediaStore().importAttachment(
            new ByteArrayInputStream(content), "test.txt", "text/plain");
        TreeState state = new TreeState();
        attach(state.addPerson("Test person", 0, 0), media.id);
        attach(state.addPerson("Second person", 0, 0), media.id);
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        TreePackageIO.write(state, source, archive, "copy");
        TreeState imported = TreePackageIO.read(new ByteArrayInputStream(archive.toByteArray()), target);
        assertEquals(2, imported.people.size());
        assertEquals(1, TreePackageIO.referencedMedia(imported).size());
        assertTrue(target.mediaStore().exists(media.id));
        assertArrayEquals(content, java.nio.file.Files.readAllBytes(target.mediaStore().file(media.id).toPath()));
    }

    @Test
    public void missingAttachmentDoesNotWriteAnIncompleteArchive() throws Exception {
        TreeStore store = store(folder.newFolder("missing"));
        TreeState state = new TreeState();
        attach(state.addPerson("Test person", 0, 0), "attachment_missing.txt");
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try {
            TreePackageIO.write(state, store, archive, "copy");
            fail("Missing media must prevent full export");
        } catch (IOException expected) {
            assertEquals(0, archive.size());
        }
    }

    @Test
    public void tooManyEntriesFailBeforeDelivery() throws Exception {
        TreeStore store = store(folder.newFolder("limit"));
        TreeState state = new TreeState();
        Person person = state.addPerson("Test person", 0, 0);
        for (int i = 0; i < 639; i++) attach(person, "attachment_" + i + ".txt");
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try {
            TreePackageIO.write(state, store, archive, "copy");
            fail("The writer must respect the reader's entry limit");
        } catch (IOException expected) {
            assertEquals(0, archive.size());
            assertTrue(expected.getMessage().contains(".ftree"));
        }
    }

    @Test(expected = TreeStore.UnsupportedVersion.class)
    public void rejectsFutureDataFormat() throws Exception {
        store(folder.newFolder("future")).parse("{\"version\":3,\"people\":{}}");
    }

    private static void attach(Person person, String mediaId) {
        Memory memory = new Memory();
        memory.id = "m_" + person.memories.size();
        MemoryAttachment attachment = new MemoryAttachment();
        attachment.id = "a_" + person.memories.size();
        attachment.mediaId = mediaId;
        attachment.filename = "test.txt";
        memory.attachments.add(attachment);
        person.memories.add(memory);
    }

    private static TreeStore store(File directory) {
        return new TreeStore(new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return directory; }
        });
    }
}
