package ru.drshapaya.androidft2;

import static org.junit.Assert.*;
import java.io.StringReader;
import java.io.StringWriter;
import org.json.JSONObject;
import org.junit.Test;
import org.xml.sax.InputSource;

public class TreeReadableExportTest {
    @Test public void htmlGridChoiceIsIndependentOfTheme() throws Exception {
        TreeState state = tree();
        for (String theme : new String[]{"light", "dark", "clean"}) {
            state.theme = theme;
            for (boolean visible : new boolean[]{true, false}) {
                state.gridVisible = visible;
                StringWriter out = new StringWriter();
                TreeReadableExport.html(state, out, "__TREE_DATA__", false,
                    TreeReadableExport.HtmlStyles.STANDARD, p -> "", tiles -> {});
                JSONObject appearance = new JSONObject(out.toString()).getJSONObject("appearance");
                assertEquals(theme, appearance.getString("theme"));
                assertEquals(visible, appearance.getBoolean("gridVisible"));
            }
        }
    }

    private TreeState tree() {
        TreeState s=new TreeState();
        Person a=new Person("a\"&");a.name="Иван <Тест> & \"Семья\"";a.notes="</script><script>alert(1)</script>\nNext";
        a.bornYear="1950";a.bornMonth="04";a.bornDay="16";a.x=10;a.y=20;
        Person b=new Person("b");b.name="Ребёнок";b.x=20;b.y=400;
        s.people.put(a.id,a);s.people.put(b.id,b);s.rootId=a.id;s.addRelation("parent",a.id,b.id);
        return s;
    }
    @Test public void xmlIsWellFormedAndPreservesUnicodeLinksAndText() throws Exception {
        TreeState s=tree();StringWriter out=new StringWriter();TreeReadableExport.xml(s,out,p->"");
        javax.xml.parsers.DocumentBuilderFactory factory=javax.xml.parsers.DocumentBuilderFactory.newInstance();
        org.w3c.dom.Document doc=factory.newDocumentBuilder().parse(new InputSource(new StringReader(out.toString())));
        assertEquals(2,doc.getElementsByTagName("person").getLength());
        assertEquals(s.rootId,doc.getElementsByTagName("relationship").item(0).getAttributes().getNamedItem("from").getNodeValue());
        assertEquals(s.people.get(s.rootId).notes,doc.getElementsByTagName("notes").item(0).getTextContent());
        assertEquals("16",doc.getElementsByTagName("birth").item(0).getAttributes().getNamedItem("day").getNodeValue());
        assertEquals("A😀B",TreeReadableExport.escape("A\u0001😀B\uD800"));
    }
    @Test public void htmlDataCannotEscapeItsScriptElement() throws Exception {
        StringWriter out=new StringWriter();
        TreeReadableExport.html(tree(),out,"__TREE_DATA__",false,TreeReadableExport.HtmlStyles.STANDARD,
            p->"https://example.com/private.jpg", tiles -> {});
        assertFalse(out.toString().contains("</script>"));
        JSONObject data=new JSONObject(out.toString());
        assertEquals(2,data.getJSONArray("people").length());assertEquals(1,data.getJSONArray("links").length());
        assertEquals(tree().people.values().iterator().next().notes,data.getJSONArray("people").getJSONObject(0).getString("notes"));
        assertEquals("",data.getJSONArray("people").getJSONObject(0).getString("photo"));
        assertEquals("16.04.1950",data.getJSONArray("people").getJSONObject(0).getString("born"));
    }
    @Test public void acceptsOnlyEmbeddedRasterPortraits() {
        assertEquals("data:image/png;base64,YWJj",TreeReadableExport.safePhoto("data:image/png;base64,YWJj"));
        assertEquals("",TreeReadableExport.safePhoto("data:image/svg+xml;base64,YWJj"));
        assertEquals("",TreeReadableExport.safePhoto("javascript:alert(1)"));
    }

    @Test public void htmlPreservesAppearanceStatusesAndBothFamilyLayouts() throws Exception {
        TreeState state = tree();
        Person first = state.people.get(state.rootId);
        Person second = new Person("second");
        second.name = "Анна";
        second.gender = "female";
        second.lifeStatus = PersonLifeStatus.LIVING;
        second.x = 300;
        second.y = first.y;
        state.people.put(second.id, second);
        first.diedYear = "2020";
        first.color = 0xff1166cc;
        state.addRelation("parent", second.id, "b");
        state.addRelation("partner", first.id, second.id).status = PartnerStatus.DIVORCED;
        state.theme = "clean";
        state.compactCards = true;
        state.hideCardDetails = true;
        state.showLifeStatusBadge = true;
        Guide guide = new Guide();
        guide.axis = "v";
        guide.position = 240;
        guide.label = "Семейная ветвь";
        state.guides.add(guide);
        state.lifeStatusAppearance.setIcon(PersonLifeStatus.DECEASED, "ribbon");
        state.lifeStatusAppearance.setColor(PersonLifeStatus.DECEASED, "#114499");
        TreeReadableExport.HtmlStyles styles = new TreeReadableExport.HtmlStyles(
            "canvas_background_paper", "card_theme_archive", "card_edge_smoke", "link_style_ink");

        StringWriter centered = new StringWriter();
        TreeReadableExport.html(state, centered, "__TREE_DATA__", false, styles, p -> "",
            tiles -> tiles.write("[0,0,\"data:image/png;base64,YWJj\"]"));
        JSONObject data = new JSONObject(centered.toString());
        JSONObject appearance = data.getJSONObject("appearance");
        assertEquals("clean", appearance.getString("theme"));
        assertEquals("canvas_background_paper", appearance.getString("canvas"));
        assertEquals("card_theme_archive", appearance.getString("cards"));
        assertEquals("card_edge_smoke", appearance.getString("edges"));
        assertEquals("link_style_ink", appearance.getString("lines"));
        assertEquals(200, appearance.getInt("width"));
        assertEquals(120, appearance.getInt("height"));
        assertTrue(appearance.getBoolean("hideDetails"));
        assertTrue(appearance.getBoolean("showLifeStatusBadge"));
        assertFalse(appearance.getBoolean("orthogonal"));
        assertTrue(appearance.getBoolean("centered"));
        assertEquals(640, appearance.getInt("tileSize"));
        assertEquals("data:image/png;base64,YWJj", data.getJSONArray("tiles").getJSONArray(0).getString(2));
        JSONObject exportedGuide = data.getJSONArray("guides").getJSONObject(0);
        assertTrue(exportedGuide.getBoolean("vertical"));
        assertEquals(240, exportedGuide.getInt("position"));
        assertEquals(guide.label, exportedGuide.getString("label"));
        assertEquals("#1166CC", data.getJSONArray("people").getJSONObject(0).getString("color"));
        assertEquals("deceased", data.getJSONArray("people").getJSONObject(0).getString("lifeStatus"));
        assertEquals("living", data.getJSONArray("people").getJSONObject(2).getString("lifeStatus"));
        JSONObject badge = data.getJSONObject("badges").getJSONObject("deceased");
        assertEquals("ribbon", badge.getString("icon"));
        assertEquals("#114499", badge.getString("color"));
        assertEquals("divorced", data.getJSONArray("links").getJSONObject(2).getString("status"));

        state.parentLineMode = "orthogonal";
        state.familyLineMode = "individual";
        state.guidesVisible = false;
        StringWriter individual = new StringWriter();
        TreeReadableExport.html(state, individual, "__TREE_DATA__", true, styles, p -> "", tiles -> {});
        data = new JSONObject(individual.toString());
        assertTrue(data.getBoolean("english"));
        assertTrue(data.getJSONObject("appearance").getBoolean("orthogonal"));
        assertFalse(data.getJSONObject("appearance").getBoolean("centered"));
        assertFalse(data.getJSONObject("appearance").getBoolean("generationLines"));
        assertEquals(1, data.getJSONArray("guides").length());
    }

    @Test public void generatesOfflinePreviewWithActualTemplate() throws Exception {
        java.nio.file.Path template=java.nio.file.Paths.get("src/main/assets/tree-export.html");
        if(!java.nio.file.Files.exists(template)) template=java.nio.file.Paths.get("app/src/main/assets/tree-export.html");
        TreeState s=new TreeState();String[] names={"Соколов Николай","Соколова Анна","Соколов Михаил","Соколова Елена","Соколов Алексей","Соколова Мария"};
        for(int i=0;i<names.length;i++){Person p=new Person("p"+i);p.name=names[i];p.bornYear=""+(1935+i*10);p.place="Томск";p.x=100+(i%2)*380;p.y=100+(i/2)*300;s.people.put(p.id,p);}
        s.showLifeStatusBadge = true;
        s.people.get("p0").diedYear = "2008";
        s.people.get("p0").color = 0xff92badc;
        s.people.get("p1").color = 0xffe9c788;
        s.people.get("p2").color = 0xff92badc;
        s.people.get("p3").color = 0xffd9b3cb;
        s.people.get("p5").color = 0xffacd496;
        s.rootId="p4";s.people.get("p4").notes="Пример семейной истории.\nВсе сведения в этом дереве вымышлены.";
        for(int i=0;i<6;i+=2)s.addRelation("partner","p"+i,"p"+(i+1));
        s.addRelation("parent","p0","p2");s.addRelation("parent","p1","p2");s.addRelation("parent","p2","p4");s.addRelation("parent","p3","p4");
        java.nio.file.Path output=java.nio.file.Paths.get("build/reports/readable-export/template-check.html");
        java.nio.file.Files.createDirectories(output.getParent());
        try(java.io.Writer writer=java.nio.file.Files.newBufferedWriter(output,java.nio.charset.StandardCharsets.UTF_8)){
            TreeReadableExport.html(s,writer,new String(java.nio.file.Files.readAllBytes(template),java.nio.charset.StandardCharsets.UTF_8),
                false,TreeReadableExport.HtmlStyles.STANDARD,p->"", tiles -> {});
        }
        String html=new String(java.nio.file.Files.readAllBytes(output),java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(html.contains("__TREE_DATA__"));assertTrue(html.contains("connect-src 'none'"));
    }
}
