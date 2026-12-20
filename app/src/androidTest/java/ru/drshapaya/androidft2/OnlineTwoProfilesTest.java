package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Two stores, two sync workers and one conditional-write GitHub fixture. */
public final class OnlineTwoProfilesTest extends InstrumentationTestCase {
    public void testIndependentOfflineEditsConvergeAndConflictsPreserveBothProfiles() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        try (Profile first = new Profile(context); Profile second = new Profile(context)) {
            TreeState initial = new TreeState();
            Person person = new Person("test-person");
            person.name = "Synthetic person";
            person.place = "River";
            person.bornYear = "1900";
            person.x = 0;
            person.y = 0;
            initial.people.put(person.id, person);
            initial.rootId = person.id;
            Repository remote = new Repository(OnlineSyncPayload.fromOwnedTreeJson(first.store.toJson(initial)));
            first.connect(initial, remote);
            second.connect(initial, remote);
            assertFalse(first.store.documentId().equals(second.store.documentId()));

            first.edit("Hill", "1900");
            second.edit("River", "1901");
            first.publish();
            second.restart();
            second.publish();
            first.sync();
            await(() -> "1901".equals(first.person().bornYear), "first profile did not receive second edit");
            assertEquals("Hill", second.person().place);
            assertEquals("1901", remote.person().getString("bornYear"));
            assertEquals(2, remote.writes);

            first.edit("Forest", "1901");
            second.edit("Lake", "1901");
            first.publish();
            second.online = true;
            second.sync();
            await(() -> second.manager.lastError().contains("конфликт"), "competing edit was not blocked");
            assertEquals("Forest", remote.person().getString("place"));
            assertEquals("Lake", second.person().place);
            assertTrue(second.config.readPending().contains("Lake"));
            assertEquals(3, remote.writes);
        }
    }

    private static final class Profile implements AutoCloseable, OnlineTreeManager.Listener {
        final Context context;
        volatile TreeStore store;
        OnlineTreeConfig config;
        OnlineTreeManager manager;
        Repository remote;
        volatile boolean online;
        volatile TreeState state;

        Profile(Context base) throws Exception {
            String scope = "two-profiles-" + UUID.randomUUID();
            File directory = new File(base.getCacheDir(), scope);
            assertTrue(directory.mkdirs());
            context = new ContextWrapper(base) {
                @Override public Context getApplicationContext() { return this; }
                @Override public File getFilesDir() { return directory; }
                @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                    return base.getSharedPreferences(scope + "-" + name, mode);
                }
            };
            store = new TreeStore(context);
        }

        void connect(TreeState initial, Repository remote) throws Exception {
            this.remote = remote;
            state = TreeStateCopier.copy(initial);
            assertTrue(store.save(state));
            config = new OnlineTreeConfig(context, store::documentId);
            config.setIdentity("fixture", "123");
            config.setToken("synthetic-profile-token");
            config.setTree("fixture", "family", "tree-a", "", "", false, "sha7");
            config.setCanEdit(true);
            config.writeBase(remote.state().toString());
            openManager();
        }

        void restart() {
            manager.close();
            store = new TreeStore(context);
            state = store.load();
            config = new OnlineTreeConfig(context, store::documentId);
            openManager();
            manager.reconcileLocalTree(state);
        }

        private void openManager() {
            manager = new OnlineTreeManager(context, store, this, new GitHubApi(null, uri -> {
                if (!online) throw new UnknownHostException("Fixture offline");
                return remote.connect(uri);
            }));
        }

        Person person() { return state.people.get("test-person"); }

        void edit(String place, String year) throws Exception {
            online = false;
            person().place = place;
            person().bornYear = year;
            state.localEditEpoch = manager.markLocalTreeChanged();
            assertTrue(store.save(state));
            manager.onLocalTreeSaved(state);
            await(() -> !config.readPending().isEmpty(), "offline edit did not reach local journal");
        }

        void publish() throws Exception {
            online = true;
            sync();
            await(() -> config.readPending().isEmpty(), "profile did not publish its pending edit: " + manager.lastError());
        }

        void sync() {
            manager.syncNow(new OnlineTreeManager.Callback<Void>() {
                @Override public void onSuccess(Void value) {}
                @Override public void onError(String message) {}
            });
        }

        @Override public void onRemoteTree(TreeState remote, String message) {
            onRemoteTree(remote, message, saved -> {});
        }
        @Override public void onRemoteTree(TreeState remote, String message, java.util.function.Consumer<Boolean> completion) {
            boolean saved = store.save(remote);
            if (saved) state = remote;
            completion.accept(saved);
        }
        @Override public void onMediaChanged() {}
        @Override public void onEditingPermissionChanged(boolean canEdit) {}
        @Override public void onStatusChanged() {}
        @Override public void onMessage(String message) {}
        @Override public void close() { if (manager != null) manager.close(); }
    }

    private static final class Repository {
        private JSONObject document;
        private String sha = "sha7";
        volatile int writes;

        Repository(JSONObject tree) throws Exception {
            document = new JSONObject().put("format", "ru.drshapaya.androidft.online")
                .put("protocol", 1).put("treeId", "tree-a").put("revision", 7).put("state", tree);
        }

        synchronized JSONObject state() throws Exception { return document.getJSONObject("state"); }
        synchronized JSONObject person() throws Exception { return state().getJSONObject("people").getJSONObject("test-person"); }

        HttpURLConnection connect(java.net.URI uri) throws Exception {
            return new HttpURLConnection(uri.toURL()) {
                final ByteArrayOutputStream body = new ByteArrayOutputStream();
                String response;
                @Override public void connect() {}
                @Override public void disconnect() {}
                @Override public boolean usingProxy() { return false; }
                @Override public OutputStream getOutputStream() { return body; }
                @Override public InputStream getInputStream() { return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)); }
                @Override public InputStream getErrorStream() { return getInputStream(); }

                @Override public int getResponseCode() {
                    String path = uri.getPath();
                    synchronized (Repository.this) {
                        try {
                            if ("/user".equals(path)) {
                                response = "{\"id\":123,\"login\":\"fixture\"}";
                            } else if ("/repos/fixture/family".equals(path)) {
                                response = "{\"permissions\":{\"push\":true}}";
                            } else if ("/repos/fixture/family/contents/androidft/tree.json".equals(path)) {
                                if ("PUT".equals(getRequestMethod())) {
                                    JSONObject write = new JSONObject(body.toString("UTF-8"));
                                    if (!sha.equals(write.getString("sha"))) {
                                        response = "{\"message\":\"stale SHA\"}";
                                        return 409;
                                    }
                                    document = new JSONObject(new String(Base64.decode(write.getString("content"), Base64.DEFAULT), StandardCharsets.UTF_8));
                                    sha = "sha" + (8 + writes++);
                                    response = new JSONObject().put("content", new JSONObject().put("sha", sha)).toString();
                                } else {
                                    response = new JSONObject().put("sha", sha).put("encoding", "base64")
                                        .put("content", Base64.encodeToString(document.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP)).toString();
                                }
                            } else {
                                assertTrue(path.startsWith("/repos/fixture/family/"));
                                if (!"PUT".equals(getRequestMethod())) {
                                    response = "{\"message\":\"fixture path not found\"}";
                                    return 404;
                                }
                                response = "{\"content\":{\"sha\":\"backup-sha\"}}";
                            }
                            return 200;
                        } catch (Exception failure) {
                            throw new AssertionError(failure);
                        }
                    }
                }
            };
        }
    }

    private static void await(BooleanSupplier condition, String reason) throws Exception {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(12);
        while (!condition.getAsBoolean() && SystemClock.uptimeMillis() < deadline) Thread.sleep(25);
        assertTrue(reason, condition.getAsBoolean());
    }
}
