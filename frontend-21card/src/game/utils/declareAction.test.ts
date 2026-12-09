import { describe, expect, it, vi } from 'vitest';
import type { CardInstance, PlayerGameView, VisualCardGroup } from '../types/game';
import { executeDirectDeclare } from './declareAction';

function card(instanceId: string, rank: CardInstance['rank'], suit: CardInstance['suit'] = 'SPADES'): CardInstance {
  return {
    instanceId,
    suit,
    rank,
    deckIndex: 1,
    printedJoker: rank === 'JOKER',
  };
}

function makeView(overrides: Partial<PlayerGameView> = {}): PlayerGameView {
  return {
    tableId: 'TBL_1',
    gameId: 'GAME_1',
    viewerPlayerId: 'P1',
    gameStatus: 'IN_PROGRESS',
    sequence: 1,
    hand: [],
    opponents: [],
    topDiscard: null,
    cutJoker: null,
    closedDeckRemaining: 40,
    activePlayerId: 'P1',
    turnPhase: 'AWAITING_DISCARD',
    turnDeadline: null,
    isMyTurn: true,
    isDrawnFromDiscard: false,
    drawnCardInstanceId: null,
    ...overrides,
  };
}

describe('executeDirectDeclare', () => {
  it('immediately declares even when groups are invalid (no warning popup gate)', () => {
    const c1 = card('c1', 'TWO', 'SPADES');
    const c2 = card('c2', 'SIX', 'HEARTS');
    const finish = card('f1', 'NINE', 'CLUBS');
    const groups: VisualCardGroup[] = [
      { id: 'g1', cards: [c1, c2, finish], groupType: 'INVALID', deadwoodPoints: 17 },
    ];
    const clearSelection = vi.fn();
    const setErrorMessage = vi.fn();
    const declare = vi.fn();
    const playSound = vi.fn();

    const result = executeDirectDeclare({
      gameState: makeView(),
      groups,
      selectedCardIds: ['f1'],
      dealInProgress: false,
      clearSelection,
      setErrorMessage,
      declare,
      playSound,
    });

    expect(result.ok).toBe(true);
    expect(clearSelection).toHaveBeenCalledOnce();
    expect(setErrorMessage).toHaveBeenCalledWith(null);
    expect(playSound).toHaveBeenCalledWith('click');
    expect(declare).toHaveBeenCalledWith('f1', [{ cards: [c1, c2] }]);
  });

  it('drops groups whose only card was the finish card', () => {
    const c1 = card('c1', 'ACE', 'DIAMONDS');
    const finish = card('f1', 'KING', 'CLUBS');
    const groups: VisualCardGroup[] = [
      { id: 'g1', cards: [c1], groupType: 'INVALID', deadwoodPoints: 10 },
      { id: 'g2', cards: [finish], groupType: 'INVALID', deadwoodPoints: 10 },
    ];
    const declare = vi.fn();

    const result = executeDirectDeclare({
      gameState: makeView(),
      groups,
      selectedCardIds: ['f1'],
      dealInProgress: false,
      clearSelection: vi.fn(),
      setErrorMessage: vi.fn(),
      declare,
      playSound: vi.fn(),
    });

    expect(result.ok).toBe(true);
    expect(declare).toHaveBeenCalledWith('f1', [{ cards: [c1] }]);
  });

  it('blocks finishing with the card just picked from open discard pile', () => {
    const picked = card('open1', 'FOUR', 'HEARTS');
    const other = card('c2', 'SEVEN', 'SPADES');
    const setErrorMessage = vi.fn();
    const declare = vi.fn();
    const playSound = vi.fn();
    const scheduleErrorClear = vi.fn();

    const result = executeDirectDeclare({
      gameState: makeView({
        isDrawnFromDiscard: true,
        drawnCardInstanceId: 'open1',
      }),
      groups: [{ id: 'g1', cards: [picked, other], groupType: 'INVALID', deadwoodPoints: 11 }],
      selectedCardIds: ['open1'],
      dealInProgress: false,
      clearSelection: vi.fn(),
      setErrorMessage,
      declare,
      playSound,
      scheduleErrorClear,
    });

    expect(result).toEqual({
      ok: false,
      reason: 'PICKED_OPEN_CARD',
      errorMessage: 'Cannot show with the card you just picked from the open discard pile — pick another card to finish',
    });
    expect(declare).not.toHaveBeenCalled();
    expect(playSound).toHaveBeenCalledWith('error');
    expect(setErrorMessage).toHaveBeenCalledWith(
      'Cannot show with the card you just picked from the open discard pile — pick another card to finish'
    );
    expect(scheduleErrorClear).toHaveBeenCalledWith(
      'Cannot show with the card you just picked from the open discard pile — pick another card to finish',
      4000
    );
  });

  it('requires exactly 1 selected card and discard phase', () => {
    const declare = vi.fn();
    const setErrorMessage = vi.fn();
    const playSound = vi.fn();

    const noneSelected = executeDirectDeclare({
      gameState: makeView(),
      groups: [],
      selectedCardIds: [],
      dealInProgress: false,
      clearSelection: vi.fn(),
      setErrorMessage,
      declare,
      playSound,
    });

    expect(noneSelected.ok).toBe(false);
    expect(noneSelected.reason).toBe('SELECT_ONE_CARD');

    const drawPhase = executeDirectDeclare({
      gameState: makeView({ turnPhase: 'AWAITING_DRAW' }),
      groups: [],
      selectedCardIds: ['c1'],
      dealInProgress: false,
      clearSelection: vi.fn(),
      setErrorMessage,
      declare,
      playSound,
    });

    expect(drawPhase).toEqual({ ok: false, reason: 'NOT_READY' });
    expect(declare).not.toHaveBeenCalled();
  });
});
