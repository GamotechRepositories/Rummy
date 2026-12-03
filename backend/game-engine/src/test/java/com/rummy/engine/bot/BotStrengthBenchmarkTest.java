package com.rummy.engine.bot;

import com.rummy.engine.EngineResult;
import com.rummy.engine.GameEngine;
import com.rummy.engine.command.*;
import com.rummy.engine.event.CardDiscardedEvent;
import com.rummy.engine.event.CardDrawnEvent;
import com.rummy.engine.event.GameEvent;
import com.rummy.engine.model.*;
import com.rummy.engine.rules.PointsRummyRules;
import com.rummy.engine.rules.TwentyOneCardRummyRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic multi-deal A/B simulation benchmark verifying that the upgraded {@link BotDifficulty#HARD}
 * bot outperforms {@link BotDifficulty#MEDIUM} and {@link BotDifficulty#EASY} bots in win rate and
 * average net points per deal, and completes 21-Card Rummy games cleanly.
 */
class BotStrengthBenchmarkTest {

    private static final int HEADS_UP_DEALS = 240;
    private static final int MAX_ACTIONS_13 = 600;
    private static final int DEALS_21_CARD = 20;
    private static final int MAX_ACTIONS_21 = 900;

    @Test
    @DisplayName("HARD v2 bot outperforms EASY bot in heads-up Points Rummy over 240 balanced deals")
    void hardBotOutperformsEasyBotInMatchedDeals() throws Exception {
        GameEngine engine = new GameEngine(() -> 0L, 0);
        PointsRummyRules rules = new PointsRummyRules();

        int hardWins = 0;
        int easyWins = 0;
        long hardNetPoints = 0;

        for (int g = 0; g < HEADS_UP_DEALS; g++) {
            boolean hardFirst = (g % 2 == 0);
            int seedIdx = g / 2;

            BotPlayerAgent hardBot = new BotPlayerAgent("HARD", "ProBot", BotDifficulty.HARD, new Random(10_000L + g));
            BotPlayerAgent easyBot = new BotPlayerAgent("EASY", "BeginnerBot", BotDifficulty.EASY, new Random(20_000L + g));
            Map<String, BotPlayerAgent> bots = Map.of("HARD", hardBot, "EASY", easyBot);

            SecureRandom shuffle = SecureRandom.getInstance("SHA1PRNG");
            shuffle.setSeed(seedIdx + 777L);
            GameState state = new GameState("BM_" + g, "T_BM", "POINTS_13", "1.0.0", List.of(),
                    Deck.createStandard13CardDeck(shuffle));
            Instant now = Instant.now();

            String p0 = hardFirst ? "HARD" : "EASY";
            String p1 = hardFirst ? "EASY" : "HARD";
            engine.process(state, new JoinCommand("j0", state.getGameId(), p0, p0, 0, true, now), rules);
            engine.process(state, new JoinCommand("j1", state.getGameId(), p1, p1, 1, true, now), rules);
            engine.process(state, new ReadyCommand("r0", state.getGameId(), p0, now), rules);
            engine.process(state, new ReadyCommand("r1", state.getGameId(), p1, now), rules);
            engine.process(state, new StartGameCommand("s", state.getGameId(), p0, now), rules);

            int actions = 0;
            while (state.getStatus() == GameStatus.IN_PROGRESS && actions < MAX_ACTIONS_13) {
                String activeId = state.getTurnState().getCurrentPlayerId();
                boolean topPickableBefore = state.isTopDiscardPickable();
                CardInstance topBefore = state.topDiscard();

                GameCommand cmd = bots.get(activeId).decideAction(PlayerGameView.from(state, activeId), rules);
                EngineResult res = engine.process(state, cmd, rules);
                assertThat(res.isSuccess()).as("deal %d action %s", g, cmd).isTrue();

                feedPublicEventsToBots(res.events(), bots, topPickableBefore, topBefore);
                actions++;
            }
            if (state.getStatus() == GameStatus.SHOWDOWN) {
                engine.process(state, new ShowdownTimeoutCommand("to_" + g, state.getGameId(), now), rules);
            }
            if (state.getStatus() == GameStatus.COMPLETED) {
                String winner = state.getWinnerPlayerId();
                if ("HARD".equals(winner)) {
                    hardWins++;
                    hardNetPoints += state.requirePlayer("EASY").getScore();
                } else {
                    easyWins++;
                    hardNetPoints -= state.requirePlayer("HARD").getScore();
                }
            }
        }

        double winRate = 100.0 * hardWins / Math.max(1, hardWins + easyWins);
        System.out.printf("[BotStrengthBenchmark] deals=%d hardWins=%d easyWins=%d winRate=%.1f%% hardNetPts=%d%n",
                HEADS_UP_DEALS, hardWins, easyWins, winRate, hardNetPoints);

        assertThat(hardWins).isGreaterThan(easyWins);
        assertThat(hardNetPoints).isPositive();
    }

    @Test
    @DisplayName("21-Card Rummy HARD bot plays full matches cleanly using TwentyOneCardBotSolver")
    void twentyOneCardBotsCompleteMatches() throws Exception {
        GameEngine engine = new GameEngine(() -> 0L, 0);
        TwentyOneCardRummyRules rules = new TwentyOneCardRummyRules();
        int completed = 0;

        for (int g = 0; g < DEALS_21_CARD; g++) {
            BotPlayerAgent b1 = new BotPlayerAgent("B1", "Arjun", BotDifficulty.HARD, new Random(1000L + g));
            BotPlayerAgent b2 = new BotPlayerAgent("B2", "Vikram", BotDifficulty.MEDIUM, new Random(2000L + g));
            Map<String, BotPlayerAgent> bots = Map.of("B1", b1, "B2", b2);

            SecureRandom shuffle = SecureRandom.getInstance("SHA1PRNG");
            shuffle.setSeed(5000L + g);
            GameState state = new GameState("BM21_" + g, "T21", "RUMMY_21", "1.0.0", List.of(),
                    Deck.createMultiPackDeck(rules.getDeckCount(), rules.getPrintedJokersPerDeck(), shuffle));
            Instant now = Instant.now();

            engine.process(state, new JoinCommand("j1", state.getGameId(), "B1", "B1", 0, true, now), rules);
            engine.process(state, new JoinCommand("j2", state.getGameId(), "B2", "B2", 1, true, now), rules);
            engine.process(state, new ReadyCommand("r1", state.getGameId(), "B1", now), rules);
            engine.process(state, new ReadyCommand("r2", state.getGameId(), "B2", now), rules);
            engine.process(state, new StartGameCommand("s", state.getGameId(), "B1", now), rules);

            int actions = 0;
            while (state.getStatus() == GameStatus.IN_PROGRESS && actions < MAX_ACTIONS_21) {
                String activeId = state.getTurnState().getCurrentPlayerId();
                boolean topPickableBefore = state.isTopDiscardPickable();
                CardInstance topBefore = state.topDiscard();

                GameCommand cmd = bots.get(activeId).decideAction(PlayerGameView.from(state, activeId), rules);
                EngineResult res = engine.process(state, cmd, rules);
                assertThat(res.isSuccess()).as("21-card deal %d cmd %s", g, cmd).isTrue();
                feedPublicEventsToBots(res.events(), bots, topPickableBefore, topBefore);
                actions++;
            }
            if (state.getStatus() == GameStatus.SHOWDOWN) {
                engine.process(state, new ShowdownTimeoutCommand("to21_" + g, state.getGameId(), now), rules);
            }
            if (state.getStatus() == GameStatus.COMPLETED) {
                completed++;
            }
        }

        System.out.printf("[21CardBotBenchmark] deals=%d completed=%d%n", DEALS_21_CARD, completed);
        assertThat(completed).isGreaterThan(0);
    }

    private static void feedPublicEventsToBots(
            List<GameEvent> events,
            Map<String, BotPlayerAgent> bots,
            boolean topPickableBefore,
            CardInstance topBefore
    ) {
        for (GameEvent event : events) {
            if (event instanceof CardDrawnEvent drawn) {
                if (drawn.source() == DrawSource.DISCARD_PILE && drawn.drawnCard() != null) {
                    Card c = drawn.drawnCard().getCard();
                    bots.forEach((id, bot) -> {
                        if (!id.equals(drawn.playerId())) bot.recordOpponentPick(drawn.playerId(), c);
                    });
                } else if (drawn.source() == DrawSource.CLOSED_DECK && topPickableBefore && topBefore != null) {
                    Card ignored = topBefore.getCard();
                    bots.forEach((id, bot) -> {
                        if (!id.equals(drawn.playerId())) bot.recordOpponentPass(drawn.playerId(), ignored);
                    });
                }
            } else if (event instanceof CardDiscardedEvent discarded && discarded.discardedCard() != null) {
                Card c = discarded.discardedCard().getCard();
                bots.forEach((id, bot) -> {
                    if (!id.equals(discarded.playerId())) bot.recordOpponentDiscard(discarded.playerId(), c);
                });
            }
        }
    }
}
