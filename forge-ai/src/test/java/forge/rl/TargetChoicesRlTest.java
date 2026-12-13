package forge.rl;

import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class TargetChoicesRlTest {
    private SpellAbility spell(DuelPosition position, String name) {
        var card = position.add(position.actor(), ZoneType.Hand, name);
        return AbilityUtils.getBasicSpellsFromPlayEffect(card, position.actor()).get(0);
    }

    private void stack(DuelPosition position, SpellAbility spell) {
        spell.setHostCard(position.game().getAction().moveToStack(spell.getHostCard(), spell));
        position.game().getStack().add(spell);
    }

    private int target(List<Map<String, Object>> actions, Object reference) {
        for (int i = 0; i < actions.size(); i++) {
            var action = actions.get(i);
            if ("target".equals(action.get("kind")) && reference.equals(action.get("target"))) return i;
        }
        throw new AssertionError("Missing target " + reference + " in " + actions);
    }

    @Test
    public void priorityDefersVariableTargetsUntilThePlayerHasAnnouncedX() {
        var plan = new ArrayDeque<>(List.of("priority", "announce", "target", "pay_mana"));
        var position = create((state, actions) -> {
            assertEquals(stage(state), plan.remove());
            return switch (stage(state)) {
                case "priority" -> {
                    var spells = actions.stream().filter(a -> "spell".equals(a.get("kind"))).toList();
                    assertEquals(spells.stream().map(a -> a.get("source")).toList(), List.of(ref(state, "Entrancing Melody")));
                    yield index(actions, "spell");
                }
                case "announce" -> actions.indexOf(Map.of("kind", "number", "value", 2));
                case "target" -> target(actions, ref(state, "Grizzly Bears"));
                case "pay_mana" -> index(actions, "cancel");
                default -> throw new AssertionError(state.get("decision").toString());
            };
        });
        for (String name : List.of("Spell Snare", "Plummet", "Entrancing Melody")) {
            position.add(position.actor(), ZoneType.Hand, name);
        }
        position.add(position.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        assertFalse(position.actor().getController().playChosenSpellAbility(position.choose().get(0)));
        assertTrue(plan.isEmpty());
    }

    @Test
    public void mandatoryTargetsMustFormALegalGroup() {
        var position = create((state, actions) -> {
            assertEquals(stage(state), "target");
            assertFalse(actions.stream().anyMatch(a -> ref(state, "Divination").equals(a.get("target"))));
            return index(actions, "target");
        });
        var helix = position.add(position.actor(), ZoneType.Battlefield, "Spellweaver Helix");
        position.add(position.actor(), ZoneType.Graveyard, "Blaze");
        position.add(position.opponent(), ZoneType.Graveyard, "Divination");
        var trigger = helix.getTriggers().get(0);
        var ability = new WrappedAbility(trigger, trigger.getOverridingAbility(), position.actor());
        ability.setActivatingPlayer(position.actor());
        assertFalse(ability.setupTargets());
        position.add(position.actor(), ZoneType.Graveyard, "Ponder");
        assertTrue(ability.setupTargets());
        assertEquals(ability.getTargets().size(), 2);
    }

    @Test
    public void dividedDamageResolvesAsSelected() {
        var script = new ArrayDeque<>(List.of("p1", "p0", "done"));
        var position = create((state, actions) -> {
            if (stage(state).equals("divide")) {
                assertEquals(actions.stream().map(a -> a.get("value")).toList(), List.of(1, 2));
                return 1;
            }
            assertEquals(stage(state), "target");
            String next = script.remove();
            if ("done".equals(next)) return index(actions, "done");
            if ("p0".equals(next)) {
                assertFalse(actions.stream().anyMatch(a -> "target".equals(a.get("kind")) && "p1".equals(a.get("target"))));
            }
            return target(actions, next);
        });
        var spell = spell(position, "Arc Lightning");
        assertTrue(spell.setupTargets());
        stack(position, spell);
        position.game().getStack().resolveStack();
        assertEquals(position.opponent().getLife(), 18);
        assertEquals(position.actor().getLife(), 19);
    }

    @Test
    public void cancellingRedirectionRetainsTheOriginalDivision() {
        var script = new ArrayDeque<>(List.of("target", "number", "cancel"));
        var position = create((state, actions) -> index(actions, script.remove()));
        position.add(position.opponent(), ZoneType.Battlefield, "Centaur Courser");
        position.add(position.actor(), ZoneType.Battlefield, "Grizzly Bears");
        var spell = spell(position, "Arc Lightning");
        spell.clearTargets();
        var old = spell.getTargets();
        old.add(position.actor());
        old.add(position.opponent());
        old.addDividedAllocation(position.actor(), 1);
        old.addDividedAllocation(position.opponent(), 2);
        assertNull(position.actor().getController().chooseNewTargetsFor(spell, Card.class::isInstance, true));
        assertTrue(script.isEmpty());
        assertSame(spell.getTargets(), old);
        assertEquals(spell.getDividedValue(position.opponent()), Integer.valueOf(2));
    }

    @Test
    public void counterspellCanTargetAnOlderStackEntry() {
        var position = create((state, actions) -> {
            assertEquals(stage(state), "target");
            String source = ref(state, "Centaur Courser");
            var older = (Map<?, ?>) ((List<?>) state.get("stack")).get(1);
            assertEquals(older.get("source"), source);
            return target(actions, older.get("id"));
        });
        var first = spell(position, "Centaur Courser");
        stack(position, first);
        stack(position, spell(position, "Grizzly Bears"));
        var counter = spell(position, "Counterspell");
        assertTrue(counter.setupTargets());
        assertSame(counter.getTargets().getFirstTargetedSpell(), first);
    }
}
