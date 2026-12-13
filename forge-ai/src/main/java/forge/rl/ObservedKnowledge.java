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
import forge.item.IPaperCard;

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

        static Face of(IPaperCard printed) {
            return of(printed.getName(), printed.getRules().getOracleText(), printed.getRules().getType());
        }

        static Face of(String name, String text, CardTypeView type) {
            var types = new ArrayList<String>();
            type.getSupertypes().forEach(t -> types.add(t.toString()));
            type.getCoreTypes().forEach(t -> types.add(t.toString()));
            types.addAll(type.getSubtypes());
            return new Face(name, text, types);
        }
    }

    private record Memory(Face face, ZoneView zone) { }
    private record Secret(long timestamp, String kind, Object value) { }
    private final Player observer;
    private final ZoneView ownHand;
    private final Map<Integer, Secret> secrets = new HashMap<>();
    private final Map<String, Integer> deckCounts = new HashMap<>();
    private final Map<String, Face> deckFaces = new HashMap<>();
    private final Map<Integer, Face> visibleFaces = new HashMap<>();
    private final Map<Integer, ZoneView> pendingExiles = new HashMap<>();
    // A repeated partial reveal can show the same physical card; only quantities are observable.
    private final Map<Memory, Integer> remembered = new HashMap<>();
    private final Map<PlayerView, LibraryOrder> libraries = new HashMap<>();

    ObservedKnowledge(Game game, Player observer) {
        this.observer = observer;
        ownHand = new ZoneView(observer.getView(), ZoneType.Hand);
        game.subscribeToEvents(this);
    }

    // Record only answers given by this controller. CardView withholds these values
    // from both players until reveal, even from the player who made the choice.
    void rememberChoice(Card host, String kind, Object answer) {
        secrets.put(host.getId(), new Secret(host.getGameTimestamp(), kind, answer));
    }

    List<Map<String, Object>> privateChoices(List<Card> visible, Map<Card, String> knownIds) {
        var result = new ArrayList<Map<String, Object>>();
        for (var card : visible) {
            var answer = secrets.get(card.getId());
            if (answer != null && knownIds.containsKey(card) && card.getGameTimestamp() == answer.timestamp()) {
                result.add(Map.of("source", knownIds.get(card), "kind", answer.kind(), "value", answer.value()));
            }
        }
        return result;
    }

    void revealed(Iterable<CardView> cards, ZoneType zone, PlayerView owner) {
        if (zone != ZoneType.Hand && zone != ZoneType.Library) return;
        var library = libraries.get(owner);
        if (library != null) library.verifyDraw();
        var batch = new HashMap<Memory, Integer>();
        for (var card : cards) {
            if (card.isFaceDown()) continue;
            var memory = new Memory(faceOf(card), new ZoneView(owner, zone));
            batch.merge(memory, 1, Integer::sum);
        }
        batch.forEach(this::recordDisclosure);
    }

    private void recordDisclosure(Memory memory, int quantity) {
        // Our hand is already visible. A split card can change its name before it leaves.
        if (memory.zone().equals(ownHand)) return;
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

    // Controlling another player lets the observer arrange that player's library.
    private final class LibraryOrder {
        final Player owner;
        final ZoneView zone;
        final List<Face> top = new ArrayList<>();
        final List<Face> bottom = new ArrayList<>();
        final Set<Integer> arrangedMoves = new HashSet<>();
        int expectedDrawCount = -1;
        Face pendingDraw;

        LibraryOrder(Player owner) {
            this.owner = owner;
            zone = owner.getZone(ZoneType.Library).getView();
        }

        void forgetPositions() {
            top.clear();
            bottom.clear();
            arrangedMoves.clear();
            expectedDrawCount = -1;
        }

        void verifyDraw() {
            if (expectedDrawCount == -1) return;
            // Player.doDraw increments the public counter after the zone event. Other
            // library-to-hand moves (e.g. searches) need not take a card from the top.
            if (expectedDrawCount != owner.getNumDrawnThisTurn()) {
                if (pendingDraw != null) noteHiddenTransfer(zone);
                forgetPositions();
            } else if (pendingDraw != null) {
                removeCopies(new Memory(pendingDraw, zone), 1);
                remembered.merge(new Memory(pendingDraw, owner.getZone(ZoneType.Hand).getView()), 1, Integer::sum);
            }
            pendingDraw = null;
            expectedDrawCount = -1;
        }

        void notePossibleDraw() {
            if (top.isEmpty() && bottom.isEmpty()) return;
            expectedDrawCount = owner.getNumDrawnThisTurn() + 1;
            boolean fromBottom = owner.drawsFromBottom();
            var end = fromBottom ? bottom : top;
            // The known prefix or suffix can cover the entire remaining library.
            if (end.isEmpty() && top.size() + bottom.size() > owner.getZone(ZoneType.Library).size()) {
                end = fromBottom ? top : bottom;
            }
            if (!end.isEmpty()) {
                Face known = end.remove(fromBottom ? end.size() - 1 : 0);
                if (owner != observer) pendingDraw = known;
            }
        }
    }

    private LibraryOrder libraryOf(CardView card) {
        return libraries.computeIfAbsent(card.getOwner(), owner -> new LibraryOrder(observer.getGame().getPlayer(owner)));
    }

    void keptOnTop(CardView card) {
        var library = libraryOf(card);
        if (library.top.isEmpty() && library.bottom.size() < library.owner.getZone(ZoneType.Library).size()) {
            library.top.add(faceOf(card));
        }
    }

    void arranged(Iterable<CardView> top, Iterable<CardView> moved, boolean surveil) {
        var cards = new ArrayList<CardView>();
        top.forEach(cards::add);
        moved.forEach(cards::add);
        if (cards.isEmpty()) return;
        var library = libraryOf(cards.get(0));
        // A second look only replaces the inspected prefix, even if a previous
        // scry or London mulligan left known cards at the bottom.
        library.arrangedMoves.clear();
        int inspected = (int) cards.stream().filter(card -> card.getZone() == ZoneType.Library).count();
        int untouched = library.owner.getZone(ZoneType.Library).size() - inspected;
        library.top.subList(0, Math.min(inspected, library.top.size())).clear();
        library.bottom.subList(0, Math.max(0, library.bottom.size() - untouched)).clear();
        int index = 0;
        for (CardView card : top) library.top.add(index++, faceOf(card));
        if (!surveil) moved.forEach(card -> library.bottom.add(faceOf(card)));
        cards.forEach(card -> library.arrangedMoves.add(card.getId()));
        revealed(cards, ZoneType.Library, library.zone.player());
    }

    @Subscribe
    public void onShuffle(GameEventShuffle event) {
        var library = libraries.remove(event.player());
        if (library != null) library.verifyDraw();
    }

    @Subscribe
    public void onMove(GameEventCardChangeZone event) {
        var from = event.from();
        var to = event.to();
        var card = event.card();
        var library = libraries.get(card.getOwner());
        if (library != null) library.verifyDraw();
        if (library != null && (library.zone.equals(from) || library.zone.equals(to))) {
            // Forge applies the London bottom, scry and surveil answers one card at a time.
            boolean arranged = library.arrangedMoves.remove(card.getId()) &&
                    (library.zone.equals(to) || to != null && to.zoneType() == ZoneType.Graveyard);
            if (library.zone.equals(from) && library.owner.getZone(ZoneType.Hand).getView().equals(to)) {
                library.notePossibleDraw();
                if (library.pendingDraw != null) return;
            } else if (!arranged) {
                library.forgetPositions();
            }
        }
        if (from == null || from.equals(to) || ownHand.equals(from)) return;
        Face previouslyVisible = visibleFaces.remove(card.getId());
        if (previouslyVisible != null && from.zoneType().isKnown() && handOrLibrary(to)) {
            if (!ownHand.equals(to)) remembered.merge(new Memory(previouslyVisible, to), 1, Integer::sum);
        } else if (!handOrLibrary(from)) {
            return;
        } else if (handOrLibrary(to) && from.player().equals(to.player()) && !from.player().equals(observer.getView())) {
            noteHiddenTransfer(from);
        } else if (to != null && to.zoneType() == ZoneType.Exile) {
            // ChangeZoneEffect may turn the card face down after this event. Check
            // the public destination at the next snapshot, never the old hand view.
            pendingExiles.put(card.getId(), from);
        } else {
            removeDepartedCard(from, disclosedMove(card, to));
        }
    }

    private void noteHiddenTransfer(ZoneView from) {
        // One secret transfer can relocate at most one copy of each known name.
        for (Memory memory : List.copyOf(remembered.keySet())) {
            if (memory.zone().equals(from)) {
                removeCopies(memory, 1);
                remembered.merge(uncertain(memory.face(), from.player()), 1, Integer::sum);
            }
        }
    }

    private void removeDepartedCard(ZoneView from, Face face) {
        if (face != null) {
            var exact = new Memory(face, from);
            removeCopies(remembered.containsKey(exact) ? exact : uncertain(face, from.player()), 1);
            return;
        }
        // A hidden move can remove at most one copy of any remembered name.
        for (Memory memory : List.copyOf(remembered.keySet())) {
            if (memory.zone().equals(from) || memory.zone().equals(new ZoneView(from.player(), ZoneType.None))) {
                removeCopies(memory, 1);
            }
        }
    }

    private Face disclosedMove(CardView card, ZoneView to) {
        if (to == null) return null;
        if (to.zoneType() == ZoneType.Graveyard && !card.isFaceDown()) return faceOf(card);
        // GameAction sends the old view. Check the public destination before using the
        // name, since an opponent can cast a face-down spell from the same hand.
        if (to.zoneType() == ZoneType.Stack || to.zoneType() == ZoneType.Battlefield) {
            for (var current : observer.getGame().getCardsIn(to.zoneType())) {
                if (current.getId() != card.getId() || current.isFaceDown()) continue;
                // A split card was revealed under its full name, even if only one half is on the stack.
                var printed = current.getPaperCard();
                return printed == null ? faceOf(current.getView()) : Face.of(printed);
            }
        }
        return null;
    }

    List<Map<String, Object>> rows(List<Card> visible, Map<Player, String> players) {
        libraries.values().forEach(LibraryOrder::verifyDraw);
        var ids = new HashMap<PlayerView, String>();
        players.forEach((p, id) -> ids.put(p.getView(), id));
        var visibleCounts = new HashMap<Memory, Integer>();
        visibleFaces.clear();
        for (var card : visible) {
            var zone = card.getZone().getZoneType();
            if (zone.isKnown() && !card.isFaceDown() && card.getPaperCard() != null) {
                visibleFaces.put(card.getId(), Face.of(card.getPaperCard()));
            } else if (!card.isFaceDown() && (zone == ZoneType.Library || zone == ZoneType.Hand && card.getOwner() != observer)) {
                var memory = new Memory(faceOf(card.getView()), new ZoneView(card.getOwner().getView(), zone));
                visibleCounts.merge(memory, 1, Integer::sum);
            }
        }
        pendingExiles.forEach((id, from) -> removeDepartedCard(from, visibleFaces.get(id)));
        pendingExiles.clear();
        visibleCounts.forEach(this::recordDisclosure);
        var rows = new ArrayList<Map<String, Object>>();
        var positioned = new HashMap<Memory, Integer>();
        for (var library : libraries.values()) {
            for (int i = 0; i < library.top.size(); i++) {
                var memory = new Memory(library.top.get(i), library.zone);
                positioned.merge(memory, 1, Integer::sum);
                rows.add(row("remembered", memory, ids, 1, i));
            }
            int bottom = library.owner.getZone(ZoneType.Library).size() - library.bottom.size();
            for (int i = 0; i < library.bottom.size(); i++) {
                var memory = new Memory(library.bottom.get(i), library.zone);
                positioned.merge(memory, 1, Integer::sum);
                rows.add(row("remembered", memory, ids, 1, bottom + i));
            }
        }
        positioned.forEach(this::recordDisclosure);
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
                deckFaces.put(card.getName(), Face.of(card));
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
