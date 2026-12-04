import { useGameStore } from '../store/useGameStore';
import { socketClient } from '../websocket/GameSocketClient';
import { getApiBaseUrl } from './apiConfig';
import { authFetch } from './authClient';
import { preloadTableShell } from './preloadTableShell';
import { soundEngine } from '../audio/soundEngine';

export interface QuickMatchOptions {
  mode: 'change-table' | 'play-again';
  rulesetId: string;
  entryFee: number;
  maxPlayers: number;
  /** True when leaving a finished or sitting-out table first before joining the next table. */
  leaveFirst?: boolean;
  /** When true, retries wallet balance briefly so an in-flight settlement refund/win has time to credit. */
  waitForSettlement?: boolean;
}

export type QuickMatchResult =
  | { ok: true; tableId: string }
  | { ok: false; reason: 'busy' | 'cancelled' | 'insufficient-balance' | 'error'; message?: string };

const isTwoPlayerOnly = (rulesetId: string) => {
  const r = rulesetId.toUpperCase();
  return r === 'DEALS_2' || r === 'DEALS_RUMMY';
};

let quickMatchInFlight = false;
let activeCancelRequested = false;

export function cancelQuickMatch(): void {
  activeCancelRequested = true;
}

export function isQuickMatchInFlight(): boolean {
  return quickMatchInFlight;
}

async function fetchLiveWalletBalance(playerId: string): Promise<number | null> {
  try {
    const res = await authFetch(`${getApiBaseUrl()}/api/wallet/balance?playerId=${encodeURIComponent(playerId)}`);
    if (!res.ok) return null;
    const data = await res.json();
    if (data && data.balance != null) {
      const fresh = Number(data.balance);
      if (Number.isFinite(fresh)) {
        useGameStore.getState().setWalletBalance(fresh);
        return fresh;
      }
    }
  } catch {
    // Fallback to cached store balance if request transiently fails
  }
  return useGameStore.getState().walletBalance;
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => window.setTimeout(resolve, ms));
}

/**
 * Transitions directly from the current table or score window into a fast-matched table
 * without returning to the lobby screen, gating first on live wallet balance.
 */
export async function startQuickMatchFromTable(options: QuickMatchOptions): Promise<QuickMatchResult> {
  if (quickMatchInFlight) {
    return { ok: false, reason: 'busy' };
  }
  quickMatchInFlight = true;
  activeCancelRequested = false;

  const store = useGameStore.getState();
  const { playerId, displayName, avatarId } = store;
  const rulesetId = options.rulesetId || store.lastGameConfig?.rulesetId || 'POINTS_13';
  const entryFee = Math.max(0, Number(options.entryFee) || 0);
  const rawMax = Math.max(2, Number(options.maxPlayers) || 2);
  const normalizedMaxPlayers = rawMax >= 5 && !isTwoPlayerOnly(rulesetId) ? 6 : 2;
  const contextLabel = options.mode === 'change-table' ? 'switch to a new table' : 'start the next game';
  let leftOldTable = false;

  try {
    let balance = await fetchLiveWalletBalance(playerId);
    if (entryFee > 0 && balance !== null && balance < entryFee && options.waitForSettlement) {
      for (let retry = 0; retry < 2; retry++) {
        await sleep(350);
        if (activeCancelRequested) {
          return { ok: false, reason: 'cancelled' };
        }
        balance = await fetchLiveWalletBalance(playerId);
        if (balance !== null && balance >= entryFee) break;
      }
    }

    if (activeCancelRequested) {
      return { ok: false, reason: 'cancelled' };
    }

    if (entryFee > 0 && balance !== null && balance < entryFee) {
      useGameStore.getState().setInsufficientBalanceInfo({
        requiredAmount: entryFee,
        currentBalance: balance,
        contextLabel,
      });
      return { ok: false, reason: 'insufficient-balance' };
    }

    useGameStore.getState().setLastGameConfig({
      rulesetId,
      entryFee,
      maxPlayers: normalizedMaxPlayers,
    });
    useGameStore.getState().clearSelection();
    useGameStore.getState().setTableTransitionMessage(
      options.mode === 'change-table' ? 'Changing table…' : 'Starting next game…',
    );
    preloadTableShell(rulesetId);
    soundEngine.play('match');

    if (options.leaveFirst) {
      await socketClient.leaveTableOnly();
      leftOldTable = true;
    }

    if (activeCancelRequested) {
      if (leftOldTable) {
        useGameStore.getState().setTableTransitionMessage(null);
        await socketClient.leaveTableAndDisconnect();
      }
      return { ok: false, reason: 'cancelled' };
    }

    const joinBody = JSON.stringify({
      playerId,
      playerName: (displayName || 'Player').trim() || 'Player',
      avatarId,
      rulesetId,
      stakeTier: entryFee,
      maxPlayers: normalizedMaxPlayers,
      allowAiFallback: true,
      fastMatch: true,
    });

    let res: Response | null = null;
    for (let attempt = 0; attempt < 3; attempt++) {
      res = await authFetch(`${getApiBaseUrl()}/api/matchmaking/join`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: joinBody,
      });
      if (res.status !== 503 || activeCancelRequested) break;
      await sleep(1200 * (attempt + 1));
    }

    if (!res) {
      throw new Error('Could not reach matchmaking server');
    }

    if (!res.ok) {
      const errData = await res.json().catch(() => ({}));
      if (errData.error === 'INSUFFICIENT_BALANCE') {
        const reqAmt = typeof errData.requiredStake === 'number' ? errData.requiredStake : entryFee;
        const curBal = typeof errData.currentBalance === 'number' ? errData.currentBalance : balance;
        useGameStore.getState().setInsufficientBalanceInfo({
          requiredAmount: reqAmt,
          currentBalance: curBal,
          contextLabel,
        });
        useGameStore.getState().setTableTransitionMessage(null);
        if (leftOldTable) {
          // Leave cleanly to lobby with insufficientBalanceInfo intact if old table was already exited
          useGameStore.getState().leaveTable();
        }
        return { ok: false, reason: 'insufficient-balance' };
      }
      throw new Error(errData.message || 'Could not start next table');
    }

    const data = await res.json();
    const enterTable = (matchedTableId: string, matchedServerId?: string) => {
      if (matchedServerId) {
        try {
          sessionStorage.setItem('rummy_matched_server', matchedServerId);
        } catch {
          // ignore
        }
      }
      soundEngine.play('deal');
      useGameStore.getState().switchTableSession(matchedTableId);
      socketClient.joinNextTournamentTable();
    };

    if (data.status === 'MATCHED' && data.matchedTableId) {
      enterTable(data.matchedTableId, data.matchedServerId);
      return { ok: true, tableId: data.matchedTableId };
    }

    // Fallback poll if matchmaking ticket is briefly queued for live opponents
    const ticketId: string | undefined = data.ticketId;
    if (!ticketId) {
      throw new Error('Matchmaking did not return a ticket or table');
    }

    for (let i = 0; i < 90; i++) {
      await sleep(500);
      if (activeCancelRequested) {
        await authFetch(`${getApiBaseUrl()}/api/matchmaking/cancel/${ticketId}`, { method: 'POST' }).catch(() => {});
        useGameStore.getState().setTableTransitionMessage(null);
        if (leftOldTable) {
          useGameStore.getState().leaveTable();
        }
        return { ok: false, reason: 'cancelled' };
      }
      const pollRes = await authFetch(`${getApiBaseUrl()}/api/matchmaking/ticket/${ticketId}`);
      if (!pollRes.ok) continue;
      const ticketData = await pollRes.json();
      if (ticketData.status === 'MATCHED' && ticketData.matchedTableId) {
        enterTable(ticketData.matchedTableId, ticketData.matchedServerId);
        return { ok: true, tableId: ticketData.matchedTableId };
      }
      if (ticketData.status === 'CANCELLED' || ticketData.status === 'EXPIRED') {
        throw new Error(ticketData.status === 'EXPIRED' ? 'No opponents found. Please try again.' : 'Matchmaking cancelled.');
      }
    }

    throw new Error('Timed out finding next table. Returning to lobby.');
  } catch (err: unknown) {
    const message = err instanceof Error ? err.message : 'Could not join next table.';
    useGameStore.getState().setTableTransitionMessage(null);
    useGameStore.getState().setErrorMessage(message);
    if (leftOldTable && !useGameStore.getState().gameState) {
      useGameStore.getState().leaveTable();
    }
    return { ok: false, reason: 'error', message };
  } finally {
    quickMatchInFlight = false;
  }
}
