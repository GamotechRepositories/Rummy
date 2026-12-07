package com.rummy.engine.bot;

import com.rummy.engine.command.*;
import com.rummy.engine.model.*;
import com.rummy.engine.rules.DealsRummyRules;
import com.rummy.engine.rules.PointsRummyRules;
import com.rummy.engine.rules.Pool101Rules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BotPlayerAgentTest {

    private final PointsRummyRules rules = new PointsRummyRules();

    private static CardInstance card(Suit suit, Rank rank, String id) {
        return new CardInstance(id, Card.of(suit, rank), 1);
    }

    @Test
    @DisplayName("Bot should draw from discard pile if it improves the hand")
    void testBotDrawsFromDiscardWhenHelpful() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);

        // Bot hand has 4♥ 5♥
        List<CardInstance> hand = List.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2")
        );

        // Top discard is 6♥ (completes 4-5-6 sequence)
        CardInstance topDiscard = card(Suit.HEARTS, Rank.SIX, "TOP");

        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 1L,
                hand, List.of(), topDiscard, null, 80,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DrawCommand.class);
        DrawCommand drawCmd = (DrawCommand) cmd;
        assertThat(drawCmd.source()).isEqualTo(DrawSource.DISCARD_PILE);
    }

    @Test
    @DisplayName("Bot should draw from closed deck if discard does not help")
    void testBotDrawsFromClosedDeckWhenDiscardUnhelpful() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);

        // Bot hand has 4♥ 5♥
        List<CardInstance> hand = List.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2")
        );

        // Top discard is King of Spades (useless for 4♥ 5♥)
        CardInstance topDiscard = card(Suit.SPADES, Rank.KING, "TOP");

        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 1L,
                hand, List.of(), topDiscard, null, 80,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DrawCommand.class);
        DrawCommand drawCmd = (DrawCommand) cmd;
        assertThat(drawCmd.source()).isEqualTo(DrawSource.CLOSED_DECK);
    }

    @Test
    @DisplayName("Bot should automatically declare when holding a 14-card winning hand")
    void testBotDeclaresWhenWinning() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);

        // 14 winning cards
        List<CardInstance> hand14 = List.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                card(Suit.HEARTS, Rank.SIX, "3"),
                card(Suit.HEARTS, Rank.SEVEN, "4"),

                card(Suit.CLUBS, Rank.NINE, "5"),
                card(Suit.CLUBS, Rank.TEN, "6"),
                card(Suit.CLUBS, Rank.JACK, "7"),

                card(Suit.SPADES, Rank.KING, "8"),
                card(Suit.HEARTS, Rank.KING, "9"),
                card(Suit.DIAMONDS, Rank.KING, "10"),

                card(Suit.SPADES, Rank.THREE, "11"),
                card(Suit.HEARTS, Rank.THREE, "12"),
                card(Suit.DIAMONDS, Rank.THREE, "13"),

                card(Suit.SPADES, Rank.TWO, "FINISH")
        );

        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 2L,
                hand14, List.of(), null, null, 78,
                "BOT_1", TurnPhase.AWAITING_DISCARD, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DeclareCommand.class);
        DeclareCommand declareCmd = (DeclareCommand) cmd;
        assertThat(declareCmd.finishCardInstanceId()).isEqualTo("FINISH");
        assertThat(declareCmd.groups()).hasSize(4);
    }

    @Test
    @DisplayName("Bot should avoid discarding dangerous cards picked by opponents")
    void testDefensiveDiscardAvoidsFeedingOpponent() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);
        // Opponent picked 8♠
        bot.recordOpponentPick(Card.of(Suit.SPADES, Rank.EIGHT));

        // Bot has deadwood cards: 9♠ (10 pts, adjacent to 8♠!), 10♦ (10 pts, safe!)
        CardInstance nineSpades = card(Suit.SPADES, Rank.NINE, "9S");
        CardInstance tenDiamonds = card(Suit.DIAMONDS, Rank.TEN, "10D");
        List<CardInstance> hand = List.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                card(Suit.HEARTS, Rank.SIX, "3"),
                card(Suit.CLUBS, Rank.NINE, "4"),
                card(Suit.CLUBS, Rank.TEN, "5"),
                card(Suit.CLUBS, Rank.JACK, "6"),
                card(Suit.SPADES, Rank.KING, "7"),
                card(Suit.HEARTS, Rank.KING, "8"),
                card(Suit.DIAMONDS, Rank.KING, "9"),
                card(Suit.SPADES, Rank.THREE, "10"),
                card(Suit.HEARTS, Rank.THREE, "11"),
                card(Suit.DIAMONDS, Rank.THREE, "12"),
                nineSpades,
                tenDiamonds
        );

        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 5L,
                hand, List.of(), null, null, 70,
                "BOT_1", TurnPhase.AWAITING_DISCARD, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DiscardCommand.class);
        DiscardCommand discardCmd = (DiscardCommand) cmd;
        // Bot should discard 10♦ instead of feeding 9♠ to the opponent!
        assertThat(discardCmd.cardInstanceId()).isEqualTo("10D");
    }

    @Test
    @DisplayName("Bot never drops on its opening turns, even with a hopeless hand")
    void testBotDoesNotDropStraightAfterTheDeal() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());

        assertThat(bot.decideAction(hopelessTurnView(false, 0, 0), rules)).isInstanceOf(DrawCommand.class);
        assertThat(bot.decideAction(hopelessTurnView(true, 0, 0), rules)).isInstanceOf(DrawCommand.class);
    }

    @Test
    @DisplayName("Heads-up bot middle-drops a hopeless hand late in the deal")
    void testBotMiddleDropsHopelessHandLater() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());

        GameCommand cmd = null;
        for (int turn = 1; turn <= 8; turn++) {
            cmd = bot.decideAction(hopelessTurnView(turn > 1, 0, 0), rules);
            if (turn < 8) {
                assertThat(cmd).as("turn %d", turn).isInstanceOf(DrawCommand.class);
            }
        }
        assertThat(cmd).isInstanceOf(DropCommand.class);
        assertThat(cmd.playerId()).isEqualTo("BOT_1");
    }

    @Test
    @DisplayName("Pool bot keeps playing rather than drop into elimination")
    void testPoolBotDoesNotDropIntoElimination() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());

        for (int turn = 1; turn <= 10; turn++) {
            assertThat(bot.decideAction(hopelessTurnView(turn > 1, 101, 85), rules))
                    .as("turn %d", turn).isInstanceOf(DrawCommand.class);
        }
    }

    private static java.util.Random neverHesitates() {
        return new java.util.Random() {
            @Override
            public double nextDouble() {
                return 0.99;
            }
        };
    }

    private static PlayerGameView hopelessTurnView(boolean hasTakenFirstTurn, int eliminationThreshold, int cumulativeScore) {
        // Dry 13-card hand with 0 jokers, 0 melds, high deadwood points
        List<CardInstance> dryHand = List.of(
                card(Suit.SPADES, Rank.KING, "1"),
                card(Suit.HEARTS, Rank.KING, "2"),
                card(Suit.DIAMONDS, Rank.QUEEN, "3"),
                card(Suit.CLUBS, Rank.JACK, "4"),
                card(Suit.SPADES, Rank.TEN, "5"),
                card(Suit.HEARTS, Rank.NINE, "6"),
                card(Suit.DIAMONDS, Rank.EIGHT, "7"),
                card(Suit.CLUBS, Rank.SEVEN, "8"),
                card(Suit.SPADES, Rank.FOUR, "9"),
                card(Suit.HEARTS, Rank.THREE, "10"),
                card(Suit.DIAMONDS, Rank.TWO, "11"),
                card(Suit.CLUBS, Rank.FIVE, "12"),
                card(Suit.SPADES, Rank.ACE, "13")
        );

        return new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 1L,
                dryHand, List.of(), null, null, 80,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "POINTS_13", 1, eliminationThreshold, cumulativeScore, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 1, 0L, hasTakenFirstTurn, null, false
        );
    }

    @Test
    @DisplayName("Bot should prioritize closed deck when lacking pure sequence and discard card only forms a set")
    void testPureSequenceDrawPriority() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);

        // Hand has pairs (8♠ 8♥) and scattered cards, but NO pure sequence
        List<CardInstance> hand = List.of(
                card(Suit.SPADES, Rank.EIGHT, "8S"),
                card(Suit.HEARTS, Rank.EIGHT, "8H"),
                card(Suit.CLUBS, Rank.TWO, "2C")
        );

        // Top discard is 8♦ (forms a set of 8s, but bot has 0 pure sequence)
        CardInstance topDiscard = card(Suit.DIAMONDS, Rank.EIGHT, "8D");

        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 2L,
                hand, List.of(), topDiscard, null, 75,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DrawCommand.class);
        DrawCommand drawCmd = (DrawCommand) cmd;
        // Without pure sequence, bot should draw from closed deck rather than picking for a set
        assertThat(drawCmd.source()).isEqualTo(DrawSource.CLOSED_DECK);
    }

    @Test
    @DisplayName("Bot picks open card to reach 1-away even when raw point gain is under 8")
    void testOneAwayOpenPickupBelowOldThreshold() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);
        // 13 cards: 2 sequences (7 cards) + 3-card Set (10 cards) + [A♠, 2♠, 4♥] -> 1 card (3♠) puts hand at 12 melded + 1 card
        List<CardInstance> hand13 = List.of(
                card(Suit.HEARTS, Rank.FOUR, "p1_1"),
                card(Suit.HEARTS, Rank.FIVE, "p1_2"),
                card(Suit.HEARTS, Rank.SIX, "p1_3"),
                card(Suit.HEARTS, Rank.SEVEN, "p1_4"),

                card(Suit.CLUBS, Rank.NINE, "p2_1"),
                card(Suit.CLUBS, Rank.TEN, "p2_2"),
                card(Suit.CLUBS, Rank.JACK, "p2_3"),

                card(Suit.SPADES, Rank.KING, "s1_1"),
                card(Suit.HEARTS, Rank.KING, "s1_2"),
                card(Suit.DIAMONDS, Rank.KING, "s1_3"),

                card(Suit.SPADES, Rank.ACE, "w1"),
                card(Suit.SPADES, Rank.TWO, "w2"),
                card(Suit.HEARTS, Rank.THREE, "loose3")
        );
        CardInstance threeSpades = card(Suit.SPADES, Rank.THREE, "3S_OPEN");
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 4L,
                hand13, List.of(), threeSpades, null, 60,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DrawCommand.class);
        assertThat(((DrawCommand) cmd).source()).isEqualTo(DrawSource.DISCARD_PILE);
    }

    @Test
    @DisplayName("Bot prefers discarding a card that next downstream player explicitly passed on")
    void testPassedCardSafeDiscard() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);
        List<PlayerGameView.OpponentView> opponents = List.of(
                new PlayerGameView.OpponentView("OPP_NEXT", "Next", 1, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 0L, null)
        );
        // Next player already picked 8♣ (making 9♣ dangerous!) and passed on 9♦ while open!
        bot.recordOpponentPick("OPP_NEXT", Card.of(Suit.CLUBS, Rank.EIGHT));
        bot.recordOpponentPass("OPP_NEXT", Card.of(Suit.DIAMONDS, Rank.NINE));

        List<CardInstance> hand14 = List.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                card(Suit.HEARTS, Rank.SIX, "3"),
                card(Suit.CLUBS, Rank.TWO, "4"),
                card(Suit.CLUBS, Rank.THREE, "5"),
                card(Suit.CLUBS, Rank.FOUR, "6"),
                card(Suit.SPADES, Rank.KING, "7"),
                card(Suit.HEARTS, Rank.KING, "8"),
                card(Suit.DIAMONDS, Rank.KING, "9"),
                card(Suit.SPADES, Rank.THREE, "10"),
                card(Suit.HEARTS, Rank.THREE, "11"),
                card(Suit.DIAMONDS, Rank.THREE, "12"),
                card(Suit.CLUBS, Rank.NINE, "9C_DANGER"),
                card(Suit.DIAMONDS, Rank.NINE, "9D_PASSED")
        );
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 6L,
                hand14, opponents, null, null, 60,
                "BOT_1", TurnPhase.AWAITING_DISCARD, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DiscardCommand.class);
        assertThat(((DiscardCommand) cmd).cardInstanceId()).isEqualTo("9D_PASSED");
    }

    @Test
    @DisplayName("Bot ignores false connectors inside locked Pure Sequence and discards isolated loose card")
    void testFreeCardOnlyConnectorLogic() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);
        // Locked 11 melded cards: [5♣,6♣,7♣] Pure + [10♠,J♠,Q♠,K♠] Pure + [A♥,A♦,A♣,A♠] Set
        // Loose 3 cards: 7♦ (shares rank ONLY with locked 7♣!) + [6♥, 8♥] (real open 7♥ gap wait!)
        List<CardInstance> hand14 = List.of(
                card(Suit.CLUBS, Rank.FIVE, "5C"),
                card(Suit.CLUBS, Rank.SIX, "6C"),
                card(Suit.CLUBS, Rank.SEVEN, "7C_LOCKED"),
                card(Suit.SPADES, Rank.TEN, "10S"),
                card(Suit.SPADES, Rank.JACK, "JS"),
                card(Suit.SPADES, Rank.QUEEN, "QS"),
                card(Suit.SPADES, Rank.KING, "KS"),
                card(Suit.HEARTS, Rank.ACE, "AH"),
                card(Suit.DIAMONDS, Rank.ACE, "AD"),
                card(Suit.CLUBS, Rank.ACE, "AC"),
                card(Suit.SPADES, Rank.ACE, "AS"),
                card(Suit.DIAMONDS, Rank.SEVEN, "7D_FAKE_PAIR"),
                card(Suit.HEARTS, Rank.SIX, "6H"),
                card(Suit.HEARTS, Rank.EIGHT, "8H")
        );
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 3L,
                hand14, List.of(), null, null, 70,
                "BOT_1", TurnPhase.AWAITING_DISCARD, Instant.now().plusSeconds(30), true
        );
        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DiscardCommand.class);
        assertThat(((DiscardCommand) cmd).cardInstanceId()).isEqualTo("7D_FAKE_PAIR");
    }

    @Test
    @DisplayName("Bot takes smart Turn-1 First Drop on crowded table when dealt a dead brick hand")
    void testTurn1FirstDropAtCrowdedTable() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        List<PlayerGameView.OpponentView> fourOpponents = List.of(
                new PlayerGameView.OpponentView("O1", "O1", 1, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 0L, null),
                new PlayerGameView.OpponentView("O2", "O2", 2, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 0L, null),
                new PlayerGameView.OpponentView("O3", "O3", 3, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 0L, null),
                new PlayerGameView.OpponentView("O4", "O4", 4, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 0L, null)
        );
        List<CardInstance> dryHand = List.of(
                card(Suit.SPADES, Rank.KING, "1"),
                card(Suit.HEARTS, Rank.KING, "2"),
                card(Suit.DIAMONDS, Rank.QUEEN, "3"),
                card(Suit.CLUBS, Rank.JACK, "4"),
                card(Suit.SPADES, Rank.TEN, "5"),
                card(Suit.HEARTS, Rank.NINE, "6"),
                card(Suit.DIAMONDS, Rank.EIGHT, "7"),
                card(Suit.CLUBS, Rank.SEVEN, "8"),
                card(Suit.SPADES, Rank.FOUR, "9"),
                card(Suit.HEARTS, Rank.THREE, "10"),
                card(Suit.DIAMONDS, Rank.TWO, "11"),
                card(Suit.CLUBS, Rank.FIVE, "12"),
                card(Suit.SPADES, Rank.ACE, "13")
        );
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 1L,
                dryHand, fourOpponents, null, null, 80,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "POINTS_13", 1, 0, 0, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 1, 0L, false, null, false
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DropCommand.class);
    }

    @Test
    @DisplayName("HARD bot declines 2-card open pair before forming a Pure Sequence to preserve closed-deck Joker outs")
    void testPrePureConnectorOpenDeclinedToProtectClosedDeck() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);
        // No pure sequence yet, holds 4♥ + dead K♠; open 5♥ only forms a 2-card pair, so closed deck stays superior
        List<CardInstance> hand = List.of(
                card(Suit.HEARTS, Rank.FOUR, "4H"),
                card(Suit.SPADES, Rank.KING, "KS"),
                card(Suit.CLUBS, Rank.NINE, "9C"),
                card(Suit.DIAMONDS, Rank.SEVEN, "7D"),
                card(Suit.SPADES, Rank.TWO, "2S"),
                card(Suit.CLUBS, Rank.FIVE, "5C"),
                card(Suit.DIAMONDS, Rank.NINE, "9D"),
                card(Suit.SPADES, Rank.SIX, "6S"),
                card(Suit.HEARTS, Rank.EIGHT, "8H"),
                card(Suit.CLUBS, Rank.TWO, "2C"),
                card(Suit.DIAMONDS, Rank.JACK, "JD"),
                card(Suit.SPADES, Rank.TEN, "10S"),
                card(Suit.CLUBS, Rank.SIX, "6C")
        );
        CardInstance openFiveH = card(Suit.HEARTS, Rank.FIVE, "OPEN_5H");
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 2L,
                hand, List.of(), openFiveH, null, 70,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DrawCommand.class);
        assertThat(((DrawCommand) cmd).source()).isEqualTo(DrawSource.CLOSED_DECK);
    }

    @Test
    @DisplayName("Bot rejects marginal non-meld 2-card open pickup (< 8 gain) to preserve closed-deck draws and hand secrecy")
    void testPostPureNonMeldLowGainOpenDeclined() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);
        // Already has [2♠,3♠,4♠] Pure + [6♥,7♥,8♥] Pure + [9♣,9♦,9♥] Set + [4♦, K♣, Q♠, J♦]
        // Open 3♦ only forms a 2-card pair (gain = 10 - 3 = 7 < 8) without finishing a meld, so CLOSED_DECK is preferred!
        List<CardInstance> hand = List.of(
                card(Suit.SPADES, Rank.TWO, "1"),
                card(Suit.SPADES, Rank.THREE, "2"),
                card(Suit.SPADES, Rank.FOUR, "3"),
                card(Suit.HEARTS, Rank.SIX, "4"),
                card(Suit.HEARTS, Rank.SEVEN, "5"),
                card(Suit.HEARTS, Rank.EIGHT, "6"),
                card(Suit.CLUBS, Rank.NINE, "7"),
                card(Suit.DIAMONDS, Rank.NINE, "8"),
                card(Suit.HEARTS, Rank.NINE, "9"),
                card(Suit.DIAMONDS, Rank.FOUR, "4D"),
                card(Suit.CLUBS, Rank.KING, "KC"),
                card(Suit.SPADES, Rank.QUEEN, "QS"),
                card(Suit.DIAMONDS, Rank.JACK, "JD")
        );
        CardInstance openThreeD = card(Suit.DIAMONDS, Rank.THREE, "OPEN_3D");
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 4L,
                hand, List.of(), openThreeD, null, 38,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DrawCommand.class);
        assertThat(((DrawCommand) cmd).source()).isEqualTo(DrawSource.CLOSED_DECK);
    }

    @Test
    @DisplayName("Bot prefers discarding near card rejected by next player over fresh high card")
    void testDownstreamRejectedCardSafetyPreference() {
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD);
        List<PlayerGameView.OpponentView> opponents = List.of(
                new PlayerGameView.OpponentView("O_NEXT", "Next", 1, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 0L, null)
        );
        // Next player threw K♣ -> K♦ becomes safer than equally unmelded Q♠
        bot.recordOpponentDiscard("O_NEXT", Card.of(Suit.CLUBS, Rank.KING));

        List<CardInstance> hand14 = List.of(
                card(Suit.SPADES, Rank.TWO, "1"),
                card(Suit.SPADES, Rank.THREE, "2"),
                card(Suit.SPADES, Rank.FOUR, "3"),
                card(Suit.HEARTS, Rank.FIVE, "4"),
                card(Suit.HEARTS, Rank.SIX, "5"),
                card(Suit.HEARTS, Rank.SEVEN, "6"),
                card(Suit.CLUBS, Rank.TEN, "7"),
                card(Suit.DIAMONDS, Rank.TEN, "8"),
                card(Suit.SPADES, Rank.TEN, "9"),
                card(Suit.CLUBS, Rank.THREE, "10"),
                card(Suit.DIAMONDS, Rank.THREE, "11"),
                card(Suit.HEARTS, Rank.THREE, "12"),
                card(Suit.SPADES, Rank.QUEEN, "QS_FRESH"),
                card(Suit.DIAMONDS, Rank.KING, "KD_SAFE")
        );
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 3L,
                hand14, opponents, null, null, 20,
                "BOT_1", TurnPhase.AWAITING_DISCARD, Instant.now().plusSeconds(30), true
        );

        GameCommand cmd = bot.decideAction(view, rules);
        assertThat(cmd).isInstanceOf(DiscardCommand.class);
        assertThat(((DiscardCommand) cmd).cardInstanceId()).isEqualTo("KD_SAFE");
    }

    @Test
    @DisplayName("Bot avoids dead 1-away traps when outs are exhausted in discard history")
    void testOneAwayEscapeFromDeadOuts() {
        CardInstance cutJoker = card(Suit.SPADES, Rank.QUEEN, "CJ_QS");
        // 11 melded cards (5-card pure + 3-card pure + 3-card pure) + 3 unmelded cards {5♦, 6♦, 6♣}:
        // Discarding 5♦ keeps pair (6♦, 6♣) needing 6♠/6♥; discarding 6♣ keeps connector (5♦, 6♦) needing 4♦/7♦.
        List<CardInstance> hand14 = List.of(
                card(Suit.SPADES, Rank.ACE, "m1_1"),
                card(Suit.SPADES, Rank.TWO, "m1_2"),
                card(Suit.SPADES, Rank.THREE, "m1_3"),
                card(Suit.SPADES, Rank.FOUR, "m1_4"),
                card(Suit.SPADES, Rank.FIVE, "m1_5"),
                card(Suit.HEARTS, Rank.ACE, "m2_1"),
                card(Suit.HEARTS, Rank.TWO, "m2_2"),
                card(Suit.HEARTS, Rank.THREE, "m2_3"),
                card(Suit.CLUBS, Rank.ACE, "m3_1"),
                card(Suit.CLUBS, Rank.TWO, "m3_2"),
                card(Suit.CLUBS, Rank.THREE, "m3_3"),
                card(Suit.DIAMONDS, Rank.FIVE, "5D_CONN"),
                card(Suit.DIAMONDS, Rank.SIX, "6D_SHARED"),
                card(Suit.CLUBS, Rank.SIX, "6C_PAIR")
        );

        // Exhaust all remaining wild jokers (2 printed jokers + all 8 Queens across 2 decks)
        List<CardInstance> baseSeenJokers = new ArrayList<>();
        baseSeenJokers.add(new CardInstance("PJ_1", Card.printedJoker(), 1));
        baseSeenJokers.add(new CardInstance("PJ_2", Card.printedJoker(), 2));
        for (Suit s : Suit.values()) {
            baseSeenJokers.add(new CardInstance("Q1_" + s, Card.of(s, Rank.QUEEN), 1));
            baseSeenJokers.add(new CardInstance("Q2_" + s, Card.of(s, Rank.QUEEN), 2));
        }

        // Scenario A: 4♦ and 7♦ are completely dead -> keeping (5♦, 6♦) is a dead 1-away trap, so bot discards 5♦
        List<CardInstance> historyDeadDiamonds = new ArrayList<>(baseSeenJokers);
        historyDeadDiamonds.add(new CardInstance("4D_1", Card.of(Suit.DIAMONDS, Rank.FOUR), 1));
        historyDeadDiamonds.add(new CardInstance("4D_2", Card.of(Suit.DIAMONDS, Rank.FOUR), 2));
        historyDeadDiamonds.add(new CardInstance("7D_1", Card.of(Suit.DIAMONDS, Rank.SEVEN), 1));
        historyDeadDiamonds.add(new CardInstance("7D_2", Card.of(Suit.DIAMONDS, Rank.SEVEN), 2));

        BotPlayerAgent botA = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        PlayerGameView viewA = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 10L,
                hand14, List.of(), null, cutJoker, 40,
                "BOT_1", TurnPhase.AWAITING_DISCARD, Instant.now().plusSeconds(30), true,
                null, historyDeadDiamonds, 0, PlayerStatus.ACTIVE, List.of(), 0,
                "POINTS_13", 1, 0, 0, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 1, 0L, true, null, false
        );
        GameCommand cmdA = botA.decideAction(viewA, rules);
        assertThat(cmdA).isInstanceOf(DiscardCommand.class);
        assertThat(((DiscardCommand) cmdA).cardInstanceId()).isEqualTo("5D_CONN");

        // Scenario B: 6♠ and 6♥ are completely dead while 4♦/7♦ are live -> keeping (6♦, 6♣) is a dead trap, so bot discards 6♣
        List<CardInstance> historyDeadSixes = new ArrayList<>(baseSeenJokers);
        historyDeadSixes.add(new CardInstance("6S_1", Card.of(Suit.SPADES, Rank.SIX), 1));
        historyDeadSixes.add(new CardInstance("6S_2", Card.of(Suit.SPADES, Rank.SIX), 2));
        historyDeadSixes.add(new CardInstance("6H_1", Card.of(Suit.HEARTS, Rank.SIX), 1));
        historyDeadSixes.add(new CardInstance("6H_2", Card.of(Suit.HEARTS, Rank.SIX), 2));

        BotPlayerAgent botB = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        PlayerGameView viewB = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 10L,
                hand14, List.of(), null, cutJoker, 40,
                "BOT_1", TurnPhase.AWAITING_DISCARD, Instant.now().plusSeconds(30), true,
                null, historyDeadSixes, 0, PlayerStatus.ACTIVE, List.of(), 0,
                "POINTS_13", 1, 0, 0, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 1, 0L, true, null, false
        );
        GameCommand cmdB = botB.decideAction(viewB, rules);
        assertThat(cmdB).isInstanceOf(DiscardCommand.class);
        assertThat(((DiscardCommand) cmdB).cardInstanceId()).isEqualTo("6C_PAIR");
    }

    @Test
    @DisplayName("HARD bot denies hot open discard needed by next player when it modestly reduces deadwood")
    void testDenialPickupAgainstHotNextOpponent() {
        List<PlayerGameView.OpponentView> opponents = List.of(
                new PlayerGameView.OpponentView("OPP_NEXT", "Next", 1, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 0L, null)
        );
        // 9 melded cards (2 pure sequences + set of 6s) + 4 unmelded low cards {2♦, 4♦, 3♥, 5♠} = 14 pts;
        // picking 6♣ extends set 6♠-6♥-6♦-6♣ (does NOT form a pure sequence) and discards 5♠
        // (gain = 5 < 8, unmelded remaining = 3 -> skips without denial).
        List<CardInstance> hand13 = List.of(
                card(Suit.SPADES, Rank.EIGHT, "m1_1"),
                card(Suit.SPADES, Rank.NINE, "m1_2"),
                card(Suit.SPADES, Rank.TEN, "m1_3"),
                card(Suit.HEARTS, Rank.EIGHT, "m2_1"),
                card(Suit.HEARTS, Rank.NINE, "m2_2"),
                card(Suit.HEARTS, Rank.TEN, "m2_3"),
                card(Suit.SPADES, Rank.SIX, "s1_1"),
                card(Suit.HEARTS, Rank.SIX, "s1_2"),
                card(Suit.DIAMONDS, Rank.SIX, "s1_3"),
                card(Suit.DIAMONDS, Rank.TWO, "u1"),
                card(Suit.DIAMONDS, Rank.FOUR, "u2"),
                card(Suit.HEARTS, Rank.THREE, "u3"),
                card(Suit.SPADES, Rank.FIVE, "u4")
        );
        CardInstance topSixClubs = card(Suit.CLUBS, Rank.SIX, "6C_TOP");
        PlayerGameView view = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 3L,
                hand13, opponents, topSixClubs, null, 60,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(topSixClubs), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "POINTS_13", 1, 0, 0, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 1, 0L, true, null, false
        );

        // Baseline without opponent picks: gain=5 (<8) and 3 unmelded left -> draws from closed deck
        BotPlayerAgent neutralBot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        GameCommand neutralCmd = neutralBot.decideAction(view, rules);
        assertThat(neutralCmd).isInstanceOf(DrawCommand.class);
        assertThat(((DrawCommand) neutralCmd).source()).isEqualTo(DrawSource.CLOSED_DECK);

        // With next downstream opponent having picked a 4♣-5♣ cluster: 6♣ danger = 120 >= 80 -> deny from discard pile!
        BotPlayerAgent denyingBot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        denyingBot.recordOpponentPick("OPP_NEXT", Card.of(Suit.CLUBS, Rank.FOUR));
        denyingBot.recordOpponentPick("OPP_NEXT", Card.of(Suit.CLUBS, Rank.FIVE));
        GameCommand denyCmd = denyingBot.decideAction(view, rules);
        assertThat(denyCmd).isInstanceOf(DrawCommand.class);
        assertThat(((DrawCommand) denyCmd).source()).isEqualTo(DrawSource.DISCARD_PILE);
    }

    @Test
    @DisplayName("HARD bot locks final-deal Deals Rummy victory via protective drop when ahead safely")
    void testDealsProtectiveFinalDealFirstDrop() {
        DealsRummyRules dealsRules = new DealsRummyRules(); // totalDeals=2, firstDrop=20
        List<CardInstance> dryHand = List.of(
                card(Suit.SPADES, Rank.KING, "1"),
                card(Suit.HEARTS, Rank.KING, "2"),
                card(Suit.DIAMONDS, Rank.QUEEN, "3"),
                card(Suit.CLUBS, Rank.JACK, "4"),
                card(Suit.SPADES, Rank.TEN, "5"),
                card(Suit.HEARTS, Rank.NINE, "6"),
                card(Suit.DIAMONDS, Rank.EIGHT, "7"),
                card(Suit.CLUBS, Rank.SEVEN, "8"),
                card(Suit.SPADES, Rank.FOUR, "9"),
                card(Suit.HEARTS, Rank.THREE, "10"),
                card(Suit.DIAMONDS, Rank.TWO, "11"),
                card(Suit.CLUBS, Rank.FIVE, "12"),
                card(Suit.SPADES, Rank.ACE, "13")
        );
        List<PlayerGameView.OpponentView> headToHeadRival = List.of(
                new PlayerGameView.OpponentView("OPP_1", "Rival", 1, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 100L, null)
        );
        List<PlayerGameView.OpponentView> multiRivals = List.of(
                new PlayerGameView.OpponentView("OPP_1", "Rival 1", 1, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 100L, null),
                new PlayerGameView.OpponentView("OPP_2", "Rival 2", 2, PlayerStatus.ACTIVE, 13, 0, 0, false, false, List.of(), 90L, null)
        );

        // 2-player Deals Rummy: manual drop is disallowed even with a +80 lead on final deal
        BotPlayerAgent headsUpBot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        PlayerGameView headsUpLeadView = new PlayerGameView(
                "T1", "G2", "BOT_1", GameStatus.IN_PROGRESS, 1L,
                dryHand, headToHeadRival, null, null, 80,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "DEALS_RUMMY", 2, 0, 0, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 2, 180L, false, null, false
        );
        assertThat(headsUpLeadView.manualDropAllowed()).isFalse();
        assertThat(headsUpBot.decideAction(headsUpLeadView, dealsRules)).isInstanceOf(DrawCommand.class);

        // 3+ player Deals Rummy: Deal 2 of 2, bot leads 180 vs 100 (+80 > 50) -> protective DropCommand allowed
        BotPlayerAgent bot = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        PlayerGameView safeLeadView = new PlayerGameView(
                "T1", "G2", "BOT_1", GameStatus.IN_PROGRESS, 1L,
                dryHand, multiRivals, null, null, 80,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "DEALS_RUMMY", 2, 0, 0, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 2, 180L, false, null, false
        );
        assertThat(safeLeadView.manualDropAllowed()).isTrue();
        assertThat(bot.decideAction(safeLeadView, dealsRules)).isInstanceOf(DropCommand.class);

        // Deal 1 of 2 with same chip numbers -> never protective-drops Deal 1
        BotPlayerAgent botDeal1 = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        PlayerGameView deal1View = new PlayerGameView(
                "T1", "G1", "BOT_1", GameStatus.IN_PROGRESS, 1L,
                dryHand, multiRivals, null, null, 80,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "DEALS_RUMMY", 1, 0, 0, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 2, 180L, false, null, false
        );
        assertThat(botDeal1.decideAction(deal1View, dealsRules)).isInstanceOf(DrawCommand.class);
    }

    @Test
    @DisplayName("HARD bot skips Pool 101 middle drop to pressure an opponent in the bust zone")
    void testPoolBotHoldsWhenOpponentInBustZone() {
        Pool101Rules poolRules = new Pool101Rules();
        List<CardInstance> dryHand = List.of(
                card(Suit.SPADES, Rank.KING, "1"),
                card(Suit.HEARTS, Rank.KING, "2"),
                card(Suit.DIAMONDS, Rank.QUEEN, "3"),
                card(Suit.CLUBS, Rank.JACK, "4"),
                card(Suit.SPADES, Rank.TEN, "5"),
                card(Suit.HEARTS, Rank.NINE, "6"),
                card(Suit.DIAMONDS, Rank.EIGHT, "7"),
                card(Suit.CLUBS, Rank.SEVEN, "8"),
                card(Suit.SPADES, Rank.FOUR, "9"),
                card(Suit.HEARTS, Rank.THREE, "10"),
                card(Suit.DIAMONDS, Rank.TWO, "11"),
                card(Suit.CLUBS, Rank.FIVE, "12"),
                card(Suit.SPADES, Rank.ACE, "13")
        );

        PlayerGameView safeOppView = new PlayerGameView(
                "T1", "G_POOL", "BOT_1", GameStatus.IN_PROGRESS, 8L,
                dryHand,
                List.of(
                        new PlayerGameView.OpponentView("OPP_1", "Safe", 1, PlayerStatus.ACTIVE, 13, 0, 20, false, false, List.of(), 0L, null),
                        new PlayerGameView.OpponentView("OPP_2", "Other", 2, PlayerStatus.ACTIVE, 13, 0, 25, false, false, List.of(), 0L, null)),
                null, null, 55,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "POOL_101", 2, 101, 10, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 0, 0L, true, null, false
        );
        PlayerGameView bustOppView = new PlayerGameView(
                "T1", "G_POOL", "BOT_1", GameStatus.IN_PROGRESS, 8L,
                dryHand,
                List.of(
                        new PlayerGameView.OpponentView("OPP_1", "OnEdge", 1, PlayerStatus.ACTIVE, 13, 0, 80, false, false, List.of(), 0L, null),
                        new PlayerGameView.OpponentView("OPP_2", "Other", 2, PlayerStatus.ACTIVE, 13, 0, 25, false, false, List.of(), 0L, null)),
                null, null, 55,
                "BOT_1", TurnPhase.AWAITING_DRAW, Instant.now().plusSeconds(30), true,
                null, List.of(), 0, PlayerStatus.ACTIVE, List.of(), 0,
                "POOL_101", 2, 101, 10, false, List.of(), List.of(), null, null, 0,
                false, 0, 0, List.of(), 0, 0L, true, null, false
        );

        BotPlayerAgent botDrop = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        BotPlayerAgent botPressure = new BotPlayerAgent("BOT_1", "Computer", BotDifficulty.HARD, neverHesitates());
        GameCommand safeCmd = null;
        GameCommand pressureCmd = null;
        for (int turn = 1; turn <= 8; turn++) {
            safeCmd = botDrop.decideAction(safeOppView, poolRules);
            pressureCmd = botPressure.decideAction(bustOppView, poolRules);
        }

        // At turn 8 against safe opponent (20 pts), bot takes middle drop; against bust-zone opponent (80 >= 76), bot holds and draws!
        assertThat(safeCmd).isInstanceOf(DropCommand.class);
        assertThat(pressureCmd).isInstanceOf(DrawCommand.class);
    }
}
