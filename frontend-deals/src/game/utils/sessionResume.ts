import { getApiBaseUrl } from './apiConfig';
import { authFetch, getAuthenticatedPlayerId } from './authClient';
import type { VisualCardGroup } from '../types/game';

const KEYS = {
  playerId: 'rummy_player_id',
  activeTable: 'rummy_active_table',
  displayName: 'rummy_display_name',
  lastConfig: 'rummy_last_game_config',
  cardGroups: 'rummy_card_groups',
} as const;

export interface PersistedCardGroupData {
  tableId: string;
  gameId?: string;
  dealNumber?: number;
  groups: VisualCardGroup[];
  isSorted?: boolean;
  savedAt: number;
}

function storageGet(key: string): string | null {
  try {
    return sessionStorage.getItem(key) ?? localStorage.getItem(key);
  } catch {
    return null;
  }
}

function getTabPlayerId(): string | null {
  try {
    return getAuthenticatedPlayerId() ?? sessionStorage.getItem(KEYS.playerId);
  } catch {
    return getAuthenticatedPlayerId();
  }
}

function scopedActiveTableKey(playerId: string): string {
  return `${KEYS.activeTable}:${playerId}`;
}

function storageSet(key: string, value: string, playerId?: string | null): void {
  try {
    sessionStorage.setItem(key, value);
    const pid = playerId ?? getTabPlayerId();
    const localPid = localStorage.getItem(KEYS.playerId);
    if (!pid || !localPid || localPid === pid) {
      localStorage.setItem(key, value);
    }
  } catch {
    // ignore
  }
}

function storageRemove(key: string, playerId?: string | null): void {
  try {
    sessionStorage.removeItem(key);
    const pid = playerId ?? getTabPlayerId();
    const localPid = localStorage.getItem(KEYS.playerId);
    if (!pid || !localPid || localPid === pid) {
      localStorage.removeItem(key);
    }
  } catch {
    // ignore
  }
}

export function getOrCreatePlayerId(): string {
  const fromToken = getAuthenticatedPlayerId();
  if (fromToken) return fromToken;
  try {
    const fromSession = sessionStorage.getItem(KEYS.playerId);
    if (fromSession) return fromSession;
    const fromLocal = localStorage.getItem(KEYS.playerId);
    if (fromLocal) {
      sessionStorage.setItem(KEYS.playerId, fromLocal);
      return fromLocal;
    }
  } catch {
    // ignore
  }
  const newId = 'PLAYER_' + Math.floor(1000 + Math.random() * 9000);
  storageSet(KEYS.playerId, newId, newId);
  return newId;
}

export function persistActiveSession(opts: {
  tableId: string;
  playerId: string;
  displayName: string;
  lastGameConfig?: { rulesetId: string; entryFee: number; maxPlayers: number } | null;
}): void {
  try {
    sessionStorage.setItem(KEYS.playerId, opts.playerId);
    sessionStorage.setItem(KEYS.activeTable, opts.tableId);
    sessionStorage.setItem(scopedActiveTableKey(opts.playerId), opts.tableId);
    sessionStorage.setItem(KEYS.displayName, opts.displayName);
    localStorage.setItem(scopedActiveTableKey(opts.playerId), opts.tableId);
    const localPid = localStorage.getItem(KEYS.playerId);
    if (!localPid || localPid === opts.playerId) {
      localStorage.setItem(KEYS.playerId, opts.playerId);
      localStorage.setItem(KEYS.activeTable, opts.tableId);
      localStorage.setItem(KEYS.displayName, opts.displayName);
    }
  } catch {
    // ignore
  }
  if (opts.lastGameConfig) {
    storageSet(KEYS.lastConfig, JSON.stringify(opts.lastGameConfig), opts.playerId);
  }
}

export function clearActiveSessionLocal(): void {
  const pid = getTabPlayerId();
  storageRemove(KEYS.activeTable, pid);
  if (pid) {
    try {
      sessionStorage.removeItem(scopedActiveTableKey(pid));
      localStorage.removeItem(scopedActiveTableKey(pid));
    } catch {
      // ignore
    }
  }
  clearPersistedCardGroups();
}

export function persistCardGroups(
  tableId: string,
  gameId: string | undefined,
  groups: VisualCardGroup[],
  isSorted?: boolean,
  dealNumber?: number
): void {
  if (!tableId || !groups || groups.length === 0) return;
  const data: PersistedCardGroupData = {
    tableId,
    gameId,
    dealNumber,
    groups,
    isSorted: isSorted ?? (groups.length > 1),
    savedAt: Date.now(),
  };
  storageSet(KEYS.cardGroups, JSON.stringify(data));
}

export function readPersistedCardGroups(
  expectedTableId?: string,
  expectedGameId?: string,
  expectedDealNumber?: number
): VisualCardGroup[] | null {
  const raw = storageGet(KEYS.cardGroups);
  if (!raw) return null;
  try {
    const data = JSON.parse(raw) as PersistedCardGroupData;
    if (!data || !Array.isArray(data.groups) || data.groups.length === 0) {
      return null;
    }
    if (expectedTableId && data.tableId && data.tableId !== expectedTableId) {
      return null;
    }
    if (expectedGameId && data.gameId && data.gameId !== expectedGameId) {
      return null;
    }
    if (expectedDealNumber != null && data.dealNumber != null && data.dealNumber !== expectedDealNumber) {
      return null;
    }
    // Safeguard: discard data older than 2 hours
    if (data.savedAt && Date.now() - data.savedAt > 2 * 60 * 60 * 1000) {
      storageRemove(KEYS.cardGroups);
      return null;
    }
    return data.groups;
  } catch {
    return null;
  }
}

export function clearPersistedCardGroups(): void {
  storageRemove(KEYS.cardGroups);
}

export function readPersistedDisplayName(): string | null {
  return storageGet(KEYS.displayName);
}

export function readPersistedActiveTable(): string | null {
  try {
    const fromSession = sessionStorage.getItem(KEYS.activeTable);
    if (fromSession) return fromSession;
    const pid = getTabPlayerId();
    if (pid) {
      const scoped = localStorage.getItem(scopedActiveTableKey(pid));
      if (scoped) return scoped;
      const localPid = localStorage.getItem(KEYS.playerId);
      return localPid && localPid !== pid ? null : localStorage.getItem(KEYS.activeTable);
    }
    return localStorage.getItem(KEYS.activeTable);
  } catch {
    return null;
  }
}

export function readPersistedLastConfig(): {
  rulesetId: string;
  entryFee: number;
  maxPlayers: number;
} | null {
  const raw = storageGet(KEYS.lastConfig);
  if (!raw) return null;
  try {
    return JSON.parse(raw) as { rulesetId: string; entryFee: number; maxPlayers: number };
  } catch {
    return null;
  }
}

export interface ActiveSessionResponse {
  active: boolean;
  tableId?: string;
  serverInstanceId?: string;
  gameStatus?: string;
  playerStatus?: string;
  displayName?: string;
  gameId?: string;
}

/**
 * Ask backend if this player still has a resumable in-progress table.
 * Returns null on network/timeout so the caller can fall back to localStorage.
 */
export async function fetchActiveSession(
  playerId: string
): Promise<ActiveSessionResponse | null> {
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 2500);
  try {
    const res = await authFetch(
      `${getApiBaseUrl()}/api/session/active?playerId=${encodeURIComponent(playerId)}&rulesets=${encodeURIComponent('DEALS_RUMMY,DEALS_2,DEALS_3')}`,
      { signal: controller.signal }
    );
    if (!res.ok) return null;
    return (await res.json()) as ActiveSessionResponse;
  } catch {
    return null;
  } finally {
    window.clearTimeout(timer);
  }
}

export async function clearActiveSessionRemote(playerId: string): Promise<void> {
  try {
    await authFetch(`${getApiBaseUrl()}/api/session/clear`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ playerId }),
    });
  } catch {
    // offline leave — local clear still applies
  }
}
