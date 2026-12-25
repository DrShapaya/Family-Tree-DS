package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the same quick-add handler and view-panel arrange tile as the app.
 * Optionally reads an external QA fixture from the app cache (never bundled). */
public final class ArrangeWorldPositionUiTest extends InstrumentationTestCase {
    public void testAddSiblingAndRepeatedArrangeKeepWorldAndCameraAnchor() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        TreeStore store = new TreeStore(context);
        TreeState original = store.load();
        String language = AppLanguage.mode(context);
        SharedPreferences preferences = context.getSharedPreferences("androidft-ui", Context.MODE_PRIVATE);
        String[] preferenceKeys = {"training_offer_handled", "auto_arrange_on_add"};
        Boolean[] previous = new Boolean[preferenceKeys.length];
        for (int i = 0; i < preferenceKeys.length; i++) {
            previous[i] = preferences.contains(preferenceKeys[i]) ? preferences.getBoolean(preferenceKeys[i], false) : null;
        }
        MainActivity activity = null;
        try {
            AppLanguage.setMode(context, AppLanguage.RUSSIAN);
            preferences.edit().putBoolean(preferenceKeys[0], true).putBoolean(preferenceKeys[1], true).commit();
            File fixture = new File(context.getCacheDir(), "arrange-demo.ftree");
            boolean externalFixture = fixture.isFile();
            TreeState sample;
            String anchorId;
            if (externalFixture) {
                try (FileInputStream input = new FileInputStream(fixture)) {
                    sample = TreePackageIO.read(input, store);
                }
                anchorId = "p_demo_ms";
                assertEquals("Exact advertisement tree", 20, sample.people.size());
                assertEquals("Exact advertisement dataset relations", 33, sample.links.size());
            } else {
                sample = new TreeState();
                anchorId = "ancestor";
                add(sample, anchorId, -3760f, -2400f);
                add(sample, "spouse", -3440f, -2400f);
                add(sample, "parent", -3600f, -1920f);
                add(sample, "child", -3600f, -1440f);
                sample.rootId = "child";
                sample.links.add(new Relation("r1", "partner", anchorId, "spouse"));
                sample.links.add(new Relation("r2", "parent", anchorId, "parent"));
                sample.links.add(new Relation("r3", "parent", "spouse", "parent"));
                sample.links.add(new Relation("r4", "parent", "parent", "child"));
                TreeLayoutEngine.expandWorkspaceStartToFit(sample);
            }
            assertNotNull(sample.people.get(anchorId));
            sample.onboardingCompleted = true;
            sample.selectedId = anchorId;
            sample.autoArrangeOnAdd = true;
            store.save(sample);

            activity = (MainActivity) getInstrumentation().startActivitySync(
                new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            TestStartup.await(getInstrumentation(), activity);
            MainActivity screen = activity;
            AtomicReference<float[]> before = new AtomicReference<>();
            AtomicReference<Set<String>> oldRelations = new AtomicReference<>();
            AtomicReference<Set<String>> oldPeople = new AtomicReference<>();
            onMain(() -> {
                screen.state.selectedId = anchorId;
                screen.state.autoArrangeOnAdd = true;
                screen.bindState();
                screen.treeView.focusPerson(anchorId);
            });
            SystemClock.sleep(1200);
            onMain(() -> {
                before.set(positionAndCamera(screen, anchorId));
                Log.i("ArrangeWorldQA", "fixture=" + (externalFixture ? "external-20/33" : "synthetic")
                    + " before=" + java.util.Arrays.toString(before.get()));
                oldRelations.set(relationKeys(screen.state));
                oldPeople.set(new HashSet<>(screen.state.people.keySet()));
                screen.addRelationAction("add-sibling");
            });
            awaitArrange(screen);
            onMain(() -> {
                Set<String> added = new HashSet<>(screen.state.people.keySet());
                added.removeAll(oldPeople.get());
                assertEquals("One brother/sister added", 1, added.size());
                String siblingId = added.iterator().next();
                Person anchor = screen.state.people.get(anchorId);
                Person sibling = screen.state.people.get(siblingId);
                assertEquals("Sibling stays in the same generation", anchor.y, sibling.y, .1f);
                assertTrue("Existing links preserved", relationKeys(screen.state).containsAll(oldRelations.get()));
                assertTrue("Sibling relation",
                    screen.state.links.stream().anyMatch(r -> "sibling".equals(r.type)
                        && ((r.from.equals(anchorId) && r.to.equals(siblingId))
                            || (r.to.equals(anchorId) && r.from.equals(siblingId)))));
                assertAnchor(before.get(), positionAndCamera(screen, anchorId), "Auto arrange");
                assertCanonicalShape(screen.state, anchorId);
                screen.state.selectedId = anchorId;
                screen.bindState();
            });

            for (int pass = 0; pass < 2; pass++) {
                final int iteration = pass;
                onMain(() -> {
                    if (iteration == 0) {
                        // Deliberately spoil one non-anchor placement so a silent no-op
                        // from the manual command cannot satisfy the regression.
                        Person move = screen.state.people.values().stream()
                            .filter(p -> !p.id.equals(anchorId) && !p.pinned).findFirst().orElseThrow();
                        move.y += 160f;
                        screen.bindState();
                    }
                    screen.showPanel("view");
                });
                SystemClock.sleep(500);
                onMain(() -> {
                    before.set(positionAndCamera(screen, anchorId));
                    View label = findTitle(screen.getWindow().getDecorView(), "\u0423\u043f\u043e\u0440\u044f\u0434\u043e\u0447\u0438\u0442\u044c");
                    assertNotNull("Arrange action", label);
                    View tile = label;
                    while (!tile.isClickable() && tile.getParent() instanceof View) tile = (View) tile.getParent();
                    assertTrue(tile.performClick());
                });
                awaitArrange(screen);
                onMain(() -> {
                    assertAnchor(before.get(), positionAndCamera(screen, anchorId), "Manual arrange " + iteration);
                    assertCanonicalShape(screen.state, anchorId);
                    assertTrue("Existing links preserved", relationKeys(screen.state).containsAll(oldRelations.get()));
                });
            }
        } finally {
            MainActivity screen = activity;
            if (screen != null) onMain(() -> {
                screen.state = original;
                screen.finish();
            });
            store.save(original);
            SharedPreferences.Editor editor = preferences.edit();
            for (int i = 0; i < preferenceKeys.length; i++) {
                if (previous[i] == null) editor.remove(preferenceKeys[i]);
                else editor.putBoolean(preferenceKeys[i], previous[i]);
            }
            editor.commit();
            AppLanguage.setMode(context, language);
        }
    }

    private static void assertCanonicalShape(TreeState actual, String anchorId) {
        TreeState canonical = TreeStateCopier.copy(actual);
        TreeLayoutEngine.ArrangeResult result = TreeLayoutEngine.arrangeFresh(canonical, null);
        assertEquals("Canonical geometry available", TreeLayoutEngine.ArrangeStatus.APPLIED, result.status());
        Person actualAnchor = actual.people.get(anchorId);
        Person canonicalAnchor = canonical.people.get(anchorId);
        for (Person p : actual.people.values()) {
            Person expected = canonical.people.get(p.id);
            assertEquals("Rebuilt relative x", expected.x - canonicalAnchor.x,
                p.x - actualAnchor.x, .1f);
            assertEquals("Rebuilt relative y", expected.y - canonicalAnchor.y,
                p.y - actualAnchor.y, .1f);
        }
    }

    private static void add(TreeState state, String id, float x, float y) {
        Person p = new Person(id);
        p.name = id;
        p.x = x;
        p.y = y;
        state.people.put(id, p);
    }

    private static Set<String> relationKeys(TreeState state) {
        Set<String> result = new HashSet<>();
        for (Relation relation : state.links) {
            result.add(relation.id + "|" + relation.type + "|" + relation.from + "|" + relation.to);
        }
        return result;
    }

    private static float[] positionAndCamera(MainActivity screen, String anchorId) {
        Person p = screen.state.people.get(anchorId);
        assertNotNull(p);
        try {
            Field scale = TreeCanvasView.class.getDeclaredField("scale");
            Field x = TreeCanvasView.class.getDeclaredField("offsetX");
            Field y = TreeCanvasView.class.getDeclaredField("offsetY");
            scale.setAccessible(true);
            x.setAccessible(true);
            y.setAccessible(true);
            return new float[] {p.x, p.y, scale.getFloat(screen.treeView),
                x.getFloat(screen.treeView), y.getFloat(screen.treeView)};
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void assertAnchor(float[] before, float[] after, String label) {
        Log.i("ArrangeWorldQA", label + " before=" + java.util.Arrays.toString(before)
            + " after=" + java.util.Arrays.toString(after));
        assertEquals(label + " world x", before[0], after[0], .1f);
        assertEquals(label + " world y", before[1], after[1], .1f);
        assertEquals(label + " camera zoom", before[2], after[2], .0001f);
        assertEquals(label + " screen x", before[0]*before[2]+before[3], after[0]*after[2]+after[3], 1f);
        assertEquals(label + " screen y", before[1]*before[2]+before[4], after[1]*after[2]+after[4], 1f);
    }

    private void awaitArrange(MainActivity screen) throws Exception {
        Field field = MainActivity.class.getDeclaredField("arrangeInProgress");
        field.setAccessible(true);
        long end = SystemClock.uptimeMillis() + 20_000L;
        while (SystemClock.uptimeMillis() < end) {
            boolean[] active = {true};
            onMain(() -> {
                try { active[0] = field.getBoolean(screen); }
                catch (IllegalAccessException failure) { throw new AssertionError(failure); }
            });
            if (!active[0]) {
                getInstrumentation().waitForIdleSync();
                return;
            }
            SystemClock.sleep(50);
        }
        fail("Arrange did not finish");
    }

    private static View findTitle(View view, String title) {
        if (view.isShown() && view instanceof TextView text && title.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i=0;i<group.getChildCount();i++) {
                View result=findTitle(group.getChildAt(i), title);
                if (result != null) return result;
            }
        }
        return null;
    }

    private void onMain(Runnable action) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            try { action.run(); } catch (Throwable failure) { error.set(failure); }
        });
        if (error.get() != null) throw new AssertionError(error.get());
    }
}
