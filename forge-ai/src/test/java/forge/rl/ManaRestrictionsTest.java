package forge.rl;

import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class ManaRestrictionsTest {
    @Test
    public void payingForAGrantedAbilityLeavesTheOriginalManaSourceAvailable() {
        var plan = new ArrayDeque<>(List.of("spell", "Marvin", "Forest", "floating", "cancel"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if ("spell".equals(next)) return index(actions, next);
            var marvin = ref(state, "Marvin, Murderous Mimic");
            var sources = actions.stream().map(a -> a.get("source")).toList();
            if ("Marvin".equals(next)) return sources.indexOf(marvin);
            if (!"cancel".equals(next)) {
                assertFalse(sources.contains(marvin));
                assertTrue(sources.contains(ref(state, "Three Tree Mascot")));
                if ("Forest".equals(next)) return sources.indexOf(ref(state, "Forest"));
            }
            return index(actions, "cancel");
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Battlefield, "Marvin, Murderous Mimic");
        duel.add(player, ZoneType.Battlefield, "Three Tree Mascot");
        duel.add(player, ZoneType.Battlefield, "Forest");
        duel.add(player, ZoneType.Hand, "Mind Stone");
        duel.game().getAction().checkStaticAbilities();
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
    }

    @Test
    public void clarionBlocksArtifactManaAtPriorityAndDuringPayment() {
        var plan = new ArrayDeque<>(List.of("spell", "cancel", "spell", "activate_mana", "spend_mana"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            assertEquals(stage(state), next.equals("spell") ? "priority" : "pay_mana");
            if (next.equals("spend_mana")) return index(actions, next);

            var sources = actions.stream().filter(a -> Boolean.TRUE.equals(a.get("mana_ability")))
                    .map(a -> (String) a.get("source")).sorted().toList();
            var mountain = ref(state, "Mountain");
            var plains = ref(state, "Plains");
            var tablet = ref(state, "Tablet of Discovery");
            var furnace = ref(state, "Great Furnace");
            boolean blocked = ((List<?>) state.get("cards")).stream()
                    .anyMatch(card -> "Clarion Conqueror".equals(((Map<?, ?>) card).get("name")));
            var expected = blocked ? List.of(mountain, plains) : List.of(mountain, plains, tablet, tablet, furnace);
            assertEquals(sources, expected.stream().sorted().toList());
            if (next.equals("activate_mana")) {
                return actions.stream().map(a -> a.get("source")).toList().indexOf(mountain);
            }
            return index(actions, next);
        });
        var player = duel.actor();
        var tablet = duel.add(player, ZoneType.Battlefield, "Tablet of Discovery");
        var mountain = duel.add(player, ZoneType.Battlefield, "Mountain");
        duel.add(player, ZoneType.Hand, "Boltwave");
        // Piracy grants alternative activations for the opponent's lands, including artifact lands.
        player.addChangedKeywords(List.of("Piracy"), List.of(), duel.game().getNextTimestamp(), 0);
        duel.add(duel.opponent(), ZoneType.Battlefield, "Plains");
        duel.add(duel.opponent(), ZoneType.Battlefield, "Great Furnace");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));

        duel.add(duel.opponent(), ZoneType.Battlefield, "Clarion Conqueror");
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertTrue(mountain.isTapped());
        assertFalse(tablet.isTapped());
    }
}
