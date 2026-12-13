package forge.rl;

import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class ControlledKnowledgeTest {
    private static Map<String, Integer> positions(Map<String, Object> state, String owner) {
        var result = new HashMap<String, Integer>();
        for (Object item : (List<?>) state.get("knowledge")) {
            var row = (Map<?, ?>) item;
            if (owner.equals(row.get("owner")) && (int) row.get("position") >= 0) {
                assertEquals(row.get("zone"), "library");
                result.put((String) row.get("name"), (int) row.get("position"));
            }
        }
        return result;
    }

    private static List<String> remembered(Map<String, Object> state, String name) {
        return ((List<?>) state.get("knowledge")).stream().map(row -> (Map<?, ?>) row)
                .filter(row -> "p1".equals(row.get("owner")) && name.equals(row.get("name")))
                .map(row -> (String) row.get("zone")).toList();
    }

    @Test
    public void scryDuringControlTracksEachLibraryThroughDrawAndShuffle() {
        var answers = new ArrayDeque<>(List.of("top", "top", "top", "bottom"));
        var states = new ArrayList<Map<String, Object>>();
        var duel = create((state, actions) -> {
            if ("scry".equals(stage(state))) return index(actions, answers.remove());
            assertEquals(stage(state), "priority");
            states.add(state);
            return index(actions, "pass");
        });
        var observer = duel.actor();
        var opponent = duel.opponent();
        duel.add(observer, ZoneType.Library, "Forest");
        for (var name : List.of("Island", "Mountain", "Swamp", "Plains")) {
            duel.add(opponent, ZoneType.Library, name);
        }
        var game = duel.game();
        game.getAction().scry(List.of(observer), 1, null);
        long timestamp = game.getNextTimestamp();
        opponent.addController(timestamp, observer);
        game.getAction().scry(List.of(opponent), 3, null);
        opponent.removeController(timestamp);
        assertTrue(answers.isEmpty());

        assertNull(duel.choose());
        assertEquals(positions(states.get(0), "p1"), Map.of("Island", 0, "Mountain", 1, "Swamp", 3));
        opponent.drawCard();
        assertNull(duel.choose());
        assertEquals(positions(states.get(1), "p1"), Map.of("Mountain", 0, "Swamp", 2));
        assertEquals(remembered(states.get(1), "Island"), List.of("hand"));
        // A draw followed by a discard can happen between two Gym decisions.
        game.getAction().moveToGraveyard(opponent.drawCard().getFirst(), null);
        opponent.shuffle(null);
        assertNull(duel.choose());
        assertTrue(positions(states.get(2), "p1").isEmpty());
        assertEquals(remembered(states.get(2), "Island"), List.of("hand"));
        assertTrue(remembered(states.get(2), "Mountain").isEmpty());
        for (var state : states) {
            assertEquals(positions(state, "p0"), Map.of("Forest", 0));
            assertTrue(((List<?>) state.get("cards")).stream().map(row -> (Map<?, ?>) row)
                    .allMatch(row -> "graveyard".equals(row.get("zone"))));
        }
    }

    @Test
    public void aPrivateSearchCannotConfirmWhichLibraryCardWasTaken() {
        var duel = create((state, actions) -> {
            if ("scry".equals(stage(state))) return index(actions, "top");
            assertTrue(positions(state, "p1").isEmpty());
            assertEquals(remembered(state, "Island"), List.of("unknown"));
            assertTrue(remembered(state, "Mountain").isEmpty());
            return index(actions, "pass");
        });
        var opponent = duel.opponent();
        duel.add(opponent, ZoneType.Library, "Island");
        var hidden = duel.add(opponent, ZoneType.Library, "Mountain");
        long timestamp = duel.game().getNextTimestamp();
        opponent.addController(timestamp, duel.actor());
        duel.game().getAction().scry(List.of(opponent), 1, null);
        opponent.removeController(timestamp);
        duel.game().getAction().moveToHand(hidden, null);
        assertNull(duel.choose());
    }
}
