package ru.drshapaya.androidft2;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.test.InstrumentationTestCase;
import org.json.JSONObject;

/** Grid visibility is independent of the palette and of the image export options. */
public final class GridVisibilityTest extends InstrumentationTestCase {
    public void testLegacyAppearanceAndExplicitChoiceSurviveRoundTrip() throws Exception {
        TreeStore store = new TreeStore(getInstrumentation().getTargetContext());
        for (String theme : new String[]{"light", "dark", "clean", "print"}) {
            JSONObject legacy = new JSONObject().put("people", new JSONObject())
                .put("settings", new JSONObject().put("theme", theme));
            TreeState state = store.parse(legacy.toString());
            assertEquals(theme, "light".equals(theme) || "dark".equals(theme), state.gridVisible);
            for (boolean visible : new boolean[]{true, false}) {
                state.gridVisible = visible;
                TreeState restored = store.parse(store.toJson(state).toString());
                assertEquals(theme, visible, restored.gridVisible);
                assertEquals(theme, visible, TreeStateCopier.copy(restored).gridVisible);
            }
        }
    }

    public void testGridIsVisibleInEveryThemeAndCanBeHiddenOnWorkshopBackgrounds() {
        getInstrumentation().runOnMainSync(() -> {
            TreeCanvasView view = new TreeCanvasView(getInstrumentation().getTargetContext());
            TreeState state = new TreeState();
            view.setState(state);
            view.setGenerationLines(false);
            view.layout(0, 0, 320, 240);
            Bitmap hidden = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
            Bitmap visible = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
            Bitmap hiddenAgain = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
            try {
                for (String theme : new String[]{"light", "dark", "clean"}) {
                    view.setTheme(theme);
                    for (String background : new String[]{"standard", "canvas_background_paper",
                            "canvas_background_garden", "canvas_background_blueprint", "canvas_background_deep_blueprint",
                            "canvas_background_botanical"}) {
                        view.setCanvasStyle(background);
                        state.gridVisible = false;
                        view.draw(new Canvas(hidden));
                        state.gridVisible = true;
                        view.draw(new Canvas(visible));
                        assertFalse(theme + " / " + background + " must show the grid", hidden.sameAs(visible));
                        state.gridVisible = false;
                        view.draw(new Canvas(hiddenAgain));
                        assertTrue(theme + " / " + background + " must restore the background", hidden.sameAs(hiddenAgain));
                    }
                }
            } finally {
                hidden.recycle(); visible.recycle(); hiddenAgain.recycle();
                view.releaseExportResources();
            }
        });
    }

    public void testImageExportGridDoesNotDependOnScreenGridOrTheme() {
        getInstrumentation().runOnMainSync(() -> {
            TreeCanvasView view = new TreeCanvasView(getInstrumentation().getTargetContext());
            TreeState state = new TreeState();
            view.setState(state);
            view.setGenerationLines(false);
            Bitmap hidden = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
            Bitmap visible = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
            Bitmap repeated = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
            RectF bounds = new RectF(0, 0, 320, 240);
            try {
                for (String theme : new String[]{"light", "dark", "clean"}) {
                    view.setTheme(theme);
                    for (String background : new String[]{"standard", "canvas_background_blueprint", "canvas_background_deep_blueprint"}) {
                        view.setCanvasStyle(background);
                        state.gridVisible = false;
                        view.drawExport(new Canvas(hidden), bounds, false, 1f);
                        view.drawExport(new Canvas(visible), bounds, true, 1f);
                        assertFalse(theme + " / " + background, hidden.sameAs(visible));
                        state.gridVisible = true;
                        view.drawExport(new Canvas(repeated), bounds, false, 1f);
                        assertTrue("Export setting wins over screen setting", hidden.sameAs(repeated));
                    }
                }
            } finally {
                hidden.recycle(); visible.recycle(); repeated.recycle();
                view.releaseExportResources();
            }
        });
    }
}
