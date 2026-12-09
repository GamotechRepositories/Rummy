import type { CardInstance, GroupValidationType, Rank, Suit } from '../types/game';

const RANK_VALUES: Record<Rank, number> = {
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

export function getCardScore(card: CardInstance, wildJoker: CardInstance | null): number {
  if (isJoker(card, wildJoker)) {
    return 0;
  }
  switch (card.rank) {
    case 'ACE':
    case 'KING':
    case 'QUEEN':
    case 'JACK':
    case 'TEN':
      return 10;
    case 'NINE':
      return 9;
    case 'EIGHT':
      return 8;
    case 'SEVEN':
      return 7;
    case 'SIX':
      return 6;
    case 'FIVE':
      return 5;
    case 'FOUR':
      return 4;
    case 'THREE':
      return 3;
    case 'TWO':
      return 2;
    default:
      return 0;
  }
}

export function isJoker(card: CardInstance, wildJoker: CardInstance | null): boolean {
  if (card.printedJoker || card.rank === 'JOKER') {
    return true;
  }
  if (!wildJoker) {
    return false;
  }
  // When the cut card is a printed joker, all Aces act as wild jokers (matches backend Card.isWildJoker)
  if (wildJoker.printedJoker || wildJoker.rank === 'JOKER') {
    return card.rank === 'ACE';
  }
  return card.rank === wildJoker.rank;
}

export function isRummy21Ruleset(rulesetId?: string): boolean {
  return rulesetId === undefined ? true : rulesetId.includes('21') || rulesetId === 'RUMMY_21';
}

export function isTunnela(cards: CardInstance[]): boolean {
  if (cards.length !== 3) return false;
  const allPrintedJokers = cards.every(c => c.printedJoker || c.rank === 'JOKER');
  if (allPrintedJokers) return true;
  if (cards.some(c => c.printedJoker || c.rank === 'JOKER')) return false;
  const first = cards[0];
  return cards.every(c => c.suit === first.suit && c.rank === first.rank);
}

export function validatePureSequence(
  cards: CardInstance[],
  _wildJoker?: CardInstance | null,
  rulesetId?: string
): boolean {
  if (cards.length < 3) return false;

  // In 21-Card Rummy, a Tunnela (3 identical cards of same suit and rank, or 3 printed jokers) is a Pure Sequence
  if (isRummy21Ruleset(rulesetId) && isTunnela(cards)) {
    return true;
  }

  // Pure sequences cannot contain printed jokers
  for (const c of cards) {
    if (c.printedJoker || c.rank === 'JOKER') return false;
  }

  const suit = cards[0].suit;
  if (cards.some(c => c.suit !== suit)) return false;

  const ranks = cards.map(c => RANK_VALUES[c.rank]).sort((a, b) => a - b);
  // Check duplicates
  for (let i = 0; i < ranks.length - 1; i++) {
    if (ranks[i] === ranks[i + 1]) return false;
  }

  // Check Ace-high sequence (e.g. 11, 12, 13, 14)
  let isAceHighSeq = true;
  for (let i = 0; i < ranks.length - 1; i++) {
    if (ranks[i + 1] - ranks[i] !== 1) {
      isAceHighSeq = false;
      break;
    }
  }
  if (isAceHighSeq) return true;

  // Check Ace-low sequence (A-2-3... -> 1, 2, 3...)
  if (cards.some(c => c.rank === 'ACE')) {
    const aceLowRanks = cards
      .map(c => (c.rank === 'ACE' ? 1 : RANK_VALUES[c.rank]))
      .sort((a, b) => a - b);

    let isAceLowSeq = true;
    for (let i = 0; i < aceLowRanks.length - 1; i++) {
      if (aceLowRanks[i + 1] - aceLowRanks[i] !== 1) {
        isAceLowSeq = false;
        break;
      }
    }
    if (isAceLowSeq) return true;
  }

  return false;
}

export function validateImpureSequence(cards: CardInstance[], wildJoker: CardInstance | null): boolean {
  if (cards.length < 3) return false;

  const naturals: CardInstance[] = [];
  let jokerCount = 0;

  for (const c of cards) {
    if (isJoker(c, wildJoker)) {
      jokerCount++;
    } else {
      naturals.push(c);
    }
  }

  // If all cards are jokers, 3+ jokers can represent an impure sequence in Indian Rummy (matches backend)
  if (naturals.length === 0) return cards.length >= 3;

  // Must have at least 1 joker to be an impure sequence
  if (jokerCount === 0) return false;

  const suit = naturals[0].suit;
  if (naturals.some(c => c.suit !== suit)) return false;

  // Check Ace-high orientation (2..14)
  if (checkSequenceWithJokers(naturals.map(c => RANK_VALUES[c.rank]), jokerCount, 2, 14)) {
    return true;
  }

  // Check Ace-low orientation (1..13)
  if (naturals.some(c => c.rank === 'ACE')) {
    const aceLow = naturals.map(c => (c.rank === 'ACE' ? 1 : RANK_VALUES[c.rank]));
    if (checkSequenceWithJokers(aceLow, jokerCount, 1, 13)) {
      return true;
    }
  }

  return false;
}

function checkSequenceWithJokers(
  rawRanks: number[],
  jokers: number,
  minAllowedRank: number,
  maxAllowedRank: number
): boolean {
  const sorted = [...rawRanks].sort((a, b) => a - b);
  // Any duplicate natural ranks fail
  for (let i = 0; i < sorted.length - 1; i++) {
    if (sorted[i] === sorted[i + 1]) return false;
  }

  const min = sorted[0];
  const max = sorted[sorted.length - 1];
  if (min < minAllowedRank || max > maxAllowedRank) return false;

  const span = max - min + 1;
  const missingCards = span - sorted.length;

  if (missingCards > jokers) return false;

  const remainingJokers = jokers - missingCards;
  // Remaining jokers must fit inside the 13-rank Ace-low (1..13) or Ace-high (2..14) scale
  const availableEnds = (min - minAllowedRank) + (maxAllowedRank - max);
  return remainingJokers <= availableEnds;
}

export function validateSet(cards: CardInstance[], wildJoker: CardInstance | null): boolean {
  if (cards.length < 3 || cards.length > 4) return false;

  const naturals: CardInstance[] = [];
  for (const c of cards) {
    if (!isJoker(c, wildJoker)) {
      naturals.push(c);
    }
  }

  // All jokers (3 or 4 jokers) is a valid set in Indian Rummy (matches backend SetValidator)
  if (naturals.length === 0) return true;

  // Single natural card + 2 or 3 jokers is also a valid set in Indian Rummy (matches backend SetValidator)
  if (naturals.length === 1) return true;

  const targetRank = naturals[0].rank;
  if (naturals.some(c => c.rank !== targetRank)) return false;

  // Naturals must have unique suits (no 2 spades of same rank in a set)
  const suits = new Set<Suit>();
  for (const n of naturals) {
    if (suits.has(n.suit)) return false;
    suits.add(n.suit);
  }

  return true;
}

export function evaluateCardGroup(
  cards: CardInstance[],
  wildJoker: CardInstance | null,
  rulesetId?: string
): GroupValidationType {
  if (validatePureSequence(cards, wildJoker, rulesetId)) {
    return 'PURE_SEQUENCE';
  }
  if (validateImpureSequence(cards, wildJoker)) {
    return 'IMPURE_SEQUENCE';
  }
  if (validateSet(cards, wildJoker)) {
    return 'SET';
  }
  return 'INVALID';
}

export function checkOverallDeclaration(
  groups: { cards: CardInstance[] }[],
  wildJoker: CardInstance | null,
  rulesetId?: string
): { isValid: boolean; reason?: string } {
  const isRummy21 = rulesetId?.includes('21') || rulesetId === 'RUMMY_21';
  const minPure = isRummy21 ? 3 : 1;
  const minTotal = isRummy21 ? 3 : 2;

  let pureSeqCount = 0;
  let totalSeqCount = 0;
  let nonJokerInvalid = false;
  const classified: { cards: CardInstance[]; type: GroupValidationType }[] = [];
  const danglingJokers: CardInstance[] = [];

  for (const g of groups) {
    const type = evaluateCardGroup(g.cards, wildJoker, rulesetId);
    classified.push({ cards: g.cards, type });
    if (type === 'PURE_SEQUENCE') {
      pureSeqCount++;
      totalSeqCount++;
    } else if (type === 'IMPURE_SEQUENCE') {
      totalSeqCount++;
    } else if (type === 'SET') {
      // Valid set
    } else if (g.cards.length > 0 && g.cards.every((c) => isJoker(c, wildJoker))) {
      danglingJokers.push(...g.cards);
    } else {
      nonJokerInvalid = true;
    }
  }

  if (pureSeqCount < minPure) {
    return {
      isValid: false,
      reason: `Requires at least ${minPure} Pure Sequence${minPure > 1 ? 's or Tunnelas' : ' without jokers'}`,
    };
  }
  if (totalSeqCount < minTotal) {
    return { isValid: false, reason: `Requires at least ${minTotal} Sequences (found ${totalSeqCount})` };
  }
  if (nonJokerInvalid) {
    return { isValid: false, reason: 'All cards must belong to a valid sequence, tunnela, or set' };
  }

  if (danglingJokers.length > 0) {
    let remaining = danglingJokers.length;
    let idx = 0;

    for (const gc of classified) {
      if (remaining <= 0) break;
      if (gc.type === 'IMPURE_SEQUENCE') {
        const candidate = [...gc.cards];
        while (idx < danglingJokers.length) {
          candidate.push(danglingJokers[idx]);
          if (!validateImpureSequence(candidate, wildJoker)) {
            candidate.pop();
            break;
          }
          idx++;
          remaining--;
        }
      }
    }

    for (const gc of classified) {
      if (remaining <= 0) break;
      if (gc.type === 'SET' && gc.cards.length < 4 && idx < danglingJokers.length) {
        if (validateSet([...gc.cards, danglingJokers[idx]], wildJoker)) {
          idx++;
          remaining--;
        }
      }
    }

    let pureSpareBudget = pureSeqCount - minPure;
    for (const gc of classified) {
      if (remaining <= 0 || pureSpareBudget <= 0) break;
      if (gc.type === 'PURE_SEQUENCE') {
        const candidate = [...gc.cards];
        let used = false;
        while (idx < danglingJokers.length) {
          candidate.push(danglingJokers[idx]);
          if (!validateImpureSequence(candidate, wildJoker)) {
            candidate.pop();
            break;
          }
          used = true;
          idx++;
          remaining--;
        }
        if (used) {
          pureSpareBudget--;
        }
      }
    }

    if (remaining > 0) {
      return { isValid: false, reason: 'All cards must belong to a valid sequence, tunnela, or set' };
    }
  }

  return { isValid: true };
}

export function calculateHandPenalty(
  groups: { cards: CardInstance[]; groupType?: GroupValidationType }[],
  wildJoker: CardInstance | null,
  maxPenalty = 80,
  rulesetId?: string
): number {
  if (!groups || groups.length === 0) return 0;
  const isRummy21 = rulesetId?.includes('21') || rulesetId === 'RUMMY_21';
  const effectiveMaxPenalty = isRummy21 ? 120 : maxPenalty;

  let pureSeqCount = 0;
  let totalSeqCount = 0;
  const pureGroups: typeof groups = [];
  const invalidGroups: typeof groups = [];

  for (const g of groups) {
    const type = g.groupType ?? evaluateCardGroup(g.cards, wildJoker, rulesetId);
    if (type === 'PURE_SEQUENCE') {
      pureSeqCount++;
      totalSeqCount++;
      pureGroups.push(g);
    } else if (type === 'IMPURE_SEQUENCE') {
      totalSeqCount++;
    } else if (type === 'INVALID') {
      invalidGroups.push(g);
    }
  }

  // CASE 1: No pure sequence -> all ungrouped cards count (cap effectiveMaxPenalty)
  if (pureSeqCount === 0) {
    let total = 0;
    for (const g of groups) {
      for (const c of g.cards) {
        total += getCardScore(c, wildJoker);
      }
    }
    return Math.min(total, effectiveMaxPenalty);
  }

  // CASE 2 (21-Card): < 3 pure sequences -> ONLY pure sequences exempt, rest count!
  if (isRummy21 && pureSeqCount < 3) {
    let total = 0;
    for (const g of groups) {
      if (!pureGroups.includes(g)) {
        for (const c of g.cards) {
          total += getCardScore(c, wildJoker);
        }
      }
    }
    return Math.min(total, effectiveMaxPenalty);
  }

  // CASE 2 (13-Card): 1 pure sequence, but less than 2 sequences
  // Pure sequence is exempt (0 pts); all other cards count (cap 80)
  if (!isRummy21 && totalSeqCount < 2) {
    let total = 0;
    for (const g of groups) {
      if (!pureGroups.includes(g)) {
        for (const c of g.cards) {
          total += getCardScore(c, wildJoker);
        }
      }
    }
    return Math.min(total, effectiveMaxPenalty);
  }

  // CASE 3: All valid sequences and sets are exempt (0 pts); only cards in invalid groups count
  let total = 0;
  for (const g of invalidGroups) {
    for (const c of g.cards) {
      total += getCardScore(c, wildJoker);
    }
  }
  return Math.min(total, effectiveMaxPenalty);
}
