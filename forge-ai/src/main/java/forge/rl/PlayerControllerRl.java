package forge.rl;

import com.google.common.collect.ListMultimap;
import com.google.common.collect.Multimap;
import com.google.common.collect.Iterables;
import forge.StaticData;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.MagicColor;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.GameType;
import forge.game.PlanarDice;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.ability.effects.RollDiceEffect;
import forge.game.card.*;
import forge.game.card.sticker.Sticker;
import forge.game.combat.Combat;
import forge.game.cost.*;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaRefundService;
import forge.game.player.*;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.*;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.PlayerZone;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import forge.util.ITriggerEvent;
import forge.util.collect.FCollectionView;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static forge.rl.Choices.row;

/** Native Constructed player. PlayerController's abstract methods are the prompt inventory. */
public final class PlayerControllerRl extends PlayerController {
    private final Choices choices;
    private final Plays plays;
    private final ManaPayment mana;
    private final CombatChoices combatChoices;
    private final TargetChoicesRl targets;
    private int failedPlays;

    PlayerControllerRl(Player player, LobbyPlayerRl lobby, Choices choices) {
        super(player.getGame(), player, lobby);
        this.choices = choices;
        plays = new Plays(choices);
        mana = new ManaPayment(choices, plays);
        combatChoices = new CombatChoices(choices);
        targets = new TargetChoicesRl(choices);
        getFullControl().addAll(EnumSet.of(FullControlFlag.ChooseCostOrder,
                FullControlFlag.ChooseCostReductionOrderAndVariableAmount, FullControlFlag.ChooseManaPoolShard,
                FullControlFlag.NoPaymentFromManaAbility, FullControlFlag.LayerTimestampOrder));
    }

    @Override
    public Player chooseStartingPlayer(boolean firstGame) {
        return choices.pick("play_draw", null, "Play or draw", List.of(row("play"), row("draw"))) == 0
                ? player : player.getOpponents().get(0);
    }

    @Override
    public PlayerZone chooseStartingHand(List<PlayerZone> zones) {
        var menu = new ArrayList<Map<String, Object>>();
        for (var zone : zones) {
            menu.add(row("hand", "cards", zone.getCards().stream().map(c -> c.getName()).toList()));
        }
        return zones.get(choices.pick("starting_hand", null, "Choose a starting hand", menu));
    }

    @Override
    public boolean mulliganKeepHand(Player first, int cardsToReturn) {
        while (true) {
            var hand = player.getCardsIn(ZoneType.Hand);
            var menu = new ArrayList<Map<String, Object>>();
            menu.add(row("keep"));
            if (!hand.isEmpty()) menu.add(row("mulligan"));
            // Forge's InputConfirmMulligan has one special action before the opening hand is kept.
            for (var card : hand) {
                if (card.getName().equals("Serum Powder")) menu.add(row("exile_hand", "source", card));
            }
            int index = choices.pick("mulligan", null, "Keep this hand?", menu,
                    "starting_player", first, "cards_to_return", cardsToReturn);
            if (index < 2) return index == 0;
            int count = hand.size();
            for (var card : hand.threadSafeIterable()) getGame().getAction().exile(card, null, null);
            player.drawCards(count);
        }
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int count) {
        var bottom = new CardCollection(choices.select("mulligan_bottom", null, "Put on the bottom in order",
                hand, count, count, false));
        choices.reader.knowledge().arranged(List.of(), CardView.getCollection(bottom), false);
        return bottom;
    }

    @Override
    public List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> options) {
        return choices.select("opening_hand", null, "Activate in order", options, 0, options.size(), false);
    }

    @Override public List<SpellAbility> chooseSpellAbilityToPlay() { return plays.priority(); }

    @Override
    public boolean playChosenSpellAbility(SpellAbility play) {
        boolean played = plays.play(play);
        if (!played) failedPlays++;
        return played;
    }

    /** Training signal, including cancellation. Never included in the decision input. */
    public int takeFailedPlays() {
        int count = failedPlays;
        failedPlays = 0;
        return count;
    }

    @Override
    public SpellAbility getAbilityToPlay(Card host, List<SpellAbility> abilities, ITriggerEvent event) {
        if (abilities.size() == 1) return abilities.get(0);
        return choices.one("ability", null, "Choose how to play", abilities, true, "source", host);
    }

    @Override
    public void playSpellAbilityNoStack(SpellAbility ability, boolean canChooseTargets) {
        PlaySpellAbility.playSpellAbilityNoStack(this, player, ability, !canChooseTargets);
    }

    @Override
    public boolean playSaFromPlayEffect(SpellAbility ability) {
        return plays.play(ability);
    }

    @Override
    public boolean playTrigger(Card host, WrappedAbility ability, boolean mandatory) {
        return PlaySpellAbility.playSpellAbilityNoStack(this, player, ability, false);
    }

    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        return choices.confirm("trigger", wrapper, wrapper.getTrigger().toString());
    }

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> abilities) {
        if (abilities.size() < 2) return abilities;
        return choices.select("order_triggers", null, "Resolve first", abilities,
                abilities.size(), abilities.size(), false);
    }

    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> abilities) {
        var ordered = orderSimultaneousSa(abilities);
        // As in the human controller, push in reverse resolution order. Copies keep their existing costs.
        for (int i = ordered.size() - 1; i >= 0; i--) {
            var next = ordered.get(i);
            if (playedByTeammate(next)) continue;
            if (next.isTrigger() && !next.isCopied()) {
                plays.play(next);
                continue;
            }
            if (next.isCopied()) {
                if (next.isSpell()) {
                    if (!next.getHostCard().isInZone(ZoneType.Stack)) {
                        next.setHostCard(getGame().getAction().moveToStack(next.getHostCard(), next));
                    } else {
                        getGame().getStackZone().add(next.getHostCard());
                    }
                }
                if (next.isMayChooseNewTargets()) next.setupNewTargets(player);
            }
            getGame().getStack().add(next);
        }
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> options,
                                                 int min, int max, boolean repeat) {
        var available = new ArrayList<>(options);
        var chosen = new ArrayList<AbilitySub>();
        int budget = max;
        while (chosen.size() < max) {
            var rows = new ArrayList<Map<String, Object>>();
            var modes = new ArrayList<AbilitySub>();
            for (var mode : available) {
                int points = mode.hasParam("Pawprint")
                        ? AbilityUtils.calculateAmount(mode.getHostCard(), mode.getParam("Pawprint"), mode) : 1;
                if (points > budget) continue;
                modes.add(mode);
                rows.add(row("mode", "description", mode.toUnsuppressedString(), "points", points));
            }
            if (chosen.size() >= min) rows.add(row("done"));
            int index = choices.pick("mode", sa, "Choose modes", rows, "min", min, "max", max,
                    "repeat", repeat, "remaining", budget,
                    "selected", chosen.stream().map(SpellAbility::toUnsuppressedString).toList());
            if (index == modes.size()) break;
            budget -= (int) rows.get(index).get("points");
            var mode = modes.get(index);
            chosen.add(mode);
            if (!repeat) available.remove(mode);
        }
        return chosen;
    }

    @Override
    public Integer announceRequirements(SpellAbility sa, int min, int max, String variable) {
        var cost = sa.getPayCosts();
        if ("X".equals(variable) && cost != null) {
            Integer bound = cost.getMaxForNonManaX(sa, player, false);
            if (bound != null) max = Math.min(max, bound);
            // ManaCostBeingPaid multiplies by the number of X symbols using signed ints.
            var manaCost = cost.getTotalMana();
            if (manaCost.countX() > 0) {
                max = Math.min(max, (Integer.MAX_VALUE - manaCost.getCMC()) / manaCost.countX());
            }
        }
        return choices.number("announce", sa, variable, min, max, cost == null || !cost.isMandatory(),
                "variable", variable);
    }

    @Override public boolean chooseTargetsFor(SpellAbility sa) { return targets.chooseTargetsFor(sa); }

    @Override
    public TargetChoices chooseNewTargetsFor(SpellAbility sa, Predicate<GameObject> filter, boolean optional) {
        return targets.chooseNewTargetsFor(sa, filter, optional);
    }

    @Override
    public Pair<SpellAbilityStackInstance, GameObject> chooseTarget(SpellAbility sa,
            List<Pair<SpellAbilityStackInstance, GameObject>> options) {
        return targets.chooseTarget(sa, options);
    }

    @Override
    public CostDecisionMakerBase getCostDecisionMaker(Player payer, SpellAbility sa, boolean effect, String prompt) {
        return plays.costDecision(payer, sa, effect, prompt);
    }

    @Override
    public List<OptionalCostValue> chooseOptionalCosts(SpellAbility sa, List<OptionalCostValue> options) {
        return choices.select("optional_cost", sa, "Add optional costs", options, 0, options.size(), false);
    }

    @Override
    public List<CostPart> orderCosts(List<CostPart> costs) {
        return plays.orderCosts(costs);
    }

    @Override
    public boolean confirmPayment(CostPart cost, String question, SpellAbility sa) {
        return choices.confirm("confirm_cost", sa, question, "cost", cost == null ? null : Choices.option(cost));
    }

    @Override
    public int chooseNumberForCostReduction(SpellAbility sa, int min, int max) {
        return choices.number("cost_reduction", sa, "Reduce cost by", min, max, false);
    }

    @Override
    public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        if (max <= 0) return 0;
        return choices.number("keyword_cost", sa, prompt, 0, max, false, "cost", cost.toSimpleString(),
                "keyword", keyword == null ? null : keyword.getOriginal());
    }

    @Override
    public boolean payManaCost(ManaCost cost, CostPartMana part, SpellAbility sa, String prompt,
                               ManaConversionMatrix matrix, boolean effect) {
        return PlaySpellAbility.payManaCost(this, cost, part, sa, player, prompt, matrix, effect);
    }

    @Override
    public boolean applyManaToCost(ManaCostBeingPaid cost, SpellAbility sa, String prompt,
                                   ManaConversionMatrix matrix, boolean effect) {
        return mana.pay(cost, sa, prompt, matrix, effect);
    }

    @Override
    public Mana chooseManaFromPool(List<Mana> options) {
        return choices.one("mana_pool", player.getPaidForSA(), "Spend pool mana", options, false);
    }

    @Override
    public CardCollectionView chooseCardsForCost(CardCollectionView options, SpellAbility sa,
                                                 CostPartWithList part, int amount, boolean optional, String prompt) {
        if (options.size() < amount) return null;
        var chosen = choices.select("cost", sa, prompt, options, amount, amount, optional,
                "cost", part.getClass().getSimpleName());
        return chosen == null ? null : new CardCollection(chosen);
    }

    @Override
    public CardCollectionView chooseCardsToDelve(int generic, CardCollection graveyard) {
        var payment = getGame().costPaymentStack.peek();
        return new CardCollection(choices.select("delve", payment == null ? null : payment.payment().getAbility(), "Exile to reduce cost",
                graveyard, 0, generic, false));
    }

    @Override
    public Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost cost,
            CardCollectionView cards, boolean artifacts, boolean creatures, Integer limit) {
        return mana.convoke(sa, cost, cards, artifacts, creatures, limit);
    }

    @Override
    public List<Card> chooseCardsForSplice(SpellAbility sa, List<Card> cards) {
        return choices.select("splice", sa, "Choose cards to splice", cards, 0, cards.size(), false);
    }

    @Override
    public boolean payCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> payers) {
        return plays.payDuringResolution(cost, sa, null);
    }

    @Override
    public boolean payCostDuringRoll(Cost cost, SpellAbility sa) {
        return plays.payDuringResolution(cost, sa, null);
    }

    @Override
    public boolean payCombatCost(Card card, Cost cost, SpellAbility sa, String prompt) {
        return plays.payDuringResolution(cost, sa, prompt);
    }

    @Override
    public Player choosePlayerToAssistPayment(FCollectionView<Player> players, SpellAbility sa, String title, int max) {
        return choices.one("assist_player", sa, title, players, true, "maximum", max);
    }

    @Override
    public boolean helpPayForAssistSpell(ManaCostBeingPaid cost, SpellAbility sa, int max, int requested) {
        int amount = choices.number("assist", sa, "Contribute to payment", 0, max, false, "requested", requested);
        if (amount == 0) return true;
        if (!mana.pay(new ManaCostBeingPaid(ManaCost.get(amount)), sa, "Assist", null, true)) {
            new ManaRefundService(sa).refundManaPaid();
            return false;
        }
        cost.decreaseGenericMana(amount);
        return true;
    }

    @Override
    public Map<Byte, Integer> specifyManaCombo(SpellAbility sa, ColorSet colors, int amount, boolean different) {
        var result = new LinkedHashMap<Byte, Integer>();
        var options = new ArrayList<>(colors.getOrderedColors());
        for (int left = amount; left > 0; left--) {
            var selected = choices.one("mana_color", sa, "Produce mana", options, false,
                    "remaining", left, "different", different);
            result.merge(selected.getColorMask(), 1, Integer::sum);
            if (different) options.remove(selected);
        }
        return result;
    }

    @Override
    public void declareAttackers(Player attacking, Combat combat) {
        combatChoices.declareAttackers(attacking, combat);
    }

    @Override
    public void declareBlockers(Player defending, Combat combat) {
        combatChoices.declareBlockers(defending, combat);
    }

    @Override
    public Map<Card, Integer> assignCombatDamage(Card source, CardCollectionView blockers, CardCollectionView remaining,
                                                 int damage, GameEntity defender, boolean overrideOrder) {
        return combatChoices.assignCombatDamage(source, blockers, remaining, damage, defender, overrideOrder);
    }

    @Override
    public List<Card> exertAttackers(List<Card> attackers) {
        return choices.select("exert", null, "Exert attackers", attackers, 0, attackers.size(), false);
    }

    @Override
    public List<Card> enlistAttackers(List<Card> attackers) {
        return choices.select("enlist", null, "Enlist attackers", attackers, 0, attackers.size(), false);
    }

    @Override
    public CardCollection orderBlockers(Card attacker, CardCollection blockers) {
        return new CardCollection(choices.select("order_blockers", null, "Damage first", blockers,
                blockers.size(), blockers.size(), false, "source", attacker));
    }

    @Override
    public CardCollection orderAttackers(Card blocker, CardCollection attackers) {
        return new CardCollection(choices.select("order_attackers", null, "Damage first", attackers,
                attackers.size(), attackers.size(), false, "source", blocker));
    }

    @Override
    public CardCollection orderBlocker(Card attacker, Card blocker, CardCollection previous) {
        int slot = choices.number("insert_blocker", null, "Insert into damage order", 0, previous.size(),
                false, "attacker", attacker, "blocker", blocker, "order", previous);
        var result = new CardCollection(previous);
        result.add(slot, blocker);
        return result;
    }

    @Override
    public Map<GameEntity, Integer> divideShield(Card source, Map<GameEntity, Integer> affected, int amount) {
        var result = new LinkedHashMap<GameEntity, Integer>();
        int left = amount;
        while (left > 0) {
            var menu = new ArrayList<Map<String, Object>>();
            for (var entry : affected.entrySet()) {
                int allocated = result.getOrDefault(entry.getKey(), 0);
                if (entry.getValue() > allocated) {
                    menu.add(row("shield", "target", entry.getKey(), "max", entry.getValue(), "allocated", allocated));
                }
            }
            if (menu.isEmpty()) break;
            int index = choices.pick("shield", null, "Prevent damage", menu, "source", source, "remaining", left);
            result.merge((GameEntity) menu.get(index).get("target"), 1, Integer::sum);
            left--;
        }
        return result;
    }

    // These are the lists the human controller temporarily shows, including any delayed reveal.
    // Grant visibility to the snapshot only. Do not change the cards' native look permissions.
    private <T extends GameEntity> List<T> selectShown(String stage, SpellAbility sa, String title,
            Collection<T> options, int min, int max, boolean cancel, DelayedReveal reveal, Object... context) {
        int start = choices.disclosed.size();
        for (var option : options) {
            if (option instanceof Card card) choices.disclosed.add(card.getView());
        }
        if (reveal != null) {
            choices.disclosed.addAll(reveal.getCards());
            reveal(reveal);
        }
        try {
            var result = choices.select(stage, sa, title, options, min, max, cancel, context);
            return result == null ? new ArrayList<>() : result;
        } finally {
            choices.disclosed.subList(start, choices.disclosed.size()).clear();
        }
    }

    @Override public void tempShowCards(Iterable<Card> cards) {
        for (var card : cards) choices.disclosed.add(card.getView());
    }

    @Override public void endTempShowCards() { choices.disclosed.clear(); }

    @Override
    public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String prefix, boolean suffix) {
        reveal(CardView.getCollection(cards), zone, owner.getView(), prefix, suffix);
    }

    @Override
    public void reveal(List<CardView> cards, ZoneType zone, PlayerView owner, String prefix, boolean suffix) {
        choices.reader.knowledge().revealed(cards, zone, owner);
    }

    @Override
    public void notifyOfValue(SpellAbility sa, GameObject target, String value) {
        choices.notices.add(value);
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max,
                                                         CardCollectionView cards, String message) {
        return new CardCollection(choices.select("sacrifice", sa, message, cards, min, max, false));
    }

    @Override
    public CardCollectionView choosePermanentsToDestroy(SpellAbility sa, int min, int max,
                                                       CardCollectionView cards, String message) {
        return new CardCollection(choices.select("destroy", sa, message, cards, min, max, false));
    }

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView cards, SpellAbility sa, String title,
            int min, int max, boolean optional, Map<String, Object> params) {
        return new CardCollection(selectShown("select", sa, title, cards, min, max, optional, null));
    }

    @Override
    public CardCollection chooseCardsForEffectMultiple(Map<String, CardCollection> groups, SpellAbility sa,
                                                        String title, boolean optional) {
        var result = new CardCollection();
        int start = choices.disclosed.size();
        groups.values().forEach(this::tempShowCards);
        try {
            for (var group : groups.entrySet()) {
                var picked = choices.select("select", sa, title, group.getValue(), 0, 1, false,
                        "group", group.getKey(), "chosen", result, "optional", optional);
                result.addAll(picked);
            }
            return result;
        } finally {
            choices.disclosed.subList(start, choices.disclosed.size()).clear();
        }
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> options, DelayedReveal reveal,
            SpellAbility sa, String title, boolean optional, Player related, Map<String, Object> params) {
        var selected = selectShown("select", sa, title, options, 1, 1, optional, reveal, "related", related);
        if (!selected.isEmpty() && selected.get(0) instanceof Player chosen && sa != null && sa.hasParam("Secretly")) {
            choices.reader.knowledge().rememberChoice(sa.getHostCard(), "player", choices.reader.reference(chosen));
        }
        return selected.isEmpty() ? null : selected.get(0);
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> options, int min, int max,
            DelayedReveal reveal, SpellAbility sa, String title, Player related, Map<String, Object> params) {
        return selectShown("select", sa, title, options, min, max, false, reveal, "related", related);
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa,
            String title, int num, Map<String, Object> params) {
        Card current = null;
        if (sa.hasParam("ShowCurrentCard")) {
            current = Iterables.getFirst(AbilityUtils.getDefinedCards(sa.getHostCard(), sa.getParam("ShowCurrentCard"), sa), null);
        }
        return choices.select("select_ability", sa, title, spells, num, num, false, "current", current);
    }

    @Override
    public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
                                                    Map<String, Object> params) {
        return choices.one("select_ability", sa, title, spells, false);
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection cards, DelayedReveal reveal, String title, boolean optional, Player decider) {
        var chosen = selectShown("search", sa, title, cards, 1, 1, optional, reveal,
                "origin", origin, "destination", destination, "decider", decider);
        return chosen.isEmpty() ? null : chosen.get(0);
    }

    @Override
    public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection cards, int min, int max, DelayedReveal reveal, String title, Player decider) {
        return selectShown("search", sa, title, cards, min, max, false, reveal,
                "origin", origin, "destination", destination, "decider", decider);
    }

    @Override
    public CardCollectionView chooseCardsToDiscardFrom(Player discarding, SpellAbility sa, CardCollection cards,
                                                       int min, int max, DelayedReveal reveal) {
        return new CardCollection(selectShown("discard", sa, "Discard", cards, min, max, false, reveal,
                "player", discarding));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int count) {
        return new CardCollection(choices.select("discard", null, "Discard to maximum hand size",
                player.getCardsIn(ZoneType.Hand), count, count, false));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardUnlessType(int count, CardCollectionView hand,
                                                             String[] types, SpellAbility sa) {
        var remaining = new CardCollection(hand);
        var chosen = new CardCollection();
        while (chosen.size() < count && !remaining.isEmpty()) {
            var card = choices.one("discard", sa, "Discard unless matching", remaining, false,
                    "unless", List.of(types), "selected_cards", chosen, "count", count);
            chosen.add(card);
            remaining.remove(card);
            if (card.isValid(types, sa.getActivatingPlayer(), sa.getHostCard(), sa)) break;
        }
        return chosen;
    }

    @Override
    public CardCollectionView chooseCardsToRevealFromHand(int min, int max, CardCollectionView cards) {
        return new CardCollection(choices.select("reveal", null, "Reveal from hand", cards, min, max, false));
    }

    @Override
    public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destination, SpellAbility sa) {
        if (cards.size() < 2) return cards;
        var order = selectShown("order", sa, "Order cards", cards, cards.size(), cards.size(), false, null,
                "destination", destination, "nearest_top_first", orderedMoveToTopOfLibrary(destination, sa));
        if (destination.isDeck()) Collections.reverse(order);
        return new CardCollection(order);
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection cards) {
        return arrange(cards, false);
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection cards) {
        return arrange(cards, true);
    }

    private ImmutablePair<CardCollection, CardCollection> arrange(CardCollection cards, boolean surveil) {
        int start = choices.disclosed.size();
        tempShowCards(cards);
        var remaining = new CardCollection(cards);
        var top = new CardCollection();
        var moved = new CardCollection();
        try {
            while (!remaining.isEmpty()) {
                var menu = new ArrayList<Map<String, Object>>();
                for (var card : remaining) {
                    menu.add(row("top", "reference", card));
                    menu.add(row(surveil ? "graveyard" : "bottom", "reference", card));
                }
                var answer = menu.get(choices.pick(surveil ? "surveil" : "scry", null,
                        "Choose destination and order", menu, "looked_at", cards, "top", top, "moved", moved));
                var card = (Card) answer.get("reference");
                remaining.remove(card);
                if ("top".equals(answer.get("kind"))) top.add(card);
                else moved.add(card);
            }
            choices.reader.knowledge().arranged(CardView.getCollection(top), CardView.getCollection(moved), surveil);
            return ImmutablePair.of(top, moved);
        } finally {
            choices.disclosed.subList(start, choices.disclosed.size()).clear();
        }
    }

    @Override
    public boolean willPutCardOnTop(Card card) {
        choices.disclosed.add(card.getView());
        try {
            boolean top = choices.pick("top_bottom", null, "Place in library",
                    List.of(row("top"), row("bottom")), "card", card) == 0;
            var shown = List.of(card.getView());
            choices.reader.knowledge().arranged(top ? shown : List.of(), top ? List.of() : shown, false);
            return top;
        } finally {
            choices.disclosed.remove(choices.disclosed.size() - 1);
        }
    }

    @Override
    public boolean chooseCardsPile(SpellAbility sa, CardCollectionView first, CardCollectionView second, String faceDown) {
        int start = choices.disclosed.size();
        var a = row("pile", "size", first.size());
        var b = row("pile", "size", second.size());
        if (faceDown.equals("False")) {
            tempShowCards(first);
            a.put("cards", first);
        }
        if (!faceDown.equals("True")) {
            tempShowCards(second);
            b.put("cards", second);
        }
        try {
            return choices.pick("pile", sa, "Choose a pile", List.of(a, b)) == 0;
        } finally {
            choices.disclosed.subList(start, choices.disclosed.size()).clear();
        }
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
                                 Card card, Map<String, Object> params) {
        if (card != null) choices.disclosed.add(card.getView());
        try {
            boolean answer = choices.confirm("confirm", sa, message, "mode", mode, "labels", options, "card", card);
            // Explore reveals the top card. Declining the graveyard leaves it in place
            // without a zone event, unlike the moves after scry and surveil.
            if (card != null && sa != null && sa.getApi() == ApiType.Explore && card.getOwner() == player) {
                if (answer) choices.reader.knowledge().arranged(List.of(), List.of(card.getView()), true);
                else choices.reader.knowledge().keptOnTop(card.getView());
            }
            return answer;
        } finally {
            if (card != null) choices.disclosed.remove(choices.disclosed.size() - 1);
        }
    }

    @Override
    public boolean confirmBidAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, int bid, Player winner) {
        return choices.confirm("bid", sa, message, "mode", mode, "bid", bid, "winner", winner);
    }

    @Override
    public boolean confirmReplacementEffect(ReplacementEffect effect, SpellAbility sa, GameEntity affected, String prompt) {
        return choices.confirm("confirm_replacement", sa, prompt, "source", effect.getHostCard(), "affected", affected);
    }

    @Override
    public boolean confirmStaticApplication(Card host, PlayerActionConfirmMode mode, String message, String logic) {
        return combatChoices.confirmStaticApplication(host, mode, message);
    }

    @Override
    public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> effects) {
        return choices.one("replacement", null, "Apply replacement first", effects, false);
    }

    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> effects) {
        return choices.one("static", null, "Apply first", effects, false);
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        return chosenNumber(sa, min >= max ? min : choices.number("number", sa, title, min, max, false));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, List<Integer> values, Player related) {
        return chosenNumber(sa, choices.one("number", sa, title, values, false, "related", related));
    }

    private int chosenNumber(SpellAbility sa, int answer) {
        if (sa != null && sa.hasParam("KeepSecret")) {
            choices.reader.knowledge().rememberChoice(sa.getHostCard(), "number", answer);
        }
        return answer;
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kind, Boolean defaultChoice) {
        String[] labels = kind.name().split("Or", 2);
        return choices.pick("binary", sa, question, List.of(row("choice", "value", labels[0]),
                row("choice", "value", labels[1])), "type", kind) == 0;
    }

    @Override
    public boolean chooseFlipResult(SpellAbility sa, Player flipper, boolean call) {
        return choices.pick("coin", sa, "Choose result", List.of(row(call ? "heads" : "win"),
                row(call ? "tails" : "lose")), "flipper", flipper) == 0;
    }

    @Override
    public byte chooseColor(String prompt, SpellAbility sa, ColorSet colors) {
        if (colors.isColorless()) return 0;
        return choices.one("color", sa, prompt, colors.getOrderedColors(), false).getColorMask();
    }

    @Override
    public byte chooseColorAllowColorless(String prompt, Card card, ColorSet colors) {
        var options = new ArrayList<>(colors.getOrderedColors());
        if (!options.contains(MagicColor.Color.COLORLESS)) options.add(MagicColor.Color.COLORLESS);
        return choices.one("color", null, prompt, options, false, "source", card).getColorMask();
    }

    @Override
    public ColorSet chooseColors(String prompt, SpellAbility sa, int min, int max, ColorSet colors) {
        return ColorSet.fromEnums(choices.select("colors", sa, prompt, colors.getOrderedColors(), min, max, false));
    }

    @Override
    public String chooseSomeType(String kind, SpellAbility sa, Collection<String> types, boolean optional) {
        String answer = choices.one("type", sa, kind, types, optional);
        if (answer != null && sa != null && sa.hasParam("Secretly")) {
            choices.reader.knowledge().rememberChoice(sa.getHostCard(), "type", answer);
        }
        return answer;
    }

    @Override
    public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt,
                                          Map<String, Object> params) {
        return choices.one("counter", sa, prompt, options, false);
    }

    @Override
    public String chooseKeywordForPump(List<String> options, SpellAbility sa, String prompt, Card target) {
        return choices.one("keyword", sa, prompt, options, false, "target", target);
    }

    @Override
    public String chooseProtectionType(SpellAbility sa, List<String> options) {
        return choices.one("protection", sa, "Choose protection", options, false);
    }

    @Override
    public ICardFace chooseSingleCardFace(SpellAbility sa, String prompt, Predicate<ICardFace> filter, String name) {
        var data = StaticData.instance();
        data.ensureAllCardsLoaded();
        var faces = data.getCommonCards().streamAllFaces().filter(filter).sorted(Comparator.comparing(ICardFace::getName)).toList();
        return chooseSingleCardFace(sa, faces, prompt);
    }

    @Override
    public ICardFace chooseSingleCardFace(SpellAbility sa, List<ICardFace> options, String prompt) {
        return choices.one("card_name", sa, prompt, options, false);
    }

    @Override
    public String chooseCardName(SpellAbility sa, Predicate<ICardFace> filter, String valid, String prompt) {
        while (true) {
            var face = chooseSingleCardFace(sa, prompt, filter, sa.getHostCard().getName());
            if (face == null) return "";
            var paper = StaticData.instance().getCommonCards().getCard(face.getName());
            var card = Card.fromPaperCard(paper, player);
            CardUtil.turnToRightFace(face.getName(), card);
            if (card.isValid(valid.split(","), sa.getHostCard().getController(), sa.getHostCard(), sa)) {
                return face.getName();
            }
        }
    }

    @Override
    public String chooseCardName(SpellAbility sa, List<ICardFace> faces, String prompt) {
        var face = chooseSingleCardFace(sa, faces, prompt);
        return face == null ? "" : face.getName();
    }

    @Override
    public CardState chooseSingleCardState(SpellAbility sa, List<CardState> states, String prompt,
                                           Map<String, Object> params) {
        return choices.one("face", sa, prompt, states, false);
    }

    @Override
    public Object vote(SpellAbility sa, String prompt, List<Object> options, ListMultimap<Object, Player> votes,
                       Player voter, boolean optional) {
        var rows = new ArrayList<Map<String, Object>>();
        for (var option : options) {
            var row = Choices.option(option);
            if (!sa.hasParam("Secretly")) row.put("votes", votes.get(option));
            rows.add(row);
        }
        if (optional) rows.add(row("cancel"));
        int index = choices.pick("vote", sa, prompt, rows, "voter", voter);
        return index == options.size() ? null : options.get(index);
    }

    @Override public PlanarDice choosePDRollToIgnore(List<PlanarDice> rolls) {
        return choices.one("ignore_roll", null, "Ignore a planar die", rolls, false);
    }

    @Override public Integer chooseRollToIgnore(List<Integer> rolls) {
        return choices.one("ignore_roll", null, "Ignore a roll", rolls, false);
    }

    @Override public List<Integer> chooseDiceToReroll(List<Integer> rolls) {
        return choices.select("reroll", null, "Choose dice to reroll", rolls, 0, rolls.size(), false);
    }

    @Override public Integer chooseRollToModify(List<Integer> rolls) {
        return choices.one("modify_roll", null, "Modify a roll", rolls, true);
    }

    @Override public RollDiceEffect.DieRollResult chooseRollToSwap(List<RollDiceEffect.DieRollResult> rolls) {
        return choices.one("swap_roll", null, "Swap a roll", rolls, true);
    }

    @Override
    public String chooseRollSwapValue(List<String> swaps, Integer current, int power, int toughness) {
        return choices.one("swap_value", null, "Swap with roll", swaps, true,
                "current", current, "power", power, "toughness", toughness);
    }

    @Override public String chooseSector(Card card, String logic, List<String> options) {
        return choices.one("sector", null, "Choose a sector", options, false, "source", card);
    }

    @Override public int chooseSprocket(Card card, List<Integer> options) {
        return choices.one("sprocket", null, "Choose a sprocket", options, false, "source", card,
                "next", player.getCrankCounter() % 3 + 1);
    }

    @Override public List<Card> chooseContraptionsToCrank(List<Card> options) {
        return choices.select("crank", null, "Choose contraptions", options, 0, options.size(), false);
    }

    @Override public Sticker chooseSticker(List<Sticker> options, Card target, SpellAbility sa, boolean optional) {
        return choices.one("sticker", sa, "Choose a sticker", options, optional, "target", target);
    }

    @Override public int chooseStickerNamePosition(Sticker sticker, Card target) {
        if (target.getName().isBlank() || target.stickerWouldFillBlank()) return 0;
        return choices.number("sticker_position", null, sticker.getWord(), 0, target.getName().split(" ").length,
                false, "target", target);
    }

    @Override public Card chooseCardToKeepStickers(CardCollectionView options) {
        return choices.one("keep_stickers", null, "Keep stickers on", options, false);
    }

    // These are notifications to the desktop UI, not actions.
    @Override public void autoPassCancel() { }
    @Override public void awaitNextInput() { }
    @Override public void cancelAwaitNextInput() { }

    @Override public void revealUnsupported(Map<Player, List<PaperCard>> cards) {
        // Match includes both players even when it did not remove a card.
        if (cards.values().stream().anyMatch(removed -> removed != null && !removed.isEmpty())) {
            throw new IllegalStateException("Unsupported cards removed from a Constructed deck");
        }
    }

    @Override public void revealAISkipCards(String message, Map<Player, Map<DeckSection, List<? extends PaperCard>>> cards) {
        // A warning about the opponent's AI would disclose its deck.
    }

    @Override public List<PaperCard> sideboard(Deck deck, GameType type, String message) {
        throw new IllegalStateException("Unsupported Forge choice: sideboarding in single-game duel");
    }

    @Override public List<PaperCard> chooseCardsYouWonToAddToDeck(List<PaperCard> cards) {
        throw new IllegalStateException("Unsupported Forge choice: ante winnings");
    }

    @Override public void revealAnte(String message, Multimap<Player, PaperCard> cards) {
        throw new IllegalStateException("Unsupported Forge choice: ante");
    }
}
