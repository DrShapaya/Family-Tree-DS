package ru.drshapaya.androidft2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

public class FamilyRowUnmixingTest {
    @Test
    public void relocatesForeignHouseholdWithoutSplittingItsOwnFamily() {
        TreeState tree = interleavedFamilies();
        FamilyLayoutGraph graph = FamilyLayoutGraph.from(tree);
        LayoutSnapshot before = LayoutSnapshot.capture(tree);
        assertEquals(2, FamilyBandRepair.quality(graph, before).tears);

        FamilyRowUnmixing.improve(tree, graph);

        LayoutSnapshot after = LayoutSnapshot.capture(tree);
        assertEquals(0, FamilyBandRepair.quality(graph, after).tears);
        assertTrue(new LayoutConstraints().validate(graph, after).isValid());
        for (String id : Arrays.asList("parent-a", "parent-b", "left-child", "right-child")) {
            assertEquals(before.positionOf(id).x, after.positionOf(id).x, 0);
        }
        assertEquals(320f, after.positionOf("foreign-b").x - after.positionOf("foreign-a").x, 0);
        assertEquals(0f, after.positionOf("foreign-child-a").x - before.positionOf("foreign-child-a").x
            - (after.positionOf("foreign-a").x - before.positionOf("foreign-a").x), 0);
    }

    @Test
    public void preservesPinnedHouseholdAndAlreadyCenteredFamily() {
        TreeState tree = interleavedFamilies();
        tree.people.get("foreign-a").pinned = true;
        FamilyLayoutGraph graph = FamilyLayoutGraph.from(tree);
        LayoutSnapshot before = LayoutSnapshot.capture(tree);

        FamilyRowUnmixing.improve(tree, graph);

        assertEquals(0f, LayoutSnapshot.capture(tree).totalManhattanMovementFrom(before), 0f);
    }

    @Test
    public void movesSharedOriginByJustEnoughToKeepBothChildrenCentered() {
        TreeState tree = new TreeState();
        tree.rootId = "root";
        place(tree, "root", 2400, 160);
        place(tree, "left-child", 1360, 640);
        place(tree, "right-child", 3440, 640);
        place(tree, "foreign-origin", 920, 160);
        place(tree, "foreign-sibling", 0, 640);
        place(tree, "foreign-a", 1840, 640);
        place(tree, "foreign-b", 2160, 640);
        place(tree, "foreign-child-a", 1840, 1120);
        place(tree, "foreign-child-b", 2160, 1120);
        tree.people.get("foreign-sibling").pinned = true;
        tree.addRelation("parent", "root", "left-child");
        tree.addRelation("parent", "root", "right-child");
        tree.addRelation("parent", "foreign-origin", "foreign-sibling");
        tree.addRelation("parent", "foreign-origin", "foreign-a");
        parents(tree, "foreign-a", "foreign-b", "foreign-child-a", "foreign-child-b");
        FamilyLayoutGraph graph = FamilyLayoutGraph.from(tree);
        LayoutSnapshot before = LayoutSnapshot.capture(tree);
        assertEquals(3, FamilyBandRepair.quality(graph, before).tears);

        FamilyRowUnmixing.improve(tree, graph);

        LayoutSnapshot after = LayoutSnapshot.capture(tree);
        assertEquals(0, FamilyBandRepair.quality(graph, after).tears);
        assertTrue(new LayoutConstraints().validate(graph, after).isValid());
        assertEquals(0f, after.positionOf("foreign-sibling").x, 0f);
        assertEquals(0f, after.positionOf("foreign-a").x / 2 - after.positionOf("foreign-origin").x,
            TreeLayoutEngine.GRID / 2);
        assertEquals(320f, after.positionOf("foreign-b").x - after.positionOf("foreign-a").x, 0f);
        assertEquals(after.positionOf("foreign-a").x, after.positionOf("foreign-child-a").x, 0f);
    }

    private static TreeState interleavedFamilies() {
        TreeState tree = new TreeState();
        tree.rootId = "parent-a";
        place(tree, "parent-a", 1600, 160);
        place(tree, "parent-b", 1920, 160);
        place(tree, "left-child", 960, 640);
        place(tree, "right-child", 2560, 640);
        place(tree, "foreign-a", 1600, 640);
        place(tree, "foreign-b", 1920, 640);
        place(tree, "foreign-child-a", 1600, 1120);
        place(tree, "foreign-child-b", 1920, 1120);
        parents(tree, "parent-a", "parent-b", "left-child", "right-child");
        parents(tree, "foreign-a", "foreign-b", "foreign-child-a", "foreign-child-b");
        return tree;
    }

    private static void place(TreeState tree, String id, float x, float y) {
        Person person = new Person(id);
        person.x = x;
        person.y = y;
        tree.people.put(id, person);
    }

    private static void parents(TreeState tree, String first, String second, String... children) {
        for (String child : children) {
            tree.addRelation("parent", first, child);
            tree.addRelation("parent", second, child);
        }
    }
}
