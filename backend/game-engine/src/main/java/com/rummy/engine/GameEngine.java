package com.rummy.engine;

import com.rummy.engine.bot.HandEvaluator;
import com.rummy.engine.command.*;
import com.rummy.engine.event.*;
import com.rummy.engine.model.*;
import com.rummy.engine.rules.CardGroup;
import com.rummy.engine.rules.DeclarationResult;
import com.rummy.engine.rules.DeclarationValidator;
import com.rummy.engine.rules.GroupType;
import com.rummy.engine.rules.RummyRules;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Server-authoritative in-memory Game Engine.
 * Implements deterministic state transitions:
 * GameState + GameCommand -> EngineResult(GameState, List<GameEvent>)
 * 
 * Strictly decoupled from transport (WebSocket), storage (MongoDB), and networking.
 */
public final class GameEngine {

    public static final long DEFAULT_TURN_TIMEOUT_SECONDS = 45L;
    /** Extra-time bank each player gets per deal (0 = disabled). */
    public static final int DEFAULT_EXTRA_TIME_SECONDS = 0;

    /** Picks who plays first on a table's first deal (the toss). */
    private final RandomGenerator tossRandom;
    private final int extraTimeSeconds;

    public GameEngine() {
        this(new SecureRandom(), DEFAULT_EXTRA_TIME_SECONDS);
    }

    public GameEngine(RandomGenerator tossRandom, int extraTimeSeconds) {
        this.tossRandom = Objects.requireNonNull(tossRandom, "tossRandom must not be null");
        this.extraTimeSeconds = Math.max(0, extraTimeSeconds);
    }

    public EngineResult process(GameState state, GameCommand command, RummyRules rules) {
        Objects.requireNonNull(state, "GameState must not be null");
        Objects.requireNonNull(command, "GameCommand must not be null");
        Objects.requireNonNull(rules, "RummyRules must not be null");

        try {
            return switch (command) {
                case JoinCommand cmd -> handleJoin(state, cmd, rules);
                case ReadyCommand cmd -> handleReady(state, cmd);
                case StartGameCommand cmd -> handleStartGame(state, cmd, rules);
                case DrawCommand cmd -> handleDraw(state, cmd, rules);
                case DiscardCommand cmd -> handleDiscard(state, cmd, rules);
                case DeclareCommand cmd -> handleDeclare(state, cmd, rules);
                case SubmitMeldCommand cmd -> handleSubmitMeld(state, cmd, rules);
                case DropCommand cmd -> handleDrop(state, cmd, rules);
                case TimeoutCommand cmd -> handleTimeout(state, cmd, rules);
                case ShowdownTimeoutCommand cmd -> handleShowdownTimeout(state, cmd, rules);
            };
        } catch (Exception e) {
            return EngineResult.failure(state, e.getMessage());
        }
    }

    private EngineResult handleJoin(GameState state, JoinCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.WAITING_FOR_PLAYERS) {
            return EngineResult.failure(state, "Cannot join table when game status is " + state.getStatus());
        }
        if (state.getPlayers().size() >= rules.getMaxPlayers()) {
            return EngineResult.failure(state, "Table is full (max " + rules.getMaxPlayers() + " players)");
        }
        if (state.getPlayer(cmd.playerId()).isPresent()) {
            return EngineResult.failure(state, "Player " + cmd.playerId() + " is already seated at this table");
        }
        if (state.getPlayerBySeat(cmd.seatIndex()).isPresent()) {
            return EngineResult.failure(state, "Seat " + cmd.seatIndex() + " is already occupied");
        }

        PlayerState newPlayer = new PlayerState(cmd.playerId(), cmd.displayName(), cmd.seatIndex(), cmd.isBot(), cmd.avatarId());
        if (rules.isDealsGame()) {
            newPlayer.setChipBalance(rules.getInitialChipsPerPlayer());
        }
        state.addPlayer(newPlayer);

        long seq = state.nextSequence();
        String eventId = UUID.randomUUID().toString();
        PlayerJoinedEvent event = new PlayerJoinedEvent(eventId, state.getGameId(), seq, cmd.timestamp(),
                cmd.playerId(), cmd.displayName(), cmd.seatIndex(), cmd.isBot());

        return EngineResult.success(state, List.of(event));
    }

    private EngineResult handleReady(GameState state, ReadyCommand cmd) {
        if (state.getStatus() != GameStatus.WAITING_FOR_PLAYERS) {
            return EngineResult.failure(state, "Cannot ready up when game status is " + state.getStatus());
        }
        PlayerState player = state.requirePlayer(cmd.playerId());
        player.setStatus(PlayerStatus.READY);

        long seq = state.nextSequence();
        String eventId = UUID.randomUUID().toString();
        PlayerReadyEvent event = new PlayerReadyEvent(eventId, state.getGameId(), seq, cmd.timestamp(), cmd.playerId());

        return EngineResult.success(state, List.of(event));
    }

    private EngineResult handleStartGame(GameState state, StartGameCommand cmd, RummyRules rules) {
        // Rematch / Play Next Deal after a finished hand
        boolean rematch = state.getStatus() == GameStatus.COMPLETED || state.getStatus() == GameStatus.ABORTED;
        if (rematch) {
            long nonEliminatedCount = state.getPlayers().stream()
                    .filter(p -> p.getStatus() != PlayerStatus.ELIMINATED)
                    .count();
            if (nonEliminatedCount < rules.getMinPlayers()) {
                return EngineResult.failure(state, "Not enough active players to start a new deal (minimum " + rules.getMinPlayers() + ")");
            }
            Deck freshDeck = Deck.createMultiPackDeck(
                    rules.getDeckCount(),
                    rules.getPrintedJokersPerDeck(),
                    new java.security.SecureRandom());
            state.prepareForNewDeal(freshDeck);
            // Auto-ready seated non-eliminated players for immediate rematch
            for (PlayerState player : state.getPlayers()) {
                if (player.getStatus() != PlayerStatus.ELIMINATED) {
                    player.setStatus(PlayerStatus.READY);
                }
            }
        }

        if (state.getStatus() != GameStatus.WAITING_FOR_PLAYERS) {
            return EngineResult.failure(state, "Cannot start game when status is " + state.getStatus());
        }
        long nonEliminatedCount = state.getPlayers().stream()
                .filter(p -> p.getStatus() != PlayerStatus.ELIMINATED)
                .count();
        if (nonEliminatedCount < rules.getMinPlayers()) {
            return EngineResult.failure(state, "Not enough active players to start (minimum " + rules.getMinPlayers() + ")");
        }
        boolean allReady = state.getPlayers().stream()
                .filter(p -> p.getStatus() != PlayerStatus.ELIMINATED)
                .allMatch(p -> p.getStatus() == PlayerStatus.READY);
        if (!allReady) {
            return EngineResult.failure(state, "All seated active players must be READY before starting");
        }

        state.setStatus(GameStatus.DEALING);
        Deck deck = state.getDeck();
        deck.shuffle();

        // Cut wild joker
        CardInstance cutJoker = deck.draw();
        state.setCutJoker(cutJoker);

        // Deal cards only to non-eliminated players
        for (PlayerState player : state.getPlayers()) {
            if (player.getStatus() != PlayerStatus.ELIMINATED) {
                player.addCards(deck.drawBatch(rules.getCardsPerPlayer()));
                player.setStatus(PlayerStatus.ACTIVE);
                player.setExtraTimeSeconds(extraTimeSeconds);
            }
        }

        // Initial face-up discard card
        CardInstance initialDiscard = deck.draw();
        state.addToDiscardPile(initialDiscard);
        state.setLastDiscardAuto(false);

        List<PlayerState> activePlayers = state.getPlayers().stream()
                .filter(p -> p.getStatus() == PlayerStatus.ACTIVE)
                .sorted(Comparator.comparingInt(PlayerState::getSeatIndex))
                .toList();

        PlayerState firstPlayer;
        if (!rematch && state.getDealNumber() <= 1) {
            // First deal at this table: a random toss decides who plays first; the dealer sits just before them.
            int first = tossRandom.nextInt(activePlayers.size());
            firstPlayer = activePlayers.get(first);
            int dealer = (first - 1 + activePlayers.size()) % activePlayers.size();
            state.setDealerSeatIndex(activePlayers.get(dealer).getSeatIndex());
        } else {
            // Later deals: the dealer has rotated; the player after the dealer plays first.
            int dealerSeat = state.getDealerSeatIndex();
            firstPlayer = activePlayers.stream()
                    .filter(p -> p.getSeatIndex() > dealerSeat)
                    .findFirst()
                    .orElse(activePlayers.get(0));
        }

        // Account for dealing animation so the first player's turn timer starts after card distribution
        int totalCardsDealt = (int) (state.getPlayers().stream().filter(p -> p.getStatus() == PlayerStatus.ACTIVE).count() * rules.getCardsPerPlayer());
        long dealDurationMs = Math.max(0, totalCardsDealt - 1) * 120L + 460L + 280L;
        long dealDurationSeconds = (long) Math.ceil(dealDurationMs / 1000.0);
        long firstTurnTimeout = DEFAULT_TURN_TIMEOUT_SECONDS + dealDurationSeconds;

        TurnState turn = TurnState.startTurn(1, firstPlayer.getPlayerId(), cmd.timestamp(), firstTurnTimeout);
        state.setTurnState(turn);
        state.setDealStartedAt(cmd.timestamp());
        state.setDealDurationMs(dealDurationMs);
        state.setStatus(GameStatus.IN_PROGRESS);

        long seq = state.nextSequence();
        String eventId = UUID.randomUUID().toString();
        List<String> playerIds = state.getPlayers().stream()
                .filter(p -> p.getStatus() == PlayerStatus.ACTIVE)
                .map(PlayerState::getPlayerId)
                .toList();

        GameStartedEvent event = new GameStartedEvent(eventId, state.getGameId(), seq, cmd.timestamp(),
                cutJoker, initialDiscard, playerIds, firstPlayer.getPlayerId(), turn.getTurnDeadline());

        return EngineResult.success(state, List.of(event));
    }

    private EngineResult handleDraw(GameState state, DrawCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.IN_PROGRESS) {
            return EngineResult.failure(state, "Game is not in progress");
        }
        TurnState turn = state.getTurnState();
        if (turn == null || !turn.getCurrentPlayerId().equals(cmd.playerId())) {
            return EngineResult.failure(state, "It is not your turn to draw");
        }
        if (turn.getPhase() != TurnPhase.AWAITING_DRAW) {
            return EngineResult.failure(state, "Cannot draw; current phase is " + turn.getPhase());
        }

        PlayerState player = state.requirePlayer(cmd.playerId());
        int expectedHand = rules.getCardsPerPlayer();
        if (player.getHandSize() != expectedHand) {
            return EngineResult.failure(state, "Expected hand size of " + expectedHand + " before draw, but found " + player.getHandSize());
        }

        CardInstance drawnCard;
        boolean fromDiscard;

        if (cmd.source() == DrawSource.CLOSED_DECK) {
            if (state.getDeck().isEmpty()) {
                // Recycle discard pile per rule R8
                if (state.getDiscardPile().size() <= 1) {
                    return EngineResult.failure(state, "Deck and discard pile are exhausted");
                }
                CardInstance topDiscard = state.takeTopDiscard();
                List<CardInstance> recyclePile = new ArrayList<>(state.getDiscardPile());
                state.clearDiscardPile();
                state.getDeck().recycleDiscardPile(recyclePile);
                state.addToDiscardPile(topDiscard);
            }
            drawnCard = state.getDeck().draw();
            fromDiscard = false;
        } else {
            if (state.getDiscardPile().isEmpty()) {
                return EngineResult.failure(state, "Discard pile is empty");
            }
            if (!state.isTopDiscardPickable()) {
                return EngineResult.failure(state, "Cannot pick a joker from the open discard pile");
            }
            drawnCard = state.takeTopDiscard();
            fromDiscard = true;
        }

        player.addCard(drawnCard);
        state.setTurnState(turn.withCardDrawn(drawnCard.getInstanceId(), fromDiscard));

        long seq = state.nextSequence();
        String eventId = UUID.randomUUID().toString();
        CardDrawnEvent event = new CardDrawnEvent(eventId, state.getGameId(), seq, cmd.timestamp(),
                cmd.playerId(), cmd.source(), drawnCard, player.getHandSize());

        return EngineResult.success(state, List.of(event));
    }

    private EngineResult handleDiscard(GameState state, DiscardCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.IN_PROGRESS) {
            return EngineResult.failure(state, "Game is not in progress");
        }
        TurnState turn = state.getTurnState();
        if (turn == null || !turn.getCurrentPlayerId().equals(cmd.playerId())) {
            return EngineResult.failure(state, "It is not your turn to discard");
        }
        if (turn.getPhase() != TurnPhase.AWAITING_DISCARD) {
            return EngineResult.failure(state, "Cannot discard; current phase is " + turn.getPhase());
        }

        PlayerState player = state.requirePlayer(cmd.playerId());
        int expectedHand = rules.getCardsPerPlayer() + 1;
        if (player.getHandSize() != expectedHand) {
            return EngineResult.failure(state, "Expected hand size of " + expectedHand + " before discard, but found " + player.getHandSize());
        }
        if (!player.hasCard(cmd.cardInstanceId())) {
            return EngineResult.failure(state, "Card " + cmd.cardInstanceId() + " is not in player's hand");
        }
        if (turn.isDrawnFromDiscard() && cmd.cardInstanceId().equals(turn.getDrawnCardInstanceId())) {
            return EngineResult.failure(state, "Cannot discard the card you just picked from the open discard pile");
        }

        CardInstance discarded = player.removeCard(cmd.cardInstanceId());
        state.addToDiscardPile(discarded);
        state.setLastDiscardAuto(false);
        player.recordTurnCompleted();

        List<GameEvent> events = new ArrayList<>();

        long discardSeq = state.nextSequence();
        String discardEventId = UUID.randomUUID().toString();
        events.add(new CardDiscardedEvent(discardEventId, state.getGameId(), discardSeq, cmd.timestamp(),
                cmd.playerId(), discarded, player.getHandSize()));

        // Advance to next active player
        Optional<PlayerState> nextOpt = state.nextActivePlayer(cmd.playerId());
        if (nextOpt.isEmpty()) {
            // No other active player remains -> end game
            return finishGameWithSingleRemainingPlayer(state, player, cmd.timestamp(), events);
        }

        PlayerState nextPlayer = nextOpt.get();
        TurnState nextTurn = TurnState.startTurn(turn.getTurnNumber() + 1, nextPlayer.getPlayerId(),
                cmd.timestamp(), DEFAULT_TURN_TIMEOUT_SECONDS);
        state.setTurnState(nextTurn);

        long turnSeq = state.nextSequence();
        String turnEventId = UUID.randomUUID().toString();
        events.add(new TurnChangedEvent(turnEventId, state.getGameId(), turnSeq, cmd.timestamp(),
                cmd.playerId(), nextPlayer.getPlayerId(), nextTurn.getTurnNumber(), nextTurn.getTurnDeadline()));

        return EngineResult.success(state, events);
    }

    private EngineResult handleDeclare(GameState state, DeclareCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.IN_PROGRESS) {
            return EngineResult.failure(state, "Game is not in progress");
        }
        TurnState turn = state.getTurnState();
        if (turn == null || !turn.getCurrentPlayerId().equals(cmd.playerId())) {
            return EngineResult.failure(state, "It is not your turn to declare");
        }
        if (turn.getPhase() != TurnPhase.AWAITING_DISCARD) {
            return EngineResult.failure(state, "Cannot declare; must draw first");
        }

        PlayerState player = state.requirePlayer(cmd.playerId());
        int expectedHand = rules.getCardsPerPlayer() + 1;
        if (player.getHandSize() != expectedHand) {
            return EngineResult.failure(state, "Expected " + expectedHand + " cards (" + rules.getCardsPerPlayer() + " hand + 1 finish) to declare, but found " + player.getHandSize());
        }
        if (!player.hasCard(cmd.finishCardInstanceId())) {
            return EngineResult.failure(state, "Finish card " + cmd.finishCardInstanceId() + " not found in hand");
        }
        if (turn.isDrawnFromDiscard() && cmd.finishCardInstanceId().equals(turn.getDrawnCardInstanceId())) {
            return EngineResult.failure(state, "Cannot finish with the card you just picked from the open discard pile");
        }
        if (!groupsMatchHandWithoutFinish(cmd, player)) {
            return EngineResult.failure(state, "Declared groups must contain each of your other "
                    + rules.getCardsPerPlayer() + " cards exactly once, without the finish card");
        }

        // Temporarily take finish card out of hand
        CardInstance finishCard = player.removeCard(cmd.finishCardInstanceId());
        state.setFinishCard(finishCard);

        Card cutCard = state.getCutJoker() != null ? state.getCutJoker().getCard() : null;
        DeclarationResult result = rules.validateDeclaration(cmd.groups(), cutCard);

        List<GameEvent> events = new ArrayList<>();

        if (result.isValid()) {
            // Valid declaration!
            player.markDeclared();
            player.setScore(0);
            state.setStatus(GameStatus.SHOWDOWN);
            state.setWinnerPlayerId(cmd.playerId());
            state.setWinningGroups(cmd.groups());

            Instant showdownDeadline = cmd.timestamp().plusSeconds(30);
            state.setShowdownDeadline(showdownDeadline);

            long seq = state.nextSequence();
            String startEventId = UUID.randomUUID().toString();
            events.add(new ShowdownStartedEvent(startEventId, state.getGameId(), seq, cmd.timestamp(),
                    cmd.playerId(), cmd.groups(), showdownDeadline));

            return EngineResult.success(state, events);
        } else {
            // Invalid / Wrong Declaration
            player.markWrongDeclaration(rules.getWrongDeclarationPenalty());
            state.addToDiscardPile(finishCard);
            state.setFinishCard(null);

            long declSeq = state.nextSequence();
            String declEventId = UUID.randomUUID().toString();
            events.add(new DeclareRejectedEvent(declEventId, state.getGameId(), declSeq, cmd.timestamp(),
                    cmd.playerId(), finishCard, rules.getWrongDeclarationPenalty(), result.errors()));

            // Check if only 1 active player remains after the wrong declaration
            if (state.activePlayerCount() <= 1) {
                PlayerState lastPlayer = state.getPlayers().stream()
                        .filter(p -> p.getStatus() == PlayerStatus.ACTIVE)
                        .findFirst()
                        .orElse(player);
                return finishGameWithSingleRemainingPlayer(state, lastPlayer, cmd.timestamp(), events);
            }

            PlayerState nextPlayer = state.nextActivePlayer(cmd.playerId()).orElseThrow();
            TurnState nextTurn = TurnState.startTurn(turn.getTurnNumber() + 1, nextPlayer.getPlayerId(),
                    cmd.timestamp(), DEFAULT_TURN_TIMEOUT_SECONDS);
            state.setTurnState(nextTurn);

            long turnSeq = state.nextSequence();
            String turnEventId = UUID.randomUUID().toString();
            events.add(new TurnChangedEvent(turnEventId, state.getGameId(), turnSeq, cmd.timestamp(),
                    cmd.playerId(), nextPlayer.getPlayerId(), nextTurn.getTurnNumber(), nextTurn.getTurnDeadline()));

            return EngineResult.success(state, events);
        }
    }

    private EngineResult handleSubmitMeld(GameState state, SubmitMeldCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.SHOWDOWN) {
            return EngineResult.failure(state, "Game is not in showdown phase");
        }
        PlayerState player = state.requirePlayer(cmd.playerId());
        if (player.getStatus() != PlayerStatus.ACTIVE || cmd.playerId().equals(state.getWinnerPlayerId())) {
            return EngineResult.failure(state, "You cannot submit a meld");
        }
        
        state.addSubmittedMeld(cmd.playerId(), cmd.groups());
        
        long seq = state.nextSequence();
        String eventId = UUID.randomUUID().toString();
        List<GameEvent> events = new ArrayList<>();
        events.add(new MeldSubmittedEvent(eventId, state.getGameId(), seq, cmd.timestamp(), cmd.playerId()));

        // Check if all active non-winner players have submitted
        long activeOpponents = state.getPlayers().stream()
                .filter(p -> p.getStatus() == PlayerStatus.ACTIVE && !p.getPlayerId().equals(state.getWinnerPlayerId()))
                .count();
        if (state.getSubmittedMelds().size() >= activeOpponents) {
            return finishGameAfterShowdown(state, cmd.timestamp(), rules, events);
        }

        return EngineResult.success(state, events);
    }

    private EngineResult handleShowdownTimeout(GameState state, ShowdownTimeoutCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.SHOWDOWN) {
            return EngineResult.failure(state, "Game is not in showdown phase");
        }
        return finishGameAfterShowdown(state, cmd.timestamp(), rules, new ArrayList<>());
    }

    private EngineResult finishGameAfterShowdown(GameState state, Instant timestamp, RummyRules rules, List<GameEvent> previousEvents) {
        state.setStatus(GameStatus.COMPLETED);
        
        Map<String, Integer> scoreMap = new HashMap<>();
        scoreMap.put(state.getWinnerPlayerId(), 0);

        for (PlayerState opponent : state.getPlayers()) {
            if (!opponent.getPlayerId().equals(state.getWinnerPlayerId()) && opponent.getStatus() == PlayerStatus.ACTIVE) {
                Card cutCard = state.getCutJoker() != null ? state.getCutJoker().getCard() : null;
                int bestAuto = rules.scoreLosingHand(opponent.getHandSnapshot(), cutCard);
                int penalty;
                if (state.getSubmittedMelds().containsKey(opponent.getPlayerId())) {
                    int submitted = rules.calculateLosingScore(state.getSubmittedMelds().get(opponent.getPlayerId()), cutCard);
                    penalty = Math.min(submitted, bestAuto);
                } else {
                    // Showdown timed out or client did not submit manually -> auto-score best arrangement
                    penalty = bestAuto;
                }
                opponent.setScore(penalty);
                opponent.addCumulativeScore(penalty);
                scoreMap.put(opponent.getPlayerId(), penalty);
            } else if (opponent.getStatus() == PlayerStatus.DROPPED) {
                scoreMap.put(opponent.getPlayerId(), opponent.getScore());
            } else if (opponent.getStatus() == PlayerStatus.ELIMINATED || opponent.getStatus() == PlayerStatus.READY) {
                scoreMap.put(opponent.getPlayerId(), 0);
            }
        }

        long declSeq = state.nextSequence();
        String declEventId = UUID.randomUUID().toString();
        previousEvents.add(new DeclareAcceptedEvent(declEventId, state.getGameId(), declSeq, timestamp,
                state.getWinnerPlayerId(), state.getFinishCard(), state.getWinningGroups(), scoreMap));

        long finishSeq = state.nextSequence();
        String finishEventId = UUID.randomUUID().toString();
        previousEvents.add(new GameFinishedEvent(finishEventId, state.getGameId(), finishSeq, timestamp,
                state.getWinnerPlayerId(), scoreMap));

        return EngineResult.success(state, previousEvents);
    }

    private EngineResult handleDrop(GameState state, DropCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.IN_PROGRESS) {
            return EngineResult.failure(state, "Game is not in progress");
        }
        PlayerState player = state.requirePlayer(cmd.playerId());
        if (player.getStatus() != PlayerStatus.ACTIVE) {
            return EngineResult.failure(state, "Player is not active");
        }

        if (!cmd.isForfeit()) {
            int nonEliminatedContenders = (int) state.getPlayers().stream()
                    .filter(p -> p.getStatus() != PlayerStatus.ELIMINATED)
                    .count();
            if (!rules.isManualDropAllowed(nonEliminatedContenders)) {
                return EngineResult.failure(state, "Manual drop is not allowed in 2-player Deals or Pool Rummy");
            }
        }

        TurnState turn = state.getTurnState();
        boolean afterDraw = turn != null && turn.getCurrentPlayerId().equals(cmd.playerId())
                && turn.getPhase() == TurnPhase.AWAITING_DISCARD;
        if (afterDraw && !cmd.isForfeit()) {
            return EngineResult.failure(state, "Cannot drop after drawing a card. You must discard.");
        }
        if (!cmd.isForfeit() && (turn == null || !turn.getCurrentPlayerId().equals(cmd.playerId()))) {
            return EngineResult.failure(state, "You can only drop on your own turn, before drawing.");
        }

        boolean isFirstDrop = !afterDraw && !player.hasTakenFirstTurn() && player.getConsecutiveMissedTurns() == 0;
        int penalty;
        if (cmd.isForfeit() && (afterDraw || rules.isEliminationGame() || rules.isDealsGame())) {
            penalty = rules.getMaximumPenalty();
        } else {
            // Leaving a points table before drawing costs the same as dropping.
            penalty = isFirstDrop ? rules.getFirstDropPenalty() : rules.getMiddleDropPenalty();
        }
        player.markDropped(penalty);

        List<GameEvent> events = new ArrayList<>();
        long remainingActive = state.activePlayerCount();

        long dropSeq = state.nextSequence();
        String dropEventId = UUID.randomUUID().toString();
        events.add(new PlayerDroppedEvent(dropEventId, state.getGameId(), dropSeq, cmd.timestamp(),
                cmd.playerId(), isFirstDrop, penalty, remainingActive));

        if (remainingActive <= 1) {
            PlayerState winner = state.getPlayers().stream()
                    .filter(p -> p.getStatus() == PlayerStatus.ACTIVE)
                    .findFirst()
                    .orElse(player);
            return finishGameWithSingleRemainingPlayer(state, winner, cmd.timestamp(), events);
        }

        // If it was the dropped player's turn, advance turn
        if (turn != null && turn.getCurrentPlayerId().equals(cmd.playerId())) {
            PlayerState nextPlayer = state.nextActivePlayer(cmd.playerId()).orElseThrow();
            TurnState nextTurn = TurnState.startTurn(turn.getTurnNumber() + 1, nextPlayer.getPlayerId(),
                    cmd.timestamp(), DEFAULT_TURN_TIMEOUT_SECONDS);
            state.setTurnState(nextTurn);

            long turnSeq = state.nextSequence();
            String turnEventId = UUID.randomUUID().toString();
            events.add(new TurnChangedEvent(turnEventId, state.getGameId(), turnSeq, cmd.timestamp(),
                    cmd.playerId(), nextPlayer.getPlayerId(), nextTurn.getTurnNumber(), nextTurn.getTurnDeadline()));
        }

        return EngineResult.success(state, events);
    }

    private EngineResult handleTimeout(GameState state, TimeoutCommand cmd, RummyRules rules) {
        if (state.getStatus() != GameStatus.IN_PROGRESS) {
            return EngineResult.failure(state, "Game is not in progress");
        }
        TurnState turn = state.getTurnState();
        if (turn == null || !turn.getCurrentPlayerId().equals(cmd.playerId())) {
            return EngineResult.failure(state, "Turn does not match timeout player");
        }

        PlayerState player = state.requirePlayer(cmd.playerId());
        if (!turn.isExtraTime() && player.getExtraTimeSeconds() > 0) {
            // Normal time is up: continue the same turn on the player's extra-time bank.
            Instant extendedDeadline = cmd.timestamp().plusSeconds(player.getExtraTimeSeconds());
            player.setExtraTimeSeconds(0);
            state.setTurnState(turn.withExtraTime(extendedDeadline));
            return EngineResult.success(state, List.of());
        }
        player.incrementMissedTurns();

        List<GameEvent> events = new ArrayList<>();

        if (player.getConsecutiveMissedTurns() >= 3) {
            // Auto-drop rule: 3 consecutive missed turns
            int penalty = rules.getAutoDropPenalty();
            player.markDropped(penalty);

            long remaining = state.activePlayerCount();
            long dropSeq = state.nextSequence();
            events.add(new PlayerDroppedEvent(UUID.randomUUID().toString(), state.getGameId(), dropSeq,
                    cmd.timestamp(), cmd.playerId(), false, penalty, remaining));

            if (remaining <= 1) {
                PlayerState winner = state.getPlayers().stream()
                        .filter(p -> p.getStatus() == PlayerStatus.ACTIVE)
                        .findFirst()
                        .orElse(player);
                return finishGameWithSingleRemainingPlayer(state, winner, cmd.timestamp(), events);
            }
        } else {
            // Auto-discard if player drew but timed out on discard
            int expectedHandBeforeDiscard = rules.getCardsPerPlayer() + 1;
            if (turn.getPhase() == TurnPhase.AWAITING_DISCARD && player.getHandSize() == expectedHandBeforeDiscard) {
                String drawnId = turn.getDrawnCardInstanceId();
                Card cutCard = state.getCutJoker() != null ? state.getCutJoker().getCard() : null;
                String targetDiscardId = turn.isDrawnFromDiscard()
                        ? chooseTimeoutDiscardForOpenPickup(player, drawnId, cutCard, rules)
                        : drawnId;
                if (targetDiscardId != null && player.hasCard(targetDiscardId)) {
                    CardInstance autoDiscarded = player.removeCard(targetDiscardId);
                    state.addToDiscardPile(autoDiscarded);
                    state.setLastDiscardAuto(true);
                    long discardSeq = state.nextSequence();
                    events.add(new CardDiscardedEvent(UUID.randomUUID().toString(), state.getGameId(),
                            discardSeq, cmd.timestamp(), cmd.playerId(), autoDiscarded, player.getHandSize()));
                } else {
                    state.setLastDiscardAuto(false);
                }
            } else {
                state.setLastDiscardAuto(false);
            }
        }

        // Advance turn
        Optional<PlayerState> nextOpt = state.nextActivePlayer(cmd.playerId());
        if (nextOpt.isPresent()) {
            PlayerState nextPlayer = nextOpt.get();
            TurnState nextTurn = TurnState.startTurn(turn.getTurnNumber() + 1, nextPlayer.getPlayerId(),
                    cmd.timestamp(), DEFAULT_TURN_TIMEOUT_SECONDS);
            state.setTurnState(nextTurn);

            long turnSeq = state.nextSequence();
            events.add(new TurnChangedEvent(UUID.randomUUID().toString(), state.getGameId(), turnSeq,
                    cmd.timestamp(), cmd.playerId(), nextPlayer.getPlayerId(), nextTurn.getTurnNumber(), nextTurn.getTurnDeadline()));
        }

        return EngineResult.success(state, events);
    }

    private static String chooseTimeoutDiscardForOpenPickup(
            PlayerState player,
            String drawnId,
            Card cutJoker,
            RummyRules rules) {
        List<CardInstance> others = player.getHandSnapshot().stream()
                .filter(c -> !c.getInstanceId().equals(drawnId))
                .toList();
        if (others.isEmpty()) {
            return drawnId;
        }

        List<CardInstance> deadwoodNonJokers = new ArrayList<>();
        List<CardGroup> groups = HandEvaluator.bestGroupingForHand(others, cutJoker, rules);
        for (CardGroup group : groups) {
            if (DeclarationValidator.classifyGroup(group, cutJoker) == GroupType.INVALID) {
                for (CardInstance c : group.getCards()) {
                    if (!c.getCard().isWildJoker(cutJoker)) {
                        deadwoodNonJokers.add(c);
                    }
                }
            }
        }

        List<CardInstance> pool = !deadwoodNonJokers.isEmpty()
                ? deadwoodNonJokers
                : others.stream().filter(c -> !c.getCard().isWildJoker(cutJoker)).toList();
        if (pool.isEmpty()) {
            pool = others;
        }
        return pool.stream()
                .max(Comparator.comparingInt(c -> c.getCard().points(cutJoker)))
                .map(CardInstance::getInstanceId)
                .orElse(others.get(0).getInstanceId());
    }

    private static boolean groupsMatchHandWithoutFinish(DeclareCommand cmd, PlayerState player) {
        if (cmd.groups() == null) {
            return false;
        }
        Set<String> expected = new HashSet<>();
        for (CardInstance c : player.getHandSnapshot()) {
            expected.add(c.getInstanceId());
        }
        expected.remove(cmd.finishCardInstanceId());
        Set<String> declared = new HashSet<>();
        for (var group : cmd.groups()) {
            for (CardInstance c : group.getCards()) {
                if (!expected.contains(c.getInstanceId()) || !declared.add(c.getInstanceId())) {
                    return false;
                }
            }
        }
        return declared.size() == expected.size();
    }

    private EngineResult finishGameWithSingleRemainingPlayer(GameState state, PlayerState winner,
                                                             Instant timestamp, List<GameEvent> events) {
        state.setStatus(GameStatus.COMPLETED);
        state.setWinnerPlayerId(winner.getPlayerId());
        winner.setScore(0);
        state.setWinningGroups(null);

        Map<String, Integer> scoreMap = new HashMap<>();
        for (PlayerState p : state.getPlayers()) {
            if (p.getStatus() == PlayerStatus.ELIMINATED || p.getStatus() == PlayerStatus.READY) {
                scoreMap.put(p.getPlayerId(), 0);
            } else {
                scoreMap.put(p.getPlayerId(), p.getScore());
            }
        }

        long finishSeq = state.nextSequence();
        String finishEventId = UUID.randomUUID().toString();
        events.add(new GameFinishedEvent(finishEventId, state.getGameId(), finishSeq, timestamp,
                winner.getPlayerId(), scoreMap));

        return EngineResult.success(state, events);
    }
}
