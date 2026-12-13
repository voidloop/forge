package forge.rl;

import forge.CardStorageReader;
import forge.ImageKeys;
import forge.StaticData;
import forge.ai.AiProfileUtil;
import forge.ai.LobbyPlayerAi;
import forge.card.CardStateName;
import forge.card.CardType;
import forge.card.mana.ManaCost;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityUtils;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.card.CardView;
import forge.game.card.CounterEnumType;
import forge.game.combat.Combat;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.util.FileSection;
import forge.util.FileUtil;
import forge.util.Lang;
import forge.util.Localizer;
import forge.util.MyRandom;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.*;

/** Native observation contracts, without a custom player controller. */
public class GameStateReaderTest {
    private record Fixture(Game game, Player observer, Player opponent) { }

    @BeforeClass
    public void initialize() {
        if (StaticData.instance() != null) return;
        String res = Path.of("..", "forge-gui", "res").toAbsolutePath().normalize() + "/";
        Lang.createInstance("en-US");
        Localizer.getInstance().initialize("en-US", res + "languages");
        ImageKeys.initializeDirs("", Map.of(), "", "", "", "", "", "", "");
        FileSection.parseSections(FileUtil.readFile(res + "lists/TypeLists.txt"))
                .forEach(CardType.Helper::parseTypes);
        CardType.Constant.LOADED.set();
        new StaticData(new CardStorageReader(res + "cardsfolder/", null, false),
                new CardStorageReader(res + "tokenscripts/", null, false), null, null,
                res + "editions", Path.of("target", "custom-editions").toString(),
                res + "blockdata", res + "setlookup", "Latest Art All Editions",
                true, false, false, false);
        AiProfileUtil.loadAllProfiles(res + "ai");
    }

    private Fixture fixture() {
        var registered = List.of(
                new RegisteredPlayer(new Deck("first")).setPlayer(new LobbyPlayerAi("first", null)),
                new RegisteredPlayer(new Deck("second")).setPlayer(new LobbyPlayerAi("second", null)));
        Game game = new Match(new GameRules(GameType.Constructed), registered, "state reader").createGame();
        game.getRegisteredPlayers().forEach(player -> player.setLife(20, null));
        game.setAge(GameStage.Play);
        Player first = game.getRegisteredPlayers().get(0);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN2, first, false, 6);
        return new Fixture(game, first, game.getRegisteredPlayers().get(1));
    }

    private Card add(Fixture fixture, Player owner, ZoneType zone, String name) {
        Card card = CardFactory.getCard(StaticData.instance().getCommonCards().getCard(name), owner, fixture.game());
        owner.getZone(zone).add(card);
        return card;
    }

    private static List<Map<?, ?>> rows(Map<String, Object> state, String field) {
        return ((List<?>) state.get(field)).stream().map(row -> (Map<?, ?>) row).collect(Collectors.toList());
    }

    private static Map<?, ?> namedCard(Map<String, Object> state, String name) {
        return rows(state, "cards").stream().filter(card -> name.equals(card.get("name")))
                .findFirst().orElseThrow();
    }

    @Test
    public void commandZoneCountsOnlyEffectsInThePlayerView() {
        Fixture fixture = fixture();
        var owner = fixture.opponent();
        var source = add(fixture, owner, ZoneType.Battlefield, "Enduring Curiosity");
        var command = owner.getZone(ZoneType.Command);
        var visible = SpellAbilityEffect.createEffect(null, source, owner, "Public effect", null,
                fixture.game().getNextTimestamp());
        command.add(visible);
        var reader = new GameStateReader(fixture.game(), fixture.observer());
        var before = reader.snapshot();
        assertEquals(rows(before, "effects").size(), 1);
        assertEquals(rows(before, "effects").get(0).get("card"), namedCard(before, "Public effect").get("id"));

        var internal = SpellAbilityEffect.createEffect(null, source, owner, "Static Effect #108870", null,
                fixture.game().getNextTimestamp());
        internal.setRenderForUI(false);
        internal.addRemembered(source);
        command.add(internal);
        assertEquals(CardView.getCollection(command.getCards(false)).size(), 1);
        assertEquals(reader.snapshot(), before, "The internal helper must not affect IDs, counts or effects");
        assertFalse(reader.canIdentify(internal));
        assertNull(reader.reference(internal));
    }

    @Test
    public void preparedSpellRemainsLinkedWithoutShowingItsInternalEffect() {
        Fixture fixture = fixture();
        var creature = add(fixture, fixture.opponent(), ZoneType.Battlefield, "Emeritus of Ideation");
        var prepare = AbilityFactory.getAbility(creature.getSVar("DBPrepare"), creature);
        prepare.setActivatingPlayer(fixture.opponent());
        prepare.resolve();
        var spell = creature.getPreparedSpell();
        assertNotNull(spell);
        assertEquals(creature.getView().getPreparedSpell(), spell.getView());
        var reader = new GameStateReader(fixture.game(), fixture.observer());
        var state = reader.snapshot();
        assertTrue(rows(state, "effects").isEmpty());
        assertEquals(rows(state, "card_links"), List.of(Map.of("kind", "prepared_spell",
                "source", namedCard(state, "Emeritus of Ideation").get("id"),
                "target", namedCard(state, "Ancestral Recall").get("id"))));
        creature.setPrepared(null);
        assertTrue(rows(reader.snapshot(), "card_links").isEmpty());
    }

    @Test
    public void unearthIsPublicEvenWhenTheCreatureAlreadyHasHaste() {
        Fixture fixture = fixture();
        var owner = fixture.opponent();
        var card = add(fixture, owner, ZoneType.Graveyard, "Hellspark Elemental");
        var unearth = card.getSpellAbilities().stream().filter(a -> a.isKeyword(Keyword.UNEARTH))
                .findFirst().orElseThrow();
        unearth.setActivatingPlayer(owner);
        unearth.resolve();
        var state = new GameStateReader(fixture.game(), fixture.observer()).snapshot();
        var creature = namedCard(state, "Hellspark Elemental");
        assertEquals(creature.get("zone"), "battlefield");
        assertTrue(((List<?>) creature.get("status")).contains("unearthed"));
        assertTrue(rows(state, "effects").isEmpty());
    }

    @Test
    public void ownHandVisibleAndHiddenChangesDoNotChangeObservation() {
        Fixture fixture = fixture();
        add(fixture, fixture.observer(), ZoneType.Hand, "Grizzly Bears");
        Card hidden = add(fixture, fixture.opponent(), ZoneType.Hand, "Lightning Bolt");
        Card top = add(fixture, fixture.opponent(), ZoneType.Library, "Forest");
        Card bottom = add(fixture, fixture.opponent(), ZoneType.Library, "Mountain");
        var reader = new GameStateReader(fixture.game(), fixture.observer());
        var before = reader.snapshot();
        Map<?, ?> ownHandCard = namedCard(before, "Grizzly Bears");
        assertTrue(ownHandCard.containsKey("oracle_text"));
        assertNotNull(ownHandCard.get("oracle_text"));
        assertNull(ownHandCard.get("tapped"));
        assertNull(ownHandCard.get("damage"));
        assertNull(ownHandCard.get("summoning_sick"));
        assertFalse(before.toString().contains("Lightning Bolt"));
        assertFalse(before.toString().contains("Forest"));
        assertFalse(before.toString().contains("Mountain"));
        assertEquals(rows(before, "cards").size(), 1);
        Map<?, ?> opponentHand = rows(before, "zones").stream()
                .filter(zone -> "p1".equals(zone.get("owner")) && "hand".equals(zone.get("zone")))
                .findFirst().orElseThrow();
        assertEquals(opponentHand.get("count"), 1);
        assertEquals(opponentHand.get("unknown_count"), 1);
        assertEquals(opponentHand.get("cards"), List.of());

        hidden.setName("Counterspell");
        fixture.opponent().getZone(ZoneType.Library).setCards(List.of(bottom, top));
        assertEquals(reader.snapshot(), before, "Hidden identity and physical library order must not be inputs");
    }

    @Test
    public void alternateFaceFollowsTheVisibleSideAndRespectsHiddenIdentity() {
        Fixture f = fixture();
        Card pathway = add(f, f.observer(), ZoneType.Hand, "Barkchannel Pathway");
        var reader = new GameStateReader(f.game(), f.observer());
        var back = Map.of("name", "Tidechannel Pathway", "oracle_text", "{T}: Add {U}.");
        assertEquals(namedCard(reader.snapshot(), "Barkchannel Pathway").get("alternate_face"), back);

        pathway.getZone().remove(pathway);
        f.observer().getZone(ZoneType.Battlefield).add(pathway);
        assertTrue(pathway.setState(CardStateName.Backside, true));
        assertEquals(namedCard(reader.snapshot(), "Tidechannel Pathway").get("alternate_face"),
                Map.of("name", "Barkchannel Pathway", "oracle_text", "{T}: Add {G}."));

        var hidden = add(f, f.opponent(), ZoneType.Battlefield, "Barkchannel Pathway");
        assertTrue(hidden.turnFaceDown(true));
        var concealed = rows(reader.snapshot(), "cards").stream()
                .filter(row -> Boolean.TRUE.equals(row.get("face_down"))).findFirst().orElseThrow();
        assertFalse(concealed.containsKey("alternate_face"));
        var ownerView = new GameStateReader(f.game(), f.opponent()).snapshot();
        assertEquals(namedCard(ownerView, "Barkchannel Pathway").get("alternate_face"), back);
    }

    @Test
    public void keywordsIncludeVisibleRulesAndExcludeForgeScriptDirectives() {
        Fixture fixture = fixture();
        add(fixture, fixture.observer(), ZoneType.Hand, "Cavern of Souls");
        add(fixture, fixture.observer(), ZoneType.Hand, "Volcanic Dragon");
        var state = new GameStateReader(fixture.game(), fixture.observer()).snapshot();
        assertEquals(namedCard(state, "Cavern of Souls").get("keywords"), List.of());
        var dragon = (List<?>) namedCard(state, "Volcanic Dragon").get("keywords");
        assertTrue(dragon.containsAll(List.of("Flying", "Haste")));
    }

    @Test
    public void publicFaceDownObjectDoesNotRevealItsIdentity() {
        Fixture fixture = fixture();
        Card hidden = add(fixture, fixture.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        assertTrue(hidden.turnFaceDown(true));
        var state = new GameStateReader(fixture.game(), fixture.observer()).snapshot();
        assertEquals(rows(state, "cards").size(), 1);
        Map<?, ?> card = rows(state, "cards").get(0);
        assertEquals(card.get("face_down"), true);
        assertEquals(card.get("identity_known"), false);
        assertNull(card.get("name"));
        assertNull(card.get("rules_text"));
        assertFalse(card.containsKey("abilities"));
        assertNull(card.get("oracle_text"));
        assertNull(card.get("mana_cost"));
        assertFalse(state.toString().contains("Grizzly Bears"));
        assertEquals(card.get("power"), hidden.getNetPower());
        assertEquals(card.get("toughness"), hidden.getNetToughness());

        var ownerState = new GameStateReader(fixture.game(), fixture.opponent()).snapshot();
        Map<?, ?> ownerCard = rows(ownerState, "cards").get(0);
        assertEquals(ownerCard.get("identity_known"), true);
        Map<?, ?> knownFace = (Map<?, ?>) ownerCard.get("known_face");
        assertEquals(knownFace.get("name"), "Grizzly Bears");
        assertNotNull(knownFace.get("oracle_text"));
        assertNotNull(knownFace.get("mana_cost"));
        assertEquals(ownerCard.get("power"), 2);
        assertEquals(ownerCard.get("toughness"), 2);

        var original = hidden.getState(CardStateName.Original);
        original.setName("Different secret creature");
        original.setManaCost(new ManaCost("7 G G"));
        original.setBasePower(9);
        original.setBaseToughness(9);
        original.setOracleText("A secret printed rule must not be visible.");
        assertEquals(new GameStateReader(fixture.game(), fixture.observer()).snapshot(), state,
                "Changing the hidden face must not change the opponent's current observation");
    }

    @Test
    public void snapshotIsDetachedDataAndReadDoesNotMutateNativeStateOrRandom() {
        Fixture fixture = fixture();
        Card card = add(fixture, fixture.observer(), ZoneType.Battlefield, "Grizzly Bears");
        var reader = new GameStateReader(fixture.game(), fixture.observer());
        MyRandom.setRandom(new Random(73));
        var state = reader.snapshot();
        assertEquals(MyRandom.getRandom().nextLong(), new Random(73).nextLong());
        assertFalse(card.isTapped());
        assertEquals(fixture.observer().getLife(), 20);
        assertSame(card.getZone(), fixture.observer().getZone(ZoneType.Battlefield));
        assertDetachedData(state);
        Map<?, ?> beforeCard = namedCard(state, "Grizzly Bears");
        assertEquals(beforeCard.get("tapped"), false);
        card.setTapped(true);
        fixture.observer().setLife(13, null);
        assertEquals(beforeCard.get("tapped"), false);
        assertEquals(rows(state, "players").get(0).get("life"), 20);
        var after = reader.snapshot();
        assertEquals(namedCard(after, "Grizzly Bears").get("tapped"), true);
        assertEquals(rows(after, "players").get(0).get("life"), 13);
    }

    @Test
    public void choicesUsePublicViewAndLinksReferOnlyToVisibleObjects() {
        Fixture fixture = fixture();
        Card source = add(fixture, fixture.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        Card publicCard = add(fixture, fixture.opponent(), ZoneType.Graveyard, "Forest");
        Card hidden = add(fixture, fixture.opponent(), ZoneType.Hand, "Shock");
        source.setChosenNumber(42, true);
        source.setSecretChosenPlayer(fixture.observer());
        source.setChosenCards(List.of(publicCard, hidden));
        var reader = new GameStateReader(fixture.game(), fixture.observer());
        var state = reader.snapshot();
        var bears = namedCard(state, "Grizzly Bears");
        assertEquals(bears.get("choices"), List.of());
        assertEquals(rows(state, "card_links"), List.of(Map.of("kind", "chosen_card", "source", bears.get("id"),
                "target", namedCard(state, "Forest").get("id"))));
        source.setChosenNumber(42);
        source.revealChosenPlayer();
        assertTrue(rows(reader.snapshot(), "card_links").contains(Map.of("kind", "chosen_player",
                "source", bears.get("id"), "target", "p0")));
        assertEquals(namedCard(reader.snapshot(), "Grizzly Bears").get("choices"), List.of("chosen number: 42"));
    }

    @Test
    public void copiableFacePreservesVariableStatsAndOmitsInapplicableExpressions() {
        Fixture f = fixture();
        Card lhurgoyf = add(f, f.opponent(), ZoneType.Battlefield, "Lhurgoyf");
        add(f, f.observer(), ZoneType.Hand, "Nissa, Steward of Elements");
        var reader = new GameStateReader(f.game(), f.observer());
        var state = reader.snapshot();
        var creature = (Map<?, ?>) namedCard(state, "Lhurgoyf").get("copiable");
        assertNull(creature.get("power"));
        assertEquals(creature.get("power_expression"), "*");
        assertEquals(creature.get("toughness_expression"), "1+*");
        assertEquals(creature.get("toughness_numeric_base"), lhurgoyf.getBaseToughness());
        assertFalse(creature.containsKey("loyalty_expression"));
        var walker = (Map<?, ?>) namedCard(state, "Nissa, Steward of Elements").get("copiable");
        assertNull(walker.get("loyalty"));
        assertEquals(walker.get("loyalty_expression"), "X");
        assertFalse(walker.containsKey("power_expression"));

        assertTrue(lhurgoyf.turnFaceDown(true));
        var hidden = rows(reader.snapshot(), "cards").stream()
                .filter(row -> Boolean.TRUE.equals(row.get("face_down"))).findFirst().orElseThrow();
        var faceDown = (Map<?, ?>) hidden.get("copiable");
        assertEquals(faceDown.get("power"), 2);
        assertFalse(faceDown.containsKey("power_expression"));
        assertFalse(faceDown.containsKey("toughness_expression"));
    }

    @Test
    public void planeswalkerCurrentLoyaltyIsDistinctFromCopiableLoyaltyAndActivationCount() {
        Fixture fixture = fixture();
        Card jace = add(fixture, fixture.observer(), ZoneType.Battlefield, "Jace Beleren");
        jace.setCounters(CounterEnumType.LOYALTY, 5);
        jace.addPlaneswalkerAbilityActivated();
        fixture.opponent().setCounters(CounterEnumType.POISON, 3);
        var state = new GameStateReader(fixture.game(), fixture.opponent()).snapshot();
        var card = namedCard(state, "Jace Beleren");
        assertEquals(((Map<?, ?>) card.get("copiable")).get("loyalty"), 3);
        assertEquals(((Map<?, ?>) card.get("counters")).get("LOYALTY"), 5);
        assertEquals(card.get("planeswalker_ability_activations_this_turn"), 1);
        assertEquals(((Map<?, ?>) rows(state, "players").get(1).get("counters")).get("POISON"), 3);
    }

    @Test
    public void terminalResultUsesRegisteredSeatsAndRequiresGameOver() {
        var fixture = fixture();
        assertThrows(IllegalStateException.class, () -> GameStateReader.terminalOutcome(fixture.game()));
        fixture.observer().concede();
        fixture.game().setGameOver(GameEndReason.AllOpponentsLost);
        var result = GameStateReader.terminalOutcome(fixture.game());
        assertEquals(result.get("winner_seats"), List.of(1));
        assertEquals(result.get("draw"), false);
    }

    @Test
    public void rejectsObserverFromAnotherGame() {
        Fixture fixture = fixture();
        Player foreign = fixture().observer();
        assertThrows(IllegalArgumentException.class, () -> new GameStateReader(fixture.game(), foreign).snapshot());
    }

    @Test
    public void phasedOutPermanentRemainsAnObservableBattlefieldObject() {
        Fixture fixture = fixture();
        Card card = add(fixture, fixture.observer(), ZoneType.Battlefield, "Grizzly Bears");
        card.setPhasedOut(fixture.observer());
        assertFalse(fixture.observer().getCardsIn(ZoneType.Battlefield).contains(card),
                "Fixture must exercise the default native filter for phased-out cards");
        var state = new GameStateReader(fixture.game(), fixture.observer()).snapshot();
        Map<?, ?> observed = namedCard(state, "Grizzly Bears");
        assertEquals(observed.get("zone"), "battlefield");
        assertEquals(observed.get("phased_out"), true);
        Map<?, ?> battlefield = rows(state, "zones").stream()
                .filter(zone -> "p0".equals(zone.get("owner")) && "battlefield".equals(zone.get("zone")))
                .findFirst().orElseThrow();
        assertEquals(battlefield.get("count"), 1);
        assertEquals(battlefield.get("unknown_count"), 0);
        assertEquals(battlefield.get("cards"), List.of(observed.get("id")));
        assertTrue(card.isPhasedOut());
        assertSame(card.getPhasedOut(), fixture.observer());
        assertSame(card.getZone(), fixture.observer().getZone(ZoneType.Battlefield));
    }

    @Test
    public void combatAndStackSourcesReferenceCurrentObjects() {
        Fixture fixture = fixture();
        Card attacker = add(fixture, fixture.observer(), ZoneType.Battlefield, "Grizzly Bears");
        Card blocker = add(fixture, fixture.opponent(), ZoneType.Battlefield, "Runeclaw Bear");
        Combat combat = new Combat(fixture.observer());
        fixture.game().getPhaseHandler().setCombat(combat);
        combat.addAttacker(attacker, fixture.opponent());
        combat.addBlocker(attacker, blocker);
        Card source = add(fixture, fixture.observer(), ZoneType.Hand, "Centaur Courser");
        SpellAbility ability = AbilityUtils.getBasicSpellsFromPlayEffect(source, fixture.observer()).get(0);
        ability.setHostCard(fixture.game().getAction().moveToStack(source, ability));
        fixture.game().getStack().add(ability);
        Card counterSource = add(fixture, fixture.opponent(), ZoneType.Hand, "Counterspell");
        SpellAbility counter = AbilityUtils.getBasicSpellsFromPlayEffect(counterSource, fixture.opponent()).get(0);
        counter.getTargets().add(ability);
        counter.setHostCard(fixture.game().getAction().moveToStack(counterSource, counter));
        fixture.game().getStack().add(counter);
        var state = new GameStateReader(fixture.game(), fixture.observer()).snapshot();
        assertEquals(rows(state, "stack").size(), 2);
        Object centaurSourceId = namedCard(state, "Centaur Courser").get("id");
        Map<?, ?> stackItem = rows(state, "stack").stream()
                .filter(item -> centaurSourceId.equals(item.get("source"))).findFirst().orElseThrow();
        assertNotNull(stackItem.get("description"));
        Object counterSourceId = namedCard(state, "Counterspell").get("id");
        Map<?, ?> counterItem = rows(state, "stack").stream()
                .filter(item -> counterSourceId.equals(item.get("source"))).findFirst().orElseThrow();
        assertNotEquals(counterItem.get("id"), stackItem.get("id"));
        assertEquals(counterItem.get("targets"), List.of(Map.of("kind", "stack", "reference", stackItem.get("id"))));
        assertEquals(rows(state, "combat").size(), 1);
        Map<?, ?> assignment = rows(state, "combat").get(0);
        assertEquals(assignment.get("attacker"), namedCard(state, "Grizzly Bears").get("id"));
        assertEquals(assignment.get("defender"), "p1");
        assertEquals(assignment.get("blockers"), List.of(namedCard(state, "Runeclaw Bear").get("id")));
        assertDetachedData(state);

        Card stackSource = ability.getHostCard();
        stackSource.getZone().remove(stackSource);
        assertTrue(stackSource.getView().canBeShownTo(fixture.observer().getView()),
                "Last-known source view still has Stack visibility in this fixture");
        var withoutSource = new GameStateReader(fixture.game(), fixture.observer()).snapshot();
        Map<?, ?> unboundItem = rows(withoutSource, "stack").stream()
                .filter(item -> stackItem.get("id").equals(item.get("id"))).findFirst().orElseThrow();
        assertNull(unboundItem.get("source"));
        assertEquals(unboundItem.get("slot"), -1);
        assertNull(unboundItem.get("description"), "An unbound source must not disclose text through its LKI view");
    }

    @Test
    public void mustBlockEachCombatRemainsVisibleAfterAttackersAreDeclared() {
        Fixture f = fixture();
        Card attacker = add(f, f.observer(), ZoneType.Battlefield, "Grizzly Bears");
        add(f, f.opponent(), ZoneType.Battlefield, "Razorgrass Screen");
        var combat = new Combat(f.observer());
        f.game().getPhaseHandler().setCombat(combat);
        combat.addAttacker(attacker, f.opponent());
        var state = new GameStateReader(f.game(), f.opponent()).snapshot();
        assertTrue(((List<?>) namedCard(state, "Razorgrass Screen").get("status")).contains("must_block"));
    }

    @Test
    public void stackDistinguishesTwoActivatedAbilitiesOfBrightling() {
        Fixture fixture = fixture();
        Card source = add(fixture, fixture.observer(), ZoneType.Battlefield, "Brightling");
        var abilities = source.getSpellAbilities();
        var reader = new GameStateReader(fixture.game(), fixture.opponent());
        for (String keyword : List.of("Vigilance", "Lifelink")) {
            SpellAbility ability = abilities.stream()
                    .filter(sa -> keyword.equals(sa.getParam("KW"))).findFirst().orElseThrow();
            ability.setActivatingPlayer(fixture.observer());
            fixture.game().getStack().add(ability);
            var state = reader.snapshot();
            var top = rows(state, "stack").get(0);
            assertEquals(top.get("kind"), "activated_ability");
            assertEquals(top.get("source"), namedCard(state, "Brightling").get("id"));
            assertEquals(top.get("targets"), List.of());
            assertEquals(top.get("slot"), abilities.indexOf(ability));
        }
        var stack = rows(reader.snapshot(), "stack");
        assertNotEquals(stack.get(0).get("slot"), stack.get(1).get("slot"));
    }

    @Test
    public void stackShowsSporeFrogEffectAfterPayingSacrificeCost() {
        Fixture fixture = fixture();
        Player player = fixture.observer();
        Card frog = add(fixture, player, ZoneType.Battlefield, "Spore Frog");
        SpellAbility fog = frog.getSpellAbilities().stream()
                .filter(SpellAbility::isActivatedAbility).findFirst().orElseThrow();
        fog.setActivatingPlayer(player);
        player.getController().playChosenSpellAbility(fog);

        var state = new GameStateReader(fixture.game(), fixture.opponent()).snapshot();
        assertEquals(namedCard(state, "Spore Frog").get("zone"), "graveyard");
        var top = rows(state, "stack").get(0);
        assertEquals(top.get("kind"), "activated_ability");
        String shown = fixture.game().getStack().peek().getView().getText();
        assertTrue(shown.toLowerCase(java.util.Locale.ROOT).contains("combat damage"), shown);
        assertEquals(top.get("display_text"), shown);
    }

    @Test
    public void stackPreservesOrderOfPlayerAndCardTargets() {
        Fixture fixture = fixture();
        Card creature = add(fixture, fixture.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        Card source = add(fixture, fixture.observer(), ZoneType.Hand, "Storm of Steel");
        SpellAbility spell = AbilityUtils.getBasicSpellsFromPlayEffect(source, fixture.observer()).get(0);
        spell.getTargets().add(fixture.opponent());
        spell.getTargets().add(creature);
        spell.setHostCard(fixture.game().getAction().moveToStack(source, spell));
        fixture.game().getStack().add(spell);

        var state = new GameStateReader(fixture.game(), fixture.observer()).snapshot();
        assertEquals(rows(state, "stack").get(0).get("targets"), List.of(
                Map.of("kind", "player", "reference", "p1"),
                Map.of("kind", "card", "reference", namedCard(state, "Grizzly Bears").get("id"))));
    }

    private static void assertDetachedData(Object value) {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> {
                assertTrue(key instanceof String, "Wire keys must be strings");
                assertDetachedData(item);
            });
            return;
        }
        if (value instanceof List<?> list) {
            list.forEach(GameStateReaderTest::assertDetachedData);
            return;
        }
        fail("Live native object escaped: " + value.getClass().getName());
    }
    @Test
    public void playingARevealedLandAndOneDoorLeavesOnlyTheUnplayedCardKnown() {
        var f = fixture();
        var land = add(f, f.opponent(), ZoneType.Hand, "Forest");
        var shock = add(f, f.opponent(), ZoneType.Hand, "Shock");
        var room = add(f, f.opponent(), ZoneType.Hand, "Unholy Annex");
        var reader = new GameStateReader(f.game(), f.observer());
        reader.knowledge().revealed(List.of(land.getView(), shock.getView(), room.getView()),
                ZoneType.Hand, f.opponent().getView());
        f.game().getAction().moveToPlay(land, null, null);
        assertEquals(rows(reader.snapshot(), "knowledge").size(), 2);
        room.setState(CardStateName.RightSplit, true);
        assertEquals(room.getName(), "Ritual Chamber");
        f.game().getAction().moveToStack(room, room.getFirstSpellAbility());
        var known = rows(reader.snapshot(), "knowledge");
        assertEquals(known.stream().map(row -> row.get("name")).toList(), List.of("Shock"));
    }

    @Test
    public void observerRemembersDisclosuresWithoutTrackingSecretMoves() {
        Fixture f = fixture();
        Card shock = add(f, f.opponent(), ZoneType.Hand, "Shock");
        Card forest = add(f, f.observer(), ZoneType.Library, "Forest");
        f.observer().getRegisteredPlayer().getDeck().getMain().add(StaticData.instance().getCommonCards().getCard("Forest"));
        var reader = new GameStateReader(f.game(), f.observer());
        var knowledge = reader.knowledge();
        assertTrue(rows(reader.snapshot(), "knowledge").stream().noneMatch(r -> r.get("owner").equals("p1")));
        knowledge.revealed(List.of(shock.getView()), ZoneType.Hand, f.opponent().getView());
        Card anotherShock = add(f, f.opponent(), ZoneType.Hand, "Shock");
        knowledge.revealed(List.of(anotherShock.getView()), ZoneType.Hand, f.opponent().getView());
        knowledge.arranged(List.of(forest.getView()), List.of(), false);
        var disclosed = rows(reader.snapshot(), "knowledge");
        assertEquals(disclosed.stream().filter(r -> "Shock".equals(r.get("name")))
                .map(r -> r.get("count")).toList(), List.of(1));
        assertTrue(disclosed.stream().anyMatch(r -> "Forest".equals(r.get("name")) && r.get("position").equals(0)));

        f.observer().shuffle(null);
        assertTrue(rows(reader.snapshot(), "knowledge").stream().allMatch(r -> r.get("position").equals(-1)));
        Card other = add(f, f.opponent(), ZoneType.Hand, "Mountain");
        f.game().getAction().moveToLibrary(other, null);
        var uncertain = rows(reader.snapshot(), "knowledge").stream()
                .filter(r -> "Shock".equals(r.get("name"))).findFirst().orElseThrow();
        assertEquals(uncertain.get("possible_zones"), List.of("hand", "library"));
        assertEquals(uncertain.get("count"), 1);

        knowledge.revealed(List.of(shock.getView()), ZoneType.Hand, f.opponent().getView());
        var located = rows(reader.snapshot(), "knowledge").stream().filter(r -> "Shock".equals(r.get("name"))).toList();
        assertEquals(located.size(), 1);
        assertEquals(located.get(0).get("zone"), "hand");

        Card secret = add(f, f.opponent(), ZoneType.Hand, "Mountain");
        // ChangeZoneEffect turns the card face down after exile() has fired the zone event.
        f.game().getAction().exile(secret, null, null).turnFaceDown(true);
        assertTrue(rows(reader.snapshot(), "knowledge").stream().noneMatch(r -> "Shock".equals(r.get("name"))));
    }
}
