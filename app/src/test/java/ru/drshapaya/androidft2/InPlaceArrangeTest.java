package ru.drshapaya.androidft2;

import org.junit.Test;
import static org.junit.Assert.*;

public class InPlaceArrangeTest {
    private static final float ROW = TreeLayoutEngine.LEVEL_GAP;

    private static Person card(TreeState tree, String id, float x, float y) {
        Person p = new Person(id);
        p.name = id; p.x = x; p.y = y;
        tree.people.put(id, p); return p;
    }

    private static TreeState family(float x, float y) {
        TreeState tree = new TreeState();
        tree.rootId = "child";
        tree.selectedId = "child";
        card(tree, "child", x, y + ROW);
        card(tree, "adult", x, y);
        tree.addRelation("parent", "adult", "child");
        return tree;
    }

    private static void arrange(TreeState state, String anchor) {
        TreeLayoutEngine.ArrangeResult result = TreeLayoutEngine.arrangeInPlace(state, anchor, null);
        assertEquals(String.valueOf(result.problem()), TreeLayoutEngine.ArrangeStatus.APPLIED, result.status());
    }

    @Test public void siblingStaysOnSourceRowFarFromOriginAndAfterRepeatedArrange() {
        for (float x : new float[]{-8440, 36720}) {
            float y = x < 0 ? -6720 : 21600;
            TreeState tree = family(x, y);
            Person brother = card(tree, "brother", x + 320, y);
            tree.addRelation("sibling", "adult", brother.id);
            tree.selectedId = brother.id;  // the UI selects the NEW card before starting arrange
            arrange(tree, "adult");
            assertEquals(x, tree.people.get("adult").x, 0);
            assertEquals(y, tree.people.get("adult").y, 0);
            assertEquals(y, brother.y, 0);
            assertEquals(y + ROW, tree.people.get("child").y, 0);
            assertTrue(tree.workspaceLeft <= Math.min(x, brother.x));
            assertTrue(tree.workspaceTop <= y);
            assertTrue(tree.workspaceWidth >= Math.max(x, brother.x) + TreeLayoutEngine.CARD_W);
            assertTrue(tree.workspaceHeight >= y + ROW + TreeLayoutEngine.CARD_H);
            LayoutSnapshot once = LayoutSnapshot.capture(tree);
            arrange(tree, "child");
            assertEquals(0, LayoutSnapshot.capture(tree).totalManhattanMovementFrom(once), 0);
            assertEquals(once.workspaceLeft, tree.workspaceLeft);
            assertEquals(once.workspaceTop, tree.workspaceTop);
            assertEquals(once.workspaceWidth, tree.workspaceWidth, 0);
            assertEquals(once.workspaceHeight, tree.workspaceHeight, 0);
        }
    }

    @Test public void newParentChildAndPartnerDoNotMoveTheOriginalCardOneGeneration() {
        for (String role : new String[]{"parent", "child", "partner"}) {
            TreeState tree = family(-7240, 11120);
            card(tree, "new", 0, 0);
            if (role.equals("parent")) tree.addRelation("parent", "new", "adult");
            if (role.equals("child")) tree.addRelation("parent", "adult", "new");
            if (role.equals("partner")) tree.addRelation("partner", "adult", "new");
            tree.selectedId = "new";
            arrange(tree, "adult");
            assertEquals(-7240f, tree.people.get("adult").x, 0);
            assertEquals(11120f, tree.people.get("adult").y, 0);
            assertEquals(11120f + (role.equals("parent") ? -ROW : role.equals("child") ? ROW : 0),
                tree.people.get("new").y, 0);
        }
    }

    @Test public void importedHalfGridAnchorAndPreviouslyExpandedFieldAreNotRoundedOrReset() {
        TreeState tree = family(11500, -8950);
        tree.workspaceLeft = -150000; tree.workspaceTop = -140000;
        tree.workspaceWidth = 197000; tree.workspaceHeight = 194000;
        arrange(tree, "adult");
        assertEquals(11500f, tree.people.get("adult").x, 0);
        assertEquals(-8950f, tree.people.get("adult").y, 0);
        assertEquals(-150000, tree.workspaceLeft); assertEquals(-140000, tree.workspaceTop);
        assertEquals(197000, tree.workspaceWidth); assertEquals(194000, tree.workspaceHeight);
        LayoutSnapshot once = LayoutSnapshot.capture(tree);
        arrange(tree, "adult");
        assertEquals(0f, LayoutSnapshot.capture(tree).totalManhattanMovementFrom(once), 0);
    }

    @Test public void smallestAdjustmentAtStorageLimitKeepsEveryCardReachable() {
        final int limit = TreeLayoutEngine.MAX_SURFACE_SIZE;
        TreeState tree = family(12480, -limit);
        card(tree, "parent", 12480, -limit);
        tree.addRelation("parent", "parent", "adult");
        arrange(tree, "adult");
        assertEquals(-limit, tree.people.get("parent").y, 0);
        assertEquals(-limit + ROW, tree.people.get("adult").y, 0);
        assertEquals(12480, tree.people.get("adult").x, 0);
        assertEquals(-limit, tree.workspaceTop);
    }

    @Test public void missingSelectionFallsBackToRootAndInvalidInputDoesNotResetCoordinates() {
        TreeState tree = family(25760, -7080);
        arrange(tree, "missing");
        assertEquals(25760, tree.people.get(tree.rootId).x, 0);
        assertEquals(-7080f + ROW, tree.people.get(tree.rootId).y, 0);
        tree.links.add(new Relation("cycle", "parent", "child", "adult"));
        LayoutSnapshot before = LayoutSnapshot.capture(tree);
        assertNotEquals(TreeLayoutEngine.ArrangeStatus.APPLIED,
            TreeLayoutEngine.arrangeInPlace(tree, "adult", null).status());
        assertEquals(0f, LayoutSnapshot.capture(tree).totalManhattanMovementFrom(before), 0);
        assertEquals(before.workspaceTop, tree.workspaceTop);
    }

    @Test public void realPinOverridesReferenceAndDisconnectedFamilyStaysValid() {
        TreeState tree = family(-7240, 11120);
        Person fixed = card(tree, "pin", 6410, -3310);
        fixed.pinned = true;
        card(tree, "other", 6410, -2830);
        tree.addRelation("parent", fixed.id, "other");
        arrange(tree, "adult");
        assertEquals(-7240f, tree.people.get("adult").x, 0);
        assertEquals(11120f, tree.people.get("adult").y, 0);
        assertEquals(6410f, fixed.x, 0); assertEquals(-3310f, fixed.y, 0);
        assertEquals(fixed.y + ROW, tree.people.get("other").y, 0);
        assertTrue(fixed.pinned);
    }
}
