package com.rummy.engine;

import com.rummy.engine.command.*;
import com.rummy.engine.event.DeclareRejectedEvent;
import com.rummy.engine.event.GameFinishedEvent;
import com.rummy.engine.event.TurnChangedEvent;
import com.rummy.engine.model.*;
import com.rummy.engine.rules.CardGroup;
import com.rummy.engine.rules.PointsRummyRules;
import com.rummy.engine.rules.TwentyOneCardRummyRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DropAndDeclareRulesTest {

    private final GameEngine engine = new GameEngine(() -> 0L, 0);
    private final PointsRummyRules rules = new PointsRummyRules();
    private final Instant now = Instant.now();

    private GameState startThreePlayers() {
        GameState state = new GameState("G1", "T1", "POINTS_13", "1.0.0", List.of(), Deck.createStandard13CardDeck());
        for (int i = 1; i <= 3; i++) {
            engine.process(state, new JoinCommand("j" + i, "G1", "P" + i, "Player" + i, i - 1, false, now), rules);
            engine.process(state, new ReadyCommand("r" + i, "G1", "P" + i, now), rules);
        }
        engine.process(state, new StartGameCommand("s", "G1", "P1", now), rules);
        return state;
    }

    @Test
    @DisplayName("Drop is only allowed on your own turn, before drawing")
    void dropOnlyOnOwnTurn() {
        GameState state = startThreePlayers();
        String current = state.getTurnState().getCurrentPlayerId();
        String other = state.getPlayers().stream().map(PlayerState::getPlayerId)
                .filter(id -> !id.equals(current)).findFirst().orElseThrow();

        assertThat(engine.process(state, new DropCommand("d1", "G1", other, now), rules).isSuccess()).isFalse();
        assertThat(state.requirePlayer(other).getStatus()).isEqualTo(PlayerStatus.ACTIVE);

        assertThat(engine.process(state, new DropCommand("d2", "G1", current, now), rules).isSuccess()).isTrue();
        assertThat(state.requirePlayer(current).getScore()).isEqualTo(rules.getFirstDropPenalty());
    }

    @Test
    @DisplayName("After a missed turn the view no longer offers the first-drop penalty")
    void missedTurnEndsFirstDrop() {
        GameState state = startThreePlayers();
        String current = state.getTurnState().getCurrentPlayerId();
        assertThat(PlayerGameView.from(state, current).firstDropAvailable()).isTrue();

        engine.process(state, new TimeoutCommand("t", "G1", current, now), rules);

        PlayerGameView view = PlayerGameView.from(state, current);
        assertThat(view.hasTakenFirstTurn()).isFalse();
        assertThat(view.firstDropAvailable()).isFalse();
    }

    @Test
    @DisplayName("Declared groups must be exactly the hand without the finish card")
    void declareGroupsMustMatchHand() {
        GameState state = startThreePlayers();
        String current = state.getTurnState().getCurrentPlayerId();
        engine.process(state, new DrawCommand("dr", "G1", current, DrawSource.CLOSED_DECK, now), rules);
        List<CardInstance> hand = state.requirePlayer(current).getHandSnapshot();
        String finish = hand.get(0).getInstanceId();

        EngineResult withFinish = engine.process(state,
                new DeclareCommand("x1", "G1", current, finish, List.of(CardGroup.of(hand.subList(0, 13))), now), rules);
        EngineResult missingCard = engine.process(state,
                new DeclareCommand("x2", "G1", current, finish, List.of(CardGroup.of(hand.subList(1, 13))), now), rules);

        assertThat(withFinish.isSuccess()).isFalse();
        assertThat(missingCard.isSuccess()).isFalse();
        assertThat(state.requirePlayer(current).getStatus()).isEqualTo(PlayerStatus.ACTIVE);
        assertThat(state.requirePlayer(current).getHandSize()).isEqualTo(14);
    }

    @Test
    @DisplayName("2-player Deals disallows manual drop (allows auto-drop and forfeit); 6-player Deals allows drop")
    void dealsManualDropMatchesJungleeRummy2pAnd6p() {
        // 2-player Deals Rummy: manual drop disallowed
        var deals2Rules = new com.rummy.engine.rules.DealsRummyRules(2);
        GameState twoPlayerDeals = new GameState("GD2", "TD2", "DEALS_2", "1.0.0", List.of(), Deck.createStandard13CardDeck());
        for (int i = 1; i <= 2; i++) {
            engine.process(twoPlayerDeals, new JoinCommand("j" + i, "GD2", "P" + i, "Player" + i, i - 1, false, now), deals2Rules);
            engine.process(twoPlayerDeals, new ReadyCommand("r" + i, "GD2", "P" + i, now), deals2Rules);
        }
        engine.process(twoPlayerDeals, new StartGameCommand("s", "GD2", "P1", now), deals2Rules);
        String active2p = twoPlayerDeals.getTurnState().getCurrentPlayerId();

        PlayerGameView view2p = PlayerGameView.from(twoPlayerDeals, active2p);
        assertThat(view2p.manualDropAllowed()).isFalse();
        assertThat(view2p.firstDropAvailable()).isFalse();

        EngineResult manualDrop2p = engine.process(twoPlayerDeals, new DropCommand("drop2p", "GD2", active2p, now), deals2Rules);
        assertThat(manualDrop2p.isSuccess()).isFalse();
        assertThat(twoPlayerDeals.requirePlayer(active2p).getStatus()).isEqualTo(PlayerStatus.ACTIVE);

        // 3 missed turns still triggers Auto-Drop (40 pts)
        twoPlayerDeals.requirePlayer(active2p).setExtraTimeSeconds(0);
        engine.process(twoPlayerDeals, new TimeoutCommand("t1", "GD2", active2p, now), deals2Rules);
        twoPlayerDeals.setTurnState(TurnState.startTurn(2, active2p, now, 30));
        engine.process(twoPlayerDeals, new TimeoutCommand("t2", "GD2", active2p, now), deals2Rules);
        twoPlayerDeals.setTurnState(TurnState.startTurn(3, active2p, now, 30));
        EngineResult autoDrop2p = engine.process(twoPlayerDeals, new TimeoutCommand("t3", "GD2", active2p, now), deals2Rules);
        assertThat(autoDrop2p.isSuccess()).isTrue();
        assertThat(twoPlayerDeals.requirePlayer(active2p).getStatus()).isEqualTo(PlayerStatus.DROPPED);
        assertThat(twoPlayerDeals.requirePlayer(active2p).getScore()).isEqualTo(40);

        // 6-player Deals Rummy: manual drop allowed (First Drop 20, Middle Drop 40)
        var deals6Rules = new com.rummy.engine.rules.DealsRummyRules("DEALS_3", 3);
        GameState sixPlayerDeals = new GameState("GD6", "TD6", "DEALS_3", "1.0.0", List.of(),
                Deck.createMultiPackDeck(2, 1, new java.security.SecureRandom()));
        for (int i = 1; i <= 6; i++) {
            engine.process(sixPlayerDeals, new JoinCommand("j6-" + i, "GD6", "P" + i, "Player" + i, i - 1, false, now), deals6Rules);
            engine.process(sixPlayerDeals, new ReadyCommand("r6-" + i, "GD6", "P" + i, now), deals6Rules);
        }
        engine.process(sixPlayerDeals, new StartGameCommand("s6", "GD6", "P1", now), deals6Rules);
        String active6p = sixPlayerDeals.getTurnState().getCurrentPlayerId();

        PlayerGameView view6p = PlayerGameView.from(sixPlayerDeals, active6p);
        assertThat(view6p.manualDropAllowed()).isTrue();
        assertThat(view6p.firstDropAvailable()).isTrue();

        EngineResult manualDrop6p = engine.process(sixPlayerDeals, new DropCommand("drop6p", "GD6", active6p, now), deals6Rules);
        assertThat(manualDrop6p.isSuccess()).isTrue();
        assertThat(sixPlayerDeals.requirePlayer(active6p).getScore()).isEqualTo(20);
    }

    @Test
    @DisplayName("2-player Pool 101/201 disallows manual drop (allows 3-timeout auto-drop); 6-player Pool allows drop")
    void poolManualDropMatchesJungleeRummy2pAnd6p() {
        var pool101 = new com.rummy.engine.rules.Pool101Rules();
        var pool201 = new com.rummy.engine.rules.Pool201Rules();

        // 2-player Pool 101: manual drop blocked, 3 timeouts auto-drops with 40 pts
        GameState twoPool101 = new GameState("GP2_101", "TP2_101", "POOL_101", "1.0.0", List.of(), Deck.createStandard13CardDeck());
        for (int i = 1; i <= 2; i++) {
            engine.process(twoPool101, new JoinCommand("j1-" + i, "GP2_101", "P" + i, "Player" + i, i - 1, false, now), pool101);
            engine.process(twoPool101, new ReadyCommand("r1-" + i, "GP2_101", "P" + i, now), pool101);
        }
        engine.process(twoPool101, new StartGameCommand("s1", "GP2_101", "P1", now), pool101);
        String active101 = twoPool101.getTurnState().getCurrentPlayerId();

        assertThat(PlayerGameView.from(twoPool101, active101).manualDropAllowed()).isFalse();
        assertThat(PlayerGameView.from(twoPool101, active101).firstDropAvailable()).isFalse();
        assertThat(engine.process(twoPool101, new DropCommand("d1", "GP2_101", active101, now), pool101).isSuccess()).isFalse();
        assertThat(twoPool101.requirePlayer(active101).getStatus()).isEqualTo(PlayerStatus.ACTIVE);

        twoPool101.requirePlayer(active101).setExtraTimeSeconds(0);
        engine.process(twoPool101, new TimeoutCommand("t101-1", "GP2_101", active101, now), pool101);
        twoPool101.setTurnState(TurnState.startTurn(2, active101, now, 30));
        engine.process(twoPool101, new TimeoutCommand("t101-2", "GP2_101", active101, now), pool101);
        twoPool101.setTurnState(TurnState.startTurn(3, active101, now, 30));
        EngineResult auto101 = engine.process(twoPool101, new TimeoutCommand("t101-3", "GP2_101", active101, now), pool101);
        assertThat(auto101.isSuccess()).isTrue();
        assertThat(twoPool101.requirePlayer(active101).getScore()).isEqualTo(40);

        // 2-player Pool 201: manual drop blocked, 3 timeouts auto-drops with 50 pts
        GameState twoPool201 = new GameState("GP2_201", "TP2_201", "POOL_201", "1.0.0", List.of(), Deck.createStandard13CardDeck());
        for (int i = 1; i <= 2; i++) {
            engine.process(twoPool201, new JoinCommand("j2-" + i, "GP2_201", "P" + i, "Player" + i, i - 1, false, now), pool201);
            engine.process(twoPool201, new ReadyCommand("r2-" + i, "GP2_201", "P" + i, now), pool201);
        }
        engine.process(twoPool201, new StartGameCommand("s2", "GP2_201", "P1", now), pool201);
        String active201 = twoPool201.getTurnState().getCurrentPlayerId();

        assertThat(PlayerGameView.from(twoPool201, active201).manualDropAllowed()).isFalse();
        assertThat(engine.process(twoPool201, new DropCommand("d2", "GP2_201", active201, now), pool201).isSuccess()).isFalse();

        twoPool201.requirePlayer(active201).setExtraTimeSeconds(0);
        engine.process(twoPool201, new TimeoutCommand("t201-1", "GP2_201", active201, now), pool201);
        twoPool201.setTurnState(TurnState.startTurn(2, active201, now, 30));
        engine.process(twoPool201, new TimeoutCommand("t201-2", "GP2_201", active201, now), pool201);
        twoPool201.setTurnState(TurnState.startTurn(3, active201, now, 30));
        EngineResult auto201 = engine.process(twoPool201, new TimeoutCommand("t201-3", "GP2_201", active201, now), pool201);
        assertThat(auto201.isSuccess()).isTrue();
        assertThat(twoPool201.requirePlayer(active201).getScore()).isEqualTo(50);

        // 6-player Pool 101: manual drop allowed (First Drop 20 pts)
        GameState sixPool101 = new GameState("GP6_101", "TP6_101", "POOL_101", "1.0.0", List.of(),
                Deck.createMultiPackDeck(2, 1, new java.security.SecureRandom()));
        for (int i = 1; i <= 6; i++) {
            engine.process(sixPool101, new JoinCommand("j6p-" + i, "GP6_101", "P" + i, "Player" + i, i - 1, false, now), pool101);
            engine.process(sixPool101, new ReadyCommand("r6p-" + i, "GP6_101", "P" + i, now), pool101);
        }
        engine.process(sixPool101, new StartGameCommand("s6p", "GP6_101", "P1", now), pool101);
        String active6p = sixPool101.getTurnState().getCurrentPlayerId();

        assertThat(PlayerGameView.from(sixPool101, active6p).manualDropAllowed()).isTrue();
        EngineResult drop6p = engine.process(sixPool101, new DropCommand("d6p", "GP6_101", active6p, now), pool101);
        assertThat(drop6p.isSuccess()).isTrue();
        assertThat(sixPool101.requirePlayer(active6p).getScore()).isEqualTo(20);
    }

    @Test
    @DisplayName("Showdown auto-scores optimal hand on timeout and suboptimal lose submission (13-card & 21-card)")
    void showdownAutoScoresBestValidGroupingAnd21Card() {
        // 1. 13-card Points Rummy showdown timeout
        GameState state = new GameState("G_SD13", "T_SD13", "POINTS_13", "1.0.0", List.of(), Deck.createStandard13CardDeck());
        engine.process(state, new JoinCommand("j1", "G_SD13", "P1", "Winner", 0, false, now), rules);
        engine.process(state, new JoinCommand("j2", "G_SD13", "P2", "Loser", 1, false, now), rules);
        engine.process(state, new ReadyCommand("r1", "G_SD13", "P1", now), rules);
        engine.process(state, new ReadyCommand("r2", "G_SD13", "P2", now), rules);
        engine.process(state, new StartGameCommand("s", "G_SD13", "P1", now), rules);

        String winnerId = state.getTurnState().getCurrentPlayerId();
        String loserId = winnerId.equals("P1") ? "P2" : "P1";

        PlayerState winner = state.requirePlayer(winnerId);
        for (CardInstance c : winner.getHandSnapshot()) winner.removeCard(c.getInstanceId());
        List<CardInstance> wPure1 = List.of(
                new CardInstance("w1", Card.of(Suit.HEARTS, Rank.ACE), 1),
                new CardInstance("w2", Card.of(Suit.HEARTS, Rank.TWO), 1),
                new CardInstance("w3", Card.of(Suit.HEARTS, Rank.THREE), 1));
        List<CardInstance> wPure2 = List.of(
                new CardInstance("w4", Card.of(Suit.SPADES, Rank.SEVEN), 1),
                new CardInstance("w5", Card.of(Suit.SPADES, Rank.EIGHT), 1),
                new CardInstance("w6", Card.of(Suit.SPADES, Rank.NINE), 1));
        List<CardInstance> wPure3 = List.of(
                new CardInstance("w7", Card.of(Suit.DIAMONDS, Rank.TWO), 1),
                new CardInstance("w8", Card.of(Suit.DIAMONDS, Rank.THREE), 1),
                new CardInstance("w9", Card.of(Suit.DIAMONDS, Rank.FOUR), 1));
        List<CardInstance> wPure4 = List.of(
                new CardInstance("w10", Card.of(Suit.CLUBS, Rank.FIVE), 1),
                new CardInstance("w11", Card.of(Suit.CLUBS, Rank.SIX), 1),
                new CardInstance("w12", Card.of(Suit.CLUBS, Rank.SEVEN), 1),
                new CardInstance("w13", Card.of(Suit.CLUBS, Rank.EIGHT), 1));
        winner.addCards(wPure1);
        winner.addCards(wPure2);
        winner.addCards(wPure3);
        winner.addCards(wPure4);

        PlayerState loser = state.requirePlayer(loserId);
        for (CardInstance c : loser.getHandSnapshot()) loser.removeCard(c.getInstanceId());
        List<CardInstance> loserCards = List.of(
                new CardInstance("l1", Card.of(Suit.SPADES, Rank.FOUR), 1),
                new CardInstance("l2", Card.of(Suit.SPADES, Rank.FIVE), 1),
                new CardInstance("l3", Card.of(Suit.SPADES, Rank.SIX), 1),
                new CardInstance("l4", Card.of(Suit.HEARTS, Rank.TWO), 1),
                new CardInstance("l5", Card.of(Suit.HEARTS, Rank.SEVEN), 1),
                new CardInstance("l6", Card.of(Suit.HEARTS, Rank.NINE), 1),
                new CardInstance("l7", Card.of(Suit.HEARTS, Rank.JACK), 1),
                new CardInstance("l8", Card.of(Suit.HEARTS, Rank.KING), 1),
                new CardInstance("l9", Card.of(Suit.CLUBS, Rank.TWO), 2),
                new CardInstance("l10", Card.of(Suit.CLUBS, Rank.SEVEN), 2),
                new CardInstance("l11", Card.of(Suit.CLUBS, Rank.NINE), 2),
                new CardInstance("l12", Card.of(Suit.CLUBS, Rank.JACK), 2),
                new CardInstance("l13", Card.of(Suit.CLUBS, Rank.KING), 2));
        loser.addCards(loserCards);
        Card cutCard = state.getCutJoker() != null ? state.getCutJoker().getCard() : null;
        int expectedLoserScore = rules.scoreLosingHand(loserCards, cutCard);
        assertThat(expectedLoserScore).isLessThan(80);

        assertThat(engine.process(state, new DrawCommand("dr1", "G_SD13", winnerId, DrawSource.CLOSED_DECK, now), rules).isSuccess()).isTrue();
        String finishId = state.getTurnState().getDrawnCardInstanceId();
        EngineResult winDecl = engine.process(state, new DeclareCommand("dec1", "G_SD13", winnerId, finishId,
                List.of(CardGroup.of(wPure1), CardGroup.of(wPure2), CardGroup.of(wPure3), CardGroup.of(wPure4)),
                now), rules);
        assertThat(winDecl.isSuccess()).isTrue();
        assertThat(state.getStatus()).isEqualTo(GameStatus.SHOWDOWN);

        // Loser times out at showdown -> auto-scored with optimal hand points (< 80), NOT 80 penalty cap
        EngineResult sdTimeout = engine.process(state, new ShowdownTimeoutCommand("sdt1", "G_SD13", now), rules);
        assertThat(sdTimeout.isSuccess()).isTrue();
        assertThat(state.getStatus()).isEqualTo(GameStatus.COMPLETED);
        assertThat(state.requirePlayer(loserId).getScore()).isEqualTo(expectedLoserScore);

        // 2. Suboptimal losing submission during showdown still gets auto-improved score (Math.min)
        GameState state2 = new GameState("G_SD13_SUB", "T_SD13_SUB", "POINTS_13", "1.0.0", List.of(), Deck.createStandard13CardDeck());
        engine.process(state2, new JoinCommand("j1b", "G_SD13_SUB", "P1", "Winner", 0, false, now), rules);
        engine.process(state2, new JoinCommand("j2b", "G_SD13_SUB", "P2", "Loser", 1, false, now), rules);
        engine.process(state2, new ReadyCommand("r1b", "G_SD13_SUB", "P1", now), rules);
        engine.process(state2, new ReadyCommand("r2b", "G_SD13_SUB", "P2", now), rules);
        engine.process(state2, new StartGameCommand("sb", "G_SD13_SUB", "P1", now), rules);

        String w2Id = state2.getTurnState().getCurrentPlayerId();
        String l2Id = w2Id.equals("P1") ? "P2" : "P1";
        PlayerState w2 = state2.requirePlayer(w2Id);
        for (CardInstance c : w2.getHandSnapshot()) w2.removeCard(c.getInstanceId());
        w2.addCards(wPure1);
        w2.addCards(wPure2);
        w2.addCards(wPure3);
        w2.addCards(wPure4);

        PlayerState l2 = state2.requirePlayer(l2Id);
        for (CardInstance c : l2.getHandSnapshot()) l2.removeCard(c.getInstanceId());
        l2.addCards(loserCards);
        Card cut2 = state2.getCutJoker() != null ? state2.getCutJoker().getCard() : null;
        int expectedLoserScore2 = rules.scoreLosingHand(loserCards, cut2);

        engine.process(state2, new DrawCommand("dr2", "G_SD13_SUB", w2Id, DrawSource.CLOSED_DECK, now), rules);
        String finish2 = state2.getTurnState().getDrawnCardInstanceId();
        engine.process(state2, new DeclareCommand("dec2w", "G_SD13_SUB", w2Id, finish2,
                List.of(CardGroup.of(wPure1), CardGroup.of(wPure2), CardGroup.of(wPure3), CardGroup.of(wPure4)), now), rules);

        // Loser dumps all 13 cards into one invalid group -> best optimal auto-score rescues them
        EngineResult subLoser = engine.process(state2, new SubmitMeldCommand("dec2l", "G_SD13_SUB", l2Id,
                List.of(CardGroup.of(loserCards)), now), rules);
        assertThat(subLoser.isSuccess()).isTrue();
        assertThat(state2.getStatus()).isEqualTo(GameStatus.COMPLETED);
        assertThat(state2.requirePlayer(l2Id).getScore()).isEqualTo(expectedLoserScore2);

        // 3. 21-Card Rummy auto-best scoring: 3 pure sequences + 12 deadwood cards scores optimal (< 120), not max 120
        var r21 = new com.rummy.engine.rules.TwentyOneCardRummyRules();
        List<CardInstance> hand21 = List.of(
                new CardInstance("v1", Card.of(Suit.SPADES, Rank.TWO), 1),
                new CardInstance("v2", Card.of(Suit.SPADES, Rank.THREE), 1),
                new CardInstance("v3", Card.of(Suit.SPADES, Rank.FOUR), 1),
                new CardInstance("v4", Card.of(Suit.SPADES, Rank.SIX), 1),
                new CardInstance("v5", Card.of(Suit.SPADES, Rank.SEVEN), 1),
                new CardInstance("v6", Card.of(Suit.SPADES, Rank.EIGHT), 1),
                new CardInstance("v7", Card.of(Suit.SPADES, Rank.TEN), 1),
                new CardInstance("v8", Card.of(Suit.SPADES, Rank.JACK), 1),
                new CardInstance("v9", Card.of(Suit.SPADES, Rank.QUEEN), 1),
                new CardInstance("v10", Card.of(Suit.HEARTS, Rank.TWO), 1),
                new CardInstance("v11", Card.of(Suit.HEARTS, Rank.FOUR), 1),
                new CardInstance("v12", Card.of(Suit.HEARTS, Rank.SIX), 1),
                new CardInstance("v13", Card.of(Suit.HEARTS, Rank.EIGHT), 1),
                new CardInstance("v14", Card.of(Suit.HEARTS, Rank.TEN), 1),
                new CardInstance("v15", Card.of(Suit.HEARTS, Rank.QUEEN), 1),
                new CardInstance("v16", Card.of(Suit.DIAMONDS, Rank.TWO), 2),
                new CardInstance("v17", Card.of(Suit.DIAMONDS, Rank.FOUR), 2),
                new CardInstance("v18", Card.of(Suit.DIAMONDS, Rank.SIX), 2),
                new CardInstance("v19", Card.of(Suit.DIAMONDS, Rank.EIGHT), 2),
                new CardInstance("v20", Card.of(Suit.DIAMONDS, Rank.TEN), 2),
                new CardInstance("v21", Card.of(Suit.DIAMONDS, Rank.QUEEN), 2));
        int score21 = r21.scoreLosingHand(hand21, null);
        assertThat(score21).isEqualTo(80);
        assertThat(score21).isLessThan(120);
    }

    @Test
    @DisplayName("2-player wrong declaration immediately loses 80 pts and awards win to opponent")
    void twoPlayerWrongDeclareImmediatelyEndsGameAndOpponentWins() {
        GameState state = new GameState("G_WD2", "T_WD2", "POINTS_13", "1.0.0", List.of(), Deck.createStandard13CardDeck());
        engine.process(state, new JoinCommand("j1", "G_WD2", "P1", "Player1", 0, false, now), rules);
        engine.process(state, new JoinCommand("j2", "G_WD2", "P2", "Player2", 1, false, now), rules);
        engine.process(state, new ReadyCommand("r1", "G_WD2", "P1", now), rules);
        engine.process(state, new ReadyCommand("r2", "G_WD2", "P2", now), rules);
        engine.process(state, new StartGameCommand("s", "G_WD2", "P1", now), rules);

        String declarerId = state.getTurnState().getCurrentPlayerId();
        String opponentId = declarerId.equals("P1") ? "P2" : "P1";

        // Force declarer hand to a clearly invalid 13-card hand (no sequences)
        PlayerState declarer = state.requirePlayer(declarerId);
        for (CardInstance c : declarer.getHandSnapshot()) declarer.removeCard(c.getInstanceId());
        List<CardInstance> badHand = List.of(
                new CardInstance("b1", Card.of(Suit.SPADES, Rank.TWO), 1),
                new CardInstance("b2", Card.of(Suit.HEARTS, Rank.FOUR), 1),
                new CardInstance("b3", Card.of(Suit.CLUBS, Rank.SIX), 1),
                new CardInstance("b4", Card.of(Suit.DIAMONDS, Rank.EIGHT), 1),
                new CardInstance("b5", Card.of(Suit.SPADES, Rank.TEN), 1),
                new CardInstance("b6", Card.of(Suit.HEARTS, Rank.QUEEN), 1),
                new CardInstance("b7", Card.of(Suit.CLUBS, Rank.THREE), 1),
                new CardInstance("b8", Card.of(Suit.DIAMONDS, Rank.FIVE), 1),
                new CardInstance("b9", Card.of(Suit.SPADES, Rank.SEVEN), 1),
                new CardInstance("b10", Card.of(Suit.HEARTS, Rank.NINE), 1),
                new CardInstance("b11", Card.of(Suit.CLUBS, Rank.JACK), 1),
                new CardInstance("b12", Card.of(Suit.DIAMONDS, Rank.KING), 1),
                new CardInstance("b13", Card.of(Suit.SPADES, Rank.ACE), 2));
        declarer.addCards(badHand);

        assertThat(engine.process(state, new DrawCommand("dr", "G_WD2", declarerId, DrawSource.CLOSED_DECK, now), rules).isSuccess()).isTrue();
        String finishId = state.getTurnState().getDrawnCardInstanceId();

        EngineResult declRes = engine.process(state,
                new DeclareCommand("dec", "G_WD2", declarerId, finishId, List.of(CardGroup.of(badHand)), now), rules);

        assertThat(declRes.isSuccess()).isTrue();
        assertThat(declRes.events()).anyMatch(e -> e instanceof DeclareRejectedEvent dr && dr.penaltyPoints() == 80 && dr.playerId().equals(declarerId));
        assertThat(declRes.events()).anyMatch(e -> e instanceof GameFinishedEvent gf && gf.winnerPlayerId().equals(opponentId));
        assertThat(state.getStatus()).isEqualTo(GameStatus.COMPLETED);
        assertThat(state.getWinnerPlayerId()).isEqualTo(opponentId);
        assertThat(state.getFinishCard()).isNull();
        assertThat(state.topDiscard().getInstanceId()).isEqualTo(finishId);
        assertThat(state.requirePlayer(declarerId).getStatus()).isEqualTo(PlayerStatus.DROPPED);
        assertThat(state.requirePlayer(declarerId).getScore()).isEqualTo(80);
        assertThat(state.requirePlayer(declarerId).getCumulativeScore()).isEqualTo(80);
        assertThat(state.requirePlayer(opponentId).getScore()).isEqualTo(0);
    }

    @Test
    @DisplayName("2-player 21-card wrong declaration immediately charges 120 pts and awards win to opponent")
    void twoPlayer21CardWrongDeclareCharges120AndOpponentWins() {
        var r21 = new TwentyOneCardRummyRules();
        GameState state = new GameState("G_WD21", "T_WD21", "RUMMY_21", "1.0.0", List.of(),
                Deck.createMultiPackDeck(3, 1, new java.security.SecureRandom()));
        engine.process(state, new JoinCommand("j1", "G_WD21", "P1", "Player1", 0, false, now), r21);
        engine.process(state, new JoinCommand("j2", "G_WD21", "P2", "Player2", 1, false, now), r21);
        engine.process(state, new ReadyCommand("r1", "G_WD21", "P1", now), r21);
        engine.process(state, new ReadyCommand("r2", "G_WD21", "P2", now), r21);
        engine.process(state, new StartGameCommand("s", "G_WD21", "P1", now), r21);

        String declarerId = state.getTurnState().getCurrentPlayerId();
        String opponentId = declarerId.equals("P1") ? "P2" : "P1";

        PlayerState declarer = state.requirePlayer(declarerId);
        for (CardInstance c : declarer.getHandSnapshot()) declarer.removeCard(c.getInstanceId());
        List<CardInstance> bad21 = List.of(
                new CardInstance("x1", Card.of(Suit.SPADES, Rank.TWO), 1),
                new CardInstance("x2", Card.of(Suit.SPADES, Rank.FOUR), 1),
                new CardInstance("x3", Card.of(Suit.SPADES, Rank.SIX), 1),
                new CardInstance("x4", Card.of(Suit.SPADES, Rank.EIGHT), 1),
                new CardInstance("x5", Card.of(Suit.SPADES, Rank.TEN), 1),
                new CardInstance("x6", Card.of(Suit.SPADES, Rank.QUEEN), 1),
                new CardInstance("x7", Card.of(Suit.HEARTS, Rank.TWO), 1),
                new CardInstance("x8", Card.of(Suit.HEARTS, Rank.FOUR), 1),
                new CardInstance("x9", Card.of(Suit.HEARTS, Rank.SIX), 1),
                new CardInstance("x10", Card.of(Suit.HEARTS, Rank.EIGHT), 1),
                new CardInstance("x11", Card.of(Suit.HEARTS, Rank.TEN), 1),
                new CardInstance("x12", Card.of(Suit.HEARTS, Rank.QUEEN), 1),
                new CardInstance("x13", Card.of(Suit.CLUBS, Rank.THREE), 2),
                new CardInstance("x14", Card.of(Suit.CLUBS, Rank.FIVE), 2),
                new CardInstance("x15", Card.of(Suit.CLUBS, Rank.SEVEN), 2),
                new CardInstance("x16", Card.of(Suit.CLUBS, Rank.NINE), 2),
                new CardInstance("x17", Card.of(Suit.CLUBS, Rank.JACK), 2),
                new CardInstance("x18", Card.of(Suit.CLUBS, Rank.KING), 2),
                new CardInstance("x19", Card.of(Suit.DIAMONDS, Rank.THREE), 3),
                new CardInstance("x20", Card.of(Suit.DIAMONDS, Rank.FIVE), 3),
                new CardInstance("x21", Card.of(Suit.DIAMONDS, Rank.SEVEN), 3));
        declarer.addCards(bad21);

        assertThat(engine.process(state, new DrawCommand("dr", "G_WD21", declarerId, DrawSource.CLOSED_DECK, now), r21).isSuccess()).isTrue();
        String finishId = state.getTurnState().getDrawnCardInstanceId();

        EngineResult declRes = engine.process(state,
                new DeclareCommand("dec21", "G_WD21", declarerId, finishId, List.of(CardGroup.of(bad21)), now), r21);

        assertThat(declRes.isSuccess()).isTrue();
        assertThat(state.getStatus()).isEqualTo(GameStatus.COMPLETED);
        assertThat(state.getWinnerPlayerId()).isEqualTo(opponentId);
        assertThat(state.requirePlayer(declarerId).getStatus()).isEqualTo(PlayerStatus.DROPPED);
        assertThat(state.requirePlayer(declarerId).getScore()).isEqualTo(120);
        assertThat(state.requirePlayer(opponentId).getScore()).isEqualTo(0);
    }

    @Test
    @DisplayName("3-player wrong declaration drops declarer with 80 pts and advances turn to next player")
    void threePlayerWrongDeclareDropsDeclarerAndContinuesGame() {
        GameState state = startThreePlayers();
        String declarerId = state.getTurnState().getCurrentPlayerId();
        PlayerState declarer = state.requirePlayer(declarerId);
        for (CardInstance c : declarer.getHandSnapshot()) declarer.removeCard(c.getInstanceId());
        List<CardInstance> badHand = List.of(
                new CardInstance("c1", Card.of(Suit.SPADES, Rank.TWO), 1),
                new CardInstance("c2", Card.of(Suit.HEARTS, Rank.FOUR), 1),
                new CardInstance("c3", Card.of(Suit.CLUBS, Rank.SIX), 1),
                new CardInstance("c4", Card.of(Suit.DIAMONDS, Rank.EIGHT), 1),
                new CardInstance("c5", Card.of(Suit.SPADES, Rank.TEN), 1),
                new CardInstance("c6", Card.of(Suit.HEARTS, Rank.QUEEN), 1),
                new CardInstance("c7", Card.of(Suit.CLUBS, Rank.THREE), 1),
                new CardInstance("c8", Card.of(Suit.DIAMONDS, Rank.FIVE), 1),
                new CardInstance("c9", Card.of(Suit.SPADES, Rank.SEVEN), 1),
                new CardInstance("c10", Card.of(Suit.HEARTS, Rank.NINE), 1),
                new CardInstance("c11", Card.of(Suit.CLUBS, Rank.JACK), 1),
                new CardInstance("c12", Card.of(Suit.DIAMONDS, Rank.KING), 1),
                new CardInstance("c13", Card.of(Suit.SPADES, Rank.ACE), 2));
        declarer.addCards(badHand);

        assertThat(engine.process(state, new DrawCommand("dr", "G1", declarerId, DrawSource.CLOSED_DECK, now), rules).isSuccess()).isTrue();
        String finishId = state.getTurnState().getDrawnCardInstanceId();

        EngineResult declRes = engine.process(state,
                new DeclareCommand("dec3", "G1", declarerId, finishId, List.of(CardGroup.of(badHand)), now), rules);

        assertThat(declRes.isSuccess()).isTrue();
        assertThat(declRes.events()).anyMatch(e -> e instanceof DeclareRejectedEvent dr && dr.penaltyPoints() == 80 && dr.playerId().equals(declarerId));
        assertThat(declRes.events()).anyMatch(e -> e instanceof TurnChangedEvent);
        assertThat(declRes.events()).noneMatch(e -> e instanceof GameFinishedEvent);
        assertThat(state.getStatus()).isEqualTo(GameStatus.IN_PROGRESS);
        assertThat(state.getFinishCard()).isNull();
        assertThat(state.requirePlayer(declarerId).getStatus()).isEqualTo(PlayerStatus.DROPPED);
        assertThat(state.requirePlayer(declarerId).isWrongDeclaration()).isTrue();
        assertThat(state.requirePlayer(declarerId).getScore()).isEqualTo(80);
        assertThat(state.getTurnState().getCurrentPlayerId()).isNotEqualTo(declarerId);
        assertThat(state.getTurnState().getPhase()).isEqualTo(TurnPhase.AWAITING_DRAW);

        // Second player drops -> third survivor wins; wrong declarer keeps WRONG SHOW flag while normal drop does not
        String secondId = state.getTurnState().getCurrentPlayerId();
        EngineResult drop2 = engine.process(state, new DropCommand("drp2", "G1", secondId, now), rules);
        assertThat(drop2.isSuccess()).isTrue();
        assertThat(state.getStatus()).isEqualTo(GameStatus.COMPLETED);
        assertThat(state.requirePlayer(state.getWinnerPlayerId()).getScore()).isEqualTo(0);
        assertThat(state.requirePlayer(declarerId).getScore()).isEqualTo(80);
        assertThat(PlayerGameView.from(state, declarerId).viewerWrongShow()).isTrue();
        assertThat(PlayerGameView.from(state, secondId).viewerWrongShow()).isFalse();
        assertThat(PlayerGameView.from(state, secondId).opponents().stream()
                .filter(o -> o.playerId().equals(declarerId))
                .findFirst().orElseThrow().wrongShow()).isTrue();
        assertThat(PlayerGameView.from(state, declarerId).opponents().stream()
                .filter(o -> o.playerId().equals(secondId))
                .findFirst().orElseThrow().wrongShow()).isFalse();
    }
}
