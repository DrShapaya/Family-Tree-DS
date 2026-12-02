package ru.drshapaya.androidft2;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class HtmlExportRenderingTest extends InstrumentationTestCase {
    public void testHtmlSaveUsesNativeCardsAndSelectedFamilyRouting() throws Exception {
        Intent launch = new Intent(getInstrumentation().getTargetContext(), MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        MainActivity activity = (MainActivity) getInstrumentation().startActivitySync(launch);
        TestStartup.await(getInstrumentation(), activity);
        TreeState previous = activity.state;
        String previousLanguage = AppLanguage.mode(activity);
        AppLanguage.setMode(activity, AppLanguage.RUSSIAN);
        TreeState sample = exampleTree();
        File output = new File(activity.getExternalMediaDirs()[0], "additional_test_output");
        assertTrue(output.isDirectory() || output.mkdirs());
        try {
            File individualFile = new File(output, "example.html");
            JSONObject individual = export(activity, sample, individualFile);
            JSONObject icons = individual.getJSONObject("icons");
            assertIcon(icons, "launcher", 144);
            assertIcon(icons, "brand", 144);
            assertIcon(icons, "rustore", 72);
            assertIcon(icons, "tree", 72);
            assertIcon(icons, "language", 72);
            assertIcon(icons, "light", 72);
            assertIcon(icons, "straight", 72);
            assertIcon(icons, "plus", 72);
            assertIcon(icons, "profile", 72);
            assertIcon(icons, "memory", 72);
            assertIcon(icons, "branch", 72);
            assertFalse(icons.getString("plus").equals(icons.getString("minus")));
            assertFalse(icons.getString("ancestors").equals(icons.getString("descendants")));
            JSONObject fonts = individual.getJSONObject("fonts");
            assertTrue(fonts.getString("400").startsWith("data:font/woff;base64,"));
            assertTrue(fonts.getString("700").startsWith("data:font/woff;base64,"));
            assertFalse(individual.getJSONObject("appearance").getBoolean("centered"));
            assertFalse(individual.getJSONObject("appearance").getBoolean("orthogonal"));
            assertEquals("deceased", individual.getJSONArray("people").getJSONObject(0).getString("lifeStatus"));
            JSONArray memories = individual.getJSONArray("people").getJSONObject(2).getJSONArray("memories");
            assertEquals("Поездка в Томск", memories.getJSONObject(0).getString("title"));
            JSONObject localizedDetails = individual.getJSONArray("people").getJSONObject(0).getJSONObject("cardDetails");
            assertFalse(localizedDetails.getString("ru").equals(localizedDetails.getString("en")));
            Bitmap englishDetails = decodeArtwork(localizedDetails.getString("en"));
            try {
                assertEquals(2 * TreeHtmlArtwork.DETAILS_HEIGHT, englishDetails.getHeight());
            } finally {
                englishDetails.recycle();
            }
            JSONObject variants = individual.getJSONObject("linkVariants");
            assertEquals(3, variants.length());
            assertFalse(hasInk(individual, individual.getJSONArray("tiles"), 220, 365));
            assertTrue(hasInk(individual, variants.getJSONArray("orthogonal-individual"), 220, 365));
            assertTrue(hasInk(individual, variants.getJSONArray("smart-centered"), 440, 300));
            assertCardArtwork(individual, 0);
            assertCardArtwork(individual, 3);
            assertFalse("Card art must be independent from the link layer", hasInk(individual, 110, 148));
            assertTrue("Individual curve starts below its parent", hasInk(individual, 221, 300));

            TreeState centeredState = TreeStateCopier.copy(sample);
            centeredState.familyLineMode = "centered";
            centeredState.parentLineMode = "orthogonal";
            centeredState.theme = "dark";
            JSONObject centered = export(activity, centeredState, new File(output, "centered-dark.html"));
            assertTrue(centered.getJSONObject("appearance").getBoolean("centered"));
            assertTrue(centered.getJSONObject("appearance").getBoolean("orthogonal"));
            assertFalse("Centered route should not leave the bottom of each partner", hasInk(centered, 221, 300));
            assertTrue("Centered route should descend from the middle of the pair", hasInk(centered, 440, 300));
        } finally {
            getInstrumentation().runOnMainSync(() -> {
                AppLanguage.setMode(activity, previousLanguage);
                activity.state = previous;
                activity.applyStateSettings();
                activity.finish();
            });
        }
    }

    private JSONObject export(MainActivity activity, TreeState state, File file) throws Exception {
        if (file.exists()) assertTrue(file.delete());
        getInstrumentation().runOnMainSync(() -> {
            activity.state = state;
            Intent result = new Intent().setData(Uri.fromFile(file));
            activity.onActivityResult(MainActivity.REQ_EXPORT_HTML, Activity.RESULT_OK, result);
        });
        long deadline = SystemClock.uptimeMillis() + 35_000;
        while (SystemClock.uptimeMillis() < deadline) {
            if (file.isFile()) {
                String html = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                if (html.trim().endsWith("</html>")) {
                    String marker = "<script type=\"application/json\" id=\"tree-data\">";
                    int start = html.indexOf(marker) + marker.length();
                    return new JSONObject(html.substring(start, html.indexOf("</script>", start)));
                }
            }
            SystemClock.sleep(200);
        }
        throw new AssertionError("HTML export did not finish");
    }

    private boolean hasInk(JSONObject data, int x, int y) throws Exception {
        return hasInk(data, data.getJSONArray("tiles"), x, y);
    }

    private boolean hasInk(JSONObject data, JSONArray tiles, int x, int y) throws Exception {
        int size = data.getJSONObject("appearance").getInt("tileSize");
        for (int i = 0; i < tiles.length(); i++) {
            JSONArray tile = tiles.getJSONArray(i);
            int dx = x - tile.getInt(0), dy = y - tile.getInt(1);
            if (dx < 0 || dy < 0 || dx >= size || dy >= size) continue;
            Bitmap image = decodeArtwork(tile.getString(2));
            try {
                int px = dx * image.getWidth() / size, py = dy * image.getHeight() / size;
                for (int row = Math.max(0, py-8); row < Math.min(image.getHeight(), py+9); row++) {
                    for (int column = Math.max(0, px-8); column < Math.min(image.getWidth(), px+9); column++) {
                        if (Color.alpha(image.getPixel(column, row)) > 100) return true;
                    }
                }
            } finally {
                image.recycle();
            }
        }
        return false;
    }

    private void assertCardArtwork(JSONObject data, int index) throws Exception {
        JSONObject person = data.getJSONArray("people").getJSONObject(index);
        JSONObject appearance = data.getJSONObject("appearance");
        assertEquals(0, person.getInt("x") % appearance.getInt("grid"));
        assertEquals(0, person.getInt("y") % appearance.getInt("grid"));
        Bitmap image = decodeArtwork(person.getString("card"));
        try {
            assertEquals((appearance.getInt("width") + 2*appearance.getInt("cardPadding"))*2, image.getWidth());
            assertEquals(255, Color.alpha(image.getPixel(image.getWidth()/2, image.getHeight()/2)));
            assertEquals(0, Color.alpha(image.getPixel(0, 0)));
        } finally {
            image.recycle();
        }
    }

    private Bitmap decodeArtwork(String source) {
        byte[] bytes = Base64.decode(source.substring(source.indexOf(',') + 1), Base64.DEFAULT);
        Bitmap image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        assertNotNull(image);
        return image;
    }

    private void assertIcon(JSONObject icons, String name, int size) throws Exception {
        String encoded = icons.getString(name);
        assertTrue(encoded.startsWith("data:image/png;base64,"));
        Bitmap bitmap = decodeArtwork(encoded);
        try {
            assertEquals(size, bitmap.getWidth());
            assertEquals(size, bitmap.getHeight());
        } finally {
            bitmap.recycle();
        }
    }

    private TreeState exampleTree() {
        TreeState tree = new TreeState();
        tree.theme = "light";
        tree.familyLineMode = "individual";
        tree.parentLineMode = "smart";
        tree.showLifeStatusBadge = true;
        String[] names = {"Соколов Николай", "Соколова Анна", "Соколов Алексей", "Соколова Мария"};
        int[] x = {80,520,280,640};
        int[] color = {0xff92badc,0xffe9c788,0xff84c7ae,0xffd9b3cb};
        for (int i = 0; i < names.length; i++) {
            Person person = new Person("p"+i);
            person.name = names[i];
            person.bornYear = String.valueOf(1935 + i*20);
            person.place = "Томск";
            person.x = x[i];
            person.y = i < 2 ? 120 : 520;
            person.color = color[i];
            tree.people.put(person.id, person);
        }
        tree.people.get("p0").diedYear = "2008";
        tree.people.get("p2").notes = "Пример семейной истории. Все сведения в этом дереве вымышлены.";
        Memory memory = new Memory();
        memory.id = "m_example";
        memory.title = "Поездка в Томск";
        memory.text = "Семья собралась вместе и гуляла по набережной.";
        memory.at = "1706702400000";
        tree.people.get("p2").memories.add(memory);
        tree.rootId = tree.selectedId = "p2";
        tree.addRelation("partner","p0","p1").status = PartnerStatus.DIVORCED;
        tree.addRelation("parent","p0","p2");
        tree.addRelation("parent","p1","p2");
        tree.addRelation("partner","p2","p3");
        return tree;
    }
}
