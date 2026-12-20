package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

final class OnlineTreeConfig {
    private static final String PREFS = "androidft-online-v1";
    private static final String TOKEN = "github-token";
    private static final String INVITE_SECRET = "invite-secret";
    private static final String OAUTH_STATE = "oauth-state";
    private static final String OAUTH_VERIFIER = "oauth-verifier";

    private final SharedPreferences preferences;
    private final OnlineSecrets secrets;
    private final File baseFile;
    private final File pendingFile;
    private final File journals;
    private final java.util.function.Supplier<String> documentId;

    OnlineTreeConfig(Context context, java.util.function.Supplier<String> documentId) {
        Context app = context.getApplicationContext();
        preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        secrets = new OnlineSecrets(app);
        baseFile = new File(app.getFilesDir(), "androidft-online-base.json");
        pendingFile = new File(app.getFilesDir(), "androidft-online-pending.json");
        journals = new File(app.getFilesDir(), "androidft-online-journal");
        this.documentId = documentId;
    }

    String token() { return secrets.get(TOKEN); }
    boolean tokenTemporarilyUnavailable() { return secrets.temporarilyUnavailable(TOKEN); }
    void setToken(String value) { secrets.put(TOKEN, value); }
    String inviteSecret() { return secrets.get(INVITE_SECRET); }
    void setInviteSecret(String value) { secrets.put(INVITE_SECRET, value); }
    String oauthState() { return secrets.get(OAUTH_STATE); }
    String oauthVerifier() { return secrets.get(OAUTH_VERIFIER); }

    void setOAuthRequest(String state, String verifier) {
        secrets.put(OAUTH_STATE, state);
        secrets.put(OAUTH_VERIFIER, verifier);
    }

    void clearOAuthRequest() {
        secrets.remove(OAUTH_STATE);
        secrets.remove(OAUTH_VERIFIER);
    }

    String login() { return preferences.getString("login", ""); }
    String accountId() { return preferences.getString("accountId", ""); }
    String treeAccountId() { return preferences.getString("treeAccountId", ""); }
    String owner() { return preferences.getString("owner", ""); }
    String repo() { return preferences.getString("repo", ""); }
    String treeId() { return preferences.getString("treeId", ""); }
    String gistId() { return preferences.getString("gistId", ""); }
    String lastSha() { return preferences.getString("lastSha", ""); }
    String lastEtag() { return preferences.getString("lastEtag", ""); }
    String lastBackupHash() { return preferences.getString("lastBackupHash", ""); }
    boolean isOwner() { return preferences.getBoolean("isOwner", false); }
    boolean canEdit() { return preferences.getBoolean("canEdit", true); }
    long lastSyncAt() { return preferences.getLong("lastSyncAt", 0L); }
    long lastBackupAt() { return preferences.getLong("lastBackupAt", 0L); }
    boolean localEditPending() { return preferences.getBoolean("localEditPending", false); }
    boolean documentMatches() {
        return documentId.get().equals(preferences.getString("localDocumentId", ""))
            && !accountId().isEmpty() && accountId().equals(treeAccountId());
    }
    boolean legacyBinding() { return preferences.getString("localDocumentId", "").isEmpty(); }

    synchronized boolean bindLegacyDocument(String localJson) throws Exception {
        if (!legacyBinding()) return documentMatches();
        if (accountId().isEmpty() || !accountId().equals(treeAccountId()) || treeId().isEmpty()) return false;
        String base = readAtomic(new AtomicFile(baseFile));
        String pending = readAtomic(new AtomicFile(pendingFile));
        if (base.isEmpty() || (pending.isEmpty() ? !localJson.equals(base) : !localJson.equals(pending))) return false;
        requireCommit(preferences.edit().putString("localDocumentId", documentId.get()));
        writeBase(base);
        if (!pending.isEmpty()) writePending(pending);
        return true;
    }

    boolean signedIn() { return !token().isEmpty() && !login().isEmpty(); }
    boolean connected() { return signedIn() && !owner().isEmpty() && !repo().isEmpty(); }

    void setIdentity(String login, String accountId) {
        requireCommit(preferences.edit()
            .putString("login", safe(login))
            .putString("accountId", safe(accountId)));
    }

    void bindTreeToAccount(String accountId) {
        requireCommit(preferences.edit().putString("treeAccountId", safe(accountId)));
    }

    void setLocalEditPending(boolean pending) {
        requireCommit(preferences.edit().putBoolean("localEditPending", pending));
    }

    void setCanEdit(boolean canEdit) {
        requireCommit(preferences.edit().putBoolean("canEdit", canEdit));
    }

    synchronized void setTree(
        String owner,
        String repo,
        String treeId,
        String gistId,
        String inviteSecret,
        boolean isOwner,
        String lastSha
    ) {
        boolean sameTree = owner().equalsIgnoreCase(safe(owner)) && repo().equalsIgnoreCase(safe(repo))
            && treeId().equals(safe(treeId)) && documentMatches();
        SharedPreferences.Editor change = preferences.edit()
            .putString("owner", safe(owner))
            .putString("repo", safe(repo))
            .putString("treeId", safe(treeId))
            .putString("gistId", safe(gistId))
            .putString("lastSha", safe(lastSha))
            .putString("lastEtag", "")
            .putString("treeAccountId", accountId())
            .putString("localDocumentId", documentId.get())
            .putBoolean("isOwner", isOwner)
            .putBoolean("canEdit", isOwner)
            .putLong("lastSyncAt", System.currentTimeMillis());
        if (!sameTree) change.putBoolean("localEditPending", false);
        requireCommit(change);
        setInviteSecret(inviteSecret);
    }

    void setLastRemote(String sha, String etag) {
        requireCommit(preferences.edit()
            .putString("lastSha", safe(sha))
            .putString("lastEtag", safe(etag))
            .putLong("lastSyncAt", System.currentTimeMillis())
        );
    }

    void setLastBackup(String stateHash, long createdAt) {
        requireCommit(preferences.edit()
            .putString("lastBackupHash", safe(stateHash))
            .putLong("lastBackupAt", Math.max(0L, createdAt)));
    }

    synchronized void clearTree() {
        requireCommit(preferences.edit()
            .remove("owner")
            .remove("repo")
            .remove("treeId")
            .remove("gistId")
            .remove("lastSha")
            .remove("lastEtag")
            .remove("isOwner")
            .remove("canEdit")
            .remove("treeAccountId")
            .remove("localDocumentId")
            .remove("lastSyncAt")
            .remove("lastBackupAt")
            .remove("lastBackupHash")
            .remove("remoteMediaIds")
            .remove("localEditPending"));
        secrets.remove(INVITE_SECRET);
        // Scoped journals remain available after detaching a tree.
    }

    void signOut() {
        clearTree();
        clearOAuthRequest();
        secrets.remove(TOKEN);
        requireCommit(preferences.edit()
            .remove("login")
            .remove("accountId"));
    }

    synchronized void writeBase(String json) throws Exception {
        writeAtomic(journal("base"), json, "online.base.write");
    }

    synchronized String readBase() {
        return documentMatches() ? readAtomic(journal("base")) : "";
    }

    synchronized void writePending(String json) throws Exception {
        writeAtomic(journal("pending"), json, "online.pending.write");
    }

    synchronized String readPending() {
        return documentMatches() ? readAtomic(journal("pending")) : "";
    }

    synchronized void clearPending() {
        if (documentMatches()) journal("pending").delete();
    }

    private AtomicFile journal(String kind) {
        if (!documentMatches() || treeId().isEmpty() || accountId().isEmpty())
            throw new IllegalStateException("Дерево не привязано к локальному документу");
        if (!journals.isDirectory() && !journals.mkdirs())
            throw new IllegalStateException("Не удалось создать журнал синхронизации");
        String identity = documentId.get() + "\n" + treeAccountId() + "\n"
            + owner().toLowerCase(java.util.Locale.ROOT) + "\n" + repo().toLowerCase(java.util.Locale.ROOT) + "\n" + treeId();
        return new AtomicFile(new File(journals, java.util.UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)) + "-" + kind + ".json"));
    }

    String treeFullName() {
        return owner().isEmpty() || repo().isEmpty() ? "" : owner() + "/" + repo();
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static void requireCommit(SharedPreferences.Editor editor) {
        if (!editor.commit()) {
            throw new IllegalStateException("Не удалось сохранить состояние синхронизации");
        }
    }

    private static void writeAtomic(AtomicFile file, String json, String area) throws Exception {
        FileOutputStream output = null;
        try {
            output = file.startWrite();
            output.write((json == null ? "" : json).getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
            file.finishWrite(output);
        } catch (Exception error) {
            if (output != null) file.failWrite(output);
            DiagnosticsLogger.handled(null, area, error);
            throw error;
        }
    }

    private static String readAtomic(AtomicFile file) {
        try {
            if (!file.getBaseFile().exists()) return "";
            return new String(file.readFully(), StandardCharsets.UTF_8);
        } catch (Exception error) {
            DiagnosticsLogger.handled(null, "online.state.read", error);
            return "";
        }
    }
}
