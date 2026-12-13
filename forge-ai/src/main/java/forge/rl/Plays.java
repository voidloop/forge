package forge.rl;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.primitives.Ints;
import forge.card.mana.ManaCost;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.cost.*;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static forge.rl.Choices.row;

final class Plays {
    private final Choices choices;
    private final Player player;
    private SpellAbility casting;
    boolean irreversibleCost;

    Plays(Choices choices) {
        this.choices = choices;
        player = choices.player;
    }

    boolean play(SpellAbility ability) {
        var game = player.getGame();
        var outer = casting;
        boolean outerCost = irreversibleCost;
        casting = ability;
        irreversibleCost = false;
        try {
            // Forge's normal refund cannot return a sacrificed or discarded card if a
            // later cost is cancelled. Optional costs are only known inside the cast.
            var undo = game.getUndoManager();
            boolean simpleMana = ability.isManaAbility() && !ability.getPayCosts().hasManaCost()
                    && ability.getPayCosts().isUndoable() && !ability.hasParam("AlternateCost");
            var mark = ability.isLandAbility() || simpleMana ? null : undo.markForRollback(game);
            var host = ability.getHostCard();
            int failed = game.getStack().getIllegalAdditionCount(host);
            boolean played = PlaySpellAbility.playSpellAbility(player.getController(), player, ability);
            boolean rejected = game.getStack().getIllegalAdditionCount(host) > failed;
            if ((rejected || !played && irreversibleCost) && !undo.rollbackTo(game, mark)) {
                throw new IllegalStateException("Forge could not undo a failed payment");
            }
            return played && !rejected;
        } finally {
            casting = outer;
            irreversibleCost = outerCost;
        }
    }

    PlayerCostDecision costDecision(Player payer, SpellAbility ability, boolean effect, String prompt) {
        // Optional costs can copy the announced spell. orderCosts omits this updated ability.
        casting = ability;
        return new PlayerCostDecision(choices, this, payer, ability, effect, prompt);
    }

    boolean payDuringResolution(Cost cost, SpellAbility ability, String prompt) {
        var outer = casting;
        boolean outerCost = irreversibleCost;
        // Forge pays multipart effects directly, bypassing CostPayment. For
        // waterbend alone, convoke() records whether anything was tapped.
        irreversibleCost = cost.getCostParts().size() > 1;
        try {
            var game = player.getGame();
            var undo = game.getUndoManager();
            var mark = irreversibleCost || cost.getMaxWaterbend() != null ? undo.markForRollback(game) : null;
            boolean paid = PlaySpellAbility.payCostDuringAbilityResolve(player.getController(), player, cost, ability, prompt);
            if (!paid && irreversibleCost && !undo.rollbackTo(game, mark)) {
                throw new IllegalStateException("Forge could not undo a failed effect payment");
            }
            return paid;
        } finally {
            casting = outer;
            irreversibleCost = outerCost;
        }
    }

    List<CostPart> orderCosts(List<CostPart> costs) {
        var available = new ArrayList<CostPart>();
        List<CostPart> last = new ArrayList<>();
        for (var part : costs) {
            // A rollback cannot take back knowledge of library cards or random results.
            // A mana cost based on an exiled card also needs the earlier payment.
            if (part instanceof CostMill || part instanceof CostDraw || part instanceof CostFlipCoin
                    || part instanceof CostRollDice || part instanceof CostDiscard && "Random".equals(part.getType())
                    || part instanceof CostExile exile && exile.from.contains(ZoneType.Library)
                    || part instanceof CostPartMana mana && mana.shouldPayLast()) {
                last.add(part);
            } else {
                available.add(part);
            }
        }
        var order = choices.select("order_costs", casting, "Pay first", available, available.size(),
                available.size(), false, "pay_last", last.stream().map(Choices::option).toList());
        if (last.size() > 1) {
            last = choices.select("order_costs", casting, "Pay last", last, last.size(), last.size(),
                    false, "preceding", order.stream().map(Choices::option).toList());
        }
        order.addAll(last);
        return order;
    }

    private Set<Card> sources() {
        var sources = new LinkedHashSet<>(player.getCardsIn(ZoneType.Hand, ZoneType.Battlefield));
        sources.addAll(player.getCardsActivatableInExternalZones(true));
        sources.addAll(player.getGame().getCardsIn(ZoneType.Battlefield));
        sources.removeIf(card -> !choices.reader.canIdentify(card));
        return sources;
    }

    List<SpellAbility> priority() {
        var abilities = new ArrayList<SpellAbility>();
        var menu = new ArrayList<Map<String, Object>>();
        menu.add(row("pass"));
        for (var card : sources()) {
            var alternatives = ArrayListMultimap.<SpellAbility, SpellAbility>create();
            var plays = card.getAllPossibleAbilities(player, true, alternatives);
            var printed = card.getSpellAbilities();
            int variant = 0;
            for (var play : plays) {
                if (play.isActivatedAbility() && !play.checkRestrictions(player)) continue;
                if (missingRequiredTargets(play)) continue;
                int slot = printed.indexOf(play);
                for (var entry : alternatives.entries()) {
                    if (entry.getValue() == play) slot = printed.indexOf(entry.getKey());
                }
                String kind = play.isLandAbility() ? "land" : play.isSpell() ? "spell" : "ability";
                menu.add(describe(play, kind, slot, variant++));
                abilities.add(play);
            }
        }
        int index = choices.pick("priority", null, "Play or pass", menu);
        return index == 0 ? null : List.of(abilities.get(index - 1));
    }

    private boolean missingRequiredTargets(SpellAbility play) {
        // Deferred choices can change both the candidates (X) and the minimum
        // (Gift). Forge checks those and any dependent sub-abilities after announcement.
        if (!play.usesTargeting() || play.hasParam("Announce") || play.hasParam("AnnounceType")
                || play.getPayCosts().hasXInAnyCostPart()) return false;
        var targets = play.getTargetRestrictions();
        Integer minimum = Ints.tryParse(targets.getMinTargets());
        return minimum != null && minimum > 0 && targets.getNumCandidates(play) < minimum;
    }

    List<SpellAbility> manaAbilities(SpellAbility payingFor) {
        var result = new ArrayList<SpellAbility>();
        for (var card : sources()) {
            // Like InputPayMana, consider only mana abilities here. Looking ahead at other
            // spells can reapply static effects in the middle of payment.
            for (var ability : card.getManaAbilities()) {
                if (ability.equals(payingFor) || ability.getManaCostBeingPaid() != null) continue;
                ability.setActivatingPlayer(player);
                // PlaySpellAbility checks static activation prohibitions separately from canPlay.
                if (ability.canPlay(true) && ability.checkRestrictions(player)) result.add(ability);
                for (var alt : GameActionUtil.getAlternativeCosts(ability, player, false)) {
                    alt.setActivatingPlayer(player);
                    if (alt.canPlay(true) && alt.checkRestrictions(player)) result.add(alt);
                }
            }
        }
        return result;
    }

    static Map<String, Object> describe(SpellAbility ability, String kind, int slot, int variant) {
        var cost = ability.getPayCosts();
        var mana = cost == null ? ManaCost.ZERO : cost.getTotalMana();
        var shards = new ArrayList<String>();
        mana.forEach(shard -> shards.add(shard.name()));
        var optional = new ArrayList<String>();
        ability.getOptionalCosts().forEach(value -> optional.add(value.name()));
        return row(kind, "source", ability.getHostCard(), "slot", slot, "variant", variant,
                "description", ability.toString(), "cost", cost == null ? "" : cost.toSimpleString(),
                "mana_generic", mana.getGenericCost(), "mana_shards", shards,
                "nonmana_costs", cost == null ? List.of() : cost.getCostParts().stream()
                        .filter(part -> !(part instanceof CostPartMana))
                        .map(part -> part.getClass().getSimpleName()).toList(),
                "optional_costs", optional, "alternative_cost", ability.getAlternativeCost(),
                "mana_ability", ability.isManaAbility());
    }
}
