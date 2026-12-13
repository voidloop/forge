package forge.rl;

import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.CardUtil;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetChoices;
import forge.game.staticability.StaticAbilityMustTarget;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.util.Aggregates;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static forge.rl.Choices.row;

/** Forge calls the controller once for each targeting step of a spell or ability. */
final class TargetChoicesRl {
    private final Choices choices;

    TargetChoicesRl(Choices choices) {
        this.choices = choices;
    }

    boolean chooseTargetsFor(SpellAbility sa) {
        var restrictions = sa.getTargetRestrictions();
        if (restrictions.isRandomTarget()) {
            var candidates = restrictions.getAllCandidates(sa);
            int max = Math.min(candidates.size(), sa.getMaxTargets());
            if (max < sa.getMinTargets()) return false;
            if (max == 0) return true;
            int count = restrictions.isRandomNumTargets()
                    ? Aggregates.randomInt(Math.max(1, sa.getMinTargets()), max) : sa.getMinTargets();
            for (int i = 0; i < count; i++) {
                var target = Aggregates.random(candidates);
                sa.getTargets().add(target);
                candidates.remove(target);
            }
        } else if (!selectTargets(sa, null, null, false)) {
            return false;
        }

        int remaining = sa.getStillToDivide();
        int count = sa.getTargets().size();
        if (remaining > 0 && count > 0) {
            if (sa.hasParam("DividedUpTo")) {
                remaining = choices.number("divide", sa, "Total to distribute", count, remaining, false);
            }
            for (var target : sa.getTargets()) {
                // Reserve at least one unit for each remaining target.
                count--;
                int max = remaining - count;
                int amount = count == 0 || max == 1 ? max : choices.number("divide", sa,
                        "Amount for this target", 1, max, false, "target", target, "remaining", remaining);
                sa.addDividedAllocation(target, amount);
                remaining -= amount;
            }
        }
        return true;
    }

    TargetChoices chooseNewTargetsFor(SpellAbility ability, Predicate<GameObject> filter, boolean optional) {
        var sa = ability instanceof WrappedAbility wrapper ? wrapper.getWrappedAbility() : ability;
        if (!sa.usesTargeting()) return null;
        var old = sa.getTargets();
        sa.clearTargets();
        if (selectTargets(sa, old, filter, optional)) return sa.getTargets();
        sa.setTargets(old);
        return null;
    }

    private boolean selectTargets(SpellAbility sa, TargetChoices old, Predicate<GameObject> filter, boolean optional) {
        var restrictions = sa.getTargetRestrictions();
        var selected = sa.getTargets();
        int min = old == null ? sa.getMinTargets() : old.size();
        int max = old == null ? sa.getMaxTargets() : old.size();
        if (old == null && sa.isDividedAsYouChoose()) {
            max = Math.min(max, sa.getStillToDivide());
            if (max == 0) return sa.isMinTargetChosen();
        }
        // A redirection can reassign the original portions, but cannot repartition them.
        List<Integer> amounts = old == null || !sa.isDividedAsYouChoose()
                ? List.of() : old.stream().map(old::getDividedValue).toList();
        var portions = new ArrayList<>(amounts);
        boolean cancel = optional || !(sa.isTrigger() || restrictions.getMandatory());
        // A must-target effect can be satisfied by a different step of the same spell.
        // SpellAbility.setupTargets checks the complete chain after all steps.
        boolean filterMustTarget = old == null && sa.getAllTargetChoices().size() == 1;
        restrictions.applyTargetTextChanges(sa);
        if (min > max) return false;
        while (selected.size() < max) {
            var available = candidates(sa, filterMustTarget, filter);
            int needed = min - selected.size();
            if (needed > 1) {
                if (needed > available.size()) return false;
                // Individual candidates need not form a legal group. A forced trigger
                // with no such group would otherwise offer only an endless undo loop.
                var spell = sa instanceof WrappedAbility wrapper ? wrapper.getWrappedAbility() : sa;
                var trial = spell.copy(spell.getHostCard(), true);
                available.removeIf(next -> !canComplete(trial, next, needed - 1, filterMustTarget, filter));
            }
            if (selected.isEmpty() && available.isEmpty() && min > 0) return false;
            var menu = new ArrayList<Map<String, Object>>();
            for (var target : available) {
                menu.add(row("target", "target", target));
            }
            if (selected.size() >= min) menu.add(row("done"));
            if (cancel) menu.add(row("cancel"));
            if (!selected.isEmpty()) menu.add(row("undo", "target", selected.get(selected.size() - 1)));
            int index = choices.pick("target", sa, restrictions.getVTSelection(), menu,
                    "min", min, "max", max, "cancel", cancel, "selected", selected,
                    "parent_targets", sa.getUniqueTargets(), "divided_total", sa.getDividedValue(),
                    "previous_targets", old == null ? List.of() : old, "previous_amounts", amounts);
            switch ((String) menu.get(index).get("kind")) {
                case "done" -> { return true; }
                case "cancel" -> { return false; }
                case "undo" -> {
                    var target = selected.get(selected.size() - 1);
                    if (sa.getDividedValue(target) != null) portions.add(sa.getDividedValue(target));
                    selected.remove(target);
                }
                case "target" -> {
                    var target = available.get(index);
                    if (!portions.isEmpty()) {
                        var values = portions.stream().distinct().sorted().toList();
                        Integer value = values.size() == 1 ? values.get(0) : choices.one("divide", sa,
                                "Assign an original amount", values, true, "target", target, "remaining_amounts", portions);
                        if (value == null) continue;
                        sa.addDividedAllocation(target, value);
                        portions.remove(value);
                    }
                    selected.add(target);
                }
            }
        }
        return selected.size() >= min;
    }

    private boolean canComplete(SpellAbility trial, GameObject next, int remaining,
                                boolean filterMustTarget, Predicate<GameObject> filter) {
        trial.getTargets().add(next);
        var choices = candidates(trial, filterMustTarget, filter);
        boolean possible = choices.size() >= remaining && (remaining == 1 || choices.stream()
                .anyMatch(target -> canComplete(trial, target, remaining - 1, filterMustTarget, filter)));
        trial.getTargets().remove(next);
        return possible;
    }

    private List<GameObject> candidates(SpellAbility sa, boolean filterMustTarget, Predicate<GameObject> filter) {
        var available = candidates(sa, filterMustTarget);
        if (filter != null) available.removeIf(filter.negate());
        return available;
    }

    private List<GameObject> candidates(SpellAbility sa, boolean filterMustTarget) {
        var game = choices.player.getGame();
        var available = new ArrayList<GameObject>();
        // As in the human controller, mixed-zone prompts target cards. Stack-only
        // prompts select individual spells and abilities, even with a shared source.
        if (sa.getTargetRestrictions().getZone().equals(List.of(ZoneType.Stack))) {
            for (var item : game.getStack()) {
                var spell = item.getSpellAbility();
                if (!sa.getTargets().contains(spell) && sa.canTarget(spell)) available.add(spell);
            }
            return available;
        }
        var cards = CardUtil.getValidCardsToTarget(sa);
        boolean required = filterMustTarget && StaticAbilityMustTarget.filterMustTargetCards(choices.player, cards, sa);
        available.addAll(cards);
        if (!required) {
            for (var player : game.getPlayers()) {
                if (!sa.getTargets().contains(player) && sa.canTarget(player)) available.add(player);
            }
        }
        if (sa.isSpell() && sa.getHostCard().isAura()) {
            available.removeIf(target -> !((GameEntity) target).canBeAttached(sa.getHostCard(), sa));
        }
        return available;
    }

    Pair<SpellAbilityStackInstance, GameObject> chooseTarget(SpellAbility sa,
            List<Pair<SpellAbilityStackInstance, GameObject>> targets) {
        if (targets.isEmpty()) return null;
        var menu = new ArrayList<Map<String, Object>>();
        for (var target : targets) {
            var step = target.getLeft().getSpellAbility();
            int part = 0;
            while (step.getParent() != null) {
                step = step.getParent();
                part++;
            }
            menu.add(row("target", "stack", step, "part", part, "target", target.getRight()));
        }
        return targets.get(choices.pick("target", sa, "Select a target to change", menu, "min", 1, "max", 1));
    }
}
