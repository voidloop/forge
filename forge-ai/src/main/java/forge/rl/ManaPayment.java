package forge.rl;

import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import static forge.rl.Choices.row;

final class ManaPayment {
    private final Choices choices;
    private final Player player;
    private final Plays plays;

    ManaPayment(Choices choices, Plays plays) {
        this.choices = choices;
        player = choices.player;
        this.plays = plays;
    }

    boolean pay(ManaCostBeingPaid cost, SpellAbility ability, String prompt, ManaConversionMatrix matrix, boolean effect) {
        var pool = player.getManaPool();
        if (matrix != null) pool.applyCardMatrix(matrix);
        // CR 118.3c. A forced cast need not activate mana abilities, but must use sufficient floating mana.
        boolean mandatory = ability.getPayCosts().isMandatory() && canPayFromPool(cost, ability);
        player.pushPaidForSA(ability);
        ability.setManaCostBeingPaid(cost);
        int life = 0;
        try {
            while (!cost.isPaid()) {
                var menu = new ArrayList<Map<String, Object>>();
                var usable = new ArrayList<Mana>();
                for (var mana : pool) {
                    if (canSpend(mana, ability, cost)) {
                        usable.add(mana);
                        menu.add(Choices.manaRow(mana));
                    }
                }
                var abilities = plays.manaAbilities(ability);
                for (var source : abilities) {
                    int slot = source.getHostCard().getSpellAbilities().indexOf(source);
                    menu.add(Plays.describe(source, "activate_mana", slot, 0));
                }
                if (player.canPayLife(life + 2, effect, ability)) {
                    boolean black = player.hasKeyword("PayLifeInsteadOf:B") && cost.hasAnyKind(ManaAtom.BLACK);
                    for (var shard : cost.getDistinctShards()) {
                        if (shard.isPhyrexian() || black && shard.isBlack() && shard != ManaCostShard.COLORED_X) {
                            menu.add(row("pay_life", "shard", shard, "amount", 2));
                        }
                    }
                }
                if (!mandatory) menu.add(row("cancel"));
                var remaining = new LinkedHashMap<String, Object>();
                for (var shard : cost.getDistinctShards()) remaining.put(shard.name(), cost.getUnpaidShards(shard));
                int index = choices.pick("pay_mana", ability, prompt, menu, "remaining", remaining,
                        "paid", ability.getPayingMana().stream().map(Choices::manaRow).toList(),
                        "life", life, "cancel", !mandatory);
                var action = menu.get(index);
                switch ((String) action.get("kind")) {
                    case "cancel" -> { return false; }
                    case "pay_life" -> {
                        var shard = (ManaCostShard) action.get("shard");
                        cost.decreaseShard(shard, 1);
                        if (shard.isPhyrexian()) ability.setSpendPhyrexianMana(true);
                        life += 2;
                    }
                    case "spend_mana" -> {
                        var mana = usable.get(index);
                        if (!pool.tryPayCostWithMana(ability, cost, mana, false)) {
                            throw new IllegalStateException("Forge rejected selected pool mana");
                        }
                        ability.getPayingMana().add(mana);
                    }
                    case "activate_mana" -> {
                        var source = abilities.get(index - usable.size());
                        // Keep a filter's input and output per activation. Retain the
                        // ability ID so Forge blocks only that source during its payment.
                        if (source.getPayCosts().hasManaCost() && !source.getPayCosts().hasTapCost()) {
                            source = source.copy(source.getHostCard(), true);
                        }
                        if (plays.play(source)) {
                            // Keep production separate from spending. Forge needs this list to refund a cancelled cast.
                            ability.getPayingManaAbilities().add(source);
                        }
                        if (matrix != null) pool.applyCardMatrix(matrix);
                    }
                }
            }
            if (life == 0) return true;
            if (!player.payLife(life, ability, effect)) return false;
            plays.irreversibleCost = true;
            return true;
        } finally {
            ability.setManaCostBeingPaid(null);
            player.popPaidForSA();
        }
    }

    private boolean canSpend(Mana mana, SpellAbility ability, ManaCostBeingPaid cost) {
        return mana.meetsManaRestrictions(ability)
                && ability.allowsPayingWithShard(mana.getSourceCard(), mana.getColor())
                && cost.isNeeded(mana, player.getManaPool());
    }

    private boolean canPayFromPool(ManaCostBeingPaid cost, SpellAbility ability) {
        var trial = new ManaCostBeingPaid(cost);
        for (var mana : player.getManaPool()) {
            if (canSpend(mana, ability, trial)) trial.payMana(mana, player.getManaPool());
        }
        return trial.isPaid();
    }

    Map<Card, ManaCostShard> convoke(SpellAbility sa, ManaCost mana, CardCollectionView cards,
                                    boolean artifacts, boolean creatures, Integer limit) {
        var cost = new ManaCostBeingPaid(mana);
        var chosen = new LinkedHashMap<Card, ManaCostShard>();
        while (!cost.isPaid() && (limit == null || chosen.size() < limit)) {
            var menu = new ArrayList<Map<String, Object>>();
            menu.add(row("done"));
            for (var card : cards) {
                if (chosen.containsKey(card)) continue;
                // Improvise and waterbend reduce only generic cost.
                var shards = new ArrayList<ManaCostShard>();
                var generic = new ManaCostBeingPaid(cost).payManaViaConvoke(MagicColor.COLORLESS);
                if (generic != null) shards.add(generic);
                if (!artifacts && creatures) {
                    for (var color : card.getColor()) {
                        var shard = new ManaCostBeingPaid(cost).payManaViaConvoke(color.getColorMask());
                        if (shard != null && !shards.contains(shard)) shards.add(shard);
                    }
                }
                for (var shard : shards) menu.add(row("tap", "source", card, "shard", shard));
            }
            int index = choices.pick("convoke", sa, "Tap to reduce cost", menu,
                    "remaining", cost.toString(), "selected", chosen.keySet(), "max", limit);
            if (index == 0) break;
            var option = menu.get(index);
            var shard = (ManaCostShard) option.get("shard");
            cost.decreaseShard(shard, 1);
            chosen.put((Card) option.get("source"), shard);
        }
        // CostAdjustment taps immediately. Forge only tracks ordinary convoke for its refund.
        if (!chosen.isEmpty()) plays.irreversibleCost = true;
        return chosen;
    }
}
