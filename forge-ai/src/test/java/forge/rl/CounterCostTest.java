package forge.rl;

import forge.game.ability.AbilityKey;
import forge.game.card.CounterEnumType;
import forge.game.player.PlaySpellAbility;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class CounterCostTest {
    @Test
    public void doublingMillionsOfCountersStillTriggersOnceForTheEntireAmount() {
        var duel = create((state, actions) -> 0);
        var hydra = duel.add(duel.actor(), ZoneType.Battlefield, "Mossborn Hydra");
        duel.add(duel.actor(), ZoneType.Battlefield, "Earth Kingdom General");
        duel.game().getTriggerHandler().resetActiveTriggers();
        int amount = 48_775_168;
        hydra.setCounters(CounterEnumType.P1P1, amount);
        hydra.addCounterInternal(CounterEnumType.P1P1, amount, duel.actor(), true, null, AbilityKey.newMap());
        assertEquals(hydra.getCounters(CounterEnumType.P1P1), amount * 2);
        var stack = duel.game().getStack();
        assertTrue(stack.addAllTriggeredAbilitiesToStack());
        assertEquals(stack.size(), 1);
        assertEquals(stack.peek().getTriggeringObject(AbilityKey.Amount), Integer.valueOf(amount));
    }

    @Test
    public void activeAndDelayedTriggersSeeTheTwelfthCounterDuringABatch() {
        for (boolean delayed : List.of(false, true)) {
            var duel = create((state, actions) -> 0);
            var clock = duel.add(duel.actor(), ZoneType.Battlefield, "Midnight Clock");
            var handler = duel.game().getTriggerHandler();
            var stack = duel.game().getStack();
            var trigger = clock.getTriggers().stream()
                    .filter(t -> t.getMode() == TriggerType.CounterAdded).findFirst().orElseThrow();
            if (delayed) {
                handler.clearActiveTriggers(clock, null);
                handler.registerDelayedTrigger(trigger);
            } else {
                handler.resetActiveTriggers();
            }
            clock.setCounters(CounterEnumType.HOUR, 10);
            clock.addCounterInternal(CounterEnumType.HOUR, 3, duel.actor(), true, null, AbilityKey.newMap());
            assertEquals(clock.getCounters(CounterEnumType.HOUR), 13);
            assertTrue(stack.addAllTriggeredAbilitiesToStack());
            assertEquals(stack.size(), 1);
        }
    }

    @Test
    public void frozenCountersWaitForTriggersRegisteredBeforeUnfreezing() {
        var duel = create((state, actions) -> 0);
        var handler = duel.game().getTriggerHandler();
        var stack = duel.game().getStack();
        var mage = duel.add(duel.actor(), ZoneType.Battlefield, "Fathom Mage");
        handler.clearActiveTriggers(mage, null);
        stack.freezeStack(null);
        mage.addCounterInternal(CounterEnumType.P1P1, 2, duel.actor(), true, null, AbilityKey.newMap());
        handler.registerActiveTrigger(mage, false);
        stack.unfreezeStack();
        assertTrue(stack.addAllTriggeredAbilitiesToStack());
        assertEquals(stack.size(), 2);
    }

    @Test
    public void cancellingSoulImmolationRefundsOnlyTheAnnouncedBlightAndSpentMana() {
        for (int x : List.of(2, 0)) {
            var payments = new ArrayDeque<>(List.of("activate_mana", "spend_mana", "cancel"));
            var duel = create((state, actions) -> switch (stage(state)) {
                case "priority" -> index(actions, "spell");
                case "announce" -> actions.indexOf(Map.of("kind", "number", "value", x));
                case "order_costs" -> actions.size() == 1 ? 0
                        : actions.stream().map(a -> a.get("type")).toList().indexOf("CostBlight");
                case "cost" -> index(actions, "card");
                case "pay_mana" -> {
                    var decision = (Map<?, ?>) state.get("decision");
                    assertEquals(decision.get("remaining"), Map.of("GENERIC", 3, "RED", payments.size() == 1 ? 1 : 2));
                    var creature = ((List<?>) state.get("cards")).stream().map(c -> (Map<?, ?>) c)
                            .filter(c -> "Vigilant Baloth".equals(c.get("name"))).findFirst().orElseThrow();
                    assertEquals(creature.get("counters"), Map.of("M1M1", 1 + x));
                    yield index(actions, payments.remove());
                }
                default -> throw new AssertionError(state.get("decision").toString());
            });
            var player = duel.actor();
            var baloth = duel.add(player, ZoneType.Battlefield, "Vigilant Baloth");
            baloth.setCounters(CounterEnumType.M1M1, 1);
            var mountain = duel.add(player, ZoneType.Battlefield, "Mountain");
            var spell = duel.add(player, ZoneType.Hand, "Soul Immolation");
            var ability = duel.choose().get(0);

            // Exercise the native refund before the Gym controller's snapshot can restore the position.
            assertFalse(PlaySpellAbility.playSpellAbility(player.getController(), player, ability));
            assertTrue(payments.isEmpty());
            assertEquals(baloth.getCounters(CounterEnumType.M1M1), 1);
            assertFalse(mountain.isTapped());
            assertTrue(player.getManaPool().isEmpty());
            assertNull(ability.getXManaCostPaid());
            assertTrue(player.getCardsIn(ZoneType.Hand).contains(spell));
            assertTrue(duel.game().getStack().isEmpty());
        }
    }
}
