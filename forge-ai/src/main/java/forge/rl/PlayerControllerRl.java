package forge.rl;

import com.google.common.collect.ArrayListMultimap;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardView;
import forge.game.cost.CostPartMana;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import org.apache.commons.lang3.tuple.ImmutablePair;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** The Gym chooses the priority action; Forge's AI supplies its targets and execution. */
public final class PlayerControllerRl extends PlayerControllerAi {
    private record Choice(Map<String, Object> row, SpellAbility ability, List<String> reducedPips) {}

    private final IPriorityChoices choices;
    private final IPriorityObserver observer;
    private final GameStateReader reader;

    PlayerControllerRl(Game game, Player player, LobbyPlayerRl lobby, IPriorityChoices choices, IPriorityObserver observer) {
        super(game, player, lobby);
        this.choices = choices;
        this.observer = observer;
        reader = new GameStateReader(game, player);
    }

    @Override
    public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String prefix, boolean suffix) {
        super.reveal(cards, zone, owner, prefix, suffix);
        reader.knowledge().revealed(CardView.getCollection(cards), zone, owner.getView());
    }

    @Override
    public void reveal(List<CardView> cards, ZoneType zone, PlayerView owner, String prefix, boolean suffix) {
        super.reveal(cards, zone, owner, prefix, suffix);
        reader.knowledge().revealed(cards, zone, owner);
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection cards) {
        var result = super.arrangeForScry(cards);
        reader.knowledge().scry(CardView.getCollection(result.getLeft()), CardView.getCollection(result.getRight()));
        return result;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        var observation = reader.snapshot();
        if (observer != null) {
            var selected = super.chooseSpellAbilityToPlay();
            observer.observe(observation, selected == null ? List.of() : selected.stream().map(this::describePlay).toList());
            return selected;
        }

        var menu = new ArrayList<Choice>();
        menu.add(new Choice(Map.of("kind", "pass"), null, List.of()));

        var sources = new LinkedHashSet<>(player.getCardsIn(ZoneType.Hand, ZoneType.Battlefield));
        sources.addAll(player.getCardsActivatableInExternalZones(true));
        sources.addAll(player.getGame().getCardsIn(ZoneType.Battlefield));
        for (var source : sources) {
            String reference = reader.knownCardReference(source);
            if (reference != null) {
                addChoices(menu, source, reference);
            }
        }

        while (true) {
            int index = choices.pick(observation, menu.stream().map(Choice::row).toList());
            var choice = menu.get(index);
            var chosen = choice.ability();
            if (chosen == null) return null;
            chosen.clearPipsToReduce();
            chosen.getPipsToReduce().addAll(choice.reducedPips());
            if (chosen.getAllTargetChoices().isEmpty()) return List.of(chosen);
            // Rabid Bite's AI chooses the parent and sub-ability targets together.
            // Start with fresh targets and invoke the native chooser once on the root.
            clearTargets(chosen);
            if (chooseTargetsFor(chosen) && player.getGame().getStack().hasLegalTargeting(chosen)) {
                return List.of(chosen);
            }
            clearTargets(chosen);
            chosen.clearPipsToReduce();
            menu.remove(index);
        }
    }

    private Map<String, Object> describePlay(SpellAbility play) {
        var source = play.getHostCard();
        String reference = reader.knownCardReference(source);
        if (reference == null) return Map.of();
        var row = actionRow(play, reference);
        // Forge creates new abilities for some cost variants. Only the printed slots are identifiable here.
        int slot = source.getSpellAbilities().indexOf(play);
        if (slot >= 0) row.put("slot", slot);
        return row;
    }

    private void addChoices(List<Choice> menu, Card source, String reference) {
        var alternatives = ArrayListMultimap.<SpellAbility, SpellAbility>create();
        var abilities = source.getAllPossibleAbilities(player, false, alternatives);
        var printed = source.getSpellAbilities();
        var alternativeSlots = new LinkedHashMap<SpellAbility, Integer>();
        for (var entry : alternatives.entries()) {
            alternativeSlots.put(entry.getValue(), printed.indexOf(entry.getKey()));
        }

        int variant = 0;
        for (var ability : abilities) {
            int slot = alternativeSlots.getOrDefault(ability, printed.indexOf(ability));
            for (var base : GameActionUtil.getAdditionalCostSpell(ability)) {
                var optionalCosts = GameActionUtil.getOptionalCostValues(base);
                variant = addCostVariants(menu, reference, slot, variant, base, optionalCosts, new ArrayList<>(), 0);
            }
        }
    }

    private int addCostVariants(List<Choice> menu, String reference, int slot, int variant,
                                SpellAbility base, List<OptionalCostValue> options,
                                List<OptionalCostValue> selected, int firstOption) {
        // Forge's copies share the pip reductions with their original ability.
        base.clearPipsToReduce();
        var candidate = GameActionUtil.addOptionalCosts(base, selected);
        try {
            if (candidate.canPlay() && !getAi().hasFailedToCast(candidate) && isSelectable(candidate)) {
                var row = actionRow(candidate, reference);
                row.put("slot", slot);
                row.put("variant", variant);
                menu.add(new Choice(row, candidate, List.copyOf(candidate.getPipsToReduce())));
            }
        } finally {
            base.clearPipsToReduce();
        }

        variant++;
        for (int index = firstOption; index < options.size(); index++) {
            selected.add(options.get(index));
            variant = addCostVariants(menu, reference, slot, variant, base, options, selected, index + 1);
            selected.remove(selected.size() - 1);
        }
        return variant;
    }

    private boolean isSelectable(SpellAbility ability) {
        if (ability.isLandAbility()) {
            return true;
        }
        var cost = ability.getPayCosts();
        return (cost == null || ComputerUtilMana.canPayManaCost(ability, player, 0, false))
                && ComputerUtilAbility.isFullyTargetable(ability);
    }

    private static Map<String, Object> actionRow(SpellAbility ability, String reference) {
        String kind = ability.isLandAbility() ? "land" : ability.isSpell() ? "spell" : "ability";
        var optionalCosts = new ArrayList<String>();
        for (OptionalCost optional : ability.getOptionalCosts()) {
            optionalCosts.add(optional.name());
        }
        var alternative = ability.getAlternativeCost();
        var cost = ability.getPayCosts();
        var mana = cost == null ? ManaCost.ZERO : cost.getTotalMana();
        var shards = new ArrayList<String>();
        mana.forEach(shard -> shards.add(shard.name()));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("kind", kind);
        row.put("source", reference);
        row.put("description", ability.toString());
        row.put("cost", cost == null ? "" : cost.toSimpleString());
        row.put("mana_generic", mana.getGenericCost());
        row.put("mana_shards", shards);
        row.put("nonmana_costs", cost == null ? List.of() : cost.getCostParts().stream()
                .filter(part -> !(part instanceof CostPartMana))
                .map(part -> part.getClass().getSimpleName()).toList());
        row.put("alternative_cost", alternative == null ? null : alternative.name());
        row.put("optional_costs", List.copyOf(optionalCosts));
        return row;
    }

    private static void clearTargets(SpellAbility chosen) {
        for (var node = chosen; node != null; node = node.getSubAbility()) {
            node.clearTargets();
        }
    }
}
