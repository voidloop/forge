package forge.rl;

import forge.card.CardType;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.game.GameEntityCounterTable;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.cost.*;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import forge.util.Aggregates;
import forge.util.Expressions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.ToIntFunction;

import static forge.rl.Choices.row;

/** Collect the payer's decisions. Forge's CostPayment applies each CostPart in turn. */
final class PlayerCostDecision extends CostDecisionMakerBase {
    private final Choices choices;
    private final Plays plays;
    private final String prompt;
    private boolean mandatory;

    PlayerCostDecision(Choices choices, Plays plays, Player player, SpellAbility ability, boolean effect, String prompt) {
        super(player, effect, ability, ability.getHostCard());
        this.choices = choices;
        this.plays = plays;
        this.prompt = prompt;
        mandatory = ability.getPayCosts() != null && ability.getPayCosts().isMandatory();
    }

    @Override
    public boolean paysRightAfterDecision() {
        return true;
    }

    @Override
    protected void onCostPaid(CostPart part) {
        // Forge also exiles or sacrifices cards when completing certain mana payments.
        boolean movedCards = part instanceof CostPartMana && ability.isSpell()
                && (ability.isOffering() || ability.isEmerge() || !ability.getHostCard().getDelved().isEmpty());
        plays.irreversibleCost |= !part.isUndoable() || movedCards;
    }

    private String message(CostPart cost) {
        return prompt == null || prompt.isBlank() ? cost.toString() : prompt + "\n" + cost;
    }

    private boolean confirm(CostPart cost) {
        return mandatory || player.getController().confirmPayment(cost, message(cost), ability);
    }

    private PaymentDecision confirmAmount(CostPart cost) {
        if (!cost.canPay(ability, player, isEffect())) return null;
        int amount = cost.getAbilityAmount(ability);
        if (!mandatory && !choices.confirm("confirm_cost", ability, message(cost),
                "cost", Choices.option(cost), "amount", amount)) return null;
        return PaymentDecision.number(amount);
    }

    private CardCollection valid(CardCollectionView cards, String type) {
        return CardLists.getValidCards(cards, type.split(";"), player, source, ability);
    }

    private PaymentDecision cards(CostPartWithList cost, CardCollectionView candidates, int count) {
        var selected = player.getController().chooseCardsForCost(candidates, ability, cost, count, !mandatory, message(cost));
        return selected == null ? null : PaymentDecision.card(selected);
    }

    private PaymentDecision matchingCards(CostPart cost, Collection<Card> candidates, int count,
                                          BiPredicate<Card, Card> compatible) {
        var remaining = new ArrayList<>(candidates);
        var selected = new ArrayList<Card>();
        while (selected.size() < count) {
            int needed = count - selected.size();
            var options = remaining.stream().filter(card -> needed == 1 || remaining.stream()
                    .filter(other -> other != card && compatible.test(card, other)).count() >= needed - 1).toList();
            if (options.isEmpty()) return null;
            var card = choices.one("cost", ability, message(cost), options, !mandatory,
                    "cost", cost.getClass().getSimpleName(), "paid_cards", selected, "remaining", needed);
            if (card == null) return null;
            selected.add(card);
            remaining.removeIf(other -> other == card || !compatible.test(card, other));
        }
        return PaymentDecision.card(selected);
    }

    /** Crew and evidence use a total across the selection, independent of the number of cards. */
    private PaymentDecision total(CostPart cost, Collection<Card> candidates, int min, String metric,
                                  String comparison, int required, ToIntFunction<List<Card>> measure) {
        var remaining = new ArrayList<>(candidates);
        if ("GE".equals(comparison) && measure.applyAsInt(remaining) < required) return null;
        var selected = new ArrayList<Card>();
        while (true) {
            int current = measure.applyAsInt(selected);
            boolean enough = selected.size() >= min && Expressions.compare(current, comparison, required);
            if ("EQ".equals(comparison)) remaining.removeIf(card -> measure.applyAsInt(List.of(card)) > required - current);
            if (remaining.isEmpty()) return enough ? PaymentDecision.card(selected) : null;
            var options = new ArrayList<Map<String, Object>>();
            for (var card : remaining) options.add(Choices.option(card));
            if (enough) options.add(row("done"));
            if (!mandatory) options.add(row("cancel"));
            var context = Map.of("cost", cost.getClass().getSimpleName(), "metric", metric, "current", current,
                    "comparison", comparison, "required", required);
            int index = choices.pick("cost", ability, message(cost), options,
                    "min", min, "max", candidates.size(), "cancel", !mandatory,
                    "selected", selected.stream().map(Choices::option).toList(), "context", context);
            if (index >= remaining.size()) {
                return "done".equals(options.get(index).get("kind")) ? PaymentDecision.card(selected) : null;
            }
            selected.add(remaining.remove(index));
        }
    }

    @Override
    public PaymentDecision visit(CostPartMana cost) {
        // CostPartMana.payAsDecided calls the controller for the actual interactive payment.
        return PaymentDecision.number(0);
    }

    @Override
    public PaymentDecision visit(CostAddMana cost) {
        return PaymentDecision.number(cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostTap cost) {
        return cost.canPay(ability, player, isEffect()) ? PaymentDecision.number(1) : null;
    }

    @Override
    public PaymentDecision visit(CostUntap cost) {
        return cost.canPay(ability, player, isEffect()) ? PaymentDecision.number(1) : null;
    }

    @Override
    public PaymentDecision visit(CostChooseColor cost) {
        int count = cost.getAbilityAmount(ability);
        return PaymentDecision.colors(player.getController().chooseColors(message(cost), ability, count, count, ColorSet.WUBRG));
    }

    @Override
    public PaymentDecision visit(CostChooseCreatureType cost) {
        String type = player.getController().chooseSomeType(message(cost), ability, CardType.getAllCreatureTypes(), !mandatory);
        return type == null ? null : PaymentDecision.type(type);
    }

    @Override
    public PaymentDecision visit(CostCollectEvidence cost) {
        var grave = CardLists.filter(player.getCardsIn(ZoneType.Graveyard), CardPredicates.canExiledBy(ability, isEffect()));
        return total(cost, grave, 0, "mana_value", "GE", cost.getAbilityAmount(ability), CardLists::getTotalCMC);
    }

    @Override
    public PaymentDecision visit(CostDiscard cost) {
        if (!cost.canPay(ability, player, isEffect())) return null;
        if (cost.payCostFromSource()) return PaymentDecision.card(source);
        var hand = player.getCardsIn(ZoneType.Hand);
        String type = cost.getType();
        if ("LastDrawn".equals(type)) return PaymentDecision.card(player.getLastDrawnCard());
        if ("Hand".equals(type) || "Random".equals(type)) {
            if (!confirm(cost)) return null;
            if ("Random".equals(type)) {
                hand = new CardCollection(Aggregates.random(hand, cost.getAbilityAmount(ability)));
            }
            if (hand.size() > 1) {
                hand = player.getController().orderMoveToZoneList(hand, ZoneType.Graveyard, ability);
            }
            return PaymentDecision.card(hand);
        }
        int count = cost.getAbilityAmount(ability);
        var options = valid(hand, type.replace("+WithSameName", "").replace("+WithDifferentNames", ""));
        if (type.contains("+WithSameName")) return matchingCards(cost, options, count, Card::sharesNameWith);
        if (type.contains("+WithDifferentNames")) {
            return matchingCards(cost, options, count, (first, next) -> !first.sharesNameWith(next));
        }
        return cards(cost, options, count);
    }

    @Override
    public PaymentDecision visit(CostDraw cost) {
        var recipients = cost.getPotentialPlayers(player, ability);
        if (recipients.isEmpty()) return null;
        int count = cost.getAbilityAmount(ability);
        if (!mandatory && !choices.confirm("confirm_cost", ability, message(cost), "cost", Choices.option(cost),
                "amount", count, "players", recipients)) return null;
        var result = PaymentDecision.players(recipients);
        result.c = count;
        return result;
    }

    @Override
    public PaymentDecision visit(CostDamage cost) {
        return confirmAmount(cost);
    }

    @Override
    public PaymentDecision visit(CostFlipCoin cost) {
        return confirmAmount(cost);
    }

    @Override
    public PaymentDecision visit(CostRollDice cost) {
        return confirmAmount(cost);
    }

    @Override
    public PaymentDecision visit(CostMill cost) {
        return confirmAmount(cost);
    }

    @Override
    public PaymentDecision visit(CostPayLife cost) {
        var result = confirmAmount(cost);
        // Match HumanCostDecision: Forge can't refund life when rolling back individual costs.
        if (result != null && !player.getGame().EXPERIMENTAL_RESTORE_SNAPSHOT) mandatory = true;
        return result;
    }

    @Override
    public PaymentDecision visit(CostPayEnergy cost) {
        return confirmAmount(cost);
    }

    @Override
    public PaymentDecision visit(CostPayShards cost) {
        return confirmAmount(cost);
    }

    @Override
    public PaymentDecision visit(CostGainLife cost) {
        var recipients = cost.getPotentialTargets(player, ability);
        var eligible = recipients.stream().filter(Player::canGainLife).toList();
        int count = cost.getCntPlayers() == Integer.MAX_VALUE ? recipients.size() : cost.getCntPlayers();
        if (eligible.size() < count) return null;
        var selected = choices.select("cost", ability, message(cost), eligible, count, count, !mandatory,
                "amount", cost.getAbilityAmount(ability));
        return selected == null ? null : PaymentDecision.players(selected);
    }

    @Override
    public PaymentDecision visit(CostPromiseGift cost) {
        var recipient = choices.one("cost", ability, message(cost), cost.getPotentialPlayers(player, ability), false);
        return recipient == null ? null : PaymentDecision.players(List.of(recipient));
    }

    @Override
    public PaymentDecision visit(CostGainControl cost) {
        var options = valid(player.getGame().getCardsIn(ZoneType.Battlefield), cost.getType());
        return cards(cost, CardLists.filter(options, c -> c.canBeControlledBy(player)), cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostExile cost) {
        String type = cost.getType();
        if (cost.payCostFromSource() || "OriginalHost".equals(type)) {
            Card card = cost.payCostFromSource() ? source : ability.getOriginalHost();
            return cost.canPay(ability, player, isEffect()) && confirm(cost) ? PaymentDecision.card(card) : null;
        }
        var all = cost.zoneRestriction == 1 ? player.getCardsIn(cost.from) : player.getGame().getCardsIn(cost.from);
        if ("All".equals(type)) return confirm(cost) ? PaymentDecision.card(all) : null;
        if (cost.from.equals(List.of(ZoneType.Library))) {
            // Exiling the top cards does not grant permission to look at them.
            int count = cost.getAbilityAmount(ability);
            if (all.size() < count || !confirm(cost)) return null;
            return PaymentDecision.card(player.getCardsIn(ZoneType.Library, count));
        }
        String[] parts = type.split("\\+with", 2);
        var options = valid(all, parts[0].replace("+FromTopGrave", ""));
        options = CardLists.filter(options, CardPredicates.canExiledBy(ability, isEffect()));
        if (parts.length == 2) {
            String restriction = parts[1];
            if ("SharedCardType".equals(restriction)) {
                return matchingCards(cost, options, cost.getAbilityAmount(ability), Card::sharesCardTypeWith);
            }
            if (restriction.startsWith("TypesGE")) {
                return total(cost, options, 1, "card_types", "GE", Integer.parseInt(restriction.substring(7)),
                        list -> AbilityUtils.countCardTypesFromList(list, false));
            }
            if (restriction.startsWith("TotalCMC")) {
                int min = Integer.parseInt(cost.getAmount().split("\\+")[0]);
                String comparison = restriction.substring(8, 10);
                int target = AbilityUtils.calculateAmount(source, restriction.substring(10), ability);
                return total(cost, options, min, "mana_value", comparison, target, CardLists::getTotalCMC);
            }
            if (restriction.startsWith("TotalManaSymbols_")) {
                int min = Integer.parseInt(cost.getAmount().split("\\+")[0]);
                String[] details = restriction.split("_");
                byte color = MagicColor.fromName(details[1]);
                int target = AbilityUtils.calculateAmount(source, details[2].substring(2), ability);
                return total(cost, options, min, "mana_symbols_" + details[1], details[2].substring(0, 2),
                        target, list -> CardLists.getTotalChroma(list, color));
            }
            throw new IllegalStateException("Unsupported Forge choice: exile cost " + restriction);
        }
        int count = cost.getAbilityAmount(ability);
        if (type.contains("+FromTopGrave")) {
            if (options.size() < count) return null;
            Collections.reverse(options);
            return PaymentDecision.card(options.subList(0, count));
        }
        if (cost.zoneRestriction == 0) return matchingCards(cost, options, count, (a, b) -> a.getOwner() == b.getOwner());
        return cards(cost, options, count);
    }

    @Override
    public PaymentDecision visit(CostExileFromStack cost) {
        var spells = new ArrayList<SpellAbilityStackInstance>();
        boolean all = "All".equals(cost.getType());
        for (var item : player.getGame().getStack()) {
            if (item.isSpell() && (all || item.getSourceCard().isValid(cost.getType().split(";"), player, source, ability))) {
                spells.add(item);
            }
        }
        int count = all ? spells.size() : cost.getAbilityAmount(ability);
        if (spells.size() < count) return null;
        var chosen = choices.select("cost", ability, message(cost), spells, count, count, !mandatory);
        if (chosen == null) return null;
        return PaymentDecision.spellabilities(chosen.stream().map(item -> item.getSpellAbility().getRootAbility()).toList());
    }

    @Override
    public PaymentDecision visit(CostExiledMoveToGrave cost) {
        var options = valid(player.getGame().getCardsIn(ZoneType.Exile), cost.getType());
        return cards(cost, options, cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostExert cost) {
        if (cost.payCostFromSource()) {
            return source.isInPlay() && source.getController() == player && confirm(cost) ? PaymentDecision.card(source) : null;
        }
        return cards(cost, valid(player.getCardsIn(ZoneType.Battlefield), cost.getType()), cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostEnlist cost) {
        return cards(cost, CostEnlist.getCardsForEnlisting(player), 1);
    }

    @Override
    public PaymentDecision visit(CostForage cost) {
        var food = CardLists.filter(player.getCardsIn(ZoneType.Battlefield), CardPredicates.isType("Food"),
                CardPredicates.canBeSacrificedBy(ability, isEffect()));
        var grave = CardLists.filter(player.getCardsIn(ZoneType.Graveyard), CardPredicates.canExiledBy(ability, isEffect()));
        if (food.isEmpty()) return cards(cost, grave, 3);
        if (grave.size() < 3) return cards(cost, food, 1);
        var methods = List.of("Sacrifice a Food", "Exile three cards from your graveyard");
        var chosen = choices.one("cost_method", ability, message(cost), methods, !mandatory);
        if (chosen == null) return null;
        return chosen.equals(methods.get(0)) ? cards(cost, food, 1) : cards(cost, grave, 3);
    }

    @Override
    public PaymentDecision visit(CostPutCardToLib cost) {
        if (cost.payCostFromSource()) {
            return source.getZone() == player.getZone(cost.from) && confirm(cost) ? PaymentDecision.card(source) : null;
        }
        var options = valid(cost.sameZone ? player.getGame().getCardsIn(cost.from) : player.getCardsIn(cost.from), cost.getType());
        int count = cost.getAbilityAmount(ability);
        if (cost.sameZone) return matchingCards(cost, options, count, (a, b) -> a.getOwner() == b.getOwner());
        return cards(cost, options, count);
    }

    @Override
    public PaymentDecision visit(CostPutCounter cost) {
        if (cost.payCostFromSource()) {
            if (isEffect() && ability.hasParam("UnlessCost") && !confirm(cost)) return null;
            return PaymentDecision.card(source);
        }
        var options = valid(player.getGame().getCardsIn(ZoneType.Battlefield), cost.getType());
        return cards(cost, CardLists.filter(options, CardPredicates.canReceiveCounters(cost.getCounter())), 1);
    }

    @Override
    public PaymentDecision visit(CostPutCounterYou cost) {
        return confirmAmount(cost);
    }

    @Override
    public PaymentDecision visit(CostBlight cost) {
        return visit((CostPutCounter) cost);
    }

    @Override
    public PaymentDecision visit(CostReturn cost) {
        if (cost.payCostFromSource()) {
            return source.isInPlay() && source.getController() == player && confirm(cost) ? PaymentDecision.card(source) : null;
        }
        return cards(cost, valid(player.getCardsIn(ZoneType.Battlefield), cost.getType()), cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostReveal cost) {
        if (cost.payCostFromSource()) return PaymentDecision.card(source);
        if ("Hand".equals(cost.getType())) return PaymentDecision.card(player.getCardsIn(ZoneType.Hand));
        var options = player.getCardsIn(cost.getRevealFrom());
        int count = cost.getAbilityAmount(ability);
        if ("SameColor".equals(cost.getType())) return matchingCards(cost, options, count, Card::sharesColorWith);
        return cards(cost, valid(options, cost.getType()), count);
    }

    @Override
    public PaymentDecision visit(CostBehold cost) {
        return visit((CostReveal) cost);
    }

    @Override
    public PaymentDecision visit(CostBeholdExile cost) {
        return visit((CostBehold) cost);
    }

    @Override
    public PaymentDecision visit(CostRevealChosen cost) {
        return PaymentDecision.number(1);
    }

    @Override
    public PaymentDecision visit(CostRemoveAnyCounter cost) {
        var cards = cost.payCostFromSource() ? new CardCollection(source)
                : valid(player.getCardsIn(ZoneType.Battlefield), cost.getType());
        return removeCounters(cost, cards, cost.counter, cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostRemoveCounter cost) {
        boolean all = "All".equals(cost.getAmount());
        int count = all ? 1 : cost.getAbilityAmount(ability);
        Card card;
        if (cost.payCostFromSource() || "OriginalHost".equals(cost.getType())) {
            card = cost.payCostFromSource() ? source : ability.getOriginalHost();
            if (!ability.isPwAbility() && !confirm(cost)) return null;
        } else {
            var options = valid(player.getCardsIn(cost.zone), cost.getType());
            options = CardLists.filter(options, c -> removable(c, cost.counter) >= count);
            if (options.isEmpty()) return null;
            card = choices.one("cost", ability, message(cost), options, !mandatory);
            if (card == null) return null;
        }
        int available = removable(card, cost.counter);
        if (available < count) return null;
        return removeCounters(cost, List.of(card), cost.counter, all ? available : count);
    }

    private int removable(Card card, CounterType type) {
        if (type != null) return card.canRemoveCounters(type) ? card.getCounters(type) : 0;
        return card.getCounters().entrySet().stream().filter(e -> card.canRemoveCounters(e.getElement()))
                .mapToInt(e -> e.getCount()).sum();
    }

    private PaymentDecision removeCounters(CostPart cost, Collection<Card> cards, CounterType type, int count) {
        record Removal(Card card, CounterType counter, int available) {}
        var paid = new GameEntityCounterTable();
        var selected = new ArrayList<Map<String, Object>>();
        while (paid.totalValues() < count) {
            int needed = count - paid.totalValues();
            var removals = new ArrayList<Removal>();
            for (var card : cards) {
                for (var entry : paid.filterToRemove(card).entrySet()) {
                    var counter = entry.getElement();
                    if (type != null && !counter.equals(type)) continue;
                    if (card.canRemoveCounters(counter)) removals.add(new Removal(card, counter, entry.getCount()));
                }
            }
            if (removals.isEmpty()) return null;
            if (removals.size() == 1 && cost instanceof CostRemoveCounter) {
                // The card has already been selected or confirmed, including planeswalker activations.
                var only = removals.get(0);
                if (only.available() < needed) return null;
                paid.put(null, only.card(), only.counter(), needed);
                break;
            }
            var options = new ArrayList<Map<String, Object>>();
            for (var item : removals) {
                options.add(row("counter", "reference", item.card(), "counter", item.counter().toString(),
                        "available", item.available()));
            }
            if (!mandatory) options.add(row("cancel"));
            int index = choices.pick("cost_counter", ability, message(cost), options, "remaining", needed, "count", count,
                    "selected", selected, "cancel", !mandatory);
            if (index == removals.size()) return null;
            var chosen = removals.get(index);
            int max = Math.min(chosen.available(), needed);
            int amount = max;
            if (removals.size() > 1 && max > 1) {
                Integer n = choices.number("cost_counter_amount", ability, message(cost), 1, max, !mandatory,
                        "counter", chosen.counter().toString(), "reference", chosen.card(), "remaining", needed,
                        "selected", selected);
                if (n == null) return null;
                amount = n;
            }
            paid.put(null, chosen.card(), chosen.counter(), amount);
            selected.add(row("counter", "reference", chosen.card(), "counter", chosen.counter().toString(), "amount", amount));
        }
        return PaymentDecision.counters(paid);
    }

    @Override
    public PaymentDecision visit(CostSacrifice cost) {
        String type = cost.getType();
        if (cost.payCostFromSource() || "OriginalHost".equals(type)) {
            var card = cost.payCostFromSource() ? source : ability.getOriginalHost();
            if (card.getController() != player || !card.canBeSacrificedBy(ability, isEffect())) return null;
            return confirm(cost) ? PaymentDecision.card(card) : null;
        }
        var options = valid(player.getCardsIn(ZoneType.Battlefield), type.replace("+WithDifferentNames", ""));
        if ("All".equalsIgnoreCase(cost.getAmount())) {
            return cost.canPay(ability, player, isEffect()) ? PaymentDecision.card(options) : null;
        }
        options = CardLists.filter(options, CardPredicates.canBeSacrificedBy(ability, isEffect()));
        int count = cost.getAbilityAmount(ability);
        if (type.contains("+WithDifferentNames")) {
            return matchingCards(cost, options, count, (first, next) -> !first.sharesNameWith(next));
        }
        return cards(cost, options, count);
    }

    @Override
    public PaymentDecision visit(CostTapType cost) {
        String type = cost.getType();
        if ("OriginalHost".equals(type)) {
            Card host = ability.getOriginalHost();
            return host.canTap() ? PaymentDecision.card(host) : null;
        }
        String[] parts = type.split("\\+withTotalPowerGE");
        var options = valid(player.getCardsIn(ZoneType.Battlefield), parts[0].replace(".sharesCreatureTypeWith", ""));
        if (!cost.canTapSource) options.remove(source);
        options = CardLists.filter(options, ability.isCrew() ? CardPredicates.CAN_CREW : CardPredicates.CAN_TAP);
        if (parts.length == 2) {
            return total(cost, options, 0, "power", "GE", Integer.parseInt(parts[1]),
                    selected -> CardLists.getTotalPower(selected, ability));
        }
        int count = cost.getAbilityAmount(ability);
        if (type.contains(".sharesCreatureTypeWith")) {
            return matchingCards(cost, options, count, Card::sharesCreatureTypeWith);
        }
        return cards(cost, options, count);
    }

    @Override
    public PaymentDecision visit(CostUntapType cost) {
        var options = valid(player.getGame().getCardsIn(ZoneType.Battlefield), cost.getType());
        if (!cost.canUntapSource) options.remove(source);
        options = CardLists.filter(options, card -> card.canUntap(null, false)
                && (card.getCounters(CounterEnumType.STUN) == 0 || card.canRemoveCounters(CounterEnumType.STUN)));
        return cards(cost, options, cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(CostUnattach cost) {
        return cards(cost, cost.findCardToUnattach(source, player, ability), cost.getAbilityAmount(ability));
    }
}
