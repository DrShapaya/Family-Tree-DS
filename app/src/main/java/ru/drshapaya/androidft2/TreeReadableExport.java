package ru.drshapaya.androidft2;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.io.Writer;
import java.util.Collections;
import java.util.Map;

/** Offline presentation exports; .ftree remains the lossless backup format. */
final class TreeReadableExport {
    interface Photos { String portrait(Person person) throws Exception; }
    interface Artwork {
        void writeTiles(Writer out) throws IOException;
        default void writeLinkVariants(Writer out) throws IOException {}
        default int cardPadding() { return 0; }
        default String card(Person person) throws IOException { return ""; }
        default Map<String, String> cardDetails(Person person) throws IOException { return Collections.emptyMap(); }
        default Map<String, String> icons() throws IOException { return Collections.emptyMap(); }
        default Map<String, String> fonts() throws IOException { return Collections.emptyMap(); }
    }

    static final class HtmlStyles {
        static final HtmlStyles STANDARD = new HtmlStyles(
            RewardCatalog.STANDARD, RewardCatalog.STANDARD, RewardCatalog.STANDARD, RewardCatalog.STANDARD);
        final String canvas, cards, edges, lines;

        HtmlStyles(String canvas, String cards, String edges, String lines) {
            this.canvas = canvas;
            this.cards = cards;
            this.edges = edges;
            this.lines = lines;
        }
    }

    static float cardWidth(TreeState state) {
        return state.compactCards ? TreeLayoutEngine.GRID * 5 : TreeLayoutEngine.CARD_W;
    }

    static float cardHeight(TreeState state) {
        return state.compactCards ? TreeLayoutEngine.GRID * 3 : TreeLayoutEngine.CARD_H;
    }

    static void html(TreeState state, Writer out, String template, boolean english, HtmlStyles styles, Photos photos,
                     Artwork artwork) throws Exception {
        String marker = "__TREE_DATA__";
        int split = template.indexOf(marker);
        if (split < 0) throw new IOException("HTML template is missing its data marker");
        float grid = TreeLayoutEngine.GRID;
        float width = cardWidth(state);
        float height = cardHeight(state);
        JSONObject appearance = new JSONObject().put("theme", state.theme)
            .put("gridVisible", state.gridVisible)
            .put("canvas", styles.canvas).put("cards", styles.cards).put("edges", styles.edges).put("lines", styles.lines)
            .put("width", width).put("height", height).put("grid", grid).put("compact", state.compactCards)
            .put("fontScale", Float.isFinite(state.fontScale) ? state.fontScale : 1f)
            .put("hideDetails", state.hideCardDetails).put("generationLines", state.guidesVisible)
            .put("orthogonal", "orthogonal".equals(state.parentLineMode))
            .put("centered", !"individual".equals(state.familyLineMode))
            .put("tileSize", TreeHtmlArtwork.TILE_SIZE)
            .put("cardPadding", artwork.cardPadding())
            .put("detailsHeight", TreeHtmlArtwork.DETAILS_HEIGHT)
            .put("showLifeStatusBadge", state.showLifeStatusBadge);
        out.write(template.substring(0, split));
        out.write("{\"english\":" + english + ",\"root\":" + json(JSONObject.quote(state.rootId))
            + ",\"selected\":" + json(JSONObject.quote(state.selectedId))
            + ",\"appearance\":" + json(appearance.toString())
            + ",\"icons\":" + json(new JSONObject(artwork.icons()).toString())
            + ",\"fonts\":" + json(new JSONObject(artwork.fonts()).toString()) + ",\"people\":[");
        int index = 0;
        for (Person p : state.people.values()) {
            if (index > 0) out.write(",");
            String lifeStatus = PersonLifeStatus.resolve(p);
            JSONObject person = new JSONObject().put("id", p.id).put("name", PersonNames.display(p, state.useMaidenNames))
                .put("fullName", p.name).put("maidenName", p.maidenName)
                .put("born", date(p, true)).put("died", date(p, false)).put("place", p.place)
                .put("gender", p.gender).put("lifeStatus", lifeStatus).put("color", TreeState.colorString(p.color))
                .put("notes", p.notes).put("photo", safePhoto(photos.portrait(p)))
                .put("card", artwork.card(p))
                .put("cardDetails", new JSONObject(artwork.cardDetails(p)))
                .put("avatarScale", Float.isFinite(p.avatarScale) ? p.avatarScale : 1f)
                .put("avatarX", Float.isFinite(p.avatarOffsetX) ? p.avatarOffsetX : 0f)
                .put("avatarY", Float.isFinite(p.avatarOffsetY) ? p.avatarOffsetY : 0f)
                .put("x", Float.isFinite(p.x) ? p.x : (index % 8) * (width + grid))
                .put("y", Float.isFinite(p.y) ? p.y : (index / 8) * (height + grid));
            JSONArray memories = new JSONArray();
            for (Memory memory : p.memories) {
                memories.put(new JSONObject().put("title", memory.title).put("text", memory.text).put("date", memory.at));
            }
            person.put("memories", memories);
            out.write(json(person.toString()));
            index++;
        }
        LifeStatusAppearance badges = state.lifeStatusAppearance;
        JSONObject badgeStyles = new JSONObject().put("style", badges.style);
        for (String status : new String[] {PersonLifeStatus.LIVING, PersonLifeStatus.DECEASED, PersonLifeStatus.UNKNOWN}) {
            badgeStyles.put(status, new JSONObject().put("icon", badges.icon(status)).put("color", badges.color(status)));
        }
        JSONArray guides = new JSONArray();
        for (Guide guide : state.guides) {
            if (Float.isFinite(guide.position)) {
                guides.put(new JSONObject().put("vertical", "v".equals(guide.axis))
                    .put("position", guide.position).put("color", guide.color).put("label", guide.label));
            }
        }
        out.write("],\"badges\":" + json(badgeStyles.toString()) + ",\"guides\":" + json(guides.toString())
            + ",\"links\":[");
        boolean first = true;
        for (Relation r : state.links) {
            if (!state.people.containsKey(r.from) || !state.people.containsKey(r.to)) continue;
            if (!first) out.write(",");
            first = false;
            out.write(json(new JSONObject().put("from", r.from).put("to", r.to).put("type", r.type)
                .put("status", PartnerStatus.normalize(r.status)).toString()));
        }
        out.write("],\"tiles\":[");
        artwork.writeTiles(out);
        out.write("],\"linkVariants\":{");
        artwork.writeLinkVariants(out);
        out.write("}}");
        out.write(template.substring(split + marker.length()));
    }

    static void xml(TreeState state, Writer out, Photos photos) throws Exception {
        out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        out.write("<family-tree xmlns=\"urn:family-tree-ds:export:1\" version=\"1\" root=\"" + escape(state.rootId) + "\">\n<people>\n");
        for (Person p : state.people.values()) {
            out.write("<person id=\"" + escape(p.id) + "\">\n");
            field(out, "name", p.name);
            field(out, "surname", p.surname); field(out, "given-name", p.givenName);
            field(out, "patronymic", p.patronymic); field(out, "maiden-name", p.maidenName);
            field(out, "name-parts-set", String.valueOf(p.namePartsSet));
            field(out, "maiden-name-enabled", String.valueOf(p.maidenNameEnabled));
            field(out, "surname-display", p.surnameDisplay);
            field(out, "gender", p.gender);
            field(out, "life-status", PersonLifeStatus.normalize(p.lifeStatus));
            xmlDate(out, "birth", p.bornDay, p.bornMonth, p.bornYear, p.born);
            xmlDate(out, "death", p.diedDay, p.diedMonth, p.diedYear, p.died);
            field(out, "birth-place", p.place);
            field(out, "notes", p.notes);
            String photo = safePhoto(photos.portrait(p));
            if (!photo.isEmpty()) field(out, "portrait", photo);
            if (Float.isFinite(p.x) && Float.isFinite(p.y)) out.write("<position x=\"" + p.x + "\" y=\"" + p.y + "\"/>\n");
            out.write("<memories>\n");
            for (Memory m : p.memories) {
                out.write("<memory id=\"" + escape(m.id) + "\" type=\"" + escape(m.type) + "\">\n");
                field(out, "title", m.title); field(out, "text", m.text); field(out, "date", m.at);
                out.write("</memory>\n");
            }
            out.write("</memories>\n</person>\n");
        }
        out.write("</people>\n<relationships>\n");
        for (Relation r : state.links) if (state.people.containsKey(r.from) && state.people.containsKey(r.to)) {
            out.write("<relationship id=\"" + escape(r.id) + "\" type=\"" + escape(r.type)
                + "\" from=\"" + escape(r.from) + "\" to=\"" + escape(r.to) + "\" side=\"" + escape(r.side) + "\" status=\"" + escape(PartnerStatus.normalize(r.status)) + "\"/>\n");
        }
        out.write("</relationships>\n");
        field(out, "use-maiden-names", String.valueOf(state.useMaidenNames));
        field(out, "show-quality-badge", String.valueOf(state.showQualityBadge));
        field(out, "show-life-status-badge", String.valueOf(state.showLifeStatusBadge));
        field(out, "life-status-appearance", state.lifeStatusAppearance.encode());
        out.write("</family-tree>\n");
    }

    private static void xmlDate(Writer out, String tag, String day, String month, String year, String text) throws IOException {
        out.write("<" + tag + " day=\"" + escape(day) + "\" month=\"" + escape(month) + "\" year=\"" + escape(year) + "\">" + escape(text) + "</" + tag + ">\n");
    }
    private static void field(Writer out, String tag, String value) throws IOException {
        out.write("<" + tag + ">" + escape(value) + "</" + tag + ">\n");
    }
    static String date(Person p, boolean birth) {
        String d = birth ? p.bornDay : p.diedDay, m = birth ? p.bornMonth : p.diedMonth, y = birth ? p.bornYear : p.diedYear;
        if (!d.isEmpty() && !m.isEmpty() && !y.isEmpty()) return d + "." + m + "." + y;
        if (!m.isEmpty() && !y.isEmpty()) return m + "." + y;
        return !y.isEmpty() ? y : (birth ? p.born : p.died);
    }
    static String json(String value) {
        return value.replace("&", "\\u0026").replace("<", "\\u003c").replace(">", "\\u003e")
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }
    static String safePhoto(String value) {
        return value != null && value.matches("(?s)^data:image/(jpeg|png|webp|gif|bmp);base64,[A-Za-z0-9+/=\\r\\n]+$") ? value : "";
    }
    static String escape(String text) {
        StringBuilder out = new StringBuilder();
        if (text == null) return "";
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i); i += Character.charCount(c);
            if (!(c == 9 || c == 10 || c == 13 || (c >= 32 && c <= 0xd7ff) || (c >= 0xe000 && c <= 0xfffd) || (c >= 0x10000 && c <= 0x10ffff))) continue;
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\'': out.append("&apos;"); break;
                default: out.appendCodePoint(c);
            }
        }
        return out.toString();
    }
}
