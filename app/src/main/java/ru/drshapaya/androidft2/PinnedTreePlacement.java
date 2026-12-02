package ru.drshapaya.androidft2;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Fits an already ordered tree around the original positions of its pinned cards. */
final class PinnedTreePlacement {
    private static final float MIN_STEP = TreeLayoutEngine.CARD_W + TreeLayoutEngine.GRID;

    private PinnedTreePlacement() {}

    static LayoutConstraints.Violation fit(
        TreeState state, FamilyLayoutGraph graph, Map<String, LayoutSnapshot.Position> pins
    ) {
        List<List<Person>> unpinnedComponents = new ArrayList<>();
        List<LayoutSnapshot.Bounds> occupied = new ArrayList<>();
        for (Set<String> component : graph.components) {
            List<Person> people = new ArrayList<>(component.size());
            List<Person> anchors = new ArrayList<>();
            for (String id : component) {
                Person person = state.people.get(id);
                people.add(person);
                if (pins.containsKey(id)) anchors.add(person);
            }
            if (anchors.isEmpty()) {
                unpinnedComponents.add(people);
                continue;
            }
            LayoutConstraints.Violation problem = fitComponent(people, anchors, pins);
            if (problem != null) return problem;
            occupied.add(bounds(people));
        }

        for (List<Person> people : unpinnedComponents) {
            LayoutSnapshot.Bounds area = bounds(people);
            float shift = 0f;
            // Keep the initial placement unless an anchored component occupies it.
            // Move a whole component so its internal connections stay compact.
            occupied.sort(Comparator.comparingDouble(bound -> bound.left));
            for (LayoutSnapshot.Bounds obstacle : occupied) {
                if (area.top >= obstacle.bottom || obstacle.top >= area.bottom
                    || area.left + shift >= obstacle.right + TreeLayoutEngine.GRID
                    || area.right + shift <= obstacle.left - TreeLayoutEngine.GRID) continue;
                shift = (float) Math.ceil((obstacle.right + TreeLayoutEngine.GRID - area.left)
                    / TreeLayoutEngine.GRID) * TreeLayoutEngine.GRID;
            }
            if (shift != 0f) for (Person person : people) person.x += shift;
            occupied.add(bounds(people));
        }
        return null;
    }

    private static LayoutConstraints.Violation fitComponent(
        List<Person> people, List<Person> anchors, Map<String, LayoutSnapshot.Position> pins
    ) {
        Person reference = anchors.get(0);
        LayoutSnapshot.Position target = pins.get(reference.id);
        float dx = target.x - reference.x;
        float dy = target.y - reference.y;
        boolean rigid = true;
        for (Person anchor : anchors) {
            LayoutSnapshot.Position fixed = pins.get(anchor.id);
            if (Math.abs(anchor.y + dy - fixed.y) > 0.5f) return conflict(reference.id, anchor.id);
            if (anchor.x + dx != fixed.x) rigid = false;
        }

        if (!rigid) {
            Map<Float, List<Person>> rows = new TreeMap<>();
            for (Person person : people) {
                rows.computeIfAbsent(person.y, ignored -> new ArrayList<>()).add(person);
            }
            for (List<Person> row : rows.values()) {
                LayoutConstraints.Violation problem = fitRow(row, pins, dx);
                if (problem != null) return problem;
            }
        }
        for (Person person : people) {
            LayoutSnapshot.Position fixed = pins.get(person.id);
            if (fixed != null) {
                person.x = fixed.x;
                person.y = fixed.y;
            } else {
                if (rigid) person.x += dx;
                person.y += dy;
            }
        }
        return null;
    }

    private static LayoutConstraints.Violation fitRow(
        List<Person> row, Map<String, LayoutSnapshot.Position> pins, float componentShift
    ) {
        row.sort(Comparator.comparingDouble(person -> person.x));
        int previous = -1;
        float previousOriginal = 0f;
        for (int index = 0; index < row.size(); index++) {
            Person anchor = row.get(index);
            LayoutSnapshot.Position fixed = pins.get(anchor.id);
            if (fixed == null) continue;
            float currentShift = fixed.x - anchor.x;
            if (previous == -1) {
                float limit = fixed.x;
                for (int i = index - 1; i >= 0; i--) {
                    Person person = row.get(i);
                    person.x = Math.min(person.x + currentShift, limit - MIN_STEP);
                    limit = person.x;
                }
            } else {
                Person leftAnchor = row.get(previous);
                if (fixed.x - leftAnchor.x < (index - previous) * MIN_STEP) {
                    return conflict(leftAnchor.id, anchor.id);
                }
                float previousShift = leftAnchor.x - previousOriginal;
                float left = leftAnchor.x;
                for (int i = previous + 1; i < index; i++) {
                    Person person = row.get(i);
                    float fraction = (person.x - previousOriginal) / (anchor.x - previousOriginal);
                    float desired = person.x + previousShift + fraction * (currentShift - previousShift);
                    float limit = fixed.x - (index - i) * MIN_STEP;
                    person.x = Math.max(left + MIN_STEP, Math.min(limit, TreeLayoutEngine.snap(desired)));
                    left = person.x;
                }
            }
            previous = index;
            previousOriginal = anchor.x;
            anchor.x = fixed.x;
        }
        if (previous == -1) {
            for (Person person : row) person.x += componentShift;
        } else {
            float limit = row.get(previous).x;
            float shift = limit - previousOriginal;
            for (int i = previous + 1; i < row.size(); i++) {
                Person person = row.get(i);
                person.x = Math.max(person.x + shift, limit + MIN_STEP);
                limit = person.x;
            }
        }
        return null;
    }

    private static LayoutSnapshot.Bounds bounds(Collection<Person> people) {
        float left = Float.POSITIVE_INFINITY;
        float top = Float.POSITIVE_INFINITY;
        float right = Float.NEGATIVE_INFINITY;
        float bottom = Float.NEGATIVE_INFINITY;
        for (Person person : people) {
            left = Math.min(left, person.x);
            top = Math.min(top, person.y);
            right = Math.max(right, person.x + TreeLayoutEngine.CARD_W);
            bottom = Math.max(bottom, person.y + TreeLayoutEngine.CARD_H);
        }
        return new LayoutSnapshot.Bounds(left, top, right, bottom);
    }

    private static LayoutConstraints.Violation conflict(String first, String second) {
        return new LayoutConstraints.Violation("pin-conflict", first, second, "Конфликт закреплений");
    }
}
