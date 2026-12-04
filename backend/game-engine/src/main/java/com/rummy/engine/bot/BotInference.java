package com.rummy.engine.bot;

import com.rummy.engine.model.Card;
import com.rummy.engine.model.CardInstance;
import com.rummy.engine.model.Rank;
import com.rummy.engine.model.Suit;

import java.util.*;

/**
 * Exact unseen-deck card counting, 1-draw analytical expectation (expectimax over remaining copies),
 * and per-opponent danger/heatmap inference derived strictly from public table events.
 */
final class BotInference {

    private static final int SUIT_COUNT = Suit.values().length;
    private static final int RANK_COUNT = Rank.values().length;

    private BotInference() {}

    /**
     * Exact remaining copy counts of each suit/rank and jokers outside {@code hand} and {@code discardHistory}.
     */
    static final class UnseenDeck {
        private final int[][] copies = new int[SUIT_COUNT][RANK_COUNT];
        private final int remainingPrintedJokers;
        private final int remainingWildJokers;
        private final int totalUnseenCards;
        private final Card cutJoker;

        private UnseenDeck(
                List<CardInstance> hand,
                List<CardInstance> discardHistory,
                Card cutJoker,
                int deckCount,
                int printedJokersPerDeck
        ) {
            this.cutJoker = cutJoker;
            int decks = Math.max(1, deckCount);
            int pjTotal = decks * Math.max(1, printedJokersPerDeck);

            for (int s = 0; s < SUIT_COUNT; s++) {
                Arrays.fill(copies[s], decks);
            }
            int pjSeen = 0;

            pjSeen += markSeen(hand, pjTotal);
            pjSeen += markSeen(discardHistory, pjTotal);

            this.remainingPrintedJokers = Math.max(0, pjTotal - pjSeen);
            int wildRankLeft = 0;
            if (cutJoker != null && !cutJoker.isPrintedJoker()) {
                int wr = cutJoker.rank().ordinal();
                for (int s = 0; s < SUIT_COUNT; s++) {
                    wildRankLeft += copies[s][wr];
                }
            }
            this.remainingWildJokers = this.remainingPrintedJokers + wildRankLeft;

            int sum = this.remainingPrintedJokers;
            for (int s = 0; s < SUIT_COUNT; s++) {
                for (int r = 0; r < RANK_COUNT; r++) {
                    sum += copies[s][r];
                }
            }
            this.totalUnseenCards = Math.max(1, sum);
        }

        private int markSeen(List<CardInstance> list, int pjCap) {
            if (list == null || list.isEmpty()) {
                return 0;
            }
            int pj = 0;
            for (CardInstance ci : list) {
                if (ci == null) continue;
                if (ci.isPrintedJoker()) {
                    if (pj < pjCap) pj++;
                } else {
                    Card c = ci.getCard();
                    int s = c.suit().ordinal();
                    int r = c.rank().ordinal();
                    if (copies[s][r] > 0) {
                        copies[s][r]--;
                    }
                }
            }
            return pj;
        }

        static UnseenDeck from(
                List<CardInstance> hand,
                List<CardInstance> discardHistory,
                Card cutJoker,
                int deckCount,
                int printedJokersPerDeck
        ) {
            return new UnseenDeck(hand, discardHistory, cutJoker, deckCount, printedJokersPerDeck);
        }

        int unseenCopies(Suit suit, Rank rank) {
            if (suit == null || rank == null) return 0;
            return copies[suit.ordinal()][rank.ordinal()];
        }

        double weightedLiveOuts(Suit suit, Rank rank) {
            int count = unseenCopies(suit, rank);
            if (count <= 0) return 0.0;
            if (cutJoker != null && !cutJoker.isPrintedJoker() && rank == cutJoker.rank()) {
                return count * 0.55;
            }
            return count;
        }

        int remainingWildJokers() {
            return remainingWildJokers;
        }

        int totalUnseenCards() {
            return totalUnseenCards;
        }
    }

    /**
     * Computes a negative cost adjustment (bonus) reflecting the exact probability that the very next
     * unseen draw turns unmelded cards in {@code freeCards} into completed melds or a winning hand.
     */
    static double oneDrawExpectationBonus(
            HandSolver.Solution sol,
            List<CardInstance> freeCards,
            UnseenDeck deck,
            Card cutJoker
    ) {
        if (sol == null || freeCards == null || freeCards.size() < 2 || deck == null) {
            return 0.0;
        }

        boolean[][] pureOut = new boolean[SUIT_COUNT][RANK_COUNT];
        boolean[][] meldOut = new boolean[SUIT_COUNT][RANK_COUNT];
        boolean hasConnectablePairForJoker = false;

        int m = freeCards.size();
        for (int i = 0; i < m; i++) {
            CardInstance aInst = freeCards.get(i);
            if (aInst.isPrintedJoker() || aInst.getCard().isWildJoker(cutJoker)) continue;
            Card a = aInst.getCard();

            for (int j = i + 1; j < m; j++) {
                CardInstance bInst = freeCards.get(j);
                if (bInst.isPrintedJoker() || bInst.getCard().isWildJoker(cutJoker)) continue;
                Card b = bInst.getCard();

                if (a.suit() == b.suit()) {
                    int dLow = Math.abs(a.rank().getOrder() - b.rank().getOrder());
                    int dHigh = Math.abs(a.rank().getAceHighOrder() - b.rank().getAceHighOrder());
                    int d = Math.min(dLow, dHigh);

                    if (d == 1) {
                        hasConnectablePairForJoker = true;
                        boolean useAceHigh = dHigh == 1 && dLow > 1;
                        int minOrd = useAceHigh
                                ? Math.min(a.rank().getAceHighOrder(), b.rank().getAceHighOrder())
                                : Math.min(a.rank().getOrder(), b.rank().getOrder());
                        int maxOrd = useAceHigh
                                ? Math.max(a.rank().getAceHighOrder(), b.rank().getAceHighOrder())
                                : Math.max(a.rank().getOrder(), b.rank().getOrder());
                        markPureOut(pureOut, a.suit(), rankForAceOrder(minOrd - 1));
                        markPureOut(pureOut, a.suit(), rankForAceOrder(maxOrd + 1));
                    } else if (d == 2) {
                        hasConnectablePairForJoker = true;
                        Rank gap;
                        if (dHigh == 2 && (a.rank() == Rank.ACE || b.rank() == Rank.ACE)) {
                            gap = Rank.KING;
                        } else {
                            int minOrder = Math.min(a.rank().getOrder(), b.rank().getOrder());
                            gap = (minOrder >= 1 && minOrder <= 11) ? Rank.values()[minOrder] : null;
                        }
                        markPureOut(pureOut, a.suit(), gap);
                    }
                } else if (a.rank() == b.rank()) {
                    hasConnectablePairForJoker = true;
                    for (Suit s : Suit.values()) {
                        if (s != a.suit() && s != b.suit()) {
                            meldOut[s.ordinal()][a.rank().ordinal()] = true;
                        }
                    }
                }
            }
        }

        double pureExpected = 0.0;
        double secondaryExpected = 0.0;
        for (int s = 0; s < SUIT_COUNT; s++) {
            Suit suit = Suit.values()[s];
            for (int r = 0; r < RANK_COUNT; r++) {
                Rank rank = Rank.values()[r];
                if (pureOut[s][r]) {
                    pureExpected += deck.weightedLiveOuts(suit, rank);
                } else if (meldOut[s][r]) {
                    secondaryExpected += deck.weightedLiveOuts(suit, rank);
                }
            }
        }

        double totalOuts = pureExpected + secondaryExpected;
        double jokerOuts = (sol.hasPure() && hasConnectablePairForJoker) ? deck.remainingWildJokers() * 0.75 : 0.0;

        double weightedValue = 0.0;
        double pureWeight = !sol.hasPure() ? 2.4 : (!sol.hasTwoSequences() ? 1.7 : 1.15);
        weightedValue += pureExpected * pureWeight;
        weightedValue += (secondaryExpected + jokerOuts) * (sol.hasPure() ? 0.95 : 0.35);

        // One-away live trap detector: unmelded <= 2 with 0 live outs should lose the fake 1-away illusion
        if (sol.hasPure() && sol.hasTwoSequences() && sol.unmeldedCount() <= 2) {
            double finishOuts = totalOuts + jokerOuts;
            if (finishOuts <= 0.5) {
                return 8.0; // Dead 1-away trap penalty!
            }
            weightedValue += Math.min(10.0, finishOuts * 1.4);
        }

        double expectedProbScale = 35.0 / deck.totalUnseenCards();
        return -Math.min(14.0, weightedValue * expectedProbScale);
    }

    /**
     * Computes opponent-weighted danger including cluster extension signals and global non-next opponent risk.
     */
    static int heatmapDanger(
            CardInstance candidate,
            Map<String, Set<Card>> picksByPlayer,
            String nextPlayerId
    ) {
        if (candidate == null || candidate.isPrintedJoker() || picksByPlayer == null || picksByPlayer.isEmpty()) {
            return 0;
        }
        Card card = candidate.getCard();
        int maxDanger = 0;

        for (Map.Entry<String, Set<Card>> entry : picksByPlayer.entrySet()) {
            String oppId = entry.getKey();
            Set<Card> picks = entry.getValue();
            if (picks == null || picks.isEmpty()) continue;

            boolean isNext = nextPlayerId != null && nextPlayerId.equals(oppId);
            double baseMult = isNext ? 2.5 : 0.85;

            int suitNearCount = 0;
            int localDanger = 0;
            for (Card pick : picks) {
                if (pick == null || pick.isPrintedJoker()) continue;
                if (card.suit() == pick.suit()) {
                    int d = Math.min(
                            Math.abs(card.rank().getOrder() - pick.rank().getOrder()),
                            Math.abs(card.rank().getAceHighOrder() - pick.rank().getAceHighOrder())
                    );
                    if (d == 1) {
                        suitNearCount++;
                        localDanger = Math.max(localDanger, 40);
                    } else if (d == 2) {
                        suitNearCount++;
                        localDanger = Math.max(localDanger, 20);
                    } else if (d == 3) {
                        suitNearCount++;
                    }
                } else if (card.rank() == pick.rank()) {
                    localDanger = Math.max(localDanger, 25);
                }
            }
            // Active sequence cluster in same suit amplifies meld-extension danger
            if (suitNearCount >= 2 && localDanger > 0) {
                localDanger = (int) Math.round(localDanger * 1.2);
            }
            maxDanger = Math.max(maxDanger, (int) Math.round(localDanger * baseMult));
        }
        return maxDanger;
    }

    /**
     * Checks whether any opponent threw a low/medium card (&lt;= 5 pts) on turn 5+, signalling a near-show hand.
     */
    static boolean hasLateLowDiscardSignal(Map<String, List<Card>> discardsByPlayer, int currentTurn, Card cutJoker) {
        if (currentTurn < 5 || discardsByPlayer == null || discardsByPlayer.isEmpty()) {
            return false;
        }
        for (List<Card> list : discardsByPlayer.values()) {
            if (list == null || list.size() < 4) continue;
            for (int i = 3; i < list.size(); i++) {
                Card c = list.get(i);
                if (c != null && !c.isPrintedJoker() && !c.isWildJoker(cutJoker) && c.points(cutJoker) <= 5) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void markPureOut(boolean[][] pureOut, Suit s, Rank r) {
        if (s != null && r != null) {
            pureOut[s.ordinal()][r.ordinal()] = true;
        }
    }

    private static Rank rankForAceOrder(int order) {
        if (order == 14) return Rank.ACE;
        if (order < 1 || order > 13) return null;
        return Rank.values()[order - 1];
    }
}
