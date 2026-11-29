package forge.rl;

import com.google.common.eventbus.Subscribe;
import forge.game.Game;
import forge.game.event.GameEventManaPool;
import forge.game.player.Player;
import forge.game.player.PlayerView;

/** Counts the observed player's mana lost at phase boundaries between priority decisions. */
public final class ExpiredManaCounter {
    private final PlayerView player;
    private int expiredMana;

    public ExpiredManaCounter(Game game, Player player) {
        this.player = player.getView();
        game.subscribeToEvents(this);
    }

    @Subscribe
    public void onManaPool(GameEventManaPool event) {
        if (player.equals(event.player())) {
            expiredMana += event.expiredAtPhaseEnd();
        }
    }

    public int takeExpiredMana() {
        int count = expiredMana;
        expiredMana = 0;
        return count;
    }
}
