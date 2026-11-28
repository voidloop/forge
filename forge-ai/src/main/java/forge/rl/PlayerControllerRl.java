package forge.rl;

import forge.ai.AvailableActions;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The Gym chooses the priority action; Forge's AI supplies its targets and execution. */
public final class PlayerControllerRl extends PlayerControllerAi {
    private record Choice(Map<String, Object> row, SpellAbility ability) {}

    private final IPriorityChoices choices;
    private final GameStateReader reader;

    PlayerControllerRl(Game game, Player player, LobbyPlayerRl lobby, IPriorityChoices choices) {
        super(game, player, lobby);
        this.choices = choices;
        reader = new GameStateReader(game, player);
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        var observation = reader.snapshot();
        var menu = new ArrayList<Choice>();
        menu.add(new Choice(Map.of("kind", "pass"), null));

        var sources = new CardCollection(player.getCardsIn(ZoneType.Hand));
        sources.addAll(player.getCardsIn(ZoneType.Battlefield));
        // A timed-out UI scan marks unchecked cards playable. Allow the pilot scan to finish.
        var actionable = AvailableActions.collectActionable(player, Integer.MAX_VALUE);
        for (var source : sources) {
            var printed = source.getSpellAbilities();
            for (var ability : source.getAllPossibleAbilities(player, true)) {
                if (getAi().hasFailedToCast(ability)) {
                    continue;
                }
                // Each pilot card has at most one nonmana play in its current zone.
                if (!ability.isLandAbility() && !ability.isManaAbility() && !actionable.contains(source.getView())) {
                    continue;
                }
                String kind = ability.isLandAbility() ? "land" : ability.isSpell() ? "spell" : "ability";
                Map<String, Object> row = Map.of("kind", kind, "source", Objects.requireNonNull(reader.knownCardReference(source)),
                        "slot", printed.indexOf(ability), "description", ability.toString());
                menu.add(new Choice(row, ability));
            }
        }

        while (true) {
            int index = choices.pick(observation, menu.stream().map(Choice::row).toList());
            var chosen = menu.get(index).ability();
            if (chosen == null) return null;
            if (chosen.getAllTargetChoices().isEmpty()) return List.of(chosen);
            // Rabid Bite's AI chooses the parent and sub-ability targets together.
            // Start with fresh targets and invoke the native chooser once on the root.
            clearTargets(chosen);
            if (chooseTargetsFor(chosen) && player.getGame().getStack().hasLegalTargeting(chosen)) {
                return List.of(chosen);
            }
            clearTargets(chosen);
            menu.remove(index);
        }
    }

    private static void clearTargets(SpellAbility chosen) {
        for (var node = chosen; node != null; node = node.getSubAbility()) {
            node.clearTargets();
        }
    }
}
