package ru.drshapaya.androidft2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

public final class FamilyRowAlignmentTest {
    @Test
    public void originRotationKeepsFreeSiblingsCloseAndAlignsTheNextGeneration() {
        TreeState state = new TreeState();
        person(state, "topLeft", 1840, 640);
        person(state, "topRight", 2160, 640);
        person(state, "free1", 1040, 640);
        person(state, "free2", 1360, 640);
        person(state, "a", 2000, 1120);
        person(state, "b", 2320, 1120);
        person(state, "c", 2800, 1120);
        person(state, "d", 3120, 1120);
        person(state, "e", 3600, 1120);
        person(state, "f", 3920, 1120);
        person(state, "sibling", 840, 1600);
        person(state, "partner", 1920, 1600);
        person(state, "first", 2240, 1600);
        person(state, "second", 3040, 1600);
        person(state, "last", 3840, 1600);
        person(state, "root", 2080, 2080);
        state.rootId = "root";
        person(state, "grandLeft", 1280, 160);
        person(state, "grandRight", 1600, 160);
        parents(state, "grandLeft", "grandRight", "free1", "free2", "topLeft");
        parents(state, "topLeft", "topRight", "a");
        parents(state, "a", "b", "second");
        parents(state, "c", "d", "last");
        parents(state, "e", "f", "first");
        parents(state, "partner", "first", "root");
        person(state, "origin", 800, 1120);
        state.addRelation("parent", "origin", "sibling");
        state.addRelation("parent", "origin", "partner");

        FamilyRowAlignment.alignIndependentOrigins(state, FamilyLayoutGraph.from(state));

        assertBranchGap(state, "free2", "topLeft");
        assertCentered(state, "grandLeft", "grandRight", "free1", "free2", "topLeft");
        assertEquals(800f, state.people.get("sibling").x, 0f);
        assertEquals(2200f, state.people.get("first").x, 0f);
        assertCentered(state, "partner", "first", "root");
        assertValid(state);
    }

    @Test
    public void independentCoupleMovesPastTwoReversedOriginsWithoutMovingChildren() {
        TreeState state = new TreeState();
        person(state, "a", 400, 160);
        person(state, "b", 720, 160);
        person(state, "c", 1200, 160);
        person(state, "d", 1520, 160);
        person(state, "e", 2000, 160);
        person(state, "f", 2320, 160);
        person(state, "first", 560, 640);
        person(state, "second", 1360, 640);
        person(state, "last", 2160, 640);
        person(state, "root", 560, 1120);
        state.rootId = "root";
        parents(state, "a", "b", "second");
        parents(state, "c", "d", "last");
        parents(state, "e", "f", "first");
        state.addRelation("parent", "first", "root");

        FamilyRowAlignment.alignIndependentOrigins(state, FamilyLayoutGraph.from(state));

        assertCentered(state, "e", "f", "first");
        assertCentered(state, "a", "b", "second");
        assertCentered(state, "c", "d", "last");
        assertBranchGap(state, "f", "a");
        assertBranchGap(state, "b", "c");
        assertEquals(560f, state.people.get("first").x, 0f);
        assertValid(state);
    }

    @Test
    public void blockedCouplesCarryTheirNeighboursCenteredChild() {
        TreeState state = blockedRow();
        assertTrue(FamilyRowAlignment.improve(state));
        assertCentered(state, "a", "b", "first");
        assertCentered(state, "c", "d", "second");
        assertCentered(state, "e", "f", "last");
        assertBranchGap(state, "b", "c");
        assertBranchGap(state, "d", "e");
        assertValid(state);
    }

    @Test
    public void rowPushCannotDisplacePinnedChild() {
        TreeState state = blockedRow();
        state.people.get("last").pinned = true;
        FamilyRowAlignment.improve(state);
        assertEquals(2160f, state.people.get("last").x, 0f);
        assertCentered(state, "e", "f", "last");
        assertValid(state);
    }

    private static TreeState blockedRow() {
        TreeState state = new TreeState();
        person(state, "root", 0, 160);
        state.rootId = "root";
        person(state, "a", 400, 640);
        person(state, "b", 720, 640);
        person(state, "c", 1200, 640);
        person(state, "d", 1520, 640);
        person(state, "e", 2000, 640);
        person(state, "f", 2320, 640);
        person(state, "first", 960, 1120);
        person(state, "second", 1760, 1120);
        person(state, "last", 2160, 1120);
        parents(state, "a", "b", "first");
        parents(state, "c", "d", "second");
        parents(state, "e", "f", "last");
        return state;
    }

    @Test
    public void siblingHouseholdsReserveBothDestinationsBeforeRelocatingFreeSibling() {
        TreeState state = new TreeState();
        person(state, "origin", 4000, 160);
        state.rootId = "origin";
        person(state, "firstSibling", 400, 640);
        person(state, "freeSibling", 1160, 640);
        person(state, "first", 1640, 640);
        person(state, "firstPartner", 1960, 640);
        person(state, "second", 2440, 640);
        person(state, "secondPartner", 2760, 640);
        person(state, "unrelated", 3240, 640);
        person(state, "firstChild", 1120, 1120);
        person(state, "secondChild", 1920, 1120);
        for (String id : Arrays.asList("firstSibling", "freeSibling", "first", "second")) {
            state.addRelation("parent", "origin", id);
        }
        parents(state, "first", "firstPartner", "firstChild");
        parents(state, "second", "secondPartner", "secondChild");

        assertTrue(FamilyRowAlignment.improve(state));

        assertCentered(state, "first", "firstPartner", "firstChild");
        assertCentered(state, "second", "secondPartner", "secondChild");
        assertBranchGap(state, "secondPartner", "freeSibling");
        assertEquals(3240f, state.people.get("unrelated").x, 0f);
        assertValid(state);
    }

    @Test
    public void singleSiblingTakesTheOpenSlotWhenAHouseholdMovesOverItsChild() {
        TreeState state = new TreeState();
        person(state, "origin", 920, 160);
        state.rootId = "origin";
        person(state, "fixed", 0, 640);
        state.people.get("fixed").pinned = true;
        person(state, "firstSibling", 400, 640);
        person(state, "freeSibling", 760, 640);
        person(state, "left", 1240, 640);
        person(state, "right", 1560, 640);
        person(state, "child", 920, 1120);
        for (String id : Arrays.asList("firstSibling", "freeSibling", "left")) {
            state.addRelation("parent", "origin", id);
        }
        parents(state, "left", "right", "child");

        assertTrue(FamilyRowAlignment.improve(state));

        assertCentered(state, "left", "right", "child");
        assertTrue(state.people.get("freeSibling").x > state.people.get("right").x);
        assertEquals(0f, state.people.get("fixed").x, 0f);
        assertValid(state);
    }

    @Test
    public void distantChildDoesNotPullParentsAwayFromTheMajority() {
        TreeState state = new TreeState();
        person(state, "left", 2200, 160);
        person(state, "right", 2520, 160);
        person(state, "a", 400, 640);
        person(state, "b", 720, 640);
        person(state, "c", 1040, 640);
        person(state, "remote", 5000, 640);
        state.rootId = "remote";
        parents(state, "left", "right", "a", "b", "c", "remote");

        assertTrue(FamilyRowAlignment.improve(state));

        assertCentered(state, "left", "right", "a", "b", "c");
        assertEquals(5000f, state.people.get("remote").x, 0f);
        assertValid(state);
    }

    @Test
    public void childlessCoupleUsesTheSideOfItsOwnSibling() {
        TreeState state = new TreeState();
        person(state, "origin", 160, 160);
        person(state, "sibling", 320, 640);
        person(state, "center", 960, 640);
        person(state, "partner", 1280, 640);
        person(state, "unrelated", 1760, 640);
        state.rootId = "center";
        state.addRelation("parent", "origin", "sibling");
        state.addRelation("parent", "origin", "center");
        state.addRelation("family", "center", "partner");

        assertTrue(FamilyRowAlignment.improve(state));

        assertBranchGap(state, "sibling", "center");
        assertEquals(1120f, state.people.get("partner").x, 0f);
        assertEquals(1760f, state.people.get("unrelated").x, 0f);
        assertValid(state);
    }

    @Test
    public void continuingFamilyUsesFreeSpaceWithoutLeavingItsCoparentOrChildrenBehind() {
        TreeState state = new TreeState();
        person(state, "grandparent", 1200, 160);
        person(state, "otherGrandparent", 1520, 160);
        person(state, "parent", 2120, 640);
        person(state, "coparent", 1800, 640);
        person(state, "child", 1960, 1120);
        state.rootId = "child";
        state.people.get("grandparent").pinned = true;
        state.people.get("otherGrandparent").pinned = true;
        parents(state, "grandparent", "otherGrandparent", "parent");
        parents(state, "parent", "coparent", "child");

        assertTrue(FamilyRowAlignment.improve(state));

        assertCentered(state, "grandparent", "otherGrandparent", "parent");
        assertCentered(state, "parent", "coparent", "child");
        assertEquals(320f, state.people.get("parent").x - state.people.get("coparent").x, 0f);
        assertValid(state);
    }

    private static void assertBranchGap(TreeState state, String left, String right) {
        assertEquals(5f * TreeLayoutEngine.GRID,
            state.people.get(right).x - state.people.get(left).x - TreeLayoutEngine.CARD_W, 0f);
    }

    private static void person(TreeState state, String id, float x, float y) {
        Person person = new Person(id);
        person.x = x;
        person.y = y;
        state.people.put(id, person);
    }

    private static void parents(TreeState state, String first, String second, String... children) {
        for (String child : children) {
            state.addRelation("parent", first, child);
            state.addRelation("parent", second, child);
        }
    }

    private static void assertCentered(TreeState state, String first, String second, String... children) {
        LayoutSnapshot snapshot = LayoutSnapshot.capture(state);
        assertEquals(FamilyAnchorProjection.spanCenter(Arrays.asList(children), snapshot),
            FamilyAnchorProjection.average(Arrays.asList(first, second), snapshot), TreeLayoutEngine.GRID / 2);
    }

    private static void assertValid(TreeState state) {
        assertTrue(new LayoutConstraints().validate(FamilyLayoutGraph.from(state), LayoutSnapshot.capture(state)).isValid());
    }
}
