import { describe, expect, it } from 'vitest';
import {
  HANDS_LEFT_PCT,
  HANDS_TOP_PCT,
  HANDS_X,
  HANDS_Y,
  computeDealFlightVectors,
  detectTurnCardTransition,
} from '../utils/dealAnimationGeometry';
import { useGameStore } from '../store/useGameStore';
import type { CardInstance, PlayerGameView } from '../types/game';

function card(id: string, rank: CardInstance['rank'], suit: CardInstance['suit']): CardInstance {
  return { instanceId: id, rank, suit, deckIndex: 1, printedJoker: false };
}

function makeView(overrides: Partial<PlayerGameView> = {}): PlayerGameView {
  return {
    tableId: 'TBL_1',
    gameId: 'G_1',
    viewerPlayerId: 'P1',
    gameStatus: 'IN_PROGRESS',
    sequence: 10,
    hand: [],
    opponents: [],
    topDiscard: card('C_OPEN_1', 'ACE', 'SPADES'),
    cutJoker: card('C_JOKER', 'FIVE', 'HEARTS'),
    closedDeckRemaining: 40,
    activePlayerId: 'P2',
    turnPhase: 'AWAITING_DRAW',
    turnDeadline: null,
    isMyTurn: false,
    discardHistory: [card('C_OPEN_0', 'KING', 'CLUBS'), card('C_OPEN_1', 'ACE', 'SPADES')],
    dealNumber: 1,
    ...overrides,
  };
}

describe('DealAnimation dealer hand alignment', () => {
  it('anchors dealer stock and flight origins to the painted deck center percentage', () => {
    expect(HANDS_X).toBeCloseTo(0.4991, 4);
    expect(HANDS_Y).toBeCloseTo(0.3491, 4);
    expect(HANDS_LEFT_PCT).toBe('49.91%');
    expect(HANDS_TOP_PCT).toBe('34.91%');
  });

  it('recomputes flight vectors proportionally when stage resizes from portrait to simulated landscape', () => {
    const portraitCards = computeDealFlightVectors(
      395,
      204,
      [
        { id: 'self', dest: { x: 197.5, y: 163.2 } },
        { id: 'opp1', dest: { x: 40, y: 90 } },
      ],
      13,
    );

    const landscapeCards = computeDealFlightVectors(
      739,
      381,
      [
        { id: 'self', dest: { x: 369.5, y: 304.8 } },
        { id: 'opp1', dest: { x: 75, y: 168 } },
      ],
      13,
    );

    expect(portraitCards).toHaveLength(26);
    expect(landscapeCards).toHaveLength(26);
    expect(landscapeCards[0].key).toBe(portraitCards[0].key);
    expect(landscapeCards[0].delayMs).toBe(portraitCards[0].delayMs);

    const expectedOx = 739 * HANDS_X;
    const expectedOy = 381 * HANDS_Y;
    expect(landscapeCards[0].dx).toBeCloseTo(369.5 - expectedOx, 3);
    expect(landscapeCards[0].dy).toBeCloseTo(304.8 - expectedOy, 3);
    expect(landscapeCards[1].dx).toBeCloseTo(75 - expectedOx, 3);
    expect(landscapeCards[1].dy).toBeCloseTo(168 - expectedOy, 3);
  });

  it('preserves simulated landscape preference across private/tournament table transitions', () => {
    const store = useGameStore.getState();
    store.setSimulatedLandscape(true);
    store.toggleSimulatedFlipped();
    expect(useGameStore.getState().simulatedLandscape).toBe(true);
    expect(useGameStore.getState().simulatedFlipped).toBe(true);

    useGameStore.getState().switchTableSession('TBL_PRV_TEST_01');
    expect(useGameStore.getState().simulatedLandscape).toBe(true);
    expect(useGameStore.getState().simulatedFlipped).toBe(true);

    useGameStore.getState().switchTableSession('TBL_TRN_TEST_01');
    expect(useGameStore.getState().simulatedLandscape).toBe(true);

    useGameStore.getState().setSimulatedLandscape(false);
    expect(useGameStore.getState().simulatedLandscape).toBe(false);
    expect(useGameStore.getState().simulatedFlipped).toBe(false);
  });
});

describe('detectTurnCardTransition', () => {
  it('flies a face-down card from closed deck to opponent seat on closed draw', () => {
    const prev = makeView({ activePlayerId: 'P2', turnPhase: 'AWAITING_DRAW', closedDeckRemaining: 40 });
    const next = makeView({
      sequence: 11,
      activePlayerId: 'P2',
      turnPhase: 'AWAITING_DISCARD',
      closedDeckRemaining: 39,
    });

    const move = detectTurnCardTransition(prev, next);
    expect(move).not.toBeNull();
    expect(move?.kind).toBe('DRAW_CLOSED');
    expect(move?.isSelf).toBe(false);
    expect(move?.fromSelectors).toEqual(['#deck-closed']);
    expect(move?.toSelectors).toEqual(['#seat-P2 .opponent-card-fan', '#seat-P2']);
    expect(move?.faceUpCard).toBeNull();
  });

  it('treats deck recycle on empty closed pile draw as DRAW_CLOSED', () => {
    const topOpen = card('C_OPEN_5', 'QUEEN', 'DIAMONDS');
    const prev = makeView({
      activePlayerId: 'P2',
      turnPhase: 'AWAITING_DRAW',
      closedDeckRemaining: 0,
      topDiscard: topOpen,
      discardHistory: [
        card('C_OLD_1', 'TWO', 'CLUBS'),
        card('C_OLD_2', 'THREE', 'HEARTS'),
        topOpen,
      ],
    });
    const next = makeView({
      sequence: 11,
      activePlayerId: 'P2',
      turnPhase: 'AWAITING_DISCARD',
      closedDeckRemaining: 1,
      topDiscard: topOpen,
      discardHistory: [topOpen],
    });

    const move = detectTurnCardTransition(prev, next);
    expect(move?.kind).toBe('DRAW_CLOSED');
    expect(move?.faceUpCard).toBeNull();
  });

  it('flies the open face-up card from open pile to player seat on discard pile pick', () => {
    const openTop = card('C_OPEN_1', 'ACE', 'SPADES');
    const prevOpen = card('C_OPEN_0', 'KING', 'CLUBS');
    const prev = makeView({
      activePlayerId: 'P1',
      isMyTurn: true,
      turnPhase: 'AWAITING_DRAW',
      topDiscard: openTop,
      discardHistory: [prevOpen, openTop],
      closedDeckRemaining: 40,
    });
    const next = makeView({
      sequence: 11,
      activePlayerId: 'P1',
      isMyTurn: true,
      turnPhase: 'AWAITING_DISCARD',
      hand: [openTop],
      drawnCardInstanceId: 'C_OPEN_1',
      topDiscard: prevOpen,
      discardHistory: [prevOpen],
      closedDeckRemaining: 40,
    });

    const move = detectTurnCardTransition(prev, next);
    expect(move).not.toBeNull();
    expect(move?.kind).toBe('DRAW_OPEN');
    expect(move?.isSelf).toBe(true);
    expect(move?.fromSelectors).toEqual(['#pile-discard']);
    expect(move?.toSelectors).toEqual([
      '#card-C_OPEN_1',
      '.player-hand-tray .hand-group:last-of-type .hand-card-slot:last-child',
      '#seat-self',
    ]);
    expect(move?.faceUpCard?.instanceId).toBe('C_OPEN_1');
  });

  it('flies the discarded face-up card from active player seat to open pile on discard', () => {
    const oldOpen = card('C_OPEN_1', 'ACE', 'SPADES');
    const thrown = card('C_THROWN', 'JACK', 'HEARTS');
    const prev = makeView({
      activePlayerId: 'P2',
      turnPhase: 'AWAITING_DISCARD',
      topDiscard: oldOpen,
      discardHistory: [card('C_OPEN_0', 'KING', 'CLUBS'), oldOpen],
    });
    const next = makeView({
      sequence: 12,
      activePlayerId: 'P1',
      isMyTurn: true,
      turnPhase: 'AWAITING_DRAW',
      topDiscard: thrown,
      discardHistory: [card('C_OPEN_0', 'KING', 'CLUBS'), oldOpen, thrown],
    });

    const move = detectTurnCardTransition(prev, next);
    expect(move).not.toBeNull();
    expect(move?.kind).toBe('DISCARD');
    expect(move?.playerId).toBe('P2');
    expect(move?.isSelf).toBe(false);
    expect(move?.fromSelectors).toEqual(['#seat-P2 .opponent-card-fan', '#seat-P2']);
    expect(move?.toSelectors).toEqual(['#pile-discard']);
    expect(move?.faceUpCard?.instanceId).toBe('C_THROWN');
    expect(move?.prevTopDiscard?.instanceId).toBe('C_OPEN_1');
  });

  it('ignores non-discard transitions, dealing phase, and stale sequences', () => {
    const openTop = card('C_OPEN_1', 'ACE', 'SPADES');
    const prev = makeView({
      activePlayerId: 'P2',
      turnPhase: 'AWAITING_DISCARD',
      topDiscard: openTop,
      discardHistory: [openTop],
    });
    const dropNext = makeView({
      sequence: 11,
      activePlayerId: 'P1',
      turnPhase: 'AWAITING_DRAW',
      topDiscard: openTop,
      discardHistory: [openTop],
    });

    expect(detectTurnCardTransition(prev, dropNext)).toBeNull();
    expect(detectTurnCardTransition(prev, { ...dropNext, sequence: 10 })).toBeNull();
    expect(
      detectTurnCardTransition(
        makeView({ turnPhase: 'AWAITING_DRAW', closedDeckRemaining: 40 }),
        makeView({ sequence: 11, turnPhase: 'AWAITING_DISCARD', closedDeckRemaining: 39 }),
        true,
      ),
    ).toBeNull();
  });

  it('marks timeout auto-discards and originates self discard from the card element', () => {
    const oldOpen = card('C_OPEN_1', 'ACE', 'SPADES');
    const thrown = card('C_DRAWN', 'KING', 'SPADES');
    const prev = makeView({
      activePlayerId: 'P1',
      isMyTurn: true,
      turnPhase: 'AWAITING_DISCARD',
      topDiscard: oldOpen,
      discardHistory: [oldOpen],
      drawnCardInstanceId: 'C_DRAWN',
    });
    const next = makeView({
      sequence: 15,
      activePlayerId: 'P2',
      isMyTurn: false,
      turnPhase: 'AWAITING_DRAW',
      topDiscard: thrown,
      discardHistory: [oldOpen, thrown],
      lastDiscardAuto: true,
    });

    const move = detectTurnCardTransition(prev, next);
    expect(move).not.toBeNull();
    expect(move?.kind).toBe('DISCARD');
    expect(move?.isSelf).toBe(true);
    expect(move?.isAutoDiscard).toBe(true);
    expect(move?.fromSelectors).toEqual(['#card-C_DRAWN', '#seat-self']);
  });
});
