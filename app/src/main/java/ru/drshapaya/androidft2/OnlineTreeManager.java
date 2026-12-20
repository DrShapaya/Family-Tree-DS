package ru.drshapaya.androidft2;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

final class OnlineTreeManager {
    interface Listener {
        void onRemoteTree(TreeState remote, String message);
        default void onRemoteTree(TreeState remote, String message, java.util.function.Consumer<Boolean> completion) {
            onRemoteTree(remote, message);
            completion.accept(true);
        }
        void onMediaChanged();
        void onEditingPermissionChanged(boolean canEdit);
        void onStatusChanged();
        void onMessage(String message);
    }

    interface AuthListener {
        void onCode(String code, String verificationUrl);
        void onSuccess(String login);
        void onError(String message);
    }

    interface Callback<T> {
        void onSuccess(T result);
        void onError(String message);
    }

    static final class Participant {
        final String login;
        final String avatarUrl;
        final String role;
        final boolean owner;
        final boolean canEdit;

        Participant(
            String login,
            String avatarUrl,
            String role,
            boolean owner,
            boolean canEdit
        ) {
            this.login = login;
            this.avatarUrl = avatarUrl;
            this.role = role;
            this.owner = owner;
            this.canEdit = owner || canEdit;
        }
    }

    static final class AvailableTree {
        final String owner;
        final String repo;
        final String treeId;
        final boolean ownerAccount;
        final boolean canEdit;
        final long updatedAt;

        AvailableTree(
            String owner,
            String repo,
            String treeId,
            boolean ownerAccount,
            boolean canEdit,
            long updatedAt
        ) {
            this.owner = owner == null ? "" : owner;
            this.repo = repo == null ? "" : repo;
            this.treeId = treeId == null ? "" : treeId;
            this.ownerAccount = ownerAccount;
            this.canEdit = ownerAccount || canEdit;
            this.updatedAt = Math.max(0L, updatedAt);
        }

        String fullName() {
            return owner + "/" + repo;
        }
    }

    static final class BackupInfo {
        final String path;
        final String sha;
        final long createdAt;
        final long revision;
        final int similarity;
        final String currentHash;
        final String mainSha;
        final int addedItems;
        final int removedItems;
        final int changedItems;
        final int mediaAdded;
        final int mediaRemoved;

        BackupInfo(
            String path,
            String sha,
            long createdAt,
            long revision,
            int similarity,
            String currentHash,
            String mainSha,
            int addedItems,
            int removedItems,
            int changedItems,
            int mediaAdded,
            int mediaRemoved
        ) {
            this.path = path == null ? "" : path;
            this.sha = sha == null ? "" : sha;
            this.createdAt = Math.max(0L, createdAt);
            this.revision = Math.max(1L, revision);
            this.similarity = Math.max(0, Math.min(100, similarity));
            this.currentHash = currentHash == null ? "" : currentHash;
            this.mainSha = mainSha == null ? "" : mainSha;
            this.addedItems = Math.max(0, addedItems);
            this.removedItems = Math.max(0, removedItems);
            this.changedItems = Math.max(0, changedItems);
            this.mediaAdded = Math.max(0, mediaAdded);
            this.mediaRemoved = Math.max(0, mediaRemoved);
        }
    }

    private static final String TREE_PATH = "androidft/tree.json";
    private static final String BACKUP_PATH_PREFIX = "androidft/backups";
    private static final long FOREGROUND_INTERVAL = 25_000L;
    private static final long PUSH_DEBOUNCE = 1_800L;
    private static final long BACKUP_RETENTION_MS = 30L * 24L * 3600L * 1000L;
    private static final long JOIN_TIMEOUT = 150_000L;
    private static final long AUTH_NETWORK_RECOVERY_TIMEOUT = 120_000L;
    private static final long INVITATION_WINDOW = 7L * 24L * 3600L * 1000L;
    private static final long MEDIA_MANIFEST_CACHE = 20_000L;
    private static final String OAUTH_REDIRECT_URI = "androidft://oauth/github";

    private final Context context;
    private final TreeStore store;
    private final Listener listener;
    private final OnlineTreeConfig config;
    private final GitHubApi api;
    private final ConnectivityManager connectivityManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService authWorker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "androidft-github-auth");
        thread.setPriority(Thread.NORM_PRIORITY);
        return thread;
    });
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "androidft-online");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private final AtomicBoolean foregroundWorkRunning = new AtomicBoolean(false);
    private final AtomicLong authAttempt = new AtomicLong();
    private final AtomicLong localRevision = new AtomicLong();
    private final AtomicLong localEditEpoch = new AtomicLong();
    private final Object localEditLock = new Object();
    private final AtomicLong sessionGeneration = new AtomicLong();
    private volatile Future<?> authFuture;
    private volatile boolean foregroundChecks;
    private volatile boolean closed;
    private volatile boolean dirty;
    private volatile boolean bindingUnverified;
    private volatile boolean applyingRemote;
    private volatile boolean localChangePending;
    private volatile String pendingStateJson = "";
    private volatile Set<String> pendingMediaIds = new HashSet<>();
    private volatile String status = "Локально";
    private volatile String lastError = "";
    private volatile boolean identityVerified;
    private volatile boolean mediaAuditNeeded = true;
    private long cachedReleaseId;
    private String cachedReleaseTreeId = "";
    private long cachedAssetsAt;
    private Map<String, GitHubApi.ReleaseAsset> cachedAssets = new HashMap<>();

    private final Runnable foregroundTick = new Runnable() {
        @Override public void run() {
            if (!foregroundChecks || closed) return;
            if (foregroundWorkRunning.compareAndSet(false, true)) {
                worker.execute(() -> {
                    try {
                        if (config.connected() && config.documentMatches() && !bindingUnverified && !applyingRemote && !store.recoveryRequired()) {
                            ensureIdentityVerified();
                            if (!config.connected()) return;
                            refreshEditingPermission();
                            if (config.isOwner()) processJoinRequests();
                            if (dirty) {
                                if (canEdit()) pushPending();
                                else setStatus("Только просмотр · локальные правки сохранены");
                            } else {
                                pullRemote(false);
                            }
                        }
                    } catch (Exception error) {
                        setError(error);
                    } finally {
                        foregroundWorkRunning.set(false);
                        main.post(() -> {
                            if (foregroundChecks && !closed) {
                                main.postDelayed(foregroundTick, FOREGROUND_INTERVAL);
                            }
                        });
                    }
                });
            } else {
                main.postDelayed(this, FOREGROUND_INTERVAL);
            }
        }
    };

    OnlineTreeManager(Context context, TreeStore store, Listener listener) {
        this(context, store, listener, null);
    }

    OnlineTreeManager(Context context, TreeStore store, Listener listener, GitHubApi transport) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.listener = listener;
        api = transport == null ? new GitHubApi(this.context) : transport;
        connectivityManager = (ConnectivityManager) this.context.getSystemService(
            Context.CONNECTIVITY_SERVICE);
        config = new OnlineTreeConfig(context, store::documentId);
        localChangePending = config.localEditPending();
        refreshStatus();
    }

    boolean signedIn() { return config.signedIn(); }
    boolean connected() { return config.connected(); }
    boolean hasTreeBinding() { return !config.treeFullName().isEmpty(); }
    boolean isOwner() { return config.isOwner(); }
    String login() { return config.login(); }
    String treeName() { return config.treeFullName(); }
    String status() { return status; }
    String lastError() { return lastError; }
    long lastSyncAt() { return config.lastSyncAt(); }
    boolean browserSignInAvailable() {
        return BuildConfig.GITHUB_CLIENT_ID != null
            && !BuildConfig.GITHUB_CLIENT_ID.trim().isEmpty()
            && BuildConfig.GITHUB_CLIENT_SECRET != null
            && !BuildConfig.GITHUB_CLIENT_SECRET.trim().isEmpty();
    }

    String invitationKey() {
        if (!config.isOwner() || config.gistId().isEmpty() || config.inviteSecret().isEmpty()) {
            return "";
        }
        try {
            return OnlineInviteKey.create(config.gistId(), config.inviteSecret());
        } catch (Exception ignored) {
            return "";
        }
    }

    boolean canEdit() {
        return !hasTreeBinding() || (config.connected() && config.documentMatches() && !bindingUnverified && (config.isOwner() || config.canEdit()));
    }

    void startForegroundChecks() {
        foregroundChecks = true;
        main.removeCallbacks(foregroundTick);
        main.postDelayed(foregroundTick, 900L);
    }

    void stopForegroundChecks() {
        foregroundChecks = false;
        main.removeCallbacks(foregroundTick);
    }

    void close() {
        closed = true;
        stopForegroundChecks();
        cancelSignIn();
        authWorker.shutdownNow();
        worker.shutdownNow();
    }

    String beginBrowserSignIn() throws Exception {
        if (closed) throw new IllegalStateException("Приложение закрывается");
        if (!browserSignInAvailable()) {
            throw new IllegalStateException("Быстрый вход GitHub не настроен в этой сборке");
        }
        cancelSignIn();
        String state = oauthRandom(32);
        String verifier = oauthRandom(48);
        String challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(
                verifier.getBytes(StandardCharsets.US_ASCII)),
            Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        config.setOAuthRequest(state, verifier);
        lastError = "";
        DiagnosticsLogger.breadcrumb(context, "online.auth.browser.start");
        setStatus("Открываем безопасный вход GitHub…");
        return api.browserAuthorizationUrl(
            BuildConfig.GITHUB_CLIENT_ID.trim(),
            OAUTH_REDIRECT_URI,
            state,
            challenge);
    }

    void completeBrowserSignIn(Uri callbackUri, Callback<String> callback) {
        if (closed) return;
        try {
            validateOAuthCallback(callbackUri);
        } catch (Exception error) {
            config.clearOAuthRequest();
            setError(error);
            post(() -> callback.onError(friendlyError(error)));
            return;
        }
        String expectedState = config.oauthState();
        String verifier = config.oauthVerifier();
        String returnedState = callbackUri.getQueryParameter("state");
        String code = callbackUri.getQueryParameter("code");
        String oauthError = callbackUri.getQueryParameter("error");
        if (oauthError != null && !oauthError.isEmpty()) {
            config.clearOAuthRequest();
            String description = callbackUri.getQueryParameter("error_description");
            Exception error = new IllegalStateException(
                description == null || description.trim().isEmpty()
                    ? "Вход GitHub отменён"
                    : description.trim());
            setError(error);
            post(() -> callback.onError(friendlyError(error)));
            return;
        }
        if (expectedState.isEmpty()
            || verifier.isEmpty()
            || returnedState == null
            || !secureEquals(expectedState, returnedState)
            || code == null
            || code.trim().isEmpty()) {
            config.clearOAuthRequest();
            Exception error = new IllegalStateException(
                "Запрос входа устарел или не прошёл проверку безопасности");
            setError(error);
            post(() -> callback.onError(friendlyError(error)));
            return;
        }

        Future<?> previous = authFuture;
        if (previous != null) previous.cancel(true);
        long attempt = authAttempt.incrementAndGet();
        setStatus("Завершаем вход в GitHub…");
        authFuture = authWorker.submit(() -> {
            try {
                JSONObject tokenResponse = exchangeBrowserCodeWithRetry(
                    code.trim(),
                    verifier,
                    attempt);
                String token = tokenResponse.optString("access_token", "");
                if (token.isEmpty()) {
                    throw new IllegalStateException(tokenResponse.optString(
                        "error_description",
                        tokenResponse.optString("error", "GitHub не выдал токен доступа")));
                }
                JSONObject user = currentUserWithRetry(
                    token,
                    attempt,
                    System.currentTimeMillis() + AUTH_NETWORK_RECOVERY_TIMEOUT);
                String login = user.optString("login", "");
                if (login.isEmpty()) throw new IllegalStateException("GitHub не вернул имя аккаунта");
                applyAuthenticatedUser(token, user);
                config.clearOAuthRequest();
                lastError = "";
                DiagnosticsLogger.breadcrumb(context, "online.auth.browser.success");
                refreshStatus();
                postAuth(attempt, () -> callback.onSuccess(login));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                if (!authActive(attempt)) return;
                config.clearOAuthRequest();
                String message = friendlyError(error);
                setError(error);
                postAuth(attempt, () -> callback.onError(message));
            } finally {
                if (authAttempt.get() == attempt) authFuture = null;
            }
        });
    }

    void signIn(AuthListener callback) {
        if (closed) return;
        if (BuildConfig.GITHUB_CLIENT_ID == null || BuildConfig.GITHUB_CLIENT_ID.trim().isEmpty()) {
            post(() -> callback.onError(
                "В сборке не указан GitHub Client ID. Добавьте ANDROIDFT_GITHUB_CLIENT_ID в gradle.properties."));
            return;
        }
        Future<?> previous = authFuture;
        if (previous != null) previous.cancel(true);
        long attempt = authAttempt.incrementAndGet();
        DiagnosticsLogger.breadcrumb(context, "online.auth.start");
        setStatus("Подключение к GitHub…");
        authFuture = authWorker.submit(() -> {
            try {
                JSONObject device = requestDeviceCodeWithRetry(attempt);
                if (!authActive(attempt)) return;
                String deviceCode = device.optString("device_code", "");
                String userCode = device.optString("user_code", "");
                String url = device.optString(
                    "verification_uri_complete",
                    device.optString("verification_uri", "https://github.com/login/device"));
                int intervalSeconds = Math.max(5, device.optInt("interval", 5));
                long expiresAt = System.currentTimeMillis()
                    + Math.max(60, device.optInt("expires_in", 900)) * 1000L;
                if (deviceCode.isEmpty() || userCode.isEmpty()) {
                    throw new IllegalStateException("GitHub не выдал код входа");
                }
                setStatus("Ожидаем подтверждение в GitHub…");
                DiagnosticsLogger.breadcrumb(context, "online.auth.code");
                postAuth(attempt, () -> callback.onCode(userCode, url));

                long networkFailureSince = 0L;
                while (authActive(attempt) && System.currentTimeMillis() < expiresAt) {
                    Thread.sleep(intervalSeconds * 1000L);
                    if (!authActive(attempt)) return;
                    if (!hasInternetNetwork()) {
                        if (networkFailureSince == 0L) {
                            networkFailureSince = System.currentTimeMillis();
                        }
                        if (System.currentTimeMillis() - networkFailureSince
                            >= AUTH_NETWORK_RECOVERY_TIMEOUT) {
                            throw new UnknownHostException(
                                "Android не видит активное интернет-соединение");
                        }
                        setStatus("Ожидаем восстановление интернета…");
                        continue;
                    }
                    JSONObject tokenResponse;
                    try {
                        tokenResponse = api.pollDeviceToken(
                            BuildConfig.GITHUB_CLIENT_ID.trim(),
                            deviceCode);
                    } catch (GitHubApi.ApiException apiError) {
                        if (apiError.status >= 500 && apiError.status <= 599) {
                            if (networkFailureSince == 0L) {
                                networkFailureSince = System.currentTimeMillis();
                            }
                            if (System.currentTimeMillis() - networkFailureSince
                                < AUTH_NETWORK_RECOVERY_TIMEOUT) {
                                setStatus("GitHub временно недоступен · повторяем…");
                                continue;
                            }
                        }
                        throw apiError;
                    } catch (Exception networkError) {
                        if (!isTransientNetworkError(networkError)) throw networkError;
                        if (networkFailureSince == 0L) {
                            networkFailureSince = System.currentTimeMillis();
                        }
                        if (System.currentTimeMillis() - networkFailureSince
                            >= AUTH_NETWORK_RECOVERY_TIMEOUT) {
                            throw networkError;
                        }
                        setStatus("Восстанавливаем связь с GitHub…");
                        continue;
                    }
                    networkFailureSince = 0L;
                    String token = tokenResponse.optString("access_token", "");
                    if (!token.isEmpty()) {
                        setStatus("Завершаем вход в GitHub…");
                        JSONObject user = currentUserWithRetry(
                            token,
                            attempt,
                            Math.min(
                                expiresAt,
                                System.currentTimeMillis() + AUTH_NETWORK_RECOVERY_TIMEOUT));
                        String login = user.optString("login", "");
                        if (login.isEmpty()) throw new IllegalStateException("GitHub не вернул имя аккаунта");
                        applyAuthenticatedUser(token, user);
                        lastError = "";
                        DiagnosticsLogger.breadcrumb(context, "online.auth.success");
                        refreshStatus();
                        postAuth(attempt, () -> callback.onSuccess(login));
                        return;
                    }
                    String oauthError = tokenResponse.optString("error", "");
                    if ("authorization_pending".equals(oauthError)) {
                        setStatus("Ожидаем подтверждение в GitHub…");
                        continue;
                    }
                    if ("slow_down".equals(oauthError)) {
                        intervalSeconds += 5;
                        setStatus("GitHub просит подождать подтверждение…");
                        continue;
                    }
                    if ("access_denied".equals(oauthError)) {
                        throw new IllegalStateException("Вход отменён");
                    }
                    if ("expired_token".equals(oauthError)) {
                        throw new IllegalStateException("Код входа истёк");
                    }
                    if (!oauthError.isEmpty()) {
                        throw new IllegalStateException(tokenResponse.optString(
                            "error_description",
                            oauthError));
                    }
                }
                throw new IllegalStateException("Время ожидания входа истекло");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                if (!authActive(attempt)) return;
                String message = friendlyError(error);
                setError(error);
                postAuth(attempt, () -> callback.onError(message));
            } finally {
                if (authAttempt.get() == attempt) authFuture = null;
            }
        });
    }

    void cancelSignIn() {
        authAttempt.incrementAndGet();
        Future<?> current = authFuture;
        authFuture = null;
        if (current != null) current.cancel(true);
        config.clearOAuthRequest();
        if (!closed) {
            DiagnosticsLogger.breadcrumb(context, "online.auth.cancel");
            lastError = "";
            refreshStatus();
        }
    }

    void signOut() {
        if (applyingRemote) { post(() -> listener.onMessage("Дождитесь сохранения общего дерева")); return; }
        sessionGeneration.incrementAndGet();
        config.signOut();
        dirty = false;
        bindingUnverified = false;
        localChangePending = false;
        pendingStateJson = "";
        pendingMediaIds = new HashSet<>();
        identityVerified = false;
        clearMediaCache();
        lastError = "";
        post(() -> listener.onEditingPermissionChanged(true));
        refreshStatus();
    }

    void disconnectTree() {
        if (applyingRemote) { post(() -> listener.onMessage("Дождитесь сохранения общего дерева")); return; }
        sessionGeneration.incrementAndGet();
        config.clearTree();
        dirty = false;
        bindingUnverified = false;
        localChangePending = false;
        pendingStateJson = "";
        pendingMediaIds = new HashSet<>();
        clearMediaCache();
        lastError = "";
        post(() -> listener.onEditingPermissionChanged(true));
        refreshStatus();
    }

    void createOnlineTree(TreeState currentState, Callback<String> callback) {
        if (!config.signedIn()) {
            callback.onError("Сначала войдите в GitHub");
            return;
        }
        TreeState snapshot = TreeStateCopier.copy(currentState);
        setStatus("Создаём приватное дерево…");
        long generation = sessionGeneration.get();
        worker.execute(() -> {
            String createdGistId = "";
            String operationToken = "";
            try {
                if (!sessionActive(generation)) return;
                ensureIdentityVerified();
                if (!config.signedIn()) throw new IllegalStateException("Сначала войдите в GitHub");
                operationToken = config.token();
                String treeId = UUID.randomUUID().toString();
                String repositoryName = "androidft-tree-"
                    + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                JSONObject repository = api.createPrivateRepository(operationToken, repositoryName);
                if (!sessionActive(generation)) return;
                String owner = repository.optJSONObject("owner") == null
                    ? config.login()
                    : repository.optJSONObject("owner").optString("login", config.login());
                String repo = repository.optString("name", repositoryName);

                String stateJson = serializeState(snapshot);
                syncMediaUp(referencedMedia(snapshot), owner, repo, treeId, operationToken, () -> sessionActive(generation));
                if (!sessionActive(generation)) return;
                String document = onlineDocument(treeId, stateJson, config.login(), 1L);
                GitHubApi.FileContent uploaded = api.putFile(
                    operationToken,
                    owner,
                    repo,
                    TREE_PATH,
                    document,
                    "",
                    "Создано онлайн-дерево Family Tree DS");
                if (!sessionActive(generation)) return;
                JSONObject gist = api.createInvitationGist(operationToken, treeId);
                createdGistId = gist.optString("id", "");
                if (createdGistId.isEmpty()) {
                    throw new IllegalStateException("Не создан канал приглашений");
                }
                if (!sessionActive(generation)) throw new InterruptedException();
                String secret = OnlineInviteKey.newSecret();
                config.setTree(
                    owner,
                    repo,
                    treeId,
                    createdGistId,
                    secret,
                    true,
                    uploaded.sha);
                config.writeBase(stateJson);
                config.setLastBackup(
                    OnlineTreeBackup.hashState(stateJson),
                    System.currentTimeMillis());
                config.clearPending();
                dirty = false;
                localChangePending = false;
                pendingStateJson = "";
                lastError = "";
                refreshStatus();
                String key = OnlineInviteKey.create(createdGistId, secret);
                post(() -> callback.onSuccess(key));
            } catch (Exception error) {
                if (!createdGistId.isEmpty() && !config.connected()) {
                    try {
                        api.deleteGist(operationToken, createdGistId);
                    } catch (Exception cleanupError) {
                        DiagnosticsLogger.handled(
                            context,
                            "online-create-cleanup",
                            cleanupError);
                    }
                }
                if (!sessionActive(generation)) return;
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    void discoverOnlineTrees(Callback<List<AvailableTree>> callback) {
        if (!config.signedIn()) {
            callback.onError("Сначала войдите в GitHub");
            return;
        }
        setStatus("Ищем онлайн-деревья…");
        long generation = sessionGeneration.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                ensureIdentityVerified();
                if (!sessionActive(generation) || !config.signedIn()) return;
                JSONArray repositories = api.listAccessibleRepositories(config.token());
                List<AvailableTree> result = new ArrayList<>();
                for (int i = 0; i < repositories.length(); i++) {
                    if (!sessionActive(generation)) return;
                    JSONObject repository = repositories.optJSONObject(i);
                    if (!looksLikeAndroidFtRepository(repository)) continue;
                    JSONObject repositoryOwner = repository.optJSONObject("owner");
                    String owner = repositoryOwner == null
                        ? ""
                        : repositoryOwner.optString("login", "");
                    String repo = repository.optString("name", "");
                    if (owner.isEmpty() || repo.isEmpty()) continue;
                    try {
                        GitHubApi.FileContent file = api.getFile(
                            config.token(),
                            owner,
                            repo,
                            TREE_PATH);
                        JSONObject document = new JSONObject(file.text);
                        String treeId = document.optString("treeId", "");
                        validateOnlineDocument(document, treeId);
                        if (document.optJSONObject("state") == null) continue;
                        result.add(new AvailableTree(
                            owner,
                            repo,
                            treeId,
                            config.login().equalsIgnoreCase(owner),
                            repositoryCanEdit(repository),
                            document.optLong("updatedAt", 0L)));
                    } catch (GitHubApi.ApiException unavailable) {
                        if (unavailable.status != 403 && unavailable.status != 404) {
                            throw unavailable;
                        }
                    } catch (Exception ignoredInvalidTree) {
                        if (isTransientNetworkError(ignoredInvalidTree)) {
                            throw ignoredInvalidTree;
                        }
                        DiagnosticsLogger.handled(
                            context,
                            "online-discovery-invalid",
                            ignoredInvalidTree);
                    }
                }
                lastError = "";
                refreshStatus();
                post(() -> callback.onSuccess(result));
            } catch (Exception error) {
                if (!sessionActive(generation)) return;
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    void restoreOnlineTree(AvailableTree available, Callback<Void> callback) {
        if (available == null
            || available.owner.isEmpty()
            || available.repo.isEmpty()
            || available.treeId.isEmpty()) {
            callback.onError("Онлайн-дерево не выбрано");
            return;
        }
        if (!config.signedIn()) {
            callback.onError("Сначала войдите в GitHub");
            return;
        }
        setStatus("Загружаем онлайн-дерево…");
        long generation = sessionGeneration.get();
        long expectedEdit = localEditEpoch.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                if (!store.protectCurrentVersion()) throw new IllegalStateException("Не удалось сохранить локальную версию перед подключением");
                ensureIdentityVerified();
                GitHubApi.FileContent remote = api.getFile(
                    config.token(),
                    available.owner,
                    available.repo,
                    TREE_PATH);
                JSONObject document = new JSONObject(remote.text);
                validateOnlineDocument(document, available.treeId);
                JSONObject stateJson = document.optJSONObject("state");
                if (stateJson == null) {
                    throw new IllegalStateException("Онлайн-дерево повреждено");
                }
                TreeState restored = store.parse(stateJson.toString());
                if (!sessionActive(generation) || expectedEdit != localEditEpoch.get())
                    throw new IllegalStateException("Локальное дерево изменилось. Повторите подключение.");
                String canonicalState = stateJson.toString();
                config.setTree(
                    available.owner,
                    available.repo,
                    available.treeId,
                    "",
                    "",
                    available.ownerAccount,
                    remote.sha);
                preserveExistingJournal();
                config.writeBase(canonicalState);
                config.setCanEdit(available.canEdit);
                config.setLastBackup(
                    OnlineTreeBackup.hashState(canonicalState),
                    System.currentTimeMillis());
                post(() -> listener.onEditingPermissionChanged(available.canEdit));
                config.setLastRemote(remote.sha, remote.etag);
                config.clearPending();
                config.setLocalEditPending(false);
                dirty = false;
                localChangePending = false;
                pendingStateJson = "";
                pendingMediaIds = new HashSet<>();
                mediaAuditNeeded = true;
                lastError = "";
                refreshStatus();
                deliverRemote(restored, "Онлайн-дерево восстановлено", callback);
                continueMediaRestore(
                    restored,
                    available.owner,
                    available.repo,
                    available.treeId,
                    generation);
            } catch (Exception error) {
                if (!sessionActive(generation)) return;
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    private static boolean looksLikeAndroidFtRepository(JSONObject repository) {
        if (repository == null
            || repository.optBoolean("archived", false)
            || repository.optBoolean("disabled", false)
            || !repository.optBoolean("private", false)) {
            return false;
        }
        String name = repository.optString("name", "").toLowerCase(Locale.ROOT);
        String description = repository.optString("description", "")
            .toLowerCase(Locale.ROOT);
        return name.startsWith("androidft-tree-")
            || description.contains("androidft");
    }

    private static boolean repositoryCanEdit(JSONObject repository) {
        if (repository == null) return true;
        JSONObject permissions = repository.optJSONObject("permissions");
        if (permissions == null) return false;
        return permissions.optBoolean("push", false)
            || permissions.optBoolean("admin", false)
            || permissions.optBoolean("maintain", false);
    }

    private void refreshEditingPermission() throws Exception {
        if (!config.connected() || !config.documentMatches()) return;
        boolean previous = canEdit();
        boolean current = config.isOwner() || repositoryCanEdit(api.getRepository(
            config.token(),
            config.owner(),
            config.repo()));
        if (previous != current) {
            config.setCanEdit(current);
            post(() -> listener.onEditingPermissionChanged(current));
            post(() -> listener.onMessage(
                current
                    ? "Глава разрешил редактирование дерева"
                    : "Глава включил для вас режим просмотра"));
        }
    }

    void joinTree(String invitationKey, Callback<Void> callback) {
        if (!config.signedIn()) {
            callback.onError("Сначала войдите в GitHub");
            return;
        }
        final OnlineInviteKey.Parsed parsed;
        try {
            parsed = OnlineInviteKey.parse(invitationKey);
        } catch (Exception error) {
            callback.onError(friendlyError(error));
            return;
        }
        setStatus("Отправляем запрос главе…");
        long generation = sessionGeneration.get();
        long expectedEdit = localEditEpoch.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                if (!store.protectCurrentVersion()) throw new IllegalStateException("Не удалось сохранить локальную версию перед подключением");
                ensureIdentityVerified();
                JSONObject gist = api.getGist(config.token(), parsed.gistId);
                JSONObject gistOwner = gist.optJSONObject("owner");
                String expectedOwner = gistOwner == null
                    ? ""
                    : gistOwner.optString("login", "");
                if (expectedOwner.isEmpty()) {
                    throw new IllegalStateException("Не удалось определить владельца приглашения");
                }
                String nonce = OnlineInviteKey.randomNonce();
                long requestStartedAt = System.currentTimeMillis();
                String request = OnlineInviteKey.request(
                    parsed.secret,
                    config.login(),
                    nonce);
                api.createGistComment(config.token(), parsed.gistId, request);

                long deadline = System.currentTimeMillis() + JOIN_TIMEOUT;
                while (sessionActive(generation) && System.currentTimeMillis() < deadline) {
                    JSONObject response = findJoinResponse(
                        parsed,
                        nonce,
                        expectedOwner,
                        requestStartedAt);
                    if (response != null) {
                        String owner = response.optString("owner", "");
                        String repo = response.optString("repo", "");
                        String treeId = response.optString("treeId", "");
                        acceptMatchingInvitation(owner, repo);
                        GitHubApi.FileContent remote = retryGetTree(owner, repo, deadline);
                        JSONObject document = new JSONObject(remote.text);
                        validateOnlineDocument(document, treeId);
                        JSONObject remoteStateJson = document.optJSONObject("state");
                        if (remoteStateJson == null) throw new IllegalStateException("Файл дерева повреждён");
                        TreeState remoteState = store.parse(remoteStateJson.toString());
                        if (!sessionActive(generation) || expectedEdit != localEditEpoch.get())
                            throw new IllegalStateException("Локальное дерево изменилось. Повторите подключение.");
                        config.setTree(
                            owner,
                            repo,
                            treeId,
                            parsed.gistId,
                            parsed.secret,
                            false,
                            remote.sha);
                        preserveExistingJournal();
                        config.writeBase(remoteStateJson.toString());
                        config.setCanEdit(true);
                        post(() -> listener.onEditingPermissionChanged(true));
                        config.clearPending();
                        dirty = false;
                        localChangePending = false;
                        pendingStateJson = "";
                        pendingMediaIds = new HashSet<>();
                        mediaAuditNeeded = true;
                        lastError = "";
                        refreshStatus();
                        deliverRemote(remoteState, "Онлайн-дерево подключено", callback);
                        continueMediaRestore(
                            remoteState,
                            owner,
                            repo,
                            treeId,
                            generation);
                        return;
                    }
                    Thread.sleep(4_000L);
                }
                throw new IllegalStateException(
                    "Запрос отправлен. Глава должен открыть Family Tree DS; затем повторите подключение.");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    void syncNow(Callback<Void> callback) {
        if (!config.connected()) {
            callback.onError("Онлайн-дерево не подключено");
            return;
        }
        if (applyingRemote) { callback.onError("Дождитесь сохранения общего дерева"); return; }
        if (bindingUnverified || !config.documentMatches()) {
            callback.onError("Не удалось подтвердить привязку общего дерева. Сохраните локальную копию.");
            return;
        }
        setStatus("Синхронизация…");
        long generation = sessionGeneration.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                ensureIdentityVerified();
                if (!sessionActive(generation) || !config.connected()) return;
                refreshEditingPermission();
                if (config.isOwner()) processJoinRequests();
                if (dirty) {
                    if (canEdit()) pushPending();
                    else setStatus("Только просмотр · локальные правки сохранены");
                } else {
                    pullRemote(true);
                }
                if (!sessionActive(generation)) return;
                refreshStatus();
                post(() -> callback.onSuccess(null));
            } catch (Exception error) {
                if (!sessionActive(generation)) return;
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    void listBackups(Callback<List<BackupInfo>> callback) {
        if (!config.connected()) {
            callback.onError("Онлайн-дерево не подключено");
            return;
        }
        setStatus("Ищем резервные копии…");
        long generation = sessionGeneration.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                ensureIdentityVerified();
                List<BackupInfo> backups = loadOnlineBackups(
                    new BackupTarget(config.token(), config.owner(), config.repo(), config.treeId(), config.login(), generation), false);
                if (!sessionActive(generation)) return;
                refreshStatus();
                post(() -> callback.onSuccess(backups));
            } catch (Exception error) {
                if (!sessionActive(generation)) return;
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    void restoreBackup(BackupInfo backup, Callback<Void> callback) {
        if (!config.connected() || !canEdit()) {
            callback.onError("Для восстановления нужны права на редактирование");
            return;
        }
        if (backup == null || backup.mainSha.isEmpty()) {
            callback.onError("Резервная копия повреждена");
            return;
        }
        setStatus("Загружаем резервную копию…");
        long generation = sessionGeneration.get();
        long expectedEdit = localEditEpoch.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                ensureIdentityVerified();
                refreshEditingPermission();
                if (!canEdit() || dirty || localChangePending || !sessionActive(generation))
                    throw new IllegalStateException("Сначала завершите синхронизацию локальных изменений");
                String token = config.token(), owner = config.owner(), repo = config.repo(), treeId = config.treeId();
                GitHubApi.FileContent current = api.getFile(
                    token,
                    owner,
                    repo,
                    TREE_PATH);
                JSONObject currentDocument = new JSONObject(current.text);
                validateOnlineDocument(currentDocument, treeId);
                if (!current.sha.equals(config.lastSha()))
                    throw new IllegalStateException("Общее дерево изменилось. Сначала синхронизируйте его.");
                TreeState currentState = store.parse(currentDocument.getJSONObject("state").toString());
                syncMediaDown(currentState, owner, repo, treeId);
                if (!store.protectVersion(currentState))
                    throw new IllegalStateException("Не удалось сохранить версию перед восстановлением");
                String documentText = api.getBlobText(
                    token,
                    owner,
                    repo,
                    backup.mainSha);
                JSONObject document = new JSONObject(documentText);
                validateOnlineDocument(document, treeId);
                JSONObject stateJson = document.optJSONObject("state");
                if (stateJson == null) throw new IllegalStateException("Резервная копия повреждена");
                TreeState restored = store.parse(stateJson.toString());
                String restoredState = stateJson.toString();
                syncMediaDown(restored, owner, repo, treeId);
                for (String id : referencedMedia(restored)) {
                    if (!store.mediaStore().validContent(id)) throw new IllegalStateException("В резервной копии отсутствует или повреждён медиафайл");
                }
                refreshEditingPermission();
                if (!sessionActive(generation) || !canEdit() || expectedEdit != localEditEpoch.get())
                    throw new IllegalStateException("Дерево изменилось. Повторите восстановление.");
                String restoredDocument = onlineDocument(
                    treeId,
                    restoredState,
                    config.login(),
                    Math.max(backup.revision, new JSONObject(current.text).optLong("revision", 0L)) + 1L);
                GitHubApi.FileContent uploaded = api.putFile(
                    token,
                    owner,
                    repo,
                    TREE_PATH,
                    restoredDocument,
                    current.sha,
                    "Восстановлен онлайн-бэкап Family Tree DS");
                if (!sessionActive(generation) || expectedEdit != localEditEpoch.get()) return;
                config.writeBase(restoredState);
                config.setLastRemote(uploaded.sha, uploaded.etag);
                config.setLastBackup(
                    OnlineTreeBackup.hashState(restoredState),
                    System.currentTimeMillis());
                config.clearPending();
                config.setLocalEditPending(false);
                pendingStateJson = "";
                pendingMediaIds = new HashSet<>();
                dirty = false;
                localChangePending = false;
                mediaAuditNeeded = true;
                lastError = "";
                refreshStatus();
                deliverRemote(restored, "Онлайн-бэкап восстановлен", callback);
            } catch (Exception error) {
                if (!sessionActive(generation)) return;
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    void downloadBackupCopy(BackupInfo backup, Callback<TreeState> callback) {
        if (!config.connected() || backup == null || backup.mainSha.isEmpty()) {
            callback.onError("Резервная копия недоступна");
            return;
        }
        long generation = sessionGeneration.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                ensureIdentityVerified();
                String owner = config.owner(), repo = config.repo(), treeId = config.treeId();
                String token = config.token();
                JSONObject document = new JSONObject(api.getBlobText(token, owner, repo, backup.mainSha));
                validateOnlineDocument(document, treeId);
                TreeState copy = store.parse(document.getJSONObject("state").toString());
                if (!sessionActive(generation)) return;
                syncMediaDown(copy, owner, repo, treeId);
                if (!sessionActive(generation)) return;
                for (String id : referencedMedia(copy)) if (!store.mediaStore().validContent(id))
                    throw new IllegalStateException("В резервной копии отсутствует или повреждён медиафайл");
                post(() -> { if (sessionActive(generation)) callback.onSuccess(copy); });
            } catch (Exception error) {
                post(() -> { if (sessionActive(generation)) callback.onError(friendlyError(error)); });
            }
        });
    }

    void rotateInvitation(Callback<String> callback) {
        if (!config.connected() || !config.isOwner()) {
            callback.onError("Только глава дерева может менять ключ");
            return;
        }
        setStatus("Меняем ключ…");
        long generation = sessionGeneration.get();
        worker.execute(() -> {
            try {
                if (!sessionActive(generation)) return;
                ensureIdentityVerified();
                String oldGist = config.gistId();
                JSONObject gist = api.createInvitationGist(config.token(), config.treeId());
                String gistId = gist.optString("id", "");
                String secret = OnlineInviteKey.newSecret();
                if (!sessionActive(generation)) return;
                config.setTree(
                    config.owner(),
                    config.repo(),
                    config.treeId(),
                    gistId,
                    secret,
                    true,
                    config.lastSha());
                if (!oldGist.isEmpty()) {
                    try {
                        api.deleteGist(config.token(), oldGist);
                    } catch (Exception ignored) {
                    }
                }
                String key = OnlineInviteKey.create(gistId, secret);
                refreshStatus();
                post(() -> callback.onSuccess(key));
            } catch (Exception error) {
                String message = friendlyError(error);
                setError(error);
                post(() -> callback.onError(message));
            }
        });
    }

    void loadParticipants(Callback<List<Participant>> callback) {
        if (!config.connected() || !config.isOwner()) {
            callback.onError("Управление участниками доступно только главе");
            return;
        }
        worker.execute(() -> {
            try {
                ensureIdentityVerified();
                JSONArray source = api.listCollaborators(
                    config.token(),
                    config.owner(),
                    config.repo());
                List<Participant> result = new ArrayList<>();
                boolean hasOwner = false;
                for (int i = 0; i < source.length(); i++) {
                    JSONObject item = source.optJSONObject(i);
                    if (item == null) continue;
                    String login = item.optString("login", "");
                    boolean owner = login.equalsIgnoreCase(config.owner());
                    JSONObject permissions = item.optJSONObject("permissions");
                    boolean canEdit = owner
                        || (permissions != null
                            && (permissions.optBoolean("push", false)
                                || permissions.optBoolean("admin", false)
                                || permissions.optBoolean("maintain", false)))
                        || "write".equalsIgnoreCase(item.optString("role_name", ""))
                        || "admin".equalsIgnoreCase(item.optString("role_name", ""));
                    hasOwner |= owner;
                    result.add(new Participant(
                        login,
                        item.optString("avatar_url", ""),
                        item.optString("role_name", owner ? "owner" : "write"),
                        owner,
                        canEdit));
                }
                if (!hasOwner) {
                    result.add(0, new Participant(
                        config.owner(),
                        "",
                        "owner",
                        true,
                        true));
                }
                post(() -> callback.onSuccess(result));
            } catch (Exception error) {
                post(() -> callback.onError(friendlyError(error)));
            }
        });
    }

    void setParticipantEditing(
        String username,
        boolean canEdit,
        Callback<Void> callback
    ) {
        if (!config.connected() || !config.isOwner()) {
            callback.onError("Только глава дерева может менять права участников");
            return;
        }
        if (username == null
            || username.equalsIgnoreCase(config.owner())
            || !username.matches("[A-Za-z0-9-]{1,39}")) {
            callback.onError("Права этого участника изменить нельзя");
            return;
        }
        worker.execute(() -> {
            try {
                ensureIdentityVerified();
                api.setCollaboratorPermission(
                    config.token(),
                    config.owner(),
                    config.repo(),
                    username,
                    canEdit);
                post(() -> callback.onSuccess(null));
            } catch (Exception error) {
                post(() -> callback.onError(friendlyError(error)));
            }
        });
    }

    void removeParticipant(String username, Callback<Void> callback) {
        if (!config.connected() || !config.isOwner()) {
            callback.onError("Только глава дерева может удалять участников");
            return;
        }
        if (username == null
            || username.equalsIgnoreCase(config.owner())
            || !username.matches("[A-Za-z0-9-]{1,39}")) {
            callback.onError("Этого участника нельзя удалить");
            return;
        }
        worker.execute(() -> {
            try {
                ensureIdentityVerified();
                api.removeCollaborator(
                    config.token(),
                    config.owner(),
                    config.repo(),
                    username);
                post(() -> callback.onSuccess(null));
            } catch (Exception error) {
                post(() -> callback.onError(friendlyError(error)));
            }
        });
    }

    void leaveTree(Callback<Void> callback) {
        if (!config.connected() || config.isOwner()) {
            callback.onError("Глава не может покинуть собственный репозиторий");
            return;
        }
        worker.execute(() -> {
            try {
                ensureIdentityVerified();
                api.removeCollaborator(
                    config.token(),
                    config.owner(),
                    config.repo(),
                    config.login());
                config.clearTree();
                dirty = false;
                localChangePending = false;
                pendingStateJson = "";
                lastError = "";
                post(() -> listener.onEditingPermissionChanged(true));
                refreshStatus();
                post(() -> callback.onSuccess(null));
            } catch (Exception error) {
                post(() -> callback.onError(friendlyError(error)));
            }
        });
    }

    void onLocalTreeSaved(TreeState snapshot) {
        if (snapshot == null || !config.connected() || !canEdit() || closed) return;
        if (snapshot.localEditEpoch != localEditEpoch.get()) return;
        long revision = localRevision.incrementAndGet();
        long generation = sessionGeneration.get();
        TreeState copy = TreeStateCopier.copy(snapshot);
        worker.execute(() -> {
            try {
                if (!sessionActive(generation) || !config.documentMatches() || copy.localEditEpoch != localEditEpoch.get()) return;
                String json = serializeState(copy);
                Set<String> mediaIds = referencedMedia(copy);
                String base = config.readBase();
                boolean unchanged = !base.isEmpty() && sameJson(base, json);
                if (!sessionActive(generation) || copy.localEditEpoch != localEditEpoch.get()) return;
                // Large JSON writes stay outside the lock used by UI edit notifications.
                if (!unchanged) config.writePending(json);
                synchronized (localEditLock) {
                    if (!sessionActive(generation) || copy.localEditEpoch != localEditEpoch.get()) return;
                    if (unchanged) {
                        config.clearPending();
                        config.setLocalEditPending(false);
                        localChangePending = false;
                        dirty = false;
                        pendingStateJson = "";
                        pendingMediaIds = new HashSet<>();
                        refreshStatus();
                        return;
                    }
                    config.setLocalEditPending(false);
                    localChangePending = false;
                    pendingStateJson = json;
                    pendingMediaIds = mediaIds;
                    dirty = true;
                    setStatus("Ожидает синхронизации");
                }
                worker.schedule(() -> {
                    if (!closed && revision == localRevision.get() && dirty) {
                        try {
                            pushPending();
                        } catch (Exception error) {
                            setError(error);
                        }
                    }
                }, PUSH_DEBOUNCE, TimeUnit.MILLISECONDS);
            } catch (Exception error) {
                setError(error);
            }
        });
    }

    long markLocalTreeChanged() {
        synchronized (localEditLock) {
            long epoch = localEditEpoch.incrementAndGet();
            if (!config.connected() || closed) return epoch;
            try {
                config.setLocalEditPending(true);
                localChangePending = true;
                setStatus("Ожидает сохранения");
            } catch (Exception error) { setError(error); }
            return epoch;
        }
    }

    void reconcileLocalTree(TreeState snapshot) {
        if (snapshot == null || !config.connected() || closed || store.recoveryRequired()) return;
        TreeState copy = TreeStateCopier.copy(snapshot);
        long generation = sessionGeneration.get();
        worker.execute(() -> {
            try {
                String local = serializeState(copy);
                if (!sessionActive(generation)) return;
                if (config.legacyBinding() && !config.bindLegacyDocument(local)) {
                    bindingUnverified = true;
                    throw new IllegalStateException("Не удалось подтвердить привязку общего дерева. Сохраните локальную копию.");
                }
                if (!canEdit() || !config.documentMatches()) return;
                post(() -> listener.onEditingPermissionChanged(canEdit()));
                String base = config.readBase();
                String pending = config.readPending();
                boolean hasLocalJournal = config.localEditPending() || !pending.isEmpty();
                boolean unchanged = !base.isEmpty() && sameJson(local, base);
                if (base.isEmpty() || (!unchanged && !hasLocalJournal)
                    || (unchanged && !pending.isEmpty() && !sameJson(local, pending))) {
                    bindingUnverified = true;
                    post(() -> listener.onEditingPermissionChanged(false));
                    throw new OnlineTreeMerge.Conflict();
                }
                boolean keepLocal = hasLocalJournal;
                Set<String> mediaIds = keepLocal ? referencedMedia(copy) : new HashSet<>();
                TreeState accepted = !unchanged && !keepLocal ? store.parse(base) : null;
                if (!sessionActive(generation) || copy.localEditEpoch != localEditEpoch.get()) return;
                if (!unchanged && keepLocal) config.writePending(local);
                synchronized (localEditLock) {
                    if (copy.localEditEpoch != localEditEpoch.get()) return;
                    if (unchanged) {
                        config.clearPending();
                        config.setLocalEditPending(false);
                        pendingStateJson = "";
                        pendingMediaIds = new HashSet<>();
                        dirty = false;
                        localChangePending = false;
                    } else if (keepLocal) {
                        config.setLocalEditPending(false);
                        pendingStateJson = local;
                        pendingMediaIds = mediaIds;
                        dirty = true;
                        localChangePending = false;
                    } else {
                        pendingStateJson = "";
                        pendingMediaIds = new HashSet<>();
                        dirty = false;
                        localChangePending = false;
                        acceptRemote(accepted, "Восстановлено принятое онлайн-дерево",
                            sessionGeneration.get(), copy.localEditEpoch, () -> {});
                    }
                }
                refreshStatus();
            } catch (Exception error) {
                setError(error);
            }
        });
    }

    private void processJoinRequests() throws Exception {
        if (!config.isOwner() || config.gistId().isEmpty() || config.inviteSecret().isEmpty()) return;
        JSONArray comments = api.listGistComments(
            config.token(),
            config.gistId(),
            System.currentTimeMillis() - INVITATION_WINDOW);
        Set<String> answered = new HashSet<>();
        for (int i = 0; i < comments.length(); i++) {
            JSONObject item = comments.optJSONObject(i);
            if (item == null) continue;
            JSONObject responseAuthor = item.optJSONObject("user");
            String responseLogin = responseAuthor == null
                ? ""
                : responseAuthor.optString("login", "");
            if (!config.owner().equalsIgnoreCase(responseLogin)) continue;
            JSONObject response;
            try {
                response = OnlineInviteKey.readResponse(
                    config.inviteSecret(),
                    item.optString("body", ""));
            } catch (Exception ignored) {
                response = null;
            }
            if (response != null) answered.add(response.optString("nonce", ""));
        }

        int accepted = 0;
        for (int i = 0; i < comments.length(); i++) {
            JSONObject item = comments.optJSONObject(i);
            if (item == null) continue;
            JSONObject request;
            try {
                request = OnlineInviteKey.readRequest(
                    config.inviteSecret(),
                    item.optString("body", ""));
            } catch (Exception ignored) {
                request = null;
            }
            if (request == null) continue;
            String nonce = request.optString("nonce", "");
            if (nonce.isEmpty() || answered.contains(nonce)) continue;
            long createdAt = request.optLong("createdAt", 0L);
            if (createdAt <= 0L
                || Math.abs(System.currentTimeMillis() - createdAt) > INVITATION_WINDOW) {
                continue;
            }
            JSONObject user = item.optJSONObject("user");
            String author = user == null ? "" : user.optString("login", "");
            String claimed = request.optString("login", "");
            if (!author.equalsIgnoreCase(claimed)
                || !author.matches("[A-Za-z0-9-]{1,39}")
                || author.equalsIgnoreCase(config.owner())) {
                continue;
            }
            api.addCollaborator(config.token(), config.owner(), config.repo(), author);
            String responseBody = OnlineInviteKey.response(
                config.inviteSecret(),
                author,
                nonce,
                config.owner(),
                config.repo(),
                config.treeId());
            api.createGistComment(config.token(), config.gistId(), responseBody);
            answered.add(nonce);
            accepted++;
        }
        if (accepted > 0) {
            int count = accepted;
            post(() -> listener.onMessage(
                count == 1 ? "Подключён новый участник" : "Подключено участников: " + count));
        }
    }

    private JSONObject findJoinResponse(
        OnlineInviteKey.Parsed parsed,
        String nonce,
        String expectedOwner,
        long requestStartedAt
    ) throws Exception {
        JSONArray comments = api.listGistComments(
            config.token(),
            parsed.gistId,
            Math.max(0L, requestStartedAt - 60_000L));
        for (int i = comments.length() - 1; i >= 0; i--) {
            JSONObject item = comments.optJSONObject(i);
            if (item == null) continue;
            JSONObject author = item.optJSONObject("user");
            String authorLogin = author == null ? "" : author.optString("login", "");
            if (!expectedOwner.equalsIgnoreCase(authorLogin)) continue;
            JSONObject response;
            try {
                response = OnlineInviteKey.readResponse(
                    parsed.secret,
                    item.optString("body", ""));
            } catch (Exception ignored) {
                response = null;
            }
            if (response == null) continue;
            if (nonce.equals(response.optString("nonce", ""))
                && config.login().equalsIgnoreCase(response.optString("login", ""))) {
                return response;
            }
        }
        return null;
    }

    private void acceptMatchingInvitation(String owner, String repo) throws Exception {
        JSONArray invitations = api.listMyRepositoryInvitations(config.token());
        String expected = owner + "/" + repo;
        for (int i = 0; i < invitations.length(); i++) {
            JSONObject item = invitations.optJSONObject(i);
            if (item == null) continue;
            JSONObject repository = item.optJSONObject("repository");
            if (repository != null
                && expected.equalsIgnoreCase(repository.optString("full_name", ""))) {
                api.acceptRepositoryInvitation(config.token(), item.optLong("id", 0L));
                return;
            }
        }
    }

    private GitHubApi.FileContent retryGetTree(
        String owner,
        String repo,
        long deadline
    ) throws Exception {
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                return api.getFile(config.token(), owner, repo, TREE_PATH);
            } catch (GitHubApi.ApiException error) {
                last = error;
                if (error.status != 403 && error.status != 404 && error.status != 409) throw error;
            }
            Thread.sleep(2_000L);
        }
        throw last == null ? new IllegalStateException("Дерево пока недоступно") : last;
    }

    private void pushPending() throws Exception {
        if (!config.connected() || !dirty || localChangePending) return;
        long expectedEdit = localEditEpoch.get();
        long generation = sessionGeneration.get();
        ensureIdentityVerified();
        if (!sessionActive(generation) || !config.connected()) return;
        refreshEditingPermission();
        if (!canEdit()) return;
        String owner = config.owner(), repo = config.repo(), treeId = config.treeId();
        String token = config.token(), login = config.login();
        String local = pendingStateJson;
        if (local == null || local.isEmpty()) return;
        setStatus("Синхронизация…");
        for (int attempt = 0; attempt < 4; attempt++) {
            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get() || !canEdit()) return;
            GitHubApi.FileContent remoteFile = api.getFile(
                token,
                owner,
                repo,
                TREE_PATH);
            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get()) return;
            JSONObject remoteDocument = new JSONObject(remoteFile.text);
            validateOnlineDocument(remoteDocument, treeId);
            JSONObject remoteObject = remoteDocument.optJSONObject("state");
            if (remoteObject == null) throw new IllegalStateException("Онлайн-дерево повреждено");
            TreeStore.requireSupportedVersion(remoteObject);
            String remote = remoteObject.toString();
            String merged = local;
            String base = config.readBase();
            if (base.isEmpty() && !sameJson(remote, local)) throw new OnlineTreeMerge.Conflict();
            long revision = remoteDocument.optLong("revision", 0L) + 1L;
            if (!base.isEmpty() && !sameJson(remote, base)) {
                merged = OnlineTreeMerge.merge(
                    new JSONObject(base),
                    new JSONObject(local),
                    new JSONObject(remote)).toString();
            }
            OnlineTreeMerge.validateNewRelationships(remoteObject, new JSONObject(merged));
            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get() || !canEdit()) return;
            refreshEditingPermission();
            if (!canEdit() || !sessionActive(generation)) return;
            syncMediaUp(referencedMedia(store.parse(merged)), owner, repo, treeId, token,
                () -> sessionActive(generation) && expectedEdit == localEditEpoch.get() && canEdit());
            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get() || !canEdit()) return;
            refreshEditingPermission();
            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get() || !canEdit()) return;
            String document = onlineDocument(
                treeId,
                merged,
                login,
                revision);
            try {
                GitHubApi.FileContent uploaded = api.putFile(
                    token,
                    owner,
                    repo,
                    TREE_PATH,
                    document,
                    remoteFile.sha,
                    "Синхронизация Family Tree DS");
                if (generation != sessionGeneration.get() || !config.connected()) return;
                maybeStoreOnlineBackup(base, merged, revision, uploaded.sha,
                    new BackupTarget(token, owner, repo, treeId, login, generation));
                String acceptedJson = merged;
                TreeState mergedState = sameJson(local, merged) ? null : store.parse(merged);
                acceptRemote(mergedState, "Изменения объединены", generation, expectedEdit, () -> {
                    config.writeBase(acceptedJson);
                    config.setLastRemote(uploaded.sha, uploaded.etag);
                    synchronized (localEditLock) {
                        if (expectedEdit == localEditEpoch.get()) {
                            config.clearPending(); config.setLocalEditPending(false);
                            pendingStateJson = ""; pendingMediaIds = new HashSet<>(); dirty = false;
                        }
                    }
                    lastError = ""; refreshStatus();
                });
                return;
            } catch (GitHubApi.ApiException conflict) {
                if (conflict.status != 409 || attempt >= 3) throw conflict;
            }
        }
    }

    private void maybeStoreOnlineBackup(
        String previousState,
        String currentState,
        long revision,
        String mainSha, BackupTarget target
    ) {
        try {
            if (!backupTargetActive(target) || !canEdit()) throw new InterruptedException();
            JSONObject backup = OnlineTreeBackup.create(
                target.treeId,
                previousState,
                currentState,
                revision,
                mainSha,
                target.login);
            long now = System.currentTimeMillis();
            if (!OnlineTreeBackup.shouldStore(
                backup,
                config.lastBackupAt(),
                config.lastBackupHash(),
                now)) {
                return;
            }
            setStatus("Создаём резервную дельту…");
            writeOnlineBackupWithRetry(backup, revision, now, target);
            if (!backupTargetActive(target)) return;
            config.setLastBackup(backup.optString("currentHash", ""), now);
            loadOnlineBackups(target, true);
        } catch (Exception error) {
            DiagnosticsLogger.handled(context, "online-backup", error);
        }
    }

    private static final class BackupTarget {
        final String token, owner, repo, treeId, login;
        final long generation;
        BackupTarget(String token, String owner, String repo, String treeId, String login, long generation) {
            this.token = token; this.owner = owner; this.repo = repo; this.treeId = treeId;
            this.login = login; this.generation = generation;
        }
    }

    private boolean backupTargetActive(BackupTarget target) {
        return sessionActive(target.generation) && config.documentMatches()
            && target.treeId.equals(config.treeId()) && target.owner.equals(config.owner())
            && target.repo.equals(config.repo()) && !store.recoveryRequired();
    }

    private void writeOnlineBackupWithRetry(JSONObject backup, long revision, long createdAt, BackupTarget target)
        throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!backupTargetActive(target) || !canEdit()) throw new InterruptedException();
            try {
                api.putFile(
                    target.token,
                    target.owner,
                    target.repo,
                    backupPath(revision, createdAt, attempt),
                    backup.toString(2),
                    "",
                    "Резервная дельта Family Tree DS");
                return;
            } catch (GitHubApi.ApiException apiError) {
                last = apiError;
                if (apiError.status != 409 && apiError.status != 422) throw apiError;
            }
        }
        if (last != null) throw last;
    }

    private static String backupPath(long revision, long createdAt, int suffix) {
        String stamp = new SimpleDateFormat("yyyy/MM/dd/HHmmss-SSS", Locale.US)
            .format(new Date(Math.max(0L, createdAt)));
        return BACKUP_PATH_PREFIX
            + "/"
            + stamp
            + "-rev-"
            + Math.max(1L, revision)
            + (suffix <= 0 ? "" : "-" + suffix)
            + ".json";
    }

    private List<BackupInfo> loadOnlineBackups(BackupTarget target, boolean prune) throws Exception {
        List<GitHubApi.ContentItem> files = new ArrayList<>();
        collectBackupFiles(BACKUP_PATH_PREFIX, files, 0, target);
        List<BackupInfo> result = new ArrayList<>();
        for (GitHubApi.ContentItem file : files) {
            if (!backupTargetActive(target)) throw new InterruptedException();
            if (!file.path.endsWith(".json")) continue;
            try {
                GitHubApi.FileContent content = api.getFile(
                    target.token,
                    target.owner,
                    target.repo,
                    file.path);
                BackupInfo info = backupInfo(file.path, content.sha.isEmpty() ? file.sha : content.sha, content.text, target.treeId);
                if (info != null) result.add(info);
            } catch (Exception error) {
                if (isTransientNetworkError(error)) throw error;
                DiagnosticsLogger.handled(context, "online-backup-read", error);
            }
        }
        Collections.sort(result, (a, b) -> Long.compare(b.createdAt, a.createdAt));
        return prune ? pruneBackupList(result, target) : result;
    }

    private List<BackupInfo> pruneBackupList(List<BackupInfo> backups, BackupTarget target) {
        List<BackupInfo> kept = new ArrayList<>();
        Set<String> hashes = new HashSet<>();
        long cutoff = System.currentTimeMillis() - BACKUP_RETENTION_MS;
        for (BackupInfo backup : backups) {
            boolean expired = backup.createdAt > 0L && backup.createdAt < cutoff;
            boolean duplicate = !backup.currentHash.isEmpty() && !hashes.add(backup.currentHash);
            if ((expired || duplicate) && backupTargetActive(target) && canEdit()) {
                deleteBackupQuietly(backup, target);
            } else {
                kept.add(backup);
            }
        }
        return kept;
    }

    private void collectBackupFiles(
        String directory,
        List<GitHubApi.ContentItem> output,
        int depth, BackupTarget target
    ) throws Exception {
        if (!backupTargetActive(target)) throw new InterruptedException();
        if (depth > 5) return;
        List<GitHubApi.ContentItem> items;
        try {
            items = api.listDirectory(
                target.token,
                target.owner,
                target.repo,
                directory);
        } catch (GitHubApi.ApiException missing) {
            if (missing.status == 404) return;
            throw missing;
        }
        for (GitHubApi.ContentItem item : items) {
            if ("dir".equals(item.type)) {
                collectBackupFiles(item.path, output, depth + 1, target);
            } else if ("file".equals(item.type) && item.path.endsWith(".json")) {
                output.add(item);
            }
        }
    }

    private BackupInfo backupInfo(String path, String sha, String text, String treeId) throws Exception {
        JSONObject backup = new JSONObject(text == null ? "{}" : text);
        if (!"ru.drshapaya.androidft.online-backup".equals(backup.optString("format", ""))
            || backup.optInt("protocol", 0) != 1
            || !treeId.equals(backup.optString("treeId", ""))) {
            return null;
        }
        JSONObject summary = backup.optJSONObject("summary");
        JSONObject media = backup.optJSONObject("media");
        return new BackupInfo(
            path,
            sha,
            backup.optLong("createdAt", 0L),
            backup.optLong("revision", 1L),
            backup.optInt("similarity", 0),
            backup.optString("currentHash", ""),
            backup.optString("mainSha", ""),
            summary == null ? 0 : summary.optInt("addedItems", 0),
            summary == null ? 0 : summary.optInt("removedItems", 0),
            summary == null ? 0 : summary.optInt("changedItems", 0),
            arrayLength(media, "added"),
            arrayLength(media, "removed"));
    }

    private void deleteBackupQuietly(BackupInfo backup, BackupTarget target) {
        if (backup == null || backup.path.isEmpty() || backup.sha.isEmpty()) return;
        try {
            api.deleteFile(
                target.token,
                target.owner,
                target.repo,
                backup.path,
                backup.sha,
                "Очистка резервных дельт Family Tree DS");
        } catch (Exception error) {
            DiagnosticsLogger.handled(context, "online-backup-delete", error);
        }
    }

    private static int arrayLength(JSONObject object, String key) {
        JSONArray array = object == null ? null : object.optJSONArray(key);
        return array == null ? 0 : array.length();
    }

    private void pullRemote(boolean announce) throws Exception {
        long expectedEdit = localEditEpoch.get();
        if (!config.connected() || !config.documentMatches() || bindingUnverified || store.recoveryRequired()) return;
        ensureIdentityVerified();
        if (!config.connected()) return;
        long generation = sessionGeneration.get();
        if (localChangePending) {
            setStatus("Ожидает сохранения");
            return;
        }
        setStatus("Проверяем изменения…");
        boolean conditional = !mediaAuditNeeded
            && lastError.isEmpty()
            && !config.lastEtag().isEmpty();
        GitHubApi.FileContent remoteFile = conditional
            ? api.getFileIfChanged(
                config.token(),
                config.owner(),
                config.repo(),
                TREE_PATH,
                config.lastEtag())
            : api.getFile(
                config.token(),
                config.owner(),
                config.repo(),
                TREE_PATH);
        if (remoteFile.notModified) {
            lastError = "";
            refreshStatus();
            return;
        }
        JSONObject document = new JSONObject(remoteFile.text);
        validateOnlineDocument(document, config.treeId());
        JSONObject remoteState = document.optJSONObject("state");
        if (remoteState == null) throw new IllegalStateException("Онлайн-дерево повреждено");
        String remoteJson = remoteState.toString();
        TreeState parsed = store.parse(remoteJson);
        Set<String> mediaIds = referencedMedia(parsed);
        boolean treeChanged = !remoteFile.sha.equals(config.lastSha());
        if (treeChanged) cachedAssetsAt = 0L;
        if (treeChanged || mediaAuditNeeded) {
            syncMediaDown(parsed, config.owner(), config.repo(), config.treeId());
            mediaAuditNeeded = false;
        }
        if (!treeChanged) {
            if (!remoteFile.etag.isEmpty()) {
                config.setLastRemote(remoteFile.sha, remoteFile.etag);
            }
            lastError = "";
            refreshStatus();
            return;
        }
        if (!sessionActive(generation)) return;
        acceptRemote(parsed, announce ? "Дерево синхронизировано" : "Получены изменения дерева",
            generation, expectedEdit, () -> {
                config.writeBase(remoteJson);
                config.setLastRemote(remoteFile.sha, remoteFile.etag);
                synchronized (localEditLock) {
                    if (expectedEdit == localEditEpoch.get()) {
                        config.clearPending(); config.setLocalEditPending(false);
                    }
                }
                lastError = ""; refreshStatus();
            });
    }

    private void syncMediaUp(
        Set<String> mediaIds, String owner, String repo, String treeId, String token,
        java.util.function.BooleanSupplier active
    ) throws Exception {
        if (mediaIds == null || mediaIds.isEmpty()) return;
        if (!active.getAsBoolean()) return;
        setStatus("Отправляем медиа…");
        long releaseId = ensureMediaRelease(owner, repo, treeId, token, active);
        if (!active.getAsBoolean()) return;
        Map<String, GitHubApi.ReleaseAsset> remoteAssets =
            releaseAssets(owner, repo, releaseId, token);
        int uploadTotal = 0;
        for (String mediaId : mediaIds) {
            File candidate = store.mediaStore().file(mediaId);
            if (candidate != null
                && candidate.isFile()
                && !remoteAssets.containsKey(mediaId)) {
                uploadTotal++;
            }
        }
        int uploadIndex = 0;
        for (String mediaId : mediaIds) {
            if (!active.getAsBoolean()) return;
            File file = store.mediaStore().file(mediaId);
            GitHubApi.ReleaseAsset existing = remoteAssets.get(mediaId);
            if (file == null || !file.isFile()) {
                if (existing == null) throw new IllegalStateException("Отсутствует вложение общего дерева");
                continue;
            }
            if (assetMatches(existing, file)) {
                continue;
            }
            if (existing != null) {
                if (!active.getAsBoolean()) return;
                throw new IllegalStateException("Медиафайл в общем дереве требует проверки");
            }
            if (!active.getAsBoolean()) return;
            if (!store.mediaStore().validContent(mediaId)) throw new IllegalStateException("Повреждён локальный медиафайл");
            uploadIndex++;
            GitHubApi.ReleaseAsset uploaded = uploadMediaWithRetry(
                owner,
                repo,
                releaseId,
                mediaId,
                file,
                uploadIndex,
                uploadTotal, token, active);
            remoteAssets.put(mediaId, uploaded);
            cachedAssets.put(mediaId, uploaded);
        }
    }

    private GitHubApi.ReleaseAsset uploadMediaWithRetry(
        String owner,
        String repo,
        long releaseId,
        String mediaId,
        File file,
        int index,
        int total, String token, java.util.function.BooleanSupplier active
    ) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (!active.getAsBoolean()) throw new InterruptedException();
            if (!repositoryCanEdit(api.getRepository(token, owner, repo))) throw new IllegalStateException("Нет права записи в общее дерево");
            if (!active.getAsBoolean()) throw new InterruptedException();
            setStatus(
                "Отправляем медиа " + index + " из " + total
                    + (attempt == 1 ? "…" : " · попытка " + attempt + " из 3"));
            try {
                GitHubApi.ReleaseAsset uploaded = api.uploadReleaseAsset(
                    token,
                    owner,
                    repo,
                    releaseId,
                    mediaId,
                    mimeFromName(mediaId),
                    file);
                if (!assetMatches(uploaded, file)) {
                    throw new IllegalStateException(
                        "GitHub не подтвердил загрузку медиафайла");
                }
                return uploaded;
            } catch (Exception error) {
                if (!active.getAsBoolean()) throw new InterruptedException();
                last = error;
                cachedAssetsAt = 0L;
                GitHubApi.ReleaseAsset remote = null;
                try {
                    Map<String, GitHubApi.ReleaseAsset> refreshed =
                        releaseAssets(owner, repo, releaseId, token);
                    remote = refreshed.get(mediaId);
                    if (assetMatches(remote, file)) return remote;
                    if (remote != null) throw new IllegalStateException("Медиафайл в общем дереве требует проверки");
                } catch (Exception refreshError) {
                    if (!isRetryableMediaError(refreshError)) throw refreshError;
                    last = refreshError;
                }
                if (attempt >= 3 || !isRetryableMediaError(error)) throw error;
                Thread.sleep(attempt * 1_500L);
            }
        }
        throw last == null
            ? new IllegalStateException("Не удалось отправить медиафайл")
            : last;
    }

    private static boolean assetMatches(GitHubApi.ReleaseAsset asset, File file) {
        return asset != null
            && asset.id > 0L
            && file != null
            && asset.size == file.length()
            && assetReady(asset);
    }

    private static boolean assetReady(GitHubApi.ReleaseAsset asset) {
        return asset != null
            && asset.id > 0L
            && (asset.state.isEmpty() || "uploaded".equalsIgnoreCase(asset.state));
    }

    private int syncMediaDown(
        TreeState state,
        String owner,
        String repo,
        String treeId
    ) throws Exception {
        long generation = sessionGeneration.get();
        Set<String> mediaIds = referencedMedia(state);
        if (mediaIds.isEmpty()) return 0;
        long releaseId = findMediaRelease(owner, repo, treeId);
        Map<String, GitHubApi.ReleaseAsset> remoteAssets = releaseId <= 0L
            ? new HashMap<>()
            : releaseAssets(owner, repo, releaseId);
        int missingCount = 0;
        int downloadTotal = 0;
        for (String mediaId : mediaIds) {
            if (!store.mediaStore().exists(mediaId)
                && remoteAssets.containsKey(mediaId)) {
                downloadTotal++;
            }
        }
        int downloadIndex = 0;
        int downloadedCount = 0;
        try {
            for (String mediaId : mediaIds) {
                if (store.mediaStore().exists(mediaId)) {
                    continue;
                }
                GitHubApi.ReleaseAsset asset = remoteAssets.get(mediaId);
                if (asset != null) {
                    downloadIndex++;
                    downloadMediaWithRetry(
                        owner,
                        repo,
                        releaseId,
                        mediaId,
                        asset,
                        downloadIndex,
                        downloadTotal);
                    downloadedCount++;
                    continue;
                }

                // Совместимость с онлайн-деревьями, созданными до перехода на
                // Release Assets: небольшие файлы могли храниться прямо в репозитории.
                try {
                    GitHubApi.BinaryContent legacy = api.getBinaryFile(
                        config.token(),
                        owner,
                        repo,
                        "androidft/media/" + mediaId);
                    try (ByteArrayInputStream input = new ByteArrayInputStream(legacy.bytes)) {
                        TreeMediaStore.StoredMedia stored = mediaId.startsWith("photo_")
                            ? store.mediaStore().importPhoto(input, mediaId, mimeFromName(mediaId))
                            : store.mediaStore().importAttachment(input, mediaId, mimeFromName(mediaId));
                        if (!mediaId.equals(stored.id)) {
                            throw new IllegalStateException(
                                "Контрольная сумма медиафайла не совпала");
                        }
                    }
                    downloadedCount++;
                } catch (GitHubApi.ApiException missing) {
                    if (missing.status != 404) throw missing;
                    missingCount++;
                }
            }
            if (missingCount > 0) {
                int count = missingCount;
                post(() -> listener.onMessage("В онлайн-дереве отсутствуют вложения: " + count));
            }
            return downloadedCount;
        } finally {
            // Even a partially successful batch must refresh missing-photo placeholders.
            if (downloadedCount > 0) post(() -> {
                if (sessionActive(generation)) listener.onMediaChanged();
            });
        }
    }

    private void continueMediaRestore(
        TreeState state,
        String owner,
        String repo,
        String treeId,
        long generation
    ) {
        if (!sessionActive(generation)) return;
        try {
            int downloaded = syncMediaDown(state, owner, repo, treeId);
            if (!sessionActive(generation)) return;
            mediaAuditNeeded = false;
            lastError = "";
            refreshStatus();

            if (downloaded > 0) {
                post(() -> listener.onMessage(
                    "Медиа загружены в фоне: " + downloaded));
            }
        } catch (Exception error) {
            if (!sessionActive(generation)) return;
            mediaAuditNeeded = true;
            setError(error);
        }
    }

    private void downloadMediaWithRetry(
        String owner,
        String repo,
        long releaseId,
        String mediaId,
        GitHubApi.ReleaseAsset asset,
        int index,
        int total
    ) throws Exception {
        GitHubApi.ReleaseAsset currentAsset = asset;
        for (int attempt = 1; attempt <= 3; attempt++) {
            setStatus(
                "Загружаем медиа " + index + " из " + total
                    + (attempt == 1 ? "…" : " · попытка " + attempt + " из 3"));
            try {
                if (!assetReady(currentAsset)) {
                    throw new IllegalStateException("Медиафайл на GitHub ещё загружается");
                }
                TreeMediaStore.StoredMedia stored = api.downloadReleaseAsset(
                    config.token(),
                    owner,
                    repo,
                    currentAsset.id,
                    (input, contentLength) -> {
                        long maximum = maximumMediaBytes(mediaId);
                        if (contentLength > maximum) {
                            throw new IllegalStateException(
                                "Медиафайл превышает допустимые "
                                    + TreeMediaStore.humanSize(maximum));
                        }
                        return mediaId.startsWith("photo_")
                            ? store.mediaStore().importPhoto(
                                input,
                                mediaId,
                                mimeFromName(mediaId))
                            : store.mediaStore().importAttachment(
                                input,
                                mediaId,
                                mimeFromName(mediaId));
                    });
                if (!mediaId.equals(stored.id)) {
                    throw new IllegalStateException(
                        "Контрольная сумма медиафайла не совпала");
                }
                return;
            } catch (Exception error) {
                cachedAssetsAt = 0L;
                try {
                    GitHubApi.ReleaseAsset refreshed = releaseAssets(
                        owner,
                        repo,
                        releaseId).get(mediaId);
                    if (refreshed != null) currentAsset = refreshed;
                } catch (Exception refreshError) {
                    if (!isRetryableMediaError(refreshError)) throw refreshError;
                }
                boolean waitingForUpload = error instanceof IllegalStateException
                    && "Медиафайл на GitHub ещё загружается".equals(error.getMessage());
                if (attempt >= 3
                    || (!waitingForUpload && !isRetryableMediaError(error))) {
                    throw error;
                }
                Thread.sleep(attempt * 1_500L);
            }
        }
    }

    private long ensureMediaRelease(String owner, String repo, String treeId, String token,
                                    java.util.function.BooleanSupplier active) throws Exception {
        long existing = findMediaRelease(owner, repo, treeId, token);
        if (existing > 0L) return existing;
        if (!active.getAsBoolean()) throw new InterruptedException();
        try {
            JSONObject created = api.createMediaRelease(
                token,
                owner,
                repo,
                mediaReleaseTag(treeId));
            long releaseId = created.optLong("id", 0L);
            if (releaseId <= 0L) {
                throw new IllegalStateException("GitHub не создал хранилище медиа");
            }
            cachedReleaseId = releaseId;
            cachedReleaseTreeId = treeId;
            return releaseId;
        } catch (GitHubApi.ApiException race) {
            if (race.status != 422) throw race;
            if (!active.getAsBoolean()) throw new InterruptedException();
            long releaseId = findMediaRelease(owner, repo, treeId, token);
            if (releaseId <= 0L) throw race;
            return releaseId;
        }
    }

    private long findMediaRelease(String owner, String repo, String treeId) throws Exception {
        return findMediaRelease(owner, repo, treeId, config.token());
    }

    private long findMediaRelease(String owner, String repo, String treeId, String token) throws Exception {
        if (treeId != null
            && treeId.equals(cachedReleaseTreeId)
            && cachedReleaseId > 0L) {
            return cachedReleaseId;
        }
        try {
            JSONObject release = api.getReleaseByTag(
                token,
                owner,
                repo,
                mediaReleaseTag(treeId));
            long releaseId = release.optLong("id", 0L);
            if (releaseId > 0L) {
                cachedReleaseId = releaseId;
                cachedReleaseTreeId = treeId;
            }
            return releaseId;
        } catch (GitHubApi.ApiException missing) {
            if (missing.status == 404) return 0L;
            throw missing;
        }
    }

    private Map<String, GitHubApi.ReleaseAsset> releaseAssets(
        String owner,
        String repo,
        long releaseId
    ) throws Exception {
        return releaseAssets(owner, repo, releaseId, config.token());
    }

    private Map<String, GitHubApi.ReleaseAsset> releaseAssets(String owner, String repo, long releaseId,
                                                             String token) throws Exception {
        if (releaseId == cachedReleaseId
            && System.currentTimeMillis() - cachedAssetsAt < MEDIA_MANIFEST_CACHE) {
            return new HashMap<>(cachedAssets);
        }
        JSONArray source = api.listReleaseAssets(
            token,
            owner,
            repo,
            releaseId);
        Map<String, GitHubApi.ReleaseAsset> result = new HashMap<>();
        for (int i = 0; i < source.length(); i++) {
            JSONObject item = source.optJSONObject(i);
            if (item == null || !"uploaded".equals(item.optString("state", ""))) continue;
            GitHubApi.ReleaseAsset asset = GitHubApi.releaseAsset(item);
            if (validMediaId(asset.name, "photo_")
                || validMediaId(asset.name, "attachment_")) {
                result.put(asset.name, asset);
            }
        }
        cachedReleaseId = releaseId;
        cachedAssets = new HashMap<>(result);
        cachedAssetsAt = System.currentTimeMillis();
        return result;
    }

    private static String mediaReleaseTag(String treeId) {
        String safe = treeId == null ? "" : treeId.trim().toLowerCase(Locale.ROOT);
        if (!safe.matches("[a-z0-9-]{8,64}")) {
            throw new IllegalArgumentException("Некорректный идентификатор дерева");
        }
        return "androidft-media-" + safe;
    }

    private static long maximumMediaBytes(String mediaId) {
        if (mediaId != null && mediaId.startsWith("photo_")) {
            return TreeMediaStore.MAX_PHOTO_BYTES;
        }
        return mediaId != null && isVideoName(mediaId)
            ? TreeMediaStore.MAX_VIDEO_BYTES
            : TreeMediaStore.MAX_ATTACHMENT_BYTES;
    }

    private static Set<String> referencedMedia(TreeState state) {
        Set<String> result = new HashSet<>();
        if (state == null) return result;
        for (Person person : state.people.values()) {
            if (validMediaId(person.photoMediaId, "photo_")) result.add(person.photoMediaId);
            for (Memory memory : person.memories) {
                for (MemoryAttachment attachment : memory.attachments) {
                    if (validMediaId(attachment.mediaId, "attachment_")) {
                        result.add(attachment.mediaId);
                    }
                }
            }
        }
        addAlbumMedia(result, state.photoAlbumMedia);
        addAlbumMedia(result, state.familyAlbumMedia);
        addAlbumMedia(result, state.personAlbumMedia);
        for (List<PhotoAlbumFolder> folders : state.photoAlbumFolders.values()) {
            for (PhotoAlbumFolder folder : folders) {
                for (String mediaId : folder.photoMediaIds) {
                    if (validMediaId(mediaId, "photo_")) result.add(mediaId);
                }
            }
        }
        return result;
    }

    private static void addAlbumMedia(Set<String> result, Map<String, List<String>> albums) {
        for (List<String> mediaIds : albums.values()) {
            for (String mediaId : mediaIds) {
                if (validMediaId(mediaId, "photo_")) result.add(mediaId);
            }
        }
    }

    private static boolean validMediaId(String value, String prefix) {
        return value != null
            && value.startsWith(prefix)
            && value.matches("[A-Za-z0-9._-]{16,180}");
    }

    private static String mimeFromName(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        return "application/octet-stream";
    }

    private static boolean isVideoName(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4")
            || lower.endsWith(".webm")
            || lower.endsWith(".mov")
            || lower.endsWith(".mkv")
            || lower.endsWith(".avi")
            || lower.endsWith(".m4v");
    }

    private String serializeState(TreeState state) throws Exception {
        return OnlineSyncPayload.fromOwnedTreeJson(store.toJson(state)).toString();
    }

    private static String onlineDocument(
        String treeId,
        String stateJson,
        String login,
        long revision
    ) throws Exception {
        return new JSONObject()
            .put("format", "ru.drshapaya.androidft.online")
            .put("protocol", 1)
            .put("treeId", treeId)
            .put("revision", Math.max(1L, revision))
            .put("updatedAt", System.currentTimeMillis())
            .put("updatedBy", login)
            .put("state", new JSONObject(stateJson))
            .toString(2);
    }

    private static void validateOnlineDocument(JSONObject document, String expectedTreeId) {
        if (document == null
            || !"ru.drshapaya.androidft.online".equals(document.optString("format", ""))
            || document.optInt("protocol", 0) != 1) {
            throw new IllegalStateException("Неподдерживаемый формат онлайн-дерева");
        }
        String actualTreeId = document.optString("treeId", "");
        if (expectedTreeId == null
            || expectedTreeId.isEmpty()
            || !expectedTreeId.equals(actualTreeId)) {
            throw new IllegalStateException("Идентификатор онлайн-дерева не совпадает");
        }
    }

    private static boolean sameJson(String first, String second) {
        if (java.util.Objects.equals(first, second)) return true;
        try {
            return new JSONObject(first).toString().equals(new JSONObject(second).toString());
        } catch (Exception ignored) {
            return first != null && first.equals(second);
        }
    }

    private void deliverRemote(TreeState state, String message, Callback<Void> callback) {
        long generation = sessionGeneration.get();
        long expectedEdit = localEditEpoch.get();
        applyingRemote = true;
        post(() -> {
            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get() || !config.documentMatches()) {
                applyingRemote = false;
                callback.onError("Документ изменился. Повторите операцию.");
                return;
            }
            state.localEditEpoch = expectedEdit;
            // Explicit connection/restoration replaces a document. Omitted
            // album fields must never pull in albums from the prior tree.
            state.omittedAlbumFields.clear();
            listener.onRemoteTree(state, message, saved -> {
                applyingRemote = false;
                if (!sessionActive(generation)) return;
                if (saved) { refreshStatus(); callback.onSuccess(null); }
                else {
                    bindingUnverified = true;
                    listener.onEditingPermissionChanged(false);
                    callback.onError("Не удалось сохранить общее дерево на устройстве. Проверьте копию перед повтором.");
                }
            });
        });
    }

    private void preserveExistingJournal() throws Exception {
        String oldPending = config.readPending();
        if (!oldPending.isEmpty() && !store.protectVersion(store.parse(oldPending))) {
            bindingUnverified = true;
            throw new IllegalStateException("Не удалось сохранить ранее ожидающие изменения");
        }
    }

    private interface RemoteCommit { void run() throws Exception; }

    /** Accept on the UI event loop before advancing the merge base. A newer edit keeps the old base. */
    private void acceptRemote(TreeState state, String message, long generation, long expectedEdit, RemoteCommit commit) {
        applyingRemote = true;
        post(() -> {
            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get()) { applyingRemote = false; return; }
            java.util.function.Consumer<Boolean> finish = saved -> {
                if (!sessionActive(generation) || expectedEdit != localEditEpoch.get()) {
                    applyingRemote = false;
                    return;
                }
                if (!saved) {
                    applyingRemote = false;
                    setError(new IllegalStateException("Не удалось сохранить общее дерево на устройстве"));
                    return;
                }
                try {
                    worker.execute(() -> {
                        try {
                            if (!sessionActive(generation) || expectedEdit != localEditEpoch.get()) return;
                            commit.run();
                        } catch (Exception error) { setError(error); }
                        finally { applyingRemote = false; refreshStatus(); }
                    });
                } catch (RejectedExecutionException error) {
                    if (!closed) throw error;
                    applyingRemote = false;
                }
            };
            if (state != null) {
                state.localEditEpoch = expectedEdit;
                listener.onRemoteTree(state, message, finish);
            } else finish.accept(true);
        });
    }

    private void refreshStatus() {
        if (!config.signedIn()) status = config.tokenTemporarilyUnavailable()
            ? "Защищённое хранилище временно недоступно" : "Локально";
        else if (!config.connected()) status = "GitHub: @" + config.login();
        else if (applyingRemote) status = "Сохраняем общее дерево…";
        else if (!lastError.isEmpty()) {
            if (!"Конфликт синхронизации".equals(status)) status = "Офлайн";
        }
        else if (localChangePending) status = "Ожидает сохранения";
        else if (dirty) status = "Ожидает синхронизации";
        else status = "Синхронизировано";
        post(listener::onStatusChanged);
    }

    private void setStatus(String value) {
        status = value == null ? "" : value;
        post(listener::onStatusChanged);
    }

    private void setError(Exception error) {
        lastError = friendlyError(error);
        status = error instanceof OnlineTreeMerge.Conflict ? "Конфликт синхронизации"
            : config.connected() ? "Офлайн" : "Ошибка подключения";
        DiagnosticsLogger.handled(context, "online", error);
        post(listener::onStatusChanged);
    }

    static String friendlyError(Exception error) {
        if (error instanceof GitHubApi.ApiException) {
            GitHubApi.ApiException apiError = (GitHubApi.ApiException) error;
            if (apiError.status == 401) return "Сеанс GitHub истёк. Войдите снова.";
            if (apiError.status == 403) return "GitHub не разрешил операцию или временно ограничил запросы.";
            if (apiError.status == 404) return "Онлайн-дерево или приглашение не найдено.";
            if (apiError.status == 409) return "Дерево изменилось одновременно. Повторите синхронизацию.";
            if (apiError.status == 422) {
                return apiError.apiMessage.trim().isEmpty()
                    ? "GitHub отклонил запрос."
                    : "GitHub отклонил запрос: " + apiError.apiMessage;
            }
            return "Ошибка GitHub: " + apiError.apiMessage;
        }
        if (hasCause(error, UnknownHostException.class)) {
            return "Android не смог найти github.com. Проверьте подключение, "
                + "Private DNS или VPN и повторите вход.";
        }
        if (isTransientNetworkError(error)) {
            return "Связь с GitHub прервалась. Проверьте интернет и повторите вход.";
        }
        String message = error == null ? "" : error.getMessage();
        return message == null || message.trim().isEmpty()
            ? "Не удалось выполнить операцию"
            : message.trim();
    }

    private void post(Runnable action) {
        if (action != null && !closed) main.post(action);
    }

    private void postAuth(long attempt, Runnable action) {
        if (action == null || !authActive(attempt)) return;
        main.post(() -> {
            if (authActive(attempt)) action.run();
        });
    }

    private boolean authActive(long attempt) {
        return !closed && authAttempt.get() == attempt;
    }

    private boolean sessionActive(long generation) {
        return !closed && sessionGeneration.get() == generation;
    }

    private void applyAuthenticatedUser(String token, JSONObject user) {
        String login = user == null ? "" : user.optString("login", "").trim();
        long numericId = user == null ? 0L : user.optLong("id", 0L);
        if (login.isEmpty() || numericId <= 0L) {
            throw new IllegalStateException("GitHub не вернул идентификатор аккаунта");
        }
        String accountId = Long.toString(numericId);
        String previousId = config.accountId();
        String previousLogin = config.login();
        String treeAccountId = config.treeAccountId();
        boolean hadTree = !config.owner().isEmpty() && !config.repo().isEmpty();
        boolean mismatch = (!previousId.isEmpty() && !previousId.equals(accountId))
            || (previousId.isEmpty()
                && hadTree
                && !previousLogin.isEmpty()
                && !previousLogin.equalsIgnoreCase(login))
            || (!treeAccountId.isEmpty() && !treeAccountId.equals(accountId));
        if (mismatch) {
            sessionGeneration.incrementAndGet();
            config.clearTree();
            dirty = false;
            localChangePending = false;
            pendingStateJson = "";
            pendingMediaIds = new HashSet<>();
            clearMediaCache();
        }
        config.setToken(token);
        config.setIdentity(login, accountId);
        if (!mismatch && hadTree && config.treeAccountId().isEmpty()) {
            config.bindTreeToAccount(accountId);
        }
        identityVerified = true;
    }

    private void ensureIdentityVerified() throws Exception {
        if (identityVerified || !config.signedIn()) return;
        boolean hadTree = !config.owner().isEmpty() && !config.repo().isEmpty();
        String token = config.token();
        JSONObject user = api.currentUser(token);
        applyAuthenticatedUser(token, user);
        if (hadTree && !config.connected()) {
            throw new IllegalStateException(
                "GitHub-аккаунт изменился. Старое онлайн-дерево отключено для безопасности.");
        }
    }

    private void clearMediaCache() {
        cachedReleaseId = 0L;
        cachedReleaseTreeId = "";
        cachedAssetsAt = 0L;
        cachedAssets = new HashMap<>();
        mediaAuditNeeded = true;
    }

    private JSONObject requestDeviceCodeWithRetry(long attempt) throws Exception {
        Exception last = null;
        for (int retry = 0; retry < 6 && authActive(attempt); retry++) {
            try {
                return api.requestDeviceCode(BuildConfig.GITHUB_CLIENT_ID.trim());
            } catch (GitHubApi.ApiException apiError) {
                throw apiError;
            } catch (Exception networkError) {
                if (!isTransientNetworkError(networkError)) throw networkError;
                last = networkError;
                if (retry >= 5) break;
                setStatus("Связываемся с GitHub · попытка " + (retry + 2) + " из 6");
                Thread.sleep(Math.min(8_000L, 1_500L * (retry + 1L)));
            }
        }
        if (!authActive(attempt)) throw new InterruptedException();
        throw last == null
            ? new IllegalStateException("Не удалось связаться с GitHub")
            : last;
    }

    private JSONObject currentUserWithRetry(
        String token,
        long attempt,
        long deadline
    ) throws Exception {
        Exception last = null;
        while (authActive(attempt) && System.currentTimeMillis() < deadline) {
            if (!hasInternetNetwork()) {
                setStatus("Ожидаем восстановление интернета…");
                Thread.sleep(2_000L);
                continue;
            }
            try {
                return api.currentUser(token);
            } catch (GitHubApi.ApiException apiError) {
                if (apiError.status < 500 || apiError.status > 599) throw apiError;
                last = apiError;
            } catch (Exception networkError) {
                if (!isTransientNetworkError(networkError)) throw networkError;
                last = networkError;
            }
            setStatus("Завершаем вход · восстанавливаем связь…");
            Thread.sleep(3_000L);
        }
        if (!authActive(attempt)) throw new InterruptedException();
        throw last == null
            ? new UnknownHostException("GitHub недоступен через активную сеть")
            : last;
    }

    private JSONObject exchangeBrowserCodeWithRetry(
        String code,
        String verifier,
        long attempt
    ) throws Exception {
        long deadline = System.currentTimeMillis() + AUTH_NETWORK_RECOVERY_TIMEOUT;
        Exception last = null;
        while (authActive(attempt) && System.currentTimeMillis() < deadline) {
            if (!hasInternetNetwork()) {
                setStatus("Ожидаем восстановление интернета…");
                Thread.sleep(2_000L);
                continue;
            }
            try {
                return api.exchangeAuthorizationCode(
                    BuildConfig.GITHUB_CLIENT_ID.trim(),
                    BuildConfig.GITHUB_CLIENT_SECRET.trim(),
                    code,
                    OAUTH_REDIRECT_URI,
                    verifier);
            } catch (GitHubApi.ApiException apiError) {
                if (apiError.status < 500 || apiError.status > 599) throw apiError;
                last = apiError;
            } catch (Exception networkError) {
                if (!isTransientNetworkError(networkError)) throw networkError;
                last = networkError;
            }
            setStatus("Восстанавливаем связь с GitHub…");
            Thread.sleep(3_000L);
        }
        if (!authActive(attempt)) throw new InterruptedException();
        throw last == null
            ? new UnknownHostException("GitHub недоступен через активную сеть")
            : last;
    }

    private boolean hasInternetNetwork() {
        if (connectivityManager == null) return true;
        try {
            Network network = connectivityManager.getActiveNetwork();
            if (network == null) return false;
            NetworkCapabilities capabilities =
                connectivityManager.getNetworkCapabilities(network);
            return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (SecurityException ignored) {
            return true;
        }
    }

    private static boolean isTransientNetworkError(Throwable error) {
        return hasCause(error, UnknownHostException.class)
            || hasCause(error, SocketTimeoutException.class)
            || hasCause(error, ConnectException.class)
            || hasCause(error, NoRouteToHostException.class)
            || hasCause(error, SocketException.class);
    }

    private static boolean isRetryableMediaError(Throwable error) {
        if (isTransientNetworkError(error)) return true;
        if (!(error instanceof GitHubApi.ApiException)) return false;
        int status = ((GitHubApi.ApiException) error).status;
        return status == 408
            || status == 409
            || status == 422
            || status == 429
            || (status >= 500 && status <= 599);
    }

    private static boolean hasCause(
        Throwable error,
        Class<? extends Throwable> expected
    ) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (expected.isInstance(current)) return true;
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
        }
        return false;
    }

    private static void validateOAuthCallback(Uri uri) {
        if (uri == null
            || !"androidft".equalsIgnoreCase(uri.getScheme())
            || !"oauth".equalsIgnoreCase(uri.getHost())
            || !"/github".equals(uri.getPath())) {
            throw new IllegalArgumentException("Некорректный ответ входа GitHub");
        }
    }

    private static String oauthRandom(int byteCount) {
        byte[] bytes = new byte[Math.max(32, byteCount)];
        new SecureRandom().nextBytes(bytes);
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static boolean secureEquals(String first, String second) {
        return MessageDigest.isEqual(
            (first == null ? "" : first).getBytes(StandardCharsets.UTF_8),
            (second == null ? "" : second).getBytes(StandardCharsets.UTF_8));
    }
}
