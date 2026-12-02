import React, { useState, useEffect, useCallback, useRef } from 'react';
import { ArrowLeft, Copy, Check, DoorOpen, Minus, Plus, KeyRound, X, Trophy, Sparkles } from 'lucide-react';
import { useGameStore } from '../store/useGameStore';
import { authFetch } from '../utils/authClient';
import { getApiBaseUrl } from '../utils/apiConfig';
import { socketClient } from '../websocket/GameSocketClient';
import { soundEngine } from '../audio/soundEngine';
import { tryLockLandscape } from '../hooks/useRequiresLandscape';
import { InsufficientBalanceModal, type InsufficientBalanceInfo } from './InsufficientBalanceModal';

interface RoomPlayer {
  playerId: string;
  displayName: string;
  seat: number;
  debitedAmount: number;
  ready?: boolean;
  returnedToLobby?: boolean;
}

interface PrivateRoomData {
  roomCode: string;
  tableId: string;
  hostPlayerId: string;
  hostDisplayName: string;
  rulesetId: string;
  maxPlayers: number;
  stakeTier: number;
  status: 'WAITING' | 'RUNNING' | 'COMPLETED' | 'CANCELLED' | 'EXPIRED';
  matchNumber?: number;
  allReady?: boolean;
  matchSettling?: boolean;
  isHost: boolean;
  players: RoomPlayer[];
  expiresAt?: string;
  winnerDisplayName?: string;
  winnerPayoutRs?: number;
  lastMatchNumber?: number | null;
  lastWinnerDisplayName?: string | null;
  lastWinnerPayoutRs?: number;
  createdAt?: string;
}

const VARIANTS = [
  { id: 'POOL_101', label: 'Pool 101', stakes: [0, 10, 25, 50, 100, 250] },
  { id: 'POOL_201', label: 'Pool 201', stakes: [0, 10, 25, 50, 100, 250] },
] as const;

const ALLOWED_RULESETS = new Set<string>(VARIANTS.map((v) => v.id));

const VARIANT_LABEL: Record<string, string> = {
  POINTS_13: 'Points Rummy',
  POOL_101: 'Pool 101',
  POOL_201: 'Pool 201',
  DEALS_2: '2 Deals',
  DEALS_3: '3 Deals',
  RUMMY_21: '21-Card Rummy',
};

export const PrivateRoomLobby: React.FC<{
  playerId?: string;
  activeRoomCode: string | null;
  onSelectRoomCode: (code: string | null) => void;
}> = ({ playerId: propPlayerId, activeRoomCode, onSelectRoomCode }) => {
  const storePlayerId = useGameStore((s) => s.playerId);
  const displayName = useGameStore((s) => s.displayName);
  const switchTableSession = useGameStore((s) => s.switchTableSession);
  const setWalletBalance = useGameStore((s) => s.setWalletBalance);

  const playerId = propPlayerId || storePlayerId || '';
  const enteredTableRef = useRef<string | null>(null);
  const returnedMatchRef = useRef<string | null>(null);

  const [mode, setMode] = useState<'CREATE' | 'JOIN'>('CREATE');
  const [rulesetId, setRulesetId] = useState<string>('POOL_101');
  const [maxPlayers, setMaxPlayers] = useState<number>(6);
  const [stakeTier, setStakeTier] = useState<number>(25);
  const [joinCode, setJoinCode] = useState('');

  const [room, setRoom] = useState<PrivateRoomData | null>(null);
  const [myRooms, setMyRooms] = useState<PrivateRoomData[]>([]);
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [busy, setBusy] = useState(false);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [insufficientBalance, setInsufficientBalance] = useState<InsufficientBalanceInfo | null>(null);

  const activeVariant = VARIANTS.find((v) => v.id === rulesetId) || VARIANTS[0];
  const isTwoPlayerOnly = rulesetId === 'DEALS_2';

  const notifyErr = (msg: string) => {
    setError(msg);
    setTimeout(() => setError(null), 4500);
  };

  const refreshWallet = useCallback(async () => {
    if (!playerId) return;
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/wallet/balance?playerId=${encodeURIComponent(playerId)}`);
      if (res.ok) {
        const data = await res.json();
        if (typeof data.balance === 'number') setWalletBalance(data.balance);
      }
    } catch { /* ignore */ }
  }, [playerId, setWalletBalance]);

  const enterAssignedTable = useCallback((tableId: string) => {
    if (!playerId || enteredTableRef.current === tableId) return;
    enteredTableRef.current = tableId;
    soundEngine.play('deal');
    switchTableSession(tableId);
    socketClient.joinNextTournamentTable();
  }, [playerId, switchTableSession]);

  useEffect(() => {
    if (!activeRoomCode) return;
    const id = setInterval(() => setNowMs(Date.now()), 1000);
    return () => clearInterval(id);
  }, [activeRoomCode]);

  const fetchMyRooms = useCallback(async () => {
    if (!playerId) return;
    try {
      const rulesetsParam = encodeURIComponent(VARIANTS.map((v) => v.id).join(','));
      const res = await authFetch(`${getApiBaseUrl()}/api/rooms/my?playerId=${encodeURIComponent(playerId)}&rulesets=${rulesetsParam}`);
      if (res.ok) {
        const data = await res.json();
        const list: PrivateRoomData[] = (data.rooms || []).filter((r: PrivateRoomData) =>
          ALLOWED_RULESETS.has(r.rulesetId)
        );
        setMyRooms(list.filter((r) => r.status === 'WAITING' || r.status === 'RUNNING').slice(0, 4));
      }
    } catch { /* ignore */ }
  }, [playerId]);

  useEffect(() => {
    if (!activeRoomCode) fetchMyRooms();
  }, [activeRoomCode, fetchMyRooms]);

  // Poll active room while waiting
  useEffect(() => {
    if (!activeRoomCode) return;
    let cancelled = false;
    const poll = async () => {
      try {
        const res = await authFetch(
          `${getApiBaseUrl()}/api/rooms/${encodeURIComponent(activeRoomCode)}?playerId=${encodeURIComponent(playerId)}`
        );
        if (!res.ok) return;
        const data = await res.json();
        if (cancelled) return;
        const r: PrivateRoomData | undefined = data.room;
        if (!r) return;
        setRoom(r);
        if (r.status === 'WAITING') {
          enteredTableRef.current = null;
          const me = r.players.find((p) => p.playerId === playerId);
          const returnKey = `${r.roomCode}:${r.matchNumber ?? 1}`;
          if (me && me.returnedToLobby === false && returnedMatchRef.current !== returnKey) {
            returnedMatchRef.current = returnKey;
            try {
              const retRes = await authFetch(
                `${getApiBaseUrl()}/api/rooms/${encodeURIComponent(r.roomCode)}/return`,
                {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ playerId }),
                }
              );
              if (retRes.ok && !cancelled) {
                const retData = await retRes.json();
                if (retData.room) setRoom(retData.room);
              }
            } catch { /* retry next poll */ }
          }
        } else if (r.status === 'RUNNING' && !r.matchSettling && r.tableId) {
          enterAssignedTable(r.tableId);
        } else if (r.status === 'CANCELLED' || r.status === 'EXPIRED') {
          enteredTableRef.current = null;
          await refreshWallet();
          onSelectRoomCode(null);
          setRoom(null);
          notifyErr(`Room ${r.roomCode} was ${r.status.toLowerCase()}. Any pending match stake has been refunded.`);
        }
      } catch { /* ignore */ }
    };
    poll();
    const onVisible = () => {
      if (document.visibilityState === 'visible') void poll();
    };
    const id = setInterval(() => {
      if (!document.hidden) void poll();
    }, 1000);
    window.addEventListener('focus', onVisible);
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      cancelled = true;
      clearInterval(id);
      window.removeEventListener('focus', onVisible);
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [activeRoomCode, playerId, enterAssignedTable, onSelectRoomCode, refreshWallet]);

  const handleSelectVariant = (id: string) => {
    setRulesetId(id);
    const v = VARIANTS.find((x) => x.id === id);
    if (v && !v.stakes.includes(stakeTier as never)) {
      setStakeTier(v.stakes[1] ?? 0);
    }
    if (id === 'DEALS_2') setMaxPlayers(2);
  };

  const handleCreate = async () => {
    if (!playerId) return notifyErr('Please wait for your session to initialize.');
    void tryLockLandscape();
    setBusy(true);
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/rooms/create`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          playerId,
          displayName: displayName || playerId,
          rulesetId,
          maxPlayers: isTwoPlayerOnly ? 2 : maxPlayers,
          stakeTier,
        }),
      });
      const data = await res.json();
      if (!res.ok || !data.success) {
        if (res.status === 402 || data.error === 'INSUFFICIENT_BALANCE') {
          await refreshWallet();
          setInsufficientBalance({
            requiredAmount: stakeTier > 0 ? stakeTier : undefined,
            currentBalance: useGameStore.getState().walletBalance,
            contextLabel: 'create this private room',
          });
          return;
        }
        notifyErr(data.message || 'Could not create room.');
        return;
      }
      soundEngine.play('click');
      setRoom(data.room);
      onSelectRoomCode(data.room.roomCode);
      await refreshWallet();
    } catch {
      notifyErr('Network error while creating room.');
    } finally {
      setBusy(false);
    }
  };

  const handleJoin = async (codeOverride?: string) => {
    const code = (codeOverride ?? joinCode).trim().toUpperCase();
    if (!code) return notifyErr('Please enter a 6-character Room Code.');
    if (!playerId) return notifyErr('Please wait for your session to initialize.');
    void tryLockLandscape();
    setBusy(true);
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/rooms/join/${encodeURIComponent(code)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          playerId,
          displayName: displayName || playerId,
          allowedRulesets: VARIANTS.map((v) => v.id),
        }),
      });
      const data = await res.json();
      if (!res.ok || !data.success) {
        if (res.status === 402 || data.error === 'INSUFFICIENT_BALANCE') {
          await refreshWallet();
          setInsufficientBalance({
            currentBalance: useGameStore.getState().walletBalance,
            contextLabel: 'join this private room',
          });
          return;
        }
        notifyErr(data.message || 'Could not join room.');
        return;
      }
      soundEngine.play('click');
      setRoom(data.room);
      onSelectRoomCode(data.room.roomCode);
      await refreshWallet();
      if (data.room.status === 'RUNNING' && data.room.tableId) {
        enterAssignedTable(data.room.tableId);
      }
    } catch {
      notifyErr('Network error while joining room.');
    } finally {
      setBusy(false);
    }
  };

  const handleStart = async () => {
    if (!room) return;
    void tryLockLandscape();
    setBusy(true);
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/rooms/${encodeURIComponent(room.roomCode)}/start`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ playerId }),
      });
      const data = await res.json();
      if (!res.ok || !data.success) {
        if (res.status === 402 || data.error === 'INSUFFICIENT_BALANCE') {
          await refreshWallet();
          setInsufficientBalance({
            requiredAmount: room.stakeTier > 0 ? room.stakeTier : undefined,
            currentBalance: useGameStore.getState().walletBalance,
            contextLabel: 'start the next match in this private room',
          });
          return;
        }
        notifyErr(data.message || 'Could not start room.');
        return;
      }
      await refreshWallet();
      if (data.tableId) enterAssignedTable(data.tableId);
    } catch {
      notifyErr('Network error starting room.');
    } finally {
      setBusy(false);
    }
  };

  const handleToggleReady = async () => {
    if (!room || !playerId) return;
    void tryLockLandscape();
    const me = room.players.find((p) => p.playerId === playerId);
    const nextReady = !(me?.ready);
    setBusy(true);
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/rooms/${encodeURIComponent(room.roomCode)}/ready`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ playerId, ready: nextReady }),
      });
      const data = await res.json();
      if (!res.ok || !data.success) {
        if (res.status === 402 || data.error === 'INSUFFICIENT_BALANCE') {
          await refreshWallet();
          setInsufficientBalance({
            requiredAmount: room.stakeTier > 0 ? room.stakeTier : undefined,
            currentBalance: useGameStore.getState().walletBalance,
            contextLabel: 'ready up for this private room match',
          });
          return;
        }
        notifyErr(data.message || 'Could not update ready status.');
        return;
      }
      soundEngine.play('click');
      if (data.room) setRoom(data.room);
      await refreshWallet();
    } catch {
      notifyErr('Network error updating ready status.');
    } finally {
      setBusy(false);
    }
  };

  const handleLeave = async () => {
    if (!room) { onSelectRoomCode(null); return; }
    setBusy(true);
    try {
      await authFetch(`${getApiBaseUrl()}/api/rooms/${encodeURIComponent(room.roomCode)}/leave`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ playerId, close: room.isHost }),
      });
      await refreshWallet();
    } catch { /* ignore */ } finally {
      setBusy(false);
      enteredTableRef.current = null;
      setRoom(null);
      onSelectRoomCode(null);
    }
  };

  const copyCode = async () => {
    if (!room) return;
    const text = room.roomCode;
    let ok = false;
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
        ok = true;
      }
    } catch { /* fallback below */ }

    if (!ok) {
      try {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.setAttribute('readonly', '');
        ta.style.position = 'fixed';
        ta.style.top = '-9999px';
        ta.style.left = '-9999px';
        document.body.appendChild(ta);
        ta.focus();
        ta.select();
        ta.setSelectionRange(0, text.length);
        ok = document.execCommand('copy');
        document.body.removeChild(ta);
      } catch { /* ignore */ }
    }

    if (ok) {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    }
  };

  const handleKick = async (targetPlayerId: string) => {
    if (!room || !room.isHost) return;
    setBusy(true);
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/rooms/${encodeURIComponent(room.roomCode)}/kick`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ playerId, targetPlayerId }),
      });
      const data = await res.json();
      if (!res.ok || !data.success) {
        notifyErr(data.message || 'Could not remove player.');
        return;
      }
      if (data.room) setRoom(data.room);
    } catch {
      notifyErr('Network error removing player.');
    } finally {
      setBusy(false);
    }
  };

  // ── WAITING ROOM VIEW ─────────────────────────────────────────────────────
  if (activeRoomCode && !room) {
    return (
      <div className="stake-screen prv-waiting-screen">
        <div className="stake-card prv-waiting-card" style={{ textAlign: 'center', padding: '28px 20px' }}>
          <div className="stake-emblem">
            <div className="stake-ribbon">
              <h2>ROOM #{activeRoomCode}</h2>
              <p>CONNECTING TO LOBBY…</p>
            </div>
          </div>
          <div className="prv-guest-wait">Returning to your private room lobby…</div>
        </div>
      </div>
    );
  }

  if (activeRoomCode && room) {
    const matchNumber = room.matchNumber ?? 1;
    const nonHostPlayers = room.players.filter((p) => p.playerId !== room.hostPlayerId);
    const readyGuestsCount = nonHostPlayers.filter((p) => p.ready).length;
    const allGuestsReady = nonHostPlayers.length > 0 && readyGuestsCount === nonHostPlayers.length;
    const isSettling = room.status === 'RUNNING' && Boolean(room.matchSettling);
    const canStart = room.isHost && room.status === 'WAITING' && room.players.length >= 2 && allGuestsReady;
    const me = room.players.find((p) => p.playerId === playerId);
    const hostNeedsStake = room.stakeTier > 0 && (me?.debitedAmount ?? 0) <= 0;
    const guestNeedsStake = !room.isHost && room.stakeTier > 0 && (me?.debitedAmount ?? 0) <= 0;
    const expiresMs = room.expiresAt ? new Date(room.expiresAt).getTime() : 0;
    const secLeft = expiresMs > 0 ? Math.max(0, Math.floor((expiresMs - nowMs) / 1000)) : 0;
    const expMin = Math.floor(secLeft / 60);
    const expSec = String(secLeft % 60).padStart(2, '0');
    const emptySeatsCount = Math.max(0, room.maxPlayers - room.players.length);

    const seatColumns = room.maxPlayers <= 2 ? 2 : room.maxPlayers === 4 ? 2 : 3;

    return (
      <div className="stake-screen prv-waiting-screen">
        <div className="stake-nav stake-nav--desktop">
          <button type="button" className="stake-back" onClick={handleLeave} disabled={busy}>
            <span className="stake-back-icon" aria-hidden>
              <ArrowLeft size={14} strokeWidth={2.75} />
            </span>
            {room.isHost ? 'Close Room' : 'Leave Room'}
          </button>
          {expiresMs > 0 && (
            <div className="stake-step">
              Expires in <strong>{expMin}:{expSec}</strong>
            </div>
          )}
        </div>

        <div className="stake-card prv-waiting-card">
          <span className="stake-suit stake-suit-tl" aria-hidden>♠</span>
          <span className="stake-suit stake-suit-tr" aria-hidden>♦</span>
          <span className="stake-suit stake-suit-bl" aria-hidden>♠</span>
          <span className="stake-suit stake-suit-br" aria-hidden>♥</span>

          <div className="stake-nav stake-nav--mobile">
            <button type="button" className="stake-back" onClick={handleLeave} disabled={busy}>
              <span className="stake-back-icon" aria-hidden>
                <ArrowLeft size={14} strokeWidth={2.75} />
              </span>
              {room.isHost ? 'Close Room' : 'Leave Room'}
            </button>
            {expiresMs > 0 && (
              <div className="stake-step">
                <strong>{expMin}:{expSec}</strong>
              </div>
            )}
          </div>

          <div className="stake-emblem">
            <div className="stake-ribbon">
              <h2>{(VARIANT_LABEL[room.rulesetId] || room.rulesetId).toUpperCase()}</h2>
              <p>{matchNumber > 1 ? `PRIVATE TABLE · MATCH #${matchNumber}` : 'PRIVATE TABLE'}</p>
            </div>
          </div>

          {error && <div className="prv-error">{error}</div>}

          {room.lastWinnerDisplayName && (
            <div className="prv-last-match-banner">
              <Trophy size={14} />
              <span>
                Match #{room.lastMatchNumber ?? Math.max(1, matchNumber - 1)} Winner:{' '}
                <strong>{room.lastWinnerDisplayName}</strong>
                {room.stakeTier > 0 && (room.lastWinnerPayoutRs ?? 0) > 0
                  ? ` (+₹${room.lastWinnerPayoutRs})`
                  : room.stakeTier === 0
                    ? ' (Free)'
                    : ''}
              </span>
            </div>
          )}

          <div className="prv-lobby-strip">
            <div className="prv-code-block">
              <span className="prv-strip-label">ROOM CODE</span>
              <div className="prv-code-row">
                <span className="prv-code-value">{room.roomCode}</span>
                <button type="button" className="prv-copy-btn" onClick={copyCode}>
                  {copied ? <><Check size={13} /> Copied</> : <><Copy size={13} /> Copy</>}
                </button>
              </div>
            </div>

            <div className="prv-stats-inline">
              <div className="prv-stat-cell">
                <span className="prv-strip-label">PLAYERS</span>
                <strong>{room.players.length} / {room.maxPlayers}</strong>
              </div>
              <div className="prv-stat-cell">
                <span className="prv-strip-label">STAKE</span>
                <strong>{room.stakeTier > 0 ? `₹${room.stakeTier}` : 'Free'}</strong>
              </div>
              {room.stakeTier > 0 && (
                <div className="prv-stat-cell">
                  <span className="prv-strip-label">PRIZE POOL</span>
                  <strong className="prv-pool-gold">₹{Math.round(room.stakeTier * room.players.length * 0.85)}</strong>
                </div>
              )}
            </div>
          </div>

          <div
            className="prv-players-clean"
            style={{ gridTemplateColumns: `repeat(${seatColumns}, minmax(0, 1fr))` }}
          >
            {room.players.map((p) => {
              const isRowHost = p.playerId === room.hostPlayerId;
              const inResult = matchNumber > 1 && p.returnedToLobby === false;
              return (
                <div key={p.playerId} className="prv-seat-row occupied">
                  <span className="prv-seat-num">{p.seat + 1}.</span>
                  <span className="prv-seat-name">{p.displayName}</span>
                  {isRowHost ? (
                    <>
                      <span className="prv-host-tag">HOST</span>
                      {inResult && <span className="prv-inresult-tag">RESULT</span>}
                    </>
                  ) : (
                    <>
                      {p.ready ? (
                        <span className="prv-ready-tag">READY</span>
                      ) : inResult ? (
                        <span className="prv-inresult-tag">RESULT</span>
                      ) : (
                        <span className="prv-notready-tag">WAIT</span>
                      )}
                      {room.isHost && (
                        <button
                          type="button"
                          className="prv-kick-btn"
                          title={`Remove ${p.displayName}`}
                          disabled={busy}
                          onClick={() => handleKick(p.playerId)}
                        >
                          <X size={12} />
                        </button>
                      )}
                    </>
                  )}
                </div>
              );
            })}
            {Array.from({ length: emptySeatsCount }).map((_, idx) => (
              <div key={`empty-${idx}`} className="prv-seat-row empty">
                <span className="prv-seat-num">{room.players.length + idx + 1}.</span>
                <span className="prv-seat-name">Open</span>
              </div>
            ))}
          </div>

          {isSettling ? (
            <div className="prv-guest-wait">
              <Sparkles size={14} /> Finalizing match settlement… Returning to ready state…
            </div>
          ) : room.isHost ? (
            <button
              type="button"
              className="stake-play-btn"
              disabled={!canStart || busy}
              onClick={handleStart}
            >
              {busy
                ? 'STARTING…'
                : room.players.length < 2
                  ? `WAITING (${room.players.length}/${room.maxPlayers})`
                  : !allGuestsReady
                    ? `WAITING READY (${readyGuestsCount}/${nonHostPlayers.length})`
                    : hostNeedsStake
                      ? `START MATCH · ₹${room.stakeTier}`
                      : 'START GAME'}
            </button>
          ) : (
            <div className="prv-guest-actions">
              <button
                type="button"
                className={me?.ready ? 'prv-ready-btn is-ready' : 'stake-play-btn'}
                disabled={busy || room.status !== 'WAITING'}
                onClick={handleToggleReady}
              >
                {me?.ready
                  ? 'READY ✓ (TAP TO UNREADY)'
                  : guestNeedsStake
                    ? `READY · ₹${room.stakeTier}`
                    : 'READY'}
              </button>
              <div className="prv-guest-wait">
                {me?.ready
                  ? <>You are Ready! Waiting for <strong>{room.hostDisplayName}</strong> to start</>
                  : <>Tap <strong>READY</strong> when you are set to play</>}
              </div>
            </div>
          )}
        </div>

        <InsufficientBalanceModal
          info={insufficientBalance}
          onClose={() => setInsufficientBalance(null)}
        />
      </div>
    );
  }

  // ── CREATE / JOIN HUB ─────────────────────────────────────────────────────
  const rawStakeIdx = activeVariant.stakes.indexOf(stakeTier as never);
  const stakeIndex = rawStakeIdx >= 0 ? rawStakeIdx : 0;
  const maxBuyIn = activeVariant.stakes[activeVariant.stakes.length - 1] ?? 0;

  return (
    <div className="prv-wrap">
      <div className="lobby-choose-heading">
        <span className="lobby-choose-eyebrow">Play with Friends</span>
        <h1 className="lobby-choose-title">
          Private <em>Room</em>
        </h1>
      </div>

      <div className="prv-card">
        <span className="stake-suit stake-suit-tl" aria-hidden>♠</span>
        <span className="stake-suit stake-suit-tr" aria-hidden>♦</span>
        <span className="stake-suit stake-suit-bl" aria-hidden>♠</span>
        <span className="stake-suit stake-suit-br" aria-hidden>♥</span>
        <div className="prv-mode-switch">
          <button
            type="button"
            className={`prv-mode-btn ${mode === 'CREATE' ? 'active' : ''}`}
            onClick={() => setMode('CREATE')}
          >
            <Plus size={14} /> Create Room
          </button>
          <button
            type="button"
            className={`prv-mode-btn ${mode === 'JOIN' ? 'active' : ''}`}
            onClick={() => setMode('JOIN')}
          >
            <KeyRound size={14} /> Join with Code
          </button>
        </div>

        {error && <div className="prv-error">{error}</div>}

        {mode === 'CREATE' ? (
          <div className="prv-form">
            {VARIANTS.length > 1 && (
              <div className="prv-field">
                <label>Game Variant</label>
                <div className="prv-pill-grid">
                  {VARIANTS.map((v) => (
                    <button
                      key={v.id}
                      type="button"
                      aria-pressed={rulesetId === v.id}
                      className={`prv-pill ${rulesetId === v.id ? 'active' : ''}`}
                      onClick={() => handleSelectVariant(v.id)}
                    >
                      {rulesetId === v.id && <Check size={13} strokeWidth={3} aria-hidden />}
                      <span>{v.label}</span>
                    </button>
                  ))}
                </div>
              </div>
            )}

            {rulesetId === 'POINTS_13' ? (
              <>
                <div className="prv-field">
                  <label>Max Players</label>
                  <div className="prv-pill-row">
                    {[2, 3, 4, 5, 6].map((n) => (
                      <button
                        key={n}
                        type="button"
                        className={`prv-pill ${maxPlayers === n ? 'active' : ''}`}
                        onClick={() => setMaxPlayers(n)}
                      >
                        {n}P
                      </button>
                    ))}
                  </div>
                </div>

                <div className="prv-field prv-points-field">
                  <div className="prv-values">
                    <div className="prv-metric">
                      <div className="stake-metric-head">
                        <div className="stake-metric-title">Point Value</div>
                        <div className="stake-metric-sub">
                          {stakeTier === 0 ? 'Practice room' : 'Points per game'}
                        </div>
                      </div>
                      <div className="stake-stepper">
                        <button
                          type="button"
                          className="prv-step-btn"
                          aria-label="Decrease point value"
                          disabled={stakeIndex <= 0}
                          onClick={() => setStakeTier(activeVariant.stakes[Math.max(0, stakeIndex - 1)])}
                        >
                          <Minus size={15} strokeWidth={3.5} />
                        </button>
                        <div className="stake-step-value prv-step-value">
                          {stakeTier === 0
                            ? 'Free'
                            : `₹ ${stakeTier / 80 >= 1 ? (stakeTier / 80).toFixed(1) : (stakeTier / 80).toFixed(2)}`}
                        </div>
                        <button
                          type="button"
                          className="prv-step-btn"
                          aria-label="Increase point value"
                          disabled={stakeIndex >= activeVariant.stakes.length - 1}
                          onClick={() =>
                            setStakeTier(
                              activeVariant.stakes[Math.min(activeVariant.stakes.length - 1, stakeIndex + 1)]
                            )
                          }
                        >
                          <Plus size={15} strokeWidth={3.5} />
                        </button>
                      </div>
                    </div>

                    <div className="prv-metric">
                      <div className="stake-metric-head">
                        <div className="stake-metric-title">Buy-in / Max Loss</div>
                        <div className="stake-metric-sub">
                          {stakeTier === 0 ? 'No wallet stake' : 'Max buy-in liability'}
                        </div>
                      </div>
                      <div className="stake-stepper">
                        <button
                          type="button"
                          className="prv-step-btn"
                          aria-label="Decrease buy-in"
                          disabled={stakeIndex <= 0}
                          onClick={() => setStakeTier(activeVariant.stakes[Math.max(0, stakeIndex - 1)])}
                        >
                          <Minus size={15} strokeWidth={3.5} />
                        </button>
                        <div className="stake-step-value prv-step-value">
                          {stakeTier === 0 ? 'Free' : `₹ ${stakeTier}`}
                        </div>
                        <button
                          type="button"
                          className="prv-step-btn"
                          aria-label="Increase buy-in"
                          disabled={stakeIndex >= activeVariant.stakes.length - 1}
                          onClick={() =>
                            setStakeTier(
                              activeVariant.stakes[Math.min(activeVariant.stakes.length - 1, stakeIndex + 1)]
                            )
                          }
                        >
                          <Plus size={15} strokeWidth={3.5} />
                        </button>
                      </div>
                    </div>
                  </div>

                  <div className="stake-slider-wrap prv-slider-wrap">
                    <input
                      type="range"
                      min={0}
                      max={activeVariant.stakes.length - 1}
                      step={1}
                      value={stakeIndex}
                      aria-label="Select Buy-in / Max Loss"
                      onChange={(e) => {
                        const idx = parseInt(e.target.value, 10);
                        setStakeTier(activeVariant.stakes[idx] ?? 0);
                      }}
                      className="rummy-slider"
                      style={
                        {
                          '--fill': `${(stakeIndex / Math.max(1, activeVariant.stakes.length - 1)) * 100}%`,
                        } as React.CSSProperties
                      }
                    />
                    <div className="stake-range">
                      <span>Free</span>
                      <span>₹{(maxBuyIn / 80).toFixed(1)} (₹{maxBuyIn} Fee)</span>
                    </div>
                  </div>
                </div>
              </>
            ) : (
              <div className="prv-field-row">
                <div className="prv-field">
                  <label>Max Players {isTwoPlayerOnly ? '(Fixed 2P)' : ''}</label>
                  <div className="prv-pill-row">
                    {[2, 3, 4, 5, 6].map((n) => (
                      <button
                        key={n}
                        type="button"
                        disabled={isTwoPlayerOnly && n !== 2}
                        className={`prv-pill ${(isTwoPlayerOnly ? 2 : maxPlayers) === n ? 'active' : ''}`}
                        onClick={() => setMaxPlayers(n)}
                      >
                        {n}P
                      </button>
                    ))}
                  </div>
                </div>

                <div className="prv-field">
                  <label>Entry Fee</label>
                  <div className="prv-pill-row">
                    {activeVariant.stakes.map((s) => (
                      <button
                        key={s}
                        type="button"
                        className={`prv-pill ${stakeTier === s ? 'active' : ''}`}
                        onClick={() => setStakeTier(s)}
                      >
                        {s === 0 ? 'Free' : `₹${s}`}
                      </button>
                    ))}
                  </div>
                </div>
              </div>
            )}

            <button type="button" className="prv-primary-btn" disabled={busy} onClick={handleCreate}>
              <DoorOpen size={16} /> {busy ? 'Creating Room…' : stakeTier > 0 ? `Create Room · ₹${stakeTier}` : 'Create Free Room'}
            </button>
          </div>
        ) : (
          <div className="prv-form">
            <div className="prv-field">
              <label>Enter 6-Character Room Code</label>
              <input
                type="text"
                maxLength={8}
                className="prv-code-input"
                placeholder="e.g. RMY482"
                value={joinCode}
                onChange={(e) => setJoinCode(e.target.value.toUpperCase())}
              />
            </div>
            <button type="button" className="prv-primary-btn" disabled={busy} onClick={() => handleJoin()}>
              <KeyRound size={15} /> {busy ? 'Joining…' : 'Join Private Room'}
            </button>
          </div>
        )}

        {myRooms.length > 0 && (
          <div className="prv-recent">
            <div className="prv-recent-title">Active Rooms</div>
            <div className="prv-recent-list">
              {myRooms.map((r) => (
                <button
                  key={r.roomCode}
                  type="button"
                  className="prv-recent-item"
                  onClick={() => {
                    if (r.status === 'RUNNING' && !r.matchSettling && r.tableId) enterAssignedTable(r.tableId);
                    else { setRoom(r); onSelectRoomCode(r.roomCode); }
                  }}
                >
                  <span className="prv-recent-code">{r.roomCode}</span>
                  <span>{VARIANT_LABEL[r.rulesetId] || r.rulesetId}</span>
                  <span>{r.players.length}/{r.maxPlayers}P</span>
                  <span className="prv-recent-status">{r.status}</span>
                </button>
              ))}
            </div>
          </div>
        )}
      </div>

      <InsufficientBalanceModal
        info={insufficientBalance}
        onClose={() => setInsufficientBalance(null)}
      />
    </div>
  );
};
