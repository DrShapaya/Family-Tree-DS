package ru.drshapaya.androidft2;

import android.webkit.MimeTypeMap;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Streaming reader/writer for the portable AndroidFT .ftree container.
 *
 * <p>The package is a regular ZIP file containing manifest.json, tree.json and
 * content-addressed media files. The tree remains small because binary data is
 * never embedded into JSON.</p>
 */
final class TreePackageIO {
    static final String MIME_TYPE = "application/vnd.drshapaya.familytree+zip";
    private static final String MANIFEST_ENTRY = "manifest.json";
    private static final String TREE_ENTRY = "tree.json";
    private static final String PHOTO_PREFIX = "media/photos/";
    private static final String ATTACHMENT_PREFIX = "media/attachments/";
    private static final long MAX_TREE_BYTES = 25L * 1024L * 1024L;
    static final long MAX_PACKAGE_BYTES = 1024L * 1024L * 1024L;
    private static final long MAX_PACKAGE_MEDIA_BYTES = 1024L * 1024L * 1024L;
    private static final int MAX_ENTRIES = 640;
    private static final int COPY_BUFFER_SIZE = 64 * 1024;

    private TreePackageIO() {
    }

    static void write(
        TreeState state,
        TreeStore store,
        OutputStream destination,
        String mode
    ) throws Exception {
        File archive = createVerified(state, store, mode);
        try (InputStream input = new FileInputStream(archive)) {
            copy(input, destination);
        } finally {
            archive.delete();
        }
    }

    static File createVerified(TreeState state, TreeStore store, String mode) throws Exception {
        File archive = store.mediaStore().createStagingFile("tree-export", ".ftree");
        try {
            Map<String, String> checksums = new LinkedHashMap<>();
            try (OutputStream output = new FileOutputStream(archive)) {
                writeArchive(state, store, output, mode, checksums);
            }
            if (archive.length() > MAX_PACKAGE_BYTES) throw new IOException("Размер .ftree превышает 1 ГБ");
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive)) {
                if (zip.size() != checksums.size()) throw new IOException("Не удалось проверить состав .ftree");
                for (Map.Entry<String, String> expected : checksums.entrySet()) {
                    ZipEntry entry = zip.getEntry(expected.getKey());
                    if (entry == null) throw new IOException("В архиве отсутствует файл");
                    try (InputStream input = zip.getInputStream(entry)) {
                        if (!expected.getValue().equals(digest(input, null).hash))
                            throw new IOException("Не удалось проверить содержимое .ftree");
                    }
                }
            }
            return archive;
        } catch (Exception error) {
            archive.delete();
            throw error;
        }
    }

    private static void writeArchive(TreeState state, TreeStore store, OutputStream destination,
                                     String mode, Map<String, String> checksums) throws Exception {
        if (state == null) throw new IOException("Дерево не загружено");
        Set<String> mediaIds = referencedMedia(state);
        if (mediaIds.size() + 2 > MAX_ENTRIES) throw new IOException("Слишком много файлов внутри .ftree");
        String treeJson = store.exportText(state);
        if (treeJson.getBytes(StandardCharsets.UTF_8).length > MAX_TREE_BYTES)
            throw new IOException("Размер дерева превышает 25 МБ");
        long mediaBytes = 0;
        for (String id : mediaIds) {
            if (!store.mediaStore().exists(id)) throw new IOException("Полная копия недоступна: отсутствует медиафайл");
            long size = store.mediaStore().size(id);
            long limit = id.startsWith("photo_") ? TreeMediaStore.MAX_PHOTO_BYTES
                : mimeFor(id).startsWith("video/") ? TreeMediaStore.MAX_VIDEO_BYTES : TreeMediaStore.MAX_ATTACHMENT_BYTES;
            if (size > limit || (mediaBytes += size) > MAX_PACKAGE_MEDIA_BYTES)
                throw new IOException("Размер медиа превышает предел .ftree");
        }
        JSONObject manifest = new JSONObject()
            .put("format", "ru.drshapaya.familytree")
            .put("containerVersion", 2)
            .put("appVersion", MainActivity.VERSION_NAME)
            .put("mode", mode == null || mode.isEmpty() ? "copy" : mode)
            .put("createdAt", System.currentTimeMillis())
            .put("tree", TREE_ENTRY)
            .put("mediaCount", mediaIds.size());

        try (ZipOutputStream zip = new ZipOutputStream(destination)) {
            zip.setLevel(1);
            writeCheckedText(zip, MANIFEST_ENTRY, manifest.toString(), checksums);
            writeCheckedText(zip, TREE_ENTRY, treeJson, checksums);
            for (String mediaId : mediaIds) {
                String prefix = mediaId.startsWith("photo_") ? PHOTO_PREFIX : ATTACHMENT_PREFIX;
                zip.putNextEntry(new ZipEntry(prefix + mediaId));
                try (InputStream input = store.mediaStore().open(mediaId)) {
                    DigestResult actual = digest(input, zip);
                    if (actual.size != store.mediaStore().size(mediaId)) throw new IOException("Медиа изменилось при экспорте");
                    String expected = mediaId.substring(mediaId.indexOf('_') + 1).split("\\.", 2)[0];
                    if (expected.matches("[0-9a-f]{64}") && !expected.equals(actual.hash))
                        throw new IOException("Повреждён медиафайл");
                    checksums.put(prefix + mediaId, actual.hash);
                }
                zip.closeEntry();
            }
            zip.finish();
        }
    }

    private static void writeCheckedText(ZipOutputStream zip, String name, String value, Map<String, String> checksums) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        checksums.put(name, digest(new java.io.ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)), zip).hash);
        zip.closeEntry();
    }

    private static final class DigestResult {
        final String hash;
        final long size;
        DigestResult(String hash, long size) { this.hash = hash; this.size = size; }
    }

    private static DigestResult digest(InputStream input, OutputStream output) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        long total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Операция отменена");
            digest.update(buffer, 0, read);
            if (output != null) output.write(buffer, 0, read);
            total += read;
        }
        StringBuilder hash = new StringBuilder(64);
        for (byte value : digest.digest()) hash.append(String.format(Locale.ROOT, "%02x", value & 255));
        return new DigestResult(hash.toString(), total);
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        int n;
        while ((n = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Операция отменена");
            output.write(buffer, 0, n);
        }
    }

    static TreeState read(InputStream source, TreeStore store) throws Exception {
        if (source == null) throw new IOException("Файл не открыт");
        File stagedPackage = store.mediaStore().createStagingFile("tree-import", ".ftree");
        try {
            stagePackage(source, stagedPackage, store.mediaStore());
            try (InputStream stagedInput = new FileInputStream(stagedPackage)) {
                return readZip(stagedInput, store);
            }
        } finally {
            stagedPackage.delete();
        }
    }

    private static TreeState readZip(InputStream source, TreeStore store) throws Exception {
        String treeJson = null;
        boolean manifestSeen = false;
        int entryCount = 0;
        long mediaBytes = 0L;
        Map<String, String> importedIds = new LinkedHashMap<>();
        Set<String> entries = new LinkedHashSet<>();

        try (ZipInputStream zip = new ZipInputStream(source)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ENTRIES) throw new IOException("Слишком много файлов внутри .ftree");
                if (entry.isDirectory()) {
                    zip.closeEntry();
                    continue;
                }
                String name = safeEntryName(entry.getName());
                if (!entries.add(name)) throw new IOException("Повторяющийся файл в .ftree");
                if (MANIFEST_ENTRY.equals(name)) {
                    JSONObject manifest = new JSONObject(readUtf8(zip, 256L * 1024L));
                    if (!"ru.drshapaya.familytree".equals(manifest.optString("format"))) {
                        throw new IOException("Неизвестный формат .ftree");
                    }
                    int version = manifest.optInt("containerVersion", 0);
                    if (version < 1 || version > 2) {
                        throw new IOException("Версия .ftree не поддерживается");
                    }
                    manifestSeen = true;
                } else if (TREE_ENTRY.equals(name)) {
                    treeJson = readUtf8(zip, MAX_TREE_BYTES);
                } else if (name.startsWith(PHOTO_PREFIX) || name.startsWith(ATTACHMENT_PREFIX)) {
                    boolean photo = name.startsWith(PHOTO_PREFIX);
                    String originalId = name.substring(
                        photo ? PHOTO_PREFIX.length() : ATTACHMENT_PREFIX.length());
                    if (!isMediaId(originalId, photo)) {
                        throw new IOException("Недопустимое имя медиафайла");
                    }
                    String mime = mimeFor(originalId);
                    TreeMediaStore.StoredMedia stored = photo
                        ? store.mediaStore().importPhoto(zip, originalId, mime)
                        : store.mediaStore().importAttachment(zip, originalId, mime);
                    String originalHash = originalId.substring(originalId.indexOf('_') + 1).split("\\.", 2)[0];
                    if (originalHash.matches("[0-9a-f]{64}")
                        && !stored.id.startsWith((photo ? "photo_" : "attachment_") + originalHash))
                        throw new IOException("Повреждён медиафайл в .ftree");
                    mediaBytes += stored.size;
                    if (mediaBytes > MAX_PACKAGE_MEDIA_BYTES) {
                        throw new IOException("Суммарный размер медиа в .ftree превышает 1 ГБ");
                    }
                    importedIds.put(originalId, stored.id);
                } else {
                    drain(zip, 2L * 1024L * 1024L);
                }
                zip.closeEntry();
            }
        }
        if (!manifestSeen) throw new IOException("В .ftree отсутствует manifest.json");
        if (treeJson == null || treeJson.trim().isEmpty()) {
            throw new IOException("В .ftree отсутствует tree.json");
        }
        TreeState state = store.parse(treeJson);
        remapMedia(state, importedIds);
        return state;
    }

    static TreeState readStaged(File archive, TreeStore store) throws Exception {
        if (archive.length() > MAX_PACKAGE_BYTES) throw new IOException("Файл .ftree превышает 1 ГБ");
        try (InputStream input = new FileInputStream(archive)) { return readZip(input, store); }
    }

    private static void stagePackage(
        InputStream source,
        File destination,
        TreeMediaStore mediaStore
    ) throws Exception {
        long total = 0L;
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        try (FileOutputStream output = new FileOutputStream(destination)) {
            int read;
            while ((read = source.read(buffer)) != -1) {
                total += read;
                if (total > MAX_PACKAGE_BYTES) {
                    throw new IOException("Размер .ftree превышает 1 ГБ");
                }
                output.write(buffer, 0, read);
                if ((total & ((8L * 1024L * 1024L) - 1L)) < read) {
                    mediaStore.ensureFreeSpace(8L * 1024L * 1024L);
                }
            }
            output.getFD().sync();
        } catch (Exception error) {
            destination.delete();
            throw error;
        }
    }

    static boolean hasZipSignature(byte[] header, int count) {
        return count >= 4
            && header[0] == 'P'
            && header[1] == 'K'
            && ((header[2] == 3 && header[3] == 4)
                || (header[2] == 5 && header[3] == 6)
                || (header[2] == 7 && header[3] == 8));
    }

    static Set<String> referencedMedia(TreeState state) {
        Set<String> ids = new LinkedHashSet<>();
        for (Person person : state.people.values()) {
            if (person == null) continue;
            if (isMediaId(person.photoMediaId, true)) ids.add(person.photoMediaId);
            for (Memory memory : person.memories) {
                if (memory == null) continue;
                for (MemoryAttachment attachment : memory.attachments) {
                    if (attachment != null && isMediaId(attachment.mediaId, false)) {
                        ids.add(attachment.mediaId);
                    }
                }
            }
        }
        addAlbumMedia(ids, state.photoAlbumMedia);
        addAlbumMedia(ids, state.familyAlbumMedia);
        addAlbumMedia(ids, state.personAlbumMedia);
        for (List<PhotoAlbumFolder> folders : state.photoAlbumFolders.values()) {
            for (PhotoAlbumFolder folder : folders) {
                for (String mediaId : folder.photoMediaIds) {
                    if (isMediaId(mediaId, true)) ids.add(mediaId);
                }
            }
        }
        return ids;
    }

    static TreeState withoutMedia(TreeState source) {
        TreeState copy = TreeStateCopier.copy(source);
        for (Person person : copy.people.values()) {
            person.photo = "";
            person.photoMediaId = "";
            for (Memory memory : person.memories) {
                memory.attachments.clear();
                memory.data = "";
                memory.filename = "";
                memory.mimeType = "";
            }
        }
        copy.photoAlbumMedia.clear();
        copy.familyAlbumMedia.clear();
        copy.personAlbumMedia.clear();
        for (List<PhotoAlbumFolder> folders : copy.photoAlbumFolders.values()) {
            for (PhotoAlbumFolder folder : folders) folder.photoMediaIds.clear();
        }
        return copy;
    }

    static boolean sameContent(File archive, InputStream delivered) throws Exception {
        try (InputStream source = new FileInputStream(archive)) {
            DigestResult expected = digest(source, null);
            DigestResult actual = digest(delivered, null);
            return expected.size == actual.size && expected.hash.equals(actual.hash);
        }
    }

    private static void addAlbumMedia(Set<String> ids, Map<String, List<String>> albums) {
        for (List<String> mediaIds : albums.values()) {
            for (String mediaId : mediaIds) if (isMediaId(mediaId, true)) ids.add(mediaId);
        }
    }

    private static void remapMedia(TreeState state, Map<String, String> importedIds) {
        if (state == null || importedIds.isEmpty()) return;
        for (Person person : state.people.values()) {
            if (person == null) continue;
            String remappedPhoto = importedIds.get(person.photoMediaId);
            if (remappedPhoto != null) person.photoMediaId = remappedPhoto;
            for (Memory memory : person.memories) {
                if (memory == null) continue;
                for (MemoryAttachment attachment : memory.attachments) {
                    if (attachment == null) continue;
                    String remappedAttachment = importedIds.get(attachment.mediaId);
                    if (remappedAttachment != null) {
                        attachment.mediaId = remappedAttachment;
                    }
                }
            }
        }
        remapAlbumMedia(state.photoAlbumMedia, importedIds);
        remapAlbumMedia(state.familyAlbumMedia, importedIds);
        remapAlbumMedia(state.personAlbumMedia, importedIds);
        for (List<PhotoAlbumFolder> folders : state.photoAlbumFolders.values()) {
            for (PhotoAlbumFolder folder : folders) remapMediaList(folder.photoMediaIds, importedIds);
        }
    }

    private static void remapAlbumMedia(
        Map<String, List<String>> albums,
        Map<String, String> importedIds
    ) {
        for (List<String> mediaIds : albums.values()) remapMediaList(mediaIds, importedIds);
    }

    private static void remapMediaList(List<String> mediaIds, Map<String, String> importedIds) {
        for (int i = 0; i < mediaIds.size(); i++) {
            String remapped = importedIds.get(mediaIds.get(i));
            if (remapped != null) mediaIds.set(i, remapped);
        }
    }

    private static void writeTextEntry(ZipOutputStream zip, String name, String value) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static String readUtf8(InputStream input, long limit) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        copyLimited(input, output, limit);
        return output.toString(StandardCharsets.UTF_8.name());
    }

    private static void drain(InputStream input, long limit) throws Exception {
        copyLimited(input, null, limit);
    }

    private static long copyLimited(InputStream input, OutputStream output, long limit) throws Exception {
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        long total = 0L;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Операция отменена");
            total += read;
            if (total > limit) throw new IOException("Файл внутри .ftree слишком большой");
            if (output != null) output.write(buffer, 0, read);
        }
        return total;
    }

    private static String safeEntryName(String value) throws IOException {
        String name = value == null ? "" : value.replace('\\', '/');
        if (name.isEmpty()
            || name.startsWith("/")
            || name.contains("../")
            || name.contains("/..")
            || name.indexOf('\0') >= 0) {
            throw new IOException("Недопустимый путь внутри .ftree");
        }
        return name;
    }

    private static boolean isMediaId(String value, boolean photo) {
        if (value == null || !value.matches("[A-Za-z0-9._-]{1,180}")) return false;
        return value.startsWith(photo ? "photo_" : "attachment_");
    }

    private static String mimeFor(String filename) {
        int dot = filename.lastIndexOf('.');
        String extension = dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        MimeTypeMap types = MimeTypeMap.getSingleton();
        String mime = extension.isEmpty() || types == null
            ? null
            : MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return mime == null ? "application/octet-stream" : mime;
    }
}
