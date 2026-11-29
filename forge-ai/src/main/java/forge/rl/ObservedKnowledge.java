package forge.rl;

import com.google.common.eventbus.Subscribe;
import forge.card.CardTypeView;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventShuffle;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;
import forge.game.zone.ZoneView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Information disclosed to one player. Nothing here looks up a hidden card by its native ID. */
final class ObservedKnowledge {
    private record Face(String name, String text, List<String> types) {
        // Current views and deck definitions can format the same printed rules differently.
        @Override public boolean equals(Object other) { return other instanceof Face face && name.equals(face.name); }
        @Override public int hashCode() { return name.hashCode(); }

        static Face of(String name, String text, CardTypeView type) {
            var types = new ArrayList<String>();
            type.getSupertypes().forEach(t -> types.add(t.toString()));
            type.getCoreTypes().forEach(t -> types.add(t.toString()));
            types.addAll(type.getSubtypes());
            return new Face(name, text, types);
        }
    }

    private record Memory(Face face, ZoneView zone) { }
    private final Player observer;
    private final Map<String, Integer> deckCounts = new HashMap<>();
    private final Map<String, Face> deckFaces = new HashMap<>();
    private final Map<Integer, Face> visibleFaces = new HashMap<>();
    // A repeated partial reveal can show the same physical card; only quantities are observable.
    private final Map<Memory, Integer> remembered = new HashMap<>();
    private final List<Face> knownTop = new ArrayList<>();
    private final Set<Integer> scryMoves = new HashSet<>();

    ObservedKnowledge(Game game, Player observer) {
        this.observer = observer;
        game.subscribeToEvents(this);
    }

    void revealed(Iterable<CardView> cards, ZoneType zone, PlayerView owner) {
        if (zone != ZoneType.Hand && zone != ZoneType.Library) return;
        var batch = new HashMap<Memory, Integer>();
        for (var card : cards) {
            if (card.isFaceDown()) continue;
            var memory = new Memory(faceOf(card), new ZoneView(owner, zone));
            batch.merge(memory, 1, Integer::sum);
        }
        batch.forEach(this::recordDisclosure);
    }

    private void recordDisclosure(Memory memory, int quantity) {
        int previous = remembered.getOrDefault(memory, 0);
        if (previous >= quantity) return;
        remembered.put(memory, quantity);
        // The newly located copies may be the ones previously known only to be in hand or library.
        removeCopies(uncertain(memory.face(), memory.zone().player()), quantity - previous);
    }

    private void removeCopies(Memory memory, int quantity) {
        remembered.computeIfPresent(memory, (ignored, old) -> old > quantity ? old - quantity : null);
    }

    private static Memory uncertain(Face face, PlayerView owner) {
        return new Memory(face, new ZoneView(owner, ZoneType.None));
    }

    private static boolean handOrLibrary(ZoneView zone) {
        return zone != null && (zone.zoneType() == ZoneType.Hand || zone.zoneType() == ZoneType.Library);
    }

    private static Face faceOf(CardView card) {
        var face = card.getCurrentState();
        return Face.of(face.getName(), face.getOracleText(), face.getType());
    }

    void scry(Iterable<CardView> top, Iterable<CardView> bottom) {
        knownTop.clear();
        scryMoves.clear();
        var cards = new ArrayList<CardView>();
        for (CardView card : top) {
            knownTop.add(faceOf(card));
            cards.add(card);
        }
        bottom.forEach(cards::add);
        cards.forEach(card -> scryMoves.add(card.getId()));
        revealed(cards, ZoneType.Library, observer.getView());
    }

    @Subscribe
    public void onShuffle(GameEventShuffle event) {
        if (observer.getView().equals(event.player())) {
            knownTop.clear();
            scryMoves.clear();
        }
    }

    @Subscribe
    public void onMove(GameEventCardChangeZone event) {
        var from = event.from();
        var to = event.to();
        var card = event.card();
        var library = new ZoneView(observer.getView(), ZoneType.Library);
        if (library.equals(from) || library.equals(to)) {
            // Scry reorders these very cards using a sequence of library-to-library moves.
            if (library.equals(from) && library.equals(to) && scryMoves.remove(card.getId())) return;
            knownTop.clear();
            scryMoves.clear();
        }
        if (from == null || from.equals(to)) return;
        Face previouslyVisible = visibleFaces.remove(card.getId());
        if (previouslyVisible != null && from.zoneType().isKnown() && handOrLibrary(to)) {
            remembered.merge(new Memory(previouslyVisible, to), 1, Integer::sum);
        } else if (!handOrLibrary(from)) {
            return;
        } else if (handOrLibrary(to) && from.player().equals(to.player()) && !from.player().equals(observer.getView())) {
            // One secret transfer can relocate at most one copy of each known name.
            for (Memory memory : List.copyOf(remembered.keySet())) {
                if (memory.zone().equals(from)) {
                    removeCopies(memory, 1);
                    remembered.merge(uncertain(memory.face(), from.player()), 1, Integer::sum);
                }
            }
        } else if ((to != null && to.zoneType() == ZoneType.Graveyard && !card.isFaceDown())
                || (observer.getView().equals(from.player()) && from.zoneType() == ZoneType.Hand)) {
            var face = faceOf(card);
            var exact = new Memory(face, from);
            removeCopies(remembered.containsKey(exact) ? exact : uncertain(face, from.player()), 1);
        } else {
            // Exile effects can turn the card face down AFTER this event. Its event name is not a disclosure.
            remembered.keySet().removeIf(memory -> memory.zone().equals(from)
                    || memory.zone().equals(new ZoneView(from.player(), ZoneType.None)));
        }
    }

    List<Map<String, Object>> rows(List<Card> visible, Map<Player, String> players) {
        var ids = new HashMap<PlayerView, String>();
        players.forEach((p, id) -> ids.put(p.getView(), id));
        var visibleCounts = new HashMap<Memory, Integer>();
        visibleFaces.clear();
        for (var card : visible) {
            var zone = card.getZone().getZoneType();
            if (zone.isKnown() && !card.isFaceDown() && card.getPaperCard() != null) {
                var printed = card.getPaperCard();
                visibleFaces.put(card.getId(), Face.of(printed.getName(), printed.getRules().getOracleText(),
                        printed.getRules().getType()));
            } else if (!card.isFaceDown() && (zone == ZoneType.Library || zone == ZoneType.Hand)) {
                var memory = new Memory(faceOf(card.getView()), new ZoneView(card.getOwner().getView(), zone));
                visibleCounts.merge(memory, 1, Integer::sum);
            }
        }
        visibleCounts.forEach(this::recordDisclosure);
        var rows = new ArrayList<Map<String, Object>>();
        var ownLibrary = new ZoneView(observer.getView(), ZoneType.Library);
        var positioned = new HashMap<Memory, Integer>();
        for (int i = 0; i < knownTop.size(); i++) {
            var memory = new Memory(knownTop.get(i), ownLibrary);
            positioned.merge(memory, 1, Integer::sum);
            rows.add(row("remembered", memory, ids, 1, i));
        }
        remembered.forEach((memory, count) -> {
            int extra = count - Math.max(visibleCounts.getOrDefault(memory, 0), positioned.getOrDefault(memory, 0));
            if (extra > 0) rows.add(row("remembered", memory, ids, extra, -1));
        });
        addOwnLibrary(visible, visibleCounts, rows, ids);
        rows.sort(Comparator.comparing((Map<String, Object> r) -> (String) r.get("owner"))
                .thenComparing(r -> (String) r.get("zone")).thenComparing(r -> (String) r.get("kind"))
                .thenComparing(r -> (int) r.get("position")).thenComparing(r -> (String) r.get("name")));
        return rows;
    }

    private void addOwnLibrary(List<Card> visible, Map<Memory, Integer> visibleCounts, List<Map<String, Object>> rows,
                               Map<PlayerView, String> ids) {
        if (deckCounts.isEmpty()) {
            for (var entry : observer.getRegisteredPlayer().getDeck().getMain()) {
                var card = entry.getKey();
                deckCounts.merge(card.getName(), entry.getValue(), Integer::sum);
                deckFaces.put(card.getName(), Face.of(card.getName(), card.getRules().getOracleText(), card.getRules().getType()));
            }
        }
        var remaining = new HashMap<>(deckCounts);
        int visibleLibrary = 0;
        for (Card card : visible) {
            if (card.getOwner() != observer || card.isInZone(ZoneType.Sideboard)
                    || card.isToken() || card.isImmutable() || card.isCopiedSpell()) continue;
            if (!card.getView().canFaceDownBeShownTo(observer.getView())) return;
            if (card.isInZone(ZoneType.Library)) visibleLibrary++;
            if (card.getPaperCard() == null) return;
            String name = card.getPaperCard().getName();
            if (remaining.merge(name, -1, Integer::sum) < 0) return;
        }
        // An unseen card outside the library makes the remaining quantities uncertain.
        int unseen = observer.getZone(ZoneType.Library).size() - visibleLibrary;
        if (remaining.values().stream().mapToInt(Integer::intValue).sum() != unseen) return;
        var library = new ZoneView(observer.getView(), ZoneType.Library);
        for (var entry : remembered.entrySet()) {
            var memory = entry.getKey();
            if (!library.equals(memory.zone())) continue;
            int extra = entry.getValue() - visibleCounts.getOrDefault(memory, 0);
            if (remaining.merge(memory.face().name(), -extra, Integer::sum) < 0) return;
        }
        remaining.forEach((name, count) -> {
            if (count > 0) rows.add(row("own_library", new Memory(deckFaces.get(name), library), ids, count, -1));
        });
    }

    private static Map<String, Object> row(String kind, Memory memory, Map<PlayerView, String> ids,
                                           int count, int position) {
        var face = memory.face();
        ZoneType zone = memory.zone().zoneType();
        var row = new LinkedHashMap<String, Object>(Map.of("name", face.name(), "oracle_text", face.text(),
                "types", face.types(), "owner", ids.get(memory.zone().player()), "count", count,
                "position", position, "kind", kind));
        row.put("zone", zone == ZoneType.None ? "unknown" : zone.name().toLowerCase(Locale.ROOT));
        if (zone == ZoneType.None) row.put("possible_zones", List.of("hand", "library"));
        return row;
    }
}
