package forge.rl;

import com.google.common.collect.Iterables;
import com.google.common.collect.Multiset;
import com.google.common.primitives.Ints;
import forge.card.CardStateName;
import forge.card.CardTypeView;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.staticability.StaticAbilityMustAttack;
import forge.game.staticability.StaticAbilityMustBlock;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetChoices;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Detached current observations for one player in an ordinary duel.
 * Call snapshot only at a stable game boundary on the game-owning thread.
 * Current objects and information disclosed earlier are reported separately.
 * IDs belong to one snapshot; they do not track hidden cards through shuffles.
 * The observation omits the event log and the private delayed-trigger registry.
 */
public final class GameStateReader {
    private static final ZoneType[] ZONES = {ZoneType.Hand, ZoneType.Library,
            ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile,
            ZoneType.Command, ZoneType.Stack, ZoneType.Sideboard};
    private final Game game;
    private final Player observer;
    private final ObservedKnowledge knowledge;
    private final Map<Player, String> playerIds = new IdentityHashMap<>();
    private final Map<Card, String> cardIds = new IdentityHashMap<>();
    private final Map<Card, String> knownCardIds = new IdentityHashMap<>();
    private final Map<SpellAbilityStackInstance, String> stackIds = new IdentityHashMap<>();

    public GameStateReader(final Game game, final Player observer) {
        this.game = Objects.requireNonNull(game, "game");
        this.observer = Objects.requireNonNull(observer, "observer");
        knowledge = new ObservedKnowledge(game, observer);
    }

    ObservedKnowledge knowledge() {
        return knowledge;
    }

    public Map<String, Object> snapshot() {
        return snapshot(Set.of());
    }

    /** A search or a look effect can disclose cards for this prompt only. */
    Map<String, Object> snapshot(Collection<CardView> disclosed) {
        resetSnapshotReferences();

        List<Card> visibleCards = new ArrayList<>();
        List<Map<String, Object>> zones = new ArrayList<>();
        for (Player player : game.getRegisteredPlayers()) {
            collectZones(player, zones, visibleCards, disclosed);
        }

        // Stack targets can refer to other entries, so assign all IDs before reading them.
        int stackIndex = 0;
        for (SpellAbilityStackInstance item : game.getStack()) {
            stackIds.put(item, "s" + stackIndex++);
        }

        List<Map<String, Object>> cards = new ArrayList<>();
        for (Card card : visibleCards) {
            cards.add(readCard(card));
        }

        List<Map<String, Object>> players = new ArrayList<>();
        for (Player player : game.getRegisteredPlayers()) {
            players.add(readPlayer(player));
        }
        return data("version", 3, "scope", "current_observation", "id_scope", "snapshot",
                "observer", playerIds.get(observer), "game", readGame(), "players", players,
                "zones", zones, "cards", cards, "card_links", readCardLinks(visibleCards), "stack", readStack(), "combat", readCombat(),
                "knowledge", knowledge.rows(visibleCards, playerIds),
                "private_choices", knowledge.privateChoices(visibleCards, knownCardIds),
                "history", readHistory(), "effects", readEffects(visibleCards),
                "coverage", data("remembered_cards", true, "complete_history", false,
                        "pending_delayed_effects", false, "complete_effect_durations", false));
    }

    /** Read once the native game loop returns, using the original registration order for seats. */
    public static Map<String, Object> terminalOutcome(final Game game) {
        var outcome = game.getOutcome();
        if (!game.isGameOver() || outcome == null) {
            throw new IllegalStateException("Native game returned without a terminal outcome");
        }
        var players = game.getRegisteredPlayers();
        List<Integer> winners = new ArrayList<>();
        for (int seat = 0; seat < players.size(); seat++) {
            if (outcome.isWinner(players.get(seat).getRegisteredPlayer())) {
                winners.add(seat);
            }
        }
        return data("draw", outcome.isDraw(), "winner_seats", winners,
                "reason", outcome.getWinCondition().toString(), "turns", outcome.getLastTurnNumber(),
                "details", outcome.getOutcomeStrings());
    }

    private void resetSnapshotReferences() {
        // Controllers are constructed before Forge finishes registering players.
        playerIds.clear();
        if (game.getRegisteredPlayers().size() != 2) {
            throw new IllegalArgumentException("State reader requires an ordinary duel");
        }
        int seat = 0;
        for (Player player : game.getRegisteredPlayers()) {
            playerIds.put(player, "p" + seat++);
        }
        if (!playerIds.containsKey(observer)) {
            throw new IllegalArgumentException("Observer must belong to this game");
        }
        cardIds.clear();
        knownCardIds.clear();
        stackIds.clear();
    }

    private boolean canSee(Card card) {
        // In a headless match the PlayerView opponent list can be empty, including at the toss.
        // Never infer that the other seat's sideboard is public from that list.
        if (card.isInZone(ZoneType.Sideboard) && card.getOwner() != observer) {
            return card.getView().mayPlayerLook(observer.getView());
        }
        return card.getView().canBeShownTo(observer.getView());
    }

    boolean canIdentify(Card card) {
        return card.getRenderForUI() && canSee(card) && card.getView().canFaceDownBeShownTo(observer.getView());
    }

    String reference(Object object) {
        if (object instanceof SpellAbilityStackInstance) return stackIds.get(object);
        if (object instanceof SpellAbility spell) {
            return stackIds.get(game.getStack().getInstanceMatchingSpellAbilityID(spell));
        }
        if (object instanceof Card card && !cardIds.containsKey(card)) {
            // Mana and triggers may refer to last known information. Never link across zone changes.
            for (var entry : cardIds.entrySet()) {
                if (card.equalsWithGameTimestamp(entry.getKey())) return entry.getValue();
            }
            return null;
        }
        return entityReference((GameEntity) object);
    }

    Map<String, Object> abilityContext(SpellAbility ability) {
        var root = ability.getRootAbility();
        var source = root.getHostCard();
        var targets = new ArrayList<Map<String, Object>>();
        for (var group : root.getAllTargetChoices()) addTargets(group, targets);
        var context = data("source", reference(source), "controller", playerIds.get(root.getActivatingPlayer()),
                "x", root.getXManaCostPaid(), "targets", targets);
        // Simultaneous instances of the same trigger may refer to different objects.
        // Resolve only public references, never serialize the native trigger map.
        var triggering = new LinkedHashMap<String, Object>();
        root.getTriggeringObjects().forEach((key, value) -> {
            if (value instanceof GameEntity || value instanceof SpellAbility || value instanceof SpellAbilityStackInstance) {
                String id = reference(value);
                if (id != null) triggering.put(key.name(), id);
            } else if ((key == AbilityKey.DamageAmount || key == AbilityKey.LifeAmount) && value instanceof Integer) {
                triggering.put(key.name(), value);
            }
        });
        if (!triggering.isEmpty()) context.put("triggering", triggering);
        if (source != null && canIdentify(source)) {
            context.put("description", root.isWrapper() ? root.getTrigger().toString() : root.toUnsuppressedString());
            var costs = new ArrayList<String>();
            root.getOptionalCosts().forEach(cost -> costs.add(cost.name()));
            context.put("optional_costs", costs);
            if (ability != root) context.put("part", ability.getDescription());
        }
        return context;
    }

    private Map<String, Object> readGame() {
        var phaseHandler = game.getPhaseHandler();
        int turn = phaseHandler.getTurn();
        var phase = phaseHandler.getPhase();
        return data("turn", turn == 0 ? null : turn,
                "phase", phase == null ? null : phase.name(),
                "active_player", playerIds.get(phaseHandler.getPlayerTurn()),
                "starting_player", playerIds.get(game.getStartingPlayer()),
                "priority_player", playerIds.get(phaseHandler.getPriorityPlayer()),
                "day_night", readDayNight(), "outcome", readOutcome());
    }

    private String readOutcome() {
        if (!game.isGameOver() || game.getOutcome() == null) {
            return "ongoing";
        }
        if (game.getOutcome().isDraw()) {
            return "draw";
        }
        return game.getOutcome().isWinner(observer.getRegisteredPlayer()) ? "win" : "loss";
    }

    private String readDayNight() {
        if (game.isDay()) {
            return "day";
        }
        return game.isNight() ? "night" : "neither";
    }

    private Map<String, Object> readPlayer(final Player player) {
        Map<String, Object> mana = new LinkedHashMap<>();
        for (byte type : ManaAtom.MANATYPES) {
            mana.put(MagicColor.toLongString(type), player.getManaPool().getAmountOfColor(type));
        }
        return data("id", playerIds.get(player), "seat", game.getRegisteredPlayers().indexOf(player),
                "life", player.getLife(), "counters", counters(player), "mana_pool", mana,
                "extra_turns", game.getPhaseHandler().getExtraTurnForPlayer(player),
                "commander_casts", player.getCommanders().stream().mapToInt(player::getCommanderCast).sum(),
                "starting_life", player.getStartingLife(), "mulligans", player.getStats().getMulliganCount(),
                "monarch", player.isMonarch(), "initiative", player.hasInitiative(),
                "city_blessing", player.hasBlessing(), "speed", player.getSpeed(),
                "ring_tempts", player.getNumRingTemptedYou(), "completed_dungeons", player.getCompletedDungeons().size(),
                "max_hand_size", player.isUnlimitedHandSize() ? null : player.getMaxHandSize(),
                "unlimited_hand_size", player.isUnlimitedHandSize(),
                "lands_played_this_turn", player.getLandsPlayedThisTurn(),
                "max_land_plays", player.getMaxLandPlaysInfinite() ? null : player.getMaxLandPlays(),
                "unlimited_land_plays", player.getMaxLandPlaysInfinite(),
                "spells_cast_this_turn", player.getSpellsCastThisTurn());
    }

    private void collectZones(final Player player, final List<Map<String, Object>> zones,
                              final List<Card> visibleCards, Collection<CardView> disclosed) {
        for (ZoneType zone : ZONES) {
            List<Card> shown = new ArrayList<>();
            int count = 0;
            for (Card card : player.getCardsIn(zone, false)) {
                // PlayerView omits internal effects from the zone itself, including its count.
                if (!card.getRenderForUI()) continue;
                count++;
                if (canSee(card) || disclosed.contains(card.getView())) {
                    shown.add(card);
                }
            }
            // A visibility grant does not by itself authorize library positions.
            if (zone == ZoneType.Library) {
                shown.sort(Comparator.comparingInt(Card::getId));
            }
            List<String> references = new ArrayList<>();
            for (Card card : shown) {
                if (!cardIds.containsKey(card)) {
                    cardIds.put(card, "c" + cardIds.size());
                    visibleCards.add(card);
                }
                references.add(cardIds.get(card));
            }
            zones.add(data("owner", playerIds.get(player), "zone", zone.name().toLowerCase(Locale.ROOT),
                    "count", count, "unknown_count", count - shown.size(), "cards", references));
        }
    }

    private Map<String, Object> readCard(final Card card) {
        CardView view = card.getView();
        boolean known = view.canFaceDownBeShownTo(observer.getView());
        if (known) {
            knownCardIds.put(card, cardIds.get(card));
        }
        CardView.CardStateView current = view.getCurrentState();
        Map<String, Object> knownFace = readKnownFace(card, known);
        String name = known ? current.getName() : null;
        if (knownFace != null) {
            name = (String) knownFace.get("name");
        }
        ZoneType zone = card.getZone().getZoneType();
        boolean onBattlefield = zone == ZoneType.Battlefield;
        boolean hasCharacteristics = !card.isFaceDown() || onBattlefield || zone == ZoneType.Stack;
        Player controller = onBattlefield || zone == ZoneType.Stack ? card.getController() : null;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", cardIds.get(card));
        result.put("zone", zone.name().toLowerCase(Locale.ROOT));
        result.put("owner", playerIds.get(card.getOwner()));
        result.put("controller", playerIds.get(controller));
        result.put("name", name);
        result.put("face_down", card.isFaceDown());
        result.put("identity_known", known);
        result.put("known_face", knownFace);
        if (known && card.isDoubleFaced()) {
            var back = card.getRules().getSplitType().getChangedStateName();
            var visibleFace = card.isFaceDown() ? card.getFaceupCardStateName() : card.getCurrentStateName();
            var other = card.getOriginalState(visibleFace == back ? CardStateName.Original : back);
            if (other != null) {
                result.put("alternate_face", data("name", other.getName(), "oracle_text", other.getOracleText()));
            }
        }
        result.put("types", hasCharacteristics ? types(card.getType()) : List.of());
        result.put("colors", hasCharacteristics ? colors(card.getColor()) : List.of());
        result.put("mana_cost", known && !current.getManaCost().isNoCost() ? current.getManaCost().toString() : null);
        result.put("mana_value", hasCharacteristics ? card.getCMC() : null);
        result.put("copiable", hasCharacteristics ? readCopiable(card) : null);
        result.put("power", hasCharacteristics && card.isCreature() ? card.getNetPower() : null);
        result.put("toughness", hasCharacteristics && card.isCreature() ? card.getNetToughness() : null);
        result.put("tapped", onBattlefield ? card.isTapped() : null);
        result.put("phased_out", onBattlefield ? card.isPhasedOut() : null);
        result.put("damage", onBattlefield ? card.getDamage() : null);
        result.put("counters", counters(card));
        result.put("summoning_sick", onBattlefield ? card.isSick() : null);
        result.put("ability_activations_this_turn", card.getAbilityActivatedThisTurn().values().stream()
                .mapToInt(Multiset::size).sum());
        result.put("planeswalker_ability_activations_this_turn", card.getPlaneswalkerAbilityActivated());
        result.put("regeneration_shields", card.getShieldCount());
        if (card.isCommander()) {
            var seats = game.getRegisteredPlayers();
            var opponent = seats.get(0) == observer ? seats.get(1) : seats.get(0);
            result.put("commander_casts", card.getOwner().getCommanderCast(card));
            result.put("commander_damage_to_observer", observer.getCommanderDamage(card));
            result.put("commander_damage_to_opponent", opponent.getCommanderDamage(card));
        }
        result.put("class_level", card.isClassCard() ? card.getClassLevel() : null);
        result.put("status", readStatus(card));
        result.put("choices", known ? readChoices(card) : List.of());
        result.put("keywords", hasCharacteristics ? keywords(card.getUnhiddenKeywords()) : List.of());
        result.put("rules_text", known ? current.getAbilityText() : null);

        Object oracleText = null;
        if (known) {
            oracleText = knownFace == null ? current.getOracleText() : knownFace.get("oracle_text");
        }
        result.put("oracle_text", oracleText);
        result.put("attached_to", entityReference(card.getEntityAttachedTo()));
        return result;
    }

    private Map<String, Object> readCopiable(final Card card) {
        // Forge's current CardState already incorporates copy effects and the face-down face.
        var face = card.getCurrentState();
        boolean hasPT = face.getType().isCreature() || face.hasPrintedPT();
        var result = data("mana_value", face.getManaCost().getCMC(), "types", types(face.getType()),
                "colors", colors(face.getColor()), "keywords", keywords(face.getIntrinsicKeywords()));
        putCopiableStat(result, "power", hasPT ? card.getBasePowerString() : null, face.getBasePower());
        putCopiableStat(result, "toughness", hasPT ? card.getBaseToughnessString() : null, face.getBaseToughness());
        putCopiableStat(result, "loyalty", face.getBaseLoyalty(), null);
        return result;
    }

    private static void putCopiableStat(Map<String, Object> result, String field, String printed, Integer base) {
        Integer number = printed == null ? null : Ints.tryParse(printed);
        // Copy effects can override a numeric P/T while retaining the original printed string.
        if (number != null && base != null) number = base;
        result.put(field, number);
        if (number == null && printed != null && !printed.isEmpty()) {
            result.put(field + "_expression", printed);
            if (base != null) result.put(field + "_numeric_base", base);
        }
    }

    private List<String> types(final CardTypeView type) {
        List<String> result = new ArrayList<>();
        type.getSupertypes().forEach(t -> result.add(t.toString()));
        type.getCoreTypes().forEach(t -> result.add(t.toString()));
        result.addAll(type.getSubtypes());
        return result;
    }

    private List<String> colors(final ColorSet colors) {
        List<String> result = new ArrayList<>();
        for (MagicColor.Color color : MagicColor.Color.values()) {
            if (color.getColorMask() != MagicColor.COLORLESS && colors.hasAnyColor(color.getColorMask())) {
                result.add(color.name().toLowerCase(Locale.ROOT));
            }
        }
        return result;
    }

    private List<String> keywords(final Iterable<KeywordInterface> keywords) {
        List<String> result = new ArrayList<>();
        for (var keyword : keywords) {
            if (keyword.getKeyword() != Keyword.UNDEFINED) result.add(keyword.getOriginal());
        }
        return result;
    }

    private List<String> readChoices(final Card card) {
        // The view omits choices kept secret by Forge, e.g. a secretly chosen number.
        CardView view = card.getView();
        List<String> choices = new ArrayList<>();
        if (!view.getChosenType().isEmpty()) choices.add("chosen type: " + view.getChosenType());
        if (!view.getChosenType2().isEmpty()) choices.add("chosen type: " + view.getChosenType2());
        if (!view.getChosenNumber().isEmpty()) choices.add("chosen number: " + view.getChosenNumber());
        if (!view.getChosenMode().isEmpty()) choices.add("chosen mode: " + view.getChosenMode());
        if (view.getChosenColors() != null) {
            for (String color : view.getChosenColors()) choices.add("chosen color: " + color);
        }
        if (view.getNamedCard() != null && !card.isFaceDown()) {
            for (String name : view.getNamedCard()) choices.add("named card: " + name);
        }
        if (view.getCurrentRoom() != null && !view.getCurrentRoom().isEmpty()) {
            choices.add("dungeon room: " + view.getCurrentRoom());
        }
        if (card.isInPlay() && card.isRoom()) {
            for (var door : card.getLockedRooms()) choices.add("locked door: " + door.name());
        }
        var cast = card.getCastSA();
        if (cast != null) {
            for (var cost : cast.getOptionalCosts()) choices.add("cost paid: " + cost.name());
        }
        return choices;
    }

    private List<Map<String, Object>> readCardLinks(final List<Card> cards) {
        Set<Map<String, Object>> links = new LinkedHashSet<>();
        for (Card card : cards) {
            addLink(links, "paired_with", card, card.getPairedWith());
            addLink(links, "prepared_spell", card, card.getPreparedSpell());
            addLink(links, "exiled_with", card, card.getExiledWith());
            for (Card exiled : Iterables.concat(card.getExiledCards(), card.getUntilLeavesBattlefield(),
                    card.getImprintedCards(), card.getEncodedCards())) {
                addLink(links, "exiled_with", exiled, card);
            }
            addLink(links, "merged_with", card, card.getMergedToCard());
            addLink(links, "merged_with", card, card.getMeldedWith());
            for (Card part : card.getMergedCards()) addLink(links, "merged_with", card, part);
            for (Card crew : card.getCrewedByThisTurn()) addLink(links, "crewed_by", card, crew);
            if (card.getSaddledByThisTurn() != null) {
                for (Card saddler : card.getSaddledByThisTurn()) addLink(links, "saddled_by", card, saddler);
            }
            if (card.isGoaded()) {
                for (Player goader : card.getGoaded()) addLink(links, "goaded_by", card, goader);
            }
            if (knownCardIds.containsKey(card)) {
                var chosenPlayer = card.getView().getChosenPlayer();
                if (chosenPlayer != null) addLink(links, "chosen_player", card, game.getPlayer(chosenPlayer));
                for (Card chosen : card.getChosenCards()) addLink(links, "chosen_card", card, chosen);
            }
        }
        var creatures = cards.stream().filter(c -> c.isInPlay() && c.isCreature() && !c.isPhasedOut()).toList();
        var combat = game.getCombat();
        boolean attacking = combat != null && !combat.getAttackers().isEmpty();
        for (Card attacker : attacking ? combat.getAttackers() : creatures) {
            for (Card blocker : creatures) {
                if (attacker.getController() == blocker.getController()) continue;
                // Before attacks, M9 used Forge's next-turn blocker check for potential matchups.
                boolean legal = attacking ? CombatUtil.canBlock(attacker, blocker, combat)
                        : CombatUtil.canBlock(attacker, blocker, true);
                if (legal) addLink(links, "can_block", blocker, attacker);
            }
        }
        return List.copyOf(links);
    }

    private void addLink(final Set<Map<String, Object>> links, final String kind,
                         final Card source, final GameEntity target) {
        String to = entityReference(target);
        String from = cardIds.get(source);
        if (from != null && to != null && source != target) {
            links.add(data("kind", kind, "source", from, "target", to));
        }
    }

    private List<String> readStatus(final Card card) {
        List<String> result = new ArrayList<>();
        switch (card.getCurrentStateName()) {
            case Flipped -> result.add("flipped");
            case Backside -> result.add(card.isModal() ? "modal" : "transformed");
            case Meld -> result.add("melded");
        }
        if (card.isInPlay() && card.isCreature() && !card.isPhasedOut()) {
            // Opening-hand actions can invoke the legend rule before Forge starts a phase.
            if (game.getPhaseHandler().getPhase() != null && !CombatUtil.canAttack(card)) result.add("cannot_attack");
            if (!CombatUtil.canBlock(card)) result.add("cannot_block");
            if (card.isGoaded() || !StaticAbilityMustAttack.entitiesMustAttack(card).isEmpty()) result.add("must_attack");
            var combat = game.getCombat();
            boolean mustBlock = StaticAbilityMustBlock.blocksEachCombatIfAble(card)
                    || (combat == null ? !card.getMustBlockCards().isEmpty() : CombatUtil.mustBlockAnAttacker(card, combat, null));
            if (mustBlock) result.add("must_block");
        }
        if (card.isToken()) result.add("token");
        if (card.isCommander()) result.add("commander");
        if (card.isMonstrous()) result.add("monstrous");
        if (card.isRenowned()) result.add("renowned");
        if (card.isSuspected()) result.add("suspected");
        if (card.isGoaded()) result.add("goaded");
        if (card.isRingBearer()) result.add("ring_bearer");
        if (card.isSolved()) result.add("solved");
        if (card.isSaddled()) result.add("saddled");
        if (card.getTimesCrewedThisTurn() > 0) result.add("crewed");
        if (card.isInPlay() && card.isUnearthed()) result.add("unearthed");
        if (card.isManifested()) result.add("manifested");
        if (card.isCloaked()) result.add("cloaked");
        return result;
    }

    private Map<String, Object> readKnownFace(final Card card, final boolean known) {
        if (!card.isFaceDown() || !known) {
            return null;
        }
        CardView.CardStateView face = card.getState(card.getFaceupCardStateName()).getView();
        return data("name", face.getName(),
                "mana_cost", face.getManaCost().isNoCost() ? null : face.getManaCost().toString(),
                "rules_text", face.getAbilityText(), "oracle_text", face.getOracleText());
    }

    private List<Map<String, Object>> readStack() {
        List<Map<String, Object>> result = new ArrayList<>();
        int position = 0;
        for (SpellAbilityStackInstance item : game.getStack()) {
            List<Map<String, Object>> targets = new ArrayList<>();
            for (SpellAbilityStackInstance part = item; part != null; part = part.getSubInstance()) {
                addTargets(part.getTargetChoices(), targets);
            }
            Card source = item.getSourceCard();
            SpellAbility ability = item.getSpellAbility();
            boolean knownSource = knownCardIds.containsKey(source);
            // MagicStack copies activated abilities and keeps the original on the copy.
            int slot = knownSource ? source.getSpellAbilities().indexOf(
                    Objects.requireNonNullElse(ability.getOriginalAbility(), ability)) : -1;
            result.add(data("id", stackIds.get(item), "position", position++,
                    "source", cardIds.get(source), "controller", playerIds.get(item.getActivatingPlayer()),
                    "kind", stackKind(item), "slot", slot, "x_paid", ability.getXManaCostPaid(), "display_text", item.getView().getText(),
                    "description", knownSource ? ability.getDescription() : null,
                    "targets", targets));
        }
        return result;
    }

    private String stackKind(final SpellAbilityStackInstance item) {
        if (item.isSpell()) {
            return "spell";
        }
        return item.isTrigger() ? "triggered_ability" : "activated_ability";
    }

    private void addTargets(final TargetChoices choices, final List<Map<String, Object>> result) {
        for (var target : choices) {
            Map<String, Object> entry;
            if (target instanceof Card card) {
                entry = data("kind", "card", "reference", cardIds.get(card));
            } else if (target instanceof Player player) {
                entry = data("kind", "player", "reference", playerIds.get(player));
            } else if (target instanceof SpellAbility spell) {
                var item = game.getStack().getInstanceMatchingSpellAbilityID(spell);
                entry = data("kind", "stack", "reference", stackIds.get(item));
            } else {
                continue;
            }
            var divided = choices.getDividedValue(target);
            if (divided != null) entry.put("divided_amount", divided);
            result.add(entry);
        }
    }

    private List<Map<String, Object>> readCombat() {
        List<Map<String, Object>> result = new ArrayList<>();
        Combat combat = game.getCombat();
        if (combat == null) {
            return result;
        }
        for (Card attacker : combat.getAttackers()) {
            List<String> blockers = new ArrayList<>();
            for (Card blocker : combat.getBlockers(attacker)) {
                blockers.add(cardIds.get(blocker));
            }
            result.add(data("attacker", cardIds.get(attacker),
                    "defender", entityReference(combat.getDefenderByAttacker(attacker)),
                    "blocked", combat.isBlocked(attacker), "blockers", blockers));
        }
        return result;
    }

    static Map<String, Object> manaProperties(Mana mana) {
        var properties = data("snow", mana.isSnow(), "restricted", mana.isRestricted(),
                "persistent", mana.isPersistentMana(), "combat", mana.isCombatMana());
        var part = mana.getManaAbility();
        if (part != null) {
            if (mana.isRestricted()) {
                properties.put("restriction", part.getManaRestrictions());
                properties.put("extra_restriction", part.getExtraManaRestriction());
            }
            if (part.getKeywords() != null) {
                properties.put("keywords", part.getKeywords());
                properties.put("keyword_type", part.getAddsKeywordsType());
                properties.put("until", part.getAddsKeywordsUntil());
            }
            if (part.isCannotCounterPaidWith()) properties.put("uncounterable", true);
            if (mana.addsCounters(null)) properties.put("adds_counters", true);
            if (mana.triggersWhenSpent()) properties.put("triggers_when_spent", true);
        }
        return properties;
    }

    private List<Map<String, Object>> readEffects(List<Card> visibleCards) {
        List<Map<String, Object>> effects = new ArrayList<>();
        for (Card card : visibleCards) {
            if (!card.isInZone(ZoneType.Command) || !card.isImmutable() || !knownCardIds.containsKey(card)) continue;
            var origin = card.getEffectSourceAbility();
            var source = card.getEffectSource();
            var remembered = new LinkedHashSet<String>();
            for (Object target : card.getRemembered()) {
                if (target instanceof GameEntity entity && entityReference(entity) != null) {
                    remembered.add(entityReference(entity));
                }
            }
            effects.add(data("kind", "command", "card", cardIds.get(card), "source", knownCardIds.get(source),
                    "controller", playerIds.get(card.getController()), "remembered", List.copyOf(remembered),
                    "duration", origin != null && (source == null || knownCardIds.containsKey(source))
                            ? origin.getParam("Duration") : null,
                    "text", card.getView().getCurrentState().getAbilityText()));
        }
        for (var item : game.getStack()) {
            if (item.getSubInstance() == null) continue;
            int order = 0;
            for (var part = item; part != null; part = part.getSubInstance()) {
                var targets = new ArrayList<Map<String, Object>>();
                addTargets(part.getTargetChoices(), targets);
                effects.add(data("kind", "stack_part", "parent", stackIds.get(item), "order", order++,
                        "controller", playerIds.get(item.getActivatingPlayer()), "targets", targets,
                        "text", part.getView().getText()));
            }
        }
        for (Player player : game.getRegisteredPlayers()) {
            for (var mana : player.getManaPool()) {
                var part = mana.getManaAbility();
                if (!mana.isSnow() && !mana.isRestricted() && !mana.isPersistentMana() && !mana.isCombatMana()
                        && !mana.triggersWhenSpent() && !mana.addsCounters(null) && !mana.addsKeywords(null)
                        && (part == null || !part.isCannotCounterPaidWith())) continue;
                var effect = data("kind", "mana", "source", reference(mana.getSourceCard()),
                        "controller", playerIds.get(player), "color", MagicColor.toLongString(mana.getColor()));
                effect.putAll(manaProperties(mana));
                effects.add(effect);
            }
        }
        return effects;
    }

    private Map<String, Object> readHistory() {
        List<Map<String, Object>> players = new ArrayList<>();
        for (Player player : game.getRegisteredPlayers()) {
            var entered = player.getZone(ZoneType.Battlefield).getCardsAddedThisTurn(null);
            var died = player.getZone(ZoneType.Graveyard).getCardsAddedThisTurn(ZoneType.Battlefield);
            players.add(data("player", playerIds.get(player),
                    "attacked_creatures", player.getCreaturesAttackedThisTurn().size(),
                    "attacked_players", Iterables.size(player.getAttackedPlayersMyTurn()),
                    "attacked_players_last_turn", player.getAttackedPlayersMyLastTurn().size(),
                    "cards_discarded", player.getDiscardedThisTurn().size(),
                    "cards_drawn", player.getNumDrawnThisTurn(), "cards_drawn_last_turn", player.getNumDrawnLastTurn(),
                    "combat_damage_dealt_to_players", damageToPlayers(player, true),
                    "counters_added", game.getCounterAddedThisTurn(null, "You", "Card", null, player, null),
                    "creatures_died", died.stream().filter(Card::isCreature).count(),
                    "crimes_committed", player.getCommittedCrimeThisTurn(), "damage_dealt_to_players", damageToPlayers(player, null),
                    "descended", player.getDescended(), "explored", player.getNumExploredThisTurn(),
                    "foretold", player.getNumForetoldThisTurn(), "investigated", player.getInvestigateNumThisTurn(),
                    "lands_entered", entered.stream().filter(Card::isLand).count(),
                    "lands_played", player.getLandsPlayedThisTurn(), "lands_played_last_turn", player.getLandsPlayedMyLastTurn(),
                    "life_gained", player.getLifeGainedThisTurn(), "life_gained_times", player.getLifeGainedTimesThisTurn(),
                    "life_lost", player.getLifeLostThisTurn(), "life_lost_last_turn", player.getLifeLostLastTurn(),
                    "mana_spent_on_spells", player.getExpentThisTurn(), "permanents_entered", entered.size(),
                    "permanents_left_battlefield", game.getLeftBattlefieldThisTurn().stream()
                            .filter(card -> card.getController() == player).count(),
                    "permanents_sacrificed", player.getSacrificedThisTurn().size(),
                    "spells_cast", player.getSpellsCastThisTurn(), "spells_cast_last_turn", player.getSpellsCastLastTurn(),
                    "spells_cast_this_game", player.getSpellsCastThisGame(), "surveilled", player.getSurveilThisTurn(),
                    "tokens_created", player.getNumTokenCreatedThisTurn(), "ventured", player.getVenturedThisTurn()));
        }
        return data("scope", "native_turn_counters", "players", players);
    }

    private int damageToPlayers(final Player player, final Boolean combat) {
        return game.getDamageDoneThisTurn(combat, false, "Card.YouCtrl", "Player", null, player, null)
                .stream().mapToInt(Integer::intValue).sum();
    }

    private String entityReference(final GameEntity entity) {
        if (entity instanceof Player) {
            return playerIds.get(entity);
        }
        if (entity instanceof Card) {
            return cardIds.get(entity);
        }
        return null;
    }

    private Map<String, Object> counters(final GameEntity entity) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (Multiset.Entry<forge.game.card.CounterType> entry : entity.getCounters().entrySet()) {
            values.put(entry.getElement().toString(), entry.getCount());
        }
        return values;
    }

    private static Map<String, Object> data(final Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) {
            result.put((String) entries[index], entries[index + 1]);
        }
        return result;
    }
}
