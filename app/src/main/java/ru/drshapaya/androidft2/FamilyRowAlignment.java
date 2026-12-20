package ru.drshapaya.androidft2;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Repositions intact households when their children's anchor is blocked on the parent row. */
final class FamilyRowAlignment {
    private static final float GRID = TreeLayoutEngine.GRID;
    private static final float WIDTH = TreeLayoutEngine.CARD_W;
    private static final float GAP = 5 * GRID;

    private FamilyRowAlignment() {}

    static boolean improve(TreeState state) {
        FamilyLayoutGraph graph = FamilyLayoutGraph.from(state);
        LayoutConstraints constraints = new LayoutConstraints();
        LayoutSnapshot initial = LayoutSnapshot.capture(state);
        if (!constraints.validate(graph, initial).isValid()) return false;
        LayoutSnapshot current = initial;
        List<FamilyLayoutGraph.ParentFamily> families = new ArrayList<>(graph.parentFamilies);
        families.sort(Comparator.comparingDouble((FamilyLayoutGraph.ParentFamily family) ->
            initial.positionOf(family.parents.get(0)).y).reversed());
        for (FamilyLayoutGraph.ParentFamily origin : families) {
            current = alignSiblingHouseholds(state, graph, constraints, current, origin);
        }
        // Finish the children’s households before centering their own parents.
        // An earlier anchor on the majority group would lock in a bad slot.
        for (int pass = 0; pass < 3; pass++) {
            LayoutSnapshot start = current;
            for (FamilyLayoutGraph.ParentFamily family : families) {
                current = align(state, graph, constraints, current, family, false);
            }
            if (current == start) break;
        }
        for (FamilyLayoutGraph.ParentFamily family : families) {
            current = align(state, graph, constraints, current, family, true);
        }
        current = compactChildlessHouseholds(state, graph, constraints, current);
        for (FamilyLayoutGraph.ParentFamily family : families) {
            current = closeResidualGap(state, graph, constraints, initial, current, family);
        }
        current = alignContinuingFamilies(state, graph, constraints, current, families);
        if (current == initial) return false;
        current.applyTo(state);
        return true;
    }

    /** Use existing space while keeping each continuing branch intact. */
    private static LayoutSnapshot alignContinuingFamilies(
        TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot current, List<FamilyLayoutGraph.ParentFamily> families
    ) {
        for (FamilyLayoutGraph.ParentFamily family : families) {
            if (family.parents.size() != 2 || family.children.stream().allMatch(id -> leaf(graph, id))) continue;
            Collection<String> anchor = mainChildGroup(family.children, current);
            float error = alignmentError(family, anchor, current);
            if (Math.abs(error) <= GAP) continue;
            Set<String> parents = graph.partnerHousehold(family.parents);
            if (parents.size() == family.parents.size()) {
                current = shiftIntoSpace(state, graph, constraints, current, family, anchor, parents, error);
            }
            for (String child : anchor) {
                if (leaf(graph, child)) continue;
                error = alignmentError(family, anchor, current);
                if (Math.abs(error) <= GAP) break;
                float toParent = FamilyAnchorProjection.average(family.parents, current)
                    - (current.positionOf(child).x + WIDTH / 2);
                if (toParent * error >= 0f) continue;
                Set<String> branch = descendantHouseholds(graph, Collections.singleton(child));
                if (!Collections.disjoint(branch, family.parents)) continue;
                float desired = Math.copySign(Math.min(Math.abs(error), Math.abs(toParent)), toParent);
                for (String partner : graph.partnerHousehold(Collections.singleton(child))) {
                    if (partner.equals(child)) continue;
                    FamilyLayoutGraph.ParentFamily origin = graph.parentFamilyOf(partner);
                    if (origin == null || !Collections.disjoint(branch, origin.parents)) continue;
                    float partnerOffset = FamilyAnchorProjection.average(origin.parents, current)
                        - (current.positionOf(partner).x + WIDTH / 2);
                    if (Math.abs(partnerOffset) <= GRID / 2) {
                        desired = 0f;
                    } else if (partnerOffset * desired > 0f) {
                        desired = Math.copySign(Math.min(Math.abs(desired), Math.abs(partnerOffset)), desired);
                    }
                }
                current = shiftIntoSpace(state, graph, constraints, current, family, anchor, branch, desired);
            }
        }
        return current;
    }

    static void alignIndependentOrigins(TreeState state, FamilyLayoutGraph graph) {
        LayoutSnapshot initial = LayoutSnapshot.capture(state), current = initial;
        LayoutConstraints constraints = new LayoutConstraints();
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (family.parents.size() != 2 || family.children.size() != 1
                || leaf(graph, family.children.iterator().next())) continue;
            float error = alignmentError(family, family.children, current);
            if (Math.abs(error) <= GAP) continue;
            current = reorderIndependentCouple(state, graph, constraints, current, family, family.children, error);
        }
        if (initial != current) current.applyTo(state);
    }

    // An independent couple can be stranded beyond several households whose
    // children are on the opposite side. Rotate equal slots in child order,
    // retaining every row gap and recentering affected ancestors together.
    private static LayoutSnapshot reorderIndependentCouple(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot before, FamilyLayoutGraph.ParentFamily family,
        Collection<String> anchor, float error) {
        for (String id : family.parents) {
            if (graph.parentsByChild.containsKey(id) || graph.hasIndependentSibling(id)
                || !family.children.equals(graph.childrenByParent.get(id))) return before;
        }
        float y = before.positionOf(family.parents.get(0)).y;
        List<Household> units = row(state, graph, before, y);
        Household moving = units.stream().filter(u -> u.ids.containsAll(family.parents)).findFirst().orElse(null);
        if (moving == null || moving.fixed || moving.ids.size() != 2) return before;
        float reach = error + Math.copySign(moving.right - moving.left + GAP, error);
        List<Household> ordered = inChildOrder(graph, before, units, moving, reach, anchor);
        if (ordered == units) return before;
        Map<String, Float> positions = new LinkedHashMap<>();
        for (int i = 0; i < units.size(); i++) {
            Household slot = units.get(i), unit = ordered.get(i);
            if (slot == unit) continue;
            if (slot.right - slot.left != unit.right - unit.left) return before;
            shift(unit, slot.left - unit.left, before, positions);
        }
        LayoutSnapshot rotated = before.withHorizontalPositions(positions);
        float remaining = alignmentError(family, anchor, rotated);
        if (Math.abs(remaining) >= Math.abs(error)) {
            List<Household> rotatedRow = row(state, graph, rotated, y);
            Household couple = rotatedRow.get(ordered.indexOf(moving));
            float step = TreeLayoutEngine.snap((couple.right - couple.left) / 2);
            rotated = makeRoom(rotated, rotatedRow, couple, Math.copySign(step, remaining), null, false);
            if (rotated == null) return before;
        }
        LayoutSnapshot next = carrySettledParents(state, graph, before, rotated, y);
        if (!accept(graph, constraints, before, next)
            || !TerminalSiblingBands.keepsOriginOrder(graph, before, next, true)
            || Math.abs(alignmentError(family, anchor, next)) >= Math.abs(error)
            || cost(graph, next) >= cost(graph, before) - GRID) return before;
        next = restoreSiblingRuns(state, graph, constraints, before, next, y);
        return alignChildColumn(state, graph, constraints, next, positions.keySet());
    }

    // Recentering ancestors can leave a run of free siblings behind. Restore
    // their previous spacing only when the continuing child moved away.
    private static LayoutSnapshot restoreSiblingRuns(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot before, LayoutSnapshot current, float rotatedRow) {
        for (FamilyLayoutGraph.ParentFamily origin : graph.parentFamilies) {
            if (origin.children.size() < 2 || before.positionOf(origin.children.iterator().next()).y >= rotatedRow) continue;
            Set<String> free = new LinkedHashSet<>(origin.children);
            free.removeIf(id -> !leaf(graph, id));
            if (free.size() != origin.children.size() - 1) continue;
            String child = origin.children.stream().filter(id -> !free.contains(id)).findFirst().get();
            float dx = current.positionOf(child).x - before.positionOf(child).x;
            if (dx == 0 || free.stream().anyMatch(id -> graph.hasIndependentSibling(id)
                || state.people.get(id).pinned || id.equals(state.rootId))) continue;
            float y = before.positionOf(child).y;
            LayoutSnapshot settled = current;
            if (free.stream().anyMatch(id -> before.positionOf(id).y != y
                || before.positionOf(id).x != settled.positionOf(id).x)) continue;
            float gap = dx > 0 ? before.positionOf(child).x - right(free, before)
                : left(free, before) - before.positionOf(child).x - WIDTH;
            if (gap != GAP || right(free, before) - left(free, before) != free.size() * (WIDTH + GRID) - GRID
                || FamilyBandRepair.intrusions(graph, current, origin.children) != 0) continue;
            LayoutSnapshot candidate = carrySettledParents(state, graph, current, current.shifted(free, dx, 0), y);
            if (accept(graph, constraints, current, candidate)
                && TerminalSiblingBands.keepsOriginOrder(graph, current, candidate)
                && FamilyCohesion.preserved(graph, current, candidate)) current = candidate;
        }
        return current;
    }

    // Prefer a straight drop to a child just one cell off the parent axis.
    // Translate the related households together so their lower rows stay aligned.
    private static LayoutSnapshot alignChildColumn(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot current, Set<String> rotated) {
        Set<String> children = new LinkedHashSet<>();
        for (String id : rotated) children.addAll(graph.childrenByParent.getOrDefault(id, Collections.emptySet()));
        for (String id : graph.partnerHousehold(children)) {
            FamilyLayoutGraph.ParentFamily origin = graph.parentFamilyOf(id);
            if (origin == null || origin.children.size() < 2) continue;
            float axis = FamilyAnchorProjection.average(origin.parents, current) - WIDTH / 2;
            for (String sibling : origin.children) {
                float dx = axis - current.positionOf(sibling).x;
                if (Math.abs(dx) != GRID || dx * alignmentError(origin, origin.children, current) >= 0) continue;
                Set<String> seeds = new LinkedHashSet<>(children);
                seeds.addAll(origin.children);
                Set<String> branch = descendantHouseholds(graph, seeds);
                if (branch.stream().anyMatch(key -> state.people.get(key).pinned)
                    || !Collections.disjoint(branch, origin.parents)) continue;
                LayoutSnapshot candidate = current.shifted(branch, dx, 0);
                if (accept(graph, constraints, current, candidate)
                    && TerminalSiblingBands.keepsOriginOrder(graph, current, candidate)
                    && cost(graph, candidate) < cost(graph, current)
                    && FamilyCohesion.preserved(graph, current, candidate)) return candidate;
            }
        }
        return current;
    }

    private static Set<String> descendantHouseholds(FamilyLayoutGraph graph, Collection<String> children) {
        Set<String> ids = new LinkedHashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.addAll(children);
        while (!queue.isEmpty()) {
            String id = queue.removeFirst();
            if (!ids.add(id)) continue;
            for (FamilyLayoutGraph.PartnerUnit pair : graph.partnerUnitsOf(id)) queue.addAll(pair.people);
            queue.addAll(graph.childrenByParent.getOrDefault(id, Collections.emptySet()));
        }
        return ids;
    }

    private static LayoutSnapshot shiftIntoSpace(
        TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot current, FamilyLayoutGraph.ParentFamily family,
        Collection<String> anchor, Set<String> ids, float desired
    ) {
        if (Math.abs(desired) < GRID || ids.stream().anyMatch(id -> state.people.get(id).pinned)) return current;
        float available = Math.abs(desired);
        for (String id : ids) {
            LayoutSnapshot.Position moving = current.positionOf(id);
            if (desired < 0) available = Math.min(available, moving.x - current.workspaceLeft);
            for (var entry : current.positions.entrySet()) {
                LayoutSnapshot.Position other = entry.getValue();
                if (ids.contains(entry.getKey()) || other.y != moving.y) continue;
                float gap = desired > 0 ? other.x - moving.x - WIDTH : moving.x - other.x - WIDTH;
                if (gap >= 0) available = Math.min(available, Math.max(0, gap - GAP));
                // Using spare room on one side must not open an already
                // correctly spaced boundary on the other side of the branch.
                if (gap < 0 && Math.abs(Math.abs(moving.x - other.x) - WIDTH - GAP) < .5f) return current;
            }
        }
        float shift = Math.copySign((float) Math.floor(available / GRID) * GRID, desired);
        if (Math.abs(shift) < GRID) return current;
        LayoutSnapshot next = current.shifted(ids, shift, 0);
        return accept(graph, constraints, current, next)
            && keepsClosedBands(graph, current, next, null)
            && cost(graph, next) <= cost(graph, current) + .5f
            && Math.abs(alignmentError(family, anchor, next)) < Math.abs(alignmentError(family, anchor, current))
            ? next : current;
    }

    private static LayoutSnapshot alignSiblingHouseholds(
        TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot before, FamilyLayoutGraph.ParentFamily origin
    ) {
        if (origin.children.size() < 3) return before;
        Map<String, Float> positions = new LinkedHashMap<>();
        int movedHouseholds = 0;
        float rowY = before.positionOf(origin.children.iterator().next()).y;
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (family.parents.size() != 2 || Collections.disjoint(family.parents, origin.children)
                || family.children.stream().anyMatch(id -> !leaf(graph, id))) continue;
            if (graph.partnerHousehold(family.parents).size() != 2) continue;
            if (family.parents.stream().anyMatch(id -> state.people.get(id).pinned
                || id.equals(state.rootId) || before.positionOf(id).y != rowY)) continue;
            float desired = TreeLayoutEngine.snap(FamilyAnchorProjection.spanCenter(family.children, before)
                - FamilyAnchorProjection.average(family.parents, before));
            if (Math.abs(desired) <= GAP) continue;
            for (String id : family.parents) positions.put(id, before.positionOf(id).x + desired);
            movedHouseholds++;
        }
        if (movedHouseholds < 2) return before;

        // Reserve both households' destinations before looking for a slot for
        // their free sibling. Moving one at a time can block the second pair.
        LayoutSnapshot candidate = before.withHorizontalPositions(positions);
        List<Household> units = row(state, graph, before, rowY);
        for (String id : origin.children) {
            if (state.people.get(id).pinned || id.equals(state.rootId) || !leaf(graph, id)
                || graph.hasIndependentSibling(id) || before.positionOf(id).y != rowY) continue;
            if (freeAt(id, candidate.positionOf(id).x, candidate)) continue;
            float original = before.positionOf(id).x;
            LayoutSnapshot best = candidate;
            float distance = Float.POSITIVE_INFINITY;
            for (Household unit : units) {
                if (unit.ids.contains(id) || Collections.disjoint(unit.ids, positions.keySet())) continue;
                for (float x : new float[]{left(unit.ids, candidate) - WIDTH - GAP,
                    right(unit.ids, candidate) + GAP}) {
                    if (Math.abs(original - x) >= distance || !freeAt(id, x, candidate)) continue;
                    LayoutSnapshot shifted = candidate.withHorizontalPositions(Collections.singletonMap(id, x));
                    if (!keepsClosedBands(graph, before, shifted, id)
                        || !preservesSettledFamilies(graph, before, shifted)) continue;
                    best = shifted;
                    distance = Math.abs(original - x);
                }
            }
            if (best == candidate) return before;
            candidate = best;
        }
        return accept(graph, constraints, before, candidate)
            && cost(graph, candidate) < cost(graph, before) - GRID ? candidate : before;
    }

    private static boolean freeAt(String id, float x, LayoutSnapshot snapshot) {
        float y = snapshot.positionOf(id).y;
        for (Map.Entry<String, LayoutSnapshot.Position> entry : snapshot.positions.entrySet()) {
            LayoutSnapshot.Position other = entry.getValue();
            if (!entry.getKey().equals(id) && other.y == y && Math.abs(other.x - x) < WIDTH + GRID) return false;
        }
        return true;
    }

    private static LayoutSnapshot align(
        TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot before, FamilyLayoutGraph.ParentFamily family, boolean majority
    ) {
        if (family.parents.size() != 2 || family.children.isEmpty()) return before;
        Collection<String> anchor = mainChildGroup(family.children, before);
        if (majority != (anchor != family.children)) return before;
        if (!majority && family.children.stream().anyMatch(id -> !leaf(graph, id))) return before;
        float desired = TreeLayoutEngine.snap(FamilyAnchorProjection.spanCenter(anchor, before)
            - FamilyAnchorProjection.average(family.parents, before));
        if (Math.abs(desired) <= GAP) return before;
        float rowY = before.positionOf(family.parents.get(0)).y;
        if (anchor.stream().map(before::positionOf).anyMatch(point -> point.y <= rowY)) return before;
        List<Household> row = row(state, graph, before, rowY);
        Household moving = row.stream().filter(unit -> unit.ids.size() == family.parents.size()
            && unit.ids.containsAll(family.parents)).findFirst().orElse(null);
        if (moving == null || moving.fixed) return before;

        LayoutSnapshot best = before;
        double bestCost = cost(graph, before);
        for (float shift : new float[]{desired, TreeLayoutEngine.snap(desired / 2f)}) {
            LayoutSnapshot candidate = makeRoom(before, row, moving, shift, null, false);
            if (candidate != null && !preservesSettledFamilies(graph, before, candidate)) {
                candidate = carryCenteredLeaves(state, graph, before, candidate, rowY);
            }
            if (accept(graph, constraints, before, candidate) && cost(graph, candidate) < bestCost - GRID) {
                best = candidate;
                bestCost = cost(graph, candidate);
            }
            candidate = makeRoom(before, row, moving, shift, null, true);
            if (accept(graph, constraints, before, candidate) && cost(graph, candidate) < bestCost - GRID) {
                best = candidate;
                bestCost = cost(graph, candidate);
            }
            if (candidate != null && !preservesSettledFamilies(graph, before, candidate)) {
                candidate = carrySettledParents(state, graph, before, candidate, rowY);
                if (accept(graph, constraints, before, candidate, true) && cost(graph, candidate) < bestCost - GRID) {
                    best = candidate;
                    bestCost = cost(graph, candidate);
                }
            }
            List<Household> reordered = inChildOrder(graph, before, row, moving, shift, anchor);
            if (reordered != row) {
                candidate = makeRoom(before, reordered, moving, shift, null, true);
                if (candidate != null) candidate = carrySettledParents(state, graph, before, candidate, rowY);
                if (accept(graph, constraints, before, candidate, true) && cost(graph, candidate) < bestCost - GRID) {
                    best = candidate;
                    bestCost = cost(graph, candidate);
                }
            }
            for (Household neighbor : row) {
                if (neighbor.fixed || neighbor.ids.size() != 1
                    || neighbor.right <= moving.left + shift - GRID
                    || neighbor.left >= moving.right + shift + GRID) continue;
                String id = neighbor.ids.iterator().next();
                FamilyLayoutGraph.ParentFamily origin = graph.parentFamilyOf(id);
                if (origin == null || !leaf(graph, id) || graph.hasIndependentSibling(id)) continue;
                boolean sameOrigin = !Collections.disjoint(origin.children, moving.ids);
                LayoutSnapshot opened = makeRoom(before, row, moving, shift, neighbor, true);
                if (opened == null) continue;
                Set<Float> spaces = new LinkedHashSet<>();
                if (!sameOrigin) spaces.add(TreeLayoutEngine.snap(
                    FamilyAnchorProjection.average(origin.parents, opened) - WIDTH / 2));
                for (Household nextTo : row) {
                    if (nextTo == neighbor || (sameOrigin && Collections.disjoint(nextTo.ids, origin.children))) continue;
                    float gap = nextTo.ids.size() == 1 ? GRID : GAP;
                    spaces.add(left(nextTo.ids, opened) - WIDTH - gap);
                    spaces.add(right(nextTo.ids, opened) + gap);
                }
                for (float x : spaces) {
                    if (!sameOrigin && Math.abs(x - neighbor.left) > 2 * Math.abs(shift)) continue;
                    LayoutSnapshot rehomed = opened.withHorizontalPositions(Collections.singletonMap(id, x));
                    if (!accept(graph, constraints, before, rehomed)
                        || !keepsClosedBands(graph, before, rehomed, id)) continue;
                    double score = cost(graph, rehomed);
                    if (score >= bestCost - GRID) continue;
                    best = rehomed;
                    bestCost = score;
                }
            }
        }
        return best;
    }

    // A row push may displace a neighbouring couple whose children were already
    // centered. Let their intact leaf group follow, without crossing another card.
    private static LayoutSnapshot carryCenteredLeaves(TreeState state, FamilyLayoutGraph graph,
        LayoutSnapshot before, LayoutSnapshot after, float rowY) {
        Map<String, Float> positions = new LinkedHashMap<>();
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            String first = family.parents.get(0);
            if (before.positionOf(first).y != rowY
                || Math.abs(alignmentError(family, family.children, before)) > GRID / 2) continue;
            float dx = after.positionOf(first).x - before.positionOf(first).x;
            if (dx == 0 || family.parents.stream().anyMatch(id ->
                after.positionOf(id).x - before.positionOf(id).x != dx)) continue;
            for (String id : family.children) {
                if (!leaf(graph, id)
                    || state.people.get(id).pinned || id.equals(state.rootId)) return null;
                positions.put(id, before.positionOf(id).x + dx);
            }
        }
        if (positions.isEmpty()) return null;
        for (var entry : positions.entrySet()) {
            LayoutSnapshot.Position child = before.positionOf(entry.getKey());
            for (var other : before.positions.entrySet()) {
                if (other.getValue().y != child.y || other.getKey().equals(entry.getKey())) continue;
                float x = other.getValue().x;
                float next = positions.getOrDefault(other.getKey(), x);
                if ((child.x < x) != (entry.getValue() < next)) return null;
            }
        }
        return after.withHorizontalPositions(positions);
    }

    private static LayoutSnapshot carrySettledParents(
        TreeState state, FamilyLayoutGraph graph, LayoutSnapshot before, LayoutSnapshot after, float below
    ) {
        List<FamilyLayoutGraph.ParentFamily> families = new ArrayList<>(graph.parentFamilies);
        families.sort(Comparator.comparingDouble((FamilyLayoutGraph.ParentFamily family) ->
            before.positionOf(family.parents.get(0)).y).reversed());
        LayoutSnapshot current = after;
        for (FamilyLayoutGraph.ParentFamily family : families) {
            float y = before.positionOf(family.parents.get(0)).y;
            if (y >= below) continue;
            Collection<String> children = mainChildGroup(family.children, before);
            float oldError = alignmentError(family, children, before);
            float error = alignmentError(family, children, current);
            if (Math.abs(oldError) > GRID / 2 || Math.abs(error) <= GRID / 2) continue;
            List<Household> units = row(state, graph, current, y);
            Household parents = units.stream().filter(unit -> unit.ids.size() == family.parents.size()
                && unit.ids.containsAll(family.parents)).findFirst().orElse(null);
            if (parents == null || parents.fixed) return null;
            current = makeRoom(current, units, parents, TreeLayoutEngine.snap(error - oldError), null, false);
            if (current == null) return null;
        }
        return current;
    }

    private static LayoutSnapshot closeResidualGap(
        TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot initial, LayoutSnapshot current, FamilyLayoutGraph.ParentFamily family
    ) {
        if (family.parents.size() != 2 || family.children.stream().anyMatch(id -> !leaf(graph, id)
            || state.people.get(id).pinned || id.equals(state.rootId))) return current;
        float initialError = alignmentError(family, family.children, initial);
        float error = alignmentError(family, family.children, current);
        if (Math.abs(initialError) <= GAP || Math.abs(error) >= Math.abs(initialError)
            || Math.abs(error) > 2 * GAP || Math.abs(error) <= GRID / 2) return current;
        float target = TreeLayoutEngine.snap(error);
        float y = current.positionOf(family.parents.get(0)).y;
        List<Household> units = row(state, graph, current, y);
        Household parents = units.stream().filter(unit -> unit.ids.size() == family.parents.size()
            && unit.ids.containsAll(family.parents)).findFirst().orElse(null);
        for (float childShift = -target; Math.abs(childShift) >= GRID; childShift += Math.copySign(GRID, target)) {
            LayoutSnapshot candidate = current.shifted(family.children, childShift, 0);
            if (!constraints.validate(graph, candidate).isValid()
                || !TerminalRowSpacing.keepsBandSpacing(graph, current, candidate)) continue;
            float parentShift = target + childShift;
            if (parentShift != 0f) {
                if (parents == null || parents.fixed) break;
                candidate = makeRoom(candidate, units, parents, parentShift, null, true);
                if (candidate == null) continue;
                candidate = carrySettledParents(state, graph, current, candidate, y);
            }
            if (accept(graph, constraints, current, candidate, parentShift != 0f)
                && cost(graph, candidate) < cost(graph, current) - GRID) return candidate;
        }
        return current;
    }

    private static float alignmentError(
        FamilyLayoutGraph.ParentFamily family, Collection<String> children, LayoutSnapshot snapshot
    ) {
        return FamilyAnchorProjection.spanCenter(children, snapshot)
            - FamilyAnchorProjection.average(family.parents, snapshot);
    }

    private static LayoutSnapshot makeRoom(
        LayoutSnapshot before, List<Household> row, Household moving, float shift, Household removed,
        boolean useRowSlack
    ) {
        Map<String, Float> positions = new LinkedHashMap<>();
        shift(moving, shift, before, positions);
        int start = row.indexOf(moving);
        for (int direction : new int[]{-1, 1}) {
            Household previous = moving;
            float displacement = shift;
            for (int i = start + direction; i >= 0 && i < row.size(); i += direction) {
                Household unit = row.get(i);
                if (unit == removed) continue;
                float gap = direction > 0 ? unit.left - previous.right : previous.left - unit.right;
                float minimumGap = useRowSlack && unit.ids.size() == 1 && previous.ids.size() == 1
                    ? GRID : Math.max(GRID, Math.min(GAP, gap));
                float needed = displacement - direction * (gap - minimumGap);
                if (needed * direction <= 0f) break;
                if (unit.fixed) return null;
                shift(unit, needed, before, positions);
                previous = unit;
                displacement = needed;
            }
        }
        return before.withHorizontalPositions(positions);
    }

    private static List<Household> inChildOrder(
        FamilyLayoutGraph graph, LayoutSnapshot before, List<Household> row, Household moving,
        float shift, Collection<String> anchor
    ) {
        int direction = shift > 0 ? 1 : -1;
        int start = row.indexOf(moving);
        int end = start;
        float center = FamilyAnchorProjection.spanCenter(anchor, before);
        // Only pass another household when their children's positions already
        // establish the opposite order. The candidate still must keep the bands intact.
        while (end + direction >= 0 && end + direction < row.size()) {
            Household peer = row.get(end + direction);
            if (peer.fixed || peer.ids.size() < 2
                || (direction > 0 ? peer.left >= moving.right + shift : peer.right <= moving.left + shift)) break;
            FamilyLayoutGraph.ParentFamily family = graph.parentFamilies.stream().filter(candidate ->
                candidate.parents.size() == peer.ids.size() && peer.ids.containsAll(candidate.parents)).findFirst().orElse(null);
            if (family == null || !Collections.disjoint(family.children, anchor)
                || (center - FamilyAnchorProjection.spanCenter(mainChildGroup(family.children, before), before))
                    * direction <= GAP) break;
            end += direction;
        }
        if (end == start) return row;
        List<Household> reordered = new ArrayList<>(row);
        reordered.remove(start);
        reordered.add(end, moving);
        return reordered;
    }

    private static void shift(
        Household unit, float delta, LayoutSnapshot before, Map<String, Float> positions
    ) {
        for (String id : unit.ids) positions.put(id, before.positionOf(id).x + delta);
    }

    private static LayoutSnapshot compactChildlessHouseholds(
        TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints, LayoutSnapshot initial
    ) {
        Set<Float> rows = new LinkedHashSet<>();
        for (LayoutSnapshot.Position point : initial.positions.values()) rows.add(point.y);
        LayoutSnapshot current = initial;
        for (float y : rows) {
            List<Household> units = row(state, graph, current, y);
            for (int i = 0; i < units.size(); i++) {
                Household unit = units.get(i);
                if (unit.ids.size() != 2 || unit.ids.stream().anyMatch(id -> state.people.get(id).pinned
                    || !graph.childrenByParent.getOrDefault(id, Collections.emptySet()).isEmpty())) continue;
                Household left = i > 0 ? units.get(i - 1) : null;
                Household right = i + 1 < units.size() ? units.get(i + 1) : null;
                boolean leftSibling = sharesOrigin(graph, current, left, unit, true);
                boolean rightSibling = sharesOrigin(graph, current, right, unit, false);
                if (leftSibling == rightSibling) continue;
                float gap = leftSibling ? left(unit.ids, current) - right(left.ids, current)
                    : left(right.ids, current) - right(unit.ids, current);
                if (gap <= GAP) continue;
                float delta = (gap - GAP) * (leftSibling ? -1f : 1f);
                LayoutSnapshot candidate = current.shifted(unit.ids, delta, 0);
                if (accept(graph, constraints, current, candidate)) current = candidate;
            }
        }
        return current;
    }

    private static boolean sharesOrigin(
        FamilyLayoutGraph graph, LayoutSnapshot snapshot, Household neighbor, Household unit, boolean left
    ) {
        if (neighbor == null || neighbor.ids.size() != 1) return false;
        String sibling = neighbor.ids.iterator().next();
        if (!leaf(graph, sibling)) return false;
        String near = Collections.min(unit.ids, Comparator.comparingDouble(
            id -> snapshot.positionOf(id).x * (left ? 1 : -1)));
        FamilyLayoutGraph.ParentFamily origin = graph.parentFamilyOf(sibling);
        return origin != null && origin == graph.parentFamilyOf(near);
    }

    private static double cost(FamilyLayoutGraph graph, LayoutSnapshot snapshot) {
        double cost = 0;
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            Collection<String> anchor = mainChildGroup(family.children, snapshot);
            double weight = anchor != family.children || (family.parents.size() == 2
                && family.children.stream().allMatch(id -> leaf(graph, id))) ? 4d : 1d;
            cost += weight * Math.abs(FamilyAnchorProjection.average(family.parents, snapshot)
                - FamilyAnchorProjection.spanCenter(anchor, snapshot));
        }
        return cost;
    }

    static Collection<String> mainChildGroup(Collection<String> children, LayoutSnapshot snapshot) {
        // With only two cards on one side, the distant child can still be
        // the second major branch, rather than a clear outlier.
        if (children.size() < 4) return children;
        List<String> sorted = new ArrayList<>(children);
        sorted.sort(Comparator.comparingDouble(id -> snapshot.positionOf(id).x));
        int last = sorted.size() - 1;
        float span = snapshot.positionOf(sorted.get(last)).x - snapshot.positionOf(sorted.get(0)).x;
        float leftGap = snapshot.positionOf(sorted.get(1)).x - snapshot.positionOf(sorted.get(0)).x;
        float rightGap = snapshot.positionOf(sorted.get(last)).x - snapshot.positionOf(sorted.get(last - 1)).x;
        float largest = Math.max(leftGap, rightGap);
        if (largest < 2 * (WIDTH + GAP) || largest <= 2 * (span - largest)) return children;
        return leftGap > rightGap ? sorted.subList(1, sorted.size()) : sorted.subList(0, last);
    }

    private static boolean accept(
        FamilyLayoutGraph graph, LayoutConstraints constraints, LayoutSnapshot before, LayoutSnapshot after
    ) {
        return accept(graph, constraints, before, after, false);
    }

    private static boolean accept(
        FamilyLayoutGraph graph, LayoutConstraints constraints, LayoutSnapshot before, LayoutSnapshot after,
        boolean coordinated
    ) {
        return after != null && constraints.validate(graph, after).isValid()
            && SiblingContourPacking.keepsDistinctOriginsTogether(graph, before, after)
            && (coordinated ? TerminalSiblingBands.keepsOriginOrder(graph, before, after, true)
                    && keepsClosedBands(graph, before, after, null)
                : FamilyAnchorProjection.preservesExplicitAncestrySide(graph, before, after))
            && preservesSettledFamilies(graph, before, after)
            && preservesSiblingGaps(graph, before, after)
            && TerminalRowSpacing.keepsBandSpacing(graph, before, after);
    }

    private static boolean preservesSettledFamilies(
        FamilyLayoutGraph graph, LayoutSnapshot before, LayoutSnapshot after
    ) {
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            Collection<String> children = mainChildGroup(family.children, before);
            float oldError = Math.abs(alignmentError(family, children, before));
            float nextError = Math.abs(alignmentError(family, children, after));
            if (oldError <= GRID / 2 && nextError > GRID / 2) return false;
            if (children != family.children && FamilyBandRepair.intrusions(graph, after, children)
                > FamilyBandRepair.intrusions(graph, before, children)) return false;
        }
        return true;
    }

    private static boolean preservesSiblingGaps(
        FamilyLayoutGraph graph, LayoutSnapshot before, LayoutSnapshot after
    ) {
        for (var entry : graph.siblingsByPerson.entrySet()) {
            String first = entry.getKey();
            LayoutSnapshot.Position a = before.positionOf(first);
            for (String second : entry.getValue()) {
                // An explicit sibling link without both origins is the
                // evidence for this collateral family's spacing.
                if (graph.parentFamilyOf(first) != null && graph.parentFamilyOf(second) != null) continue;
                LayoutSnapshot.Position b = before.positionOf(second);
                if (a.y != b.y || a.x >= b.x || (a.x == after.positionOf(first).x
                    && b.x == after.positionOf(second).x)) continue;
                if (after.positionOf(first).x >= after.positionOf(second).x) continue;
                Set<String> leftBlock = graph.partnerHousehold(Collections.singleton(first));
                Set<String> rightBlock = graph.partnerHousehold(Collections.singleton(second));
                if (leftBlock.size() == 1 && rightBlock.size() == 1) continue;
                float oldGap = left(rightBlock, before) - right(leftBlock, before);
                if (oldGap == GAP && left(rightBlock, after) - right(leftBlock, after) < GAP) return false;
            }
        }
        return true;
    }

    private static boolean keepsClosedBands(
        FamilyLayoutGraph graph, LayoutSnapshot before, LayoutSnapshot after, String moved
    ) {
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (family.children.contains(moved) || family.children.size() < 2) continue;
            Collection<String> anchor = mainChildGroup(family.children, before);
            if ((moved == null || before.positionOf(anchor.iterator().next()).y == before.positionOf(moved).y)
                && FamilyBandRepair.intrusions(graph, before, anchor) == 0
                && FamilyBandRepair.intrusions(graph, after, anchor) > 0) return false;
        }
        return true;
    }

    private static List<Household> row(TreeState state, FamilyLayoutGraph graph, LayoutSnapshot before, float y) {
        Set<String> visited = new HashSet<>();
        List<Household> result = new ArrayList<>();
        for (String id : graph.people.keySet()) {
            if (before.positionOf(id).y != y || !visited.add(id)) continue;
            Set<String> unit = graph.partnerHousehold(Collections.singleton(id));
            if (unit.stream().anyMatch(member -> before.positionOf(member).y != y)) {
                unit = Collections.singleton(id);
            }
            visited.addAll(unit);
            boolean fixed = unit.stream().anyMatch(member -> state.people.get(member).pinned || member.equals(state.rootId));
            result.add(new Household(unit, left(unit, before), right(unit, before), fixed));
        }
        result.sort(Comparator.comparingDouble(unit -> unit.left));
        return result;
    }

    private static boolean leaf(FamilyLayoutGraph graph, String id) {
        return graph.childrenByParent.getOrDefault(id, Collections.emptySet()).isEmpty()
            && graph.partnersByPerson.getOrDefault(id, Collections.emptySet()).isEmpty();
    }

    private static float left(Collection<String> ids, LayoutSnapshot snapshot) {
        float left = Float.POSITIVE_INFINITY;
        for (String id : ids) left = Math.min(left, snapshot.positionOf(id).x);
        return left;
    }

    private static float right(Collection<String> ids, LayoutSnapshot snapshot) {
        float right = Float.NEGATIVE_INFINITY;
        for (String id : ids) right = Math.max(right, snapshot.positionOf(id).x + WIDTH);
        return right;
    }

    private record Household(Set<String> ids, float left, float right, boolean fixed) {}
}
