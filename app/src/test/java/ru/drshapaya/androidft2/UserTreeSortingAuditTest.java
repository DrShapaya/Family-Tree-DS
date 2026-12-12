package ru.drshapaya.androidft2;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Opt-in audit of original local trees. No private fixtures are committed. */
public final class UserTreeSortingAuditTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private TreeStore store;
    private Path output;

    @Test(timeout = 600_000L) public void auditLocalTrees() throws Exception {
        String manifest = System.getenv("ANDROIDFT_SORT_AUDIT_FILES");
        Assume.assumeTrue("Set ANDROIDFT_SORT_AUDIT_FILES to a JSON array of input paths", manifest != null);
        store = new TreeStore(new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return folder.getRoot(); }
        });
        output = Paths.get("build", "sorting-audit");
        Files.createDirectories(output);
        JSONArray files = new JSONArray(readText(Paths.get(manifest)));
        JSONArray results = new JSONArray();
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < files.length(); i++) {
            Path path = Paths.get(files.getString(i));
            String name = path.getFileName().toString();
            TreeState original = read(path);
            save(original, i + "-before");
            JSONObject row = new JSONObject().put("file", name).put("people", original.people.size())
                .put("links", original.links.size()).put("before", metrics(original));
            results.put(row);
            TreeState arranged = TreeStateCopier.copy(original);
            long start = System.nanoTime();
            TreeLayoutEngine.ArrangeResult result = TreeLayoutEngine.arrangeFresh(arranged, null);
            row.put("milliseconds", (System.nanoTime() - start) / 1_000_000L)
                .put("status", result.status().name()).put("after", metrics(arranged));
            if (result.problem() != null) row.put("problem", result.problem().code);
            row.put("dataPreserved", canonical(content(original)).equals(canonical(content(arranged))));
            save(arranged, i + "-arranged");
            TreeState repeat = TreeStateCopier.copy(arranged);
            row.put("repeatStatus", TreeLayoutEngine.arrangeFresh(repeat, null).status().name())
                .put("repeatMoved", moved(arranged, repeat));
            TreeState scrambled = TreeStateCopier.copy(original);
            for (Person p : scrambled.people.values()) { p.x = 80; p.y = 80; }
            row.put("pileStatus", TreeLayoutEngine.arrangeFresh(scrambled, null).status().name())
                .put("pileMoved", moved(arranged, scrambled));
            TreeState reversed = TreeStateCopier.copy(original);
            Collections.reverse(reversed.links);
            row.put("reverseLinksStatus", TreeLayoutEngine.arrangeFresh(reversed, null).status().name())
                .put("reverseLinksMoved", moved(arranged, reversed));
            save(reversed, i + "-reverse-links");
            TreeState reversePeople = TreeStateCopier.copy(original);
            List<Person> people = new ArrayList<>(reversePeople.people.values());
            Collections.reverse(people); reversePeople.people.clear();
            for (Person p : people) reversePeople.people.put(p.id, p);
            row.put("reversePeopleStatus", TreeLayoutEngine.arrangeFresh(reversePeople, null).status().name())
                .put("reversePeopleMoved", moved(arranged, reversePeople));
            TreeState shuffled = TreeStateCopier.copy(original);
            Collections.shuffle(shuffled.links, new Random(86));
            row.put("shuffleStatus", TreeLayoutEngine.arrangeFresh(shuffled, null).status().name())
                .put("shuffledMoved", moved(arranged, shuffled));
            TreeState pinned = TreeStateCopier.copy(arranged);
            Person pin = pinned.people.get(pinned.rootId);
            pin.pinned = true;
            float px = pin.x, py = pin.y;
            row.put("pinStatus", TreeLayoutEngine.arrangeFresh(pinned, null).status().name())
                .put("pinPreserved", pin.x == px && pin.y == py && pin.pinned)
                .put("pinned", metrics(pinned));
            row.put("pinMoved", moved(arranged, pinned));
            save(pinned, i + "-pinned");
            if (name.equals("03family-tree-2026-11-27.ftree")) {
                checkMarkedBranches(arranged, row, failures);
            }
            if (name.equals("family-tree-2026-08-22.ftree")) {
                float gap = Math.abs(x(arranged, "p_mrc9eaa7_um39au") - x(arranged, "p_mrc9br2r_qdhikr"))
                    - TreeLayoutEngine.CARD_W;
                row.put("reportedPartnerGap", gap);
                if (gap != TreeLayoutEngine.GRID) failures.add(name + " split couple: " + gap);
                Set<String> siblings = Set.of("p_mrc9br2r_qdhikr", "p_mrcb97fv_w02d5s");
                float siblingSpan = Math.abs(x(arranged, "p_mrc9br2r_qdhikr") - x(arranged, "p_mrcb97fv_w02d5s"));
                FamilyLayoutGraph graph = FamilyLayoutGraph.from(arranged);
                LayoutSnapshot snapshot = LayoutSnapshot.capture(arranged);
                int intrusions = FamilyBandRepair.intrusions(graph, snapshot, siblings);
                row.put("reportedSiblingSpan", siblingSpan).put("reportedSiblingIntrusions", intrusions);
                // Allow the four extra grid cells restored between the two neighboring couples.
                if (intrusions > 6 || (intrusions == 6 && siblingSpan > 4080)) {
                    failures.add(name + " gap between the reported siblings: " + siblingSpan
                        + ", intrusions: " + intrusions);
                }
                Set<String> sharedParentChildren = Set.of("p_mrc9ls8m_p211v0", "p_mrc9ltyx_mj0n4y", "p_mrc9lmp5_3d1679");
                int continuingChildIntrusions = FamilyBandRepair.intrusions(graph, snapshot, sharedParentChildren);
                row.put("reportedContinuingChildIntrusions", continuingChildIntrusions);
                if (row.getJSONObject("after").getInt("tears") - continuingChildIntrusions > 23
                    || continuingChildIntrusions > 7) {
                    failures.add(name + " a family outside the regrouped terminal band regressed");
                }
                float acrossCouples = x(arranged, "p_mrgi2gc8_ow11t2") - x(arranged, "p_mrc9br2r_qdhikr")
                    - TreeLayoutEngine.CARD_W;
                float rightBranchGap = x(arranged, "p_mrggude5_xyj2ra") - x(arranged, "p_mrgivlw0_mfb89x")
                    - TreeLayoutEngine.CARD_W;
                row.put("reportedCoupleSeparation", acrossCouples).put("reportedRightBranchGap", rightBranchGap);
                if (acrossCouples < 5 * TreeLayoutEngine.GRID) failures.add(name + " neighboring couples are too close");
                if (rightBranchGap > 5 * TreeLayoutEngine.GRID) failures.add(name + " right branch remains separated");
                float halfSiblingGap = Math.abs(x(arranged, "p_mrgghfca_zt4nru") - x(arranged, "p_mrc9ls8m_p211v0"))
                    - TreeLayoutEngine.CARD_W;
                float leafGap = x(arranged, "p_mrc9ltyx_mj0n4y") - x(arranged, "p_mrc9ls8m_p211v0") - TreeLayoutEngine.CARD_W;
                row.put("reportedHalfSiblingGap", halfSiblingGap);
                if (halfSiblingGap != TreeLayoutEngine.GRID || leafGap != TreeLayoutEngine.GRID) {
                    failures.add(name + " terminal half siblings were not placed consecutively");
                }
                float outerParentOffset = Math.abs(x(arranged, "p_mrdhtmmf_6ulvf0") - x(arranged, "p_mrdhzwe8_tt9xyk"));
                float outerParentsToChild = Math.abs((x(arranged, "p_mrdebe0u_z3mrrn")
                    + x(arranged, "p_4877614a42b0497396d227daed3267a2")) / 2 - x(arranged, "p_mrcat19n_7pnyut"));
                row.put("reportedOuterParentOffset", outerParentOffset).put("reportedOuterParentsToChild", outerParentsToChild);
                if (outerParentOffset > TreeLayoutEngine.GRID || outerParentsToChild > 1300) {
                    failures.add(name + " detached exterior ancestry");
                }
                float outerGrandparentsGap = x(arranged, "p_mrdfivrd_q4an3g") - x(arranged, "p_mrjt261b_hmefxn")
                    - TreeLayoutEngine.CARD_W;
                float outerJunctionGap = x(arranged, "p_mrdhtmmf_6ulvf0") - x(arranged, "p_mrgglie9_t09rxu")
                    - TreeLayoutEngine.CARD_W;
                float outerFamilyGap = x(arranged, "p_mrdfoui6_lhyyz1") - x(arranged, "p_mrhq10zb_hxg9qs")
                    - TreeLayoutEngine.CARD_W;
                float outerChildRowGap = x(arranged, "p_mrdhzwe8_tt9xyk") - x(arranged, "p_mrggltsz_wig68z")
                    - TreeLayoutEngine.CARD_W;
                row.put("reportedOuterGrandparentsGap", outerGrandparentsGap)
                    .put("reportedOuterJunctionGap", outerJunctionGap)
                    .put("reportedOuterFamilyGap", outerFamilyGap).put("reportedOuterChildRowGap", outerChildRowGap);
                float innerUpperGap = x(arranged, "p_mrdh1e8o_3wxmh2") - x(arranged, "p_mrdfoui6_0plt07")
                    - TreeLayoutEngine.CARD_W;
                float innerMiddleGap = x(arranged, "p_mrdebe0u_jrrap3") - x(arranged, "p_mrdhtmmf_6ulvf0")
                    - TreeLayoutEngine.CARD_W;
                float rootHouseholdGap = x(arranged, "p_mrc9lmp5_3d1679") - x(arranged, "p_mrgh2wua_u973xl")
                    - TreeLayoutEngine.CARD_W;
                row.put("reportedInnerUpperGap", innerUpperGap).put("reportedInnerMiddleGap", innerMiddleGap)
                    .put("reportedRootHouseholdGap", rootHouseholdGap);
                if (innerUpperGap != 5 * TreeLayoutEngine.GRID || innerMiddleGap != 5 * TreeLayoutEngine.GRID
                    || rootHouseholdGap != 5 * TreeLayoutEngine.GRID) {
                    failures.add(name + " gap within the blue family branch or before the root household");
                }
                if (row.getJSONObject("after").getInt("crossings") > 15) {
                    failures.add(name + " crossings increased after reconnecting the root household");
                }
                if (outerGrandparentsGap > 12 * TreeLayoutEngine.GRID || outerJunctionGap != 5 * TreeLayoutEngine.GRID
                    || outerFamilyGap != 5 * TreeLayoutEngine.GRID || outerChildRowGap > 8 * TreeLayoutEngine.GRID) {
                    failures.add(name + " empty corridor at exterior ancestry");
                }
                TreeState alternateRoot = TreeStateCopier.copy(original);
                String root = alternateRoot.people.keySet().iterator().next();
                alternateRoot.rootId = root;
                TreeLayoutEngine.ArrangeResult alternate = TreeLayoutEngine.arrangeFresh(alternateRoot, null);
                row.put("alternateRootStatus", alternate.status().name());
                if (alternate.status() != TreeLayoutEngine.ArrangeStatus.APPLIED || !root.equals(alternateRoot.rootId)) {
                    failures.add(name + " could not arrange with the alternate root");
                }
            }
            if (original.people.size() < 201) {
                TreeState augmented = TreeStateCopier.copy(original);
                int targetSize = original.people.size() < 120 ? 120 : 201;
                while (augmented.people.size() < targetSize) {
                    Person unrelated = new Person("audit-isolated-" + augmented.people.size());
                    unrelated.name = unrelated.id; augmented.people.put(unrelated.id, unrelated);
                }
                row.put("unrelatedTargetSize", targetSize)
                    .put("unrelatedStatus", TreeLayoutEngine.arrangeFresh(augmented, null).status().name())
                    .put("unrelatedOriginalMoved", moved(arranged, augmented)).put("unrelated", metrics(augmented));
                save(augmented, i + "-unrelated");
                if (moved(arranged, augmented) != 0) failures.add(name + " isolated cards changed its layout");
            }
            JSONArray selectedChecks = new JSONArray();
            int checked = 0;
            for (FamilyLayoutGraph.ParentFamily family : FamilyLayoutGraph.from(arranged).parentFamilies) {
                if (checked >= 12 || family.children.size() < 2) continue;
                TreeState selected = TreeStateCopier.copy(arranged);
                Set<String> scope = new LinkedHashSet<>(family.parents); scope.addAll(family.children);
                boolean ok = TreeLayoutEngine.rebuildSelected(selected, scope, family.children.iterator().next(), null);
                JSONObject check = new JSONObject().put("scope",scope).put("success",ok)
                    .put("metrics",metrics(selected));
                int outsideMoved = 0;
                for (Person p : arranged.people.values()) if (!scope.contains(p.id)) {
                    Person next = selected.people.get(p.id);
                    if (p.x != next.x || p.y != next.y) outsideMoved++;
                }
                check.put("outsideMoved",outsideMoved); selectedChecks.put(check);
                if (checked == 0) save(selected, i + "-selected");
                checked++;
            }
            row.put("selectedChecks",selectedChecks);
            JSONArray additions = new JSONArray();
            for (String action : new String[]{"children", "siblings", "partner"}) {
                TreeState added = TreeStateCopier.copy(arranged);
                Person anchor = added.people.get(added.rootId);
                Person extra = new Person("audit-addition"); extra.name = extra.id;
                extra.x = anchor.x + 320; extra.y = anchor.y;
                added.people.put(extra.id, extra);
                String type = "children".equals(action) ? "parent" : "siblings".equals(action) ? "sibling" : "partner";
                added.links.add(new Relation("audit-link",type,anchor.id,extra.id));
                if ("siblings".equals(action)) {
                    for (String parent : FamilyLayoutGraph.from(arranged).parentsByChild.getOrDefault(anchor.id,Collections.emptySet()))
                        added.links.add(new Relation("audit-link-" + parent,"parent",parent,extra.id));
                }
                TreeState automatic = TreeStateCopier.copy(added);
                String automaticStatus = TreeLayoutEngine.arrangeFresh(automatic,null).status().name();
                long additionStart = System.nanoTime();
                TreeLayoutEngine.layoutAfterAddition(added,Collections.singleton(extra.id),anchor.id,action);
                additions.put(new JSONObject().put("action",action).put("metrics",metrics(added))
                    .put("productionAutoStatus",automaticStatus).put("productionAutoMetrics",metrics(automatic))
                    .put("milliseconds",(System.nanoTime()-additionStart)/1_000_000L));
                save(added, i + "-add-" + action);
            }
            row.put("additions",additions);
            if (i == 2 || i == 3) {
                JSONArray boundaryChecks = new JSONArray();
                for (int targetSize : i == 2 ? new int[]{199,200,201} : new int[]{119,120,121}) {
                    TreeState variant = TreeStateCopier.copy(original);
                    while (variant.people.size() < targetSize) {
                        Person p = new Person("audit-isolated-" + variant.people.size()); p.name = p.id;
                        variant.people.put(p.id,p);
                    }
                    String status = TreeLayoutEngine.arrangeFresh(variant,null).status().name();
                    boundaryChecks.put(new JSONObject().put("size",targetSize).put("status",status)
                        .put("originalMoved",moved(arranged, variant)).put("metrics",metrics(variant)));
                    save(variant,i + "-size-" + targetSize);
                }
                row.put("boundaryChecks",boundaryChecks);
            }
            TreeState cancelled = TreeStateCopier.copy(original);
            TreeLayoutEngine.ArrangeResult cancellation = TreeLayoutEngine.arrangeFresh(cancelled,
                new TreeLayoutEngine.RebuildProgress() {
                    boolean cancel;
                    public boolean isCancelled() { return cancel; }
                    public void onProgress(int current, int total, String detail) {
                        if (current >= total * .5) cancel = true;
                    }
                });
            row.put("cancelStatus", cancellation.status().name())
                .put("cancelRestored", canonical(stable(original)).equals(canonical(stable(cancelled))));
            Files.write(output.resolve("results.json"), results.toString(2).getBytes(StandardCharsets.UTF_8));
            System.out.println("SORT_AUDIT " + row);
            if (result.status() != TreeLayoutEngine.ArrangeStatus.APPLIED
                || !row.getBoolean("dataPreserved") || row.getInt("repeatMoved") != 0
                || row.getInt("pileMoved") != 0 || !row.getBoolean("pinPreserved")
                || row.getInt("pinMoved") != 0 || row.getInt("reverseLinksMoved") != 0
                || row.getInt("reversePeopleMoved") != 0 || row.getInt("shuffledMoved") != 0
                || !row.getString("reverseLinksStatus").equals("APPLIED")
                || !row.getString("reversePeopleStatus").equals("APPLIED")
                || !row.getString("shuffleStatus").equals("APPLIED")
                || !row.getString("pinStatus").equals("APPLIED")
                || !row.getBoolean("cancelRestored")) failures.add(name);
        }
        assertTrue("Hard invariant failures: " + failures, failures.isEmpty());
    }

    private static void checkMarkedBranches(TreeState tree, JSONObject row, List<String> failures) throws Exception {
        float width = TreeLayoutEngine.CARD_W;
        float redGap = x(tree, "p_655e247b047e4e38a2369b7becaf20c6")
            - x(tree, "p_19b34ac9fc254b51b925da5bf50d2456") - width;
        float purpleGap = Math.abs(x(tree, "p_487ccdd913aa40bca3605a0aef4e97a6")
            - x(tree, "p_b2833c1cdad04c2f86faec20205079b5")) - width;
        float greenReach = x(tree, "p_a6a952908dc34781996ddc52f92d36a1") - x(tree, tree.rootId);
        float junctionGap = x(tree, "p_dcbc7faa58304d35a5885bd085edb945")
            - x(tree, "p_52885ac05a9547e3a4ea77404da28f1c") - width;
        float acrossBlock = x(tree, "p_08b388da1f1848e399abcb6fd40bb0fc")
            - x(tree, "p_b2833c1cdad04c2f86faec20205079b5");
        row.put("markedBranches", new JSONObject().put("redGap", redGap).put("purpleGap", purpleGap)
            .put("greenReach", greenReach).put("junctionGap", junctionGap).put("acrossBlock", acrossBlock));
        if (redGap < 40 || redGap > 240) failures.add("03: red branch gap " + redGap);
        if (purpleGap < 40 || purpleGap > 240) failures.add("03: purple branch gap " + purpleGap);
        if (greenReach > 8_480) failures.add("03: green branch extends " + greenReach);
        if (junctionGap != 5 * TreeLayoutEngine.GRID) failures.add("03: gap at shared junction " + junctionGap);
        if (acrossBlock != 880) failures.add("03: red and purple groups moved separately " + acrossBlock);
    }

    private static float x(TreeState tree, String id) {
        return tree.people.get(id).x;
    }

    private static String readText(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private JSONObject stable(TreeState state) throws Exception {
        JSONObject data = store.toJson(state); data.remove("exportedAt"); return data;
    }

    private static String canonical(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject)value;
            List<String> keys = new ArrayList<>(); object.keys().forEachRemaining(keys::add);
            Collections.sort(keys); StringBuilder result = new StringBuilder("{");
            for (String key : keys) result.append(JSONObject.quote(key)).append(':').append(canonical(object.get(key))).append(',');
            return result.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray)value; StringBuilder result = new StringBuilder("[");
            for (int i=0;i<array.length();i++) result.append(canonical(array.get(i))).append(',');
            return result.append(']').toString();
        }
        return String.valueOf(value);
    }

    private TreeState read(Path file) throws Exception {
        if (file.toString().endsWith(".ged")) return TreeStore.parseGedcom(readText(file));
        try (ZipFile zip = new ZipFile(file.toFile()); InputStream in = zip.getInputStream(zip.getEntry("tree.json"))) {
            return store.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private JSONObject content(TreeState state) throws Exception {
        JSONObject data = store.toJson(state);
        for (String key : new String[]{"positions", "exportedAt"}) data.remove(key);
        JSONObject settings = data.getJSONObject("settings");
        for (String key : new String[]{"workspaceLeft", "workspaceTop", "workspaceWidth", "workspaceHeight"}) settings.remove(key);
        return data;
    }

    private static int moved(TreeState a, TreeState b) {
        int count = 0;
        for (Person p : a.people.values()) {
            Person q = b.people.get(p.id);
            if (Math.abs(p.x-q.x) > .5 || Math.abs(p.y-q.y) > .5) count++;
        }
        return count;
    }

    private static JSONObject metrics(TreeState state) throws Exception {
        FamilyLayoutGraph graph = FamilyLayoutGraph.from(state);
        LayoutSnapshot snapshot = LayoutSnapshot.capture(state);
        JSONObject violations = new JSONObject();
        for (LayoutConstraints.Violation v : new LayoutConstraints().validate(graph, snapshot).violations)
            violations.put(v.code, violations.optInt(v.code) + 1);
        FamilyBandRepair.Quality q = FamilyBandRepair.quality(graph, snapshot);
        LayoutScorer.Score score = new LayoutScorer(null).score(graph, snapshot, null, null);
        JSONArray centers = new JSONArray();
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            double parent = 0, left = Double.POSITIVE_INFINITY, right = Double.NEGATIVE_INFINITY;
            for (String id : family.parents) parent += state.people.get(id).x + 140;
            for (String id : family.children) {
                double x = state.people.get(id).x + 140; left = Math.min(left,x); right = Math.max(right,x);
            }
            double error = Math.abs(parent / family.parents.size() - (left+right)/2);
            if (error > 20.5) centers.put(new JSONObject().put("parents",family.parents)
                .put("children",family.children).put("error",error));
        }
        return new JSONObject().put("violations",violations).put("width",snapshot.bounds().width())
            .put("height",snapshot.bounds().height()).put("tears",q.tears).put("terminalTears",q.terminalTears)
            .put("detached",q.detached).put("unionSlack",q.unionSlack).put("householdSlack",q.householdSlack)
            .put("anchorError",q.anchorError).put("roleError", LayoutScorer.parentRoleSideError(graph,snapshot))
            .put("estimatedCrossings",Double.isFinite(score.total) ? score.lineCrossings : -1)
            .put("crossings", FamilyLineRouter.countCrossings(FamilyLineRouter.build(state,
                TreeLayoutEngine.CARD_W, TreeLayoutEngine.CARD_H, TreeLayoutEngine.GRID)))
            .put("offCenterFamilies",centers);
    }

    private void save(TreeState state, String name) throws Exception {
        JSONObject data = new JSONObject().put("rootId", state.rootId);
        JSONArray people = new JSONArray(), routes = new JSONArray();
        for (Person p : state.people.values()) people.put(new JSONObject().put("id",p.id)
            .put("name", p.name).put("x",p.x).put("y",p.y));
        for (FamilyLineRouter.FamilyRoute r : FamilyLineRouter.build(state,280,160,40).routes) {
            JSONArray segments = new JSONArray();
            for (FamilyLineRouter.Segment s : r.segments) segments.put(new JSONArray(new float[]{s.x1,s.y1,s.x2,s.y2}));
            routes.put(new JSONObject().put("parents",r.parentIds).put("children",r.childIds).put("segments",segments));
        }
        data.put("people",people).put("routes",routes);
        Files.write(output.resolve(name+".json"), data.toString().getBytes(StandardCharsets.UTF_8));
    }
}
