package com.rummy.engine.bot;

import com.rummy.engine.model.Card;
import com.rummy.engine.model.CardInstance;
import com.rummy.engine.model.Rank;
import com.rummy.engine.model.Suit;
import com.rummy.engine.rules.CardGroup;
import com.rummy.engine.rules.GroupType;
import com.rummy.engine.rules.RummyRules;
import com.rummy.engine.rules.TwentyOneCardRummyRules;

import java.util.*;

/**
 * Dedicated bitmask branch-and-bound solver for 21-Card Indian Rummy (up to 31 cards, 3 decks).
 * Prioritizes reaching the required 3 Pure Sequences / Tunnelas first, then minimizes deadwood
 * using {@link TwentyOneCardRummyRules} scoring (where non-pure melds only exempt points once
 * 3 pure sequences are present).
 */
final class TwentyOneCardBotSolver {

    private static final int MISSING_PURE_WEIGHT = 35;
    private static final int MAX_PURE_DFS_NODES = 260;
    private static final int MAX_OTHER_DFS_NODES = 180;

    record Evaluation(
            int cost,
            int freeMask,
            int unmeldedCount,
            int pureCount,
            int usedMask,
            List<CardGroup> melds
    ) {}

    private record MeldCandidate(
            int mask,
            GroupType type,
            int cardCount,
            int totalPoints,
            CardGroup group
    ) {}

    private final List<CardInstance> cards;
    private final Card cutJoker;
    private final int fullMask;
    private final int[] cardPoints;
    private final List<MeldCandidate> pureCandidates;
    private final List<MeldCandidate> secondaryCandidates;

    TwentyOneCardBotSolver(List<CardInstance> hand, Card cutJoker) {
        this.cards = List.copyOf(hand);
        if (cards.size() > 30) {
            throw new IllegalArgumentException("TwentyOneCardBotSolver supports at most 30 cards");
        }
        this.cutJoker = cutJoker;
        int n = cards.size();
        this.fullMask = (1 << n) - 1;
        this.cardPoints = new int[n];
        for (int i = 0; i < n; i++) {
            cardPoints[i] = cards.get(i).getCard().points(cutJoker);
        }

        List<MeldCandidate> pure = new ArrayList<>();
        List<MeldCandidate> secondary = new ArrayList<>();
        buildCandidates(pure, secondary);
        this.pureCandidates = pure;
        this.secondaryCandidates = secondary;
    }

    int fullMask() {
        return fullMask;
    }

    int without(int index) {
        return fullMask & ~(1 << index);
    }

    int pureCandidateCount() {
        return pureCandidates.size();
    }

    /**
     * Evaluates {@code without(index)} reusing {@code baseline} in O(1) whenever card {@code index}
     * is already unmelded in {@code baseline}, falling back to re-search only for melded cards.
     */
    Evaluation evaluateWithout(int index, Evaluation baseline) {
        int bit = 1 << index;
        if ((baseline.usedMask() & bit) == 0) {
            int nextFree = baseline.freeMask() & ~bit;
            return new Evaluation(
                    Math.max(0, baseline.cost() - cardPoints[index]),
                    nextFree,
                    Integer.bitCount(nextFree),
                    baseline.pureCount(),
                    baseline.usedMask(),
                    baseline.melds()
            );
        }
        return evaluate(without(index));
    }

    List<CardInstance> cardsInMask(int subMask) {
        List<CardInstance> out = new ArrayList<>(Integer.bitCount(subMask));
        for (int m = subMask; m != 0; m &= m - 1) {
            out.add(cards.get(Integer.numberOfTrailingZeros(m)));
        }
        return out;
    }

    Evaluation evaluate(int subMask) {
        // 1. Collect applicable pure candidates inside subMask
        List<MeldCandidate> purePool = new ArrayList<>();
        for (MeldCandidate cand : pureCandidates) {
            if ((cand.mask() & ~subMask) == 0) {
                purePool.add(cand);
            }
        }

        // 2. Find top pure-sequence / tunnela bases maximizing min(3, pureCount) then points saved
        List<int[]> topBases = new ArrayList<>();
        findBestPureBases(purePool, topBases);
        if (topBases.isEmpty()) {
            topBases.add(new int[] {0, 0}); // mask, pureCount
        }

        // 3. Collect applicable secondary (impure / set) candidates inside subMask
        List<MeldCandidate> secPool = new ArrayList<>();
        for (MeldCandidate cand : secondaryCandidates) {
            if ((cand.mask() & ~subMask) == 0) {
                secPool.add(cand);
            }
        }

        int bestCost = Integer.MAX_VALUE;
        int bestUsedMask = 0;
        int bestPureCount = 0;
        List<MeldCandidate> bestMelds = List.of();

        for (int[] base : topBases) {
            int pureUsedMask = base[0];
            int pureCount = base[1];
            int remainingMask = subMask & ~pureUsedMask;

            BestSecondary sec = findBestSecondary(secPool, remainingMask);
            int totalUsedMask = pureUsedMask | sec.usedMask;
            int freeMask = subMask & ~totalUsedMask;
            int freeCount = Integer.bitCount(freeMask);

            int nonPureMeldedNaturalPts = sec.naturalPoints;
            int unmeldedPts = sumMaskPoints(freeMask);

            // Mirror TwentyOneCardRummyRules scoring: until 3 pure sequences exist, sets/impures still count as risk
            int losingPenaltyEstimate = pureCount >= 3
                    ? unmeldedPts
                    : unmeldedPts + (int) Math.round(nonPureMeldedNaturalPts * 0.65);

            int pureGapPenalty = Math.max(0, 3 - pureCount) * MISSING_PURE_WEIGHT;
            int effectiveCost = pureGapPenalty + losingPenaltyEstimate;

            if (effectiveCost < bestCost
                    || (effectiveCost == bestCost && freeCount < Integer.bitCount(subMask & ~bestUsedMask))) {
                bestCost = effectiveCost;
                bestUsedMask = totalUsedMask;
                bestPureCount = pureCount;
                bestMelds = combineMelds(purePool, pureUsedMask, sec.picked);
            }
        }

        int freeMask = subMask & ~bestUsedMask;
        List<CardGroup> groups = new ArrayList<>(bestMelds.size());
        for (MeldCandidate m : bestMelds) {
            groups.add(m.group());
        }
        return new Evaluation(bestCost, freeMask, Integer.bitCount(freeMask), bestPureCount, bestUsedMask, groups);
    }

    Optional<List<CardGroup>> findDeclaration(int subMask, RummyRules rules) {
        List<MeldCandidate> all = new ArrayList<>(pureCandidates.size() + secondaryCandidates.size());
        int pureAvailable = 0;
        for (MeldCandidate c : pureCandidates) {
            if ((c.mask() & ~subMask) == 0) {
                all.add(c);
                pureAvailable++;
            }
        }
        if (pureAvailable < 3) {
            return Optional.empty();
        }
        for (MeldCandidate c : secondaryCandidates) {
            if ((c.mask() & ~subMask) == 0) {
                all.add(c);
            }
        }

        int n = cards.size();
        @SuppressWarnings("unchecked")
        List<MeldCandidate>[] coveringBit = new List[n];
        for (int i = 0; i < n; i++) {
            coveringBit[i] = new ArrayList<>();
        }
        for (MeldCandidate c : all) {
            for (int m = c.mask(); m != 0; m &= m - 1) {
                coveringBit[Integer.numberOfTrailingZeros(m)].add(c);
            }
        }

        List<MeldCandidate> chosen = new ArrayList<>();
        int[] steps = new int[1];
        if (searchExactCover(coveringBit, subMask, 0, chosen, rules, steps)) {
            List<CardGroup> groups = new ArrayList<>(chosen.size());
            for (MeldCandidate m : chosen) {
                groups.add(m.group());
            }
            return Optional.of(groups);
        }
        return Optional.empty();
    }

    private boolean searchExactCover(
            List<MeldCandidate>[] coveringBit,
            int remainingMask,
            int pureCount,
            List<MeldCandidate> chosen,
            RummyRules rules,
            int[] steps
    ) {
        if (steps[0]++ > 3500) {
            return false;
        }
        if (remainingMask == 0) {
            if (pureCount < 3) {
                return false;
            }
            List<CardGroup> groups = new ArrayList<>(chosen.size());
            for (MeldCandidate m : chosen) {
                groups.add(m.group());
            }
            return rules.validateDeclaration(groups, cutJoker).isValid();
        }
        // Each remaining card needs >= 3 cards total, and we still need (3 - pureCount) pure melds
        int neededPure = Math.max(0, 3 - pureCount);
        if (Integer.bitCount(remainingMask) < neededPure * 3) {
            return false;
        }

        int low = Integer.numberOfTrailingZeros(remainingMask);
        for (MeldCandidate cand : coveringBit[low]) {
            if ((cand.mask() & remainingMask) != cand.mask()) {
                continue;
            }
            chosen.add(cand);
            if (searchExactCover(
                    coveringBit,
                    remainingMask ^ cand.mask(),
                    pureCount + (cand.type() == GroupType.PURE_SEQUENCE ? 1 : 0),
                    chosen,
                    rules,
                    steps
            )) {
                return true;
            }
            chosen.remove(chosen.size() - 1);
        }
        return false;
    }

    private void findBestPureBases(List<MeldCandidate> purePool, List<int[]> outTopBases) {
        if (purePool.isEmpty()) {
            return;
        }
        int[] bestScore = new int[] {-1};
        int[] bestMask = new int[] {0};
        int[] bestPure = new int[] {0};
        int[] secondMask = new int[] {0};
        int[] secondPure = new int[] {0};
        int[] nodes = new int[] {0};

        dfsPure(purePool, 0, 0, 0, 0, nodes, bestScore, bestMask, bestPure, secondMask, secondPure);
        if (bestMask[0] != 0) {
            outTopBases.add(new int[] {bestMask[0], bestPure[0]});
        }
        if (secondMask[0] != 0 && secondMask[0] != bestMask[0]) {
            outTopBases.add(new int[] {secondMask[0], secondPure[0]});
        }
    }

    private void dfsPure(
            List<MeldCandidate> purePool,
            int idx,
            int usedMask,
            int pureCount,
            int savedPts,
            int[] nodes,
            int[] bestScore,
            int[] bestMask,
            int[] bestPure,
            int[] secondMask,
            int[] secondPure
    ) {
        if (nodes[0]++ > MAX_PURE_DFS_NODES) {
            return;
        }
        int score = Math.min(3, pureCount) * 1000 + Math.min(5, pureCount) * 50 + savedPts;
        if (score > bestScore[0]) {
            secondMask[0] = bestMask[0];
            secondPure[0] = bestPure[0];
            bestScore[0] = score;
            bestMask[0] = usedMask;
            bestPure[0] = pureCount;
        } else if (usedMask != bestMask[0] && secondMask[0] == 0 && pureCount >= Math.max(1, bestPure[0] - 1)) {
            secondMask[0] = usedMask;
            secondPure[0] = pureCount;
        }

        for (int i = idx; i < purePool.size(); i++) {
            MeldCandidate cand = purePool.get(i);
            if ((usedMask & cand.mask()) != 0) continue;
            dfsPure(
                    purePool,
                    i + 1,
                    usedMask | cand.mask(),
                    pureCount + 1,
                    savedPts + cand.totalPoints(),
                    nodes,
                    bestScore,
                    bestMask,
                    bestPure,
                    secondMask,
                    secondPure
            );
        }
    }

    private record BestSecondary(int usedMask, int naturalPoints, List<MeldCandidate> picked) {}

    private BestSecondary findBestSecondary(List<MeldCandidate> secPool, int remainingMask) {
        if (secPool.isEmpty() || remainingMask == 0) {
            return new BestSecondary(0, 0, List.of());
        }
        List<MeldCandidate> filtered = new ArrayList<>();
        for (MeldCandidate c : secPool) {
            if ((c.mask() & ~remainingMask) == 0) {
                filtered.add(c);
            }
        }
        if (filtered.isEmpty()) {
            return new BestSecondary(0, 0, List.of());
        }

        int[] bestScore = new int[] {0};
        int[] bestUsed = new int[] {0};
        int[] bestPts = new int[] {0};
        List<MeldCandidate> bestPicked = new ArrayList<>();
        List<MeldCandidate> current = new ArrayList<>();
        int[] nodes = new int[] {0};

        dfsSecondary(filtered, 0, 0, 0, 0, current, nodes, bestScore, bestUsed, bestPts, bestPicked);
        return new BestSecondary(bestUsed[0], bestPts[0], bestPicked);
    }

    private void dfsSecondary(
            List<MeldCandidate> pool,
            int idx,
            int usedMask,
            int ptsSaved,
            int cardsUsed,
            List<MeldCandidate> current,
            int[] nodes,
            int[] bestScore,
            int[] bestUsed,
            int[] bestPts,
            List<MeldCandidate> bestPicked
    ) {
        if (nodes[0]++ > MAX_OTHER_DFS_NODES) {
            return;
        }
        int score = ptsSaved * 4 + cardsUsed * 3;
        if (score > bestScore[0]) {
            bestScore[0] = score;
            bestUsed[0] = usedMask;
            bestPts[0] = ptsSaved;
            bestPicked.clear();
            bestPicked.addAll(current);
        }
        for (int i = idx; i < pool.size(); i++) {
            MeldCandidate cand = pool.get(i);
            if ((usedMask & cand.mask()) != 0) continue;
            current.add(cand);
            dfsSecondary(
                    pool,
                    i + 1,
                    usedMask | cand.mask(),
                    ptsSaved + cand.totalPoints(),
                    cardsUsed + cand.cardCount(),
                    current,
                    nodes,
                    bestScore,
                    bestUsed,
                    bestPts,
                    bestPicked
            );
            current.remove(current.size() - 1);
        }
    }

    private List<MeldCandidate> combineMelds(List<MeldCandidate> purePool, int pureUsedMask, List<MeldCandidate> sec) {
        List<MeldCandidate> result = new ArrayList<>();
        int covered = 0;
        for (MeldCandidate p : purePool) {
            if ((p.mask() & pureUsedMask) == p.mask() && (covered & p.mask()) == 0) {
                result.add(p);
                covered |= p.mask();
                if (covered == pureUsedMask) break;
            }
        }
        result.addAll(sec);
        return result;
    }

    private int sumMaskPoints(int mask) {
        int pts = 0;
        for (int m = mask; m != 0; m &= m - 1) {
            pts += cardPoints[Integer.numberOfTrailingZeros(m)];
        }
        return pts;
    }

    private void buildCandidates(List<MeldCandidate> pureOut, List<MeldCandidate> secondaryOut) {
        Set<Integer> seenMasks = new HashSet<>();
        List<Integer> jokerIndices = new ArrayList<>();
        int n = cards.size();
        for (int i = 0; i < n; i++) {
            CardInstance c = cards.get(i);
            if (c.isPrintedJoker() || c.getCard().isWildJoker(cutJoker)) {
                jokerIndices.add(i);
            }
        }

        // 1. Tunnelas (3 identical suited cards or 3 printed jokers)
        Map<String, List<Integer>> identicalBuckets = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            CardInstance c = cards.get(i);
            String key = c.isPrintedJoker() ? "PJ" : (c.getCard().suit().name() + ":" + c.getCard().rank().name());
            identicalBuckets.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
        }
        for (List<Integer> list : identicalBuckets.values()) {
            if (list.size() >= 3) {
                int mask = (1 << list.get(0)) | (1 << list.get(1)) | (1 << list.get(2));
                tryAddCandidate(mask, seenMasks, pureOut, secondaryOut);
            }
        }

        // 2. Pure sequences & Impure sequences per suit
        for (Suit suit : Suit.values()) {
            Map<Integer, List<Integer>> byOrder = new HashMap<>();
            List<Integer> naturalEntries = new ArrayList<>();

            for (int i = 0; i < n; i++) {
                CardInstance c = cards.get(i);
                if (c.isPrintedJoker() || c.getCard().suit() != suit) continue;
                int lowOrder = c.getCard().rank().getOrder();
                int highOrder = c.getCard().rank().getAceHighOrder();
                byOrder.computeIfAbsent(lowOrder, k -> new ArrayList<>()).add(i);
                if (highOrder != lowOrder) {
                    byOrder.computeIfAbsent(highOrder, k -> new ArrayList<>()).add(i);
                }
                if (!c.getCard().isWildJoker(cutJoker)) {
                    naturalEntries.add(i);
                }
            }

            // Pure runs len 3..5
            for (int start = 1; start <= 12; start++) {
                for (int len = 3; len <= 5 && start + len - 1 <= 14; len++) {
                    List<List<Integer>> buckets = new ArrayList<>(len);
                    boolean valid = true;
                    for (int r = start; r < start + len; r++) {
                        List<Integer> b = byOrder.get(r);
                        if (b == null || b.isEmpty()) {
                            valid = false;
                            break;
                        }
                        buckets.add(b);
                    }
                    if (valid) {
                        addRunCombos(buckets, 0, 0, seenMasks, pureOut, secondaryOut);
                    }
                }
            }

            // Impure runs with 1..2 jokers
            if (!jokerIndices.isEmpty()) {
                for (int a = 0; a < naturalEntries.size(); a++) {
                    int ia = naturalEntries.get(a);
                    int ordA = cards.get(ia).getCard().rank().getOrder();
                    for (int b = a + 1; b < naturalEntries.size(); b++) {
                        int ib = naturalEntries.get(b);
                        int ordB = cards.get(ib).getCard().rank().getOrder();
                        int minOrd = Math.min(ordA, ordB);
                        int maxOrd = Math.max(ordA, ordB);
                        int spanLow = maxOrd - minOrd + 1;
                        int highA = cards.get(ia).getCard().rank().getAceHighOrder();
                        int highB = cards.get(ib).getCard().rank().getAceHighOrder();
                        int spanHigh = Math.abs(highA - highB) + 1;
                        int span = Math.min(spanLow, spanHigh);
                        if (span < 2 || span > 5) continue;
                        int needJokers = Math.max(1, span - 2);
                        if (needJokers <= jokerIndices.size() && needJokers <= 2) {
                            int mask = (1 << ia) | (1 << ib);
                            for (int j = 0; j < needJokers; j++) {
                                mask |= (1 << jokerIndices.get(j));
                            }
                            tryAddCandidate(mask, seenMasks, pureOut, secondaryOut);
                        }
                    }
                }
                if (jokerIndices.size() >= 2) {
                    int jMask = (1 << jokerIndices.get(0)) | (1 << jokerIndices.get(1));
                    for (int ia : naturalEntries) {
                        tryAddCandidate((1 << ia) | jMask, seenMasks, pureOut, secondaryOut);
                    }
                }
            }
        }
        if (jokerIndices.size() >= 3) {
            tryAddCandidate((1 << jokerIndices.get(0)) | (1 << jokerIndices.get(1)) | (1 << jokerIndices.get(2)),
                    seenMasks, pureOut, secondaryOut);
        }

        // 3. Sets (distinct suits of same rank + 0..2 jokers)
        Map<Rank, Map<Suit, Integer>> byRankSuit = new EnumMap<>(Rank.class);
        for (int i = 0; i < n; i++) {
            CardInstance c = cards.get(i);
            if (c.isPrintedJoker() || c.getCard().isWildJoker(cutJoker)) continue;
            byRankSuit.computeIfAbsent(c.getCard().rank(), k -> new EnumMap<>(Suit.class))
                    .putIfAbsent(c.getCard().suit(), i);
        }
        for (Map<Suit, Integer> suitMap : byRankSuit.values()) {
            List<Integer> suitIdx = new ArrayList<>(suitMap.values());
            int m = suitIdx.size();
            if (m >= 4) {
                int mask4 = (1 << suitIdx.get(0)) | (1 << suitIdx.get(1)) | (1 << suitIdx.get(2)) | (1 << suitIdx.get(3));
                tryAddCandidate(mask4, seenMasks, pureOut, secondaryOut);
            }
            if (m >= 3) {
                for (int a = 0; a < m; a++) {
                    for (int b = a + 1; b < m; b++) {
                        for (int c = b + 1; c < m; c++) {
                            int mask3 = (1 << suitIdx.get(a)) | (1 << suitIdx.get(b)) | (1 << suitIdx.get(c));
                            tryAddCandidate(mask3, seenMasks, pureOut, secondaryOut);
                        }
                    }
                }
            }
            if (m >= 2 && !jokerIndices.isEmpty()) {
                for (int a = 0; a < m; a++) {
                    for (int b = a + 1; b < m; b++) {
                        int mask = (1 << suitIdx.get(a)) | (1 << suitIdx.get(b)) | (1 << jokerIndices.get(0));
                        tryAddCandidate(mask, seenMasks, pureOut, secondaryOut);
                    }
                }
            }
        }

        Comparator<MeldCandidate> order = Comparator
                .comparingInt(MeldCandidate::totalPoints).reversed()
                .thenComparingInt(MeldCandidate::cardCount).reversed();
        pureOut.sort(order);
        secondaryOut.sort(order);
    }

    private void addRunCombos(
            List<List<Integer>> buckets,
            int pos,
            int mask,
            Set<Integer> seenMasks,
            List<MeldCandidate> pureOut,
            List<MeldCandidate> secondaryOut
    ) {
        if (pos == buckets.size()) {
            tryAddCandidate(mask, seenMasks, pureOut, secondaryOut);
            return;
        }
        List<Integer> opts = buckets.get(pos);
        int limit = Math.min(opts.size(), 2);
        for (int i = 0; i < limit; i++) {
            int idx = opts.get(i);
            if ((mask & (1 << idx)) == 0) {
                addRunCombos(buckets, pos + 1, mask | (1 << idx), seenMasks, pureOut, secondaryOut);
            }
        }
    }

    private void tryAddCandidate(
            int mask,
            Set<Integer> seenMasks,
            List<MeldCandidate> pureOut,
            List<MeldCandidate> secondaryOut
    ) {
        if (!seenMasks.add(mask)) {
            return;
        }
        List<CardInstance> members = cardsInMask(mask);
        CardGroup group = CardGroup.of(members);
        GroupType type = TwentyOneCardRummyRules.classifyGroup(group, cutJoker);
        if (type == GroupType.INVALID) {
            return;
        }
        int pts = sumMaskPoints(mask);
        MeldCandidate cand = new MeldCandidate(mask, type, members.size(), pts, group);
        if (type == GroupType.PURE_SEQUENCE) {
            pureOut.add(cand);
        } else {
            secondaryOut.add(cand);
        }
    }
}
