import type { CardInstance, PlayerGameView, VisualCardGroup } from '../types/game';
import { useGameStore } from '../store/useGameStore';
import { socketClient } from '../websocket/GameSocketClient';
import { soundEngine } from '../audio/soundEngine';
import { isDiscardPhase } from './turnPhase';

export type DirectDeclareReason =
  | 'NOT_READY'
  | 'SELECT_ONE_CARD'
  | 'PICKED_OPEN_CARD';

export interface DirectDeclareResult {
  ok: boolean;
  reason?: DirectDeclareReason;
  errorMessage?: string;
}

export interface DirectDeclareDeps {
  gameState: PlayerGameView | null;
  groups: VisualCardGroup[];
  selectedCardIds: string[];
  dealInProgress: boolean;
  clearSelection: () => void;
  setErrorMessage: (msg: string | null) => void;
  declare: (finishCardId: string, remainingGroups: { cards: CardInstance[] }[]) => void;
  playSound: (sound: 'click' | 'error') => void;
  scheduleErrorClear?: (expectedMsg: string, ms: number) => void;
}

/**
 * Sends a declare command immediately without opening a warning confirmation popup.
 * The server evaluates hand validity and settles either a valid win or wrong-declare penalty.
 */
export function executeDirectDeclare({
  gameState,
  groups,
  selectedCardIds,
  dealInProgress,
  clearSelection,
  setErrorMessage,
  declare,
  playSound,
  scheduleErrorClear,
}: DirectDeclareDeps): DirectDeclareResult {
  if (!gameState || gameState.gameStatus !== 'IN_PROGRESS' || dealInProgress) {
    return { ok: false, reason: 'NOT_READY' };
  }
  if (
    gameState.viewerDropped ||
    gameState.viewerStatus === 'DROPPED' ||
    gameState.viewerStatus === 'ELIMINATED'
  ) {
    return { ok: false, reason: 'NOT_READY' };
  }
  if (!isDiscardPhase(gameState.isMyTurn, gameState.turnPhase)) {
    playSound('error');
    return { ok: false, reason: 'NOT_READY' };
  }
  if (selectedCardIds.length !== 1) {
    const msg = 'Select exactly 1 card to finish & declare';
    playSound('error');
    setErrorMessage(msg);
    scheduleErrorClear?.(msg, 3500);
    return { ok: false, reason: 'SELECT_ONE_CARD', errorMessage: msg };
  }

  const finishCardId = selectedCardIds[0];
  if (
    gameState.isDrawnFromDiscard &&
    gameState.drawnCardInstanceId &&
    finishCardId === gameState.drawnCardInstanceId
  ) {
    const msg = 'Cannot show with the card you just picked from the open discard pile — pick another card to finish';
    playSound('error');
    setErrorMessage(msg);
    scheduleErrorClear?.(msg, 4000);
    return { ok: false, reason: 'PICKED_OPEN_CARD', errorMessage: msg };
  }

  const remainingGroups = groups
    .map((g) => ({
      cards: g.cards.filter((c) => c.instanceId !== finishCardId),
    }))
    .filter((g) => g.cards.length > 0);

  setErrorMessage(null);
  clearSelection();
  playSound('click');
  declare(finishCardId, remainingGroups);
  return { ok: true };
}

export function triggerDirectDeclare(): DirectDeclareResult {
  const state = useGameStore.getState();
  return executeDirectDeclare({
    gameState: state.gameState,
    groups: state.groups,
    selectedCardIds: state.selectedCardIds,
    dealInProgress: state.dealInProgress,
    clearSelection: state.clearSelection,
    setErrorMessage: state.setErrorMessage,
    declare: (finishCardId, remainingGroups) => socketClient.declare(finishCardId, remainingGroups),
    playSound: (sound) => soundEngine.play(sound),
    scheduleErrorClear: (expectedMsg, ms) => {
      if (typeof window !== 'undefined') {
        window.setTimeout(() => {
          if (useGameStore.getState().errorMessage === expectedMsg) {
            useGameStore.getState().setErrorMessage(null);
          }
        }, ms);
      }
    },
  });
}
