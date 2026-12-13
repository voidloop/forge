package forge.rl;

import forge.game.card.CounterEnumType;
import forge.game.cost.CostExile;
import forge.game.cost.CostRemoveAnyCounter;
import forge.game.spellability.SpellAbility;
import forge.game.undo.UndoManager;
import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class PlayerCostDecisionTest {
    @Test
    public void forageOffersBothPaymentsAndOnlyConsumesTheChosenResources() {
        for (boolean sacrifice : List.of(true, false)) {
            var duel = create((state, actions) -> switch (stage(state)) {
                case "priority" -> index(actions, "spell");
                case "ability" -> actions.indexOf(actions.stream()
                        .filter(a -> String.valueOf(a.get("description")).contains("Forage")).findFirst().orElseThrow());
                case "target" -> actions.stream().map(a -> a.get("target")).toList().indexOf(ref(state, "Grizzly Bears"));
                case "order_costs", "pay_mana" -> 0;
                case "cost_method" -> {
                    var values = actions.stream().map(a -> a.get("value")).toList();
                    assertTrue(values.contains("Sacrifice a Food"));
                    assertTrue(values.contains("Exile three cards from your graveyard"));
                    yield values.indexOf(sacrifice ? "Sacrifice a Food" : "Exile three cards from your graveyard");
                }
                case "cost" -> index(actions, "card");
                default -> throw new AssertionError(state.get("decision").toString());
            });
            var player = duel.actor();
            var food = duel.add(player, ZoneType.Battlefield, "Gingerbrute");
            duel.add(player, ZoneType.Hand, "Feed the Cycle");
            duel.add(duel.opponent(), ZoneType.Battlefield, "Grizzly Bears");
            for (int i = 0; i < 3; i++) duel.add(player, ZoneType.Graveyard, "Forest");
            for (int i = 0; i < 2; i++) duel.add(player, ZoneType.Battlefield, "Swamp");
            assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
            assertEquals(food.isInPlay(), !sacrifice);
            assertEquals(player.getCardsIn(ZoneType.Exile).size(), sacrifice ? 0 : 3);
            assertEquals(player.getCardsIn(ZoneType.Graveyard).size(), sacrifice ? 4 : 0);
        }
    }

    @Test
    public void cancellingRefundsAReversibleTapEvenWhenItProducedNoMana() {
        var plan = new ArrayDeque<>(List.of("spell", "reflected", "cancel"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if (!"reflected".equals(next)) return index(actions, next);
            assertEquals(stage(state), "pay_mana");
            return actions.indexOf(actions.stream()
                    .filter(a -> "activate_mana".equals(a.get("kind")) && a.get("description").toString().contains("exiled"))
                    .findFirst().orElseThrow());
        });
        var player = duel.actor();
        var land = duel.add(player, ZoneType.Battlefield, "Pit of Offerings");
        duel.add(player, ZoneType.Hand, "Grizzly Bears");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertFalse(land.isTapped());
        assertEquals(player.getManaPool().totalMana(), 0);
    }

    @Test
    public void cancellingAManaFilterRefundsItsInputBeforeUndoingEarlierSources() {
        var plan = new ArrayDeque<>(List.of("spell", "Swamp", "Conduit Pylons",
                "CostPartMana", "CostTap", "spend_mana", "color", "cancel"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if ("order_costs".equals(stage(state))) return actions.stream().map(a -> a.get("type")).toList().indexOf(next);
            if ("Swamp".equals(next) || "Conduit Pylons".equals(next)) {
                var source = ref(state, next);
                var activation = actions.stream().filter(a -> source.equals(a.get("source"))
                        && "activate_mana".equals(a.get("kind"))
                        && ("Swamp".equals(next) || Integer.valueOf(1).equals(a.get("mana_generic"))))
                        .findFirst().orElseThrow();
                return actions.indexOf(activation);
            }
            return index(actions, next);
        });
        var player = duel.actor();
        var swamp = duel.add(player, ZoneType.Battlefield, "Swamp");
        var pylons = duel.add(player, ZoneType.Battlefield, "Conduit Pylons");
        duel.add(player, ZoneType.Hand, "Mind Stone");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertFalse(pylons.isTapped());
        assertFalse(swamp.isTapped());
        assertTrue(player.getManaPool().isEmpty());
    }

    @Test
    public void cancellationCannotRevealTheTopOfTheLibraryByPayingMillFirst() {
        var duel = create((state, actions) -> {
            assertFalse(state.get("cards").toString().contains("Grizzly Bears"));
            return switch (stage(state)) {
                case "priority" -> index(actions, "ability");
                case "order_costs" -> {
                    assertEquals(actions.stream().map(a -> a.get("type")).toList(), List.of("CostPartMana"));
                    yield 0;
                }
                case "pay_mana" -> index(actions, "cancel");
                default -> throw new AssertionError(state.get("decision").toString());
            };
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Graveyard, "Rot Farm Skeleton");
        for (int i = 0; i < 4; i++) duel.add(player, ZoneType.Library, "Grizzly Bears");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertEquals(player.getCardsIn(ZoneType.Library).size(), 4);
    }

    @Test
    public void cancellingWaterbendRestoresTheTappedCreature() {
        var duel = create((state, actions) -> switch (stage(state)) {
            case "priority" -> index(actions, "ability");
            case "convoke" -> index(actions, actions.size() > 1 ? "tap" : "done");
            case "pay_mana" -> index(actions, "cancel");
            default -> throw new AssertionError(state.get("decision").toString());
        });
        var player = duel.actor();
        var bender = duel.add(player, ZoneType.Battlefield, "Flexible Waterbender");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertFalse(bender.isTapped());
    }

    @Test
    public void decliningWaterbendDuringResolutionPreservesTheDrawButRefundsTheTap() {
        for (boolean tap : List.of(true, false)) {
            var plan = new ArrayDeque<>(List.of("done", "cancel", "card"));
            if (tap) plan.addFirst("tap");
            var duel = create((state, actions) -> {
                if ("priority".equals(stage(state))) return index(actions, "spell");
                if ("pay_mana".equals(stage(state)) && !"cancel".equals(plan.peek())) return 0;
                return index(actions, plan.remove());
            });
            var player = duel.actor();
            var bear = duel.add(player, ZoneType.Battlefield, "Grizzly Bears");
            for (int i = 0; i < 4; i++) duel.add(player, ZoneType.Battlefield, "Island");
            duel.add(player, ZoneType.Hand, "Waterbending Lesson");
            for (int i = 0; i < 3; i++) duel.add(player, ZoneType.Library, "Forest");
            assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
            if (!tap) duel.game().getUndoManager().setMode(UndoManager.Mode.OFF);
            duel.game().getStack().resolveStack();
            assertTrue(plan.isEmpty());
            assertFalse(bear.isTapped());
            assertEquals(player.getCardsIn(ZoneType.Hand).size(), 2);
            assertTrue(player.getCardsIn(ZoneType.Library).isEmpty());
            assertEquals(player.getCardsIn(ZoneType.Graveyard).size(), 2);
        }
    }

    @Test
    public void nestedPaymentsCannotReenterAManaAbilityInProgress() {
        var plan = new ArrayDeque<>(List.of("first", "second", "cancel", "cancel"));
        var duel = create((state, actions) -> {
            if ("order_costs".equals(stage(state))) return 0;
            var conversions = actions.stream().filter(a -> Integer.valueOf(1).equals(a.get("mana_generic"))).toList();
            var next = plan.remove();
            if ("cancel".equals(next)) {
                if (!plan.isEmpty()) assertTrue(conversions.isEmpty(), actions.toString());
                return index(actions, "cancel");
            }
            assertEquals(conversions.size(), next.equals("first") ? 2 : 1);
            return actions.indexOf(conversions.get(0));
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Battlefield, "Hidden Grotto");
        duel.add(player, ZoneType.Battlefield, "Hidden Grotto");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
    }

    @Test
    public void exilingFromTheTopDoesNotOfferAPreview() {
        var answers = new ArrayDeque<>(List.of("no", "yes"));
        var duel = create((state, actions) -> {
            if ("counter".equals(stage(state))) {
                assertNotNull(ref(state, "Grizzly Bears"));
                return 0;
            }
            assertEquals(stage(state), "confirm_cost");
            assertFalse(state.get("cards").toString().contains("Grizzly Bears"));
            assertFalse(state.get("decision").toString().contains("Grizzly Bears"));
            assertEquals(actions.stream().map(a -> a.get("kind")).toList(), List.of("yes", "no"));
            return index(actions, answers.remove());
        });
        var player = duel.actor();
        var devourer = duel.add(player, ZoneType.Battlefield, "Phyrexian Devourer");
        duel.add(player, ZoneType.Library, "Grizzly Bears");
        var ability = devourer.getSpellAbilities().stream()
                .filter(sa -> sa.getPayCosts().hasSpecificCostType(CostExile.class)).findFirst().orElseThrow();
        assertFalse(player.getController().playChosenSpellAbility(ability));
        assertTrue(player.getCardsIn(ZoneType.Exile).isEmpty());
        assertTrue(player.getController().playChosenSpellAbility(ability));
        assertEquals(player.getCardsIn(ZoneType.Exile).getFirst().getName(), "Grizzly Bears");
        duel.game().getStack().resolveStack();
        assertEquals(devourer.getCounters(CounterEnumType.P1P1), 2);
    }

    @Test
    public void crewCanBeCancelledAndRetriedWithTheChosenCreatures() {
        var plan = new ArrayDeque<>(List.of("Llanowar Elves", "cancel", "Llanowar Elves", "Grizzly Bears", "done"));
        var duel = create((state, actions) -> {
            assertEquals(stage(state), "cost");
            var decision = (Map<?, ?>) state.get("decision");
            var context = (Map<?, ?>) decision.get("context");
            assertEquals(context.get("metric"), "power");
            assertEquals(context.get("required"), 3);
            assertEquals(actions.stream().anyMatch(a -> "done".equals(a.get("kind"))), (int) context.get("current") >= 3);
            String next = plan.remove();
            if (next.equals("cancel") || next.equals("done")) return index(actions, next);
            String reference = ref(state, next);
            for (int i = 0; i < actions.size(); i++) {
                if (reference.equals(actions.get(i).get("reference"))) return i;
            }
            throw new AssertionError("Missing crew member " + next);
        });
        var player = duel.actor();
        var caravan = duel.add(player, ZoneType.Battlefield, "Cultivator's Caravan");
        var elves = duel.add(player, ZoneType.Battlefield, "Llanowar Elves");
        var bears = duel.add(player, ZoneType.Battlefield, "Grizzly Bears");
        var baloth = duel.add(player, ZoneType.Battlefield, "Vigilant Baloth");
        var crew = caravan.getSpellAbilities().stream().filter(SpellAbility::isCrew).findFirst().orElseThrow();
        var controller = player.getController();
        assertFalse(controller.playChosenSpellAbility(crew));
        assertFalse(elves.isTapped());
        assertTrue(controller.playChosenSpellAbility(crew));
        assertTrue(plan.isEmpty());
        assertTrue(elves.isTapped());
        assertTrue(bears.isTapped());
        assertFalse(baloth.isTapped());
        duel.game().getStack().resolveStack();
        assertTrue(caravan.isCreature());
    }

    @Test
    public void removeCountersOfDifferentTypesFromTwoPermanents() {
        var plan = new ArrayDeque<>(List.of("Lieutenant Commander Data", "Grizzly Bears"));
        var duel = create((state, actions) -> {
            if ("pay_mana".equals(stage(state)) || "order_costs".equals(stage(state))) return 0;
            if ("cost_counter_amount".equals(stage(state))) {
                return actions.indexOf(Map.of("kind", "number", "value", plan.isEmpty() ? 2 : 1));
            }
            assertEquals(stage(state), "cost_counter");
            String reference = ref(state, plan.remove());
            for (int i = 0; i < actions.size(); i++) {
                if (reference.equals(actions.get(i).get("reference"))) return i;
            }
            throw new AssertionError("Missing counter source " + reference);
        });
        var player = duel.actor();
        var data = duel.add(player, ZoneType.Battlefield, "Lieutenant Commander Data");
        var bears = duel.add(player, ZoneType.Battlefield, "Grizzly Bears");
        duel.add(player, ZoneType.Battlefield, "Forest");
        duel.add(player, ZoneType.Library, "Island");
        data.setCounters(CounterEnumType.P1P1, 2);
        bears.setCounters(CounterEnumType.STUN, 2);
        var ability = data.getSpellAbilities().stream()
                .filter(sa -> sa.getPayCosts().hasSpecificCostType(CostRemoveAnyCounter.class)).findFirst().orElseThrow();
        assertTrue(player.getController().playChosenSpellAbility(ability));
        assertTrue(plan.isEmpty());
        assertEquals(data.getCounters(CounterEnumType.P1P1), 1);
        assertEquals(bears.getCounters(CounterEnumType.STUN), 0);
        duel.game().getStack().resolveStack();
        assertEquals(player.getCardsIn(ZoneType.Hand).getFirst().getName(), "Island");
    }
}
