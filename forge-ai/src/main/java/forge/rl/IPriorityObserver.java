package forge.rl;

import java.util.List;
import java.util.Map;

/** Receives a pre-choice observation and descriptions of the native plays (empty when passing). */
@FunctionalInterface
public interface IPriorityObserver {
    void observe(Map<String, Object> observation, List<Map<String, Object>> selected);
}
