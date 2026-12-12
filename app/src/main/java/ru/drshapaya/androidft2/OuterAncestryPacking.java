package ru.drshapaya.androidft2;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Packs the layers of an ancestral branch attached through one root partnership. */
final class OuterAncestryPacking {
    private static final float GRID = TreeLayoutEngine.GRID;
    private static final float WIDTH = TreeLayoutEngine.CARD_W;
    private static final float GAP = 5 * GRID;
    private static final float MAX_MOVE = 12 * (WIDTH + GAP);

    private OuterAncestryPacking() {}

    static LayoutSnapshot improve(TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot placement) {
        LayoutSnapshot best = placement;
        for (String partner : graph.partnersByPerson.getOrDefault(graph.rootId, Collections.emptySet())) {
            Set<String> branch = branchBeyondPartner(graph, partner);
            if (branch.isEmpty() || branch.size() > 64) continue;
            LayoutSnapshot packed = pack(state, graph, constraints, best, branch, partner);
            if (packed != best) best = connectRootHousehold(state, graph, constraints, packed, branch, partner);
        }
        return best;
    }

    private static LayoutSnapshot connectRootHousehold(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot before, Set<String> branch, String anchor) {
        String root = graph.rootId;
        if (state.people.get(root).pinned || state.people.get(anchor).pinned
            || graph.partnerHousehold(List.of(root, anchor)).size() != 2) return before;
        int side = before.positionOf(anchor).x > before.positionOf(root).x ? 1 : -1;
        Set<String> moving = new LinkedHashSet<>(branch);
        moving.add(root);
        Model model = new Model(before, side, moving);
        Map<Float, List<String>> rows = new LinkedHashMap<>();
        for (String id : graph.people.keySet()) {
            rows.computeIfAbsent(before.positionOf(id).y, ignored -> new ArrayList<>()).add(id);
        }
        List<String> rootRow = rows.get(before.positionOf(root).y);
        rootRow.sort(Comparator.comparingDouble(model::x));
        int at = rootRow.indexOf(root);
        if (at == 0) return before;
        String neighbor = rootRow.get(at - 1);
        float gap = model.x(root) - model.x(neighbor) - WIDTH;
        if (gap < 3 * GAP || moving.contains(neighbor)) return before;
        for (List<String> row : rows.values()) {
            row.sort(Comparator.comparingDouble(model::x));
            for (int i = 1; i < row.size(); i++) {
                String left = row.get(i - 1), right = row.get(i);
                if (!moving.contains(left) && !moving.contains(right)) continue;
                float span = model.x(right) - model.x(left);
                boolean paired = graph.partnerUnitsOf(left).stream().anyMatch(unit -> unit.people.contains(right));
                model.add(List.of(left), List.of(right), -(paired ? WIDTH + GRID : Math.min(span, WIDTH + GAP)));
                if (paired) model.add(List.of(right), List.of(left), span);
            }
        }
        model.add(List.of(root), List.of(neighbor), WIDTH + GAP);
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (Collections.disjoint(family.parents, moving) && Collections.disjoint(family.children, moving)) continue;
            String first = Collections.min(family.children, Comparator.comparingDouble(model::x));
            String last = Collections.max(family.children, Comparator.comparingDouble(model::x));
            float parent = model.center(family.parents);
            float current = Math.max(model.x(first) - parent, parent - model.x(last));
            float tolerance = family.children.contains(anchor) ? GRID : WIDTH + GAP;
            float allowed = Math.max(GAP, current) + (moving.containsAll(family.parents) ? tolerance : 0);
            model.add(List.of(first), family.parents, allowed);
            model.add(family.parents, List.of(last), allowed);
            List<String> endpoints = List.of(first, last);
            if (Math.abs(parent - model.center(endpoints)) <= GRID) {
                model.add(endpoints, family.parents, GRID);
                model.add(family.parents, endpoints, GRID);
            }
        }
        float[] limits = new float[model.ids.size()];
        float[] floors = new float[limits.length];
        for (int i = 0; i < limits.length; i++) {
            String id = model.ids.get(i);
            if (state.people.get(id).pinned) continue;
            limits[i] = (id.equals(root) || id.equals(anchor)) ? (gap - GAP) / GRID : MAX_MOVE / GRID;
            if (!id.equals(root) && !id.equals(anchor)) floors[i] = -3 * GAP / GRID;
        }
        LayoutSnapshot after = model.solve(limits, floors);
        if (after == null || !constraints.validate(graph, after).isValid()
            || !FamilyAnchorProjection.preservesExplicitAncestrySide(graph, before, after)) return before;
        FamilyBandRepair.Quality old = FamilyBandRepair.quality(graph, before);
        FamilyBandRepair.Quality next = FamilyBandRepair.quality(graph, after);
        return next.tears <= old.tears && next.unionSlack <= old.unionSlack && next.detached <= old.detached
            && next.anchorError <= old.anchorError ? after : before;
    }

    private static Set<String> branchBeyondPartner(FamilyLayoutGraph graph, String partner) {
        Set<String> found = new LinkedHashSet<>();
        List<String> pending = new ArrayList<>();
        found.add(partner);
        pending.add(partner);
        for (int i = 0; i < pending.size(); i++) {
            String id = pending.get(i);
            Set<String> neighbors = new LinkedHashSet<>();
            for (FamilyLayoutGraph.PartnerUnit pair : graph.partnerUnitsOf(id)) neighbors.addAll(pair.people);
            if (id.equals(partner)) neighbors.remove(graph.rootId);
            neighbors.addAll(graph.parentsByChild.getOrDefault(id, Collections.emptySet()));
            neighbors.addAll(graph.childrenByParent.getOrDefault(id, Collections.emptySet()));
            neighbors.addAll(graph.siblingsByPerson.getOrDefault(id, Collections.emptySet()));
            if (neighbors.contains(graph.rootId)) return Collections.emptySet();
            for (String next : neighbors) if (found.add(next)) pending.add(next);
            if (found.size() > 64) return Collections.emptySet();
        }
        return found;
    }

    private static LayoutSnapshot pack(TreeState state, FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot before, Set<String> branch, String anchor) {
        LayoutSnapshot.Position root = before.positionOf(graph.rootId);
        LayoutSnapshot.Position partner = before.positionOf(anchor);
        if (root.y != partner.y) return before;
        int side = partner.x > root.x ? 1 : -1;
        Model model = new Model(before, side, branch);
        Map<Float, List<String>> rows = new LinkedHashMap<>();
        for (String id : graph.people.keySet()) {
            rows.computeIfAbsent(before.positionOf(id).y, ignored -> new ArrayList<>()).add(id);
        }
        int wideRows = 0;
        for (List<String> row : rows.values()) {
            row.sort(Comparator.comparingDouble(model::x));
            int cut = 0;
            while (cut < row.size() && !branch.contains(row.get(cut))) cut++;
            if (cut == row.size()) continue;
            if (row.subList(cut, row.size()).stream().anyMatch(id -> !branch.contains(id))) return before;
            if (cut > 0 && model.x(row.get(cut)) - model.x(row.get(cut - 1)) - WIDTH >= 3 * GAP) wideRows++;
            for (int i = Math.max(1, cut); i < row.size(); i++) {
                String left = row.get(i - 1), right = row.get(i);
                boolean partners = graph.partnerUnitsOf(left).stream().anyMatch(unit -> unit.people.contains(right));
                float distance = model.x(right) - model.x(left);
                float gap = partners ? GRID : Math.min(GAP, distance - WIDTH);
                model.add(List.of(left), List.of(right), -(WIDTH + gap));
                if (partners) model.add(List.of(right), List.of(left), distance);
            }
        }
        if (wideRows < 2) return before;

        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (Collections.disjoint(family.parents, branch)) continue;
            String first = Collections.min(family.children, Comparator.comparingDouble(model::x));
            String last = Collections.max(family.children, Comparator.comparingDouble(model::x));
            float parent = model.center(family.parents);
            float detachment = Math.max(model.x(first) - parent, parent - model.x(last));
            model.add(List.of(first), family.parents, Math.max(GAP, detachment));
            model.add(family.parents, List.of(last), Math.max(GAP, detachment));
            List<String> endpoints = List.of(first, last);
            float centerError = Math.abs(parent - model.center(endpoints));
            if (centerError <= GRID / 2) {
                model.add(endpoints, family.parents, GRID);
                model.add(family.parents, endpoints, GRID);
            }
        }
        float[] limits = new float[model.ids.size()];
        for (int i = 0; i < limits.length; i++) {
            String id = model.ids.get(i);
            if (id.equals(anchor) || state.people.get(id).pinned) continue;
            float available = side > 0 ? before.positionOf(id).x - before.workspaceLeft
                : TreeLayoutEngine.MAX_SURFACE_SIZE - WIDTH - before.positionOf(id).x;
            limits[i] = Math.min(MAX_MOVE, available) / GRID;
        }
        LayoutSnapshot after = model.solve(limits);
        if (after == null || after.bounds().width() > before.bounds().width() - GAP
            || !constraints.validate(graph, after).isValid()
            || !FamilyAnchorProjection.preservesExplicitAncestrySide(graph, before, after)) return before;
        after = alignParentsAboveTerminalChildren(state, graph, constraints, after, branch, anchor, side);
        FamilyBandRepair.Quality old = FamilyBandRepair.quality(graph, before);
        FamilyBandRepair.Quality next = FamilyBandRepair.quality(graph, after);
        return next.tears == old.tears && next.unionSlack <= old.unionSlack && next.detached <= old.detached
            && next.anchorError <= old.anchorError ? after : before;
    }

    private static LayoutSnapshot alignParentsAboveTerminalChildren(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, LayoutSnapshot placement, Set<String> branch, String anchor, int side) {
        LayoutSnapshot current = placement;
        for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
            if (!branch.containsAll(family.parents) || family.parents.contains(anchor)
                || !family.parents.containsAll(graph.partnerHousehold(family.parents))) continue;
            if (family.parents.stream().anyMatch(id -> state.people.get(id).pinned
                || graph.parentsByChild.containsKey(id) || graph.hasIndependentSibling(id))) continue;
            List<String> leaves = new ArrayList<>();
            for (String id : family.children) {
                if (!graph.childrenByParent.containsKey(id)
                    && graph.partnerHousehold(Collections.singleton(id)).size() == 1) leaves.add(id);
            }
            if (leaves.size() < 2 || leaves.size() != family.children.size() - 1) continue;
            LayoutSnapshot before = current;
            LayoutSnapshot.Position firstLeaf = before.positionOf(leaves.get(0));
            if (leaves.stream().anyMatch(id -> before.positionOf(id).y != firstLeaf.y)) continue;
            float leafCenter = FamilyAnchorProjection.spanCenter(leaves, before);
            float center = FamilyAnchorProjection.spanCenter(family.children, before);
            if (side * (center - leafCenter) < 3 * GAP) continue;
            float delta = TreeLayoutEngine.snap(leafCenter - FamilyAnchorProjection.average(family.parents, before));
            if (side * delta >= 0) continue;
            LayoutSnapshot candidate = before.shifted(family.parents, delta, 0);
            if (!constraints.validate(graph, candidate).isValid()
                || !FamilyAnchorProjection.preservesRowGaps(graph, before, candidate)
                || !FamilyAnchorProjection.preservesExplicitAncestrySide(graph, before, candidate)
                || !TerminalSiblingBands.keepsOriginOrder(graph, before, candidate)) continue;
            FamilyBandRepair.Quality old = FamilyBandRepair.quality(graph, before);
            FamilyBandRepair.Quality next = FamilyBandRepair.quality(graph, candidate);
            if (next.tears == old.tears && next.detached <= old.detached && next.anchorError <= old.anchorError) current = candidate;
        }
        return current;
    }

    private static final class Model {
        final LayoutSnapshot before;
        final int side;
        final List<String> ids;
        final Map<String, Integer> index = new LinkedHashMap<>();
        final List<Bound> bounds = new ArrayList<>();

        Model(LayoutSnapshot before, int side, Collection<String> people) {
            this.before = before;
            this.side = side;
            ids = new ArrayList<>(people);
            for (int i = 0; i < ids.size(); i++) index.put(ids.get(i), i);
        }

        float x(String id) { return side * before.positionOf(id).x; }

        float center(Collection<String> people) {
            float sum = 0;
            for (String id : people) sum += x(id);
            return sum / people.size();
        }

        void add(Collection<String> left, Collection<String> right, float maxDifference) {
            Map<Integer, Float> coefficients = new LinkedHashMap<>();
            for (String id : left) if (index.containsKey(id)) coefficients.merge(index.get(id), -1f / left.size(), Float::sum);
            for (String id : right) if (index.containsKey(id)) coefficients.merge(index.get(id), 1f / right.size(), Float::sum);
            if (!coefficients.isEmpty()) {
                bounds.add(new Bound(coefficients, (maxDifference - center(left) + center(right)) / GRID));
            }
        }

        LayoutSnapshot solve(float[] limits) {
            return solve(limits, new float[limits.length]);
        }

        LayoutSnapshot solve(float[] limits, float[] floors) {
            float[] movement = limits.clone();
            // Start at the tightest row packing. Back off only the moves that
            // violate a junction or row constraint, stopping at grid coordinates.
            for (int pass = 0; pass < 128; pass++) {
                boolean changed = false;
                for (Bound bound : bounds) {
                    float excess = -bound.maximum;
                    float weight = 0;
                    for (var item : bound.coefficients.entrySet()) {
                        float value = item.getValue();
                        float move = movement[item.getKey()];
                        excess += value * move;
                        if (move > floors[item.getKey()] && value > 0) weight += value;
                    }
                    if (excess < .001f) continue;
                    if (weight == 0) return null;
                    float reduction = (float) Math.ceil(excess / weight - .001f);
                    for (var item : bound.coefficients.entrySet()) {
                        if (item.getValue() <= 0) continue;
                        int id = item.getKey();
                        movement[id] = Math.max(floors[id], movement[id] - reduction);
                    }
                    changed = true;
                }
                if (changed) continue;
                maximizeFeasibleMoves(movement, limits);
                Map<String, Float> result = new LinkedHashMap<>();
                for (int i = 0; i < ids.size(); i++) {
                    String id = ids.get(i);
                    result.put(id, before.positionOf(id).x - side * GRID * movement[i]);
                }
                return before.withHorizontalPositions(result);
            }
            return null;
        }

        private void maximizeFeasibleMoves(float[] movement, float[] limits) {
            // Tight constraints can make two horizontal moves depend on each other.
            // Advance them together and stop at the next constraint or workspace limit.
            for (int pass = 0; pass < 4; pass++) {
                boolean changed = false;
                for (int seed = 0; seed < movement.length; seed++) {
                    if (movement[seed] >= limits[seed]) continue;
                    boolean[] advancing = new boolean[movement.length];
                    advancing[seed] = true;
                    boolean expanded;
                    do {
                        expanded = false;
                        for (Bound bound : bounds) {
                            float rate = bound.rate(advancing);
                            if (rate <= .001f || bound.room(movement) >= rate - .001f) continue;
                            for (var term : bound.coefficients.entrySet()) {
                                int idx = term.getKey();
                                if (term.getValue() < 0 && !advancing[idx] && movement[idx] < limits[idx]) {
                                    advancing[idx] = true;
                                    expanded = true;
                                }
                            }
                        }
                    } while (expanded);
                    float increase = Float.POSITIVE_INFINITY;
                    for (int i = 0; i < movement.length; i++) {
                        if (advancing[i]) increase = Math.min(increase, limits[i] - movement[i]);
                    }
                    for (Bound bound : bounds) {
                        float rate = bound.rate(advancing);
                        if (rate > .001f) increase = Math.min(increase, bound.room(movement) / rate);
                    }
                    increase = (float) Math.floor(increase + .001f);
                    if (increase < 1) continue;
                    for (int i = 0; i < movement.length; i++) if (advancing[i]) movement[i] += increase;
                    changed = true;
                }
                if (!changed) break;
            }
        }
    }

    private record Bound(Map<Integer, Float> coefficients, float maximum) {
        float rate(boolean[] advancing) {
            float sum = 0;
            for (var item : coefficients.entrySet()) if (advancing[item.getKey()]) sum += item.getValue();
            return sum;
        }

        float room(float[] movement) {
            float remaining = maximum;
            for (var item : coefficients.entrySet()) remaining -= item.getValue() * movement[item.getKey()];
            return remaining;
        }
    }
}
