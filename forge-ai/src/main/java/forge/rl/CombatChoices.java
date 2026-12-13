package forge.rl;

import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.combat.AttackingBand;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.util.Localizer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static forge.rl.Choices.row;

/** Edit the native declaration until Forge accepts it as a whole. */
final class CombatChoices {
    private final Choices choices;
    private boolean divideNextAttack;

    CombatChoices(Choices choices) {
        this.choices = choices;
    }

    void declareAttackers(Player attacking, Combat combat) {
        var limits = combat.getAttackConstraints().getGlobalRestrictions();
        while (true) {
            var options = new ArrayList<Map<String, Object>>();
            if (CombatUtil.validateAttackers(combat)) options.add(row("done"));
            for (var card : attacking.getCreaturesInPlay()) {
                if (combat.isAttacking(card)) {
                    options.add(row("undo", "source", card));
                    continue;
                }
                for (var defender : combat.getDefenders()) {
                    if (!CombatUtil.canAttack(card, defender)) continue;
                    var cost = CombatUtil.getAttackCost(attacking.getGame(), card, defender);
                    var attack = row("attack", "source", card, "defender", defender);
                    if (cost != null) attack.put("cost", cost.toSimpleString());
                    var max = limits.getDefenderMax().get(defender);
                    if (max != null) attack.put("defender_max", max);
                    options.add(attack);
                    for (var band : combat.getAttackingBandsOf(defender)) {
                        if (!band.isEmpty() && band.canJoinBand(card)) {
                            var join = new LinkedHashMap<>(attack);
                            join.put("band", band.getAttackers().getFirst());
                            options.add(join);
                        }
                    }
                }
            }
            int index = choices.pick("attackers", null, "Declare attackers", options,
                    "player", attacking, "max", limits.getMax(), "bands", bands(combat));
            var selected = options.get(index);
            if ("done".equals(selected.get("kind"))) return;
            var card = (Card) selected.get("source");
            if ("undo".equals(selected.get("kind"))) {
                combat.removeFromCombat(card);
            } else {
                var band = combat.getBandOfAttacker((Card) selected.get("band"));
                combat.addAttacker(card, (GameEntity) selected.get("defender"), band);
            }
        }
    }

    void declareBlockers(Player defending, Combat combat) {
        while (true) {
            var options = new ArrayList<Map<String, Object>>();
            if (CombatUtil.validateBlocks(combat, defending) == null) options.add(row("done"));
            var limits = new ArrayList<Map<String, Object>>();
            for (var attacker : combat.getAttackers()) {
                var range = StaticAbilityCantAttackBlock.getMinMaxBlocker(attacker, defending);
                limits.add(row("if_blocked", "attacker", attacker, "min", range.getLeft(), "max", range.getRight()));
                for (var blocker : defending.getCreaturesInPlay()) {
                    if (combat.isBlocking(blocker, attacker)) {
                        options.add(row("undo", "source", blocker, "attacker", attacker));
                    } else if (CombatUtil.canBlock(attacker, blocker, combat)) {
                        var block = row("block", "source", blocker, "attacker", attacker);
                        var cost = CombatUtil.getBlockCost(defending.getGame(), blocker, attacker);
                        if (cost != null) block.put("cost", cost.toSimpleString());
                        options.add(block);
                    }
                }
            }
            int index = choices.pick("blockers", null, "Declare blockers", options,
                    "player", defending, "limits", limits, "bands", bands(combat));
            var selected = options.get(index);
            if ("done".equals(selected.get("kind"))) return;
            var attacker = (Card) selected.get("attacker");
            var blocker = (Card) selected.get("source");
            if ("undo".equals(selected.get("kind"))) {
                combat.removeBlockAssignment(attacker, blocker);
            } else {
                combat.addBlocker(attacker, blocker);
            }
        }
    }

    private static List<CardCollectionView> bands(Combat combat) {
        return combat.getAttackingBands().stream().map(AttackingBand::getAttackers)
                .filter(cards -> cards.size() > 1).toList();
    }

    boolean confirmStaticApplication(Card host, PlayerActionConfirmMode mode, String message) {
        boolean answer = choices.confirm("confirm_static", null, message, "source", host, "mode", mode);
        // Forge uses the same mode for three different questions. overrideOrder also applies
        // to ordinary combat, so it cannot tell us whether this permission was accepted.
        if (mode == PlayerActionConfirmMode.AlternativeDamageAssignment && host.isAttacking()
                && message.equals(Localizer.getInstance().getMessage("lblAssignCombatDamageAsChoose", host.getTranslatedName()))) {
            divideNextAttack = answer;
        }
        return answer;
    }

    Map<Card, Integer> assignCombatDamage(Card source, CardCollectionView blockers, CardCollectionView remaining,
                                          int damage, GameEntity defender, boolean overrideOrder) {
        // Combat gives a blocker a defender only after the optional division was accepted.
        boolean divide = remaining == null ? defender != null && source.getView().getCurrentState().hasDivideDamage()
                : divideNextAttack;
        divideNextAttack = false;
        var assigned = new LinkedHashMap<Card, Integer>();
        if (damage <= 0) return assigned;
        if (blockers.isEmpty()) {
            if (defender != null) assigned.put(null, damage);
            return assigned;
        }
        boolean trample = defender != null && source.hasKeyword(Keyword.TRAMPLE);
        if (blockers.size() == 1 && !divide && !trample) {
            assigned.put(blockers.getFirst(), damage);
            return assigned;
        }

        // For trample over planeswalkers, Combat appends the attacked planeswalker to the
        // blockers and passes its controller as defender. It still comes after every blocker.
        var walker = remaining != null && source.hasKeyword("Trample:Planeswalker")
                ? source.getGame().getCombat().getDefenderByAttacker(source) : null;
        boolean deathtouch = source.hasKeyword(Keyword.DEATHTOUCH);
        int left = damage;
        while (true) {
            var options = new ArrayList<Map<String, Object>>();
            var limits = new ArrayList<Map<String, Object>>();
            boolean allLethal = true;
            for (var card : blockers) {
                int previous = card.getTotalAssignedDamage();
                int lethal = card == walker ? card.getCurrentLoyalty() - previous : card.getExcessDamageValue(deathtouch);
                int needed = Math.max(0, lethal - assigned.getOrDefault(card, 0));
                limits.add(row("lethal", "target", card, "needed", needed, "previously_assigned", previous));
                if (left > 0 && (allLethal || overrideOrder && card != walker)) {
                    offerDamage(options, source, card, left, needed);
                }
                allLethal &= needed == 0;
            }
            if (left == 0) {
                options.add(row("done"));
            } else if (divide || trample && allLethal) {
                offerDamage(options, source, defender, left, 0);
            }
            if (!assigned.isEmpty()) options.add(row("undo"));
            if (remaining != null && remaining.size() > 1 && source.isAttacking()) options.add(row("skip"));
            var amounts = new ArrayList<Map<String, Object>>();
            assigned.forEach((card, amount) -> amounts.add(row("damage",
                    "target", card == null ? defender : card, "amount", amount)));
            int index = choices.pick("combat_damage", null, "Assign combat damage", options,
                    "source", source, "damage", damage, "remaining", left, "assigned", amounts,
                    "defender", defender, "limits", limits, "ordered", !overrideOrder, "pending_sources", remaining);
            var selected = options.get(index);
            switch ((String) selected.get("kind")) {
                case "done" -> { return assigned; }
                case "skip" -> { return null; } // Forge moves this attacker to the end of the queue.
                case "undo" -> {
                    assigned.clear();
                    left = damage;
                }
                case "damage" -> {
                    var target = selected.get("target");
                    int amount = (int) selected.get("amount");
                    // Forge uses a null key for the defender, including a planeswalker or battle.
                    assigned.merge(target == defender ? null : (Card) target, amount, Integer::sum);
                    left -= amount;
                }
            }
        }
    }

    private static void offerDamage(List<Map<String, Object>> options, Card source, GameEntity target, int left, int lethal) {
        // One point at a time permits any division. Lethal and all remaining are native UI shortcuts.
        options.add(row("damage", "source", source, "target", target, "amount", 1));
        if (lethal > 1 && lethal < left) {
            options.add(row("damage", "source", source, "target", target, "amount", lethal));
        }
        if (left > 1) options.add(row("damage", "source", source, "target", target, "amount", left));
    }
}
