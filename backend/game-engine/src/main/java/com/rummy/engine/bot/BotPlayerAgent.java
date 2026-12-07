package com.rummy.engine.bot;

import com.rummy.engine.command.*;
import com.rummy.engine.model.Card;
import com.rummy.engine.model.CardInstance;
import com.rummy.engine.model.PlayerGameView;
import com.rummy.engine.model.PlayerStatus;
import com.rummy.engine.model.TurnPhase;
import com.rummy.engine.rules.RummyRules;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Production AI Bot Player implementing zero-knowledge fair play.
 * Generates valid GameCommands based strictly on the player's private PlayerGameView
 * and public table history (picks, discards, passed open cards, standings, and rules).
 */
public final class BotPlayerAgent implements PlayerAgent {

    public static final String BOT_VERSION = "3.0.0";

    /** Chance of playing one more turn on a hand it would middle-drop, so drops do not land on a fixed beat. */
    static final double DROP_HESITATION = 0.10;
    /** Standard improvement (in {@link HandSolver#cost} points) required to expose hand by taking open card. */
    static final int OPEN_CARD_MIN_GAIN = 8;
    /** Lower pickup threshold when an open card completes the mandatory 2nd sequence. */
    static final int OPEN_CARD_SECOND_SEQ_GAIN = 4;
    /** Lower pickup threshold when an open card leaves <= 2 unmelded cards (1-away wait). */
    static final int OPEN_CARD_ONE_AWAY_GAIN = 2;

    private final String playerId;
    private final String displayName;
    private final BotDifficulty difficulty;
    private final Random random;
    private final Set<Card> opponentPicks;
    private final Map<String, Set<Card>> opponentPicksByPlayer;
    private final Map<String, List<Card>> opponentDiscardsByPlayer;
    private final Map<String, Set<Card>> opponentPassedByPlayer;
    private int botTurnCountInDeal;

    // Hand State Caching
    private String lastHandState = "";
    private HandEvaluator.EvaluationResult cachedDeadwood;

    public BotPlayerAgent(String playerId, String displayName, BotDifficulty difficulty) {
        this(playerId, displayName, difficulty, new Random());
    }

    BotPlayerAgent(String playerId, String displayName, BotDifficulty difficulty, Random random) {
        this.playerId = Objects.requireNonNull(playerId, "playerId must not be null");
        this.displayName = displayName != null ? displayName : "Bot_" + playerId;
        this.difficulty = difficulty != null ? difficulty : BotDifficulty.MEDIUM;
        this.random = random;
        this.opponentPicks = ConcurrentHashMap.newKeySet();
        this.opponentPicksByPlayer = new ConcurrentHashMap<>();
        this.opponentDiscardsByPlayer = new ConcurrentHashMap<>();
        this.opponentPassedByPlayer = new ConcurrentHashMap<>();
        this.botTurnCountInDeal = 0;
    }

    @Override
    public String getPlayerId() {
        return playerId;
    }

    @Override
    public boolean isBot() {
        return true;
    }

    public BotDifficulty getDifficulty() {
        return difficulty;
    }

    public String getVersion() {
        return BOT_VERSION;
    }

    /** Records a card picked by an opponent from the open discard pile. */
    public void recordOpponentPick(Card card) {
        if (card != null && !card.isPrintedJoker()) {
            opponentPicks.add(card);
        }
    }

    /**
     * Records a card picked by a specific opponent player.
     * Enables downstream-specific defense against the next player clockwise.
     */
    public void recordOpponentPick(String opponentPlayerId, Card card) {
        if (card != null && !card.isPrintedJoker()) {
            opponentPicks.add(card);
            if (opponentPlayerId != null) {
                opponentPicksByPlayer.computeIfAbsent(opponentPlayerId,
                        k -> ConcurrentHashMap.newKeySet()).add(card);
            }
        }
    }

    /**
     * Records a card an opponent threw away in chronological order.
     */
    public void recordOpponentDiscard(String opponentPlayerId, Card card) {
        if (opponentPlayerId != null && card != null && !card.isPrintedJoker()) {
            opponentDiscardsByPlayer.computeIfAbsent(opponentPlayerId,
                    k -> new CopyOnWriteArrayList<>()).add(card);
        }
    }

    /**
     * Records a pickable open discard card that an opponent explicitly passed over (drew from closed deck instead).
     */
    public void recordOpponentPass(String opponentPlayerId, Card ignoredOpenCard) {
        if (opponentPlayerId != null && ignoredOpenCard != null && !ignoredOpenCard.isPrintedJoker()) {
            opponentPassedByPlayer.computeIfAbsent(opponentPlayerId,
                    k -> ConcurrentHashMap.newKeySet()).add(ignoredOpenCard);
        }
    }

    /** Resets the memory of opponent table actions at the start of each new deal. */
    public void resetDealMemory() {
        opponentPicks.clear();
        opponentPicksByPlayer.clear();
        opponentDiscardsByPlayer.clear();
        opponentPassedByPlayer.clear();
        botTurnCountInDeal = 0;
        lastHandState = "";
        cachedDeadwood = null;
    }

    public Set<Card> getOpponentPicks() {
        return Collections.unmodifiableSet(opponentPicks);
    }

    public Map<String, Set<Card>> getOpponentPicksByPlayer() {
        return Collections.unmodifiableMap(opponentPicksByPlayer);
    }

    public Map<String, Set<Card>> getOpponentPassedByPlayer() {
        return Collections.unmodifiableMap(opponentPassedByPlayer);
    }

    @Override
    public GameCommand decideAction(PlayerGameView view, RummyRules rules) {
        Objects.requireNonNull(view, "PlayerGameView must not be null");
        Objects.requireNonNull(rules, "RummyRules must not be null");

        if (!view.isMyTurn()) {
            throw new IllegalStateException("Bot " + playerId + " cannot act when it is not its turn");
        }

        Card cutCard = view.cutJoker() != null ? view.cutJoker().getCard() : null;
        Instant now = Instant.now();
        String cmdId = UUID.randomUUID().toString();

        if (view.turnPhase() == TurnPhase.AWAITING_DRAW) {
            botTurnCountInDeal++;

            int activeOpponents = (int) view.opponents().stream()
                    .filter(o -> o.status() == PlayerStatus.ACTIVE)
                    .count();
            int contenderCount = 1 + (int) view.opponents().stream()
                    .filter(o -> !o.isEliminated() && o.status() != PlayerStatus.ELIMINATED)
                    .count();
            boolean manualDropAllowed = view.manualDropAllowed()
                    && (rules == null || rules.isManualDropAllowed(contenderCount));

            // Turn-1 smart first drop: (a) multiplayer hopeless brick hand, OR (b) Deals final-deal chip lead lock
            if (manualDropAllowed && !view.hasTakenFirstTurn() && view.firstDropAvailable() && difficulty == BotDifficulty.HARD) {
                if (HandEvaluator.shouldTakeFirstDrop(view.hand(), cutCard, rules,
                        view.viewerCumulativeScore(), view.eliminationThreshold(), activeOpponents)) {
                    return new DropCommand(cmdId, view.gameId(), playerId, now);
                }
                long chipLead = dealsChipLead(view);
                if (HandEvaluator.shouldTakeDealsProtectiveDrop(view.hand(), cutCard, rules,
                        chipLead, view.dealNumber(), view.totalDeals(), contenderCount)) {
                    return new DropCommand(cmdId, view.gameId(), playerId, now);
                }
            }

            boolean opponentInBustZone = isAnyActiveOpponentInPoolBustZone(view);
            if (manualDropAllowed && view.hasTakenFirstTurn() && difficulty != BotDifficulty.EASY && !shouldHoldInDeals(view, rules)
                    && !opponentInBustZone) {
                if (HandEvaluator.shouldTakeMiddleDrop(view.hand(), cutCard, rules, view.viewerCumulativeScore(),
                        view.eliminationThreshold(), botTurnCountInDeal, activeOpponents)
                        && random.nextDouble() >= DROP_HESITATION) {
                    return new DropCommand(cmdId, view.gameId(), playerId, now);
                }
            }

            return decideDraw(view, cutCard, rules, cmdId, now);
        } else if (view.turnPhase() == TurnPhase.AWAITING_DISCARD) {
            return decideDiscardOrDeclare(view, cutCard, rules, cmdId, now);
        }

        throw new IllegalStateException("Unhandled turn phase for bot: " + view.turnPhase());
    }

    private GameCommand decideDraw(PlayerGameView view, Card cutCard, RummyRules rules, String cmdId, Instant now) {
        CardInstance topDiscard = view.topDiscard();

        if (topDiscard != null) {
            boolean isTopJoker = topDiscard.isPrintedJoker() || (cutCard != null && topDiscard.getCard().isWildJoker(cutCard));
            if (isTopJoker && view.topDiscardPickable()) {
                return new DrawCommand(cmdId, view.gameId(), playerId, DrawSource.DISCARD_PILE, now);
            }
            if (!isTopJoker) {
                // INTENTIONAL BLUNDER: Medium bot has 8% chance to ignore a good open card
                boolean blunder = (difficulty == BotDifficulty.MEDIUM && random.nextDouble() < 0.08);
                int deckCount = rules != null ? rules.getDeckCount() : 2;

                if (!blunder) {
                    // 1. Instant win declaration check
                    List<CardInstance> potentialHand = new ArrayList<>(view.hand());
                    potentialHand.add(topDiscard);
                    if (HandEvaluator.findWinningDeclaration(potentialHand, cutCard, rules).isPresent()) {
                        return new DrawCommand(cmdId, view.gameId(), playerId, DrawSource.DISCARD_PILE, now);
                    }

                    // 2. Pure Sequence / Tunnela priority: if open card creates one naturally, pick it immediately!
                    if (HandEvaluator.doesCardFormPureSequence(topDiscard, view.hand())) {
                        return new DrawCommand(cmdId, view.gameId(), playerId, DrawSource.DISCARD_PILE, now);
                    }

                    // 3. Variants requiring 3 pure sequences (21-Card): only pick non-pure open cards once 3 pures exist
                    int requiredPure = rules != null ? rules.getRequiredPureSequences() : 1;
                    if (requiredPure >= 3) {
                        int pureCount = HandEvaluator.countPureSequences(view.hand(), cutCard);
                        if (pureCount >= requiredPure && takingOpenCardPays21(potentialHand, cutCard)) {
                            return new DrawCommand(cmdId, view.gameId(), playerId, DrawSource.DISCARD_PILE, now);
                        }
                    } else {
                        boolean hasPure = HandEvaluator.hasPureSequence(view.hand(), cutCard);
                        String nextPlayerId = findNextActiveOpponentId(view);
                        boolean denialCandidate = difficulty == BotDifficulty.HARD
                                && nextPlayerId != null
                                && opponentPicksByPlayer.getOrDefault(nextPlayerId, Set.of()).size() >= 2
                                && BotInference.heatmapDanger(topDiscard, opponentPicksByPlayer, nextPlayerId) >= 80;
                        boolean mitigationUrgent = difficulty == BotDifficulty.HARD
                                && isScoreMitigationUrgent(view, cutCard);
                        if (takingOpenCardPays(potentialHand, topDiscard, cutCard, hasPure, denialCandidate, mitigationUrgent)) {
                            return new DrawCommand(cmdId, view.gameId(), playerId, DrawSource.DISCARD_PILE, now);
                        }
                    }
                }
            }
        }

        return new DrawCommand(cmdId, view.gameId(), playerId, DrawSource.CLOSED_DECK, now);
    }

    /**
     * Evaluates whether picking the open card improves the hand via meld completion, 2nd sequence/1-away step,
     * opponent-blocking denial pickup, or score-mitigation deadwood dumping under late-game show threat.
     */
    private boolean takingOpenCardPays(
            List<CardInstance> handWithOpenCard,
            CardInstance openCard,
            Card cutCard,
            boolean hasPure,
            boolean denialCandidate,
            boolean mitigationUrgent
    ) {
        int openIndex = handWithOpenCard.size() - 1;
        if (!HandSolver.fits(handWithOpenCard)) {
            return hasPure && HandEvaluator.doesCardImproveHand(openCard, handWithOpenCard.subList(0, openIndex), cutCard);
        }
        HandSolver solver = new HandSolver(handWithOpenCard, cutCard);
        HandSolver.Solution now = solver.solve(solver.without(openIndex));
        HandSolver.Solution bestAfter = null;
        for (int i = 0; i < handWithOpenCard.size(); i++) {
            if (i != openIndex) {
                HandSolver.Solution cand = solver.solve(solver.without(i));
                if (bestAfter == null || cand.cost() < bestAfter.cost()
                        || (cand.cost() == bestAfter.cost() && cand.unmeldedCount() < bestAfter.unmeldedCount())) {
                    bestAfter = cand;
                }
            }
        }
        if (bestAfter == null) {
            return false;
        }
        int gain = now.cost() - bestAfter.cost();
        int openPts = openCard.getCard().points(cutCard);

        // Before having any pure sequence, only complete 3-card pures or winning shows rather than exposing 2-card draws
        if (!hasPure) {
            return false;
        }

        if (bestAfter.hasPure() && bestAfter.hasTwoSequences()) {
            if (!now.hasTwoSequences() && gain >= OPEN_CARD_SECOND_SEQ_GAIN) {
                return true;
            }
            if (bestAfter.unmeldedCount() <= 2 && gain >= OPEN_CARD_ONE_AWAY_GAIN) {
                return true;
            }
        }
        if (denialCandidate && gain >= 2) {
            return true;
        }
        if (mitigationUrgent && openPts <= 5 && gain >= 5) {
            return true;
        }
        int requiredGain = (botTurnCountInDeal <= 2 && !now.hasTwoSequences() && openPts >= 10)
                ? 10
                : OPEN_CARD_MIN_GAIN;
        return gain >= requiredGain;
    }

    private boolean takingOpenCardPays21(List<CardInstance> handWithOpenCard, Card cutCard) {
        int openIndex = handWithOpenCard.size() - 1;
        TwentyOneCardBotSolver solver21 = new TwentyOneCardBotSolver(handWithOpenCard, cutCard);
        TwentyOneCardBotSolver.Evaluation now = solver21.evaluate(solver21.without(openIndex));
        int bestCost = Integer.MAX_VALUE;
        int bestUnmelded = Integer.MAX_VALUE;
        for (int i = 0; i < handWithOpenCard.size(); i++) {
            if (i == openIndex) continue;
            TwentyOneCardBotSolver.Evaluation cand = solver21.evaluateWithout(i, now);
            if (cand.cost() < bestCost || (cand.cost() == bestCost && cand.unmeldedCount() < bestUnmelded)) {
                bestCost = cand.cost();
                bestUnmelded = cand.unmeldedCount();
            }
        }
        int gain = now.cost() - bestCost;
        return gain >= OPEN_CARD_MIN_GAIN || (bestUnmelded <= 2 && gain >= OPEN_CARD_ONE_AWAY_GAIN);
    }

    private GameCommand decideDiscardOrDeclare(PlayerGameView view, Card cutCard, RummyRules rules, String cmdId, Instant now) {
        List<CardInstance> hand = view.hand();
        String forbiddenCardId = (view.isDrawnFromDiscard() && view.drawnCardInstanceId() != null)
                ? view.drawnCardInstanceId()
                : null;

        // 1. Check if post-draw hand contains a winning declaration
        Optional<HandEvaluator.EvaluationResult> winning = HandEvaluator.findWinningDeclaration(hand, cutCard, rules, forbiddenCardId);
        if (winning.isPresent()) {
            HandEvaluator.EvaluationResult win = winning.get();
            return new DeclareCommand(cmdId, view.gameId(), playerId, win.finishCard().getInstanceId(), win.meldedGroups(), now);
        }

        // 2. Identify the immediate next clockwise active opponent for downstream defense
        String nextPlayerId = findNextActiveOpponentId(view);
        int deckCount = rules != null ? rules.getDeckCount() : 2;

        if (difficulty != BotDifficulty.EASY && HandSolver.fits(hand)) {
            CardInstance best = chooseDiscard(view, cutCard, forbiddenCardId, nextPlayerId, deckCount, rules);
            if (best != null) {
                return new DiscardCommand(cmdId, view.gameId(), playerId, best.getInstanceId(), now);
            }
        } else if (difficulty != BotDifficulty.EASY && rules != null && rules.getRequiredPureSequences() >= 3) {
            CardInstance best21 = chooseDiscard21(view, cutCard, forbiddenCardId, nextPlayerId, deckCount, rules);
            if (best21 != null) {
                return new DiscardCommand(cmdId, view.gameId(), playerId, best21.getInstanceId(), now);
            }
        }

        // 3. Fallback selection for EASY difficulty or edge hand sizes
        HandEvaluator.EvaluationResult eval = getCachedDeadwood(view, cutCard);
        List<CardInstance> deadwood = eval.deadwoodCards();

        CardInstance cardToDiscard;
        List<CardInstance> eligibleDeadwood = deadwood.stream()
                .filter(c -> forbiddenCardId == null || !c.getInstanceId().equals(forbiddenCardId))
                .toList();

        if (!eligibleDeadwood.isEmpty()) {
            List<CardInstance> sortedDeadwood = new ArrayList<>(eligibleDeadwood);
            sortedDeadwood.sort((c1, c2) -> {
                int score1 = calculateDiscardDesirability(c1, view, cutCard, nextPlayerId, deckCount);
                int score2 = calculateDiscardDesirability(c2, view, cutCard, nextPlayerId, deckCount);
                return Integer.compare(score2, score1);
            });

            if (difficulty == BotDifficulty.EASY && sortedDeadwood.size() > 1 && random.nextDouble() < 0.25) {
                cardToDiscard = sortedDeadwood.get(random.nextInt(sortedDeadwood.size()));
            } else {
                cardToDiscard = sortedDeadwood.get(0);
            }
        } else {
            cardToDiscard = hand.stream()
                    .filter(c -> forbiddenCardId == null || !c.getInstanceId().equals(forbiddenCardId))
                    .filter(c -> !c.isPrintedJoker() && !c.getCard().isWildJoker(cutCard))
                    .max(Comparator.comparingInt(c -> calculateDiscardDesirability(c, view, cutCard, nextPlayerId, deckCount)))
                    .orElseGet(() -> hand.stream()
                            .filter(c -> forbiddenCardId == null || !c.getInstanceId().equals(forbiddenCardId))
                            .findFirst()
                            .orElse(hand.get(hand.size() - 1)));
        }

        return new DiscardCommand(cmdId, view.gameId(), playerId, cardToDiscard.getInstanceId(), now);
    }

    /**
     * Picks the discard that leaves the closest declarable 13-card hand ({@link HandSolver.Solution}),
     * measuring connectors strictly against free/unmelded cards, rewarding 1-away waits, shedding high deadwood
     * under late-game / elimination pressure, and avoiding feeding opponents (or preferring passed safe cards).
     */
    private CardInstance chooseDiscard(
            PlayerGameView view,
            Card cutCard,
            String forbiddenCardId,
            String nextPlayerId,
            int deckCount,
            RummyRules rules
    ) {
        List<CardInstance> hand = view.hand();
        HandSolver solver = new HandSolver(hand, cutCard);
        RiskProfile risk = computeRiskProfile(view, rules, cutCard);
        int printedPerDeck = rules != null ? rules.getPrintedJokersPerDeck() : 1;
        BotInference.UnseenDeck unseenDeck = BotInference.UnseenDeck.from(
                hand, view.discardHistory(), cutCard, deckCount, printedPerDeck);

        CardInstance best = null;
        double bestCost = Double.MAX_VALUE;
        for (int i = 0; i < hand.size(); i++) {
            CardInstance c = hand.get(i);
            if (c.getInstanceId().equals(forbiddenCardId) || c.isPrintedJoker() || c.getCard().isWildJoker(cutCard)) {
                continue;
            }
            HandSolver.Solution sol = solver.solve(solver.without(i));
            List<CardInstance> freeOnly = solver.cardsInMask(sol.freeMask());
            List<CardInstance> connectorPool = new ArrayList<>(freeOnly.size() + 1);
            connectorPool.addAll(freeOnly);
            connectorPool.add(c);

            int connScore = HandEvaluator.calculateConnectorScore(
                    c, connectorPool, hand, cutCard, view.discardHistory(), deckCount, false);
            // Before forming a pure sequence, strongly protect consecutive suited run pairs over deadwood points
            if (!sol.hasPure() && connScore >= 10) {
                connScore += 10;
            }
            double rolloutBonus = difficulty == BotDifficulty.HARD
                    ? BotInference.oneDrawExpectationBonus(sol, freeOnly, unseenDeck, cutCard)
                    : 0.0;
            double oneAwayBonus = (sol.hasPure() && sol.hasTwoSequences() && sol.unmeldedCount() <= 2 && rolloutBonus <= 0.0)
                    ? -8.0
                    : 0.0;
            double dangerAdj = dangerAdjustment(c, nextPlayerId, risk.dangerWeight);
            double extraHighCardShed = risk.extraPointsWeight * c.getCard().points(cutCard);

            double totalCost = sol.cost() + connScore + dangerAdj + oneAwayBonus + rolloutBonus - extraHighCardShed;
            if (totalCost < bestCost) {
                bestCost = totalCost;
                best = c;
            }
        }
        return best;
    }

    /**
     * Picks the strongest discard in 21-Card Rummy using {@link TwentyOneCardBotSolver}
     * (prioritizing 3 pure sequences / Tunnelas first and keeping Tunnela pairs).
     */
    private CardInstance chooseDiscard21(
            PlayerGameView view,
            Card cutCard,
            String forbiddenCardId,
            String nextPlayerId,
            int deckCount,
            RummyRules rules
    ) {
        List<CardInstance> hand = view.hand();
        TwentyOneCardBotSolver solver21 = new TwentyOneCardBotSolver(hand, cutCard);
        TwentyOneCardBotSolver.Evaluation baseline = solver21.evaluate(solver21.fullMask());
        RiskProfile risk = computeRiskProfile(view, rules, cutCard);

        CardInstance best = null;
        double bestCost = Double.MAX_VALUE;
        for (int i = 0; i < hand.size(); i++) {
            CardInstance c = hand.get(i);
            if (c.getInstanceId().equals(forbiddenCardId) || c.isPrintedJoker() || c.getCard().isWildJoker(cutCard)) {
                continue;
            }
            TwentyOneCardBotSolver.Evaluation eval = solver21.evaluateWithout(i, baseline);
            List<CardInstance> connectorPool = new ArrayList<>(eval.unmeldedCount() + 1);
            connectorPool.addAll(solver21.cardsInMask(eval.freeMask()));
            connectorPool.add(c);

            int connScore = HandEvaluator.calculateConnectorScore(
                    c, connectorPool, hand, cutCard, view.discardHistory(), deckCount, true);
            double oneAwayBonus = (eval.pureCount() >= 3 && eval.unmeldedCount() <= 2) ? -14.0 : 0.0;
            double dangerAdj = dangerAdjustment(c, nextPlayerId, risk.dangerWeight);
            double extraHighCardShed = risk.extraPointsWeight * c.getCard().points(cutCard);

            double totalCost = eval.cost() + connScore + dangerAdj + oneAwayBonus - extraHighCardShed;
            if (totalCost < bestCost) {
                bestCost = totalCost;
                best = c;
            }
        }
        return best;
    }

    private record RiskProfile(double dangerWeight, double extraPointsWeight) {}

    private RiskProfile computeRiskProfile(PlayerGameView view, RummyRules rules, Card cutCard) {
        double dangerWeight = 0.30;
        double extraPointsWeight = 0.0;

        int limit = view.eliminationThreshold();
        int score = view.viewerCumulativeScore();
        if (difficulty == BotDifficulty.HARD && limit > 0) {
            if (score >= limit * 0.70 || (limit - score) <= 35) {
                dangerWeight = 0.15;
                extraPointsWeight = 0.45;
            } else if (score <= limit * 0.25) {
                dangerWeight = 0.42;
            }
            if (isAnyActiveOpponentInPoolBustZone(view) && (limit - score) >= 40) {
                extraPointsWeight = Math.max(extraPointsWeight, 0.25);
            }
        }

        // Deals Rummy final-round chip-lead pressure awareness
        if (difficulty == BotDifficulty.HARD && rules != null && rules.isDealsGame()
                && view.totalDeals() > 1 && view.dealNumber() >= view.totalDeals()) {
            long lead = dealsChipLead(view);
            if (lead < 0) {
                dangerWeight = Math.min(dangerWeight, 0.18);
                extraPointsWeight = Math.max(extraPointsWeight, 0.25);
            } else if (lead > 20) {
                dangerWeight = Math.max(dangerWeight, 0.50);
            }
        }

        // Show-proximity / late-game / deck-exhaustion urgency
        boolean opponentWarmingUp = opponentPicksByPlayer.values().stream().anyMatch(s -> s.size() >= 2);
        boolean lateLowDiscard = BotInference.hasLateLowDiscardSignal(opponentDiscardsByPlayer, botTurnCountInDeal, cutCard);
        if (botTurnCountInDeal >= 6 || opponentWarmingUp || lateLowDiscard) {
            dangerWeight += 0.14;
            extraPointsWeight = Math.max(extraPointsWeight, lateLowDiscard ? 0.30 : 0.22);
        }
        if (view.closedDeckRemaining() > 0 && view.closedDeckRemaining() <= 8) {
            extraPointsWeight += 0.12;
        }
        return new RiskProfile(dangerWeight, extraPointsWeight);
    }

    private boolean isScoreMitigationUrgent(PlayerGameView view, Card cutCard) {
        boolean heavyOpenPicks = opponentPicksByPlayer.values().stream().anyMatch(s -> s.size() >= 3);
        boolean lateLowDiscard = BotInference.hasLateLowDiscardSignal(opponentDiscardsByPlayer, botTurnCountInDeal, cutCard);
        boolean closeToRecycle = view.closedDeckRemaining() > 0 && view.closedDeckRemaining() <= 8;
        int limit = view.eliminationThreshold();
        boolean tightPoolBuffer = limit > 0 && (limit - view.viewerCumulativeScore()) <= 35;
        return heavyOpenPicks || lateLowDiscard || closeToRecycle || tightPoolBuffer;
    }

    private static long dealsChipLead(PlayerGameView view) {
        long myChips = view.viewerChipBalance();
        if (myChips <= 0 && view.standings() != null) {
            for (PlayerGameView.PlayerStanding st : view.standings()) {
                if (view.viewerPlayerId().equals(st.playerId())) {
                    myChips = st.chipBalance();
                    break;
                }
            }
        }
        if (myChips <= 0) {
            return 0L;
        }
        long maxOppChips = 0L;
        if (view.opponents() != null) {
            for (PlayerGameView.OpponentView opp : view.opponents()) {
                if (opp.status() != PlayerStatus.ELIMINATED) {
                    maxOppChips = Math.max(maxOppChips, opp.chipBalance());
                }
            }
        }
        if (maxOppChips <= 0 && view.standings() != null) {
            for (PlayerGameView.PlayerStanding st : view.standings()) {
                if (!view.viewerPlayerId().equals(st.playerId()) && !st.isEliminated()) {
                    maxOppChips = Math.max(maxOppChips, st.chipBalance());
                }
            }
        }
        return maxOppChips > 0 ? (myChips - maxOppChips) : 0L;
    }

    private static boolean isAnyActiveOpponentInPoolBustZone(PlayerGameView view) {
        int limit = view.eliminationThreshold();
        if (limit <= 0 || view.opponents() == null) {
            return false;
        }
        int bustCutoff = Math.max(1, limit - 25);
        for (PlayerGameView.OpponentView opp : view.opponents()) {
            if (opp.status() == PlayerStatus.ACTIVE && opp.cumulativeScore() >= bustCutoff) {
                return true;
            }
        }
        return false;
    }

    private double dangerAdjustment(CardInstance c, String nextPlayerId, double dangerWeight) {
        int danger = dangerScore(c, nextPlayerId);
        if (danger > 0) {
            return dangerWeight * danger;
        }
        if (nextPlayerId == null) {
            return 0.0;
        }
        boolean passed = nextPlayerPassedCard(c.getCard(), opponentPassedByPlayer.get(nextPlayerId));
        boolean rejected = nextPlayerRejected(c.getCard(), opponentDiscardsByPlayer.get(nextPlayerId));
        // Tiny tiebreaker (-0.25) so same-tier deadwood prefers rejected cards without overruling real point differences
        if (passed) {
            return rejected ? -5.25 : -5.0;
        }
        return rejected ? -0.25 : 0.0;
    }

    private int dangerScore(CardInstance c, String nextPlayerId) {
        int danger = !opponentPicksByPlayer.isEmpty() && nextPlayerId != null
                ? BotInference.heatmapDanger(c, opponentPicksByPlayer, nextPlayerId)
                : HandEvaluator.calculateOpponentDangerScore(c, opponentPicks);
        if (danger > 0 && nextPlayerId != null) {
            if (nextPlayerRejected(c.getCard(), opponentDiscardsByPlayer.get(nextPlayerId))) {
                danger /= 2;
            }
            if (nextPlayerPassedCard(c.getCard(), opponentPassedByPlayer.get(nextPlayerId))) {
                danger /= 2;
            }
        }
        return danger;
    }

    private static boolean nextPlayerPassedCard(Card card, Set<Card> passedCards) {
        if (passedCards == null || passedCards.isEmpty()) {
            return false;
        }
        return passedCards.contains(card);
    }

    private static boolean nextPlayerRejected(Card card, Collection<Card> discards) {
        if (discards == null) {
            return false;
        }
        for (Card d : discards) {
            if (d.rank() == card.rank()) {
                return true;
            }
            if (d.suit() == card.suit()) {
                int gapLow = Math.abs(d.rank().getOrder() - card.rank().getOrder());
                int gapHigh = Math.abs(d.rank().getAceHighOrder() - card.rank().getAceHighOrder());
                if (Math.min(gapLow, gapHigh) <= 1) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean shouldHoldInDeals(PlayerGameView view, RummyRules rules) {
        return rules != null && rules.isDealsGame() && view.totalDeals() > 1 && view.dealNumber() >= view.totalDeals();
    }

    private int calculateDiscardDesirability(CardInstance c, PlayerGameView view, Card cutCard, String nextPlayerId, int deckCount) {
        int rawPts = c.getCard().points(cutCard);
        int connScore = HandEvaluator.calculateConnectorScore(c, view.hand(), cutCard, view.discardHistory(), deckCount);
        int danger = difficulty == BotDifficulty.EASY ? 0 : dangerScore(c, nextPlayerId);

        double pointsWeight = 2.0;
        double dangerWeight = 3.0;

        if (difficulty == BotDifficulty.HARD) {
            int score = view.viewerCumulativeScore();
            int limit = view.eliminationThreshold();
            if (limit > 0) {
                if (score >= limit * 0.75) {
                    pointsWeight = 3.5;
                    dangerWeight = 2.0;
                } else if (score <= limit * 0.25) {
                    pointsWeight = 1.0;
                    dangerWeight = 4.0;
                }
            }
        }

        return (int) (rawPts * pointsWeight) - connScore - (int) (danger * dangerWeight);
    }

    private String findNextActiveOpponentId(PlayerGameView view) {
        int viewerSeat = view.viewerSeatIndex();
        List<PlayerGameView.OpponentView> activeOpponents = view.opponents().stream()
                .filter(o -> o.status() == PlayerStatus.ACTIVE)
                .toList();
        if (activeOpponents.isEmpty()) {
            return null;
        }

        for (int step = 1; step < 6; step++) {
            int targetSeat = (viewerSeat + step) % 6;
            for (PlayerGameView.OpponentView opp : activeOpponents) {
                if (opp.seatIndex() == targetSeat) {
                    return opp.playerId();
                }
            }
        }
        return activeOpponents.get(0).playerId();
    }

    private HandEvaluator.EvaluationResult getCachedDeadwood(PlayerGameView view, Card cutCard) {
        List<String> ids = new ArrayList<>();
        for (CardInstance c : view.hand()) ids.add(c.getInstanceId());
        Collections.sort(ids);
        String currentState = String.join(",", ids);

        if (!currentState.equals(lastHandState) || cachedDeadwood == null) {
            lastHandState = currentState;
            cachedDeadwood = HandEvaluator.evaluateDeadwood(view.hand(), cutCard);
        }
        return cachedDeadwood;
    }

    public long getThinkTimeMillis(PlayerGameView view, RummyRules rules, int totalPlayers) {
        long thinkMillis;
        TurnPhase phase = view.turnPhase();

        if (phase == TurnPhase.AWAITING_DRAW) {
            thinkMillis = ThreadLocalRandom.current().nextLong(1000, 2500);
        } else {
            thinkMillis = ThreadLocalRandom.current().nextLong(1500, 3500);
        }

        if (difficulty == BotDifficulty.HARD) {
            thinkMillis = (long) (thinkMillis * 0.85);
        } else if (difficulty == BotDifficulty.EASY) {
            thinkMillis = (long) (thinkMillis * 1.3);
        }

        if (!view.hasTakenFirstTurn() && phase == TurnPhase.AWAITING_DRAW) {
            int cardsPerPlayer = rules != null ? rules.getCardsPerPlayer() : 13;
            int totalCards = totalPlayers * cardsPerPlayer;
            long dealDurationMs = Math.max(0, totalCards - 1) * 120L + 460L + 280L;
            long initialArrangementTime = ThreadLocalRandom.current().nextLong(3000, 5000);
            thinkMillis += dealDurationMs + initialArrangementTime;
        }

        int score = view.viewerCumulativeScore();
        int limit = view.eliminationThreshold();
        if (limit > 0 && score >= limit * 0.75) {
            thinkMillis += ThreadLocalRandom.current().nextLong(1500, 3000);
        }

        return thinkMillis;
    }
}
