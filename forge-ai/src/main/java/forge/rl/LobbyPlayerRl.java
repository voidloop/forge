package forge.rl;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;

public final class LobbyPlayerRl extends LobbyPlayerAi {
    private final IPriorityChoices choices;
    private final IPriorityObserver observer;

    public LobbyPlayerRl(String name, IPriorityChoices choices) {
        this(name, choices, null);
    }

    public static LobbyPlayerRl observing(String name, IPriorityObserver observer) {
        return new LobbyPlayerRl(name, null, observer);
    }

    private LobbyPlayerRl(String name, IPriorityChoices choices, IPriorityObserver observer) {
        super(name, null);
        this.choices = choices;
        this.observer = observer;
    }

    @Override
    public Player createIngamePlayer(Game game, int id) {
        Player player = new Player(getName(), game, id);
        player.setFirstController(new PlayerControllerRl(game, player, this, choices, observer));
        return player;
    }
}
