package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.test.InstrumentationTestCase;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONObject;

/** Network responses are supplied entirely by an in-process transport. */
public final class OnlinePublicationTest extends InstrumentationTestCase {
    private enum Scenario { MERGE, CONFLICT, READ_ONLY, DISCONNECT, CLOSE_DURING_SAVE }

    public void testIndependentChangesReachTheSameRepository() throws Exception {
        runScenario("Hill", 1900, "River", 1901, Scenario.MERGE);
    }

    public void testConflictStopsBeforeAnyRemoteMutation() throws Exception {
        runScenario("Hill", 1900, "Forest", 1900, Scenario.CONFLICT);
    }

    public void testPermissionDowngradeStopsBeforePublication() throws Exception {
        runScenario("Hill", 1900, "River", 1901, Scenario.READ_ONLY);
    }

    public void testDisconnectDuringFetchDoesNotWriteToAnotherTree() throws Exception {
        runScenario("Hill", 1900, "River", 1901, Scenario.DISCONNECT);
    }

    public void testSaveCallbackAfterClosePreservesPendingEdits() throws Exception {
        runScenario("Hill", 1900, "River", 1901, Scenario.CLOSE_DURING_SAVE);
    }

    private void runScenario(String localPlace, int localYear, String remotePlace, int remoteYear,
                             Scenario scenario) throws Exception {
        boolean downgrade = scenario == Scenario.READ_ONLY;
        boolean disconnect = scenario == Scenario.DISCONNECT;
        boolean expectWrite = scenario == Scenario.MERGE || scenario == Scenario.CLOSE_DURING_SAVE;
        Context baseContext = getInstrumentation().getTargetContext();
        String scope = "publication-test-" + UUID.randomUUID();
        File directory = new File(baseContext.getCacheDir(), scope);
        assertTrue(directory.mkdirs());
        Context context = new ContextWrapper(baseContext) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return directory; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return baseContext.getSharedPreferences(scope + "-" + name, mode);
            }
        };
        TreeStore store = new TreeStore(context);
        String base = state("River", 1900);
        String local = state(localPlace, localYear);
        String remote = state(remotePlace, remoteYear);
        OnlineTreeConfig config = new OnlineTreeConfig(context, store::documentId);
        config.setIdentity("fixture", "fixture-account");
        config.setToken("synthetic-token");
        config.setTree("owner-a", "family", "tree-a", "", "", false, "sha7");
        config.setCanEdit(true);
        config.writeBase(base);
        config.writePending(local);
        if (expectWrite) {
            String merged = OnlineTreeMerge.merge(new JSONObject(base), new JSONObject(local), new JSONObject(remote)).toString();
            config.setLastBackup(OnlineTreeBackup.hashState(merged), System.currentTimeMillis());
        }

        AtomicInteger permissionChecks = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<JSONObject> sent = new AtomicReference<>();
        AtomicReference<OnlineTreeManager> managerRef = new AtomicReference<>();
        CountDownLatch applied = new CountDownLatch(1);
        String remoteDocument = new JSONObject().put("format", "ru.drshapaya.androidft.online")
            .put("protocol", 1).put("treeId", "tree-a").put("revision", 7)
            .put("state", new JSONObject(remote)).toString();

        GitHubApi transport = new GitHubApi(null, uri -> new HttpURLConnection(uri.toURL()) {
            private final ByteArrayOutputStream body = new ByteArrayOutputStream();
            private String response;
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
            @Override public OutputStream getOutputStream() { return body; }
            @Override public int getResponseCode() {
                try {
                    if ("PUT".equals(getRequestMethod())) {
                        assertEquals("/repos/owner-a/family/contents/androidft/tree.json", uri.getPath());
                        writes.incrementAndGet();
                        JSONObject request = new JSONObject(body.toString("UTF-8"));
                        assertEquals("sha7", request.getString("sha"));
                        sent.set(new JSONObject(new String(Base64.decode(request.getString("content"), Base64.DEFAULT), StandardCharsets.UTF_8)));
                        response = "{\"content\":{\"sha\":\"sha8\"}}";
                    } else if (uri.getPath().equals("/repos/owner-a/family")) {
                        boolean allowed = !downgrade || permissionChecks.incrementAndGet() == 1;
                        response = new JSONObject().put("permissions", new JSONObject().put("push", allowed)).toString();
                    } else if (uri.getPath().endsWith("/contents/androidft/tree.json")) {
                        if (disconnect) managerRef.get().disconnectTree();
                        response = new JSONObject().put("sha", "sha7").put("encoding", "base64")
                            .put("content", Base64.encodeToString(remoteDocument.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP)).toString();
                    } else throw new AssertionError("Unexpected network request: " + uri);
                    return 200;
                } catch (Exception error) { throw new AssertionError(error); }
            }
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)); }
        });
        OnlineTreeManager manager = new OnlineTreeManager(context, store, new OnlineTreeManager.Listener() {
            @Override public void onRemoteTree(TreeState state, String message) {}
            @Override public void onRemoteTree(TreeState state, String message, java.util.function.Consumer<Boolean> completion) {
                if (scenario == Scenario.CLOSE_DURING_SAVE) managerRef.get().close();
                completion.accept(true);
                applied.countDown();
            }
            @Override public void onMediaChanged() {}
            @Override public void onEditingPermissionChanged(boolean canEdit) {}
            @Override public void onStatusChanged() {}
            @Override public void onMessage(String message) {}
        }, transport);
        managerRef.set(manager);
        try {
            set(manager, "identityVerified", true);
            set(manager, "dirty", true);
            set(manager, "pendingStateJson", local);
            Method push = OnlineTreeManager.class.getDeclaredMethod("pushPending");
            push.setAccessible(true);
            try { push.invoke(manager); }
            catch (InvocationTargetException error) {
                if (expectWrite || downgrade || disconnect) throw error;
                assertTrue(error.getCause() instanceof OnlineTreeMerge.Conflict);
            }
            if (expectWrite) {
                assertTrue(applied.await(5, TimeUnit.SECONDS));
                assertEquals(1, writes.get());
                JSONObject person = sent.get().getJSONObject("state").getJSONObject("people").getJSONObject("p1");
                assertEquals("Hill", person.getString("place"));
                assertEquals(1901, person.getInt("bornYear"));
                if (scenario == Scenario.CLOSE_DURING_SAVE) assertEquals(local, config.readPending());
            } else {
                assertEquals(0, writes.get());
                if (!disconnect) assertEquals(local, config.readPending());
            }
        } finally { manager.close(); }
    }

    private static String state(String place, int year) throws Exception {
        JSONObject person = new JSONObject().put("id", "p1").put("name", "Synthetic")
            .put("place", place).put("bornYear", year);
        return new JSONObject().put("version", 2).put("people", new JSONObject().put("p1", person)).toString();
    }

    private static void set(OnlineTreeManager manager, String name, Object value) throws Exception {
        Field field = OnlineTreeManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(manager, value);
    }
}
