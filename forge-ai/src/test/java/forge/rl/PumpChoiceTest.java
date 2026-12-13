package forge.rl;

import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.keyword.Keyword;
import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class PumpChoiceTest {
    private void castPracticedOffense(DuelPosition duel, Card target) {
        var card = duel.add(duel.actor(), ZoneType.Hand, "Practiced Offense");
        var spell = AbilityUtils.getBasicSpellsFromPlayEffect(card, duel.actor()).get(0);
        spell.getTargets().add(duel.actor());
        spell.getSubAbility().getTargets().add(target);
        spell.setHostCard(duel.game().getAction().moveToStack(card, spell));
        duel.game().getStack().add(spell);
    }

    @Test
    public void playerChoosesTheKeywordForTheLegalCreature() {
        var prompts = new ArrayList<String>();
        var duel = create((state, actions) -> {
            prompts.add(stage(state));
            var decision = (Map<?, ?>) state.get("decision");
            var context = (Map<?, ?>) decision.get("context");
            assertEquals(context.get("target"), ref(state, "Bloodghast"));
            assertEquals(actions.stream().map(a -> a.get("value")).toList(), List.of("Double Strike", "Lifelink"));
            return 1;
        });
        var creature = duel.add(duel.actor(), ZoneType.Battlefield, "Bloodghast");
        castPracticedOffense(duel, creature);
        duel.game().getStack().resolveStack();
        assertEquals(prompts, List.of("keyword"));
        assertTrue(creature.hasKeyword(Keyword.LIFELINK));
        assertFalse(creature.hasKeyword(Keyword.DOUBLE_STRIKE));
    }

    @Test
    public void losingTheCreatureTargetStillPutsCountersWithoutChoosingAKeyword() {
        var duel = create((state, actions) -> {
            throw new AssertionError("Unexpected choice " + stage(state));
        });
        var survivor = duel.add(duel.actor(), ZoneType.Battlefield, "Grizzly Bears");
        var creature = duel.add(duel.actor(), ZoneType.Battlefield, "Bloodghast");
        castPracticedOffense(duel, creature);
        duel.game().getAction().moveToGraveyard(creature, null);
        duel.game().getStack().resolveStack();
        assertEquals(survivor.getCounters(CounterEnumType.P1P1), 1);
    }
}
