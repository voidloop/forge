package forge.rl;

import com.google.common.collect.ArrayListMultimap;
import forge.StaticData;
import forge.ai.PlayerControllerAi;
import forge.card.ICardFace;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.player.PlayerController;
import forge.game.trigger.WrappedAbility;
import forge.game.undo.UndoManager;
import forge.game.zone.ZoneType;
import org.testng.annotations.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static forge.rl.DuelPosition.*;
import static org.testng.Assert.*;

public class PlayerControllerRlTest {
    private static int match(List<Map<String, Object>> actions, String field, Object value) {
        for (int i = 0; i < actions.size(); i++) {
            if (value.equals(actions.get(i).get(field))) return i;
        }
        throw new AssertionError("Missing " + field + " = " + value + " in " + actions);
    }

    @Test
    public void opponentNamingALandCannotDisableACreatureAbility() {
        var duel = create((state, actions) -> {
            assertEquals(stage(state), "priority");
            var land = ref(state, "Fabled Passage");
            var activations = actions.stream().filter(a -> land.equals(a.get("source"))).toList();
            assertEquals(activations.size(), 1);
            assertEquals(activations.get(0).get("mana_ability"), true);
            return match(actions, "source", ref(state, "Aang, Swift Savior"));
        });
        var aang = duel.add(duel.actor(), ZoneType.Battlefield, "Aang, Swift Savior");
        duel.add(duel.actor(), ZoneType.Battlefield, "Fabled Passage");
        assertEquals(nameLand(duel, duel.opponent()), "Fabled Passage");
        duel.game().getAction().checkStaticAbilities();
        assertSame(duel.choose().get(0).getHostCard(), aang);
    }

    @Test
    public void opponentCanNameALandEvenWhenTheAgentHasNone() {
        var duel = create((state, actions) -> { throw new AssertionError(stage(state)); });
        var face = StaticData.instance().getCommonCards().getFaceByName(nameLand(duel, duel.opponent()));
        assertTrue(face.getType().isLand());
    }

    @Test
    public void gymOffersEachLandNameOnceAcrossPages() {
        var offered = new ArrayList<String>();
        var duel = create((state, actions) -> {
            assertEquals(stage(state), "card_name");
            for (var row : actions) {
                if ("name".equals(row.get("kind"))) offered.add((String) row.get("value"));
            }
            if (actions.stream().anyMatch(a -> "next_page".equals(a.get("kind")))) {
                return index(actions, "next_page");
            }
            return match(actions, "value", offered.get(offered.size() - 1));
        });
        var chosen = nameLand(duel, duel.actor());
        var expected = StaticData.instance().getCommonCards().streamAllFaces()
                .filter(face -> face.getType().isLand()).map(ICardFace::getName).distinct().sorted().toList();
        assertEquals(offered, expected);
        assertEquals(chosen, expected.get(expected.size() - 1));
    }

    private static String nameLand(DuelPosition duel, Player owner) {
        var hamlet = duel.add(owner, ZoneType.Battlefield, "Petrified Hamlet");
        var name = hamlet.getTriggers().get(0).getOverridingAbility();
        name.setActivatingPlayer(owner);
        AbilityUtils.resolve(name);
        return hamlet.getNamedCard();
    }

    @Test
    public void graveyardLandOptionsFollowPermissionOrder() {
        var duel = create((state, actions) -> {
            assertEquals(actions.stream().filter(a -> "land".equals(a.get("kind"))).count(), 2L);
            return index(actions, "land");
        });
        var player = duel.actor();
        var first = duel.add(player, ZoneType.Battlefield, "Icetill Explorer");
        var second = duel.add(player, ZoneType.Battlefield, "Icetill Explorer");
        var land = duel.add(player, ZoneType.Graveyard, "Fabled Passage");
        duel.game().getAction().checkStaticAbilities();
        var permission = duel.choose().get(0).getMayPlay();
        assertSame(permission.getHostCard(), first);
        land.removeMayPlay(permission);
        land.setMayPlay(new PlayerCollection(player), false, null, false, true, permission);
        assertSame(duel.choose().get(0).getMayPlay().getHostCard(), second);
    }

    @Test
    public void legendRuleOffersBothOpeningCreaturesBeforeThereIsAPhase() {
        var duel = beforeFirstTurn((state, actions) -> {
            assertNull(((Map<?, ?>) state.get("game")).get("phase"));
            assertEquals(stage(state), "select");
            assertEquals(actions.size(), 2);
            assertNotEquals(actions.get(0).get("reference"), actions.get(1).get("reference"));
            return 1;
        });
        var first = duel.add(duel.actor(), ZoneType.Battlefield, "Quicksilver, Brash Blur");
        var second = duel.add(duel.actor(), ZoneType.Battlefield, "Quicksilver, Brash Blur");
        duel.game().getAction().checkStateEffects(true);
        assertTrue(second.isInPlay());
        assertTrue(duel.actor().getCardsIn(ZoneType.Graveyard).contains(first));
    }

    @Test
    public void humanSeatChoosesSourcesAndLeavesBothIslandsUntapped() {
        var script = new ArrayDeque<>(List.of("spell", "Forest", "spend_mana", "Plains", "spend_mana"));
        var duel = create((state, actions) -> {
            String next = script.remove();
            if ("priority".equals(stage(state))) return index(actions, next);
            assertEquals(stage(state), "pay_mana");
            var decision = (Map<?, ?>) state.get("decision");
            assertEquals(((Map<?, ?>) decision.get("ability")).get("source"), ref(state, "Mind Stone"));
            assertTrue(((Map<?, ?>) decision.get("remaining")).containsKey("GENERIC"));
            if ("spend_mana".equals(next)) return index(actions, next);
            return match(actions, "source", ref(state, next));
        });
        var player = duel.actor();
        assertSame(player.getController().getClass().getSuperclass(), PlayerController.class);
        assertFalse(player.isAI());
        assertTrue(duel.opponent().getController() instanceof PlayerControllerAi);
        var island1 = duel.add(player, ZoneType.Battlefield, "Island");
        var island2 = duel.add(player, ZoneType.Battlefield, "Island");
        var forest = duel.add(player, ZoneType.Battlefield, "Forest");
        var plains = duel.add(player, ZoneType.Battlefield, "Plains");
        duel.add(player, ZoneType.Hand, "Mind Stone");
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(script.isEmpty());
        assertTrue(forest.isTapped() && plains.isTapped());
        assertFalse(island1.isTapped() || island2.isTapped());
        duel.game().getStack().resolveStack();
        assertTrue(player.getCardsIn(ZoneType.Battlefield).stream().anyMatch(c -> c.getName().equals("Mind Stone")));
    }

    @Test
    public void cancellingAfterSacrificingRestoresTheCreatureAndAllowsRetry() {
        var script = new ArrayDeque<>(List.of("spell", "CostSacrifice", "CostPartMana", "card", "cancel",
                "spell", "CostSacrifice", "CostPartMana", "card", "activate_mana", "spend_mana"));
        var duel = create((state, actions) -> {
            String next = script.remove();
            if ("order_costs".equals(stage(state))) {
                var decision = (Map<?, ?>) state.get("decision");
                assertEquals(((Map<?, ?>) decision.get("ability")).get("source"), ref(state, "Village Rites"));
                return match(actions, "type", next);
            }
            return index(actions, next);
        });
        var player = duel.actor();
        var controller = player.getController();
        var lobby = (LobbyPlayerRl) player.getLobbyPlayer();
        var bear = duel.add(player, ZoneType.Battlefield, "Grizzly Bears");
        var swamp = duel.add(player, ZoneType.Battlefield, "Swamp");
        var rites = duel.add(player, ZoneType.Hand, "Village Rites");
        assertFalse(controller.playChosenSpellAbility(duel.choose().get(0)));
        assertEquals(lobby.takeFailedPlays(), 1);
        assertEquals(lobby.takeFailedPlays(), 0);
        assertTrue(player.getCardsIn(ZoneType.Hand).contains(rites));
        assertTrue(bear.isInPlay());
        assertTrue(player.getCardsIn(ZoneType.Graveyard).isEmpty());
        assertFalse(swamp.isTapped());
        assertTrue(controller.playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(script.isEmpty());
        assertTrue(swamp.isTapped());
        assertEquals(player.getCardsIn(ZoneType.Graveyard).getFirst().getName(), "Grizzly Bears");
        assertEquals(duel.game().getStack().size(), 1);
    }

    @Test
    public void decliningASacrificeNeedsNoRollbackBeforeTheCardIsPaid() {
        var plan = new ArrayDeque<>(List.of("CostPartMana", "CostSacrifice", "CostTap"));
        var duel = create((state, actions) -> switch (stage(state)) {
            case "priority" -> index(actions, "ability");
            case "order_costs" -> match(actions, "type", plan.remove());
            case "confirm_cost" -> index(actions, "no");
            default -> throw new AssertionError(state.get("decision").toString());
        });
        var land = duel.add(duel.actor(), ZoneType.Battlefield, "Fabled Passage");
        duel.game().getUndoManager().setMode(UndoManager.Mode.OFF);
        assertFalse(duel.actor().getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertTrue(land.isInPlay());
        assertFalse(land.isTapped());
        assertTrue(duel.game().getStack().isEmpty());
        assertEquals(((LobbyPlayerRl) duel.actor().getLobbyPlayer()).takeFailedPlays(), 1);
    }

    @Test
    public void cancellingAGraveyardSpellKeepsThePermissionToTryAgain() {
        var plan = new ArrayDeque<>(List.of("filter", "CostPartMana", "CostTap", "cancel",
                "filter", "CostPartMana", "CostTap", "cancel", "cancel"));
        var duel = create((state, actions) -> switch (stage(state)) {
            case "priority" -> {
                var spell = ref(state, "Plunder the Trollshaws");
                var available = actions.stream().filter(a -> spell.equals(a.get("source"))).toList();
                assertEquals(available.size(), 2, "Temporary permission and flashback");
                yield actions.indexOf(available.stream().filter(a -> a.get("alternative_cost") == null)
                        .findFirst().orElseThrow());
            }
            case "order_costs" -> match(actions, "type", plan.remove());
            case "pay_mana" -> "filter".equals(plan.remove())
                    ? match(actions, "mana_generic", 1) : index(actions, "cancel");
            default -> throw new AssertionError(state.get("decision").toString());
        });
        var player = duel.actor();
        var tablet = duel.add(player, ZoneType.Battlefield, "Tablet of Discovery");
        duel.add(player, ZoneType.Battlefield, "Conduit Pylons");
        duel.add(player, ZoneType.Library, "Plunder the Trollshaws");
        var mill = tablet.getTriggers().get(0).getOverridingAbility();
        mill.setActivatingPlayer(player);
        AbilityUtils.resolve(mill);
        duel.game().getAction().checkStaticAbilities();
        duel.game().getTriggerHandler().resetActiveTriggers();
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        duel.game().getAction().checkStateEffects(true);
        assertEquals(player.getCardsIn(ZoneType.Command).size(), 1);
        assertNotNull(duel.choose());
    }

    @Test
    public void cancellationWhileControllingAnOpponentIsReportedOnceToTheGym() {
        var duel = create((state, actions) -> {
            assertEquals(state.get("observer"), "p0");
            assertEquals(((Map<?, ?>) state.get("decision")).get("actor"), "p1");
            return switch (stage(state)) {
                case "priority" -> index(actions, "spell");
                case "pay_mana" -> index(actions, "cancel");
                default -> throw new AssertionError(state.get("decision").toString());
            };
        });
        var opponent = duel.opponent();
        duel.add(opponent, ZoneType.Hand, "Opt");
        duel.add(opponent, ZoneType.Battlefield, "Island");
        var ai = opponent.getController();
        long control = duel.game().getNextTimestamp();
        opponent.addController(control, duel.actor());
        var temporary = opponent.getController();
        assertFalse(temporary.playChosenSpellAbility(temporary.chooseSpellAbilityToPlay().get(0)));
        opponent.removeController(control);
        assertSame(opponent.getController(), ai);
        var lobby = (LobbyPlayerRl) duel.actor().getLobbyPlayer();
        assertEquals(lobby.takeFailedPlays(), 1);
        assertEquals(lobby.takeFailedPlays(), 0);
    }

    @Test
    public void colorlessManaIsVisibleBeforeSpendingIt() {
        var plan = new ArrayDeque<>(List.of("ability", "spell", "spend_mana"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            var observer = (Map<?, ?>) ((List<?>) state.get("players")).get(0);
            var pool = (Map<?, ?>) observer.get("mana_pool");
            assertEquals(pool.get("colorless"), "ability".equals(next) ? 0 : 1);
            if ("spend_mana".equals(next)) return match(actions, "color", "C");
            return index(actions, next);
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Battlefield, "Wastes");
        duel.add(player, ZoneType.Hand, "Sol Ring");
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertTrue(player.getManaPool().isEmpty());
    }

    @Test
    public void spendingSnowManaRemovesTheSelectedGreenUnit() {
        var script = new ArrayDeque<>(List.of("Forest", "Snow-Covered Forest", "spell", "spend_mana"));
        var duel = create((state, actions) -> {
            String next = script.remove();
            if (next.equals("spell")) return index(actions, next);
            if (next.equals("spend_mana")) {
                var mana = index(actions, next);
                assertEquals(actions.get(mana).get("snow"), true);
                return mana;
            }
            return match(actions, "source", ref(state, next));
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Battlefield, "Forest");
        duel.add(player, ZoneType.Battlefield, "Snow-Covered Forest");
        duel.add(player, ZoneType.Hand, "Icehide Golem");
        var controller = player.getController();
        assertTrue(controller.playChosenSpellAbility(duel.choose().get(0)));
        var snow = duel.choose().get(0);
        assertTrue(controller.playChosenSpellAbility(snow));
        assertTrue(controller.playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(script.isEmpty());
        assertEquals(player.getManaPool().totalMana(), 1);
        assertFalse(player.getManaPool().accountFor(snow.getManaPart()));
        assertFalse(player.getManaPool().iterator().next().isSnow());
    }

    @Test
    public void aSingleRemainingUnitCannotUndoAnActivationThatProducedTwo() {
        var plan = new ArrayDeque<>(List.of("ability", "spell", "spend_mana"));
        var duel = create((state, actions) -> index(actions, plan.remove()));
        var player = duel.actor();
        duel.add(player, ZoneType.Battlefield, "Sol Ring");
        duel.add(player, ZoneType.Hand, "Sol Ring");
        var ring = duel.choose().get(0);
        assertTrue(player.getController().playChosenSpellAbility(ring));
        assertEquals(player.getManaPool().totalMana(), 2);
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertFalse(player.getManaPool().accountFor(ring.getManaPart()));
        assertEquals(player.getManaPool().totalMana(), 1);
    }

    @Test
    public void cancellingAfterTwoActivationsOfTheSameManaFilterRefundsBoth() {
        var plan = new ArrayDeque<>(List.of("spell", "Forest", "Bog Initiate", "spend_mana",
                "Bog Initiate", "spend_mana", "cancel"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if ("Bog Initiate".equals(next) || "Forest".equals(next)) {
                var source = ref(state, next);
                var activation = actions.stream().filter(a -> source.equals(a.get("source"))
                        && "activate_mana".equals(a.get("kind"))).findFirst().orElseThrow();
                return actions.indexOf(activation);
            }
            if ("spend_mana".equals(next)) {
                assertFalse(actions.stream().anyMatch(a -> "activate_mana".equals(a.get("kind"))));
            }
            return index(actions, next);
        });
        var player = duel.actor();
        var forest = duel.add(player, ZoneType.Battlefield, "Forest");
        duel.add(player, ZoneType.Battlefield, "Bog Initiate");
        duel.add(player, ZoneType.Hand, "Mind Stone");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertFalse(forest.isTapped());
        assertTrue(player.getManaPool().isEmpty());
    }

    @Test
    public void refusingAPaymentDuringResolutionCannotRefundTheOriginalCast() {
        var plan = new ArrayDeque<>(List.of("spell", "target", "reflected", "Plains", "spend_mana",
                "Island", "spend_mana", "cancel"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if ("Plains".equals(next) || "Island".equals(next)) return match(actions, "source", ref(state, next));
            if ("reflected".equals(next)) {
                var reflected = actions.stream().filter(a -> "activate_mana".equals(a.get("kind"))
                        && a.get("description").toString().contains("exiled")).findFirst().orElseThrow();
                return actions.indexOf(reflected);
            }
            return index(actions, next);
        });
        var player = duel.actor();
        var bear = duel.add(player, ZoneType.Hand, "Grizzly Bears");
        var spell = AbilityUtils.getBasicSpellsFromPlayEffect(bear, player).get(0);
        spell.setHostCard(duel.game().getAction().moveToStack(bear, spell));
        duel.game().getStack().add(spell);
        var pit = duel.add(player, ZoneType.Battlefield, "Pit of Offerings");
        duel.add(player, ZoneType.Battlefield, "Island");
        duel.add(player, ZoneType.Battlefield, "Plains");
        duel.add(player, ZoneType.Hand, "No More Lies");
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(pit.isTapped());
        duel.game().getStack().resolveStack();
        assertTrue(plan.isEmpty());
        assertTrue(pit.isTapped());
        assertEquals(player.getCardsIn(ZoneType.Exile).size(), 1);
    }

    @Test
    public void cancellationAlsoRefundsLifeSpentOnPhyrexianMana() {
        var script = new ArrayDeque<>(List.of("ability", "CostPartMana", "CostSacrifice", "pay_life", "pay_life", "cancel"));
        var duel = create((state, actions) -> {
            var next = script.remove();
            if ("order_costs".equals(stage(state))) return match(actions, "type", next);
            if ("cost".equals(stage(state))) {
                var actor = (Map<?, ?>) ((List<?>) state.get("players")).get(0);
                assertEquals(actor.get("life"), 16);
            }
            return index(actions, next);
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Battlefield, "Zopandrel, Hunger Dominus");
        duel.add(player, ZoneType.Battlefield, "Grizzly Bears");
        duel.add(player, ZoneType.Battlefield, "Grizzly Bears");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(script.isEmpty());
        assertEquals(player.getLife(), 20);
        assertEquals(player.getCreaturesInPlay().size(), 3);
    }

    @Test
    public void cancellingAfterPayingLifeRestoresItEvenIfThePermissionIsGone() {
        String permission = "K'rrik, Son of Yawgmoth";
        var plan = new ArrayDeque<>(List.of("spell", "CostPartMana", "CostSacrifice",
                "pay_life", "activate_mana", "sacrifice", "spend_mana", "cancel"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if ("order_costs".equals(stage(state))) return match(actions, "type", next);
            if ("sacrifice".equals(next)) return match(actions, "reference", ref(state, permission));
            if ("cancel".equals(next)) {
                var actor = (Map<?, ?>) ((List<?>) state.get("players")).get(0);
                assertEquals(actor.get("life"), 18);
            }
            return index(actions, next);
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Hand, "Altar's Reap");
        duel.add(player, ZoneType.Battlefield, "Ashnod's Altar");
        duel.add(player, ZoneType.Battlefield, "Grizzly Bears");
        var source = duel.add(player, ZoneType.Battlefield, permission);
        duel.game().getAction().checkStaticAbilities();
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertEquals(player.getLife(), 20);
        assertTrue(source.isInPlay());
        assertTrue(player.getManaPool().isEmpty());
    }

    @Test
    public void decliningALaterCostReturnsTheCardsUsedForDelve() {
        var plan = new ArrayDeque<>(List.of("spell", "target", "CostPartMana", "CostPayLife",
                "card", "card", "card", "card", "activate_mana", "spend_mana", "no"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if ("order_costs".equals(stage(state))) return match(actions, "type", next);
            return index(actions, next);
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Hand, "Murderous Cut");
        duel.add(duel.opponent(), ZoneType.Battlefield, "Terror of the Peaks");
        var swamp = duel.add(player, ZoneType.Battlefield, "Swamp");
        for (int i = 0; i < 4; i++) duel.add(player, ZoneType.Graveyard, "Forest");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(plan.isEmpty());
        assertTrue(player.getCardsIn(ZoneType.Exile).isEmpty());
        assertEquals(player.getCardsIn(ZoneType.Graveyard).size(), 4);
        assertFalse(swamp.isTapped());
        assertEquals(player.getLife(), 20);
    }

    @Test
    public void multipleXSymbolsCannotOverflowIntoAFreeCost() {
        var duel = create((state, actions) -> {
            if ("priority".equals(stage(state))) return index(actions, "spell");
            assertEquals(stage(state), "announce");
            assertEquals(((Map<?, ?>) state.get("decision")).get("max"), (Integer.MAX_VALUE - 1) / 2);
            return index(actions, "cancel");
        });
        duel.add(duel.actor(), ZoneType.Hand, "Valgavoth's Onslaught");
        assertFalse(duel.actor().getController().playChosenSpellAbility(duel.choose().get(0)));
    }

    @Test
    public void exileDeterminesTheManaDueEvenWhenThePrintedAmountIsZero() {
        var duel = create((state, actions) -> {
            return switch (stage(state)) {
                case "priority" -> index(actions, "ability");
                case "order_costs" -> {
                    assertEquals(actions.stream().map(a -> a.get("type")).toList(), List.of("CostExile"));
                    yield 0;
                }
                case "cost" -> index(actions, "card");
                case "pay_mana" -> {
                    var decision = (Map<?, ?>) state.get("decision");
                    assertEquals(decision.get("remaining"), Map.of("GREEN", 1, "GENERIC", 1));
                    yield index(actions, "cancel");
                }
                default -> throw new AssertionError(state.get("decision").toString());
            };
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Battlefield, "Back from the Brink");
        duel.add(player, ZoneType.Graveyard, "Grizzly Bears");
        assertFalse(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(player.getCardsIn(ZoneType.Exile).isEmpty());
        assertTrue(duel.game().getStack().isEmpty());
    }

    @Test
    public void xAndTargetAreExplicitAndAPartialPaymentCanBeCancelled() {
        var script = new ArrayDeque<>(List.of("spell", "5", "p1", "activate_mana", "spend_mana", "cancel",
                "spell", "2", "p0", "activate_mana", "spend_mana", "activate_mana", "spend_mana",
                "activate_mana", "spend_mana"));
        var duel = create((state, actions) -> {
            var next = script.remove();
            return switch (stage(state)) {
                case "announce" -> match(actions, "value", Integer.valueOf(next));
                case "target" -> match(actions, "target", next);
                default -> index(actions, next);
            };
        });
        var player = duel.actor();
        var controller = player.getController();
        duel.add(player, ZoneType.Hand, "Blaze");
        for (int i = 0; i < 3; i++) duel.add(player, ZoneType.Battlefield, "Mountain");
        assertFalse(controller.playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(player.getCardsIn(ZoneType.Battlefield).stream().noneMatch(c -> c.isTapped()));
        assertTrue(player.getManaPool().isEmpty());
        assertTrue(controller.playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(script.isEmpty());
        duel.game().getStack().resolveStack();
        assertEquals(player.getLife(), 18);
        assertEquals(duel.opponent().getLife(), 20);
    }

    @Test
    public void modeDeterminesTheTargetsAndTheNativeEffect() {
        var duel = create((state, actions) -> {
            return switch (stage(state)) {
                case "priority" -> index(actions, "spell");
                case "mode" -> {
                    assertEquals(actions.size(), 2);
                    assertTrue(actions.get(1).get("description").toString().contains("Destroy target artifact"));
                    yield 1;
                }
                case "target" -> match(actions, "target", ref(state, "Mind Stone"));
                case "pay_mana" -> 0;
                default -> throw new AssertionError(state.get("decision").toString());
            };
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Hand, "Abrade");
        duel.add(player, ZoneType.Battlefield, "Mountain");
        duel.add(player, ZoneType.Battlefield, "Mountain");
        duel.add(duel.opponent(), ZoneType.Battlefield, "Mind Stone");
        var bears = duel.add(duel.opponent(), ZoneType.Battlefield, "Grizzly Bears");
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        duel.game().getStack().resolveStack();
        assertEquals(duel.opponent().getCardsIn(ZoneType.Graveyard).getFirst().getName(), "Mind Stone");
        assertTrue(bears.isInPlay());
    }

    @Test
    public void flashbackUsesTheSelectedMountainAndTarget() {
        var duel = create((state, actions) -> switch (stage(state)) {
            case "priority" -> match(actions, "alternative_cost", "Flashback");
            case "target" -> match(actions, "target", "p1");
            case "order_costs" -> 0;
            case "replacement" -> index(actions, "replacement");
            case "cost" -> match(actions, "reference", ref(state, "Snow-Covered Mountain"));
            default -> throw new AssertionError(state.get("decision").toString());
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Graveyard, "Lava Dart");
        var basic = duel.add(player, ZoneType.Battlefield, "Mountain");
        duel.add(player, ZoneType.Battlefield, "Snow-Covered Mountain");
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        assertTrue(basic.isInPlay());
        assertEquals(player.getCardsIn(ZoneType.Graveyard).getFirst().getName(), "Snow-Covered Mountain");
        duel.game().getStack().resolveStack();
        assertEquals(duel.opponent().getLife(), 19);
        assertEquals(player.getCardsIn(ZoneType.Exile).getFirst().getName(), "Lava Dart");
    }

    @Test
    public void erodeOffersTheSearchAfterItsTargetHasLeftTheBattlefield() {
        var duel = create((state, actions) -> {
            if ("search".equals(stage(state))) return match(actions, "reference", ref(state, "Forest"));
            assertEquals(stage(state), "confirm");
            var decision = (Map<?, ?>) state.get("decision");
            var ability = (Map<?, ?>) decision.get("ability");
            var target = (Map<?, ?>) ((List<?>) ability.get("targets")).get(0);
            assertEquals(target.get("kind"), "card");
            assertNull(target.get("reference"));
            return index(actions, "yes");
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Library, "Forest");
        var card = duel.add(duel.opponent(), ZoneType.Hand, "Erode");
        var spell = AbilityUtils.getBasicSpellsFromPlayEffect(card, duel.opponent()).get(0);
        spell.getTargets().add(duel.add(player, ZoneType.Battlefield, "Grizzly Bears"));
        spell.setHostCard(duel.game().getAction().moveToStack(card, spell));
        duel.game().getStack().add(spell);
        duel.game().getStack().resolveStack();
        assertEquals(player.getCardsIn(ZoneType.Graveyard).getFirst().getName(), "Grizzly Bears");
        assertEquals(player.getCardsIn(ZoneType.Battlefield).getFirst().getName(), "Forest");
    }

    @Test
    public void aBatRevealsTheHandThenOnlyTheExiledCardStaysVisible() {
        var duel = create((state, actions) -> switch (stage(state)) {
            case "target" -> match(actions, "target", "p1");
            case "select" -> match(actions, "reference", "p0");
            case "search" -> {
                assertNotNull(ref(state, "Forest"));
                yield match(actions, "reference", ref(state, "Shared Roots"));
            }
            case "priority" -> {
                assertFalse(state.get("cards").toString().contains("Forest"));
                assertNotNull(ref(state, "Shared Roots"));
                var remembered = (List<?>) state.get("knowledge");
                assertEquals(remembered.size(), 1);
                var land = (Map<?, ?>) remembered.get(0);
                assertEquals(land.get("name"), "Forest");
                assertEquals(land.get("zone"), "hand");
                yield index(actions, "pass");
            }
            default -> throw new AssertionError(state.get("decision").toString());
        });
        var player = duel.actor();
        var bat = duel.add(player, ZoneType.Battlefield, "Deep-Cavern Bat");
        duel.add(duel.opponent(), ZoneType.Hand, "Forest");
        duel.add(duel.opponent(), ZoneType.Hand, "Shared Roots");
        var trigger = bat.getTriggers().get(0);
        var ability = new WrappedAbility(trigger, trigger.getOverridingAbility(), null);
        ability.setActivatingPlayer(player);
        ability.setTriggeringObject(AbilityKey.Card, bat);
        player.getController().orderAndPlaySimultaneousSa(List.of(ability));
        duel.game().getStack().resolveStack();
        assertEquals(duel.opponent().getCardsIn(ZoneType.Exile).getFirst().getName(), "Shared Roots");
        assertNull(duel.choose());
    }

    @Test
    public void aRevealedCardKeptAfterExploreIsKnownToBeOnTop() {
        var duel = create((state, actions) -> {
            if ("confirm".equals(stage(state))) {
                assertEquals(((Map<?, ?>) state.get("decision")).get("card"), ref(state, "Shock"));
                return index(actions, "no");
            }
            assertEquals(stage(state), "priority");
            var remembered = (List<?>) state.get("knowledge");
            assertEquals(remembered.size(), 1);
            var top = (Map<?, ?>) remembered.get(0);
            assertEquals(top.get("name"), "Shock");
            assertEquals(top.get("position"), 0);
            return index(actions, "pass");
        });
        var player = duel.actor();
        var creature = duel.add(player, ZoneType.Battlefield, "Merfolk Branchwalker");
        duel.add(player, ZoneType.Library, "Shock");
        duel.add(player, ZoneType.Library, "Island");
        var explore = creature.getTriggers().get(0).getOverridingAbility();
        explore.setActivatingPlayer(player);
        AbilityUtils.resolve(explore);
        assertNull(duel.choose());
    }

    @Test
    public void castingOneDoorDoesNotLeaveTheRoomInHandMemory() {
        var duel = create((state, actions) -> {
            if ("priority".equals(stage(state))) return match(actions, "description", "Ritual Chamber");
            assertEquals(stage(state), "pay_mana");
            assertTrue(((List<?>) state.get("knowledge")).isEmpty(), state.get("knowledge").toString());
            return index(actions, "cancel");
        });
        duel.add(duel.actor(), ZoneType.Hand, "Unholy Annex");
        assertFalse(duel.actor().getController().playChosenSpellAbility(duel.choose().get(0)));
    }

    @Test
    public void aGiftChangesTheRequiredTargetFromCreatureToNonlandPermanent() {
        var duel = create((state, actions) -> switch (stage(state)) {
            case "priority" -> index(actions, "spell");
            case "optional_cost" -> index(actions, "optional_cost");
            case "target" -> match(actions, "target", ref(state, "Mind Stone"));
            case "order_costs", "pay_mana" -> 0;
            case "cost" -> index(actions, "player");
            default -> throw new AssertionError(state.get("decision").toString());
        });
        var player = duel.actor();
        duel.add(player, ZoneType.Hand, "Into the Flood Maw");
        duel.add(player, ZoneType.Battlefield, "Island");
        duel.add(duel.opponent(), ZoneType.Battlefield, "Mind Stone");
        assertTrue(player.getController().playChosenSpellAbility(duel.choose().get(0)));
        duel.game().getStack().resolveStack();
        assertEquals(duel.opponent().getCardsIn(ZoneType.Hand).getFirst().getName(), "Mind Stone");
        var gift = duel.opponent().getCreaturesInPlay().getFirst();
        assertTrue(gift.isTapped() && gift.isToken() && gift.getType().hasSubtype("Fish"));
    }

    @Test
    public void orderIdenticalTriggersByCauseAndDeclineTheSecondOne() {
        var plan = new ArrayDeque<>(List.of("Llanowar Elves", "Grizzly Bears", "yes", "no"));
        var duel = create((state, actions) -> {
            var next = plan.remove();
            if ("order_triggers".equals(stage(state))) {
                return match(actions, "triggering", Map.of("Card", ref(state, next)));
            }
            assertEquals(stage(state), "trigger");
            var ability = (Map<?, ?>) ((Map<?, ?>) state.get("decision")).get("ability");
            var cause = ref(state, "yes".equals(next) ? "Llanowar Elves" : "Grizzly Bears");
            assertEquals(ability.get("triggering"), Map.of("Card", cause));
            return index(actions, next);
        });
        var player = duel.actor();
        var attendant = duel.add(player, ZoneType.Battlefield, "Soul's Attendant");
        var trigger = attendant.getTriggers().get(0);
        var abilities = List.of("Grizzly Bears", "Llanowar Elves").stream().map(name -> {
            var wrapped = new WrappedAbility(trigger, trigger.getOverridingAbility().copy(), player);
            wrapped.setActivatingPlayer(player);
            wrapped.setTriggeringObject(AbilityKey.Card, duel.add(player, ZoneType.Battlefield, name));
            return wrapped;
        }).toList();
        player.getController().orderAndPlaySimultaneousSa(List.copyOf(abilities));
        duel.game().getStack().resolveStack();
        assertEquals(player.getLife(), 21);
        duel.game().getStack().resolveStack();
        assertEquals(player.getLife(), 21);
        assertTrue(plan.isEmpty());
    }

    @Test
    public void groupedLookAndScryExposeOnlyTheDisclosedCards() {
        var duel = create((state, actions) -> {
            if ("priority".equals(stage(state))) {
                assertTrue(((List<?>) state.get("cards")).isEmpty());
                var remembered = (List<?>) state.get("knowledge");
                assertTrue(remembered.stream().anyMatch(row -> ((Map<?, ?>) row).get("position").equals(2)
                        && "Forest".equals(((Map<?, ?>) row).get("name"))));
                return index(actions, "pass");
            }
            assertEquals(((List<?>) state.get("cards")).size(), 2);
            String forest = ref(state, "Forest");
            String bears = ref(state, "Grizzly Bears");
            if ("select".equals(stage(state))) {
                var context = (Map<?, ?>) ((Map<?, ?>) state.get("decision")).get("context");
                if ("Creature".equals(context.get("group"))) {
                    assertEquals(context.get("chosen"), List.of(forest));
                }
                return index(actions, "card");
            }
            assertEquals(stage(state), "scry");
            if (actions.size() == 4) {
                int bottom = index(actions, "bottom");
                assertEquals(actions.get(bottom).get("reference"), forest);
                return bottom;
            }
            assertEquals(actions.get(0).get("reference"), bears);
            return index(actions, "top");
        });
        var player = duel.actor();
        var groups = new LinkedHashMap<String, CardCollection>();
        groups.put("Land", new CardCollection(duel.add(player, ZoneType.Library, "Forest")));
        groups.put("Creature", new CardCollection(duel.add(player, ZoneType.Library, "Grizzly Bears")));
        duel.add(player, ZoneType.Library, "Shock");
        var chosen = player.getController().chooseCardsForEffectMultiple(groups, null, "Look", false);
        assertEquals(chosen.size(), 2);
        duel.game().getAction().scry(List.of(player), 2, null);
        assertEquals(player.getCardsIn(ZoneType.Library).getFirst().getName(), "Grizzly Bears");
        assertNull(duel.choose());
    }

    @Test
    public void lookingAgainAndDrawingShiftOnlyTheAffectedLibraryPositions() {
        var plan = new ArrayDeque<>(List.of("top", "top", "bottom", "top"));
        var duel = create((state, actions) -> {
            if ("scry".equals(stage(state))) return index(actions, plan.remove());
            assertEquals(stage(state), "priority");
            var remembered = (List<?>) state.get("knowledge");
            assertEquals(remembered.size(), 2);
            assertEquals(((Map<?, ?>) remembered.get(0)).get("name"), "Island");
            assertEquals(((Map<?, ?>) remembered.get(0)).get("position"), 0);
            assertEquals(((Map<?, ?>) remembered.get(1)).get("name"), "Mountain");
            assertEquals(((Map<?, ?>) remembered.get(1)).get("position"), 2);
            return index(actions, "pass");
        });
        var player = duel.actor();
        for (var name : List.of("Forest", "Island", "Mountain", "Swamp")) duel.add(player, ZoneType.Library, name);
        duel.game().getAction().scry(List.of(player), 3, null);
        duel.game().getAction().scry(List.of(player), 1, null);
        player.drawCard();
        assertNull(duel.choose());
    }

    @Test
    public void secretAnswersBelongToTheirChooser() {
        var duel = create((state, actions) -> {
            if ("type".equals(stage(state))) return match(actions, "value", "Goblin");
            assertEquals(stage(state), "vote");
            assertTrue(actions.stream().noneMatch(row -> row.containsKey("votes")));
            var memory = (List<?>) state.get("private_choices");
            assertEquals(memory, List.of(Map.of("source", ref(state, "A Killer Among Us"), "kind", "type", "value", "Goblin")));
            return 0;
        });
        var player = duel.actor();
        var card = duel.add(player, ZoneType.Battlefield, "A Killer Among Us");
        var source = duel.add(player, ZoneType.Hand, "Truth or Consequences");
        var ability = AbilityUtils.getBasicSpellsFromPlayEffect(source, player).get(0);
        assertTrue(ability.hasParam("Secretly"));
        var type = card.getTriggers().get(0).getOverridingAbility().getSubAbility();
        var chosen = player.getController().chooseSomeType("Creature", type, List.of("Human", "Merfolk", "Goblin"), false);
        card.setSecretChosenType(chosen);
        var votes = ArrayListMultimap.<Object, Player>create();
        votes.put("draw", duel.opponent());
        player.getController().vote(ability, "Vote", List.of("draw", "discard"), votes, player, false);
    }

    @Test
    public void paginationAndNumberRangesReachTheLastChoice() {
        var duel = create((state, actions) -> {
            assertTrue(actions.size() <= 64);
            return switch (stage(state)) {
                case "type" -> actions.stream().anyMatch(a -> "next_page".equals(a.get("kind")))
                        ? index(actions, "next_page") : match(actions, "value", "type-128");
                case "number" -> actions.size() - 1;
                default -> throw new AssertionError(stage(state));
            };
        });
        var controller = duel.actor().getController();
        var types = java.util.stream.IntStream.range(0, 129).mapToObj(i -> "type-" + i).toList();
        assertEquals(controller.chooseSomeType("Type", null, types, false), "type-128");
        assertEquals(controller.chooseNumber(null, "Amount", 0, Integer.MAX_VALUE), Integer.MAX_VALUE);
    }
}
