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

  it('sorts cards ascending inside a group on move/Add when Auto Sort is enabled', () => {
    const c8 = mk('CLUBS', 'EIGHT', { id: 'c_8c' });
    const c10 = mk('CLUBS', 'TEN', { id: 'c_10c' });
    const cQ = mk('CLUBS', 'QUEEN', { id: 'c_qc' });
    const c7 = mk('CLUBS', 'SEVEN', { id: 'c_7c' });

    useGameStore.setState({
      tableId: 'TBL_MOVE_SORT',
      gameState: {
        tableId: 'TBL_MOVE_SORT',
        gameId: 'G_MOVE_SORT',
        viewerPlayerId: 'P1',
        gameStatus: 'IN_PROGRESS',
        sequence: 1,
        hand: [c8, c10, cQ, c7],
        opponents: [],
        topDiscard: null,
        cutJoker: null,
        closedDeckRemaining: 40,
        activePlayerId: 'P1',
        turnPhase: 'DISCARD',
        turnDeadline: null,
        isMyTurn: true,
      },
      groups: [
        {
          id: 'grp_clubs',
          cards: [c8, c10, cQ],
          groupType: 'INVALID',
          deadwoodPoints: 28,
        },
        {
          id: 'grp_drawn',
          cards: [c7],
          groupType: 'INVALID',
          deadwoodPoints: 7,
        },
      ],
      selectedCardIds: ['c_7c'],
      autoSequenceEnabled: true,
    });

    // Adding 7♣ into [8♣, 10♣, Q♣] arranges it ascending: [7♣, 8♣, 10♣, Q♣]
    useGameStore.getState().moveCardsToGroup(['c_7c'], 'grp_clubs');
    const clubRanks = useGameStore
      .getState()
      .groups.find((g) => g.id === 'grp_clubs')!
      .cards.map((c) => c.rank);
    expect(clubRanks).toEqual(['SEVEN', 'EIGHT', 'TEN', 'QUEEN']);

    // When Auto Sort is unticked, manual move appends without auto-sorting
    useGameStore.setState({
      autoSequenceEnabled: false,
      groups: [
        {
          id: 'grp_clubs_manual',
          cards: [c8, c10, cQ],
          groupType: 'INVALID',
          deadwoodPoints: 28,
        },
        {
          id: 'grp_drawn_manual',
          cards: [c7],
          groupType: 'INVALID',
          deadwoodPoints: 7,
        },
      ],
    });
    useGameStore.getState().moveCardsToGroup(['c_7c'], 'grp_clubs_manual');
    const manualRanks = useGameStore
      .getState()
      .groups.find((g) => g.id === 'grp_clubs_manual')!
      .cards.map((c) => c.rank);
    expect(manualRanks).toEqual(['EIGHT', 'TEN', 'QUEEN', 'SEVEN']);
  });

  it('stages a drawn card in the right-side group first before releasing to auto-arranged groups', () => {
    const sA = mk('SPADES', 'ACE', { id: 's_a' });
    const s2 = mk('SPADES', 'TWO', { id: 's_2' });
    const c6 = mk('CLUBS', 'SIX', { id: 'c_6' });
    const c9 = mk('CLUBS', 'NINE', { id: 'c_9' });
    const drawnS3 = mk('SPADES', 'THREE', { id: 'drawn_s3' });

    const preDrawView: PlayerGameView = {
      tableId: 'TBL_STAGE_1',
      gameId: 'G_STAGE_1',
      viewerPlayerId: 'P1',
      gameStatus: 'IN_PROGRESS',
      sequence: 5,
      hand: [sA, s2, c6, c9],
      opponents: [],
      topDiscard: null,
      cutJoker: null,
      closedDeckRemaining: 30,
      activePlayerId: 'P1',
      turnPhase: 'AWAITING_DRAW',
      turnDeadline: null,
      isMyTurn: true,
    };

    useGameStore.setState({
      tableId: 'TBL_STAGE_1',
      playerId: 'P1',
      gameState: preDrawView,
      groups: [
        { id: 'grp_left', cards: [sA, s2], groupType: 'INVALID', deadwoodPoints: 12 },
        { id: 'grp_right', cards: [c6, c9], groupType: 'INVALID', deadwoodPoints: 15 },
      ],
      selectedCardIds: [],
      autoSequenceEnabled: true,
      drawStage: null,
      dealInProgress: false,
    });

    useGameStore.getState().updateGameState({
      ...preDrawView,
      sequence: 6,
      turnPhase: 'AWAITING_DISCARD',
      hand: [sA, s2, c6, c9, drawnS3],
      drawnCardInstanceId: 'drawn_s3',
    });

    const stateAfterDraw = useGameStore.getState();
    // Target store.groups synchronously merges drawn 3♠ into [A♠, 2♠, 3♠] Pure Sequence
    expect(stateAfterDraw.groups[0].groupType).toBe('PURE_SEQUENCE');
    expect(stateAfterDraw.groups[0].cards.map((c) => c.instanceId)).toEqual(['s_a', 's_2', 'drawn_s3']);

    // Visual drawStage initially shows FLYING -> card placed at the right-most slot of right-side group
    expect(stateAfterDraw.drawStage?.cardId).toBe('drawn_s3');
    expect(stateAfterDraw.drawStage?.phase).toBe('FLYING');
    const staged = stateAfterDraw.drawStage?.stagedGroups ?? [];
    expect(staged).toHaveLength(2);
    expect(staged[1].id).toBe('grp_right');
    expect(staged[1].cards.map((c) => c.instanceId)).toEqual(['c_6', 'c_9', 'drawn_s3']);

    // Landed on right side -> RIGHT_HOLD
    useGameStore.getState().advanceDrawStageToHold('drawn_s3');
    expect(useGameStore.getState().drawStage?.phase).toBe('RIGHT_HOLD');

    // Finish -> FLIP transitions cleanly into final sorted groups
    useGameStore.getState().clearDrawStage('drawn_s3');
    expect(useGameStore.getState().drawStage).toBeNull();
  });

  it('keeps unmatched drawn cards in one right-side group across rounds and pulls melds out as they complete', () => {
    const pure1: VisualCardGroup = {
      id: 'grp_p1',
      cards: [
        mk('HEARTS', 'ACE', { id: 'p1_a' }),
        mk('HEARTS', 'TWO', { id: 'p1_2' }),
        mk('HEARTS', 'THREE', { id: 'p1_3' }),
      ],
      groupType: 'PURE_SEQUENCE',
      deadwoodPoints: 0,
    };
    const pure2: VisualCardGroup = {
      id: 'grp_p2',
      cards: [
        mk('CLUBS', 'SEVEN', { id: 'p2_7' }),
        mk('CLUBS', 'EIGHT', { id: 'p2_8' }),
        mk('CLUBS', 'NINE', { id: 'p2_9' }),
      ],
      groupType: 'PURE_SEQUENCE',
      deadwoodPoints: 0,
    };
    const looseRight: VisualCardGroup = {
      id: 'grp_loose_right',
      cards: [mk('DIAMONDS', 'TEN', { id: 'd_10' }), mk('DIAMONDS', 'KING', { id: 'd_k' })],
      groupType: 'INVALID',
      deadwoodPoints: 20,
    };

    const fiveC = mk('CLUBS', 'FIVE', { id: 'd_5c' });
    const fiveS = mk('SPADES', 'FIVE', { id: 'd_5s' });
    const fiveH = mk('HEARTS', 'FIVE', { id: 'd_5h' });

    // Round 1 draw: 5♣ does not form a meld -> added into existing rightmost loose group
    const afterRound1 = autoMergeDrawnCards([pure1, pure2, looseRight], [fiveC], null);
    expect(afterRound1).toHaveLength(3);
    expect(afterRound1[2].id).toBe('grp_loose_right');
    expect(afterRound1[2].cards.map((c) => c.instanceId)).toEqual(['d_5c', 'd_10', 'd_k']);

    // Round 2 draw: 5♠ still does not form a 3-card meld -> added into that same rightmost group (no extra group created)
    const afterRound2 = autoMergeDrawnCards(afterRound1, [fiveS], null);
    expect(afterRound2).toHaveLength(3);
    expect(afterRound2[2].id).toBe('grp_loose_right');
    expect(afterRound2[2].cards.map((c) => c.instanceId)).toEqual(['d_5s', 'd_5c', 'd_10', 'd_k']);

    // Round 3 draw: 5♥ completes 5♠ 5♥ 5♣ Set -> cards are pulled out of the right pool into a Set on the left
    const afterRound3 = autoMergeDrawnCards(afterRound2, [fiveH], null);
    expect(afterRound3).toHaveLength(4);
    expect(afterRound3.slice(0, 3).map((g) => g.groupType)).toEqual([
      'PURE_SEQUENCE',
      'PURE_SEQUENCE',
      'SET',
    ]);
    expect(afterRound3[2].cards.map((c) => c.instanceId)).toEqual(['d_5s', 'd_5h', 'd_5c']);
    expect(afterRound3[3].id).toBe('grp_loose_right');
    expect(afterRound3[3].cards.map((c) => c.instanceId)).toEqual(['d_10', 'd_k']);
  });

  it('collects multiple loose draws in a single right pool when Auto Sort is off', () => {
    const sA = mk('SPADES', 'ACE', { id: 'm_sa' });
    const sK = mk('SPADES', 'KING', { id: 'm_sk' });
    const c4 = mk('CLUBS', 'FOUR', { id: 'm_c4' });
    const d9 = mk('DIAMONDS', 'NINE', { id: 'm_d9' });
    const dQ = mk('DIAMONDS', 'QUEEN', { id: 'm_dq' });

    const baseView: PlayerGameView = {
      tableId: 'TBL_MANUAL_POOL',
      gameId: 'G_MANUAL_POOL',
      viewerPlayerId: 'P1',
      gameStatus: 'IN_PROGRESS',
      sequence: 1,
      hand: [sA, sK, c4],
      opponents: [],
      topDiscard: null,
      cutJoker: null,
      closedDeckRemaining: 30,
      activePlayerId: 'P1',
      turnPhase: 'AWAITING_DRAW',
      turnDeadline: null,
      isMyTurn: true,
    };

    useGameStore.setState({
      tableId: 'TBL_MANUAL_POOL',
      playerId: 'P1',
      gameState: baseView,
      groups: [
        { id: 'grp_manual_main', cards: [sA, sK, c4], groupType: 'INVALID', deadwoodPoints: 24 },
      ],
      selectedCardIds: [],
      autoSequenceEnabled: false,
      drawStage: null,
      dealInProgress: false,
    });

    // Draw 1: creates 1 right-side pool group
    useGameStore.getState().updateGameState({
      ...baseView,
      sequence: 2,
      turnPhase: 'DISCARD',
      hand: [sA, sK, c4, d9],
    });
    expect(useGameStore.getState().groups).toHaveLength(2);
    expect(useGameStore.getState().groups[1].cards.map((c) => c.instanceId)).toEqual(['m_d9']);

    // Draw 2: reuses that exact same right-side pool group instead of creating another 1-card group
    useGameStore.getState().updateGameState({
      ...baseView,
      sequence: 3,
      turnPhase: 'DISCARD',
      hand: [sA, sK, c4, d9, dQ],
    });
    expect(useGameStore.getState().groups).toHaveLength(2);
    expect(useGameStore.getState().groups[1].cards.map((c) => c.instanceId)).toEqual(['m_d9', 'm_dq']);
  });

  it('upgrades an impure run with a wild rank into a pure sequence when completing natural card is drawn', () => {
    const cutJoker = mk('CLUBS', 'TWO', { id: 'cut_2c' });
    const h2 = mk('HEARTS', 'TWO', { id: 'h2' });
    const h3 = mk('HEARTS', 'THREE', { id: 'h3' });
    const h4 = mk('HEARTS', 'FOUR', { id: 'h4' });
    const h5 = mk('HEARTS', 'FIVE', { id: 'h5' });

    const jS = mk('SPADES', 'JACK', { id: 'js' });
    const jC = mk('CLUBS', 'JACK', { id: 'jc' });
    const jD = mk('DIAMONDS', 'JACK', { id: 'jd' });
    const s5 = mk('SPADES', 'FIVE', { id: 's5' });
    const c5 = mk('CLUBS', 'FIVE', { id: 'c5' });
    const d5 = mk('DIAMONDS', 'FIVE', { id: 'd5' });
    const s9 = mk('SPADES', 'NINE', { id: 's9' });
    const h8 = mk('HEARTS', 'EIGHT', { id: 'h8' });
    const hQ = mk('HEARTS', 'QUEEN', { id: 'hq' });
    const cA = mk('CLUBS', 'ACE', { id: 'ca' });

    const existingGroups: VisualCardGroup[] = [
      { id: 'grp_impure', cards: [h4, h5, h2], groupType: 'IMPURE_SEQUENCE', deadwoodPoints: 9 },
      { id: 'grp_set_j', cards: [jS, jC, jD], groupType: 'SET', deadwoodPoints: 30 },
      { id: 'grp_set_5', cards: [s5, c5, d5], groupType: 'SET', deadwoodPoints: 15 },
      { id: 'grp_9s', cards: [s9], groupType: 'INVALID', deadwoodPoints: 9 },
      { id: 'grp_hq', cards: [h8, hQ], groupType: 'INVALID', deadwoodPoints: 18 },
      { id: 'grp_ac', cards: [cA], groupType: 'INVALID', deadwoodPoints: 10 },
    ];

    const upgraded = autoMergeDrawnCards(existingGroups, [h3], cutJoker);
    // Global optimization realizes 3♥-4♥-5♥ is already Pure, freeing 2♥ to form 9♠-2♥-J♠ (Impure)
    // which exempts the 5♠-5♣-5♦ Set and slashes the hand penalty from 80 down to 48!
    expect(upgraded[0].groupType).toBe('PURE_SEQUENCE');
    expect(upgraded[0].cards.map((c) => c.instanceId)).toEqual(['h3', 'h4', 'h5']);
    expect(upgraded.filter((g) => g.groupType === 'IMPURE_SEQUENCE')).toHaveLength(1);
    expect(calculateHandPenalty(upgraded, cutJoker)).toBe(48);
    expect(upgraded.some((g) => g.groupType === 'INVALID' && g.cards.some((c) => c.instanceId === 'h3'))).toBe(false);

    // When 2♥ has NO higher-value external meld (no pairs for 2nd sequence or Set),
    // Step 3 upgrades [4♥, 5♥, 2♥] directly into 4-card Pure Sequence [2♥, 3♥, 4♥, 5♥]:
    const c4Only = mk('CLUBS', 'FOUR', { id: 'dir_c4' });
    const kSOnly = mk('SPADES', 'KING', { id: 'dir_ks' });
    const kCOnly = mk('CLUBS', 'KING', { id: 'dir_kc' });
    const kDOnly = mk('DIAMONDS', 'KING', { id: 'dir_kd' });
    const directUpgradeGroups: VisualCardGroup[] = [
      { id: 'grp_dir_imp', cards: [h4, h5, h2], groupType: 'IMPURE_SEQUENCE', deadwoodPoints: 9 },
      { id: 'grp_dir_set', cards: [kSOnly, kCOnly, kDOnly], groupType: 'SET', deadwoodPoints: 30 },
      { id: 'grp_dir_loose', cards: [s9, c4Only], groupType: 'INVALID', deadwoodPoints: 13 },
    ];
    const directUpgraded = autoMergeDrawnCards(directUpgradeGroups, [h3], cutJoker);
    expect(directUpgraded[0].id).toBe('grp_dir_imp');
    expect(directUpgraded[0].groupType).toBe('PURE_SEQUENCE');
    expect(directUpgraded[0].cards.map((c) => c.instanceId)).toEqual(['h2', 'h3', 'h4', 'h5']);

    // Also verify live store draw transition produces the Pure + Impure optimal layout
    const initialHand = [h4, h5, h2, jS, jC, jD, s5, c5, d5, s9, h8, hQ, cA];
    const baseView: PlayerGameView = {
      tableId: 'TBL_UPGRADE_PURE',
      gameId: 'G_UPGRADE_PURE',
      viewerPlayerId: 'P1',
      gameStatus: 'IN_PROGRESS',
      sequence: 1,
      hand: initialHand,
      opponents: [],
      topDiscard: null,
      cutJoker,
      closedDeckRemaining: 40,
      activePlayerId: 'P1',
      turnPhase: 'AWAITING_DRAW',
      turnDeadline: null,
      isMyTurn: true,
    };

    useGameStore.setState({
      tableId: 'TBL_UPGRADE_PURE',
      playerId: 'P1',
      gameState: baseView,
      groups: existingGroups,
      selectedCardIds: [],
      autoSequenceEnabled: true,
      drawStage: null,
      dealInProgress: false,
    });

    useGameStore.getState().updateGameState({
      ...baseView,
      sequence: 2,
      turnPhase: 'DISCARD',
      hand: [...initialHand, h3],
    });

    const storeGroups = useGameStore.getState().groups;
    expect(storeGroups[0].groupType).toBe('PURE_SEQUENCE');
    expect(storeGroups[0].cards.map((c) => c.instanceId)).toEqual(['h3', 'h4', 'h5']);
    expect(calculateHandPenalty(storeGroups, cutJoker)).toBe(48);
  });

  it('re-splits a wild card out of a 4-card pure run when a second sequence unlocks set exemptions', () => {
    const cutJoker = mk('CLUBS', 'TWO', { id: 'cut_2c' });
    const h2 = mk('HEARTS', 'TWO', { id: 'h2' });
    const h3 = mk('HEARTS', 'THREE', { id: 'h3' });
    const h4 = mk('HEARTS', 'FOUR', { id: 'h4' });
    const h5 = mk('HEARTS', 'FIVE', { id: 'h5' });
    const jS = mk('SPADES', 'JACK', { id: 'js' });
    const jC = mk('CLUBS', 'JACK', { id: 'jc' });
    const jD = mk('DIAMONDS', 'JACK', { id: 'jd' });
    const s5 = mk('SPADES', 'FIVE', { id: 's5' });
    const c5 = mk('CLUBS', 'FIVE', { id: 'c5' });
    const d5 = mk('DIAMONDS', 'FIVE', { id: 'd5' });
    const s9 = mk('SPADES', 'NINE', { id: 's9' });
    const h8 = mk('HEARTS', 'EIGHT', { id: 'h8' });
    const hQ = mk('HEARTS', 'QUEEN', { id: 'hq' });
    const h10 = mk('HEARTS', 'TEN', { id: 'h10' });

    const beforeGroups: VisualCardGroup[] = [
      { id: 'grp_pure', cards: [h2, h3, h4, h5], groupType: 'PURE_SEQUENCE', deadwoodPoints: 9 },
      { id: 'grp_set_j', cards: [jS, jC, jD], groupType: 'SET', deadwoodPoints: 30 },
      { id: 'grp_set_5', cards: [s5, c5, d5], groupType: 'SET', deadwoodPoints: 15 },
      { id: 'grp_loose', cards: [s9, h8, hQ], groupType: 'INVALID', deadwoodPoints: 27 },
    ];

    // Drawing 10♥ allows 2♥ to move out of 2♥-3♥-4♥-5♥ into 10♥-2♥-Q♥ (Impure), exempting both Sets & saving Q♥ -> 17 pts!
    const next = autoMergeDrawnCards(beforeGroups, [h10], cutJoker);
    const pureSeqs = next.filter((g) => g.groupType === 'PURE_SEQUENCE');
    const impureSeqs = next.filter((g) => g.groupType === 'IMPURE_SEQUENCE');
    expect(pureSeqs).toHaveLength(1);
    expect(impureSeqs).toHaveLength(1);
    expect(calculateHandPenalty(next, cutJoker)).toBe(17);
  });

  it('frees an off-suit wild joker from an impure run when the natural pure run completes', () => {
    const cutJoker = mk('CLUBS', 'TWO', { id: 'cut_2c' });
    const d2 = mk('DIAMONDS', 'TWO', { id: 'd2' });
    const s5 = mk('SPADES', 'FIVE', { id: 's5' });
    const s6 = mk('SPADES', 'SIX', { id: 's6' });
    const s7 = mk('SPADES', 'SEVEN', { id: 's7' });
    const kS = mk('SPADES', 'KING', { id: 'ks' });
    const kC = mk('CLUBS', 'KING', { id: 'kc' });
    const kD = mk('DIAMONDS', 'KING', { id: 'kd' });
    const c8 = mk('CLUBS', 'EIGHT', { id: 'c8' });
    const c10 = mk('CLUBS', 'TEN', { id: 'c10' });
    const dQ = mk('DIAMONDS', 'QUEEN', { id: 'dq' });
    const cA = mk('CLUBS', 'ACE', { id: 'ca' });
    const h4 = mk('HEARTS', 'FOUR', { id: 'h4' });
    const h9 = mk('HEARTS', 'NINE', { id: 'h9' });

    const beforeGroups: VisualCardGroup[] = [
      { id: 'grp_imp', cards: [s5, s6, d2], groupType: 'IMPURE_SEQUENCE', deadwoodPoints: 11 },
      { id: 'grp_set_k', cards: [kS, kC, kD], groupType: 'SET', deadwoodPoints: 30 },
      { id: 'grp_dead', cards: [c8, c10, dQ, cA, h4, h9], groupType: 'INVALID', deadwoodPoints: 51 },
    ];

    // Drawing 7♠ frees 2♦ to join 8♣ + 10♣ as an Impure 2nd sequence, creating Pure 5♠-6♠-7♠ and 0-pt Sets!
    const next = autoMergeDrawnCards(beforeGroups, [s7], cutJoker);
    const pure = next.find((g) => g.groupType === 'PURE_SEQUENCE');
    expect(pure?.cards.map((c) => c.instanceId)).toEqual(['s5', 's6', 's7']);
    expect(next.filter((g) => g.groupType === 'IMPURE_SEQUENCE')).toHaveLength(1);
    expect(calculateHandPenalty(next, cutJoker)).toBe(33);
  });

  it('re-evaluates optimal pure-sequence splits across turns when a card is discarded', () => {
    const h3 = mk('HEARTS', 'THREE', { id: 'r_h3' });
    const h4 = mk('HEARTS', 'FOUR', { id: 'r_h4' });
    const h5 = mk('HEARTS', 'FIVE', { id: 'r_h5' });
    const s5 = mk('SPADES', 'FIVE', { id: 'r_s5' });
    const c5 = mk('CLUBS', 'FIVE', { id: 'r_c5' });
    const d5 = mk('DIAMONDS', 'FIVE', { id: 'r_d5' });
    const sK = mk('SPADES', 'KING', { id: 'r_sk' });
    const d9 = mk('DIAMONDS', 'NINE', { id: 'r_d9' });
    const c7 = mk('CLUBS', 'SEVEN', { id: 'r_c7' });
    const cA = mk('CLUBS', 'ACE', { id: 'r_ca' });

    const initialHand = [s5, c5, d5, h5, h3, h4, sK, d9, c7, cA];
    const baseView: PlayerGameView = {
      tableId: 'TBL_DISCARD_OPT',
      gameId: 'G_DISCARD_OPT',
      viewerPlayerId: 'P1',
      gameStatus: 'IN_PROGRESS',
      sequence: 1,
      hand: initialHand,
      opponents: [],
      topDiscard: null,
      cutJoker: null,
      closedDeckRemaining: 40,
      activePlayerId: 'P1',
      turnPhase: 'DISCARD',
      turnDeadline: null,
      isMyTurn: true,
    };

    useGameStore.setState({
      tableId: 'TBL_DISCARD_OPT',
      playerId: 'P1',
      gameState: baseView,
      groups: [
        { id: 'grp_set5_4', cards: [s5, c5, d5, h5], groupType: 'SET', deadwoodPoints: 20 },
        { id: 'grp_partial_h', cards: [h3, h4], groupType: 'INVALID', deadwoodPoints: 7 },
        { id: 'grp_dead', cards: [sK, d9, c7, cA], groupType: 'INVALID', deadwoodPoints: 36 },
      ],
      selectedCardIds: [],
      autoSequenceEnabled: true,
      drawStage: null,
      dealInProgress: false,
    });

    // Discarding A♣ triggers global optimal re-evaluation -> breaks 5♥ out of the 4-card Set to complete 3♥-4♥-5♥ PURE!
    useGameStore.getState().updateGameState({
      ...baseView,
      sequence: 2,
      turnPhase: 'AWAITING_DRAW',
      isMyTurn: false,
      hand: initialHand.filter((c) => c.instanceId !== 'r_ca'),
    });

    const afterGroups = useGameStore.getState().groups;
    expect(afterGroups[0].groupType).toBe('PURE_SEQUENCE');
    expect(afterGroups[0].cards.map((c) => c.instanceId)).toEqual(['r_h3', 'r_h4', 'r_h5']);
    expect(afterGroups[1].groupType).toBe('SET');
    expect(afterGroups[1].cards.map((c) => c.instanceId)).toEqual(['r_s5', 'r_c5', 'r_d5']);
  });
});
