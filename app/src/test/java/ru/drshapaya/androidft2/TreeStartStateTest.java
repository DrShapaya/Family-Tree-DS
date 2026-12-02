package ru.drshapaya.androidft2;

import org.junit.Test;
import static org.junit.Assert.*;

public class TreeStartStateTest {
    private TreeState starter() {
        TreeState state = new TreeState();
        Person p = new Person("starter");
        p.name = "Первый человек";
        p.starterPlaceholder = true;
        state.people.put(p.id, p);
        state.rootId = p.id;
        return state;
    }

    @Test public void onlyExplicitPristineStarterQualifies() {
        assertTrue(new TreeState().needsTreeStart());
        TreeState state = starter();
        assertTrue(state.needsTreeStart());
        Person p = state.people.get("starter");
        p.starterPlaceholder = false;
        assertFalse(state.needsTreeStart());
        p.starterPlaceholder = true;
        p.bornMonth = "3";
        assertFalse(state.needsTreeStart());
        p.bornMonth = "";
        p.genderManual = true;
        assertFalse(state.needsTreeStart());
        p.genderManual = false;
        p.memories.add(new Memory());
        assertFalse(state.needsTreeStart());
    }

    @Test public void provenanceSurvivesCopiesAndUndo() {
        TreeState before = starter();
        TreeState copy = TreeStateCopier.copy(before);
        assertTrue(copy.needsTreeStart());
        copy.people.get("starter").notes = "Частичная запись";
        assertFalse(copy.needsTreeStart());
        TreeDeltaCommand command = TreeDeltaCommand.between(before, copy, "edit");
        command.undo(copy);
        assertTrue(copy.needsTreeStart());
        command.redo(copy);
        assertFalse(copy.needsTreeStart());
    }

    @Test public void absentMarkerAndMultiplePeopleNeverQualify() {
        TreeState state = starter();
        Person real = new Person("real"); real.name = "Первый человек";
        TreeState single = new TreeState(); single.people.put(real.id, real);
        assertFalse(single.needsTreeStart());
        state.people.put("real", new Person("real"));
        assertFalse(state.needsTreeStart());
    }

    @Test public void legacyRecoveryRequiresClearActionAndPristineData() {
        TreeState state = starter();
        Person p = state.people.get("starter"); p.starterPlaceholder = false;
        state.restoreLegacyStarter(); assertFalse(state.needsTreeStart());
        HistoryEntry cleared = new HistoryEntry(); cleared.label = "Очищена последняя карточка";
        state.history.add(cleared); state.restoreLegacyStarter(); assertTrue(state.needsTreeStart());
        p.starterPlaceholder = false; p.place = "Томск";
        state.restoreLegacyStarter(); assertFalse(p.starterPlaceholder);
        p.place = ""; cleared.label = "Импортировано дерево";
        state.restoreLegacyStarter(); assertFalse(p.starterPlaceholder);
    }
}
