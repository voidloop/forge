package forge.rl;

import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.phase.PhaseType;
import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class CombatChoicesTest {
    private static int assign(List<Map<String, Object>> actions, String target, int amount) {
        for (int i = 0; i < actions.size(); i++) {
            var action = actions.get(i);
            if (target.equals(action.get("target")) && Integer.valueOf(amount).equals(action.get("amount"))) return i;
        }
        throw new AssertionError("Missing damage assignment to " + target + " in " + actions);
    }

    private static void blockAndDeal(Combat combat, Card attacker, Card blocker) {
        combat.addBlocker(attacker, blocker);
        combat.setBlocked(attacker, true);
        combat.orderBlockersForDamageAssignment();
        combat.orderAttackersForDamageAssignment();
        attacker.getGame().getPhaseHandler().devModeSet(PhaseType.COMBAT_DAMAGE, attacker.getController(), false, 6);
        assertTrue(combat.assignCombatDamage(false));
        combat.dealAssignedDamage();
    }

    @Test
    public void trampleOverAPlaneswalkerRequiresLethalOnBlockerThenWalker() {
        var attacks = new ArrayDeque<>(List.of("attack", "undo", "attack", "done"));
        var damage = new ArrayDeque<>(List.of("Grizzly Bears", "Jace Beleren", "p1"));
        var p = create((state, actions) -> {
            String walker = ref(state, "Jace Beleren");
            if ("attackers".equals(stage(state))) {
                var kind = attacks.remove();
                if (!kind.equals("attack")) return index(actions, kind);
                for (int i = 0; i < actions.size(); i++) {
                    if (walker.equals(actions.get(i).get("defender"))) return i;
                }
                throw new AssertionError("Missing planeswalker defender");
            }
            assertEquals(stage(state), "combat_damage");
            if (damage.isEmpty()) return index(actions, "done");
            String name = damage.remove();
            String target = name.equals("p1") ? name : ref(state, name);
            int amount = target.equals(walker) ? 3 : 2;
            if (name.equals("Grizzly Bears")) assertFalse(actions.stream().anyMatch(a -> walker.equals(a.get("target"))));
            if (!name.equals("p1")) assertFalse(actions.stream().anyMatch(a -> "p1".equals(a.get("target"))));
            return assign(actions, target, amount);
        });
        var dinosaur = p.add(p.actor(), ZoneType.Battlefield, "Thrasta, Tempest's Roar");
        var jace = p.add(p.opponent(), ZoneType.Battlefield, "Jace Beleren");
        jace.setCounters(CounterEnumType.LOYALTY, 3);
        var bears = p.add(p.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        var phases = p.game().getPhaseHandler();
        phases.devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, p.actor(), false, 6);
        var combat = new Combat(p.actor());
        phases.setCombat(combat);
        p.actor().getController().declareAttackers(p.actor(), combat);
        assertTrue(combat.isAttacking(dinosaur, jace));
        blockAndDeal(combat, dinosaur, bears);
        assertEquals(bears.getDamage(), 2);
        assertEquals(jace.getCurrentLoyalty(), 0);
        assertEquals(p.opponent().getLife(), 18);
    }

    @Test
    public void aSingleBlockAgainstMenaceCanBeEditedButNotConfirmed() {
        var plan = new ArrayDeque<>(List.of("block", "undo", "block", "block", "block", "done"));
        var p = create((state, actions) -> {
            assertEquals(stage(state), "blockers");
            var attacker = (Map<?, ?>) ((List<?>) state.get("combat")).get(0);
            if (((List<?>) attacker.get("blockers")).size() == 1) {
                assertFalse(actions.stream().anyMatch(a -> "done".equals(a.get("kind"))));
            }
            return index(actions, plan.remove());
        });
        var brute = p.add(p.opponent(), ZoneType.Battlefield, "Boggart Brute");
        var bears = p.add(p.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        var brigade = p.add(p.actor(), ZoneType.Battlefield, "Foriysian Brigade");
        p.add(p.actor(), ZoneType.Battlefield, "Llanowar Elves");
        p.game().getAction().checkStaticAbilities();
        var phases = p.game().getPhaseHandler();
        phases.devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, p.opponent(), false, 6);
        var combat = new Combat(p.opponent());
        phases.setCombat(combat);
        combat.addAttacker(brute, p.actor());
        combat.addAttacker(bears, p.actor());
        p.actor().getController().declareBlockers(p.actor(), combat);
        assertEquals(combat.getBlockers(brute).size(), 2);
        assertTrue(combat.isBlocking(brigade, bears));
        assertNull(CombatUtil.validateBlocks(combat, p.actor()));
    }

    @Test
    public void opponentCannotRepeatATapAbilityWhileBlockingDeathtouch() {
        var p = create((state, actions) -> index(actions, "pass"));
        var attacker = p.add(p.actor(), ZoneType.Battlefield, "Cecil, Dark Knight");
        var blocker = p.add(p.opponent(), ZoneType.Battlefield, "Iron Spider, Stark Upgrade");
        attacker.setSickness(false);
        blocker.setSickness(false);
        var phases = p.game().getPhaseHandler();
        phases.devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, p.actor(), false, 6);
        var combat = new Combat(p.actor());
        phases.setCombat(combat);
        combat.addAttacker(attacker, p.opponent());
        combat.addBlocker(attacker, blocker);
        combat.setBlocked(attacker, true);
        phases.setPriority(p.opponent());
        var opponent = p.opponent().getController();
        var choices = opponent.chooseSpellAbilityToPlay();
        assertNotNull(choices);
        var play = choices.get(0);
        assertSame(play.getHostCard(), blocker);
        opponent.playChosenSpellAbility(play);
        p.game().getStack().resolveStack();
        assertTrue(blocker.isTapped());
        assertEquals(blocker.getCounters(CounterEnumType.P1P1), 1);
        phases.setPriority(p.opponent());
        assertNull(opponent.chooseSpellAbilityToPlay());
    }

    @Test
    public void deferringDivisionDoesNotAddRecipientsToTheBlockers() {
        var plan = new ArrayDeque<>(List.of("yes", "skip", "no"));
        var p = create((state, actions) -> index(actions, plan.remove()));
        var orgg = p.add(p.actor(), ZoneType.Battlefield, "Butcher Orgg");
        var second = p.add(p.actor(), ZoneType.Battlefield, "Llanowar Elves");
        var bears = p.add(p.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        var bystander = p.add(p.opponent(), ZoneType.Battlefield, "Runeclaw Bear");
        var combat = new Combat(p.actor());
        p.game().getPhaseHandler().setCombat(combat);
        combat.addAttacker(orgg, p.opponent());
        combat.addAttacker(second, p.opponent());
        blockAndDeal(combat, orgg, bears);
        assertTrue(plan.isEmpty());
        assertEquals(bears.getDamage(), 6);
        assertEquals(bystander.getDamage(), 0);
        assertEquals(p.opponent().getLife(), 19);
    }

    @Test
    public void optionalDivisionRequiresConsentEvenWhenCombatantsAreUnordered() {
        for (boolean divide : List.of(false, true)) {
            var p = create((state, actions) -> {
                if ("confirm_static".equals(stage(state))) return index(actions, divide ? "yes" : "no");
                assertTrue(divide);
                assertEquals(stage(state), "combat_damage");
                if (actions.stream().anyMatch(a -> "done".equals(a.get("kind")))) return index(actions, "done");
                return assign(actions, "p1", 6);
            });
            var orgg = p.add(p.actor(), ZoneType.Battlefield, "Butcher Orgg");
            var bears = p.add(p.opponent(), ZoneType.Battlefield, "Grizzly Bears");
            var combat = new Combat(p.actor());
            p.game().getPhaseHandler().setCombat(combat);
            combat.addAttacker(orgg, p.opponent());
            blockAndDeal(combat, orgg, bears);
            assertEquals(bears.getDamage(), divide ? 0 : 6);
            assertEquals(p.opponent().getLife(), divide ? 14 : 20);
        }
    }
}
