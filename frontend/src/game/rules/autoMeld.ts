import type { CardInstance, GroupValidationType, VisualCardGroup } from '../types/game';
import {
  calculateHandPenalty,
  evaluateCardGroup,
  getCardScore,
  isJoker,
  isTunnela,
} from './clientValidator';

export const CARD_SUIT_ORDER: Record<string, number> = {
  SPADES: 0,
  HEARTS: 1,
  CLUBS: 2,
  DIAMONDS: 3,
  NONE: 4,
};

export const CARD_RANK_ORDER: Record<string, number> = {
  ACE: 1,
  TWO: 2,
  THREE: 3,
  FOUR: 4,
  FIVE: 5,
  SIX: 6,
  SEVEN: 7,
  EIGHT: 8,
  NINE: 9,
  TEN: 10,
  JACK: 11,
  QUEEN: 12,
  KING: 13,
  JOKER: 14,
};

const MELD_RANK_HIGH: Record<string, number> = {
  TWO: 2,
  THREE: 3,
  FOUR: 4,
  FIVE: 5,
  SIX: 6,
  SEVEN: 7,
  EIGHT: 8,
  NINE: 9,
  TEN: 10,
  JACK: 11,
  QUEEN: 12,
  KING: 13,
  ACE: 14,
  JOKER: 0,
};

const GROUP_PRIORITY: Record<GroupValidationType, number> = {
  PURE_SEQUENCE: 3,
  IMPURE_SEQUENCE: 2,
  SET: 1,
  INVALID: 0,
};

export type HandScoreTuple = [number, number, number, number, number];

export function getRulesetScoreParams(rulesetId?: string): {
  minPure: number;
  minTotalSeq: number;
  maxPenalty: number;
} {
  const isRummy21 = Boolean(rulesetId?.includes('21') || rulesetId === 'RUMMY_21');
  return {
    minPure: isRummy21 ? 3 : 1,
    minTotalSeq: isRummy21 ? 3 : 2,
    maxPenalty: isRummy21 ? 120 : 80,
  };
}

/** Lexicographically compares two minimization score tuples (returns true if candidate < baseline). */
export function isBetterHandScore(
  candidate: readonly number[],
  baseline: readonly number[] | null,
): boolean {
  if (!baseline) return true;
  const len = Math.min(candidate.length, baseline.length);
  for (let i = 0; i < len; i++) {
    if (candidate[i] !== baseline[i]) {
      return candidate[i] < baseline[i];
    }
  }
  return false;
}

/**
 * Evaluates a VisualCardGroup[] partition using the same priority order as findOptimalMelds:
 * rulePenalty -> missingPure -> missingTotalSeq -> raw unmelded points -> unmelded card count.
 */
export function scoreHandGroups(
  groups: VisualCardGroup[],
  wildJoker: CardInstance | null,
  rulesetId?: string,
): HandScoreTuple {
  const { minPure, minTotalSeq, maxPenalty } = getRulesetScoreParams(rulesetId);
  let pureCount = 0;
  let seqCount = 0;
  let unmeldedPoints = 0;
  let unmeldedCount = 0;

  for (const g of groups) {
    if (g.groupType === 'PURE_SEQUENCE') {
      pureCount++;
      seqCount++;
    } else if (g.groupType === 'IMPURE_SEQUENCE') {
      seqCount++;
    } else if (g.groupType === 'INVALID') {
      unmeldedCount += g.cards.length;
      for (const c of g.cards) {
        unmeldedPoints += getCardScore(c, wildJoker);
      }
    }
  }

  const rulePenalty = calculateHandPenalty(groups, wildJoker, maxPenalty, rulesetId);
  return [
    rulePenalty,
    Math.max(0, minPure - pureCount),
    Math.max(0, minTotalSeq - seqCount),
    unmeldedPoints,
    unmeldedCount,
  ];
}

const STANDARD_SUITS = ['SPADES', 'HEARTS', 'CLUBS', 'DIAMONDS'] as const;

export function compareCardsBySuitAndRank(a: CardInstance, b: CardInstance): number {
  const sa = a.printedJoker ? 99 : (CARD_SUIT_ORDER[a.suit] ?? 98);
  const sb = b.printedJoker ? 99 : (CARD_SUIT_ORDER[b.suit] ?? 98);
  if (sa !== sb) return sa - sb;
  const ra = CARD_RANK_ORDER[a.rank] ?? 99;
  const rb = CARD_RANK_ORDER[b.rank] ?? 99;
  if (ra !== rb) return ra - rb;
  return a.instanceId.localeCompare(b.instanceId);
}

function getSequenceNaturalOrder(
  naturals: CardInstance[],
): { ordered: CardInstance[]; values: number[] } {
  const highSorted = [...naturals].sort(
    (a, b) => (MELD_RANK_HIGH[a.rank] ?? 99) - (MELD_RANK_HIGH[b.rank] ?? 99),
  );
  const hasAce = naturals.some((c) => c.rank === 'ACE');
  if (!hasAce || naturals.length <= 1) {
    return {
      ordered: highSorted,
      values: highSorted.map((c) => MELD_RANK_HIGH[c.rank] ?? 99),
    };
  }

  const highVals = highSorted.map((c) => MELD_RANK_HIGH[c.rank] ?? 99);
  const highSpan = highVals[highVals.length - 1] - highVals[0];

  const lowSorted = [...naturals].sort(
    (a, b) => (CARD_RANK_ORDER[a.rank] ?? 99) - (CARD_RANK_ORDER[b.rank] ?? 99),
  );
  const lowVals = lowSorted.map((c) => CARD_RANK_ORDER[c.rank] ?? 99);
  const lowSpan = lowVals[lowVals.length - 1] - lowVals[0];

  if (lowSpan < highSpan) {
    return { ordered: lowSorted, values: lowVals };
  }
  return { ordered: highSorted, values: highVals };
}

/** Sorts cards cleanly for display inside a Pure Sequence, Impure Sequence, Set, or Invalid group. */
export function sortMeldCards(
  cards: CardInstance[],
  groupType: GroupValidationType,
  wildJoker: CardInstance | null,
): CardInstance[] {
  if (cards.length <= 1) return [...cards];

  if (groupType === 'PURE_SEQUENCE') {
    if (isTunnela(cards)) {
      return [...cards].sort((a, b) => a.instanceId.localeCompare(b.instanceId));
    }
    return getSequenceNaturalOrder(cards).ordered;
  }

  if (groupType === 'IMPURE_SEQUENCE') {
    const naturals = cards.filter((c) => !isJoker(c, wildJoker));
    const jokers = cards.filter((c) => isJoker(c, wildJoker));
    if (naturals.length === 0) return [...cards];

    const { ordered, values } = getSequenceNaturalOrder(naturals);
    const result: CardInstance[] = [];
    let jIdx = 0;

    for (let i = 0; i < ordered.length; i++) {
      result.push(ordered[i]);
      if (i < ordered.length - 1) {
        const gaps = values[i + 1] - values[i] - 1;
        for (let g = 0; g < gaps && jIdx < jokers.length; g++) {
          result.push(jokers[jIdx++]);
        }
      }
    }

    let tailRank = values[values.length - 1];
    while (jIdx < jokers.length && tailRank < 14) {
      result.push(jokers[jIdx++]);
      tailRank++;
    }
    while (jIdx < jokers.length) {
      result.unshift(jokers[jIdx++]);
    }
    return result;
  }

  if (groupType === 'SET') {
    const naturals = cards
      .filter((c) => !isJoker(c, wildJoker))
      .sort(compareCardsBySuitAndRank);
    const jokers = cards
      .filter((c) => isJoker(c, wildJoker))
      .sort(compareCardsBySuitAndRank);
    return [...naturals, ...jokers];
  }

  return [...cards].sort(compareCardsBySuitAndRank);
}

interface CandidateMeld {
  naturalMask: number;
  naturalIndices: number[];
  jokerSlots: number;
  type: GroupValidationType;
  savingsScore: number;
}

function countBits(mask: number): number {
  let m = mask;
  let count = 0;
  while (m > 0) {
    m &= m - 1;
    count++;
  }
  return count;
}

function collectRankCombos(
  buckets: number[][],
  pos: number,
  current: number[],
  out: number[][],
): void {
  if (out.length >= 6) return;
  if (pos === buckets.length) {
    out.push([...current]);
    return;
  }
  const limit = Math.min(buckets[pos].length, 2);
  for (let i = 0; i < limit; i++) {
    current.push(buckets[pos][i]);
    collectRankCombos(buckets, pos + 1, current, out);
    current.pop();
  }
}

function buildGroupFromCards(
  id: string,
  cards: CardInstance[],
  wildJoker: CardInstance | null,
  forcedType?: GroupValidationType,
  rulesetId?: string,
): VisualCardGroup {
  const groupType = forcedType ?? evaluateCardGroup(cards, wildJoker, rulesetId);
  const ordered = sortMeldCards(cards, groupType, wildJoker);
  return {
    id,
    cards: ordered,
    groupType,
    deadwoodPoints: ordered.reduce((acc, c) => acc + getCardScore(c, wildJoker), 0),
  };
}

function generateCandidateMelds(
  cards: CardInstance[],
  wildJoker: CardInstance | null,
  jokerMask: number,
  totalJokers: number,
  rulesetId?: string,
): CandidateMeld[] {
  const candidates: CandidateMeld[] = [];
  const seenKeys = new Set<string>();

  const tryAdd = (
    naturalIndices: number[],
    jokerSlots: number,
    expectedType: GroupValidationType,
  ) => {
    let naturalMask = 0;
    for (const idx of naturalIndices) {
      const bit = 1 << idx;
      if ((naturalMask & bit) !== 0) return;
      naturalMask |= bit;
    }
    const key = `${expectedType}:${naturalMask}:${jokerSlots}`;
    if (seenKeys.has(key)) return;

    const previewCards = naturalIndices.map((idx) => cards[idx]);
    // Verify with exact validator (using dummy joker objects matching jokerSlots only for structure check)
    if (jokerSlots > 0) {
      let availableDummy = 0;
      for (let i = 0; i < cards.length && availableDummy < jokerSlots; i++) {
        if ((jokerMask & (1 << i)) !== 0 && (naturalMask & (1 << i)) === 0) {
          previewCards.push(cards[i]);
          availableDummy++;
        }
      }
      if (availableDummy < jokerSlots) return;
    }

    const actualType = evaluateCardGroup(previewCards, wildJoker, rulesetId);
    if (actualType !== expectedType) return;

    seenKeys.add(key);
    const savingsScore = naturalIndices.reduce(
      (sum, idx) => sum + getCardScore(cards[idx], wildJoker),
      0,
    );
    candidates.push({
      naturalMask,
      naturalIndices,
      jokerSlots,
      type: actualType,
      savingsScore,
    });
  };

  // 1. Tunnelas (only in 21-Card Rummy or when ruleset is unspecified)
  if (!rulesetId || rulesetId.includes('21') || rulesetId === 'RUMMY_21') {
    const identBuckets = new Map<string, number[]>();
    cards.forEach((c, idx) => {
      const k = c.printedJoker || c.rank === 'JOKER' ? 'PJ' : `${c.suit}:${c.rank}`;
      const list = identBuckets.get(k);
      if (list) list.push(idx);
      else identBuckets.set(k, [idx]);
    });
    for (const list of identBuckets.values()) {
      if (list.length >= 3) {
        tryAdd([list[0], list[1], list[2]], 0, 'PURE_SEQUENCE');
      }
    }
  }

  // 2. Pure sequences (all cards of same suit, none is printed joker)
  for (const suit of STANDARD_SUITS) {
    const byRank = new Map<number, number[]>();
    cards.forEach((c, idx) => {
      if (c.printedJoker || c.rank === 'JOKER' || c.suit !== suit) return;
      const hi = MELD_RANK_HIGH[c.rank] ?? 0;
      if (hi > 0) {
        const l = byRank.get(hi);
        if (l) l.push(idx);
        else byRank.set(hi, [idx]);
      }
      if (c.rank === 'ACE') {
        const lLow = byRank.get(1);
        if (lLow) lLow.push(idx);
        else byRank.set(1, [idx]);
      }
    });

    for (let start = 1; start <= 12; start++) {
      for (let len = 3; len <= 5; len++) {
        if (start + len - 1 > 14) break;
        const buckets: number[][] = [];
        let valid = true;
        for (let r = start; r < start + len; r++) {
          const b = byRank.get(r);
          if (!b || b.length === 0) {
            valid = false;
            break;
          }
          buckets.push(b);
        }
        if (!valid) continue;
        const combos: number[][] = [];
        collectRankCombos(buckets, 0, [], combos);
        for (const combo of combos) {
          tryAdd(combo, 0, 'PURE_SEQUENCE');
        }
      }
    }
  }

  // 3. Impure sequences & Sets using wild/printed jokers
  if (totalJokers > 0) {
    for (const suit of STANDARD_SUITS) {
      const entries: { val: number; idx: number }[] = [];
      cards.forEach((c, idx) => {
        if ((jokerMask & (1 << idx)) !== 0 || c.suit !== suit) return;
        const hi = MELD_RANK_HIGH[c.rank] ?? 0;
        if (hi > 0) entries.push({ val: hi, idx });
        if (c.rank === 'ACE') entries.push({ val: 1, idx });
      });

      // Deduplicate by (val, idx) cleanly and keep at most 1 per (val) or 2 for flexibility
      entries.sort((a, b) => a.val - b.val || a.idx - b.idx);

      // 2-natural + 1..2 jokers
      for (let i = 0; i < entries.length; i++) {
        for (let j = i + 1; j < entries.length; j++) {
          const span = entries[j].val - entries[i].val + 1;
          if (span < 2 || span > 5) continue;
          const jokersNeeded = Math.max(1, span - 2);
          if (jokersNeeded <= totalJokers && 2 + jokersNeeded <= 5) {
            tryAdd([entries[i].idx, entries[j].idx], jokersNeeded, 'IMPURE_SEQUENCE');
          }
        }
      }

      // 3-natural + 1..2 jokers
      for (let i = 0; i < entries.length; i++) {
        for (let j = i + 1; j < entries.length; j++) {
          if (entries[j].val === entries[i].val) continue;
          if (entries[j].val - entries[i].val + 1 > 5) break;
          for (let k = j + 1; k < entries.length; k++) {
            if (entries[k].val === entries[j].val) continue;
            const span = entries[k].val - entries[i].val + 1;
            if (span > 5) break;
            const jokersNeeded = Math.max(1, span - 3);
            if (jokersNeeded <= totalJokers && 3 + jokersNeeded <= 5) {
              tryAdd(
                [entries[i].idx, entries[j].idx, entries[k].idx],
                jokersNeeded,
                'IMPURE_SEQUENCE',
              );
            }
          }
        }
      }
    }

    // 1-natural + 2 jokers fallback impure sequence (for high deadwood savings)
    if (totalJokers >= 2) {
      cards.forEach((_, idx) => {
        if ((jokerMask & (1 << idx)) === 0) {
          tryAdd([idx], 2, 'IMPURE_SEQUENCE');
        }
      });
    }

    if (totalJokers >= 3) {
      tryAdd([], 3, 'IMPURE_SEQUENCE');
    }
  }

  // 4. Sets (same rank, distinct suits, 0 or 1+ jokers)
  const byNaturalRank = new Map<string, Map<string, number[]>>();
  cards.forEach((c, idx) => {
    if ((jokerMask & (1 << idx)) !== 0 || c.suit === 'NONE') return;
    let suitMap = byNaturalRank.get(c.rank);
    if (!suitMap) {
      suitMap = new Map();
      byNaturalRank.set(c.rank, suitMap);
    }
    const sList = suitMap.get(c.suit);
    if (sList) sList.push(idx);
    else suitMap.set(c.suit, [idx]);
  });

  for (const suitMap of byNaturalRank.values()) {
    const suitLists = [...suitMap.values()];
    const numSuits = suitLists.length;
    if (numSuits >= 4) {
      const combos4: number[][] = [];
      collectRankCombos(suitLists.slice(0, 4), 0, [], combos4);
      for (const combo of combos4) tryAdd(combo, 0, 'SET');
      for (let skip = 0; skip < 4; skip++) {
        const sub = suitLists.slice(0, 4).filter((_, idx) => idx !== skip);
        const combos3: number[][] = [];
        collectRankCombos(sub, 0, [], combos3);
        for (const combo of combos3) {
          tryAdd(combo, 0, 'SET');
          if (totalJokers >= 1) tryAdd(combo, 1, 'SET');
        }
      }
    } else if (numSuits === 3) {
      const combos3: number[][] = [];
      collectRankCombos(suitLists, 0, [], combos3);
      for (const combo of combos3) {
        tryAdd(combo, 0, 'SET');
        if (totalJokers >= 1) tryAdd(combo, 1, 'SET');
      }
    }
    if (numSuits >= 2 && totalJokers >= 1) {
      for (let a = 0; a < numSuits; a++) {
        for (let b = a + 1; b < numSuits; b++) {
          const combos2: number[][] = [];
          collectRankCombos([suitLists[a], suitLists[b]], 0, [], combos2);
          for (const combo of combos2) tryAdd(combo, 1, 'SET');
        }
      }
    }
  }

  candidates.sort((a, b) => {
    const pDiff = GROUP_PRIORITY[b.type] - GROUP_PRIORITY[a.type];
    if (pDiff !== 0) return pDiff;
    const multiA = a.naturalIndices.length >= 2 ? 0 : 1;
    const multiB = b.naturalIndices.length >= 2 ? 0 : 1;
    if (multiA !== multiB) return multiA - multiB;
    if (b.savingsScore !== a.savingsScore) return b.savingsScore - a.savingsScore;
    if (a.jokerSlots !== b.jokerSlots) return a.jokerSlots - b.jokerSlots;
    return b.naturalIndices.length - a.naturalIndices.length;
  });

  return candidates;
}

interface SolverOutcome {
  melds: CardInstance[][];
  meldTypes: GroupValidationType[];
  leftovers: CardInstance[];
  penalty: number;
}

/**
 * Finds an optimal disjoint partition of valid Pure Sequences, Impure Sequences, and Sets
 * preserving every input card exactly once.
 */
export function findOptimalMelds(
  cards: CardInstance[],
  wildJoker: CardInstance | null,
  rulesetId?: string,
): SolverOutcome {
  if (cards.length === 0) {
    return { melds: [], meldTypes: [], leftovers: [], penalty: 0 };
  }
  if (cards.length > 30) {
    const leftovers = [...cards].sort(compareCardsBySuitAndRank);
    return {
      melds: [],
      meldTypes: [],
      leftovers,
      penalty: calculateHandPenalty(
        [{ cards: leftovers, groupType: 'INVALID' }],
        wildJoker,
        80,
        rulesetId,
      ),
    };
  }

  let jokerMask = 0;
  const jokerIndices: number[] = [];
  cards.forEach((c, idx) => {
    if (isJoker(c, wildJoker)) {
      jokerMask |= 1 << idx;
      jokerIndices.push(idx);
    }
  });
  const totalJokers = jokerIndices.length;

  const candidates = generateCandidateMelds(cards, wildJoker, jokerMask, totalJokers, rulesetId);
  const { minPure, minTotalSeq, maxPenalty } = getRulesetScoreParams(rulesetId);

  let bestPicked: CandidateMeld[] = [];
  let bestScoreTuple: [number, number, number, number, number, number] | null = null;
  const current: CandidateMeld[] = [];
  let searchNodes = 0;
  const MAX_SEARCH_NODES = 15000;

  const scoreSelection = (
    picked: CandidateMeld[],
    usedMask: number,
    jokersUsed: number,
  ): [number, number, number, number, number, number] => {
    let pureCount = 0;
    let seqCount = 0;
    let unmeldedPoints = 0;
    let naturalPureUsed = 0;

    for (const m of picked) {
      if (m.type === 'PURE_SEQUENCE') {
        pureCount++;
        seqCount++;
        naturalPureUsed += m.naturalIndices.length;
      } else if (m.type === 'IMPURE_SEQUENCE') {
        seqCount++;
      }
    }

    // Reserve `jokersUsed` unused joker cards when counting remaining unmelded cards
    let skippedJokers = 0;
    const leftoverForEval: CardInstance[] = [];
    for (let i = 0; i < cards.length; i++) {
      if ((usedMask & (1 << i)) !== 0) continue;
      if ((jokerMask & (1 << i)) !== 0 && skippedJokers < jokersUsed) {
        skippedJokers++;
        continue;
      }
      const c = cards[i];
      leftoverForEval.push(c);
      unmeldedPoints += getCardScore(c, wildJoker);
    }

    const groupsForPenalty: { cards: CardInstance[]; groupType: GroupValidationType }[] = picked.map((m) => ({
      cards: m.naturalIndices.map((idx) => cards[idx]),
      groupType: m.type,
    }));
    // Append matching dummy jokers to each picked group only for rule penalty check if needed:
    if (jokersUsed > 0) {
      let jCursor = 0;
      const freeJokerCards = cards.filter((_, i) => (jokerMask & (1 << i)) !== 0 && (usedMask & (1 << i)) === 0);
      picked.forEach((m, idx) => {
        for (let k = 0; k < m.jokerSlots && jCursor < freeJokerCards.length; k++) {
          groupsForPenalty[idx].cards.push(freeJokerCards[jCursor++]);
        }
      });
    }
    if (leftoverForEval.length > 0) {
      groupsForPenalty.push({ cards: leftoverForEval, groupType: 'INVALID' });
    }

    const rulePenalty = calculateHandPenalty(groupsForPenalty, wildJoker, maxPenalty, rulesetId);
    const missingPure = Math.max(0, minPure - pureCount);
    const missingSeq = Math.max(0, minTotalSeq - seqCount);

    // Lexicographical minimization tuple:
    // 1. Official rule penalty (caps & exemptions)
    // 2. Missing required Pure Sequences
    // 3. Missing required Total Sequences
    // 4. Raw points sitting outside melds
    // 5. Leftover ungrouped count (prefers absorbing 0-pt spare jokers into Sets/Impure runs to enable Declare)
    // 6. Fewer joker slots spent (and prefer pure naturals on ties)
    return [
      rulePenalty,
      missingPure,
      missingSeq,
      unmeldedPoints,
      leftoverForEval.length,
      jokersUsed * 10 - naturalPureUsed,
    ];
  };

  const evaluateCurrent = (usedMask: number, jokersUsed: number) => {
    const score = scoreSelection(current, usedMask, jokersUsed);
    if (isBetterHandScore(score, bestScoreTuple)) {
      bestScoreTuple = score;
      bestPicked = [...current];
    }
  };

  const dfs = (startIdx: number, usedMask: number, jokersUsed: number) => {
    if (++searchNodes > MAX_SEARCH_NODES) return;
    evaluateCurrent(usedMask, jokersUsed);
    if (
      bestScoreTuple &&
      bestScoreTuple[0] === 0 &&
      bestScoreTuple[3] === 0 &&
      bestScoreTuple[4] === 0 &&
      bestScoreTuple[5] <= 0
    ) {
      return;
    }

    for (let i = startIdx; i < candidates.length; i++) {
      if (searchNodes > MAX_SEARCH_NODES) return;
      const cand = candidates[i];
      if ((usedMask & cand.naturalMask) !== 0) continue;

      const nextMask = usedMask | cand.naturalMask;
      const nextJokersUsed = jokersUsed + cand.jokerSlots;
      if (nextJokersUsed > 0) {
        const freeJokers = countBits(jokerMask & ~nextMask);
        if (nextJokersUsed > freeJokers) continue;
      }

      current.push(cand);
      dfs(i + 1, nextMask, nextJokersUsed);
      current.pop();
    }
  };

  dfs(0, 0, 0);

  // Reconstruct concrete disjoint CardInstance[] arrays conserving 100% of cards
  let usedFinalMask = 0;
  for (const m of bestPicked) {
    usedFinalMask |= m.naturalMask;
  }

  const remainingJokerIndices = jokerIndices.filter((jIdx) => (usedFinalMask & (1 << jIdx)) === 0);
  let jCursor = 0;
  const melds: CardInstance[][] = [];
  const meldTypes: GroupValidationType[] = [];

  for (const m of bestPicked) {
    const groupCards = m.naturalIndices.map((idx) => cards[idx]);
    for (let s = 0; s < m.jokerSlots && jCursor < remainingJokerIndices.length; s++) {
      const jIdx = remainingJokerIndices[jCursor++];
      usedFinalMask |= 1 << jIdx;
      groupCards.push(cards[jIdx]);
    }
    const sortedCards = sortMeldCards(groupCards, m.type, wildJoker);
    melds.push(sortedCards);
    meldTypes.push(m.type);
  }

  let leftovers = cards
    .filter((_, idx) => (usedFinalMask & (1 << idx)) === 0)
    .sort(compareCardsBySuitAndRank);

  // If spare jokers remain unmelded while existing valid Sets/Impure Sequences have room, absorb them cleanly
  if (leftovers.length > 0 && leftovers.every((c) => isJoker(c, wildJoker)) && melds.length > 0) {
    const remaining: CardInstance[] = [];
    for (const spare of leftovers) {
      let absorbed = false;
      for (let i = 0; i < melds.length; i++) {
        if (meldTypes[i] === 'PURE_SEQUENCE') continue;
        const candidate = [...melds[i], spare];
        const nextType = evaluateCardGroup(candidate, wildJoker, rulesetId);
        if (nextType === meldTypes[i]) {
          melds[i] = sortMeldCards(candidate, nextType, wildJoker);
          absorbed = true;
          break;
        }
      }
      if (!absorbed) remaining.push(spare);
    }
    leftovers = remaining;
  }

  return {
    melds,
    meldTypes,
    leftovers,
    penalty: bestScoreTuple ? bestScoreTuple[0] : maxPenalty,
  };
}

/**
 * Rebuilds the entire hand into optimal Pure Sequences, Impure Sequences, Sets, and cleanly sorted deadwood.
 */
export function buildSmartSortedGroups(
  hand: CardInstance[],
  wildJoker: CardInstance | null,
  rulesetId?: string,
): VisualCardGroup[] {
  if (!hand || hand.length === 0) return [];

  const { melds, meldTypes, leftovers } = findOptimalMelds(hand, wildJoker, rulesetId);
  const result: VisualCardGroup[] = [];
  const stamp = Date.now().toString(36);

  melds.forEach((cards, i) => {
    result.push(buildGroupFromCards(`grp_meld_${stamp}_${i}`, cards, wildJoker, meldTypes[i], rulesetId));
  });

  if (leftovers.length > 0) {
    if (melds.length === 0 || leftovers.length >= 6) {
      // Split leftover deadwood into Suit buckets so unsorted cards are quick to scan
      const buckets = new Map<string, CardInstance[]>();
      for (const c of leftovers) {
        const key = isJoker(c, wildJoker) ? 'JOKER' : c.suit;
        const arr = buckets.get(key);
        if (arr) arr.push(c);
        else buckets.set(key, [c]);
      }
      for (const [key, bCards] of buckets.entries()) {
        result.push(buildGroupFromCards(`grp_sort_${key}_${stamp}`, bCards, wildJoker, undefined, rulesetId));
      }
    } else {
      // Keep remaining spare jokers ahead of deadwood so newly drawn cards accumulate on the far right
      const spareJokers = leftovers.filter((c) => isJoker(c, wildJoker));
      const deadwoodNaturals = leftovers.filter((c) => !isJoker(c, wildJoker));
      if (spareJokers.length > 0) {
        result.push(buildGroupFromCards(`grp_jokers_${stamp}`, spareJokers, wildJoker, undefined, rulesetId));
      }
      if (deadwoodNaturals.length > 0) {
        result.push(buildGroupFromCards(`grp_deadwood_${stamp}`, deadwoodNaturals, wildJoker, undefined, rulesetId));
      }
    }
  }

  return orderGroupsValidLeft(result);
}

/** Keeps formed melds (Pure Sequence -> Impure Sequence -> Set) on the left and INVALID groups on the right. */
export function orderGroupsValidLeft(groups: VisualCardGroup[]): VisualCardGroup[] {
  if (groups.length <= 1) return groups;
  return [...groups].sort(
    (a, b) => (GROUP_PRIORITY[b.groupType] ?? 0) - (GROUP_PRIORITY[a.groupType] ?? 0),
  );
}

/**
 * Orders formed melds on the left and upgrades to a full optimal rearrangement whenever
 * `findOptimalMelds` achieves a strictly better score (lower rule penalty, missing pure/total
 * sequences, raw deadwood points, or unmelded card count), preserving manual groupings on ties.
 */
export function preferOptimalGrouping(
  groups: VisualCardGroup[],
  wildJoker: CardInstance | null,
  rulesetId?: string,
): VisualCardGroup[] {
  const ordered = orderGroupsValidLeft(groups);
  const allCards = ordered.flatMap((g) => g.cards);
  if (allCards.length < 3) {
    return ordered;
  }

  const currentScore = scoreHandGroups(ordered, wildJoker, rulesetId);
  const globalGroups = buildSmartSortedGroups(allCards, wildJoker, rulesetId);
  const globalScore = scoreHandGroups(globalGroups, wildJoker, rulesetId);
  return isBetterHandScore(globalScore, currentScore) ? globalGroups : ordered;
}

/**
 * Safely auto-integrates newly drawn unassigned cards into existing incomplete groups or loose cards
 * when they form a valid sequence/set (or extend an existing valid group without downgrading it).
 */
export function autoMergeDrawnCards(
  existingGroups: VisualCardGroup[],
  unassigned: CardInstance[],
  wildJoker: CardInstance | null,
  rulesetId?: string,
): VisualCardGroup[] {
  const working = existingGroups.map((g) => ({
    ...g,
    cards: [...g.cards],
  }));

  for (const drawn of unassigned) {
    let handled = false;

    // 1. Best upgrade among existing INVALID groups (where adding `drawn` turns the whole group VALID)
    let bestUpgradeIdx = -1;
    let bestUpgradePriority = 0;
    let bestUpgradeType: GroupValidationType = 'INVALID';
    for (let i = 0; i < working.length; i++) {
      const g = working[i];
      if (g.groupType !== 'INVALID' || g.cards.length >= 6) continue;
      const nextCards = [...g.cards, drawn];
      const nextType = evaluateCardGroup(nextCards, wildJoker, rulesetId);
      const prio = GROUP_PRIORITY[nextType];
      if (prio > bestUpgradePriority) {
        bestUpgradePriority = prio;
        bestUpgradeIdx = i;
        bestUpgradeType = nextType;
      }
    }

    // 2. Check if loose cards from INVALID groups + `drawn` can extract a brand new valid meld
    const invalidCards: CardInstance[] = [];
    for (const g of working) {
      if (g.groupType === 'INVALID') {
        for (const c of g.cards) {
          invalidCards.push(c);
        }
      }
    }

    let extractedMeld: { cards: CardInstance[]; type: GroupValidationType } | null = null;
    if (invalidCards.length >= 2) {
      const poolOutcome = findOptimalMelds([...invalidCards, drawn], wildJoker, rulesetId);
      for (let mIdx = 0; mIdx < poolOutcome.melds.length; mIdx++) {
        const meldCards = poolOutcome.melds[mIdx];
        if (!meldCards.some((c) => c.instanceId === drawn.instanceId)) continue;
        const mType = poolOutcome.meldTypes[mIdx];
        const mPrio = GROUP_PRIORITY[mType];
        if (!extractedMeld || mPrio > GROUP_PRIORITY[extractedMeld.type]) {
          extractedMeld = { cards: meldCards, type: mType };
        }
      }
    }

    const extractPriority = extractedMeld ? GROUP_PRIORITY[extractedMeld.type] : 0;

    if (bestUpgradeIdx !== -1 && bestUpgradePriority >= extractPriority) {
      const target = working[bestUpgradeIdx];
      working[bestUpgradeIdx] = buildGroupFromCards(
        target.id,
        [...target.cards, drawn],
        wildJoker,
        bestUpgradeType,
        rulesetId,
      );
      handled = true;
    } else if (extractedMeld) {
      const consumedIds = new Set(extractedMeld.cards.map((c) => c.instanceId));
      // Remove only consumed cards from whichever INVALID groups held them
      for (let i = working.length - 1; i >= 0; i--) {
        if (working[i].groupType !== 'INVALID') continue;
        const kept = working[i].cards.filter((c) => !consumedIds.has(c.instanceId));
        if (kept.length === 0) {
          working.splice(i, 1);
        } else if (kept.length !== working[i].cards.length) {
          working[i] = buildGroupFromCards(working[i].id, kept, wildJoker, undefined, rulesetId);
        }
      }
      working.push(
        buildGroupFromCards(
          `grp_auto_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 5)}`,
          extractedMeld.cards,
          wildJoker,
          extractedMeld.type,
          rulesetId,
        ),
      );
      handled = true;
    }

    // 3. Otherwise, cleanly upgrade or extend an existing valid group (preferring IMPURE -> PURE upgrades & highest priority)
    if (!handled) {
      let bestExtIdx = -1;
      let bestExtIsUpgrade = false;
      let bestExtPrio = 0;
      let bestExtType: GroupValidationType = 'INVALID';
      for (let i = 0; i < working.length; i++) {
        const g = working[i];
        if (g.groupType === 'INVALID') continue;
        const curPrio = GROUP_PRIORITY[g.groupType];
        const nextCards = [...g.cards, drawn];
        const nextType = evaluateCardGroup(nextCards, wildJoker, rulesetId);
        const nextPrio = GROUP_PRIORITY[nextType];
        if (nextPrio < curPrio) continue;

        const isUpgrade = nextPrio > curPrio;
        if (
          bestExtIdx === -1 ||
          (isUpgrade && !bestExtIsUpgrade) ||
          (isUpgrade === bestExtIsUpgrade && nextPrio > bestExtPrio)
        ) {
          bestExtIdx = i;
          bestExtIsUpgrade = isUpgrade;
          bestExtPrio = nextPrio;
          bestExtType = nextType;
        }
      }
      if (bestExtIdx !== -1) {
        const target = working[bestExtIdx];
        working[bestExtIdx] = buildGroupFromCards(
          target.id,
          [...target.cards, drawn],
          wildJoker,
          bestExtType,
          rulesetId,
        );
        handled = true;
      }
    }

    // 4. Drawn card didn't complete any sequence/set -> keep inside the single rightmost loose group
    if (!handled) {
      let targetInvalidIdx = -1;
      for (let i = working.length - 1; i >= 0; i--) {
        if (working[i].groupType === 'INVALID' && !working[i].id.startsWith('grp_jokers_')) {
          targetInvalidIdx = i;
          break;
        }
      }
      if (targetInvalidIdx !== -1) {
        const target = working[targetInvalidIdx];
        working[targetInvalidIdx] = buildGroupFromCards(
          target.id,
          [...target.cards, drawn],
          wildJoker,
          undefined,
          rulesetId,
        );
      } else {
        working.push(
          buildGroupFromCards(
            `grp_draw_pool_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 5)}`,
            [drawn],
            wildJoker,
            undefined,
            rulesetId,
          ),
        );
      }
    }
  }

  return preferOptimalGrouping(working, wildJoker, rulesetId);
}
