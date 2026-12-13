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

import java.util.List;
import java.util.Map;

record DuelPosition(Game game, Player actor, Player opponent) {
    static DuelPosition create(IPlayerChoices chooser) {
        var duel = beforeFirstTurn(chooser);
        duel.game().getPhaseHandler().devModeSet(PhaseType.MAIN2, duel.actor(), false, 6);
        return duel;
    }

    static DuelPosition beforeFirstTurn(IPlayerChoices chooser) {
        if (StaticData.instance() == null) new GameStateReaderTest().initialize();
        var players = List.of(
                new RegisteredPlayer(new Deck("a")).setPlayer(new LobbyPlayerRl("first", chooser)),
                new RegisteredPlayer(new Deck("b")).setPlayer(new LobbyPlayerAi("second", null)));
        var game = new Match(new GameRules(GameType.Constructed), players, "Gym choices").createGame();
        game.getRegisteredPlayers().forEach(player -> player.setLife(20, null));
        game.setAge(GameStage.Play);
        var actor = game.getRegisteredPlayers().get(0);
        return new DuelPosition(game, actor, game.getRegisteredPlayers().get(1));
    }

    Card add(Player owner, ZoneType zone, String name) {
        var card = CardFactory.getCard(StaticData.instance().getCommonCards().getCard(name), owner, game);
        owner.getZone(zone).add(card);
        return card;
    }

    List<SpellAbility> choose() {
        return actor.getController().chooseSpellAbilityToPlay();
    }

    static String ref(Map<String, Object> state, String name) {
        for (Object row : (List<?>) state.get("cards")) {
            Map<?, ?> card = (Map<?, ?>) row;
            if (name.equals(card.get("name"))) return (String) card.get("id");
        }
        throw new AssertionError("Missing visible card " + name);
    }

    static String stage(Map<String, Object> state) {
        return (String) ((Map<?, ?>) state.get("decision")).get("stage");
    }

    static int index(List<Map<String, Object>> actions, String kind) {
        for (int i = 0; i < actions.size(); i++) {
            if (kind.equals(actions.get(i).get("kind"))) return i;
        }
        throw new AssertionError("Missing " + kind + " in " + actions);
    }
}
