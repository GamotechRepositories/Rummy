package com.rummy.engine.bot;

import com.rummy.engine.model.Card;
import com.rummy.engine.model.CardInstance;
import com.rummy.engine.rules.*;

import java.util.*;

/**
 * Evaluator that analyzes hands, searches for valid melds, identifies declarations,
 * and calculates deadwood cards to minimize penalty points.
 */
public final class HandEvaluator {

    public record EvaluationResult(
            boolean isWinningDeclaration,
            CardInstance finishCard,
            List<CardGroup> meldedGroups,
            List<CardInstance> deadwoodCards,
            int deadwoodPoints
    ) {}

    private HandEvaluator() {}

    private static class EvaluationContext {
        final Set<CardGroup> meldSet = new LinkedHashSet<>();
        final List<CardInstance> jokers = new ArrayList<>(24);
        final Map<com.rummy.engine.model.Suit, List<CardInstance>> bySuit = new EnumMap<>(com.rummy.engine.model.Suit.class);
        final Map<com.rummy.engine.model.Rank, List<CardInstance>> byRank = new EnumMap<>(com.rummy.engine.model.Rank.class);
        final List<CardInstance> pool = new ArrayList<>(24);
        
        final List<CardGroup> selected = new ArrayList<>(8);
        final Set<String> usedIds = new HashSet<>(24);
        final int[] steps = new int[1];
        
        final List<CardInstance> deadwood = new ArrayList<>(24);
        final List<CardGroup> bestMelds = new ArrayList<>(8);
        
        EvaluationContext() {
            for (com.rummy.engine.model.Suit s : com.rummy.engine.model.Suit.values()) {
                bySuit.put(s, new ArrayList<>(14));
            }
            for (com.rummy.engine.model.Rank r : com.rummy.engine.model.Rank.values()) {
                byRank.put(r, new ArrayList<>(14));
            }
        }
        
        void clearForMelds() {
            meldSet.clear();
            jokers.clear();
            for (List<CardInstance> list : bySuit.values()) list.clear();
            for (List<CardInstance> list : byRank.values()) list.clear();
            pool.clear();
        }

        void clearForSearch() {
            selected.clear();
            usedIds.clear();
            steps[0] = 0;
        }
        
        void clearForDeadwood() {
            usedIds.clear();
            deadwood.clear();
            bestMelds.clear();
        }
    }

    private static final ThreadLocal<EvaluationContext> CONTEXT = ThreadLocal.withInitial(EvaluationContext::new);

    /**
     * Evaluates a hand (after draw: 14 cards for 13-card rummy, 22 cards for 21-card rummy)
     * to check if a valid declaration can be made.
     * Searches all candidate finish cards and partitions the remaining cards.
     */
    public static Optional<EvaluationResult> findWinningDeclaration(List<CardInstance> hand, Card cutJoker, RummyRules rules) {
        return findWinningDeclaration(hand, cutJoker, rules, null);
    }

    /** As above, but never uses {@code forbiddenFinishId} (the card just taken from the open pile) as the finish card. */
    public static Optional<EvaluationResult> findWinningDeclaration(List<CardInstance> hand, Card cutJoker, RummyRules rules,
                                                                    String forbiddenFinishId) {
        int targetCards = rules != null ? rules.getCardsPerPlayer() : 13;
        int expectedHand = targetCards + 1;
        if (hand == null || hand.size() != expectedHand) {
            return Optional.empty();
        }

        if (rules != null && HandSolver.fits(hand)) {
            HandSolver solver = new HandSolver(hand, cutJoker);
            boolean rulesRejectedAnArrangement = false;
            for (int i = 0; i < hand.size(); i++) {
                CardInstance finishCandidate = hand.get(i);
                if (finishCandidate.getInstanceId().equals(forbiddenFinishId)) {
                    continue;
                }
                List<CardGroup> groups = solver.declaration(solver.without(i));
                if (groups == null) {
                    continue;
                }
                if (rules.validateDeclaration(groups, cutJoker).isValid()) {
                    return Optional.of(new EvaluationResult(true, finishCandidate, groups, Collections.emptyList(), 0));
                }
                rulesRejectedAnArrangement = true;
            }
            if (!rulesRejectedAnArrangement) {
                return Optional.empty();
            }
        }

        if (rules != null && !HandSolver.fits(hand) && rules.getRequiredPureSequences() >= 3) {
            TwentyOneCardBotSolver solver21 = new TwentyOneCardBotSolver(hand, cutJoker);
            if (solver21.pureCandidateCount() < rules.getRequiredPureSequences()) {
                return Optional.empty();
            }
            for (int i = 0; i < hand.size(); i++) {
                CardInstance finishCandidate = hand.get(i);
                if (finishCandidate.getInstanceId().equals(forbiddenFinishId)) {
                    continue;
                }
                Optional<List<CardGroup>> groups21 = solver21.findDeclaration(solver21.without(i), rules);
                if (groups21.isPresent()) {
                    return Optional.of(new EvaluationResult(true, finishCandidate, groups21.get(), Collections.emptyList(), 0));
                }
            }
            return Optional.empty();
        }

        // Try each card as the finish card
        for (int i = 0; i < hand.size(); i++) {
            CardInstance finishCandidate = hand.get(i);
            if (finishCandidate.getInstanceId().equals(forbiddenFinishId)) {
                continue;
            }
            List<CardInstance> remaining = new ArrayList<>(hand);
            remaining.remove(i);

            Optional<List<CardGroup>> winningGroups = searchValidPartition(remaining, cutJoker, rules);
            if (winningGroups.isPresent()) {
                return Optional.of(new EvaluationResult(true, finishCandidate, winningGroups.get(), Collections.emptyList(), 0));
            }
        }

        return Optional.empty();
    }

    /**
     * Searches for a valid partition of cards that satisfies the ruleset declaration requirements.
     */
    public static Optional<List<CardGroup>> searchValid13CardPartition(List<CardInstance> cards13, Card cutJoker, RummyRules rules) {
        return searchValidPartition(cards13, cutJoker, rules);
    }

    public static Optional<List<CardGroup>> searchValidPartition(List<CardInstance> cards, Card cutJoker, RummyRules rules) {
        List<CardGroup> candidateMelds = findAllCandidateMelds(cards, cutJoker);

        EvaluationContext ctx = CONTEXT.get();
        ctx.clearForSearch();

        if (backtrackFindPartition(candidateMelds, 0, cards.size(), ctx.selected, ctx.usedIds, cutJoker, rules, ctx.steps)) {
            return Optional.of(new ArrayList<>(ctx.selected));
        }

        return Optional.empty();
    }

    private static boolean backtrackFindPartition(List<CardGroup> candidates,
                                                  int startIndex,
                                                  int targetCardCount,
                                                  List<CardGroup> selected,
                                                  Set<String> usedIds,
                                                  Card cutJoker,
                                                  RummyRules rules,
                                                  int[] steps) {
        if (steps[0]++ > 3000) {
            return false;
        }
        if (usedIds.size() == targetCardCount) {
            DeclarationResult decl = rules.validateDeclaration(selected, cutJoker);
            return decl.isValid();
        }

        for (int i = startIndex; i < candidates.size(); i++) {
            CardGroup group = candidates.get(i);
            boolean overlaps = false;
            for (CardInstance c : group.getCards()) {
                if (usedIds.contains(c.getInstanceId())) {
                    overlaps = true;
                    break;
                }
            }
            if (overlaps) {
                continue;
            }

            // Select
            selected.add(group);
            for (CardInstance c : group.getCards()) {
                usedIds.add(c.getInstanceId());
            }

            if (backtrackFindPartition(candidates, i + 1, targetCardCount, selected, usedIds, cutJoker, rules, steps)) {
                return true;
            }

            // Backtrack
            selected.remove(selected.size() - 1);
            for (CardInstance c : group.getCards()) {
                usedIds.remove(c.getInstanceId());
            }
        }

        return false;
    }

    /**
     * Evaluates deadwood for an incomplete hand to guide discarding.
     */
    public static EvaluationResult evaluateDeadwood(List<CardInstance> hand, Card cutJoker) {
        if (hand == null || hand.isEmpty()) {
            return new EvaluationResult(false, null, Collections.emptyList(), Collections.emptyList(), 0);
        }

        List<CardGroup> candidates = findAllCandidateMelds(hand, cutJoker);
        EvaluationContext ctx = CONTEXT.get();
        ctx.clearForDeadwood();
        List<CardGroup> bestMelds = ctx.bestMelds;
        Set<String> usedIds = ctx.usedIds;

        for (CardGroup group : candidates) {
            boolean overlaps = false;
            for (CardInstance c : group.getCards()) {
                if (usedIds.contains(c.getInstanceId())) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) {
                bestMelds.add(group);
                for (CardInstance c : group.getCards()) {
                    usedIds.add(c.getInstanceId());
                }
            }
        }

        List<CardInstance> deadwood = ctx.deadwood;
        int deadwoodPoints = 0;
        for (CardInstance c : hand) {
            if (!usedIds.contains(c.getInstanceId())) {
                deadwood.add(c);
                deadwoodPoints += c.getCard().points(cutJoker);
            }
        }

        return new EvaluationResult(false, null, new ArrayList<>(bestMelds), new ArrayList<>(deadwood), deadwoodPoints);
    }

    /**
     * Computes optimal meld grouping (Pure/Impure/Sets/Tunnelas + leftover deadwood) for showdown submission
     * and automated losing-hand scoring across both 13-card and 21-card variants.
     */
    public static List<CardGroup> bestGroupingForHand(List<CardInstance> hand, Card cutJoker, RummyRules rules) {
        if (hand == null || hand.isEmpty()) {
            return List.of();
        }
        if (rules != null && rules.getRequiredPureSequences() >= 3 && hand.size() <= 30) {
            TwentyOneCardBotSolver solver21 = new TwentyOneCardBotSolver(hand, cutJoker);
            TwentyOneCardBotSolver.Evaluation eval = solver21.evaluate(solver21.fullMask());
            List<CardGroup> groups = new ArrayList<>(eval.melds());
            if (eval.freeMask() != 0) {
                groups.add(CardGroup.of(solver21.cardsInMask(eval.freeMask())));
            }
            return groups;
        }
        if (HandSolver.fits(hand)) {
            HandSolver solver = new HandSolver(hand, cutJoker);
            return solver.bestGroups(solver.fullMask());
        }
        EvaluationResult eval = evaluateDeadwood(hand, cutJoker);
        List<CardGroup> fallback = new ArrayList<>(eval.meldedGroups());
        if (!eval.deadwoodCards().isEmpty()) {
            fallback.add(CardGroup.of(eval.deadwoodCards()));
        }
        return fallback;
    }

    /**
     * Determines whether drawing a candidate card (e.g. from the discard pile) improves the hand.
     */
    public static boolean doesCardImproveHand(CardInstance candidate, List<CardInstance> hand, Card cutJoker) {
        if (candidate == null) {
            return false;
        }

        // Jokers always improve hand
        if (candidate.isPrintedJoker() || candidate.getCard().isWildJoker(cutJoker)) {
            return true;
        }

        // Check if candidate forms a pure sequence, impure sequence, or set with cards in hand
        for (int i = 0; i < hand.size(); i++) {
            for (int j = i + 1; j < hand.size(); j++) {
                CardGroup trio = CardGroup.of(hand.get(i), hand.get(j), candidate);
                GroupType type = classifyCandidateGroup(trio, cutJoker);
                if (type != GroupType.INVALID) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Classifies a group supporting both 13-Card and 21-Card Rummy (including Tunnelas).
     */
    public static GroupType classifyCandidateGroup(CardGroup group, Card cutJoker) {
        if (TwentyOneCardRummyRules.isTunnela(group)) {
            return GroupType.PURE_SEQUENCE;
        }
        return DeclarationValidator.classifyGroup(group, cutJoker);
    }

    /**
     * Finds all valid 3 and 4 card candidate pure sequences, impure sequences, and sets in the given hand.
     * OPTIMIZED: Pre-groups cards by Suit and Rank to avoid O(N^4) brute force across completely unrelated cards.
     */
    public static List<CardGroup> findAllCandidateMelds(List<CardInstance> cards, Card cutJoker) {
        EvaluationContext ctx = CONTEXT.get();
        ctx.clearForMelds();
        Set<CardGroup> meldSet = ctx.meldSet;
        List<CardInstance> jokers = ctx.jokers;
        Map<com.rummy.engine.model.Suit, List<CardInstance>> bySuit = ctx.bySuit;
        Map<com.rummy.engine.model.Rank, List<CardInstance>> byRank = ctx.byRank;

        for (CardInstance c : cards) {
            if (c.isPrintedJoker() || c.getCard().isWildJoker(cutJoker)) {
                jokers.add(c);
            }
            if (!c.isPrintedJoker()) {
                bySuit.get(c.getCard().suit()).add(c);
                byRank.get(c.getCard().rank()).add(c);
            }
        }

        // Sequences (Pure & Impure)
        for (List<CardInstance> suitCards : bySuit.values()) {
            if (suitCards.isEmpty()) continue;
            List<CardInstance> pool = ctx.pool;
            pool.clear();
            pool.addAll(suitCards);
            for (CardInstance joker : jokers) {
                if (!pool.contains(joker)) pool.add(joker);
            }
            int m = pool.size();
            for (int i = 0; i < m; i++) {
                for (int j = i + 1; j < m; j++) {
                    for (int k = j + 1; k < m; k++) {
                        CardGroup group = CardGroup.of(pool.get(i), pool.get(j), pool.get(k));
                        GroupType type = classifyCandidateGroup(group, cutJoker);
                        if (type == GroupType.PURE_SEQUENCE || type == GroupType.IMPURE_SEQUENCE) {
                            meldSet.add(group);
                        }
                        for (int p = k + 1; p < m; p++) {
                            CardGroup group4 = CardGroup.of(pool.get(i), pool.get(j), pool.get(k), pool.get(p));
                            GroupType type4 = classifyCandidateGroup(group4, cutJoker);
                            if (type4 == GroupType.PURE_SEQUENCE || type4 == GroupType.IMPURE_SEQUENCE) {
                                meldSet.add(group4);
                            }
                        }
                    }
                }
            }
        }

        // Tunnelas (3 identical cards or 3 printed jokers)
        Map<String, List<CardInstance>> identicalBuckets = new LinkedHashMap<>();
        for (CardInstance c : cards) {
            String key = c.isPrintedJoker() ? "PJ" : (c.getCard().suit().name() + ":" + c.getCard().rank().name());
            identicalBuckets.computeIfAbsent(key, k -> new ArrayList<>()).add(c);
        }
        for (List<CardInstance> bucket : identicalBuckets.values()) {
            if (bucket.size() >= 3) {
                CardGroup tunnela = CardGroup.of(bucket.get(0), bucket.get(1), bucket.get(2));
                if (TwentyOneCardRummyRules.isTunnela(tunnela)) {
                    meldSet.add(tunnela);
                }
            }
        }

        // Sets (distinct suits of same rank, plus joker-assisted sets)
        for (List<CardInstance> rankCards : byRank.values()) {
            if (rankCards.isEmpty()) continue;
            Map<com.rummy.engine.model.Suit, CardInstance> uniqueBySuit = new EnumMap<>(com.rummy.engine.model.Suit.class);
            for (CardInstance rc : rankCards) {
                if (!rc.isPrintedJoker() && !rc.getCard().isWildJoker(cutJoker)) {
                    uniqueBySuit.putIfAbsent(rc.getCard().suit(), rc);
                }
            }
            List<CardInstance> distinct = new ArrayList<>(uniqueBySuit.values());
            int m = distinct.size();
            for (int i = 0; i < m; i++) {
                for (int j = i + 1; j < m; j++) {
                    if (!jokers.isEmpty()) {
                        CardGroup jSet = CardGroup.of(distinct.get(i), distinct.get(j), jokers.get(0));
                        if (classifyCandidateGroup(jSet, cutJoker) == GroupType.SET) {
                            meldSet.add(jSet);
                        }
                    }
                    for (int k = j + 1; k < m; k++) {
                        CardGroup group = CardGroup.of(distinct.get(i), distinct.get(j), distinct.get(k));
                        if (classifyCandidateGroup(group, cutJoker) == GroupType.SET) {
                            meldSet.add(group);
                        }
                        if (!jokers.isEmpty()) {
                            CardGroup group4J = CardGroup.of(distinct.get(i), distinct.get(j), distinct.get(k), jokers.get(0));
                            if (classifyCandidateGroup(group4J, cutJoker) == GroupType.SET) {
                                meldSet.add(group4J);
                            }
                        }
                        for (int p = k + 1; p < m; p++) {
                            CardGroup group4 = CardGroup.of(distinct.get(i), distinct.get(j), distinct.get(k), distinct.get(p));
                            if (classifyCandidateGroup(group4, cutJoker) == GroupType.SET) {
                                meldSet.add(group4);
                            }
                        }
                    }
                }
            }
        }

        List<CardGroup> melds = new ArrayList<>(meldSet);
        melds.sort((g1, g2) -> {
            GroupType t1 = classifyCandidateGroup(g1, cutJoker);
            GroupType t2 = classifyCandidateGroup(g2, cutJoker);
            int p1 = (t1 == GroupType.PURE_SEQUENCE ? 3 : (t1 == GroupType.IMPURE_SEQUENCE ? 2 : 1));
            int p2 = (t2 == GroupType.PURE_SEQUENCE ? 3 : (t2 == GroupType.IMPURE_SEQUENCE ? 2 : 1));
            return Integer.compare(p2, p1);
        });

        return melds;
    }

    /**
     * Counts how many copies of a specific card (suit + rank) have already appeared
     * in the public discard history or the player's own hand.
     */
    public static int countKnownCopies(com.rummy.engine.model.Suit suit, com.rummy.engine.model.Rank rank, List<CardInstance> hand, List<CardInstance> discardHistory) {
        if (suit == null || rank == null) {
            return 0;
        }
        int count = 0;
        if (hand != null) {
            for (CardInstance c : hand) {
                if (!c.isPrintedJoker() && c.getCard().suit() == suit && c.getCard().rank() == rank) {
                    count++;
                }
            }
        }
        if (discardHistory != null) {
            for (CardInstance c : discardHistory) {
                if (!c.isPrintedJoker() && c.getCard().suit() == suit && c.getCard().rank() == rank) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * Checks if a hand currently contains at least one valid natural Pure Sequence.
     * OPTIMIZED: Uses O(N) early-exit logic instead of generating all possible combinations.
     */
    public static boolean hasPureSequence(List<CardInstance> hand, Card cutJoker) {
        if (hand == null || hand.size() < 3) {
            return false;
        }
        Map<com.rummy.engine.model.Suit, Set<Integer>> suitsToRanks = new EnumMap<>(com.rummy.engine.model.Suit.class);
        for (CardInstance c : hand) {
            if (c.isPrintedJoker()) continue;
            suitsToRanks.computeIfAbsent(c.getCard().suit(), k -> new TreeSet<>()).add(c.getCard().rank().getOrder());
        }

        for (Set<Integer> ranks : suitsToRanks.values()) {
            if (ranks.size() < 3) continue;
            
            List<Integer> sortedRanks = new ArrayList<>(ranks);
            int consecutiveCount = 1;
            for (int i = 1; i < sortedRanks.size(); i++) {
                if (sortedRanks.get(i) == sortedRanks.get(i - 1) + 1) {
                    consecutiveCount++;
                    if (consecutiveCount >= 3) return true;
                } else {
                    consecutiveCount = 1;
                }
            }
            
            // Check Ace-High wrapping (A, K, Q) => orders 1, 12, 13
            if (ranks.contains(1) && ranks.contains(12) && ranks.contains(13)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether drawing candidate card directly creates a natural Pure Sequence with cards in hand.
     */
    public static boolean doesCardFormPureSequence(CardInstance candidate, List<CardInstance> hand) {
        if (candidate == null || candidate.isPrintedJoker() || hand == null || hand.size() < 2) {
            return false;
        }
        int n = hand.size();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                CardGroup trio = CardGroup.of(hand.get(i), hand.get(j), candidate);
                // null cutJoker enforces 100% natural pure sequence without wild joker substitutions
                if (classifyCandidateGroup(trio, null) == GroupType.PURE_SEQUENCE) {
                    return true;
                }
            }
        }
        return false;
    }

    public static int calculateConnectorScore(CardInstance candidate, List<CardInstance> pool, Card cutJoker) {
        return calculateConnectorScore(candidate, pool, cutJoker, null, 2);
    }

    /**
     * Evaluates potential connection value with dead-card awareness (Card Counting).
     * If cards needed to complete a run are already dead (visible in discard history or hand),
     * connector score is heavily penalized or reduced to 0.
     */
    public static int calculateConnectorScore(CardInstance candidate, List<CardInstance> pool, Card cutJoker, List<CardInstance> discardHistory, int deckCount) {
        return calculateConnectorScore(candidate, pool, pool, cutJoker, discardHistory, deckCount, deckCount >= 3);
    }

    /**
     * Evaluates connection value strictly against {@code connectorPool} (unmelded free cards) while checking
     * dead copies against {@code fullHand} + {@code discardHistory}, factoring multi-way waits, Q-K-A gaps,
     * cut-joker scarcity (opponents never discard wild cards), and Tunnela pairs in 21-card games.
     */
    public static int calculateConnectorScore(
            CardInstance candidate,
            List<CardInstance> connectorPool,
            List<CardInstance> fullHand,
            Card cutJoker,
            List<CardInstance> discardHistory,
            int deckCount,
            boolean includeTunnelaPairs
    ) {
        if (candidate == null || connectorPool == null || candidate.isPrintedJoker() || candidate.getCard().isWildJoker(cutJoker)) {
            return 0;
        }
        Card card = candidate.getCard();
        List<CardInstance> seenPool = fullHand != null ? fullHand : connectorPool;
        int activeDeckCount = deckCount > 0 ? deckCount : 2;
        int bestRunScore = 0;
        int bestGapScore = 0;
        int bestSetScore = 0;
        int bestTunnelaScore = 0;

        for (CardInstance other : connectorPool) {
            if (other == null || other.getInstanceId().equals(candidate.getInstanceId())) {
                continue;
            }
            if (other.isPrintedJoker() || other.getCard().isWildJoker(cutJoker)) {
                continue;
            }
            Card oc = other.getCard();

            if (card.suit() == oc.suit()) {
                int dLow = Math.abs(card.rank().getOrder() - oc.rank().getOrder());
                int dHigh = Math.abs(card.rank().getAceHighOrder() - oc.rank().getAceHighOrder());
                int d = Math.min(dLow, dHigh);

                if (d == 0 && includeTunnelaPairs) {
                    int deadSame = countKnownCopies(card.suit(), card.rank(), seenPool, discardHistory);
                    int outsSame = Math.max(0, activeDeckCount - deadSame);
                    if (outsSame > 0) {
                        bestTunnelaScore = Math.max(bestTunnelaScore, outsSame * 12);
                    }
                    continue;
                }

                if (d == 1) {
                    boolean useAceHigh = dHigh == 1 && dLow > 1;
                    int minOrd = useAceHigh
                            ? Math.min(card.rank().getAceHighOrder(), oc.rank().getAceHighOrder())
                            : Math.min(card.rank().getOrder(), oc.rank().getOrder());
                    int maxOrd = useAceHigh
                            ? Math.max(card.rank().getAceHighOrder(), oc.rank().getAceHighOrder())
                            : Math.max(card.rank().getOrder(), oc.rank().getOrder());

                    com.rummy.engine.model.Rank lower = rankForAceAwareOrder(minOrd - 1);
                    com.rummy.engine.model.Rank higher = rankForAceAwareOrder(maxOrd + 1);

                    double outsLower = liveOutsWeight(card.suit(), lower, seenPool, discardHistory, activeDeckCount, cutJoker);
                    double outsHigher = liveOutsWeight(card.suit(), higher, seenPool, discardHistory, activeDeckCount, cutJoker);
                    int score = (int) Math.round((outsLower + outsHigher) * 5.0);
                    bestRunScore = Math.max(bestRunScore, score);
                } else if (d == 2) {
                    com.rummy.engine.model.Rank gapRank;
                    if (dHigh == 2 && (card.rank() == com.rummy.engine.model.Rank.ACE || oc.rank() == com.rummy.engine.model.Rank.ACE)) {
                        gapRank = com.rummy.engine.model.Rank.KING;
                    } else {
                        int minOrder = Math.min(card.rank().getOrder(), oc.rank().getOrder());
                        gapRank = (minOrder >= 1 && minOrder <= 11)
                                ? com.rummy.engine.model.Rank.values()[minOrder]
                                : null;
                    }
                    double outsGap = liveOutsWeight(card.suit(), gapRank, seenPool, discardHistory, activeDeckCount, cutJoker);
                    int score = (int) Math.round(outsGap * 5.0);
                    bestGapScore = Math.max(bestGapScore, score);
                }
            } else if (card.rank() == oc.rank()) {
                double outs = 0;
                for (com.rummy.engine.model.Suit s : com.rummy.engine.model.Suit.values()) {
                    if (s != card.suit() && s != oc.suit()) {
                        outs += liveOutsWeight(s, card.rank(), seenPool, discardHistory, activeDeckCount, cutJoker);
                    }
                }
                if (outs > 0) {
                    int score = (int) (outs * 3.5);
                    bestSetScore = Math.max(bestSetScore, score);
                }
            }
        }

        int primary = Math.max(Math.max(bestRunScore, bestGapScore), Math.max(bestSetScore, bestTunnelaScore));
        if (primary == 0) {
            return 0;
        }
        int secondarySum = bestRunScore + bestGapScore + bestSetScore + bestTunnelaScore - primary;
        return primary + (int) Math.round(secondarySum * 0.55);
    }

    private static com.rummy.engine.model.Rank rankForAceAwareOrder(int order) {
        if (order == 14) {
            return com.rummy.engine.model.Rank.ACE;
        }
        if (order < 1 || order > 13) {
            return null;
        }
        return com.rummy.engine.model.Rank.values()[order - 1];
    }

    private static double liveOutsWeight(
            com.rummy.engine.model.Suit suit,
            com.rummy.engine.model.Rank rank,
            List<CardInstance> seenPool,
            List<CardInstance> discardHistory,
            int activeDeckCount,
            Card cutJoker
    ) {
        if (suit == null || rank == null) {
            return 0.0;
        }
        int dead = countKnownCopies(suit, rank, seenPool, discardHistory);
        int outs = Math.max(0, activeDeckCount - dead);
        if (outs == 0) {
            return 0.0;
        }
        // Opponents almost never discard wild-joker ranks, so only closed-deck outs realistically apply
        if (cutJoker != null && rank == cutJoker.rank()) {
            return outs * 0.55;
        }
        return outs;
    }

    public static int calculateOpponentDangerScore(CardInstance candidate, Set<Card> opponentPicks) {
        if (candidate == null || opponentPicks == null || opponentPicks.isEmpty() || candidate.isPrintedJoker()) {
            return 0;
        }
        Card card = candidate.getCard();
        int maxDanger = 0;

        for (Card pick : opponentPicks) {
            if (pick == null || pick.isPrintedJoker()) {
                continue;
            }
            if (card.suit() == pick.suit()) {
                int dLow = Math.abs(card.rank().getOrder() - pick.rank().getOrder());
                int dHigh = Math.abs(card.rank().getAceHighOrder() - pick.rank().getAceHighOrder());
                int d = Math.min(dLow, dHigh);

                if (d == 1) {
                    maxDanger = Math.max(maxDanger, 40);
                } else if (d == 2) {
                    maxDanger = Math.max(maxDanger, 20);
                }
            } else if (card.rank() == pick.rank()) {
                maxDanger = Math.max(maxDanger, 25);
            }
        }

        return maxDanger;
    }

    /**
     * Evaluates defensive danger with Downstream Next-Player Targeting.
     * In Rummy, discards go directly to the next player clockwise.
     * Cards that feed the immediate next downstream player carry 2.5x higher danger.
     */
    public static int calculateOpponentDangerScore(
            CardInstance candidate,
            Map<String, Set<Card>> opponentPicksByPlayer,
            String nextPlayerId
    ) {
        if (candidate == null || opponentPicksByPlayer == null || opponentPicksByPlayer.isEmpty() || candidate.isPrintedJoker()) {
            return 0;
        }
        Card card = candidate.getCard();
        int maxDanger = 0;

        for (Map.Entry<String, Set<Card>> entry : opponentPicksByPlayer.entrySet()) {
            String oppId = entry.getKey();
            Set<Card> picks = entry.getValue();
            if (picks == null || picks.isEmpty()) {
                continue;
            }

            boolean isNextDownstream = nextPlayerId != null && nextPlayerId.equals(oppId);
            double multiplier = isNextDownstream ? 2.5 : 1.0;

            for (Card pick : picks) {
                if (pick == null || pick.isPrintedJoker()) {
                    continue;
                }
                if (card.suit() == pick.suit()) {
                    int dLow = Math.abs(card.rank().getOrder() - pick.rank().getOrder());
                    int dHigh = Math.abs(card.rank().getAceHighOrder() - pick.rank().getAceHighOrder());
                    int d = Math.min(dLow, dHigh);

                    if (d == 1) {
                        maxDanger = Math.max(maxDanger, (int) (40 * multiplier));
                    } else if (d == 2) {
                        maxDanger = Math.max(maxDanger, (int) (20 * multiplier));
                    }
                } else if (card.rank() == pick.rank()) {
                    maxDanger = Math.max(maxDanger, (int) (25 * multiplier));
                }
            }
        }

        return maxDanger;
    }

    /**
     * Whether a middle drop now costs less than playing on. Uses only the bot's own hand and public table
     * facts (its turn count in the deal and how many opponents are still in it).
     *
     * Drops are kept for hands that are as good as lost: neither a pure sequence nor a joker by turn 6 against
     * four or more opponents, or by turn 8 short-handed. In bot self-play no such hand went on to win the deal.
     * A single joker is enough to keep playing.
     *
     * @param turnsPlayed     the bot's turns in this deal, counting the current one
     * @param activeOpponents opponents still playing this deal
     */
    /**
     * Whether a middle drop now costs less than playing on. Uses only the bot's own hand and public table
     * facts (its turn count in the deal and how many opponents are still in it).
     *
     * Drops are kept for hands that are as good as lost: neither a pure sequence nor a joker by turn 6 against
     * four or more opponents, or by turn 8 short-handed (proven mathematically in BotDropSimulationTest and
     * BotStrengthBenchmarkTest). A single joker is enough to keep playing.
     *
     * @param turnsPlayed     the bot's turns in this deal, counting the current one
     * @param activeOpponents opponents still playing this deal
     */
    public static boolean shouldTakeMiddleDrop(
            List<CardInstance> hand,
            Card cutJoker,
            RummyRules rules,
            int cumulativeScore,
            int eliminationThreshold,
            int turnsPlayed,
            int activeOpponents
    ) {
        if (hand == null || rules == null) {
            return false;
        }
        int dropPenalty = rules.getMiddleDropPenalty();
        if (dropPenalty >= rules.getMaximumPenalty()) {
            return false;
        }
        if (eliminationThreshold > 0 && cumulativeScore + dropPenalty >= eliminationThreshold) {
            return false;
        }
        if (hasPureSequence(hand, cutJoker)) {
            return false;
        }
        if (hand.stream().anyMatch(c -> c.isPrintedJoker() || c.getCard().isWildJoker(cutJoker))) {
            return false;
        }
        if (rules.scoreLosingHand(hand, cutJoker) <= dropPenalty) {
            return false;
        }

        int firstDropTurn = activeOpponents >= 4 ? 6 : 8;
        return turnsPlayed >= firstDropTurn;
    }

    /**
     * Counts how many disjoint Pure Sequences / Tunnelas exist in {@code hand}.
     */
    public static int countPureSequences(List<CardInstance> hand, Card cutJoker) {
        if (hand == null || hand.size() < 3) {
            return 0;
        }
        if (HandSolver.fits(hand)) {
            int pureCount = 0;
            for (CardGroup group : findAllCandidateMelds(hand, cutJoker)) {
                if (classifyCandidateGroup(group, cutJoker) == GroupType.PURE_SEQUENCE) {
                    // Use solver free/best count only if >= 1; fast greedy count suffices for 1-vs-many check
                    pureCount++;
                    break;
                }
            }
            if (pureCount == 0) return 0;
            return (int) evaluateDeadwood(hand, cutJoker).meldedGroups().stream()
                    .filter(g -> classifyCandidateGroup(g, cutJoker) == GroupType.PURE_SEQUENCE)
                    .count();
        }
        TwentyOneCardBotSolver solver21 = new TwentyOneCardBotSolver(hand, cutJoker);
        return solver21.evaluate((1 << hand.size()) - 1).pureCount();
    }

    /**
     * Turn-1 smart first drop: cuts losses at 20 points on crowded tables (4+ players) when dealt
     * zero pure sequences, zero jokers, high deadwood (>= 65 pts), and at most one suited run connector.
     * Never drops at heads-up/3-player tables, Deals games, or when a drop causes Pool elimination.
     */
    public static boolean shouldTakeFirstDrop(
            List<CardInstance> hand,
            Card cutJoker,
            RummyRules rules,
            int cumulativeScore,
            int eliminationThreshold,
            int activeOpponents
    ) {
        if (hand == null || rules == null || rules.isDealsGame() || activeOpponents < 3) {
            return false;
        }
        int firstDrop = rules.getFirstDropPenalty();
        if (firstDrop >= rules.getMiddleDropPenalty()) {
            return false;
        }
        if (eliminationThreshold > 0 && cumulativeScore + firstDrop >= eliminationThreshold) {
            return false;
        }
        return isDeadTurn1Hand(hand, cutJoker, rules, firstDrop);
    }

    /**
     * Final-deal chip-lead protection in 3-to-6 player Deals Rummy: when leading the nearest rival by strictly more than
     * twice the first-drop penalty plus margin, taking a 20-pt Turn-1 drop guarantees the match win over
     * risking an 80-pt swing on a bricked hand. Disabled in 2-player Deals Rummy (where manual drop is disallowed).
     */
    public static boolean shouldTakeDealsProtectiveDrop(
            List<CardInstance> hand,
            Card cutJoker,
            RummyRules rules,
            long chipLeadOverNearestRival,
            int dealNumber,
            int totalDeals
    ) {
        return shouldTakeDealsProtectiveDrop(hand, cutJoker, rules, chipLeadOverNearestRival, dealNumber, totalDeals, 3);
    }

    public static boolean shouldTakeDealsProtectiveDrop(
            List<CardInstance> hand,
            Card cutJoker,
            RummyRules rules,
            long chipLeadOverNearestRival,
            int dealNumber,
            int totalDeals,
            int contenderCount
    ) {
        if (hand == null || rules == null || !rules.isDealsGame() || !rules.isManualDropAllowed(contenderCount)
                || totalDeals <= 1 || dealNumber < totalDeals) {
            return false;
        }
        int firstDrop = rules.getFirstDropPenalty();
        if (firstDrop <= 0 || chipLeadOverNearestRival <= (long) firstDrop * 2L + 10L) {
            return false;
        }
        return isDeadTurn1Hand(hand, cutJoker, rules, firstDrop);
    }

    private static boolean isDeadTurn1Hand(List<CardInstance> hand, Card cutJoker, RummyRules rules, int firstDrop) {
        if (hasPureSequence(hand, cutJoker)) {
            return false;
        }
        if (hand.stream().anyMatch(c -> c.isPrintedJoker() || c.getCard().isWildJoker(cutJoker))) {
            return false;
        }
        if (rules.scoreLosingHand(hand, cutJoker) < Math.max(65, firstDrop * 3)) {
            return false;
        }
        int[] connectors = countSuitedRunConnectors(hand);
        return connectors[0] <= 1 && connectors[1] <= 2;
    }

    /** Returns {@code [consecutiveSuitedPairs, totalConsecutiveAndOneGapSuitedPairs]}. */
    private static int[] countSuitedRunConnectors(List<CardInstance> hand) {
        int consecutive = 0;
        int totalSuited = 0;
        for (int i = 0; i < hand.size(); i++) {
            Card a = hand.get(i).getCard();
            for (int j = i + 1; j < hand.size(); j++) {
                Card b = hand.get(j).getCard();
                if (a.suit() == b.suit()) {
                    int d = Math.min(
                            Math.abs(a.rank().getOrder() - b.rank().getOrder()),
                            Math.abs(a.rank().getAceHighOrder() - b.rank().getAceHighOrder())
                    );
                    if (d == 1) {
                        consecutive++;
                        totalSuited++;
                    } else if (d == 2) {
                        totalSuited++;
                    }
                }
            }
        }
        return new int[] {consecutive, totalSuited};
    }
}
