package forge.rl;

import java.util.List;
import java.util.Map;

/** Called synchronously on the game thread. The answer indexes this request only. */
@FunctionalInterface
public interface IPlayerChoices {
    int pick(Map<String, Object> state, List<Map<String, Object>> actions);
}
