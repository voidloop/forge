package forge.rl;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.player.IGameEntitiesFactory;
import forge.game.player.Player;
import forge.game.player.PlayerController;

import java.util.Map;

public final class LobbyPlayerRl extends LobbyPlayer implements IGameEntitiesFactory {
    private final IPlayerChoices input;
    private GameStateReader reader;
    private int failedPlays;

    public LobbyPlayerRl(String name, IPlayerChoices input) {
        super(name);
        this.input = input;
    }

    @Override
    public Player createIngamePlayer(Game game, int id) {
        Player player = new Player(getName(), game, id);
        reader = new GameStateReader(game, player);
        player.setFirstController(new PlayerControllerRl(player, this, new Choices(player, reader, input)));
        return player;
    }

    @Override
    public PlayerController createMindSlaveController(Player master, Player slave) {
        return new PlayerControllerRl(slave, this, new Choices(slave, reader, input));
    }

    void recordFailedPlay() {
        failedPlays++;
    }

    /** Both the regular controller and any temporary controller answer through the same Gym. */
    public int takeFailedPlays() {
        int count = failedPlays;
        failedPlays = 0;
        return count;
    }

    public Map<String, Object> terminalState() {
        return reader.snapshot();
    }

    @Override
    public void hear(LobbyPlayer player, String message) { }
}
