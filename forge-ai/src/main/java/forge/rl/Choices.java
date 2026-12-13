package forge.rl;

import forge.card.ICardFace;
import forge.card.MagicColor;
import forge.game.GameEntity;
import forge.game.ability.effects.RollDiceEffect;
import forge.game.card.Card;
import forge.game.card.CardState;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.card.sticker.Sticker;
import forge.game.cost.CostPart;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One synchronous, indexed menu for every controller callback. Only detached values cross it. */
final class Choices {
    private static final int CAPACITY = 64;
    final Player player;
    final GameStateReader reader;
    final List<CardView> disclosed = new ArrayList<>();
    final List<String> notices = new ArrayList<>();
    private final IPlayerChoices input;

    Choices(Player player, GameStateReader reader, IPlayerChoices input) {
        this.player = player;
        this.reader = reader;
        this.input = input;
    }

    static Map<String, Object> row(String kind, Object... fields) {
        var row = new LinkedHashMap<String, Object>();
        row.put("kind", kind);
        putFields(row, fields);
        return row;
    }

    private static void putFields(Map<String, Object> row, Object[] fields) {
        for (int i = 0; i < fields.length; i += 2) row.put((String) fields[i], fields[i + 1]);
    }

    int pick(String stage, SpellAbility ability, String message, List<Map<String, Object>> options,
             Object... constraints) {
        if (options.isEmpty()) throw new IllegalStateException("Unsupported Forge choice: empty " + stage + " menu");
        var state = reader.snapshot(disclosed);
        var decision = new LinkedHashMap<String, Object>();
        decision.put("stage", stage);
        decision.put("actor", player);
        if (!notices.isEmpty()) {
            decision.put("notices", List.copyOf(notices));
            notices.clear();
        }
        if (message != null && !message.isBlank()) decision.put("message", message);
        if (ability != null) decision.put("ability", reader.abilityContext(ability));
        putFields(decision, constraints);
        var context = detachRow(decision);
        state.put("decision", context);

        // Navigation leaves the native prompt pending. The controller receives the full-list index.
        int pageSize = options.size() <= CAPACITY ? CAPACITY : CAPACITY - 2;
        int offset = 0;
        while (true) {
            int end = Math.min(offset + pageSize, options.size());
            var rows = new ArrayList<Map<String, Object>>();
            for (int i = offset; i < end; i++) rows.add(detachRow(options.get(i)));
            if (options.size() > CAPACITY) {
                context.put("offset", offset);
                context.put("total", options.size());
                if (offset > 0) rows.add(row("previous_page"));
                if (end < options.size()) rows.add(row("next_page"));
            }
            int index = input.pick(state, rows);
            if (index < 0 || index >= rows.size()) {
                throw new IllegalArgumentException("Invalid " + stage + " choice index " + index);
            }
            if (index < end - offset) return offset + index;
            offset += "previous_page".equals(rows.get(index).get("kind")) ? -pageSize : pageSize;
        }
    }

    private Map<String, Object> detachRow(Map<?, ?> row) {
        var result = new LinkedHashMap<String, Object>();
        row.forEach((key, value) -> result.put((String) key, detach(value)));
        if ("choice".equals(row.get("kind")) && row.get("stack") instanceof SpellAbility ability) {
            result.putAll(reader.abilityContext(ability));
        }
        // A target already detached by abilityContext may have left its original zone.
        if ("card".equals(row.get("kind")) && row.get("reference") instanceof Card card
                && result.get("reference") == null) {
            if (!disclosed.contains(card.getView()) || !card.getView().canFaceDownBeShownTo(player.getView())) {
                throw new IllegalStateException("Unsupported Forge choice: card outside the visible snapshot");
            }
            // Draft options are shown before Forge puts them in a zone.
            var face = card.getView().getCurrentState();
            result.put("name", face.getName());
            result.put("oracle_text", face.getOracleText());
            result.put("mana_cost", face.getManaCost().toString());
        }
        return result;
    }

    private Object detach(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Number) return value;
        if (value instanceof GameEntity || value instanceof SpellAbilityStackInstance || value instanceof SpellAbility) {
            return reader.reference(value);
        }
        if (value instanceof Map<?, ?> map) return detachRow(map);
        if (value instanceof Collection<?> elements) return elements.stream().map(this::detach).toList();
        if (value instanceof Enum<?> e) return e.name();
        throw new IllegalStateException("Unsupported Forge choice data: " + value.getClass().getName());
    }

    boolean confirm(String stage, SpellAbility sa, String message, Object... constraints) {
        return pick(stage, sa, message, List.of(row("yes"), row("no")), constraints) == 0;
    }

    /** Keep small numbers directly selectable even for Forge's unbounded (Integer.MAX_VALUE) X. */
    Integer number(String stage, SpellAbility sa, String message, int min, int max, boolean cancel,
                   Object... constraints) {
        if (min > max) return null;
        int low = min;
        int high = max;
        while (true) {
            var options = new ArrayList<Map<String, Object>>();
            long width = (long) high - low + 1;
            long stride = width <= CAPACITY - 1 ? 1 : (width - 16 + 45) / 46;
            // Forge expands repeated costs once per unit. Advance through counts in
            // small blocks so sampling a range cannot ask it to build billions of copies.
            if (stride > 1 && (stage.equals("keyword_cost") || stage.equals("announce") && "X".equals(message))) {
                stride = width;
            }
            for (long start = low; start <= high; ) {
                long end = start < (long) low + 16 ? start : Math.min(start + stride - 1, high);
                options.add(start == end ? row("number", "value", (int) start)
                        : row("range", "min", (int) start, "max", (int) end));
                start = end + 1;
            }
            if (cancel) options.add(row("cancel"));
            var bounds = new LinkedHashMap<String, Object>();
            putFields(bounds, constraints);
            var choice = options.get(pick(stage, sa, message, options, "min", min, "max", max,
                    "cancel", cancel, "context", bounds));
            if (!"range".equals(choice.get("kind"))) return (Integer) choice.get("value");
            low = (int) choice.get("min");
            high = (int) choice.get("max");
        }
    }

    <T> T one(String stage, SpellAbility sa, String message, Collection<T> options, boolean cancel,
              Object... constraints) {
        if (options.isEmpty()) return null;
        var chosen = select(stage, sa, message, options, 1, 1, cancel, constraints);
        return chosen == null ? null : chosen.get(0);
    }

    /** A prefix of distinct choices can express both subsets and permutations. */
    <T> List<T> select(String stage, SpellAbility sa, String message, Collection<T> options,
                       int min, int max, boolean cancel, Object... constraints) {
        var remaining = new ArrayList<>(options);
        // A search grants the identities of the candidates, never their positions in the library.
        if (remaining.stream().anyMatch(o -> o instanceof Card c && c.isInZone(ZoneType.Library))) {
            remaining.sort(Comparator.comparingInt(o -> o instanceof Card c ? c.getId() : -1));
        }
        max = Math.min(max, remaining.size());
        min = Math.min(min, max);
        var chosen = new ArrayList<T>();
        var selected = new ArrayList<Map<String, Object>>();
        var context = new LinkedHashMap<String, Object>();
        putFields(context, constraints);
        while (chosen.size() < max) {
            var rows = new ArrayList<Map<String, Object>>();
            for (var option : remaining) rows.add(option(option));
            if (chosen.size() >= min) rows.add(row("done"));
            if (cancel) rows.add(row("cancel"));
            int index = pick(stage, sa, message, rows, "min", min, "max", max, "cancel", cancel,
                    "selected", selected, "context", context);
            if (index >= remaining.size()) {
                if ("cancel".equals(rows.get(index).get("kind"))) return null;
                break;
            }
            selected.add(rows.get(index));
            chosen.add(remaining.remove(index));
        }
        return chosen;
    }

    static Map<String, Object> option(Object object) {
        if (object instanceof Card) return row("card", "reference", object);
        if (object instanceof Player) return row("player", "reference", object);
        if (object instanceof SpellAbilityStackInstance) return row("stack", "reference", object);
        if (object instanceof SpellAbility ability) {
            return row("choice", "stack", ability);
        }
        if (object instanceof Mana mana) return manaRow(mana);
        if (object instanceof MagicColor.Color color) return row("color", "value", color.name());
        if (object instanceof Integer) return row("number", "value", object);
        if (object instanceof ICardFace face) return row("name", "value", face.getName());
        if (object instanceof CardState face) return row("face", "value", face.getName(), "text", face.getOracleText());
        if (object instanceof ReplacementEffect effect) {
            return row("replacement", "source", effect.getHostCard(), "description", effect.toString());
        }
        if (object instanceof StaticAbility effect) {
            return row("static", "source", effect.getHostCard(), "description", effect.toString());
        }
        if (object instanceof CostPart part) {
            return row("cost", "type", part.getClass().getSimpleName(), "description", part.toString());
        }
        if (object instanceof OptionalCostValue cost) {
            return row("optional_cost", "type", cost.getType().name(), "description", cost.toString());
        }
        if (object instanceof RollDiceEffect.DieRollResult roll) {
            return row("roll", "natural", roll.getNaturalValue(), "modified", roll.getModifiedValue());
        }
        if (object instanceof String || object instanceof Enum<?> || object instanceof CounterType || object instanceof Sticker) {
            return row("choice", "value", object.toString());
        }
        throw new IllegalStateException("Unsupported Forge choice option: " + object.getClass().getName());
    }

    static Map<String, Object> manaRow(Mana mana) {
        var option = row("spend_mana", "source", mana.getSourceCard(), "color", mana.toString());
        option.putAll(GameStateReader.manaProperties(mana));
        return option;
    }
}
