package forge.rl;

import forge.StaticData;
import forge.ai.LobbyPlayerAi;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardFactory;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.*;

public class PilotChoicesTest {
    private record Position(Game game, Player actor, Player opponent) {
        Card add(Player owner, ZoneType zone, String name) {
            var card = CardFactory.getCard(StaticData.instance().getCommonCards().getCard(name), owner, game);
            owner.getZone(zone).add(card);
            return card;
        }

        List<SpellAbility> choose() {
            return actor.getController().chooseSpellAbilityToPlay();
        }
    }

    @BeforeClass
    public void initialize() { new GameStateReaderTest().initialize(); }

    private Position position(IPriorityChoices chooser) {
        return position(new LobbyPlayerRl("first", chooser));
    }

    private Position position(LobbyPlayerRl lobby) {
        lobby.setAiProfile("Default");
        var players = List.of(new RegisteredPlayer(new Deck("a")).setPlayer(lobby),
                new RegisteredPlayer(new Deck("b")).setPlayer(new LobbyPlayerAi("second", null)));
        var game = new Match(new GameRules(GameType.Constructed), players, "priority choices").createGame();
        game.getRegisteredPlayers().forEach(player -> player.setLife(20, null));
        game.setAge(GameStage.Play);
        var actor = game.getRegisteredPlayers().get(0);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN2, actor, false, 6);
        return new Position(game, actor, game.getRegisteredPlayers().get(1));
    }

    private Object ref(Map<String, Object> snapshot, String name) {
        for (Object row : (List<?>) snapshot.get("cards")) {
            Map<?, ?> card = (Map<?, ?>) row;
            if (name.equals(card.get("name"))) return card.get("id");
        }
        throw new AssertionError("Missing visible card " + name);
    }

    private int source(List<Map<String, Object>> actions, Object id) {
        for (int i = 0; i < actions.size(); i++) {
            if (id.equals(actions.get(i).get("source"))) return i;
        }
        return -1;
    }

    @Test
    public void observerRecordsNativePassAndLethalShock() {
        var labels = new ArrayList<String>();
        var position = position(LobbyPlayerRl.observing("first", (state, selected) -> {
            if (selected.isEmpty()) {
                labels.add("pass");
            } else {
                assertEquals(selected.size(), 1);
                var action = selected.get(0);
                assertEquals(action.get("source"), ref(state, "Shock"));
                assertEquals(action.get("kind"), "spell");
                labels.add("Shock");
            }
        }));
        assertNull(position.choose());
        var mountain = position.add(position.actor(), ZoneType.Battlefield, "Mountain");
        position.add(position.actor(), ZoneType.Hand, "Shock");
        position.opponent().setLife(2, null);
        var spell = position.choose().get(0);
        assertSame(spell.getTargets().getFirstTargetedPlayer(), position.opponent());
        position.actor().getController().playChosenSpellAbility(spell);
        assertTrue(mountain.isTapped());
        assertSame(position.game().getStack().peekAbility(), spell);
        assertEquals(labels, List.of("pass", "Shock"));
    }

    @Test
    public void priorityMenuUsesNativeCandidatesAndPreservesCopies() {
        var position = position((state, actions) -> {
            var lands = actions.stream().filter(a -> "land".equals(a.get("kind"))).toList();
            assertEquals(lands.size(), 2);
            assertNotEquals(lands.get(0).get("source"), lands.get(1).get("source"));
            assertEquals(source(actions, ref(state, "Ghalta, Primal Hunger")), -1);
            assertEquals(source(actions, ref(state, "Llanowar Elves")), -1);
            assertTrue(source(actions, ref(state, "Druid of the Cowl")) >= 0);
            return actions.indexOf(Map.of("kind", "pass"));
        });
        var me = position.actor();
        position.add(me, ZoneType.Hand, "Forest");
        position.add(me, ZoneType.Hand, "Forest");
        position.add(me, ZoneType.Hand, "Ghalta, Primal Hunger");
        position.add(me, ZoneType.Battlefield, "Llanowar Elves").setSickness(true);
        position.add(me, ZoneType.Battlefield, "Druid of the Cowl").setSickness(false);
        assertNull(position.choose());
    }

    @Test
    public void lathlissActivationRequiresPayableManaAtEachPriority() {
        var position = position((state, actions) ->
                Math.max(0, source(actions, ref(state, "Lathliss, Dragon Queen"))));
        var me = position.actor();
        var dragon = position.add(me, ZoneType.Battlefield, "Lathliss, Dragon Queen");
        var mountain = position.add(me, ZoneType.Battlefield, "Mountain");
        assertNull(position.choose());

        var forest = position.add(me, ZoneType.Battlefield, "Forest");
        var selected = position.choose().get(0);
        assertSame(selected.getHostCard(), dragon);
        assertFalse(mountain.isTapped());
        assertFalse(forest.isTapped());
        me.getController().playChosenSpellAbility(selected);
        assertEquals(position.game().getStack().size(), 1);
        assertTrue(mountain.isTapped());
        assertTrue(forest.isTapped());
        assertNull(position.choose());
        position.game().getStack().resolveStack();
        assertEquals(dragon.getNetPower(), 7);
    }

    @Test
    public void rabidBiteUsesTheInheritedAiForBothTargets() {
        var position = position((state, actions) -> source(actions, ref(state, "Rabid Bite")));
        var me = position.actor();
        position.add(me, ZoneType.Battlefield, "Forest");
        position.add(me, ZoneType.Battlefield, "Forest");
        Card friendly = position.add(me, ZoneType.Battlefield, "Vigilant Baloth");
        Card enemy = position.add(position.opponent(), ZoneType.Battlefield, "Havoc Devils");
        position.add(me, ZoneType.Hand, "Rabid Bite");
        var selected = position.choose().get(0);
        assertSame(selected.getTargets().getFirstTargetedCard(), friendly);
        assertSame(selected.getSubAbility().getTargets().getFirstTargetedCard(), enemy);
        me.getController().playChosenSpellAbility(selected);
        assertSame(position.game().getStack().peekAbility(), selected);
    }

    @Test
    public void hauntTheNetworkTargetsTheOpponentOnItsSubAbility() {
        var position = position((state, actions) -> Math.max(0, source(actions, ref(state, "Haunt the Network"))));
        for (String land : List.of("Island", "Swamp", "Island", "Island", "Island")) {
            position.add(position.actor(), ZoneType.Battlefield, land);
        }
        position.add(position.actor(), ZoneType.Hand, "Haunt the Network");
        var selected = position.choose();
        assertNotNull(selected, "Forge AI should be able to choose the opponent");
        var spell = selected.get(0);
        assertFalse(spell.usesTargeting());
        assertSame(spell.getSubAbility().getTargets().getFirstTargetedPlayer(), position.opponent());
    }

    @Test
    public void shockUsesInheritedTargetingPaymentAndResolution() {
        var position = position((state, actions) -> source(actions, ref(state, "Shock")));
        var me = position.actor();
        var mountain = position.add(me, ZoneType.Battlefield, "Mountain");
        position.add(me, ZoneType.Hand, "Shock");
        var spell = position.choose().get(0);
        assertSame(spell.getTargets().getFirstTargetedPlayer(), position.opponent());
        me.getController().playChosenSpellAbility(spell);
        assertTrue(mountain.isTapped());
        position.game().getStack().resolveStack();
        assertEquals(position.opponent().getLife(), 18);
        assertEquals(me.getLife(), 20);
    }

    @Test
    public void lavaDartCanBeCastFromTheGraveyard() {
        var position = position((state, actions) -> {
            int index = source(actions, ref(state, "Lava Dart"));
            assertTrue(index >= 0);
            assertEquals(actions.get(index).get("alternative_cost"), "Flashback");
            assertEquals(actions.get(index).get("nonmana_costs"), List.of("CostSacrifice"));
            assertEquals(actions.get(index).get("mana_generic"), 0);
            assertEquals(actions.get(index).get("mana_shards"), List.of());
            return index;
        });
        var me = position.actor();
        position.add(me, ZoneType.Graveyard, "Lava Dart");
        position.add(me, ZoneType.Battlefield, "Mountain");

        var spell = position.choose().get(0);
        assertTrue(spell.isFlashback());
        me.getController().playChosenSpellAbility(spell);
        assertEquals(position.game().getStack().size(), 1);
        assertTrue(me.getCardsIn(ZoneType.Battlefield).isEmpty());
        position.game().getStack().resolveStack();
        assertEquals(position.opponent().getLife(), 19);
        assertEquals(me.getCardsIn(ZoneType.Exile).get(0).getName(), "Lava Dart");
    }

    @Test
    public void spectacleChoicePaysItsOwnCost() {
        var position = position((state, actions) -> {
            var id = ref(state, "Skewer the Critics");
            var spells = actions.stream().filter(row -> id.equals(row.get("source"))).toList();
            assertEquals(spells.size(), 2);
            var spectacle = spells.stream().filter(row -> "Spectacle".equals(row.get("alternative_cost")))
                    .findFirst().orElseThrow();
            return actions.indexOf(spectacle);
        });
        var me = position.actor();
        position.add(me, ZoneType.Hand, "Skewer the Critics");
        var mountain = position.add(me, ZoneType.Battlefield, "Mountain");
        var forest = position.add(me, ZoneType.Battlefield, "Forest");
        var island = position.add(me, ZoneType.Battlefield, "Island");
        position.opponent().setLife(19, null);
        position.opponent().setLifeLostThisTurn(1);

        var spell = position.choose().get(0);
        assertTrue(spell.isSpectacle());
        me.getController().playChosenSpellAbility(spell);
        assertEquals(position.game().getStack().size(), 1);
        assertTrue(mountain.isTapped());
        assertFalse(forest.isTapped());
        assertFalse(island.isTapped());
        position.game().getStack().resolveStack();
        assertEquals(position.opponent().getLife(), 16);
    }

    @Test
    public void burstLightningOffersKickerOnlyWhenPayable() {
        var position = position((state, actions) -> {
            var id = ref(state, "Burst Lightning");
            var spells = actions.stream().filter(row -> id.equals(row.get("source"))).toList();
            assertEquals(spells.get(0).get("optional_costs"), List.of());
            assertEquals(spells.get(0).get("mana_generic"), 0);
            assertEquals(spells.get(0).get("mana_shards"), List.of("RED"));
            if (spells.size() == 1) {
                return 0;
            }
            assertEquals(spells.size(), 2);
            assertEquals(spells.get(1).get("optional_costs"), List.of("Kicker1"));
            assertEquals(spells.get(1).get("mana_generic"), 4);
            assertEquals(spells.get(1).get("mana_shards"), List.of("RED"));
            return actions.indexOf(spells.get(1));
        });
        var me = position.actor();
        position.add(me, ZoneType.Hand, "Burst Lightning");
        position.add(me, ZoneType.Battlefield, "Mountain");
        for (int i = 0; i < 3; i++) {
            position.add(me, ZoneType.Battlefield, "Forest");
        }
        assertNull(position.choose());
        assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped));

        position.add(me, ZoneType.Battlefield, "Forest");
        var spell = position.choose().get(0);
        assertTrue(spell.isKicked());
        me.getController().playChosenSpellAbility(spell);
        assertEquals(position.game().getStack().size(), 1);
        assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().allMatch(Card::isTapped));
        position.game().getStack().resolveStack();
        assertEquals(position.opponent().getLife(), 16);
    }

    @Test
    public void suppressionFieldRequiresManaForMotherOfRunes() {
        var offered = new ArrayList<Boolean>();
        var position = position((state, actions) -> {
            offered.add(source(actions, ref(state, "Mother of Runes")) >= 0);
            return 0;
        });
        var me = position.actor();
        position.add(me, ZoneType.Battlefield, "Mother of Runes").setSickness(false);
        position.add(position.opponent(), ZoneType.Battlefield, "Suppression Field");
        position.choose();

        var plains = position.add(me, ZoneType.Battlefield, "Plains");
        var forest = position.add(me, ZoneType.Battlefield, "Forest");
        position.choose();

        assertEquals(offered, List.of(false, true));
        assertFalse(plains.isTapped());
        assertFalse(forest.isTapped());
    }

    @Test
    public void missingTargetsExcludePlummet() {
        var position = position((state, actions) -> {
            int plummet = source(actions, ref(state, "Plummet"));
            assertEquals(plummet, -1);
            return actions.indexOf(Map.of("kind", "pass"));
        });
        var me = position.actor();
        position.add(me, ZoneType.Hand, "Plummet");
        position.add(me, ZoneType.Battlefield, "Forest");
        position.add(me, ZoneType.Battlefield, "Forest");
        assertNull(position.choose());
    }
}
