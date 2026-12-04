import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';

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

const { useGameStore } = await import('../store/useGameStore');
const { socketClient } = await import('../websocket/GameSocketClient');
const { startQuickMatchFromTable } = await import('./quickMatch');

describe('startQuickMatchFromTable', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    useGameStore.getState().leaveTable();
    useGameStore.getState().setInsufficientBalanceInfo(null);
    useGameStore.getState().setSession('TBL_OLD_1', 'P1', 'Tester');
    useGameStore.getState().setHasJoinedTable(true);
    useGameStore.getState().setWalletBalance(100);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('blocks table transition and sets insufficientBalanceInfo when wallet balance is below stake', async () => {
    const leaveSpy = vi.spyOn(socketClient, 'leaveTableOnly').mockResolvedValue();
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ balance: 4 }), { status: 200 }),
    );

    const res = await startQuickMatchFromTable({
      mode: 'play-again',
      leaveFirst: true,
      rulesetId: 'POINTS_13',
      entryFee: 8,
      maxPlayers: 6,
      waitForSettlement: false,
    });

    expect(res.ok).toBe(false);
    if (!res.ok) {
      expect(res.reason).toBe('insufficient-balance');
    }
    expect(leaveSpy).not.toHaveBeenCalled();
    expect(useGameStore.getState().insufficientBalanceInfo).toMatchObject({
      requiredAmount: 8,
      currentBalance: 4,
    });
    expect(useGameStore.getState().hasJoinedTable).toBe(true);
  });

  it('leaves old table cleanly and fast-matches into new table without returning to lobby', async () => {
    const leaveSpy = vi.spyOn(socketClient, 'leaveTableOnly').mockResolvedValue();
    const joinSpy = vi.spyOn(socketClient, 'joinNextTournamentTable').mockImplementation(() => {});

    let capturedJoinBody: Record<string, unknown> | null = null;
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input);
      if (url.includes('/api/wallet/balance')) {
        return new Response(JSON.stringify({ balance: 250 }), { status: 200 });
      }
      if (url.includes('/api/matchmaking/join')) {
        capturedJoinBody = JSON.parse(String(init?.body ?? '{}'));
        return new Response(
          JSON.stringify({
            status: 'MATCHED',
            matchedTableId: 'TBL_MM_FAST99',
            matchedServerId: 'node-1',
          }),
          { status: 200 },
        );
      }
      return new Response('{}', { status: 404 });
    });

    const res = await startQuickMatchFromTable({
      mode: 'change-table',
      leaveFirst: true,
      rulesetId: 'POINTS_13',
      entryFee: 8,
      maxPlayers: 6,
    });

    expect(res).toEqual({ ok: true, tableId: 'TBL_MM_FAST99' });
    expect(leaveSpy).toHaveBeenCalledTimes(1);
    expect(capturedJoinBody).toMatchObject({
      rulesetId: 'POINTS_13',
      stakeTier: 8,
      maxPlayers: 6,
      fastMatch: true,
    });
    expect(useGameStore.getState().tableId).toBe('TBL_MM_FAST99');
    expect(useGameStore.getState().hasJoinedTable).toBe(true);
    expect(useGameStore.getState().pendingFreshDealTableId).toBe('TBL_MM_FAST99');
    expect(joinSpy).toHaveBeenCalledTimes(1);
  });
});
