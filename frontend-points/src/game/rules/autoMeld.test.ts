import { beforeEach, describe, expect, it } from 'vitest';
import type { CardInstance, PlayerGameView, Rank, Suit, VisualCardGroup } from '../types/game';
import {
  autoMergeDrawnCards,
  buildSmartSortedGroups,
  findOptimalMelds,
  sortMeldCards,
} from './autoMeld';
import { calculateHandPenalty, evaluateCardGroup } from './clientValidator';
import { useGameStore } from '../store/useGameStore';

let seqId = 1;
function mk(
  suit: Suit,
  rank: Rank,
  opts: { id?: string; deckIndex?: number; printedJoker?: boolean } = {},
): CardInstance {
  return {
    instanceId: opts.id ?? `card_${seqId++}_${suit}_${rank}`,
    suit,
    rank,
    deckIndex: opts.deckIndex ?? 1,
    printedJoker: opts.printedJoker ?? false,
  };
}

function sortedIds(cards: CardInstance[]): string[] {
  return cards.map((c) => c.instanceId).sort();
}

describe('autoMeld solver and draw auto-sequence', () => {
  beforeEach(() => {
    seqId = 1;
  });

  it('splits same-suit Pure Sequence from extra deadwood in the same suit', () => {
    const hand = [
      mk('SPADES', 'TWO'),
      mk('SPADES', 'THREE'),
      mk('SPADES', 'FOUR'),
      mk('SPADES', 'NINE'),
      mk('SPADES', 'KING'),
      mk('HEARTS', 'FIVE'),
      mk('HEARTS', 'SIX'),
      mk('HEARTS', 'SEVEN'),
    ];
    const groups = buildSmartSortedGroups(hand, null);
    const pureGroups = groups.filter((g) => g.groupType === 'PURE_SEQUENCE');
    expect(pureGroups).toHaveLength(2);
    expect(pureGroups[0].cards).toHaveLength(3);
    expect(pureGroups[1].cards).toHaveLength(3);
    expect(sortedIds(groups.flatMap((g) => g.cards))).toEqual(sortedIds(hand));
  });

  it('finds a 0-point partition across Pure, Impure, and Set melds including wild jokers', () => {
    const cutJoker = mk('DIAMONDS', 'SEVEN', { id: 'cut_7' });
    const hand = [
      // Pure 1: 6-7-8 Spades (uses 7♠ cleanly as natural inside Pure Sequence!)
      mk('SPADES', 'SIX'),
      mk('SPADES', 'SEVEN'),
      mk('SPADES', 'EIGHT'),
      // Pure 2: Q-K-A Hearts
      mk('HEARTS', 'QUEEN'),
      mk('HEARTS', 'KING'),
      mk('HEARTS', 'ACE'),
      // Impure Sequence: 4♣ + [Printed Joker] + 6♣
      mk('CLUBS', 'FOUR'),
      mk('NONE', 'JOKER', { printedJoker: true }),
      mk('CLUBS', 'SIX'),
      // Set with wild 7♥: 10♠ + 10♦ + 10♣ + 7♥
      mk('SPADES', 'TEN'),
      mk('DIAMONDS', 'TEN'),
      mk('CLUBS', 'TEN'),
      mk('HEARTS', 'SEVEN'),
    ];

    const outcome = findOptimalMelds(hand, cutJoker, 'POINTS_13');
    expect(outcome.leftovers).toHaveLength(0);
    expect(outcome.penalty).toBe(0);
    expect(outcome.meldTypes.filter((t) => t === 'PURE_SEQUENCE').length).toBeGreaterThanOrEqual(2);

    const sortedGroups = buildSmartSortedGroups(hand, cutJoker, 'POINTS_13');
    expect(calculateHandPenalty(sortedGroups, cutJoker, 80, 'POINTS_13')).toBe(0);
    expect(sortedIds(sortedGroups.flatMap((g) => g.cards))).toEqual(sortedIds(hand));
  });

  it('orders Ace-low, Ace-high, and gap jokers cleanly inside sequences', () => {
    const pj = mk('NONE', 'JOKER', { printedJoker: true });
    const fourS = mk('SPADES', 'FOUR');
    const sixS = mk('SPADES', 'SIX');
    expect(sortMeldCards([sixS, pj, fourS], 'IMPURE_SEQUENCE', null)).toEqual([fourS, pj, sixS]);

    const aceH = mk('HEARTS', 'ACE');
    const twoH = mk('HEARTS', 'TWO');
    const threeH = mk('HEARTS', 'THREE');
    expect(sortMeldCards([threeH, aceH, twoH], 'PURE_SEQUENCE', null)).toEqual([aceH, twoH, threeH]);

    const kingS = mk('SPADES', 'KING');
    const aceS = mk('SPADES', 'ACE');
    expect(sortMeldCards([kingS, aceS, pj], 'IMPURE_SEQUENCE', null)).toEqual([pj, kingS, aceS]);
  });

  it('handles 21-card Tunnelas and duplicate deck cards cleanly', () => {
    const hand = [
      mk('HEARTS', 'FIVE', { deckIndex: 1 }),
      mk('HEARTS', 'FIVE', { deckIndex: 2 }),
      mk('HEARTS', 'FIVE', { deckIndex: 3 }),
      mk('SPADES', 'TWO', { deckIndex: 1 }),
      mk('SPADES', 'THREE', { deckIndex: 1 }),
      mk('SPADES', 'FOUR', { deckIndex: 1 }),
      mk('DIAMONDS', 'NINE', { deckIndex: 1 }),
      mk('DIAMONDS', 'TEN', { deckIndex: 1 }),
      mk('DIAMONDS', 'JACK', { deckIndex: 1 }),
      mk('SPADES', 'FOUR', { deckIndex: 2 }),
      mk('HEARTS', 'FOUR', { deckIndex: 1 }),
      mk('CLUBS', 'FOUR', { deckIndex: 1 }),
    ];

    const groups = buildSmartSortedGroups(hand, null, 'RUMMY_21');
    const pureGroups = groups.filter((g) => g.groupType === 'PURE_SEQUENCE');
    const sets = groups.filter((g) => g.groupType === 'SET');
    expect(pureGroups.length).toBe(3); // Tunnela 5♥x3 + 2-3-4♠ + 9-10-J♦ (meets 21-Card 3-Pure minimum)
    expect(sets.length).toBe(1); // 4♠ 4♥ 4♣
    expect(calculateHandPenalty(groups, null, 120, 'RUMMY_21')).toBe(0);
    expect(sortedIds(groups.flatMap((g) => g.cards))).toEqual(sortedIds(hand));
  });

  it('auto-completes an incomplete group when a matching card is drawn', () => {
    const existing: VisualCardGroup[] = [
      {
        id: 'grp_manual',
        cards: [mk('HEARTS', 'FOUR'), mk('HEARTS', 'FIVE')],
        groupType: 'INVALID',
        deadwoodPoints: 9,
      },
      {
        id: 'grp_dead',
        cards: [mk('CLUBS', 'KING'), mk('DIAMONDS', 'NINE')],
        groupType: 'INVALID',
        deadwoodPoints: 19,
      },
    ];
    const drawn = mk('HEARTS', 'SIX');
    const next = autoMergeDrawnCards(existing, [drawn], null);
    const pure = next.find((g) => g.groupType === 'PURE_SEQUENCE');
    expect(pure).toBeDefined();
    expect(pure!.cards.map((c) => c.rank)).toEqual(['FOUR', 'FIVE', 'SIX']);
    expect(next).toHaveLength(2);
  });

  it('extracts a new sequence from loose deadwood while leaving unrelated manual groups intact', () => {
    const manualPair: VisualCardGroup = {
      id: 'grp_pair',
      cards: [mk('SPADES', 'ACE'), mk('SPADES', 'KING')],
      groupType: 'INVALID',
      deadwoodPoints: 20,
    };
    const deadwood: VisualCardGroup = {
      id: 'grp_loose',
      cards: [mk('HEARTS', 'SEVEN'), mk('HEARTS', 'EIGHT'), mk('DIAMONDS', 'JACK')],
      groupType: 'INVALID',
      deadwoodPoints: 25,
    };
    const drawn = mk('HEARTS', 'NINE');
    const next = autoMergeDrawnCards([manualPair, deadwood], [drawn], null);

    expect(next.find((g) => g.id === 'grp_pair')?.cards.map((c) => c.rank)).toEqual(['ACE', 'KING']);
    const autoPure = next.find((g) => g.groupType === 'PURE_SEQUENCE');
    expect(autoPure).toBeDefined();
    expect(autoPure!.cards.map((c) => c.rank)).toEqual(['SEVEN', 'EIGHT', 'NINE']);
    const leftover = next.find((g) => g.id === 'grp_loose');
    expect(leftover?.cards.map((c) => c.rank)).toEqual(['JACK']);
    // Newly formed valid group stays on the left side ahead of INVALID groups
    expect(next.map((g) => g.groupType)).toEqual(['PURE_SEQUENCE', 'INVALID', 'INVALID']);
  });

  it('joins a drawn joker with a gapped pair and never downgrades an existing pure sequence', () => {
    const pureGroup: VisualCardGroup = {
      id: 'grp_pure',
      cards: [mk('CLUBS', 'THREE'), mk('CLUBS', 'FOUR'), mk('CLUBS', 'FIVE')],
      groupType: 'PURE_SEQUENCE',
      deadwoodPoints: 12,
    };
    const junkGroup: VisualCardGroup = {
      id: 'grp_junk',
      cards: [mk('SPADES', 'FIVE'), mk('SPADES', 'SEVEN'), mk('DIAMONDS', 'TWO')],
      groupType: 'INVALID',
      deadwoodPoints: 14,
    };
    const drawnJoker = mk('NONE', 'JOKER', { printedJoker: true });
    const next = autoMergeDrawnCards([pureGroup, junkGroup], [drawnJoker], null);

    // Pure sequence untouched
    expect(next.find((g) => g.id === 'grp_pure')?.groupType).toBe('PURE_SEQUENCE');
    // Impure sequence extracted cleanly in rank+gap order
    const impure = next.find((g) => g.groupType === 'IMPURE_SEQUENCE');
    expect(impure).toBeDefined();
    expect(impure!.cards.map((c) => c.rank)).toEqual(['FIVE', 'JOKER', 'SEVEN']);
  });

  it('extends an existing Pure Sequence cleanly when consecutive card is drawn', () => {
    const pureGroup: VisualCardGroup = {
      id: 'grp_pure',
      cards: [mk('CLUBS', 'THREE'), mk('CLUBS', 'FOUR'), mk('CLUBS', 'FIVE')],
      groupType: 'PURE_SEQUENCE',
      deadwoodPoints: 12,
    };
    const drawnSix = mk('CLUBS', 'SIX');
    const next = autoMergeDrawnCards([pureGroup], [drawnSix], null);
    expect(next).toHaveLength(1);
    expect(next[0].groupType).toBe('PURE_SEQUENCE');
    expect(next[0].cards.map((c) => c.rank)).toEqual(['THREE', 'FOUR', 'FIVE', 'SIX']);
  });

  it('conserves 100% of card instanceIds across 40 randomized hands', () => {
    const suits: Suit[] = ['SPADES', 'HEARTS', 'CLUBS', 'DIAMONDS'];
    const ranks: Rank[] = [
      'ACE', 'TWO', 'THREE', 'FOUR', 'FIVE', 'SIX', 'SEVEN',
      'EIGHT', 'NINE', 'TEN', 'JACK', 'QUEEN', 'KING',
    ];
    let seed = 1337;
    const rand = () => {
      seed = (seed * 1664525 + 1013904223) >>> 0;
      return seed / 0x100000000;
    };

    const fullPool: CardInstance[] = [];
    for (let d = 1; d <= 2; d++) {
      for (const s of suits) {
        for (const r of ranks) {
          fullPool.push(mk(s, r, { deckIndex: d }));
        }
      }
      fullPool.push(mk('NONE', 'JOKER', { deckIndex: d, printedJoker: true }));
    }

    for (let trial = 0; trial < 40; trial++) {
      const shuffled = [...fullPool].sort(() => rand() - 0.5);
      const cutJoker = shuffled[0];
      const count = trial % 4 === 0 ? 21 : 13;
      const hand = shuffled.slice(1, 1 + count);
      const drawn = shuffled[1 + count];

      const sorted = buildSmartSortedGroups(hand, cutJoker, count === 21 ? 'RUMMY_21' : 'POINTS_13');
      expect(sortedIds(sorted.flatMap((g) => g.cards))).toEqual(sortedIds(hand));
      for (const g of sorted) {
        expect(g.groupType).toBe(evaluateCardGroup(g.cards, cutJoker));
      }

      const afterDraw = autoMergeDrawnCards(sorted, [drawn], cutJoker, count === 21 ? 'RUMMY_21' : 'POINTS_13');
      expect(sortedIds(afterDraw.flatMap((g) => g.cards))).toEqual(sortedIds([...hand, drawn]));
      for (const g of afterDraw) {
        expect(g.groupType).toBe(evaluateCardGroup(g.cards, cutJoker));
      }
    }
  });

  it('integrates Smart Sort and Auto-Sequence toggle with useGameStore safely', () => {
    const hand13: CardInstance[] = [
      mk('SPADES', 'ACE', { id: 'h1' }),
      mk('SPADES', 'TWO', { id: 'h2' }),
      mk('SPADES', 'KING', { id: 'h3' }),
      mk('HEARTS', 'FOUR', { id: 'h4' }),
      mk('HEARTS', 'FIVE', { id: 'h5' }),
      mk('HEARTS', 'SIX', { id: 'h6' }),
      mk('CLUBS', 'NINE', { id: 'h7' }),
      mk('CLUBS', 'JACK', { id: 'h8' }),
      mk('CLUBS', 'QUEEN', { id: 'h9' }),
      mk('DIAMONDS', 'TWO', { id: 'h10' }),
      mk('DIAMONDS', 'EIGHT', { id: 'h11' }),
      mk('DIAMONDS', 'TEN', { id: 'h12' }),
      mk('DIAMONDS', 'ACE', { id: 'h13' }),
    ];
    const baseView: PlayerGameView = {
      tableId: 'TBL_AUTO_1',
      gameId: 'GAME_AUTO_1',
      viewerPlayerId: 'P1',
      gameStatus: 'IN_PROGRESS',
      sequence: 1,
      hand: hand13,
      opponents: [],
      topDiscard: null,
      cutJoker: null,
      closedDeckRemaining: 40,
      activePlayerId: 'P1',
      turnPhase: 'DRAW',
      turnDeadline: null,
      isMyTurn: true,
    };

    useGameStore.setState({
      tableId: 'TBL_AUTO_1',
      gameState: null,
      groups: [],
      selectedCardIds: [],
      autoSequenceEnabled: true,
    });

    // On initial deal arrival with Auto Sort ticked by default, cards arrive already auto-sorted & sequenced!
    useGameStore.getState().updateGameState(baseView);
    const dealGroups = useGameStore.getState().groups;
    expect(dealGroups.length).toBeGreaterThan(1);
    expect(dealGroups[0].groupType).toBe('PURE_SEQUENCE');

    // Draw 3♠ -> forms A♠ 2♠ 3♠ Pure Sequence automatically!
    const drawnThreeS = mk('SPADES', 'THREE', { id: 'drawn_3s' });
    useGameStore.getState().updateGameState({
      ...baseView,
      sequence: 2,
      turnPhase: 'DISCARD',
      hand: [...hand13, drawnThreeS],
    });
    const pureAfterDraw = useGameStore
      .getState()
      .groups.filter((g) => g.groupType === 'PURE_SEQUENCE');
    expect(pureAfterDraw).toHaveLength(2);
    expect(
      pureAfterDraw.some((g) => g.cards.some((c) => c.instanceId === 'drawn_3s')),
    ).toBe(true);
    // Valid groups always sit cleanly on the left side of the hand bar
    const typesAfterDraw = useGameStore.getState().groups.map((g) => g.groupType);
    expect(typesAfterDraw.slice(0, 2)).toEqual(['PURE_SEQUENCE', 'PURE_SEQUENCE']);
    expect(typesAfterDraw.slice(2).every((t) => t === 'INVALID')).toBe(true);

    // Untick Auto Sort -> newly drawn 10♣ goes into its own separate slot without auto-merging
    const groupsBeforeManual = useGameStore.getState().groups;
    expect(useGameStore.getState().toggleAutoSequence()).toBe(false);
    const drawnTenC = mk('CLUBS', 'TEN', { id: 'drawn_10c' });
    useGameStore.getState().updateGameState({
      ...baseView,
      sequence: 3,
      turnPhase: 'DISCARD',
      hand: [...hand13, drawnThreeS, drawnTenC],
    });
    const afterManualDraw = useGameStore.getState().groups;
    expect(afterManualDraw.length).toBe(groupsBeforeManual.length + 1);
    expect(afterManualDraw[afterManualDraw.length - 1].cards.map((c) => c.instanceId)).toEqual([
      'drawn_10c',
    ]);

    // While Auto Sort is unticked, manual Group leaves groups in manual position (no auto-reorder)
    useGameStore.setState({ selectedCardIds: ['h7', 'h8', 'h9', 'drawn_10c'] });
    useGameStore.getState().groupSelectedCards();
    const afterManualGroup = useGameStore.getState().groups;
    expect(afterManualGroup[afterManualGroup.length - 1].groupType).toBe('PURE_SEQUENCE');

    // Re-tick Auto Sort -> immediately sorts & aligns valid groups to the left side!
    expect(useGameStore.getState().toggleAutoSequence()).toBe(true);
    const afterRetick = useGameStore.getState().groups.map((g) => g.groupType);
    expect(afterRetick.slice(0, 3)).toEqual(['PURE_SEQUENCE', 'PURE_SEQUENCE', 'PURE_SEQUENCE']);
    expect(afterRetick.slice(3).every((t) => t === 'INVALID')).toBe(true);

    // Deal 2 with Auto Sort unticked -> cards arrive in 1 unsorted group for manual sorting
    expect(useGameStore.getState().toggleAutoSequence()).toBe(false);
    useGameStore.getState().updateGameState({
      ...baseView,
      gameId: 'GAME_AUTO_2',
      dealNumber: 2,
      sequence: 4,
      turnPhase: 'DRAW',
      hand: hand13,
    });
    expect(useGameStore.getState().groups).toHaveLength(1);
    expect(useGameStore.getState().groups[0].cards).toHaveLength(13);
  });
});
