package ru.drshapaya.androidft2;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class TreeStore {
    private static final Object CURRENT_FILE_LOCK = new Object();
    private static final Object VERSION_FILE_LOCK = new Object();
    private static volatile java.util.concurrent.CountDownLatch replacementBarrier;
    private static final int PHOTO_DATA_LIMIT = 60_000_000;
    private static final long MAX_INTERNAL_TREE_BYTES = 256L * 1024L * 1024L;
    private static final int VERSION_LIMIT = 10;
    private static final String CURRENT_FILE = "androidft2-current.ftree";
    private static final String VERSIONS_DIRECTORY = "androidft2-versions";
    private final File file;
    private final Context appContext;
    private final AtomicFile atomicFile;
    private final File versionsDirectory;
    private final TreeMediaStore mediaStore;
    private final ExecutorService versionExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "tree-version-writer");
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private final AtomicReference<PendingVersion> pendingVersion = new AtomicReference<>();
    private final AtomicBoolean versionWriterRunning = new AtomicBoolean(false);
    private String recoveryNotice = "";
    private volatile boolean recoveryRequired;
    private volatile String documentId = java.util.UUID.randomUUID().toString();
    private long localRevision;
    private boolean legacyCurrent;

    TreeStore(Context context) {
        this(context, new TreeMediaStore(context));
    }

    private TreeStore(Context context, TreeMediaStore mediaStore) {
        appContext = context.getApplicationContext();
        file = new File(context.getFilesDir(), CURRENT_FILE);
        atomicFile = new AtomicFile(file);
        versionsDirectory = new File(context.getFilesDir(), VERSIONS_DIRECTORY);
        this.mediaStore = mediaStore;
    }

    static final class ImportStage implements AutoCloseable {
        final TreeStore store;
        private final File directory;
        ImportStage(TreeStore destination) throws Exception {
            directory = destination.mediaStore.createStagingFile("prepared-import", "");
            if (!directory.mkdir()) throw new java.io.IOException("Не удалось создать временную папку импорта");
            store = new TreeStore(destination.appContext, new TreeMediaStore(directory));
        }

        void promote(TreeStore destination, TreeState state) throws Exception {
            destination.mediaStore.promoteFrom(store.mediaStore, TreePackageIO.referencedMedia(state));
        }

        @Override public void close() { delete(directory); }
        private static void delete(File file) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
            file.delete();
        }
    }

    TreeMediaStore mediaStore() {
        return mediaStore;
    }

    boolean recoveryRequired() { return recoveryRequired; }
    String documentId() { return documentId; }

    TreeState load() {
        java.util.concurrent.CountDownLatch barrier = replacementBarrier;
        if (barrier != null) {
            try { barrier.await(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
        synchronized (CURRENT_FILE_LOCK) { return loadLocked(); }
    }

    static synchronized boolean beginReplacement() {
        if (replacementBarrier != null) return false;
        replacementBarrier = new java.util.concurrent.CountDownLatch(1);
        return true;
    }

    static synchronized void endReplacement() {
        if (replacementBarrier != null) replacementBarrier.countDown();
        replacementBarrier = null;
    }

    private TreeState loadLocked() {
        boolean interruptedWrite = backupFileFor(file).exists();
        boolean hadCurrent = file.exists() || interruptedWrite || new File(file.getPath() + ".new").exists();
        if (hadCurrent) {
            try {
                String raw = readAtomicFile(atomicFile);
                TreeState loaded = parse(raw);
                loaded.restoreLegacyStarter();
                JSONObject metadata = new JSONObject(raw).optJSONObject("localDocument");
                legacyCurrent = !adoptLocalMetadata(metadata);
                if (legacyCurrent) {
                    try {
                        preserveCurrentOriginal();
                        writeCurrent(localJson(loaded, 1));
                        localRevision = 1;
                        legacyCurrent = false;
                    } catch (Exception migrationError) {
                        recoveryRequired = true;
                        recoveryNotice = "Дерево прочитано. Не удалось завершить подготовку файла. Доступен просмотр.";
                    }
                }
                if (interruptedWrite) {
                    recoveryNotice = "Незавершённое сохранение восстановлено автоматически.";
                }
                return loaded;
            } catch (UnsupportedVersion error) {
                recoveryRequired = true;
                recoveryNotice = error.getMessage();
                return new TreeState();
            } catch (Exception error) {
                DiagnosticsLogger.handled(appContext, "load.current", error);
                // A corrupt current file must never be treated as a valid empty tree.
            }
        }

        List<StoredVersion> versions = listVersions();
        for (StoredVersion version : versions) {
            try {
                TreeState recovered = loadVersion(version);
                recovered.restoreLegacyStarter();
                JSONObject metadata = new JSONObject(readFile(version.file)).optJSONObject("localDocument");
                adoptLocalMetadata(metadata);
                recoveryNotice = "Текущий файл был повреждён. Загружена последняя сохранённая версия.";
                try {
                    if (hadCurrent) preserveCurrentOriginal();
                    writeCurrent(localJson(recovered, localRevision + 1));
                    localRevision++;
                } catch (Exception writeFailure) {
                    recoveryRequired = true;
                    recoveryNotice = "Версия прочитана. Запись недоступна, дерево открыто для просмотра.";
                }
                return recovered;
            } catch (UnsupportedVersion error) {
                recoveryRequired = true;
                recoveryNotice = error.getMessage();
                return new TreeState();
            } catch (Exception error) {
                DiagnosticsLogger.handled(appContext, "load.version", error);
                // Try the next older valid version.
            }
        }
        if (hadCurrent || !versions.isEmpty()) {
            recoveryRequired = true;
            recoveryNotice = "Не удалось прочитать дерево. Требуется восстановление. Исходные файлы сохранены.";
        }
        return new TreeState();
    }

    private boolean adoptLocalMetadata(JSONObject metadata) {
        if (metadata == null) return false;
        try {
            long revision = metadata.optLong("revision", -1);
            if (revision < 0 || revision == Long.MAX_VALUE) return false;
            documentId = java.util.UUID.fromString(metadata.optString("id")).toString();
            localRevision = revision;
            return true;
        } catch (IllegalArgumentException error) { return false; }
    }

    boolean save(TreeState state) {
        synchronized (CURRENT_FILE_LOCK) { return saveLocked(state); }
    }

    boolean saveReplacement(TreeState state, boolean newDocument) {
        synchronized (CURRENT_FILE_LOCK) {
            if (!newDocument) return saveLocked(state);
            String previousId = documentId;
            long previousRevision = localRevision;
            documentId = java.util.UUID.randomUUID().toString();
            localRevision = 0;
            if (saveLocked(state)) return true;
            documentId = previousId;
            localRevision = previousRevision;
            return false;
        }
    }

    private boolean saveLocked(TreeState state) {
        if (recoveryRequired) return false;
        byte[] data;
        try {
            if (legacyCurrent) preserveCurrentOriginal();
            data = localJson(state, localRevision + 1);
            writeCurrent(data);
            localRevision++;
            legacyCurrent = false;
        } catch (Exception error) {
            DiagnosticsLogger.handled(appContext, "save.current", error);
            return false;
        }
        enqueueVersion(new PendingVersion(
            data,
            state.people.size(),
            state.links.size(),
            latestActionLabel(state)));
        return true;
    }

    private byte[] localJson(TreeState state, long revision) throws Exception {
        JSONObject root = toJson(state);
        root.put("localDocument", new JSONObject().put("id", documentId).put("revision", revision));
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void preserveCurrentOriginal() throws Exception {
        if (!file.isFile()) return;
        if (!versionsDirectory.exists() && !versionsDirectory.mkdirs()) throw new java.io.IOException("Не удалось создать каталог версий");
        File original = new File(versionsDirectory, "original-before-migration-" + documentId + ".json");
        if (!original.exists()) {
            copyOriginal(file, original);
        }
    }

    private static void copyOriginal(File source, File destination) throws Exception {
        AtomicFile target = new AtomicFile(destination);
        FileOutputStream output = null;
        try (FileInputStream input = new FileInputStream(source)) {
            output = target.startWrite();
            byte[] buffer = new byte[65536];
            int n;
            while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
            output.getFD().sync();
            target.finishWrite(output);
        } catch (Exception error) {
            if (output != null) target.failWrite(output);
            throw error;
        }
    }

    File originalForExport() {
        if (file.isFile()) return file;
        File backup = backupFileFor(file);
        if (backup.isFile()) return backup;
        File unfinished = new File(file.getPath() + ".new");
        return unfinished.isFile() ? unfinished : null;
    }

    boolean recoverWith(TreeState replacement) {
        synchronized (CURRENT_FILE_LOCK) {
            if (!recoveryRequired) return false;
            try {
                if (!versionsDirectory.isDirectory() && !versionsDirectory.mkdirs()) return false;
                String prefix = "recovery-original-" + java.util.UUID.randomUUID() + "-";
                for (String suffix : new String[] {"", ".bak", ".new"}) {
                    File source = new File(file.getPath() + suffix);
                    if (source.isFile()) copyOriginal(source, new File(versionsDirectory, prefix + source.getName()));
                }
                writeCurrent(localJson(replacement, localRevision + 1));
                localRevision++;
                recoveryRequired = false;
                return true;
            } catch (Exception error) {
                DiagnosticsLogger.handled(appContext, "recovery.write", error);
                return false;
            }
        }
    }

    boolean protectVersion(TreeState state) {
        synchronized (CURRENT_FILE_LOCK) {
            if (recoveryRequired) return false;
            try {
                for (String id : TreePackageIO.referencedMedia(state)) if (!mediaStore.validContent(id)) return false;
                byte[] data = localJson(state, localRevision);
                writeVersion(new PendingVersion(data, state.people.size(), state.links.size(),
                    "Перед заменой дерева"), true);
                return true;
            } catch (Exception error) {
                DiagnosticsLogger.handled(appContext, "save.protected", error);
                return false;
            }
        }
    }

    boolean protectCurrentVersion() {
        synchronized (CURRENT_FILE_LOCK) {
            if (recoveryRequired) return false;
            if (!file.isFile()) return true;
            try { return protectVersion(parse(readAtomicFile(atomicFile))); }
            catch (Exception error) { return false; }
        }
    }

    String consumeRecoveryNotice() {
        String notice = recoveryNotice;
        recoveryNotice = "";
        return notice;
    }

    List<StoredVersion> listVersions() {
        File[] files = versionFiles();
        List<StoredVersion> versions = new ArrayList<>();
        for (File versionFile : files) {
            int peopleCount = -1;
            int linkCount = -1;
            String action = "";
            try {
                JSONObject metadata = new JSONObject(readFile(metadataFileFor(versionFile)));
                peopleCount = Math.max(0, metadata.optInt("peopleCount", 0));
                linkCount = Math.max(0, metadata.optInt("linkCount", 0));
                action = safeText(metadata.optString("actionLabel", ""), 120);
            } catch (Exception ignored) {
                // Older snapshots have no index. They remain restorable without parsing on the UI thread.
            }
            versions.add(new StoredVersion(
                versionFile,
                versionFile.lastModified(),
                peopleCount,
                linkCount,
                action));
        }
        return versions;
    }

    TreeState loadVersion(StoredVersion version) throws Exception {
        if (version == null || version.file == null || !version.file.exists()) {
            throw new IllegalArgumentException("Версия больше недоступна");
        }
        String expectedParent = versionsDirectory.getCanonicalPath();
        String actualParent = version.file.getCanonicalFile().getParent();
        if (!expectedParent.equals(actualParent)) {
            throw new IllegalArgumentException("Некорректный файл версии");
        }
        return parse(readFile(version.file));
    }

    private void writeCurrent(byte[] data) throws Exception {
        writeAtomic(atomicFile, data);
        if (!java.util.Arrays.equals(data, atomicFile.readFully()))
            throw new java.io.IOException("Не удалось подтвердить запись дерева");
    }

    private void enqueueVersion(PendingVersion version) {
        pendingVersion.set(version);
        startVersionWriter();
    }

    private void startVersionWriter() {
        if (!versionWriterRunning.compareAndSet(false, true)) return;
        versionExecutor.execute(() -> {
            try {
                while (true) {
                    PendingVersion next = pendingVersion.getAndSet(null);
                    if (next == null) break;
                    try {
                        writeVersion(next);
                    } catch (Exception error) {
                        DiagnosticsLogger.handled(appContext, "save.version", error);
                        // The main file is already committed; a later save will retry a snapshot.
                    }
                }
            } finally {
                versionWriterRunning.set(false);
                if (pendingVersion.get() != null) startVersionWriter();
            }
        });
    }

    private void writeVersion(PendingVersion version) throws Exception {
        writeVersion(version, false);
    }

    private void writeVersion(PendingVersion version, boolean pinned) throws Exception {
        synchronized (VERSION_FILE_LOCK) { writeVersionLocked(version, pinned); }
    }

    private void writeVersionLocked(PendingVersion version, boolean pinned) throws Exception {
        if (!versionsDirectory.exists() && !versionsDirectory.mkdirs()) {
            throw new IllegalStateException("Не удалось создать каталог версий");
        }
        long now = System.currentTimeMillis();
        String prefix = pinned ? "version-protected-" : "version-";
        File versionFile = new File(versionsDirectory, prefix + now + ".ftree");
        int suffix = 2;
        while (versionFile.exists()) {
            versionFile = new File(versionsDirectory, prefix + now + "-" + suffix++ + ".ftree");
        }
        writeAtomic(new AtomicFile(versionFile), version.data);
        if (pinned && !java.util.Arrays.equals(version.data, new AtomicFile(versionFile).readFully()))
            throw new java.io.IOException("Не удалось подтвердить запись резервной версии");
        versionFile.setLastModified(now);
        JSONObject metadata = new JSONObject()
            .put("savedAt", now)
            .put("peopleCount", version.peopleCount)
            .put("linkCount", version.linkCount)
            .put("actionLabel", version.actionLabel);
        writeAtomic(
            new AtomicFile(metadataFileFor(versionFile)),
            metadata.toString().getBytes(StandardCharsets.UTF_8));
        pruneVersions();
    }

    private void pruneVersions() {
        File[] versions = versionFiles();
        if (recoveryRequired) return;
        int ordinary = 0;
        for (File version : versions) {
            if (version.getName().startsWith("version-protected-")) continue;
            if (++ordinary <= VERSION_LIMIT) continue;
            deleteAtomicFiles(version);
            deleteAtomicFiles(metadataFileFor(version));
        }
    }

    private File[] versionFiles() {
        File[] files = versionsDirectory.listFiles((directory, name) ->
            name.startsWith("version-") && name.endsWith(".ftree"));
        if (files == null) return new File[0];
        Arrays.sort(files, Comparator
            .comparingLong(File::lastModified)
            .reversed()
            .thenComparing(File::getName, Comparator.reverseOrder()));
        return files;
    }

    private static void writeAtomic(AtomicFile destination, byte[] data) throws Exception {
        FileOutputStream output = null;
        try {
            output = destination.startWrite();
            output.write(data);
            output.getFD().sync();
            destination.finishWrite(output);
        } catch (Exception error) {
            if (output != null) destination.failWrite(output);
            throw error;
        }
    }

    private static String readAtomicFile(AtomicFile source) throws Exception {
        try (FileInputStream input = source.openRead()) {
            return readAll(input);
        }
    }

    private static File backupFileFor(File source) {
        return new File(source.getPath() + ".bak");
    }

    private static File metadataFileFor(File versionFile) {
        return new File(versionFile.getPath() + ".meta");
    }

    private static void deleteAtomicFiles(File base) {
        base.delete();
        backupFileFor(base).delete();
        new File(base.getPath() + ".new").delete();
    }

    private static String latestActionLabel(TreeState state) {
        if (state == null || state.history == null || state.history.isEmpty()) return "";
        return safeText(state.history.get(0).label, 120);
    }

    private static final class PendingVersion {
        final byte[] data;
        final int peopleCount;
        final int linkCount;
        final String actionLabel;

        PendingVersion(byte[] data, int peopleCount, int linkCount, String actionLabel) {
            this.data = data;
            this.peopleCount = peopleCount;
            this.linkCount = linkCount;
            this.actionLabel = actionLabel == null ? "" : actionLabel;
        }
    }

    static final class StoredVersion {
        final long savedAt;
        final int peopleCount;
        final int linkCount;
        final String actionLabel;
        private final File file;

        private StoredVersion(File file, long savedAt, int peopleCount, int linkCount, String actionLabel) {
            this.file = file;
            this.savedAt = savedAt;
            this.peopleCount = peopleCount;
            this.linkCount = linkCount;
            this.actionLabel = actionLabel == null ? "" : actionLabel;
        }
    }

    TreeState parse(String text) throws Exception {
        String value = normalizeImportedText(text);
        if (looksLikeGedcom(value)) return parseGedcom(value);

        JSONObject document = new JSONObject(value);
        boolean viewPackage = "view".equals(document.optString("mode", ""));
        JSONObject root = document.optJSONObject("state");
        if (root == null) root = document;
        requireSupportedVersion(root);

        TreeState state = new TreeState();
        JSONObject people = root.optJSONObject("people");
        if (people == null) throw new java.io.IOException("В файле отсутствует структура персон дерева");
        JSONObject positions = root.optJSONObject("positions");
        Map<String, String> idMap = new HashMap<>();
        Set<String> usedIds = new HashSet<>();
        if (people != null) {
            Iterator<String> ids = people.keys();
            while (ids.hasNext()) {
                String key = ids.next();
                JSONObject item = people.optJSONObject(key);
                if (item == null) continue;
                Person person = parsePerson(key, item, state.people.size());
                String originalId = person.id == null || person.id.trim().isEmpty() ? key : person.id.trim();
                String id = uniqueId(originalId, usedIds, "p");
                idMap.put(originalId, id);
                idMap.put(key, id);
                person.id = id;
                JSONObject pos = positions == null ? null : positions.optJSONObject(key);
                if (pos == null && positions != null) pos = positions.optJSONObject(originalId);
                person.x = (float) (pos == null ? item.optDouble("x", Float.NaN) : pos.optDouble("x", Float.NaN));
                person.y = (float) (pos == null ? item.optDouble("y", Float.NaN) : pos.optDouble("y", Float.NaN));
                state.people.put(person.id, person);
            }
        }

        JSONArray links = root.optJSONArray("links");
        if (links != null) {
            for (int i = 0; i < links.length(); i++) {
                JSONObject item = links.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type", "family");
                if ("manual".equals(type)) type = "family";
                if (!"parent".equals(type) && !"partner".equals(type) && !"sibling".equals(type) && !"family".equals(type)) continue;
                String from = remapId(idMap, item.optString("from", ""));
                String to = remapId(idMap, item.optString("to", ""));
                if (!state.people.containsKey(from) || !state.people.containsKey(to) || from.equals(to)) continue;
                Relation relation = new Relation(item.optString("id", makeId("l")), type, from, to, item.optString("side", "right"));
                relation.importOrder = Math.max(0, item.optInt("importOrder"));
                relation.status = PartnerStatus.normalize(item.optString("status", ""));
                state.links.add(relation);
            }
        }

        parseGuides(root.optJSONArray("guides"), state);
        parseSettings(root.optJSONObject("settings"), state);
        parseHistory(root.optJSONArray("history"), state);
        parsePhotoAlbums(root, state, idMap);

        state.rootId = remapId(idMap, root.optString("rootId", state.people.isEmpty() ? "" : state.people.values().iterator().next().id));
        if (!state.people.containsKey(state.rootId) && !state.people.isEmpty()) state.rootId = state.people.values().iterator().next().id;
        state.selectedId = remapId(idMap, root.optString("selectedId", state.rootId));
        if (!state.people.containsKey(state.selectedId)) state.selectedId = state.rootId;
        if (viewPackage) {
            state.readerMode = true;
            state.editLocked = false;
        }
        migrateInlineMedia(state);
        refreshColors(state);
        return state;
    }

    static final class UnsupportedVersion extends java.io.IOException {
        UnsupportedVersion() { super("Версия дерева не поддерживается. Откройте файл в более новой версии приложения."); }
    }

    static void requireSupportedVersion(JSONObject root) throws UnsupportedVersion {
        if (root == null || root.optInt("version", 1) > 2
            || root.optInt("minReaderVersion", 0) > BuildConfig.VERSION_CODE) throw new UnsupportedVersion();
    }

    JSONObject toJson(TreeState state) throws Exception {
        JSONObject root = new JSONObject();
        JSONObject people = new JSONObject();
        JSONObject positions = new JSONObject();
        int index = 0;
        for (Person person : state.people.values()) {
            JSONObject item = new JSONObject();
            item.put("id", person.id);
            if (person.importOrder > 0) item.put("importOrder", person.importOrder);
            item.put("name", person.name);
            item.put("starterPlaceholder", person.starterPlaceholder);
            item.put("surname", person.surname).put("givenName", person.givenName).put("patronymic", person.patronymic);
            item.put("maidenName", person.maidenName).put("namePartsSet", person.namePartsSet);
            item.put("maidenNameEnabled", person.maidenNameEnabled).put("surnameDisplay", person.surnameDisplay);
            item.put("born", person.born);
            item.put("died", person.died);
            item.put("bornDay", person.bornDay);
            item.put("bornMonth", person.bornMonth);
            item.put("bornYear", person.bornYear);
            item.put("diedDay", person.diedDay);
            item.put("diedMonth", person.diedMonth);
            item.put("diedYear", person.diedYear);
            item.put("place", person.place);
            item.put("notes", person.notes);
            item.put("photoId", safeMediaId(person.photoMediaId));
            item.put("photo", person.photoMediaId.isEmpty() ? safeDataUrl(person.photo) : "");
            item.put("avatarScale", safeAvatarScale(person.avatarScale));
            item.put("avatarOffsetX", safeAvatarOffset(person.avatarOffsetX));
            item.put("avatarOffsetY", safeAvatarOffset(person.avatarOffsetY));
            item.put("gender", PersonGender.resolve(person));
            item.put("genderManual", person.genderManual);
            item.put("lifeStatus", PersonLifeStatus.normalize(person.lifeStatus));
            item.put("memories", memoriesToJson(person));
            item.put("pinned", person.pinned);
            item.put("colorMode", normalizeColorMode(person.colorMode));
            item.put("manualColor", safeColorString(person.manualColor, TreeState.colorString(TreeState.colorFor(person.name, index))));
            people.put(person.id, item);
            positions.put(person.id, new JSONObject().put("x", person.x).put("y", person.y));
            index++;
        }

        JSONArray links = new JSONArray();
        for (Relation relation : state.links) {
            JSONObject link = new JSONObject()
                .put("id", relation.id)
                .put("type", relation.type)
                .put("from", relation.from)
                .put("to", relation.to)
                .put("side", "left".equals(relation.side) ? "left" : "right");
            if (relation.importOrder > 0) link.put("importOrder", relation.importOrder);
            String status = PartnerStatus.normalize(relation.status);
            if (!status.isEmpty()) link.put("status", status);
            links.put(link);
        }

        root.put("format", "ru.drshapaya.familytree.ftree");
        root.put("version", 2);
        root.put("exportedAt", isoNow());
        root.put("mode", state.readerMode ? "view" : "copy");
        root.put("rootId", state.rootId);
        root.put("selectedId", state.selectedId);
        root.put("people", people);
        root.put("positions", positions);
        root.put("links", links);
        root.put("guides", guidesToJson(state));
        root.put("settings", settingsToJson(state));
        root.put("history", historyToJson(state));
        JSONObject photoAlbums = new JSONObject();
        for (Map.Entry<String, List<String>> album : state.photoAlbums.entrySet()) {
            JSONArray ids = new JSONArray();
            for (String id : album.getValue()) if (state.people.containsKey(id)) ids.put(id);
            photoAlbums.put(safeText(album.getKey(), 80), ids);
        }
        root.put("photoAlbums", photoAlbums);
        root.put("familyAlbums", new JSONArray(state.familyAlbums));
        root.put("photoAlbumMedia", mediaMapToJson(state.photoAlbumMedia));
        root.put("familyAlbumMedia", mediaMapToJson(state.familyAlbumMedia));
        root.put("personAlbumMedia", mediaMapToJson(state.personAlbumMedia));
        JSONObject folderAlbums = new JSONObject();
        for (Map.Entry<String, List<PhotoAlbumFolder>> album : state.photoAlbumFolders.entrySet()) {
            JSONArray folders = new JSONArray();
            for (PhotoAlbumFolder folder : album.getValue()) {
                JSONObject item = new JSONObject();
                item.put("id", safeText(folder.id, 80));
                item.put("name", safeText(folder.name, 80));
                JSONArray peopleIds = new JSONArray();
                for (String id : folder.personIds) if (state.people.containsKey(id)) peopleIds.put(id);
                item.put("people", peopleIds);
                item.put("photos", mediaListToJson(folder.photoMediaIds));
                folders.put(item);
            }
            folderAlbums.put(safeText(album.getKey(), 80), folders);
        }
        root.put("photoAlbumFolders", folderAlbums);
        return root;
    }

    private static JSONObject mediaMapToJson(Map<String, List<String>> source) throws Exception {
        JSONObject result = new JSONObject();
        for (Map.Entry<String, List<String>> entry : source.entrySet()) {
            result.put(safeText(entry.getKey(), 160), mediaListToJson(entry.getValue()));
        }
        return result;
    }

    private static JSONArray mediaListToJson(List<String> source) {
        JSONArray result = new JSONArray();
        if (source != null) for (String mediaId : source) {
            String safe = safeMediaId(mediaId);
            if (!safe.isEmpty()) result.put(safe);
        }
        return result;
    }

    private static void parsePhotoAlbums(JSONObject root, TreeState state, Map<String, String> idMap) {
        for (String field : Arrays.asList("photoAlbums", "photoAlbumMedia", "familyAlbumMedia",
                "personAlbumMedia", "photoAlbumFolders", "familyAlbums")) {
            if (!root.has(field)) state.omittedAlbumFields.add(field);
        }
        JSONObject albums = root.optJSONObject("photoAlbums");
        if (albums != null) {
            Iterator<String> names = albums.keys();
            int count = 0;
            while (names.hasNext()) {
                String rawName = names.next();
                String name = safeText(rawName, 80);
                if (name.isEmpty()) continue;
                JSONArray ids = albums.optJSONArray(rawName);
                List<String> people = new ArrayList<>();
                if (ids != null) for (int i = 0; i < ids.length(); i++) {
                    String id = remapId(idMap, ids.optString(i));
                    if (state.people.containsKey(id) && !people.contains(id)) people.add(id);
                }
                state.photoAlbums.put(name, people);
            }
        }
        JSONArray families = root.optJSONArray("familyAlbums");
        if (families != null) for (int i = 0; i < families.length(); i++) {
            String surname = safeText(families.optString(i), 80).toLowerCase(Locale.ROOT);
            if (!surname.isEmpty()) state.familyAlbums.add(surname);
        }
        parseMediaMap(root.optJSONObject("photoAlbumMedia"), state.photoAlbumMedia, 80);
        parseMediaMap(root.optJSONObject("familyAlbumMedia"), state.familyAlbumMedia, 80);
        parsePersonMediaMap(root.optJSONObject("personAlbumMedia"), state.personAlbumMedia, state, idMap);
        JSONObject folderAlbums = root.optJSONObject("photoAlbumFolders");
        if (folderAlbums != null) {
            Iterator<String> albumNames = folderAlbums.keys();
            int albumCount = 0;
            while (albumNames.hasNext()) {
                String rawAlbumName = albumNames.next();
                String albumName = safeText(rawAlbumName, 80);
                if (albumName.isEmpty()) continue;
                JSONArray folders = folderAlbums.optJSONArray(rawAlbumName);
                if (folders == null) continue;
                List<PhotoAlbumFolder> parsed = new ArrayList<>();
                for (int i = 0; i < folders.length(); i++) {
                    JSONObject item = folders.optJSONObject(i);
                    if (item == null) continue;
                    PhotoAlbumFolder folder = new PhotoAlbumFolder();
                    String id = safeText(item.optString("id", ""), 80);
                    if (!id.isEmpty()) folder.id = id;
                    String name = safeText(item.optString("name", ""), 80);
                    if (!name.isEmpty()) folder.name = name;
                    JSONArray peopleIds = item.optJSONArray("people");
                    if (peopleIds != null) for (int p = 0; p < peopleIds.length(); p++) {
                        String personId = remapId(idMap, peopleIds.optString(p));
                        if (state.people.containsKey(personId) && !folder.personIds.contains(personId)) {
                            folder.personIds.add(personId);
                        }
                    }
                    parseMediaList(item.optJSONArray("photos"), folder.photoMediaIds);
                    parsed.add(folder);
                }
                state.photoAlbumFolders.put(albumName, parsed);
            }
        }
    }

    private static void parseMediaMap(
        JSONObject source,
        Map<String, List<String>> target,
        int keyLimit
    ) {
        if (source == null) return;
        Iterator<String> keys = source.keys();
        int count = 0;
        while (keys.hasNext()) {
            String rawKey = keys.next();
            String key = safeText(rawKey, keyLimit);
            if (key.isEmpty()) continue;
            List<String> mediaIds = new ArrayList<>();
            parseMediaList(source.optJSONArray(rawKey), mediaIds);
            target.put(key, mediaIds);
        }
    }

    private static void parsePersonMediaMap(
        JSONObject source,
        Map<String, List<String>> target,
        TreeState state,
        Map<String, String> idMap
    ) {
        if (source == null) return;
        Iterator<String> keys = source.keys();
        int count = 0;
        while (keys.hasNext()) {
            String rawId = keys.next();
            String personId = remapId(idMap, safeText(rawId, 160));
            if (!state.people.containsKey(personId)) continue;
            List<String> mediaIds = new ArrayList<>();
            parseMediaList(source.optJSONArray(rawId), mediaIds);
            target.put(personId, mediaIds);
        }
    }

    private static void parseMediaList(JSONArray source, List<String> target) {
        if (source == null) return;
        for (int i = 0; i < source.length(); i++) {
            String mediaId = safeMediaId(source.optString(i));
            if (!mediaId.isEmpty() && !target.contains(mediaId)) target.add(mediaId);
        }
    }

    String exportText(TreeState state) throws Exception {
        return toJson(state).toString(2);
    }

    String exportPackageText(TreeState state, String mode) throws Exception {
        JSONObject root = new JSONObject();
        root.put("format", "ru.drshapaya.familytree.ftree");
        root.put("version", 1);
        root.put("exportedAt", isoNow());
        root.put("mode", "view".equals(mode) ? "view" : "copy");
        root.put("title", AppLanguage.text(appContext, "Семейное древо"));
        root.put("state", toJson(state));
        return root.toString(2);
    }

    private static Person parsePerson(String key, JSONObject item, int index) {
        Person person = new Person(item.optString("id", key));
        person.importOrder = Math.max(0, item.optInt("importOrder"));
        person.name = safeText(item.optString("name", "Без имени"), 480);
        person.starterPlaceholder = item.optBoolean("starterPlaceholder", false);
        person.surname = safeText(item.optString("surname", ""), 160);
        person.givenName = safeText(item.optString("givenName", ""), 160);
        person.patronymic = safeText(item.optString("patronymic", ""), 160);
        person.maidenName = safeText(item.optString("maidenName", ""), 160);
        person.namePartsSet = item.optBoolean("namePartsSet", false);
        person.maidenNameEnabled = item.optBoolean("maidenNameEnabled", !person.maidenName.isEmpty());
        person.surnameDisplay = PersonNames.mode(item.optString("surnameDisplay", "inherit"));
        if (person.namePartsSet) PersonNames.set(person, person.surname, person.givenName, person.patronymic);
        PersonNames.migrateLegacy(person);
        person.born = safeText(item.optString("born", ""), 32);
        person.died = safeText(item.optString("died", ""), 32);
        DateParts born = parseLooseDate(person.born);
        DateParts died = parseLooseDate(person.died);
        person.bornDay = safeDatePart(item.optString("bornDay", born.day), 31);
        person.bornMonth = safeDatePart(item.optString("bornMonth", born.month), 12);
        person.bornYear = safeYear(item.optString("bornYear", item.optString("bornYear", born.year)));
        if (person.bornYear.isEmpty()) person.bornYear = looseYear(person.born);
        person.diedDay = safeDatePart(item.optString("diedDay", died.day), 31);
        person.diedMonth = safeDatePart(item.optString("diedMonth", died.month), 12);
        person.diedYear = safeYear(item.optString("diedYear", died.year));
        if (person.diedYear.isEmpty()) person.diedYear = looseYear(person.died);
        person.place = safeText(item.optString("place", ""), 240);
        // The input file already has a size limit. Imported biographies must survive reloads.
        person.notes = item.optString("notes", "").replace('\u0000',' ');
        person.photoMediaId = safeMediaId(item.optString("photoId", ""));
        person.photo = safeDataUrl(firstPhotoValue(item));
        person.avatarScale = safeAvatarScale((float) item.optDouble("avatarScale", 1d));
        person.avatarOffsetX = safeAvatarOffset((float) item.optDouble("avatarOffsetX", 0d));
        person.avatarOffsetY = safeAvatarOffset((float) item.optDouble("avatarOffsetY", 0d));
        person.genderManual = item.optBoolean("genderManual", item.has("gender"));
        person.lifeStatus = PersonLifeStatus.normalize(item.optString("lifeStatus", ""));
        person.gender = PersonGender.normalize(item.optString("gender", ""));
        if (!person.genderManual) person.gender = PersonGender.infer(person.name);
        parseMemories(item.optJSONArray("memories"), person);
        person.pinned = item.optBoolean("pinned", false);
        person.colorMode = normalizeColorMode(item.optString("colorMode", "auto-name"));
        person.manualColor = safeColorString(item.optString("manualColor", item.optString("color", "")), TreeState.colorString(TreeState.colorFor(person.name, index)));
        person.color = TreeState.displayColor(person, index);
        return person;
    }

    private static float safeAvatarScale(float value) {
        return Float.isFinite(value) ? Math.max(1f, Math.min(8f, value)) : 1f;
    }

    private static float safeAvatarOffset(float value) {
        return Float.isFinite(value) ? Math.max(-64f, Math.min(64f, value)) : 0f;
    }

    private static void parseMemories(JSONArray source, Person person) {
        if (source == null) return;
        int count = source.length();
        for (int i = 0; i < count; i++) {
            JSONObject item = source.optJSONObject(i);
            if (item == null) continue;
            Memory memory = new Memory();
            memory.id = item.optString("id", makeId("m"));
            memory.type = normalizeMemoryType(item.optString("type", "story"));
            memory.title = safeText(item.optString("title", "Воспоминание"), 120);
            memory.text = item.optString("text", item.optString("note", "")).replace('\u0000', ' ');
            memory.filename = safeText(item.optString("filename", ""), 180);
            memory.mimeType = safeText(item.optString("mimeType", ""), 120);
            String legacyData = item.optString("data", item.optString("src", ""));
            memory.data = legacyData.trim().toLowerCase(Locale.ROOT).startsWith("data:")
                ? safeAttachmentDataUrl(legacyData)
                : safeDataUrl(legacyData);
            memory.at = safeText(item.optString("at", isoNow()), 40);
            JSONArray attachments = item.optJSONArray("attachments");
            if (attachments != null) {
                int attachmentCount = attachments.length();
                for (int attachmentIndex = 0; attachmentIndex < attachmentCount; attachmentIndex++) {
                    JSONObject attachmentItem = attachments.optJSONObject(attachmentIndex);
                    if (attachmentItem == null) continue;
                    MemoryAttachment attachment = new MemoryAttachment();
                    attachment.id = attachmentItem.optString("id", makeId("a"));
                    attachment.filename = safeText(attachmentItem.optString("filename", "Файл"), 180);
                    attachment.mimeType = safeText(attachmentItem.optString("mimeType", "application/octet-stream"), 120);
                    attachment.type = normalizeMemoryType(attachmentItem.optString("type", "document"));
                    attachment.mediaId = safeMediaId(attachmentItem.optString("mediaId", ""));
                    attachment.size = Math.max(0L, attachmentItem.optLong("size", 0L));
                    attachment.data = safeAttachmentDataUrl(attachmentItem.optString("data", ""));
                    if (!attachment.mediaId.isEmpty() || !attachment.data.isEmpty()) {
                        memory.attachments.add(attachment);
                    }
                }
            } else if (!memory.data.isEmpty()) {
                MemoryAttachment attachment = new MemoryAttachment();
                attachment.id = makeId("a");
                attachment.filename = memory.filename.isEmpty() ? "Файл" : memory.filename;
                attachment.mimeType = memory.mimeType.isEmpty() ? "application/octet-stream" : memory.mimeType;
                attachment.type = normalizeMemoryType(memory.type);
                attachment.data = memory.data;
                memory.attachments.add(attachment);
            }
            person.memories.add(memory);
        }
    }

    private static JSONArray memoriesToJson(Person person) throws Exception {
        JSONArray array = new JSONArray();
        for (Memory memory : person.memories) {
            JSONArray attachments = new JSONArray();
            for (MemoryAttachment attachment : memory.attachments) {
                attachments.put(new JSONObject()
                    .put("id", emptyToId(attachment.id, "a"))
                    .put("filename", safeText(attachment.filename, 180))
                    .put("mimeType", safeText(attachment.mimeType, 120))
                    .put("type", normalizeMemoryType(attachment.type))
                    .put("mediaId", safeMediaId(attachment.mediaId))
                    .put("size", Math.max(0L, attachment.size))
                    .put(
                        "data",
                        attachment.mediaId.isEmpty()
                            ? safeAttachmentDataUrl(attachment.data)
                            : ""));
            }
            array.put(new JSONObject()
                .put("id", emptyToId(memory.id, "m"))
                .put("type", normalizeMemoryType(memory.type))
                .put("title", safeText(memory.title, 120))
                .put("text", memory.text == null ? "" : memory.text.replace('\u0000', ' '))
                .put("filename", memory.attachments.isEmpty() ? safeText(memory.filename, 180) : "")
                .put("mimeType", memory.attachments.isEmpty() ? safeText(memory.mimeType, 120) : "")
                .put("data", memory.attachments.isEmpty() ? safeAttachmentDataUrl(memory.data) : "")
                .put("attachments", attachments)
                .put("at", safeText(memory.at, 40)));
        }
        return array;
    }

    private void migrateInlineMedia(TreeState state) {
        if (state == null) return;
        for (Person person : state.people.values()) {
            if (person == null) continue;
            if (person.photoMediaId.isEmpty() && person.photo != null && !person.photo.isEmpty()) {
                try {
                    TreeMediaStore.StoredMedia stored = mediaStore.importDataUrl(
                        person.photo,
                        true,
                        "photo.jpg");
                    person.photoMediaId = stored.id;
                    person.photo = "";
                } catch (Exception ignored) {
                    // Keep the inline value until a later migration can safely commit it.
                }
            }
            for (Memory memory : person.memories) {
                if (memory == null) continue;
                boolean allExternal = !memory.attachments.isEmpty();
                for (MemoryAttachment attachment : memory.attachments) {
                    if (attachment == null) continue;
                    if (attachment.mediaId.isEmpty()
                        && attachment.data != null
                        && !attachment.data.isEmpty()) {
                        try {
                            TreeMediaStore.StoredMedia stored = mediaStore.importDataUrl(
                                attachment.data,
                                false,
                                attachment.filename);
                            attachment.mediaId = stored.id;
                            attachment.size = stored.size;
                            if (attachment.mimeType == null || attachment.mimeType.isEmpty()) {
                                attachment.mimeType = stored.mimeType;
                            }
                            attachment.data = "";
                        } catch (Exception ignored) {
                            allExternal = false;
                        }
                    }
                    if (attachment.mediaId.isEmpty()) allExternal = false;
                }
                if (allExternal) memory.data = "";
            }
        }
    }

    private static void parseGuides(JSONArray source, TreeState state) {
        if (source == null) return;
        for (int i = 0; i < source.length(); i++) {
            JSONObject item = source.optJSONObject(i);
            if (item == null) continue;
            Guide guide = new Guide();
            guide.id = item.optString("id", makeId("g"));
            guide.axis = "v".equals(item.optString("axis", "h")) ? "v" : "h";
            guide.position = (float) item.optDouble("position", 0);
            guide.color = safeColorString(item.optString("color", "#2f7d75"), "#2f7d75");
            guide.label = safeText(item.optString("label", ""), 32);
            state.guides.add(guide);
        }
    }

    private static JSONArray guidesToJson(TreeState state) throws Exception {
        JSONArray array = new JSONArray();
        for (Guide guide : state.guides) {
            array.put(new JSONObject()
                .put("id", emptyToId(guide.id, "g"))
                .put("axis", "v".equals(guide.axis) ? "v" : "h")
                .put("position", guide.position)
                .put("color", safeColorString(guide.color, "#2f7d75"))
                .put("label", safeText(guide.label, 32)));
        }
        return array;
    }

    private static void parseSettings(JSONObject settings, TreeState state) {
        if (settings == null) return;
        state.theme = normalizeTheme(settings.optString("theme", state.theme));
        // Keep the previous appearance when opening a file saved before the grid switch.
        state.gridVisible = settings.optBoolean("gridVisible", !"clean".equals(state.theme));
        state.printScale = Math.max(55, Math.min(130, settings.optInt("printScale", state.printScale)));
        state.uiScale = safeScale((float) settings.optDouble("uiScale", state.uiScale), 0.9f, 1.2f);
        state.fontScale = safeScale((float) settings.optDouble("fontScale", state.fontScale), 0.92f, 1.1f);
        state.editLocked = settings.optBoolean("editLocked", state.editLocked);
        state.historyHidden = settings.optBoolean("historyHidden", state.historyHidden);
        state.inspectorHidden = settings.optBoolean("inspectorHidden", state.inspectorHidden);
        state.adminCollapsed = settings.optBoolean("adminCollapsed", state.adminCollapsed);
        state.readerMode = settings.optBoolean("readerMode", state.readerMode);
        state.onboardingCompleted = settings.optBoolean("onboardingCompleted", state.onboardingCompleted);
        state.onboardingOffered = settings.optBoolean("onboardingOffered", state.onboardingOffered);
        state.guidesVisible = !settings.has("guidesVisible") || settings.optBoolean("guidesVisible", true);
        state.hideCardDetails = settings.optBoolean("hideCardDetails", state.hideCardDetails);
        state.useMaidenNames = settings.optBoolean("useMaidenNames", false);
        state.showQualityBadge = settings.optBoolean("showQualityBadge", true);
        state.showLifeStatusBadge = settings.optBoolean("showLifeStatusBadge", false);
        state.lifeStatusAppearance = LifeStatusAppearance.decode(settings.optString("lifeStatusAppearance", ""));
        state.compactCards = settings.optBoolean("compactCards", state.compactCards);
        state.focusTree = settings.optBoolean("focusTree", state.focusTree);
        state.autoArrangeOnAdd = settings.optBoolean("autoArrangeOnAdd", state.autoArrangeOnAdd);
        state.workspaceLeft = TreeLayoutEngine.normalizeSurfaceStart(settings.optInt("workspaceLeft", 0));
        state.workspaceTop = TreeLayoutEngine.normalizeSurfaceStart(settings.optInt("workspaceTop", 0));
        state.workspaceWidth = TreeLayoutEngine.normalizeSurfaceWidth(
            settings.optInt("workspaceWidth", state.workspaceWidth));
        state.workspaceHeight = TreeLayoutEngine.normalizeSurfaceHeight(
            settings.optInt("workspaceHeight", state.workspaceHeight));
        state.parentLineMode = "orthogonal".equals(settings.optString("parentLineMode", "smart")) ? "orthogonal" : "smart";
        state.familyLineMode = "individual".equals(settings.optString("familyLineMode", "centered"))
            ? "individual"
            : "centered";
    }

    private static JSONObject settingsToJson(TreeState state) throws Exception {
        return new JSONObject()
            .put("theme", normalizeTheme(state.theme))
            .put("gridVisible", state.gridVisible)
            .put("printScale", Math.max(55, Math.min(130, state.printScale)))
            .put("uiScale", safeScale(state.uiScale, 0.9f, 1.2f))
            .put("fontScale", safeScale(state.fontScale, 0.92f, 1.1f))
            .put("editLocked", state.editLocked)
            .put("historyHidden", state.historyHidden)
            .put("inspectorHidden", state.inspectorHidden)
            .put("adminCollapsed", state.adminCollapsed)
            .put("readerMode", state.readerMode)
            .put("onboardingCompleted", state.onboardingCompleted)
            .put("onboardingOffered", state.onboardingOffered)
            .put("guidesVisible", state.guidesVisible)
            .put("hideCardDetails", state.hideCardDetails)
            .put("useMaidenNames", state.useMaidenNames)
            .put("showQualityBadge", state.showQualityBadge)
            .put("showLifeStatusBadge", state.showLifeStatusBadge)
            .put("lifeStatusAppearance", state.lifeStatusAppearance.encode())
            .put("compactCards", state.compactCards)
            .put("focusTree", state.focusTree)
            .put("autoArrangeOnAdd", state.autoArrangeOnAdd)
            .put("workspaceLeft", TreeLayoutEngine.normalizeSurfaceStart(state.workspaceLeft))
            .put("workspaceTop", TreeLayoutEngine.normalizeSurfaceStart(state.workspaceTop))
            .put("workspaceWidth", TreeLayoutEngine.normalizeSurfaceWidth(state.workspaceWidth))
            .put("workspaceHeight", TreeLayoutEngine.normalizeSurfaceHeight(state.workspaceHeight))
            .put("parentLineMode", "orthogonal".equals(state.parentLineMode) ? "orthogonal" : "smart")
            .put("familyLineMode", "individual".equals(state.familyLineMode) ? "individual" : "centered");
    }

    private static void parseHistory(JSONArray source, TreeState state) {
        if (source == null) return;
        int count = Math.min(30, source.length());
        for (int i = 0; i < count; i++) {
            JSONObject item = source.optJSONObject(i);
            if (item == null) continue;
            HistoryEntry entry = new HistoryEntry();
            entry.id = item.optString("id", makeId("h"));
            entry.label = safeText(item.optString("label", "Действие"), 120);
            entry.detail = safeText(item.optString("detail", ""), 160);
            entry.at = safeText(item.optString("at", isoNow()), 40);
            state.history.add(entry);
        }
    }

    private static JSONArray historyToJson(TreeState state) throws Exception {
        JSONArray array = new JSONArray();
        int count = Math.min(30, state.history.size());
        for (int i = 0; i < count; i++) {
            HistoryEntry entry = state.history.get(i);
            array.put(new JSONObject()
                .put("id", emptyToId(entry.id, "h"))
                .put("label", safeText(entry.label, 120))
                .put("detail", safeText(entry.detail, 160))
                .put("at", safeText(entry.at, 40)));
        }
        return array;
    }

    static TreeState parseGedcom(String text) {
        return GedcomReader.read(text).state;
    }

    static void refreshColors(TreeState state) {
        int index = 0;
        for (Person person : state.people.values()) {
            person.colorMode = normalizeColorMode(person.colorMode);
            person.color = TreeState.displayColor(person, index++);
        }
    }

    private static String readFile(File file) throws Exception {
        try (FileInputStream input = new FileInputStream(file)) {
            return readAll(input);
        }
    }

    static String readAll(java.io.InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0L;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > MAX_INTERNAL_TREE_BYTES) {
                throw new java.io.IOException("Файл дерева превышает 256 МБ");
            }
            output.write(buffer, 0, read);
        }
        return output.toString("UTF-8");
    }

    static String normalizeImportedText(String text) {
        String value = text == null ? "" : text.trim();
        // Files exported by other genealogy programs often start with a
        // UTF-8 BOM. Java's trim() does not remove U+FEFF, so format detection
        // would misclassify an otherwise valid GEDCOM as JSON.
        if (value.startsWith("\uFEFF")) value = value.substring(1).trim();
        return value;
    }

    static boolean looksLikeGedcom(String text) {
        return text.matches("(?is)^\\s*0\\s+HEAD.*");
    }

    private static String makeId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String uniqueId(String source, Set<String> used, String prefix) {
        String base = safeId(source, prefix);
        String candidate = base;
        int suffix = 2;
        while (used.contains(candidate)) candidate = base + "_" + suffix++;
        used.add(candidate);
        return candidate;
    }

    private static String safeId(String source, String prefix) {
        String value = source == null ? "" : source.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
        return value.isEmpty() ? makeId(prefix) : value;
    }

    private static String remapId(Map<String, String> idMap, String id) {
        String key = id == null ? "" : id;
        String mapped = idMap.get(key);
        return mapped == null ? key : mapped;
    }

    private static String emptyToId(String value, String prefix) {
        return value == null || value.trim().isEmpty() ? makeId(prefix) : value.trim();
    }

    private static String isoNow() {
        return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(new Date());
    }

    private static String safeText(String value, int max) {
        String text = value == null ? "" : value.replace('\u0000', ' ').trim();
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String firstPhotoValue(JSONObject item) {
        String value = item.optString("photo", "");
        if (value == null || value.trim().isEmpty()) value = item.optString("photoUrl", "");
        if (value == null || value.trim().isEmpty()) value = item.optString("avatar", "");
        if (value == null || value.trim().isEmpty()) value = item.optString("image", "");
        return value;
    }

    private static String safeDataUrl(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) return "";
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:image/") && text.length() < PHOTO_DATA_LIMIT) return text;
        if (text.length() < PHOTO_DATA_LIMIT && text.matches("^[A-Za-z0-9+/=\\r\\n]+$")) return "data:image/jpeg;base64," + text.replaceAll("\\s+", "");
        return "";
    }

    private static String safeAttachmentDataUrl(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty() || text.length() >= PHOTO_DATA_LIMIT) return "";
        String lower = text.toLowerCase(Locale.ROOT);
        int marker = lower.indexOf(";base64,");
        if (!lower.startsWith("data:") || marker < 6 || marker + 8 >= text.length()) return "";
        return text;
    }

    private static String safeMediaId(String value) {
        String text = value == null ? "" : value.trim();
        return text.matches("(photo|attachment)_[A-Za-z0-9._-]{8,170}") ? text : "";
    }

    private static String safeDatePart(String value, int max) {
        String digits = value == null ? "" : value.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return "";
        int number;
        try {
            number = Integer.parseInt(digits);
        } catch (Exception ignored) {
            return "";
        }
        if (number <= 0) return "";
        if (max == 9999) return String.format(Locale.US, "%04d", Math.min(9999, number));
        return String.format(Locale.US, "%02d", Math.min(max, number));
    }

    private static String safeYear(String value) {
        String digits = value == null ? "" : value.replaceAll("[^0-9]", "");
        if (digits.length() >= 4) digits = digits.substring(digits.length() - 4);
        return safeDatePart(digits, 9999);
    }

    private static String safeColorString(String value, String fallback) {
        int parsed = TreeState.parseColor(value, TreeState.parseColor(fallback, 0xff84c7ae));
        return TreeState.colorString(parsed);
    }

    private static String normalizeColorMode(String mode) {
        if ("manual".equals(mode) || "auto-surname".equals(mode)) return mode;
        return "auto-name";
    }

    private static float safeScale(float value, float min, float max) {
        if (!Float.isFinite(value)) return 1f;
        return Math.max(min, Math.min(max, value));
    }

    private static String normalizeMemoryType(String type) {
        if ("photo".equals(type) || "document".equals(type) || "audio".equals(type) || "video".equals(type) || "source".equals(type)) return type;
        return "story";
    }

    private static String normalizeTheme(String theme) {
        if ("print".equals(theme)) return "clean";
        if ("dark".equals(theme) || "clean".equals(theme)) return theme;
        return "light";
    }

    static String cleanGedcomName(String value) {
        String text = value == null ? "" : value.trim();
        int surnameStart = text.indexOf('/');
        int surnameEnd = surnameStart < 0 ? -1 : text.indexOf('/', surnameStart + 1);
        if (surnameEnd >= 0) {
            // GEDCOM marks the surname with slashes. The app stores names
            // surname-first and uses the first word for surname-based colors.
            String surname = text.substring(surnameStart + 1, surnameEnd).trim();
            String before = text.substring(0, surnameStart).trim();
            String after = text.substring(surnameEnd + 1).trim();
            text = surname + " " + before + " " + after;
        }
        // Without a complete pair of markers, preserve the supplied order.
        text = text.replace("/", "").replaceAll("\\s+", " ").trim();
        return text.isEmpty() ? "Без имени" : safeText(text, 160);
    }

    private static String joinLines(String first, String second) {
        if (first == null || first.isEmpty()) return second == null ? "" : second;
        if (second == null || second.isEmpty()) return first;
        return first + "\n" + second;
    }

    private static DateParts parseLooseDate(String value) {
        DateParts parts = new DateParts();
        if (value == null) return parts;
        String[] tokens = value.trim().split("[.\\-/ ]+");
        if (tokens.length == 3 && value.trim().matches("[0-9.\\-/ ]+")) {
            boolean iso = tokens[0].length() == 4;
            try {
                int year = Integer.parseInt(tokens[iso ? 0 : 2]);
                int month = Integer.parseInt(tokens[1]);
                int day = Integer.parseInt(tokens[iso ? 2 : 0]);
                java.util.GregorianCalendar calendar = new java.util.GregorianCalendar();
                calendar.setGregorianChange(new Date(Long.MIN_VALUE));
                calendar.clear();
                calendar.setLenient(false);
                calendar.set(year, month - 1, day);
                calendar.getTimeInMillis();
                if (year < 1 || year > 9999) return parts;
                parts.day = safeDatePart(String.valueOf(day), 31);
                parts.month = safeDatePart(String.valueOf(month), 12);
                parts.year = safeYear(String.valueOf(year));
            } catch (RuntimeException invalid) { /* Keep the original free-form date. */ }
        } else if (tokens.length == 1 && tokens[0].matches("\\d{3,4}")) {
            parts.year = safeYear(tokens[0]);
        }
        return parts;
    }

    private static String looseYear(String value) {
        java.util.regex.Matcher year = java.util.regex.Pattern.compile("(?<!\\d)(\\d{3,4})(?!\\d)")
            .matcher(value == null ? "" : value);
        return year.find() ? safeYear(year.group(1)) : "";
    }

    static void applyGedcomDate(Person person, String prefix, String value) {
        DateParts parts = parseGedcomDate(value);
        if ("born".equals(prefix)) {
            person.bornDay = parts.day;
            person.bornMonth = parts.month;
            person.bornYear = parts.year;
        } else {
            person.diedDay = parts.day;
            person.diedMonth = parts.month;
            person.diedYear = parts.year;
        }
    }

    private static DateParts parseGedcomDate(String value) {
        DateParts parts = new DateParts();
        String text = value == null ? "" : value.trim().toUpperCase(Locale.US);
        Map<String, String> months = new HashMap<>();
        months.put("JAN", "01"); months.put("FEB", "02"); months.put("MAR", "03"); months.put("APR", "04");
        months.put("MAY", "05"); months.put("JUN", "06"); months.put("JUL", "07"); months.put("AUG", "08");
        months.put("SEP", "09"); months.put("OCT", "10"); months.put("NOV", "11"); months.put("DEC", "12");
        String[] tokens = text.split("\\s+");
        for (String token : tokens) {
            if (months.containsKey(token)) parts.month = months.get(token);
            else if (token.matches("\\d{4}")) parts.year = safeYear(token);
            else if (token.matches("\\d{1,2}") && parts.day.isEmpty()) parts.day = safeDatePart(token, 31);
        }
        if (parts.year.isEmpty()) parts.year = safeYear(text);
        return parts;
    }

    private static String formattedDate(Person person, boolean born) {
        String day = born ? person.bornDay : person.diedDay;
        String month = born ? person.bornMonth : person.diedMonth;
        String year = born ? person.bornYear : person.diedYear;
        if (!day.isEmpty() && !month.isEmpty() && !year.isEmpty()) return day + "." + month + "." + year;
        return year;
    }

    private static final class DateParts {
        String day = "";
        String month = "";
        String year = "";
    }

    private static final class FamilyDraft {
        final java.util.List<String> parents = new java.util.ArrayList<>();
        final java.util.List<String> children = new java.util.ArrayList<>();
        final java.util.Map<String, String> parentGenders = new java.util.LinkedHashMap<>();
    }

    private static final class GedcomLine {
        final int level;
        final String pointer;
        final String tag;
        final String value;

        GedcomLine(int level, String pointer, String tag, String value) {
            this.level = level;
            this.pointer = pointer;
            this.tag = tag;
            this.value = value;
        }

        static GedcomLine parse(String raw) {
            if (raw == null) return null;
            String line = raw.trim();
            if (line.isEmpty()) return null;
            String[] parts = line.split("\\s+", 3);
            if (parts.length < 2) return null;
            int level;
            try {
                level = Integer.parseInt(parts[0]);
            } catch (Exception ignored) {
                return null;
            }
            String pointer = "";
            String tag;
            String value = "";
            if (parts[1].startsWith("@") && parts.length >= 3) {
                pointer = parts[1];
                String[] rest = parts[2].split("\\s+", 2);
                tag = rest[0];
                if (rest.length > 1) value = rest[1];
            } else {
                tag = parts[1];
                if (parts.length > 2) value = parts[2];
            }
            return new GedcomLine(level, pointer, tag, value);
        }
    }
}
