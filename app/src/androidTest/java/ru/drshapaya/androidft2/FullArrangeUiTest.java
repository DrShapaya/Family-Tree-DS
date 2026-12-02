package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.concurrent.atomic.AtomicReference;

public final class FullArrangeUiTest extends InstrumentationTestCase {
    public void testArrangeAtTopEdgeCanBeSavedAndUndoneFromUi() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        TreeStore store = new TreeStore(context);
        TreeState original = store.load();
        String language = AppLanguage.mode(context);
        SharedPreferences preferences = context.getSharedPreferences("androidft-ui", Context.MODE_PRIVATE);
        String trainingKey = "training_offer_handled";
        boolean hadTraining = preferences.contains(trainingKey);
        boolean training = preferences.getBoolean(trainingKey, false);
        MainActivity activity = null;
        try {
            AppLanguage.setMode(context, AppLanguage.RUSSIAN);
            preferences.edit().putBoolean(trainingKey, true).commit();
            TreeState sample = new TreeState();
            sample.onboardingCompleted = true;
            sample.rootId = "child";
            sample.selectedId = "child";
            add(sample, "grandparent", "Дедушка", 720f, 160f, false);
            add(sample, "parent", "Отец", 400f, 640f, false);
            add(sample, "child", "Ребёнок", 0f, 80f, true);
            sample.links.add(new Relation("first", "parent", "grandparent", "parent"));
            sample.links.add(new Relation("second", "parent", "parent", "child"));
            store.save(sample);

            activity = (MainActivity) getInstrumentation().startActivitySync(
                new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            TestStartup.await(getInstrumentation(), activity);
            MainActivity screen = activity;
            onMain(() -> {
                screen.showPanel("view");
                View label = findTitle(screen.getWindow().getDecorView(), "Упорядочить");
                assertNotNull("Arrange action", label);
                View tile = label;
                while (!tile.isClickable() && tile.getParent() instanceof View) tile = (View) tile.getParent();
                assertTrue(tile.performClick());
            });
            long end = SystemClock.uptimeMillis() + 15_000L;
            boolean saved = false;
            while (SystemClock.uptimeMillis() < end) {
                TreeState persisted = store.load();
                Person grandparent = persisted.people.get("grandparent");
                if (grandparent != null && grandparent.y == -880f) {
                    saved = true;
                    break;
                }
                SystemClock.sleep(75L);
            }
            assertTrue("Arranged coordinates saved", saved);

            onMain(() -> {
                Person pin = screen.state.people.get("child");
                assertTrue(pin.pinned);
                assertEquals(0f, pin.x, 0f);
                assertEquals(80f, pin.y, 0f);
                assertEquals(-880f, screen.state.people.get("grandparent").y, 0f);
                assertTrue(screen.treeView.imageExportBounds().top < 0f);
                screen.undo();
                assertEquals(160f, screen.state.people.get("grandparent").y, 0f);
                assertEquals(0, screen.state.workspaceTop);
                screen.redo();
                assertEquals(-880f, screen.state.people.get("grandparent").y, 0f);
                assertTrue(screen.state.workspaceTop < 0);
            });
        } finally {
            MainActivity screen = activity;
            if (screen != null) onMain(() -> {
                screen.state = original;
                screen.finish();
            });
            store.save(original);
            SharedPreferences.Editor editor = preferences.edit();
            if (hadTraining) editor.putBoolean(trainingKey, training);
            else editor.remove(trainingKey);
            editor.commit();
            AppLanguage.setMode(context, language);
        }
    }

    private static void add(TreeState state, String id, String name, float x, float y, boolean pinned) {
        Person person = new Person(id);
        person.name = name;
        person.x = x;
        person.y = y;
        person.pinned = pinned;
        state.people.put(id, person);
    }

    private static View findTitle(View view, String title) {
        if (view.isShown() && view instanceof TextView text && title.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = findTitle(group.getChildAt(i), title);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void onMain(Runnable action) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            try {
                action.run();
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError(error.get());
    }
}
