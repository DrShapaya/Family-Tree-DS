package ru.drshapaya.androidft2;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.test.InstrumentationTestCase;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Transport contract: changing the advertised type must not change the file or its name. */
public final class TreeShareTransportTest extends InstrumentationTestCase {
    public void testNativeAndCompatibleUrisExposeIdenticalFtree() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        ContentResolver resolver = context.getContentResolver();
        File dir = new File(context.getCacheDir(), "shared");
        assertTrue(dir.isDirectory() || dir.mkdirs());
        String name = "qa-" + UUID.randomUUID() + ".ftree";
        File file = new File(dir, name);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("tree.json"));
            zip.write("{\"people\":{}}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        byte[] expected = bytes.toByteArray();
        try {
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(expected); }
            Uri original = TreeShareProvider.uriFor(name);
            Uri compatible = TreeShareProvider.zipUriFor(name);
            assertFalse(original.equals(compatible));
            assertEquals(TreePackageIO.MIME_TYPE, resolver.getType(original));
            assertEquals("application/zip", resolver.getType(compatible));
            for (Uri uri : new Uri[]{original, compatible}) {
                assertEquals(name, uri.getLastPathSegment());
                try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME,
                        OpenableColumns.SIZE}, null, null, null)) {
                    assertNotNull(c); assertTrue(c.moveToFirst());
                    assertEquals(name, c.getString(0)); assertEquals((long) expected.length, c.getLong(1));
                }
                try (InputStream in = resolver.openInputStream(uri)) {
                    assertNotNull(in);
                    ByteArrayOutputStream actual = new ByteArrayOutputStream();
                    byte[] buf = new byte[128];
                    for (int n; (n = in.read(buf)) != -1;) actual.write(buf, 0, n);
                    assertTrue(Arrays.equals(expected, actual.toByteArray()));
                }
            }
        } finally { if (file.exists()) assertTrue(file.delete()); }
    }
}
