package ru.drshapaya.androidft2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Closes large gaps by moving complete branches on the same generation. */
final class FamilyContourCompaction {
    private static final float GRID = TreeLayoutEngine.GRID;
    private static final float WIDTH = TreeLayoutEngine.CARD_W;
    private static final float STEP = WIDTH + GRID;
    private static final float GAP = 5 * GRID;
    private static final float LARGE_GAP = 3 * GAP;

    private FamilyContourCompaction() {}

    static void improve(TreeState state, FamilyLayoutGraph graph) {
        LayoutConstraints constraints = new LayoutConstraints();
        LayoutSnapshot current = LayoutSnapshot.capture(state);
        if (!constraints.validate(graph, current).isValid()) return;
        current = closeSplitCouples(state, graph, constraints, current);
        List<FamilyLayoutGraph.ParentFamily> families = bottomFirst(graph, current);
        current = closeChildGaps(state, graph, constraints, current, families);
        for (FamilyLayoutGraph.ParentFamily family : families) {
            current = alignIndependentParents(state, graph, constraints, current, family);
        }
        current = closeExteriorCorridor(state, graph, constraints, current);
        current.applyTo(state);
    }

    static void closeRemainingChildGaps(TreeState state, FamilyLayoutGraph graph) {
        LayoutConstraints constraints = new LayoutConstraints();
        LayoutSnapshot current = LayoutSnapshot.capture(state);
        if (constraints.validate(graph, current).isValid()) {
            List<FamilyLayoutGraph.ParentFamily> families = bottomFirst(graph, current);
            current = closeChildGaps(state, graph, constraints, current, families);
            for (FamilyLayoutGraph.ParentFamily family : families) {
                current = closeHalfSiblingGap(state, graph, constraints, current, family);
            }
            current.applyTo(state);
        }
    }

    private static LayoutSnapshot closeHalfSiblingGap(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot before, FamilyLayoutGraph.ParentFamily family) {
        Set<String> terminal = new LinkedHashSet<>(terminalChildren(graph, family));
        if (terminal.size() < 2 || terminal.size() == family.children.size()) return before;
        if (terminal.stream().anyMatch(id -> fixed(state, id)
            || graph.hasIndependentSibling(id))) return before;

        List<String> leaves = ordered(terminal, before);
        LayoutSnapshot.Position first = before.positionOf(leaves.get(0));
        LayoutSnapshot.Position last = before.positionOf(leaves.get(leaves.size() - 1));
        if (last.x - first.x != (leaves.size() - 1) * STEP
            || leaves.stream().anyMatch(id -> before.positionOf(id).y != first.y)) return before;
        float anchor = FamilyAnchorProjection.average(family.parents, before) - WIDTH / 2;
        float center = (first.x + last.x) / 2;
        if (Math.abs(anchor - center) < LARGE_GAP) return before;

        int direction = anchor < center ? -1 : 1;
        float target = Math.abs(anchor - center);
        boolean hasHalfSibling = false;
        for (String parent : family.parents) {
            for (String child : graph.childrenByParent.get(parent)) {
                if (family.children.contains(child) || graph.childrenByParent.containsKey(child)
                    || graph.partnerHousehold(Collections.singleton(child)).size() != 1) continue;
                LayoutSnapshot.Position peer = before.positionOf(child);
                float distance = direction * (peer.x - (direction < 0 ? first.x : last.x)) - WIDTH;
                if (peer.y != first.y || distance < LARGE_GAP) continue;
                hasHalfSibling = true;
                target = Math.min(target, distance - GAP);
            }
        }
        if (!hasHalfSibling) return before;
        float shift = Math.min(TreeLayoutEngine.snap(target), clearance(before, terminal, direction, Collections.emptySet()));
        if (shift < GRID) return before;
        LayoutSnapshot after = before.shifted(terminal, direction * shift, 0);
        return keepsCenteredTerminalBands(graph, before, after)
            && constraints.validate(graph, after).isValid() ? after : before;
    }

    private static List<FamilyLayoutGraph.ParentFamily> bottomFirst(FamilyLayoutGraph graph, LayoutSnapshot snapshot) {
        List<FamilyLayoutGraph.ParentFamily> families = new ArrayList<>(graph.parentFamilies);
        families.sort(Comparator.comparingDouble((FamilyLayoutGraph.ParentFamily family) ->
            snapshot.positionOf(family.children.iterator().next()).y).reversed());
        return families;
    }

    private static LayoutSnapshot closeChildGaps(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot current, List<FamilyLayoutGraph.ParentFamily> families) {
        for (FamilyLayoutGraph.ParentFamily family : families) {
            current = closeChildGap(state, graph, constraints, current, family);
        }
        return current;
    }

    /** A junction can connect two parts of an exterior branch through a fixed
     * household. Shift the whole side so those parts retain their alignment. */
    private static LayoutSnapshot closeExteriorCorridor(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot current) {
        List<String> ordered = ordered(current.positions.keySet(), current);
        FamilyBandRepair.Quality before = null;
        LayoutSnapshot best = current;
        float rightEdge = Float.NEGATIVE_INFINITY;
        float bestShift = LARGE_GAP;
        for (String id : ordered) {
            float x = current.positionOf(id).x;
            if (x >= rightEdge && Float.isFinite(rightEdge)) {
                boolean rootOnLeft = current.positionOf(graph.rootId).x < x;
                Set<String> moving = new LinkedHashSet<>();
                for (String person : ordered) {
                    if ((current.positionOf(person).x >= x) == rootOnLeft) moving.add(person);
                }
                if (moving.stream().noneMatch(person -> fixed(state, person)) && hasSharedJunction(graph, moving)) {
                    int direction = rootOnLeft ? -1 : 1;
                    float shift = clearance(current, moving, direction, Collections.emptySet());
                    if (shift > bestShift) {
                        LayoutSnapshot candidate = current.shifted(moving, direction * shift, 0);
                        if (constraints.validate(graph, candidate).isValid()
                            && TerminalSiblingBands.keepsOriginOrder(graph, current, candidate)
                            && FamilyAnchorProjection.preservesExplicitAncestrySide(graph, current, candidate)
                            && keepsJunctionAttached(graph, moving, current, candidate)
                            && keepsCenteredTerminalBands(graph, current, candidate)) {
                            if (before == null) before = FamilyBandRepair.quality(graph, current);
                            FamilyBandRepair.Quality next = FamilyBandRepair.quality(graph, candidate);
                            if (next.tears <= before.tears && next.terminalTears <= before.terminalTears
                                && next.unionSlack <= before.unionSlack) {
                                best = candidate;
                                bestShift = shift;
                            }
                        }
                    }
                }
            }
            rightEdge = Math.max(rightEdge, x + WIDTH);
        }
        return best;
    }

    private static boolean hasSharedJunction(FamilyLayoutGraph graph, Set<String> moving) {
        for (FamilyLayoutGraph.PartnerUnit unit : graph.partnerUnits) {
            if (unit.people.stream().anyMatch(moving::contains) && !moving.containsAll(unit.people)) return false;
        }
        FamilyLayoutGraph.ParentFamily incoming = null;
        FamilyLayoutGraph.ParentFamily outgoing = null;
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (Collections.disjoint(family.children, moving) || moving.containsAll(family.children)) {
                boolean childMoves = moving.containsAll(family.children);
                if (family.parents.stream().anyMatch(id -> moving.contains(id) != childMoves)) return false;
                continue;
            }
            if (moving.containsAll(family.parents) && incoming == null) {
                incoming = family;
            } else if (Collections.disjoint(family.parents, moving) && outgoing == null) {
                outgoing = family;
            } else return false;
        }
        if (incoming == null || outgoing == null || outgoing.parents.size() != 2) return false;
        for (String child : incoming.children) {
            if (!moving.contains(child) && !outgoing.parents.contains(child)) return false;
        }
        return !Collections.disjoint(incoming.children, outgoing.parents);
    }

    private static boolean keepsJunctionAttached(FamilyLayoutGraph graph, Set<String> moving,
        LayoutSnapshot before, LayoutSnapshot after) {
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (moving.containsAll(family.children) || Collections.disjoint(family.children, moving)) continue;
            Set<String> band = new LinkedHashSet<>(family.children);
            for (String child : family.children) {
                for (String member : graph.partnerHousehold(Collections.singleton(child))) {
                    if (before.positionOf(child).y == before.positionOf(member).y) band.add(member);
                }
            }
            if (detachment(family, band, after) > Math.max(GAP, detachment(family, band, before))) return false;
        }
        return true;
    }

    private static float detachment(FamilyLayoutGraph.ParentFamily family, Set<String> band, LayoutSnapshot snapshot) {
        float anchor = FamilyAnchorProjection.average(family.parents, snapshot);
        List<String> children = ordered(band, snapshot);
        float left = snapshot.positionOf(children.get(0)).x + WIDTH / 2;
        float right = snapshot.positionOf(children.get(children.size() - 1)).x + WIDTH / 2;
        return Math.max(0, Math.max(left - anchor, anchor - right));
    }

    private static LayoutSnapshot alignIndependentParents(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot current, FamilyLayoutGraph.ParentFamily family) {
        // A self-contained parent row can follow its children without disturbing
        // another branch's anchor higher in the tree.
        if (family.parents.size() != 2 || graph.partnerHousehold(family.parents).size() != 2) return current;
        for (String id : family.parents) {
            if (fixed(state, id) || graph.parentsByChild.containsKey(id) || graph.hasIndependentSibling(id)
                || !family.children.equals(graph.childrenByParent.get(id))) return current;
        }
        float error = FamilyAnchorProjection.spanCenter(family.children, current)
            - FamilyAnchorProjection.average(family.parents, current);
        float desired = TreeLayoutEngine.snap(error);
        if (Math.abs(desired) < GRID) return current;
        int direction = desired > 0 ? 1 : -1;
        Set<String> parents = new LinkedHashSet<>(family.parents);
        float amount = Math.min(Math.abs(desired), clearance(current, parents, direction, Collections.emptySet()));
        if (amount < GRID) return current;
        LayoutSnapshot candidate = current.shifted(parents, direction * amount, 0);
        return constraints.validate(graph, candidate).isValid()
            && TerminalSiblingBands.keepsOriginOrder(graph, current, candidate)
            ? candidate : current;
    }

    private static LayoutSnapshot closeSplitCouples(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot current) {
        for (FamilyLayoutGraph.PartnerUnit pair : graph.partnerUnits) {
            if (pair.people.size() != 2 || graph.partnerHousehold(pair.people).size() != 2) continue;
            List<String> ids = ordered(pair.people, current);
            String left = ids.get(0), right = ids.get(1);
            LayoutSnapshot.Position a = current.positionOf(left), b = current.positionOf(right);
            if (a.y != b.y || b.x - a.x <= STEP + LARGE_GAP) continue;
            LayoutSnapshot best = current;
            double bestCost = Double.POSITIVE_INFINITY;
            boolean fixedLeft = fixed(state, left), fixedRight = fixed(state, right);
            if (fixedLeft && fixedRight) continue;
            for (float leftX : coupleSlots(current, left, right, a, b, fixedLeft, fixedRight)) {
                Map<String, Float> positions = new HashMap<>();
                positions.put(left, leftX);
                positions.put(right, leftX + STEP);
                LayoutSnapshot candidate = current.withHorizontalPositions(positions);
                if (!constraints.validate(graph, candidate).isValid()
                    || !FamilyAnchorProjection.preservesExplicitAncestrySide(graph, current, candidate)
                    || !TerminalSiblingBands.keepsOriginOrder(graph, current, candidate)) continue;
                FamilyBandRepair.Quality quality = FamilyBandRepair.quality(graph, candidate);
                double cost = quality.cost() + quality.tears * LARGE_GAP
                    + (Math.abs(leftX - a.x) + Math.abs(leftX + STEP - b.x)) / 4;
                if (cost < bestCost) {
                    best = candidate;
                    bestCost = cost;
                }
            }
            current = best;
        }
        return current;
    }

    private static Set<Float> coupleSlots(LayoutSnapshot snapshot, String left, String right,
        LayoutSnapshot.Position a, LayoutSnapshot.Position b, boolean fixedLeft, boolean fixedRight) {
        float target = fixedLeft ? a.x : fixedRight ? b.x - STEP : TreeLayoutEngine.snap((a.x + b.x - STEP) / 2);
        Set<Float> slots = new LinkedHashSet<>();
        List<Float> obstacles = new ArrayList<>();
        for (var entry : snapshot.positions.entrySet()) {
            if (entry.getValue().y == a.y && !entry.getKey().equals(left) && !entry.getKey().equals(right)) {
                obstacles.add(entry.getValue().x);
            }
        }
        Collections.sort(obstacles);
        float start = fixedLeft || fixedRight ? target : Math.max(snapshot.workspaceLeft, a.x - STEP);
        float end = fixedLeft || fixedRight ? target : b.x;
        for (float obstacle : obstacles) {
            addCoupleSlot(slots, start, Math.min(end, obstacle - STEP - WIDTH - GAP), target);
            start = Math.max(start, obstacle + WIDTH + GAP);
            if (start > end) break;
        }
        addCoupleSlot(slots, start, end, target);
        return slots;
    }

    private static void addCoupleSlot(Set<Float> slots, float first, float last, float target) {
        if (first <= last) slots.add(Math.max(first, Math.min(last, target)));
    }

    private static LayoutSnapshot closeChildGap(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot current, FamilyLayoutGraph.ParentFamily family) {
        if (family.children.size() < 2) return current;
        List<String> children = ordered(family.children, current);
        float row = current.positionOf(children.get(0)).y;
        if (children.stream().anyMatch(id -> current.positionOf(id).y != row)) return current;
        int split = 0;
        float largest = LARGE_GAP;
        for (int i = 1; i < children.size(); i++) {
            float gap = current.positionOf(children.get(i)).x - current.positionOf(children.get(i - 1)).x - WIDTH;
            if (gap > largest) {
                largest = gap;
                split = i;
            }
        }
        if (split == 0) return current;
        Set<String> left = descendantContour(graph, children.subList(0, split));
        Set<String> right = descendantContour(graph, children.subList(split, children.size()));
        if (!Collections.disjoint(left, right) || !Collections.disjoint(family.parents, left)
            || !Collections.disjoint(family.parents, right)) return current;
        Set<String> parents = graph.partnerHousehold(family.parents);
        float leftRoom = clearance(current, left, 1, right);
        float rightRoom = clearance(current, right, -1, left);
        if (left.stream().anyMatch(id -> fixed(state, id))) leftRoom = 0;
        if (right.stream().anyMatch(id -> fixed(state, id))) rightRoom = 0;
        float close = Math.min(largest - GAP, leftRoom + rightRoom);
        close = Math.min(close, clearance(current, left, 1, right, true));
        if (close < LARGE_GAP / 2) return current;

        float minLeft = Math.max(0, close - rightRoom);
        float maxLeft = Math.min(leftRoom, close);
        float midpointShift = FamilyAnchorProjection.average(family.parents, current)
            - FamilyAnchorProjection.spanCenter(family.children, current) + close / 2;
        float centered = Math.max(minLeft, Math.min(maxLeft, TreeLayoutEngine.snap(midpointShift)));
        LayoutSnapshot best = current;
        double bestCost = cost(graph, current);
        FamilyBandRepair.Quality old = FamilyBandRepair.quality(graph, current);
        for (float leftShift : new float[]{centered, minLeft, maxLeft}) {
            LayoutSnapshot candidate = current.shifted(left, leftShift, 0).shifted(right, leftShift - close, 0);
            LayoutSnapshot withParents = moveParentGroup(state, graph, current, candidate, family, parents);
            for (LayoutSnapshot option : Arrays.asList(candidate, withParents)) {
                if (!constraints.validate(graph, option).isValid()
                    || !FamilyAnchorProjection.preservesExplicitAncestrySide(graph, current, option)
                    || !TerminalSiblingBands.keepsOriginOrder(graph, current, option)
                    || !SiblingContourPacking.preservesAlignedLeaves(graph, current, option)
                    || !keepsCenteredTerminalBands(graph, current, option)
                    || !keepsCompactDescendantRows(current, option, row)) continue;
                FamilyBandRepair.Quality next = FamilyBandRepair.quality(graph, option);
                if (next.tears > old.tears || next.terminalTears > old.terminalTears
                    || next.unionSlack > old.unionSlack || next.detached > old.detached + GRID) continue;
                double cost = cost(graph, option);
                if (cost + .5 < bestCost) {
                    best = option;
                    bestCost = cost;
                }
            }
        }
        return best;
    }

    private static LayoutSnapshot moveParentGroup(TreeState state, FamilyLayoutGraph graph, LayoutSnapshot before,
        LayoutSnapshot candidate, FamilyLayoutGraph.ParentFamily family, Set<String> parents) {
        if (parents.stream().anyMatch(id -> fixed(state, id))) return candidate;
        List<String> terminal = terminalChildren(graph, family);
        Collection<String> anchor = terminal.size() >= 2 && Math.abs(FamilyAnchorProjection.spanCenter(terminal, before)
            - FamilyAnchorProjection.average(family.parents, before)) <= GRID / 2 ? terminal : family.children;
        float movement = FamilyAnchorProjection.spanCenter(anchor, candidate)
            - FamilyAnchorProjection.spanCenter(anchor, before);
        if (Math.abs(movement) < GRID) return candidate;
        int direction = movement > 0 ? 1 : -1;
        float shift = Math.min(Math.abs(TreeLayoutEngine.snap(movement)),
            clearance(candidate, parents, direction, Collections.emptySet()));
        return candidate.shifted(parents, direction * shift, 0);
    }

    private static Set<String> descendantContour(FamilyLayoutGraph graph, Collection<String> roots) {
        Set<String> contour = new LinkedHashSet<>(roots);
        List<String> pending = new ArrayList<>(roots);
        for (int i = 0; i < pending.size(); i++) {
            String id = pending.get(i);
            for (FamilyLayoutGraph.PartnerUnit pair : graph.partnerUnitsOf(id)) {
                for (String partner : pair.people) if (contour.add(partner)) pending.add(partner);
            }
            for (String child : graph.childrenByParent.getOrDefault(id, Collections.emptySet())) {
                if (contour.add(child)) pending.add(child);
            }
        }
        return contour;
    }

    private static float clearance(LayoutSnapshot snapshot, Set<String> moving, int direction, Set<String> otherSide) {
        return clearance(snapshot, moving, direction, otherSide, false);
    }

    private static float clearance(LayoutSnapshot snapshot, Set<String> moving, int direction,
        Set<String> otherSide, boolean countOnlyOtherSide) {
        float result = TreeLayoutEngine.MAX_SURFACE_SIZE;
        for (String id : moving) {
            LayoutSnapshot.Position position = snapshot.positionOf(id);
            if (direction < 0) result = Math.min(result, position.x - snapshot.workspaceLeft);
            for (var entry : snapshot.positions.entrySet()) {
                LayoutSnapshot.Position other = entry.getValue();
                if (other.y != position.y || moving.contains(entry.getKey())
                    || countOnlyOtherSide != otherSide.contains(entry.getKey())) continue;
                float gap = direction * (other.x - position.x) - WIDTH;
                if (gap >= 0) result = Math.min(result, Math.max(0, gap - Math.min(GAP, gap)));
            }
        }
        return (float) Math.floor(result / GRID) * GRID;
    }

    private static boolean fixed(TreeState state, String id) {
        return state.people.get(id).pinned || id.equals(state.rootId);
    }

    private static List<String> ordered(Collection<String> ids, LayoutSnapshot snapshot) {
        List<String> result = new ArrayList<>(ids);
        result.sort(Comparator.comparingDouble(id -> snapshot.positionOf(id).x));
        return result;
    }

    private static double cost(FamilyLayoutGraph graph, LayoutSnapshot snapshot) {
        return FamilyCohesion.cost(graph, snapshot) + snapshot.bounds().width();
    }

    private static boolean keepsCenteredTerminalBands(FamilyLayoutGraph graph,
        LayoutSnapshot before, LayoutSnapshot after) {
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            List<String> terminal = terminalChildren(graph, family);
            if (terminal.size() < 2) continue;
            float previous = FamilyAnchorProjection.spanCenter(terminal, before)
                - FamilyAnchorProjection.average(family.parents, before);
            float next = FamilyAnchorProjection.spanCenter(terminal, after)
                - FamilyAnchorProjection.average(family.parents, after);
            if (Math.abs(previous) <= GRID / 2 && Math.abs(next) > GRID / 2) return false;
        }
        return true;
    }

    private static boolean keepsCompactDescendantRows(LayoutSnapshot before, LayoutSnapshot after, float branchRow) {
        Map<Float, List<String>> rows = new HashMap<>();
        for (var entry : before.positions.entrySet()) {
            if (entry.getValue().y <= branchRow) continue;
            rows.computeIfAbsent(entry.getValue().y, ignored -> new ArrayList<>()).add(entry.getKey());
        }
        for (List<String> ids : rows.values()) {
            ids.sort(Comparator.comparingDouble(id -> before.positionOf(id).x));
            for (int i = 1; i < ids.size(); i++) {
                String left = ids.get(i - 1), right = ids.get(i);
                float old = before.positionOf(right).x - before.positionOf(left).x - WIDTH;
                float next = after.positionOf(right).x - after.positionOf(left).x - WIDTH;
                if (old == GAP && next > GAP) return false;
            }
        }
        return true;
    }

    private static List<String> terminalChildren(FamilyLayoutGraph graph, FamilyLayoutGraph.ParentFamily family) {
        List<String> terminal = new ArrayList<>();
        for (String id : family.children) {
            if (!graph.childrenByParent.containsKey(id) && !graph.partnersByPerson.containsKey(id)) terminal.add(id);
        }
        return terminal;
    }
}
