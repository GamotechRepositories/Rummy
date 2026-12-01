import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import type { PlayerGameView } from '../types/game';

class MockStorage implements Storage {
  private store: Record<string, string> = {};
  get length() {
    return Object.keys(this.store).length;
  }
  clear() {
    this.store = {};
  }
  getItem(key: string) {
    return this.store[key] ?? null;
  }
  setItem(key: string, value: string) {
    this.store[key] = String(value);
  }
  removeItem(key: string) {
    delete this.store[key];
  }
  key(index: number) {
    return Object.keys(this.store)[index] ?? null;
  }
}

if (typeof globalThis.localStorage === 'undefined') {
  (globalThis as unknown as { localStorage: Storage }).localStorage = new MockStorage();
}
if (typeof globalThis.sessionStorage === 'undefined') {
  (globalThis as unknown as { sessionStorage: Storage }).sessionStorage = new MockStorage();
}
if (typeof globalThis.window === 'undefined') {
  (globalThis as unknown as { window: typeof globalThis }).window = globalThis;
}
if (typeof (globalThis.window as unknown as { location?: unknown }).location === 'undefined') {
  (globalThis.window as unknown as { location: { protocol: string; hostname: string; origin: string; search: string } }).location = {
    protocol: 'http:',
    hostname: 'localhost',
    origin: 'http://localhost:5173',
    search: '',
  };
}
if (typeof globalThis.WebSocket === 'undefined') {
  (globalThis as unknown as { WebSocket: { OPEN: number; CONNECTING: number; CLOSING: number; CLOSED: number } }).WebSocket = {
    CONNECTING: 0,
    OPEN: 1,
    CLOSING: 2,
    CLOSED: 3,
  };
}

const { useGameStore } = await import('./useGameStore');
const { socketClient } = await import('../websocket/GameSocketClient');

const completedRound1View: PlayerGameView = {
  tableId: 'TBL_TRN_TRN-MULTI_R1_1',
  gameId: 'GAME_R1',
  viewerPlayerId: 'P1',
  gameStatus: 'COMPLETED',
  winnerId: 'P1',
  tournamentWinnerId: 'P1',
  rulesetId: 'POINTS_13',
  dealNumber: 1,
  sequence: 12,
  hand: [],
  opponents: [],
  topDiscard: null,
  cutJoker: null,
  closedDeckRemaining: 10,
  activePlayerId: null,
  turnPhase: 'COMPLETED',
  turnDeadline: null,
  isMyTurn: false,
};

describe('Tournament multi-round store & socket transition', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    socketClient.disconnect();
    useGameStore.getState().leaveTable();
    useGameStore.getState().setSession('TBL_TRN_TRN-MULTI_R1_1', 'P1', 'Tester');
    useGameStore.getState().setHasJoinedTable(true);
    useGameStore.getState().updateGameState(completedRound1View);
    useGameStore.getState().setGameSettlement({
      gameId: 'GAME_R1',
      tableId: 'TBL_TRN_TRN-MULTI_R1_1',
      rulesetId: 'POINTS_13',
      winnerPlayerId: 'P1',
      stakeTier: 0,
      totalGrossPot: 0,
      platformRakeRate: 0,
      platformRakeAmount: 0,
      netWinnerPrize: 0,
      playerDetails: {},
    });
  });

  afterEach(() => {
    socketClient.disconnect();
    vi.restoreAllMocks();
  });

  it('clears stale round state across R1 -> R2 -> R3 -> R4 transitions', () => {
    for (const round of [2, 3, 4]) {
      const nextTableId = `TBL_TRN_TRN-MULTI_R${round}_1`;
      useGameStore.getState().switchTableSession(nextTableId);

      const state = useGameStore.getState();
      expect(state.tableId).toBe(nextTableId);
      expect(state.hasJoinedTable).toBe(true);
      expect(state.resumePending).toBe(true);
      expect(state.pendingFreshDealTableId).toBe(nextTableId);
      expect(state.gameState).toBeNull();
      expect(state.gameSettlement).toBeNull();

      useGameStore.getState().updateGameState({
        ...completedRound1View,
        tableId: nextTableId,
        gameId: `GAME_R${round}`,
        gameStatus: 'IN_PROGRESS',
        dealElapsedMs: 25,
        dealDurationMs: 3740,
      });
      expect(useGameStore.getState().dealViewReceivedAtMs).not.toBeNull();
    }
    useGameStore.getState().leaveTable();
    expect(useGameStore.getState().pendingFreshDealTableId).toBeNull();
    expect(useGameStore.getState().dealViewReceivedAtMs).toBeNull();
  });

  it('reconnects WebSocket when disconnected or sends JOIN_TABLE when OPEN', () => {
    useGameStore.getState().switchTableSession('TBL_TRN_TRN-MULTI_R2_1');

    const connectSpy = vi.spyOn(socketClient, 'connect').mockImplementation(() => {});
    const joinSpy = vi.spyOn(socketClient, 'joinTable').mockImplementation(() => {});

    socketClient.joinNextTournamentTable();
    expect(connectSpy).toHaveBeenCalledTimes(1);
    expect(joinSpy).not.toHaveBeenCalled();

    connectSpy.mockRestore();
    joinSpy.mockRestore();

    const sentFrames: string[] = [];
    (socketClient as unknown as { ws: { readyState: number; send: (msg: string) => void; close: () => void } }).ws = {
      readyState: WebSocket.OPEN,
      send: (msg: string) => sentFrames.push(msg),
      close: () => {},
    };

    socketClient.joinNextTournamentTable();
    expect(sentFrames).toHaveLength(1);
    const parsed = JSON.parse(sentFrames[0]);
    expect(parsed.type).toBe('JOIN_TABLE');
    expect(parsed.tableId).toBe('TBL_TRN_TRN-MULTI_R2_1');
  });
});
