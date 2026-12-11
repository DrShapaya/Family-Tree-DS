package ru.drshapaya.androidft2;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Attempts local moves around interleaved siblings after full arrangement. */
final class FamilyRowUnmixing {
    private static final float GRID = TreeLayoutEngine.GRID;
    private static final float WIDTH = TreeLayoutEngine.CARD_W;
    private static final float BRANCH_GAP = 5 * GRID;
    private static final float MAX_SHIFT = 8 * (WIDTH + BRANCH_GAP);
    private static final float LARGE_GAP = 3 * BRANCH_GAP;
    private static final int MAX_BRANCH_CARDS = 18;
    private static final int MAX_PASSES = 4;
    private static final int MAX_FIRST_MOVES = 24;
    private static final int MAX_SECOND_SHIFTS = 8;

    private FamilyRowUnmixing() {}

    static boolean improve(TreeState state, FamilyLayoutGraph graph) {
        LayoutSnapshot initial = LayoutSnapshot.capture(state);
        LayoutSnapshot current = initial;
        LayoutConstraints constraints = new LayoutConstraints();
        if (!constraints.validate(graph, current).isValid()) return false;
        FamilyRows rows = new FamilyRows(graph, current);
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            LayoutSnapshot next = bestMove(state, graph, constraints, rows, current);
            if (next == current) break;
            current = next;
        }
        if (current != initial) current.applyTo(state);
        return current != initial;
    }

    private static LayoutSnapshot bestMove(TreeState state, FamilyLayoutGraph graph,
        LayoutConstraints constraints, FamilyRows rows, LayoutSnapshot before) {
        List<Band> mixed = new ArrayList<>();
        Map<Band, Metrics> original = new LinkedHashMap<>();
        for (Band band : rows.bands) {
            Metrics previous = band.measure(before);
            original.put(band, previous);
            if (previous.intrusions >= 2 && band.singleRow) mixed.add(band);
        }
        if (mixed.isEmpty()) return before;

        Set<Set<String>> groups = new LinkedHashSet<>();
        Set<Set<String>> seeds = new HashSet<>();
        for (Band band : mixed) {
            Metrics m = original.get(band);
            for (String id : rows.byY.get(band.row)) {
                float x = before.positionOf(id).x;
                if (x < m.left || x > m.right) continue;
                Set<String> household = rows.households.get(id);
                if (seeds.add(household)) {
                    addGroup(state, graph, groups, household);
                    addCenteredContour(state, groups, household, rows, original);
                }
                // Terminal siblings can move as one intact strip.
                Band origin = rows.byChild.get(id);
                if (origin != null && origin.singleRow && origin.terminal
                    && original.get(origin).intrusions == 0) {
                    addGroup(state, graph, groups, origin.family.children);
                }
            }
        }

        LayoutSnapshot best = before;
        double bestGain = 0;
        LayoutSnapshot compacted = before;
        double bestCompaction = 0;
        List<Trial> trials = new ArrayList<>();
        for (Set<String> group : groups) {
            List<Band> affectedBands = affectedBands(rows, before, group);
            for (float dx : possibleShifts(before, rows, group)) {
                LayoutSnapshot candidate = before.shifted(group, dx, 0);
                float movement = group.size() * Math.abs(dx);
                double gain = gain(affectedBands, original, before, candidate, movement, best == before);
                if (gain > bestGain && validMove(graph, constraints, before, candidate)) {
                    bestGain = gain;
                    best = candidate;
                } else if (best == before) {
                    if (-gain > bestCompaction && validMove(graph, constraints, before, candidate)) {
                        bestCompaction = -gain;
                        compacted = candidate;
                    }
                    if (gain >= 0) addTrial(trials, group, dx, candidate, movement, affectedBands, original);
                }
            }
        }
        if (best != before) return best;

        // Check the completed move against the original layout. Moving a family
        // first can pull it away from its parents until the junction follows.
        for (Trial trial : trials) {
            if (!validMove(graph, constraints, before, trial.intermediate)) continue;
            Set<Set<String>> followers = new LinkedHashSet<>();
            for (Band band : affectedBands(rows, before, trial.group)) {
                boolean sharesJunction = !Collections.disjoint(trial.group, band.family.children)
                    || !Collections.disjoint(trial.group, band.family.parents);
                if (!sharesJunction && band.measure(trial.intermediate).intrusions <= original.get(band).intrusions) continue;
                for (String parent : band.family.parents)
                    addGroup(state, graph, followers, rows.households.get(parent));
                for (String child : band.family.children)
                    addGroup(state, graph, followers, rows.households.get(child));
                if (band.terminal) addGroup(state, graph, followers, band.family.children);
            }
            for (Set<String> group : followers) {
                if (!Collections.disjoint(group, trial.group)) continue;
                Set<String> combined = new LinkedHashSet<>(group);
                combined.addAll(trial.group);
                List<Band> affected = affectedBands(rows, before, combined);
                List<Float> nearby = possibleShifts(trial.intermediate, rows, group);
                Set<Float> shifts = new LinkedHashSet<>();
                shifts.add(trial.shift);
                LayoutSnapshot oneStep = trial.intermediate.shifted(group, GRID, 0);
                for (Band band : affected) {
                    if (Collections.disjoint(group, band.family.parents)
                        && Collections.disjoint(group, band.family.children)) continue;
                    float error = band.centerOffset(trial.intermediate);
                    float perGrid = band.centerOffset(oneStep) - error;
                    if (perGrid == 0) continue;
                    shifts.add(TreeLayoutEngine.snap(-error * GRID / perGrid));
                }
                shifts.addAll(nearby.subList(0, Math.min(MAX_SECOND_SHIFTS, nearby.size())));
                for (float dx : shifts) {
                    if (Math.abs(dx) < GRID || Math.abs(dx) > MAX_SHIFT) continue;
                    LayoutSnapshot candidate = trial.intermediate.shifted(group, dx, 0);
                    float movement = trial.movement + group.size() * Math.abs(dx);
                    double gain = gain(affected, original, before, candidate, movement, false);
                    if (gain <= bestGain || !validMove(graph, constraints, before, candidate)) continue;
                    bestGain = gain;
                    best = candidate;
                }
            }
        }
        return best == before ? compacted : best;
    }

    private static void addCenteredContour(TreeState state, Set<Set<String>> groups,
        Set<String> household, FamilyRows rows, Map<Band, Metrics> original) {
        if (household.size() > MAX_BRANCH_CARDS || fixed(state, household)) return;
        Set<String> contour = new LinkedHashSet<>(household);
        boolean expanded;
        do {
            expanded = false;
            for (Band band : rows.bands) {
                Metrics previous = original.get(band);
                if (!band.singleRow || previous.centerError > GRID / 2 || previous.intrusions > 0) continue;
                if (!contour.containsAll(band.family.parents)
                    && Collections.disjoint(contour, band.family.children)) continue;
                for (String id : band.family.parents) expanded |= contour.addAll(rows.households.get(id));
                for (String id : band.family.children) expanded |= contour.addAll(rows.households.get(id));
                if (contour.size() > MAX_BRANCH_CARDS || fixed(state, contour)) return;
            }
        } while (expanded);
        groups.add(contour);
    }

    private static List<Band> affectedBands(FamilyRows rows, LayoutSnapshot before, Set<String> group) {
        Set<Float> affectedRows = new HashSet<>();
        for (String id : group) affectedRows.add(before.positionOf(id).y);
        List<Band> affected = new ArrayList<>();
        for (Band band : rows.bands) {
            if (affectedRows.contains(band.row) || !Collections.disjoint(group, band.family.parents)
                || !Collections.disjoint(group, band.family.children)) affected.add(band);
        }
        return affected;
    }

    private static void addTrial(List<Trial> trials, Set<String> group, float dx, LayoutSnapshot candidate, float movement,
        List<Band> affected, Map<Band, Metrics> original) {
        int removed = 0;
        int introduced = 0;
        double penalty = 0;
        for (Band band : affected) {
            Metrics previous = original.get(band);
            Metrics next = band.measure(candidate);
            int change = previous.intrusions - next.intrusions;
            removed += Math.max(0, change);
            introduced += Math.max(0, -change);
            penalty += Math.max(0, next.detached - previous.detached)
                + Math.max(0, next.centerError - previous.centerError) / 2;
        }
        if (removed == 0) return;
        double priority = (removed - introduced) * (WIDTH + BRANCH_GAP) - penalty / 4 - movement / 32d;
        if (trials.size() == MAX_FIRST_MOVES && trials.get(trials.size() - 1).priority >= priority) return;
        trials.add(new Trial(group, dx, candidate, movement, priority));
        trials.sort(Comparator.comparingDouble(Trial::priority).reversed());
        if (trials.size() > MAX_FIRST_MOVES) trials.remove(trials.size() - 1);
    }

    private static boolean validMove(FamilyLayoutGraph graph, LayoutConstraints constraints,
        LayoutSnapshot before, LayoutSnapshot candidate) {
        return constraints.validate(graph, candidate).isValid()
            && FamilyAnchorProjection.preservesRowGaps(graph, before, candidate)
            && keepsSiblingOrder(graph, before, candidate)
            && TerminalSiblingBands.keepsOriginOrder(graph, before, candidate)
            && FamilyAnchorProjection.preservesExplicitAncestrySide(graph, before, candidate);
    }

    private static void addGroup(TreeState state, FamilyLayoutGraph graph, Set<Set<String>> groups,
        Collection<String> household) {
        if (household.size() > MAX_BRANCH_CARDS || fixed(state, household)) return;
        groups.add(new LinkedHashSet<>(household));

        Set<String> descendants = new LinkedHashSet<>(household);
        List<String> pending = new ArrayList<>(household);
        for (int i = 0; i < pending.size(); i++) {
            String id = pending.get(i);
            for (String child : graph.childrenByParent.getOrDefault(id, Collections.emptySet())) {
                if (descendants.contains(child)) continue;
                Set<String> family = graph.partnerHousehold(Collections.singleton(child));
                // Include only descendants whose parents and partner origins are inside the contour.
                if (family.stream().anyMatch(member -> !descendants.containsAll(
                    graph.parentsByChild.getOrDefault(member, Collections.emptySet())))) continue;
                for (String member : family) if (descendants.add(member)) pending.add(member);
                if (descendants.size() > MAX_BRANCH_CARDS) return;
            }
        }
        if (!fixed(state, descendants)) groups.add(descendants);

        // A junction whose children all move can follow them to keep the
        // existing parent-to-child alignment.
        Set<String> withParents = new LinkedHashSet<>(descendants);
        for (String id : household) {
            Set<String> parents = graph.parentsByChild.get(id);
            if (parents == null) continue;
            Set<String> upper = graph.partnerHousehold(parents);
            if (upper.stream().allMatch(parent -> descendants.containsAll(
                graph.childrenByParent.getOrDefault(parent, Collections.emptySet())))) withParents.addAll(upper);
        }
        if (withParents.size() <= MAX_BRANCH_CARDS && !fixed(state, withParents)) groups.add(withParents);
    }

    private static boolean fixed(TreeState state, Collection<String> ids) {
        return ids.contains(state.rootId) || ids.stream().anyMatch(id -> state.people.get(id).pinned);
    }

    private static List<Float> possibleShifts(LayoutSnapshot before, FamilyRows rows, Set<String> group) {
        List<Interval> forbidden = new ArrayList<>();
        float minimum = -MAX_SHIFT;
        float maximum = MAX_SHIFT;
        for (String id : group) {
            LayoutSnapshot.Position p = before.positionOf(id);
            minimum = Math.max(minimum, before.workspaceLeft - p.x);
            maximum = Math.min(maximum, TreeLayoutEngine.MAX_SURFACE_SIZE - WIDTH - p.x);
            for (String other : rows.byY.get(p.y)) {
                if (group.contains(other)) continue;
                float distance = before.positionOf(other).x - p.x;
                float clearance = Math.max(GRID, Math.min(BRANCH_GAP, Math.abs(distance) - WIDTH));
                forbidden.add(new Interval(distance - WIDTH - clearance, distance + WIDTH + clearance));
            }
        }
        // The closest point in a free interval is enough. Probing both ends
        // also lets a group cross an entire neighboring household in one move.
        Set<Float> boundaries = new LinkedHashSet<>();
        for (Interval interval : forbidden) {
            if (interval.left >= minimum && interval.left <= maximum) boundaries.add(interval.left);
            if (interval.right >= minimum && interval.right <= maximum) boundaries.add(interval.right);
        }
        List<Float> shifts = new ArrayList<>();
        for (float shift : boundaries) {
            if (Math.abs(shift) >= GRID && forbidden.stream().noneMatch(r -> shift > r.left && shift < r.right)) {
                shifts.add(shift);
            }
        }
        shifts.sort(Comparator.comparingDouble((Float x) -> Math.abs(x)).thenComparingDouble(x -> x));
        return shifts;
    }

    private static double gain(List<Band> affected, Map<Band, Metrics> original, LayoutSnapshot before,
        LayoutSnapshot candidate, float movement, boolean compact) {
        int removed = 0;
        double centerChange = 0;
        boolean worsensAttachment = false;
        for (Band band : affected) {
            Metrics old = original.get(band);
            Metrics next = band.measure(candidate);
            if (next.intrusions > old.intrusions || next.detached > Math.max(old.detached, BRANCH_GAP)
                || (old.centerError <= GRID / 2 && next.centerError > GRID / 2)
                || !band.keepsChildOrder(before, candidate)) return 0;
            removed += old.intrusions - next.intrusions;
            centerChange += next.centerError - old.centerError;
            worsensAttachment |= next.detached > old.detached;
        }
        if (removed == 0) {
            // Some interleavings cannot be removed safely. Close unused space
            // within those rows without lengthening another family's junction.
            if (!compact || worsensAttachment) return 0;
            double gapReduction = 0;
            for (Band band : affected) {
                Metrics old = original.get(band);
                if (old.intrusions < 2 || !band.singleRow) continue;
                Metrics next = band.measure(candidate);
                float spanReduction = (old.right - old.left) - (next.right - next.left);
                if (spanReduction < 0) return 0;
                float previousGap = band.largestGap(before, old);
                float nextGap = band.largestGap(candidate, next);
                if (nextGap > previousGap) return 0;
                gapReduction += Math.min(spanReduction, Math.max(0, previousGap - Math.max(LARGE_GAP, nextGap)));
            }
            if (gapReduction < 2 * GRID) return 0;
            return -Math.max(0, gapReduction - Math.max(0, centerChange) - movement / 16d);
        }
        // Save enough room for at least one card per removed intrusion to
        // justify changes in the affected centering and total movement.
        return removed * (WIDTH + BRANCH_GAP) - Math.max(0, centerChange) * .75 - movement / 32d;
    }

    private static boolean keepsSiblingOrder(FamilyLayoutGraph graph, LayoutSnapshot before, LayoutSnapshot after) {
        for (var entry : graph.siblingsByPerson.entrySet()) {
            for (String sibling : entry.getValue()) {
                LayoutSnapshot.Position a = before.positionOf(entry.getKey());
                LayoutSnapshot.Position b = before.positionOf(sibling);
                if (a.y == b.y && (a.x - b.x) * (after.positionOf(entry.getKey()).x - after.positionOf(sibling).x) < 0) return false;
            }
        }
        return true;
    }

    private record Interval(float left, float right) {}
    private record Trial(Set<String> group, float shift, LayoutSnapshot intermediate, float movement, double priority) {}
    private record Metrics(float left, float right, int intrusions, float centerError, float detached) {}

    private static final class FamilyRows {
        final Map<Float, List<String>> byY = new LinkedHashMap<>();
        final Map<String, Set<String>> households = new HashMap<>();
        final Map<String, Band> byChild = new HashMap<>();
        final List<Band> bands = new ArrayList<>();

        FamilyRows(FamilyLayoutGraph graph, LayoutSnapshot snapshot) {
            for (String id : graph.people.keySet()) {
                byY.computeIfAbsent(snapshot.positionOf(id).y, ignored -> new ArrayList<>()).add(id);
                if (households.containsKey(id)) continue;
                Set<String> household = graph.partnerHousehold(Collections.singleton(id));
                for (String member : household) households.put(member, household);
            }
            for (FamilyLayoutGraph.ParentFamily family : graph.parentFamilies) {
                Band band = new Band(family, snapshot, this, graph);
                bands.add(band);
                for (String id : family.children) byChild.put(id, band);
            }
        }
    }

    private static final class Band {
        final FamilyLayoutGraph.ParentFamily family;
        final List<String> foreign;
        final List<String> rowCards;
        final float row;
        final boolean singleRow;
        final boolean terminal;

        Band(FamilyLayoutGraph.ParentFamily family, LayoutSnapshot snapshot, FamilyRows rows, FamilyLayoutGraph graph) {
            this.family = family;
            row = snapshot.positionOf(family.children.iterator().next()).y;
            singleRow = family.children.stream().allMatch(id -> snapshot.positionOf(id).y == row);
            terminal = family.children.stream().allMatch(id -> rows.households.get(id).size() == 1
                && !graph.childrenByParent.containsKey(id) && !graph.hasIndependentSibling(id));
            Set<String> own = new HashSet<>();
            for (String id : family.children) own.addAll(rows.households.get(id));
            rowCards = rows.byY.get(row);
            foreign = new ArrayList<>(rowCards);
            foreign.removeAll(own);
        }

        float largestGap(LayoutSnapshot snapshot, Metrics extent) {
            List<Float> positions = new ArrayList<>();
            for (String id : rowCards) {
                float x = snapshot.positionOf(id).x;
                if (x >= extent.left && x <= extent.right) positions.add(x);
            }
            Collections.sort(positions);
            float largest = 0;
            for (int i = 1; i < positions.size(); i++) {
                largest = Math.max(largest, positions.get(i) - positions.get(i - 1) - WIDTH);
            }
            return largest;
        }

        Metrics measure(LayoutSnapshot snapshot) {
            float left = Float.POSITIVE_INFINITY;
            float right = Float.NEGATIVE_INFINITY;
            for (String id : family.children) {
                float x = snapshot.positionOf(id).x;
                left = Math.min(left, x);
                right = Math.max(right, x);
            }
            int intrusions = 0;
            for (String id : foreign) {
                float x = snapshot.positionOf(id).x;
                if (x > left && x < right) intrusions++;
            }
            float parent = FamilyAnchorProjection.average(family.parents, snapshot) - WIDTH / 2;
            return new Metrics(left, right, intrusions, Math.abs(parent - (left + right) / 2),
                Math.max(0, Math.max(left - parent, parent - right)));
        }

        boolean keepsChildOrder(LayoutSnapshot before, LayoutSnapshot after) {
            if (!singleRow || family.children.size() < 2) return true;
            List<String> children = new ArrayList<>(family.children);
            children.sort(Comparator.comparingDouble(id -> before.positionOf(id).x));
            float previous = Float.NEGATIVE_INFINITY;
            for (String id : children) {
                float x = after.positionOf(id).x;
                if (x < previous) return false;
                previous = x;
            }
            return true;
        }

        float centerOffset(LayoutSnapshot snapshot) {
            return FamilyAnchorProjection.average(family.parents, snapshot)
                - FamilyAnchorProjection.spanCenter(family.children, snapshot);
        }
    }
}
