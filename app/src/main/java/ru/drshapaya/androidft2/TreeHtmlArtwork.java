package ru.drshapaya.androidft2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Streams sparse tiles from a detached Android renderer into the offline viewer. */
final class TreeHtmlArtwork implements AutoCloseable, TreeReadableExport.Artwork {
    private final TreeState state;
    private final TreeCanvasView renderer;
    private final int cardPadding;
    private final ByteArrayOutputStream cardBytes = new ByteArrayOutputStream();
    private Bitmap cardImage;
    private Canvas cardCanvas;
    private Bitmap detailsImage;
    private Canvas detailsCanvas;
    private static final float CARD_DENSITY = 2f;
    static final int TILE_SIZE = 640;
    static final int DETAILS_HEIGHT = 60;

    TreeHtmlArtwork(Context context, TreeState state, TreeMediaStore media, TreeReadableExport.HtmlStyles styles) {
        this.state = state;
        cardPadding = RewardCatalog.STANDARD.equals(styles.edges) ? 10 : 64;
        // Older records can have unplaced cards. Repair only the export snapshot.
        int index = 0;
        float strideX = TreeReadableExport.cardWidth(state) + TreeLayoutEngine.GRID;
        float strideY = TreeReadableExport.cardHeight(state) + TreeLayoutEngine.GRID;
        for (Person person : state.people.values()) {
            if (!supported(person.x)) person.x = (index % 8) * strideX;
            if (!supported(person.y)) person.y = (index / 8) * strideY;
            index++;
        }
        renderer = new TreeCanvasView(context);
        renderer.setState(state);
        renderer.setMediaStore(media);
        renderer.setTheme(state.theme);
        renderer.setCanvasStyle(styles.canvas);
        renderer.setCardStyle(styles.cards);
        renderer.setCardEdgeStyle(styles.edges);
        renderer.setLinkStyle(styles.lines);
        renderer.setCompactCards(state.compactCards);
        renderer.setHideDetails(true);
        renderer.setParentLineMode(state.parentLineMode);
        renderer.setFamilyLineMode(state.familyLineMode);
        renderer.setFontScale(state.fontScale);
    }

    private static boolean supported(float coordinate) {
        return Float.isFinite(coordinate) && Math.abs(coordinate) <= TreeLayoutEngine.MAX_SURFACE_SIZE;
    }

    @Override public int cardPadding() { return cardPadding; }

    @Override public Map<String, String> icons() throws IOException {
        Map<String, String> icons = new LinkedHashMap<>();
        icons.put("launcher", icon(R.mipmap.ic_launcher, 144, null));
        icons.put("brand", icon(R.drawable.app_icon, 144, null));
        AppThemePalette.setRenderTheme(state.theme);
        try {
            int tint = AppThemePalette.primary();
            icons.put("rustore", icon(R.drawable.ic_rustore, 72,
                AppThemePalette.isDark() ? Color.rgb(16, 41, 35) : Color.WHITE));
            icons.put("tree", icon(R.drawable.ic_nav_tree, 72, tint));
            icons.put("people", icon(R.drawable.ic_menu_people, 72, tint));
            icons.put("person", icon(R.drawable.ic_nav_card, 72, tint));
            icons.put("links", icon(R.drawable.ic_nav_links, 72, tint));
            icons.put("settings", icon(R.drawable.ic_nav_more, 72, tint));
            icons.put("fit", icon(R.drawable.ic_menu_fit, 72, tint));
            icons.put("root", icon(R.drawable.ic_menu_target, 72, tint));
            icons.put("close", icon(R.drawable.ic_menu_close, 72, tint));
            icons.put("ancestors", icon(R.drawable.ic_menu_ancestors, 72, tint));
            icons.put("descendants", icon(R.drawable.ic_menu_descendants, 72, tint));
            icons.put("minus", icon(R.drawable.ic_menu_zoom_out, 72, tint));
            icons.put("plus", icon(R.drawable.ic_menu_zoom_in, 72, tint));
            icons.put("branch", icon(R.drawable.ic_menu_branch, 72, tint));
            icons.put("profile", icon(R.drawable.ic_field_person, 72, tint));
            icons.put("memory", icon(R.drawable.ic_editor_archive, 72, tint));
            icons.put("note", icon(R.drawable.ic_field_note, 72, tint));
            icons.put("forward", icon(R.drawable.ic_menu_chevron_right, 72, tint));
            icons.put("search", icon(R.drawable.ic_menu_search, 72, tint));
            icons.put("language", icon(R.drawable.ic_menu_language, 72, tint));
            icons.put("light", icon(R.drawable.ic_menu_sun, 72, tint));
            icons.put("dark", icon(R.drawable.ic_menu_moon, 72, tint));
            icons.put("clean", icon(R.drawable.ic_menu_sparkles, 72, tint));
            icons.put("palette", icon(R.drawable.ic_menu_palette, 72, tint));
            icons.put("grid", icon(R.drawable.ic_menu_grid_lines, 72, tint));
            icons.put("grid-off", icon(R.drawable.ic_menu_grid_off, 72, tint));
            icons.put("straight", icon(R.drawable.ic_menu_straight_links, 72, tint));
            icons.put("eye", icon(R.drawable.ic_menu_eye, 72, tint));
            icons.put("eye-off", icon(R.drawable.ic_menu_eye_off, 72, tint));
            icons.put("check", icon(R.drawable.ic_menu_check, 72, tint));
        } finally {
            AppThemePalette.setRenderTheme(null);
        }
        return icons;
    }

    @Override public Map<String, String> fonts() throws IOException {
        Map<String, String> fonts = new LinkedHashMap<>();
        fonts.put("400", font("Regular"));
        fonts.put("700", font("Bold"));
        return fonts;
    }

    /** Latin and Cyrillic web subsets of the app's bundled Noto Sans fonts. */
    private String font(String style) throws IOException {
        try (InputStream input = renderer.getContext().getAssets().open("fonts/NotoSans-Web-" + style + ".woff")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return "data:font/woff;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
        }
    }

    private String icon(int resource, int pixels, Integer tint) throws IOException {
        Drawable drawable = renderer.getContext().getDrawable(resource);
        if (drawable == null) throw new IOException("HTML icon unavailable: " + resource);
        drawable = drawable.mutate();
        if (tint != null) drawable.setTint(tint);
        Bitmap png = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888);
        try {
            drawable.setBounds(0, 0, pixels, pixels);
            drawable.draw(new Canvas(png));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!png.compress(Bitmap.CompressFormat.PNG, 100, bytes)) throw new IOException("Could not encode HTML icon");
            return "data:image/png;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
        } finally {
            png.recycle();
        }
    }

    @Override public String card(Person person) throws IOException {
        String selected = state.selectedId;
        state.selectedId = "";
        AppThemePalette.setRenderTheme(state.theme);
        try {
            if (cardImage == null) {
                if (state.showQualityBadge) renderer.setQualityReports(TreeQualityAnalyzer.analyze(state).people);
                int width = Math.round((TreeReadableExport.cardWidth(state) + cardPadding * 2) * CARD_DENSITY);
                int height = Math.round((TreeReadableExport.cardHeight(state) + cardPadding * 2) * CARD_DENSITY);
                cardImage = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                cardCanvas = new Canvas(cardImage);
                cardCanvas.scale(CARD_DENSITY, CARD_DENSITY);
            }
            cardImage.eraseColor(Color.TRANSPARENT);
            RectF area = new RectF(person.x - cardPadding, person.y - cardPadding,
                person.x + TreeReadableExport.cardWidth(state) + cardPadding,
                person.y + TreeReadableExport.cardHeight(state) + cardPadding);
            renderer.drawHtmlLayer(cardCanvas, area, CARD_DENSITY, person);
            return encodeCardArtwork(cardImage);
        } finally {
            AppThemePalette.setRenderTheme(null);
            state.selectedId = selected;
        }
    }

    @Override public Map<String, String> cardDetails(Person person) throws IOException {
        Map<String, String> details = new LinkedHashMap<>();
        if (detailsImage == null) {
            int width = Math.round(TreeReadableExport.cardWidth(state) * CARD_DENSITY);
            detailsImage = Bitmap.createBitmap(width, Math.round(DETAILS_HEIGHT * CARD_DENSITY), Bitmap.Config.ARGB_8888);
            detailsCanvas = new Canvas(detailsImage);
            detailsCanvas.scale(CARD_DENSITY, CARD_DENSITY);
        }
        AppThemePalette.setRenderTheme(state.theme);
        try {
            detailsImage.eraseColor(Color.TRANSPARENT);
            if (renderer.drawHtmlCardDetails(detailsCanvas, person, DETAILS_HEIGHT, false)) {
                details.put("ru", encodeCardArtwork(detailsImage));
                if (!person.bornYear.trim().isEmpty() || !person.diedYear.trim().isEmpty()) {
                    detailsImage.eraseColor(Color.TRANSPARENT);
                    renderer.drawHtmlCardDetails(detailsCanvas, person, DETAILS_HEIGHT, true);
                    details.put("en", encodeCardArtwork(detailsImage));
                }
            }
        } finally {
            AppThemePalette.setRenderTheme(null);
        }
        return details;
    }

    private String encodeCardArtwork(Bitmap bitmap) throws IOException {
        cardBytes.reset();
        boolean webp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R;
        Bitmap.CompressFormat format = webp ? Bitmap.CompressFormat.WEBP_LOSSLESS : Bitmap.CompressFormat.PNG;
        if (!bitmap.compress(format, webp ? 75 : 100, cardBytes)) throw new IOException("Could not encode HTML card");
        return (webp ? "data:image/webp;base64," : "data:image/png;base64,")
            + Base64.encodeToString(cardBytes.toByteArray(), Base64.NO_WRAP);
    }

    @Override public void writeLinkVariants(Writer out) throws IOException {
        if (state.links.isEmpty()) return;
        String originalShape = "orthogonal".equals(state.parentLineMode) ? "orthogonal" : "smart";
        String originalOrigin = "individual".equals(state.familyLineMode) ? "individual" : "centered";
        boolean first = true;
        try {
            for (String shape : new String[] {"smart", "orthogonal"}) {
                renderer.setParentLineMode(shape);
                for (String origin : new String[] {"centered", "individual"}) {
                    if (shape.equals(originalShape) && origin.equals(originalOrigin)) continue;
                    renderer.setFamilyLineMode(origin);
                    if (!first) out.write(',');
                    first = false;
                    out.write("\"" + shape + "-" + origin + "\":[");
                    writeTiles(out);
                    out.write(']');
                }
            }
        } finally {
            renderer.setParentLineMode(originalShape);
            renderer.setFamilyLineMode(originalOrigin);
        }
    }

    @Override public void writeTiles(Writer out) throws IOException {
        if (state.people.isEmpty()) return;
        AppThemePalette.setRenderTheme(state.theme);
        try {
            Set<Point> tiles = renderer.htmlTileLocations(TILE_SIZE);
            if (tiles.isEmpty()) return;
            float pixelsPerWorld = tiles.size() <= 80 ? 2f : 1.25f;
            int pixelSize = Math.round(TILE_SIZE * pixelsPerWorld);
            Bitmap image = Bitmap.createBitmap(pixelSize, pixelSize, Bitmap.Config.ARGB_8888);
            try {
                writeTiles(out, tiles, image, pixelsPerWorld);
            } finally {
                image.recycle();
            }
        } finally {
            AppThemePalette.setRenderTheme(null);
        }
    }

    private void writeTiles(Writer out, Set<Point> tiles, Bitmap image, float pixelsPerWorld) throws IOException {
        Bitmap.CompressFormat format = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
        Canvas canvas = new Canvas(image);
        RectF bounds = new RectF();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean first = true;
        for (Point tile : tiles) {
            image.eraseColor(Color.TRANSPARENT);
            bounds.set(tile.x, tile.y, tile.x + TILE_SIZE, tile.y + TILE_SIZE);
            int previous = canvas.save();
            canvas.scale(pixelsPerWorld, pixelsPerWorld);
            renderer.drawHtmlLayer(canvas, bounds, pixelsPerWorld, null);
            canvas.restoreToCount(previous);
            bytes.reset();
            // Transparent WebP keeps native antialiasing and decorative gradients compact in a single HTML file.
            if (!image.compress(format, 94, bytes)) throw new IOException("Could not encode HTML artwork");
            if (!first) out.write(',');
            first = false;
            out.write("[" + tile.x + "," + tile.y + ",\"data:image/webp;base64,");
            out.write(Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
            out.write("\"]");
        }
    }

    @Override public void close() {
        if (cardImage != null) cardImage.recycle();
        if (detailsImage != null) detailsImage.recycle();
        renderer.releaseExportResources();
    }
}
