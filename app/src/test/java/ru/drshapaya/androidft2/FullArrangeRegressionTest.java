package ru.drshapaya.androidft2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.Random;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class FullArrangeRegressionTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void pinnedCardNearTopOrLeftKeepsItsFamilyInSeparateRows() {
        for (int x : new int[]{0, 2720}) {
            for (int y : new int[]{80, 1120}) {
                TreeState state = family(36);
                pin(state, "R", x, y);

                assertTrue(TreeLayoutEngine.layoutFresh(state, null));

                assertPosition(state, "R", x, y);
                assertValid(state);
                assertEquals(8 * TreeLayoutEngine.GRID,
                    Math.abs(state.people.get("bG0").x - state.people.get("bS2").x), 0f);
                assertEquals(y - 2 * TreeLayoutEngine.LEVEL_GAP, state.people.get("aG0").y, 0f);
                LayoutSnapshot first = LayoutSnapshot.capture(state);
                if (y == 80) {
                    Guide guide = new Guide();
                    guide.position = -880f;
                    state.guides.add(guide);
                }
                assertTrue(TreeLayoutEngine.layoutFresh(state, null));
                assertPositions(first, state);
            }
        }
    }

    @Test
    public void acceptsTwoFixedHouseholdsAtDifferentOffsets() {
        TreeState state = family(36);
        assertTrue(TreeLayoutEngine.layoutFresh(state, null));
        float firstX = state.people.get("aG0").x - 320f;
        float secondX = state.people.get("bG0").x + 320f;
        pin(state, "aG0", firstX, 160f);
        pin(state, "bG0", secondX, 160f);

        assertTrue(TreeLayoutEngine.layoutFresh(state, null));

        assertPosition(state, "aG0", firstX, 160f);
        assertPosition(state, "bG0", secondX, 160f);
        assertValid(state);
    }

    @Test
    public void incompatiblePinsDoNotChangePositionsOrFieldSize() {
        for (float secondY : new float[]{640f, 680f}) {
            TreeState state = family(36);
            assertTrue(TreeLayoutEngine.layoutFresh(state, null));
            pin(state, "a", 2560f, 640f);
            pin(state, "b", secondY == 640f ? 2600f : 2880f, secondY);
            LayoutSnapshot before = LayoutSnapshot.capture(state);

            assertFalse(TreeLayoutEngine.layoutFresh(state, null));

            assertPositions(before, state);
            assertTrue(state.people.get("a").pinned);
            assertTrue(state.people.get("b").pinned);
        }
    }

    @Test
    public void compactionKeepsBothOriginFamiliesTogether() {
        for (int seed : new int[]{33, 39, 138, 147}) {
            TreeState state = family(seed);

            assertTrue(TreeLayoutEngine.layoutFresh(state, null));

            FamilyLayoutGraph graph = FamilyLayoutGraph.from(state);
            LayoutSnapshot result = LayoutSnapshot.capture(state);
            for (String id : new String[]{"a", "b"}) {
                assertEquals("Mixed family in fixture " + seed, 0,
                    FamilyBandRepair.intrusions(graph, result, graph.parentFamilyOf(id).children));
            }
            assertValid(state);
        }
    }

    @Test
    public void additionalPartnerStaysNextToTheFamilyWithoutMixingItsBranches() {
        for (int seed : new int[]{0, 21}) {
            TreeState state = family(seed);
            String shared = seed == 0 ? "a" : "b";
            String coParent = seed == 0 ? "b" : "a";
            Relation association = addSecondPartner(state, seed, shared);
            Person secondary = state.people.get("second-partner");
            int links = state.links.size();

            assertTrue(TreeLayoutEngine.layoutFresh(state, null));

            assertValid(state);
            assertEquals(links, state.links.size());
            assertTrue(state.links.contains(association));
            LayoutSnapshot snapshot = LayoutSnapshot.capture(state);
            FamilyLayoutGraph graph = FamilyLayoutGraph.from(state);
            assertEquals("Mixed branches in fixture " + seed, 0,
                FamilyBandRepair.quality(graph, snapshot).tears);
            Person anchor = state.people.get(shared);
            Person other = state.people.get(coParent);
            assertEquals(anchor.y, secondary.y, 0f);
            assertEquals(TreeLayoutEngine.CARD_W + TreeLayoutEngine.GRID,
                Math.abs(secondary.x - anchor.x), 0f);
            assertTrue((secondary.x - anchor.x) * (other.x - anchor.x) < 0);
            assertTrue(TreeLayoutEngine.layoutFresh(state, null));
            assertPositions(snapshot, state);
        }
    }

    @Test
    public void additionalPartnerFitsInsideTheWorkspaceAfterRowMoves() {
        TreeState state = family(9);
        addSecondPartner(state, 9, "b");

        assertTrue(TreeLayoutEngine.layoutFresh(state, null));

        assertValid(state);
        assertTrue(state.people.values().stream().allMatch(person -> person.x >= 0f));
    }

    @Test
    public void expandedFieldSurvivesFtreeRoundTripAndUndo() throws Exception {
        TreeState state = family(36);
        assertTrue(TreeLayoutEngine.layoutFresh(state, null));
        pin(state, "R", 0f, 80f);
        TreeState before = TreeStateCopier.copy(state);
        assertTrue(TreeLayoutEngine.layoutFresh(state, null));
        assertTrue(state.workspaceLeft < 0 && state.workspaceTop < 0);
        LayoutSnapshot expected = LayoutSnapshot.capture(state);

        TreeStore store = new TreeStore(new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return folder.getRoot(); }
        });
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        TreePackageIO.write(state, store, output, "copy");
        TreeState reopened = TreePackageIO.read(new ByteArrayInputStream(output.toByteArray()), store);
        TreeLayoutEngine.ensurePositions(reopened);
        assertPositions(expected, reopened);
        assertPosition(reopened, "R", 0f, 80f);
        assertTrue(reopened.people.get("R").pinned);
        assertEquals(state.links.size(), reopened.links.size());
        assertValid(reopened);

        TreeDeltaCommand command = TreeDeltaCommand.between(before, state, "Arrange");
        command.undo(state);
        assertPositions(LayoutSnapshot.capture(before), state);
        command.redo(state);
        assertPositions(expected, state);
    }

    @Test
    public void cancellationAfterPlacementRestoresInitialState() {
        TreeState state = family(36);
        assertTrue(TreeLayoutEngine.layoutFresh(state, null));
        pin(state, "R", 0f, 80f);
        LayoutSnapshot before = LayoutSnapshot.capture(state);
        TreeLayoutEngine.ArrangeResult result = TreeLayoutEngine.arrangeFresh(
            state, new TreeLayoutEngine.RebuildProgress() {
                private boolean cancelled;

                @Override public boolean isCancelled() { return cancelled; }
                @Override public void onProgress(int current, int total, String detail) {
                    if ("Проверяем пересечения".equals(detail)) cancelled = true;
                }
            });
        assertEquals(TreeLayoutEngine.ArrangeStatus.CANCELLED, result.status());
        assertPositions(before, state);
        assertTrue(state.people.get("R").pinned);
    }

    private static void assertValid(TreeState state) {
        LayoutConstraints.ValidationResult result = new LayoutConstraints().validate(
            FamilyLayoutGraph.from(state), LayoutSnapshot.capture(state));
        assertTrue(result.violations.stream().map(violation -> violation.code
            + " (" + violation.firstId + ", " + violation.secondId + ")").toList().toString(), result.isValid());
    }

    private static void assertPositions(LayoutSnapshot expected, TreeState state) {
        assertEquals(expected.positions.keySet(), state.people.keySet());
        for (String id : state.people.keySet()) {
            LayoutSnapshot.Position position = expected.positionOf(id);
            assertPosition(state, id, position.x, position.y);
        }
        assertEquals(expected.workspaceLeft, state.workspaceLeft);
        assertEquals(expected.workspaceTop, state.workspaceTop);
        assertEquals(expected.workspaceWidth, state.workspaceWidth, 0f);
        assertEquals(expected.workspaceHeight, state.workspaceHeight, 0f);
    }

    private static void assertPosition(TreeState state, String id, float x, float y) {
        Person person = state.people.get(id);
        assertEquals(id, x, person.x, 0f);
        assertEquals(id, y, person.y, 0f);
    }

    private static void pin(TreeState state, String id, float x, float y) {
        Person person = state.people.get(id);
        person.pinned = true;
        person.x = x;
        person.y = y;
    }

    private static TreeState family(int seed) {
        Random random = new Random(seed);
        TreeState state = new TreeState();
        addPerson(state, "R");
        addPerson(state, "a");
        addPerson(state, "b");
        state.rootId = "R";
        relate(state, "partner", "a", "b");
        parents(state, "a", "b", "R");
        for (String origin : new String[]{"a", "b"}) {
            String first = origin + "G0";
            String second = origin + "G1";
            addPerson(state, first);
            addPerson(state, second);
            relate(state, "partner", first, second);
            parents(state, first, second, origin);
            // Keep the same random sequence as the diagnostic trees.
            for (int i = 0; i < 2 + random.nextInt(4); i++) {
                String sibling = origin + "S" + i;
                addPerson(state, sibling);
                parents(state, first, second, sibling);
                if (!random.nextBoolean()) continue;
                String partner = origin + "P" + i;
                addPerson(state, partner);
                relate(state, "partner", sibling, partner);
                for (int j = 0; j < 1 + random.nextInt(3); j++) {
                    String child = sibling + "C" + j;
                    addPerson(state, child);
                    parents(state, sibling, partner, child);
                    if (!random.nextBoolean()) continue;
                    addPerson(state, child + "D");
                    relate(state, "parent", child, child + "D");
                }
                if (random.nextBoolean()) {
                    addPerson(state, partner + "G");
                    relate(state, "parent", partner + "G", partner);
                }
            }
        }
        return state;
    }

    private static void addPerson(TreeState state, String id) {
        state.people.put(id, new Person(id));
    }

    private static Relation addSecondPartner(TreeState state, int seed, String shared) {
        int i = 0;
        for (Person person : state.people.values()) {
            PersonNames.set(person, "Surname-" + ((i * 5 + seed) % 31), "Name-" + (i % 21), "");
            if (i % 3 == 0) person.bornYear = Integer.toString(1950 + (i * 3 + seed) % 60);
            i++;
        }
        addPerson(state, "second-partner");
        Person secondary = state.people.get("second-partner");
        PersonNames.set(secondary, "Other", "Partner", "");
        secondary.bornYear = "2000";
        Relation association = new Relation(
            "extra", "partner", shared, secondary.id, (seed & 1) == 0 ? "left" : "right");
        state.links.add(association);
        return association;
    }

    private static void parents(TreeState state, String first, String second, String child) {
        relate(state, "parent", first, child);
        relate(state, "parent", second, child);
    }

    private static void relate(TreeState state, String type, String from, String to) {
        state.links.add(new Relation("e" + state.links.size(), type, from, to));
    }
}
