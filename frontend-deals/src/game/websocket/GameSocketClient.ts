import { useGameStore } from '../store/useGameStore';
import type { CardInstance, PlayerGameView, WsClientMessage, WsServerMessage } from '../types/game';
import { soundEngine } from '../audio/soundEngine';
import { getWsBaseUrl, getApiBaseUrl } from '../utils/apiConfig';
import {
  ensureAuthToken,
  getAuthToken,
  authFetch,
  clearAuthToken,
  getCloseUrl,
  sanitizeHttpUrl,
  SESSION_INVALID_EVENT,
  type SessionInvalidDetail,
} from '../utils/authClient';
import { clearActiveSessionRemote } from '../utils/sessionResume';
import { detectTurnCardTransition, hasNewlyDroppedOpponent } from '../utils/dealAnimationGeometry';

class GameSocketClient {
  private ws: WebSocket | null = null;
  private reconnectTimer: number | null = null;
  private pingInterval: number | null = null;
  private reconnectAttempts = 0;
  private maxReconnectAttempts = 10;
  /** Seated players keep trying for several minutes: a crashed server's match is resumed elsewhere. */
  private maxReconnectAttemptsAtTable = 40;
  private isExplicitDisconnect = false;
  private socketGeneration = 0;
  private resumeJoinTimer: number | null = null;
  private recoveryTimer: number | null = null;
  private recoveryAttempts = 0;
  private leaveAckResolvers: Array<() => void> = [];
  private leaveInProgress = false;
  private lastSentJoinTableId: string | null = null;
  private lastSentJoinAt = 0;
  private lastWrongShowVoiceKey: string | null = null;

  private url: string;
  /** Node that owns the current table, from a REDIRECT; cleared when the player leaves the table. */
  private targetServerId: string | null = null;
  private recentRedirects: number[] = [];

  constructor() {
    this.url = getWsBaseUrl();
  }

  public connect(): void {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      // Already connected (Strict Mode / late resume flags) — rejoin if needed
      this.ensureTableJoined();
      return;
    }
    if (this.ws && this.ws.readyState === WebSocket.CONNECTING) {
      return;
    }

    const base = getWsBaseUrl();
    this.url = this.targetServerId
      ? `${base}${base.includes('?') ? '&' : '?'}serverId=${encodeURIComponent(this.targetServerId)}`
      : base;
    this.isExplicitDisconnect = false;
    useGameStore.getState().setConnectionStatus(
      this.reconnectAttempts > 0 ? 'RECONNECTING' : 'CONNECTING'
    );

    const generation = ++this.socketGeneration;

    try {
      const token = getAuthToken();
      const wsUrlWithToken = token
        ? `${this.url}${this.url.includes('?') ? '&' : '?'}token=${encodeURIComponent(token)}`
        : this.url;
      this.ws = new WebSocket(wsUrlWithToken);
    } catch (e) {
      console.error('[WS] Connection creation failed:', e);
      this.scheduleReconnect();
      return;
    }

    this.ws.onopen = () => {
      if (generation !== this.socketGeneration) return;
      console.log('[WS] Connected to game gateway:', this.url);
      useGameStore.getState().setConnectionStatus('CONNECTED');
      this.reconnectAttempts = 0;
      this.startHeartbeat();

      // Automatically authenticate with stored player ID / token
      const { playerId } = useGameStore.getState();
      this.sendMessage({
        type: 'AUTH',
        requestId: 'auth_' + Date.now(),
        payload: { playerId },
      });
    };

    this.ws.onmessage = (event) => {
      if (generation !== this.socketGeneration) return;
      try {
        const msg: WsServerMessage = JSON.parse(event.data);
        this.handleMessage(msg);
      } catch (e) {
        console.error('[WS] Failed to parse inbound frame:', event.data, e);
      }
    };

    this.ws.onclose = (event) => {
      if (generation !== this.socketGeneration) return;
      console.warn('[WS] Disconnected (code: ' + event.code + ', reason: ' + event.reason + ')');
      this.stopHeartbeat();
      this.resolveLeaveAck();
      useGameStore.getState().setConnectionStatus('DISCONNECTED');
      if (!this.isExplicitDisconnect) {
        this.scheduleReconnect();
      }
    };

    this.ws.onerror = (err) => {
      if (generation !== this.socketGeneration) return;
      console.error('[WS] Error:', err);
    };
  }

  /** Call after setting hasJoinedTable / on AUTH — safe if already joined. */
  public ensureTableJoined(): void {
    const { hasJoinedTable, gameState, tableId } = useGameStore.getState();
    if (!hasJoinedTable || !tableId) return;
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) return;
    this.joinTable();
    if (!gameState) {
      this.scheduleResumeJoinRetry();
    }
  }

  /** Transitions to a newly assigned table (e.g. next tournament round), reconnecting if WS dropped. */
  public joinNextTournamentTable(): void {
    const { tableId } = useGameStore.getState();
    if (!tableId) return;
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      const now = Date.now();
      if (this.lastSentJoinTableId === tableId && now - this.lastSentJoinAt < 600) {
        if (!useGameStore.getState().gameState) {
          this.scheduleResumeJoinRetry();
        }
        return;
      }
      this.lastSentJoinTableId = tableId;
      this.lastSentJoinAt = now;
      this.clearResumeJoinTimer();
      this.clearRecoveryTimer();
      this.joinTable(0);
      this.scheduleResumeJoinRetry();
      return;
    }
    this.clearResumeJoinTimer();
    this.clearRecoveryTimer();
    this.connect();
    this.scheduleResumeJoinRetry();
  }

  public disconnect(): void {
    this.isExplicitDisconnect = true;
    this.socketGeneration++;
    this.stopHeartbeat();
    this.clearResumeJoinTimer();
    this.clearRecoveryTimer();
    this.resolveLeaveAck();
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.ws) {
      this.ws.close();
      this.ws = null;
    }
    useGameStore.getState().setConnectionStatus('DISCONNECTED');
  }

  public sendMessage(msg: WsClientMessage): void {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      console.warn('[WS] Message queued/dropped, socket not OPEN:', msg.type);
      return;
    }
    const fullMsg: WsClientMessage = {
      ...msg,
      tableId: msg.tableId || useGameStore.getState().tableId,
      requestId: msg.requestId || 'req_' + Date.now() + '_' + Math.random().toString(36).substring(2, 6),
    };
    this.ws.send(JSON.stringify(fullMsg));
  }

  private handleMessage(msg: WsServerMessage): void {
    switch (msg.type) {
      case 'CONNECTED':
        console.log('[WS] Handshake established:', msg.payload);
        break;

      case 'AUTH_SUCCESS': {
        console.log('[WS] Authenticated successfully');
        const serverPlayerId = (msg.payload as { playerId?: string } | undefined)?.playerId;
        if (serverPlayerId && serverPlayerId !== useGameStore.getState().playerId) {
          useGameStore.setState({ playerId: serverPlayerId });
        }
        // Rejoin after lobby match or soft-reconnect / page resume
        this.ensureTableJoined();
        break;
      }

      case 'GAME_VIEW':
        this.clearResumeJoinTimer();
        if (this.recoveryTimer || this.recoveryAttempts > 0) {
          this.clearRecoveryTimer();
          useGameStore.getState().setErrorMessage(null);
        }
        if (msg.payload) {
          const prev = useGameStore.getState().gameState;
          const next = msg.payload as PlayerGameView;
          useGameStore.getState().updateGameState(next);

          // Sound cues from state transitions
          if (!prev && next.gameStatus === 'IN_PROGRESS') {
            soundEngine.play('deal');
          } else if (
            prev &&
            prev.gameStatus === 'IN_PROGRESS' &&
            !prev.isMyTurn &&
            next.isMyTurn &&
            next.gameStatus === 'IN_PROGRESS' &&
            !next.viewerDropped &&
            !next.viewerIsEliminated
          ) {
            const dealPlaying = useGameStore.getState().dealInProgress;
            const pageHidden = typeof document !== 'undefined' && document.hidden;
            const move = detectTurnCardTransition(prev, next, dealPlaying);
            const opponentDropped = hasNewlyDroppedOpponent(prev, next, dealPlaying);
            const deferTurnForPrecedingVoice =
              !dealPlaying &&
              !pageHidden &&
              ((move?.kind === 'DISCARD' && !move.isSelf && Boolean(move.faceUpCard)) ||
                opponentDropped);
            if (!deferTurnForPrecedingVoice) {
              soundEngine.play('turn');
            }
          } else if (
            prev?.gameStatus !== 'SHOWDOWN' &&
            next.gameStatus === 'SHOWDOWN'
          ) {
            soundEngine.play('declare');
          } else if (
            prev?.gameStatus === 'IN_PROGRESS' &&
            next.gameStatus === 'COMPLETED'
          ) {
            const me = useGameStore.getState().playerId;
            soundEngine.play(next.winnerId === me ? 'win' : 'lose');
            if (!prev?.viewerWrongShow && next.viewerWrongShow) {
              const wrongKey = `${next.tableId}:${next.gameId}:${next.dealNumber ?? 1}`;
              if (this.lastWrongShowVoiceKey !== wrongKey) {
                this.lastWrongShowVoiceKey = wrongKey;
                soundEngine.playWrongShow();
              }
            }
          } else if (!prev?.viewerWrongShow && next.viewerWrongShow && prev?.gameId === next.gameId) {
            const wrongKey = `${next.tableId}:${next.gameId}:${next.dealNumber ?? 1}`;
            if (this.lastWrongShowVoiceKey !== wrongKey) {
              this.lastWrongShowVoiceKey = wrongKey;
              soundEngine.playWrongShow();
            }
          }
        }
        break;

      case 'GAME_EVENT':
        if (msg.payload && typeof msg.payload === 'object' && 'eventType' in msg.payload) {
          const evt = msg.payload as { eventType: string };
          useGameStore.getState().setLastEventMessage(evt.eventType);
          if (evt.eventType === 'ShowdownStartedEvent' || evt.eventType === 'DeclareAcceptedEvent') {
            soundEngine.play('declare');
          } else if (evt.eventType === 'DeclareRejectedEvent') {
            const rejected = msg.payload as { playerId?: string; penaltyPoints?: number };
            const store = useGameStore.getState();
            const isMe = rejected.playerId === store.playerId;
            const penalty = rejected.penaltyPoints ?? 80;
            const oppName = store.gameState?.opponents?.find((o) => o.playerId === rejected.playerId)?.displayName;
            const text = isMe
              ? `Wrong show! You lost with ${penalty} pts penalty.`
              : `${oppName || 'Opponent'} made a wrong show (+${penalty} pts).`;
            if (isMe) {
              soundEngine.play('error');
              const gs = store.gameState;
              const wrongKey = gs ? `${gs.tableId}:${gs.gameId}:${gs.dealNumber ?? 1}` : rejected.playerId || 'wrong_show';
              if (this.lastWrongShowVoiceKey !== wrongKey) {
                this.lastWrongShowVoiceKey = wrongKey;
                soundEngine.playWrongShow();
              }
            }
            store.setErrorMessage(text);
            setTimeout(() => {
              if (useGameStore.getState().errorMessage === text) {
                useGameStore.getState().setErrorMessage(null);
              }
            }, 4500);
          } else if (
            evt.eventType === 'GameStartedEvent' ||
            evt.eventType === 'GAME_STARTED' ||
            (evt.eventType.includes('Started') && !evt.eventType.includes('Showdown'))
          ) {
            soundEngine.play('deal');
          }
        }
        break;

      case 'GAME_SETTLEMENT':
        if (msg.payload) {
          console.log('[WS] Received match financial settlement:', msg.payload);
          useGameStore.getState().setGameSettlement(msg.payload as any);
          const pid = useGameStore.getState().playerId;
          if (pid) {
            void authFetch(`${getApiBaseUrl()}/api/wallet/balance?playerId=${encodeURIComponent(pid)}`)
              .then((res) => (res.ok ? res.json() : null))
              .then((data) => {
                if (data && data.balance != null) {
                  useGameStore.getState().setWalletBalance(Number(data.balance));
                }
                if (data && data.sessionInvalid) {
                  const closeUrl = sanitizeHttpUrl(data.closeUrl) ?? getCloseUrl();
                  const detail: SessionInvalidDetail = {
                    message: 'Your game session has expired. Please return to the lobby and launch the game again.',
                    errorCode: typeof data.sessionErrorCode === 'string' ? data.sessionErrorCode : undefined,
                    closeUrl,
                  };
                  useGameStore.getState().setSessionInvalidInfo(detail);
                  if (typeof window !== 'undefined') {
                    window.dispatchEvent(new CustomEvent<SessionInvalidDetail>(SESSION_INVALID_EVENT, { detail }));
                  }
                }
              })
              .catch(() => {});
          }
        }
        break;

      case 'REDIRECT':
        if (msg.payload && typeof msg.payload === 'object' && 'targetServerId' in msg.payload) {
          const { targetServerId, reason } = msg.payload as { targetServerId: string; reason?: string };
          console.warn('[WS] Redirecting connection to sticky server node:', targetServerId, reason);
          
          this.isExplicitDisconnect = true;
          this.stopHeartbeat();
          if (this.ws) {
            this.ws.close();
            this.ws = null;
          }

          // The load balancer may keep sending us to the same node; don't spin on redirects forever
          const now = Date.now();
          this.recentRedirects = this.recentRedirects.filter((t) => now - t < 60_000);
          this.recentRedirects.push(now);
          if (this.recentRedirects.length > 3) {
            this.recentRedirects = [];
            useGameStore.getState().setErrorMessage(
              'Could not reach the server hosting your game. Please refresh the page.'
            );
            break;
          }

          // Reconnect with serverId so the load balancer can route to the owning node
          this.targetServerId = targetServerId;
          setTimeout(() => this.connect(), 100 * this.recentRedirects.length);
        }
        break;

      case 'TABLE_CLOSED': {
        // The table is gone (maintenance, crash, or already finished); refunds happen server-side
        const closed = (msg.payload ?? {}) as { message?: string };
        this.targetServerId = null;
        this.clearResumeJoinTimer();
        this.clearRecoveryTimer();
        useGameStore.getState().leaveTable();
        useGameStore.getState().setErrorMessage(closed.message ?? 'This game has ended.');
        break;
      }

      case 'ERROR':
        if (
          msg.payload &&
          typeof msg.payload === 'object' &&
          (msg.payload as { errorCode?: string }).errorCode === 'SERVER_DRAINING'
        ) {
          // This node is restarting; reconnecting lands on a healthy node
          this.ws?.close();
          break;
        }
        if (
          msg.payload &&
          typeof msg.payload === 'object' &&
          (msg.payload as { errorCode?: string }).errorCode === 'TABLE_RECOVERING'
        ) {
          this.scheduleRecoveryJoin();
          break;
        }
        if (
          msg.payload &&
          typeof msg.payload === 'object' &&
          (msg.payload as { errorCode?: string }).errorCode === 'SESSION_INVALID'
        ) {
          const err = msg.payload as { message?: string };
          const detail: SessionInvalidDetail = {
            message: err.message || 'Your game session has expired. Please return to the lobby and launch the game again.',
            errorCode: 'SESSION_INVALID',
            closeUrl: getCloseUrl(),
          };
          clearAuthToken();
          useGameStore.getState().setSessionInvalidInfo(detail);
          soundEngine.play('error');
          if (typeof window !== 'undefined') {
            window.dispatchEvent(new CustomEvent<SessionInvalidDetail>(SESSION_INVALID_EVENT, { detail }));
          }
          break;
        }
        if (msg.payload && typeof msg.payload === 'object' && 'message' in msg.payload) {
          const err = msg.payload as { message: string };
          useGameStore.getState().setErrorMessage(err.message);
          soundEngine.play('error');
          setTimeout(() => {
            if (useGameStore.getState().errorMessage === err.message) {
              useGameStore.getState().setErrorMessage(null);
            }
          }, 5000);
        }
        break;

      case 'SPLIT_REQUESTED':
      case 'SPLIT_UPDATED':
      case 'SPLIT_ACCEPTED':
        // The GAME_VIEW that follows carries the split state
        break;

      case 'SPLIT_DECLINED': {
        const { reason } = (msg.payload ?? {}) as { reason?: string };
        const text =
          reason === 'timeout'
            ? 'Split cancelled: not everyone answered in time. Next deal starting.'
            : reason === 'left'
              ? 'Split cancelled: a player left the table.'
              : 'Split declined. Next deal starting.';
        useGameStore.getState().setErrorMessage(text);
        setTimeout(() => {
          if (useGameStore.getState().errorMessage === text) {
            useGameStore.getState().setErrorMessage(null);
          }
        }, 4000);
        break;
      }

      case 'LEFT_TABLE':
        this.resolveLeaveAck();
        break;

      case 'START_AFTER_DROP_QUEUED':
        useGameStore.getState().setStartAfterDropQueued(true);
        break;

      case 'PONG':
        // Heartbeat ACK
        break;

      default:
        console.log('[WS] Unhandled message:', msg.type, msg.payload);
    }
  }

  private clearResumeJoinTimer(): void {
    if (this.resumeJoinTimer) {
      clearTimeout(this.resumeJoinTimer);
      this.resumeJoinTimer = null;
    }
  }

  private clearRecoveryTimer(): void {
    if (this.recoveryTimer) {
      clearTimeout(this.recoveryTimer);
      this.recoveryTimer = null;
    }
    this.recoveryAttempts = 0;
  }

  /**
   * The server hosting our game stopped responding; the backend resumes the match once that server
   * is declared dead (~1 minute). Keep re-joining until then.
   */
  private scheduleRecoveryJoin(): void {
    if (this.recoveryTimer) return;
    if (this.recoveryAttempts >= 30) {
      this.recoveryAttempts = 0;
      useGameStore.getState().setErrorMessage('Could not restore your game. Please refresh the page.');
      return;
    }
    this.recoveryAttempts += 1;
    useGameStore.getState().setErrorMessage('Server restarted — restoring your game…');
    this.recoveryTimer = window.setTimeout(() => {
      this.recoveryTimer = null;
      this.joinTable();
    }, 5000);
  }

  /** If GAME_VIEW never arrives after refresh, retry JOIN a couple of times. */
  private scheduleResumeJoinRetry(): void {
    this.clearResumeJoinTimer();
    let attempts = 0;
    const tick = () => {
      const { resumePending, gameState, hasJoinedTable } = useGameStore.getState();
      if (!resumePending || gameState || !hasJoinedTable) {
        this.resumeJoinTimer = null;
        return;
      }
      attempts += 1;
      console.log(`[WS] Resume join retry #${attempts}`);
      this.joinTable();
      if (attempts < 3) {
        this.resumeJoinTimer = window.setTimeout(tick, 1200);
      } else {
        this.resumeJoinTimer = null;
      }
    };
    this.resumeJoinTimer = window.setTimeout(tick, 1200);
  }

  private startHeartbeat(): void {
    this.stopHeartbeat();
    this.pingInterval = window.setInterval(() => {
      this.sendMessage({ type: 'PING' });
    }, 15000);
  }

  private stopHeartbeat(): void {
    if (this.pingInterval) {
      clearInterval(this.pingInterval);
      this.pingInterval = null;
    }
  }

  private scheduleReconnect(): void {
    const limit = useGameStore.getState().hasJoinedTable
      ? this.maxReconnectAttemptsAtTable
      : this.maxReconnectAttempts;
    if (this.reconnectAttempts >= limit) {
      console.error('[WS] Max reconnect attempts reached');
      return;
    }
    const delay = Math.min(1000 * Math.pow(1.5, this.reconnectAttempts), 10000);
    this.reconnectAttempts++;
    console.log(`[WS] Scheduling reconnect #${this.reconnectAttempts} in ${Math.round(delay)}ms`);
    this.reconnectTimer = window.setTimeout(() => {
      // Handshake is rejected without a valid JWT, so renew it before retrying
      void ensureAuthToken().finally(() => this.connect());
    }, delay);
  }

  // --- High-level game commands ---

  public joinTable(seatIndex = 0, isBot = false): void {
    const { tableId, playerId, displayName, avatarId } = useGameStore.getState();
    this.sendMessage({
      type: 'JOIN_TABLE',
      tableId,
      payload: {
        playerId,
        displayName,
        avatarId,
        seatIndex,
        isBot,
      },
    });
  }

  public addBot(displayName: string, seatIndex: number): void {
    const { tableId } = useGameStore.getState();
    const botId = 'BOT_' + Math.floor(1000 + Math.random() * 9000);
    this.sendMessage({
      type: 'JOIN_TABLE',
      tableId,
      payload: {
        playerId: botId,
        displayName,
        seatIndex,
        isBot: true,
      },
    });
  }

  public sendReady(): void {
    this.sendMessage({ type: 'READY' });
  }

  public startGame(): void {
    this.sendMessage({ type: 'START_GAME' });
  }

  public draw(source: 'CLOSED_DECK' | 'DISCARD_PILE'): void {
    this.sendMessage({
      type: 'DRAW',
      payload: { source },
    });
  }

  public discard(cardInstanceId: string): void {
    this.sendMessage({
      type: 'DISCARD',
      payload: { cardInstanceId },
    });
  }

  public declare(finishCardInstanceId: string, groups: { cards: CardInstance[] }[]): void {
    const serializedGroups = groups.map(g =>
      g.cards.map(c => ({ instanceId: c.instanceId }))
    );
    this.sendMessage({
      type: 'DECLARE',
      payload: {
        finishCardInstanceId,
        groups: serializedGroups,
      },
    });
  }

  public submitMeld(groups: { cards: CardInstance[] }[]): void {
    const serializedGroups = groups.map(g =>
      g.cards.map(c => ({ instanceId: c.instanceId }))
    );
    this.sendMessage({
      type: 'SUBMIT_MELD',
      payload: {
        groups: serializedGroups,
      },
    });
  }

  public drop(): void {
    this.sendMessage({ type: 'DROP' });
  }

  public startAfterDrop(): void {
    this.sendMessage({ type: 'START_AFTER_DROP' });
  }

  public rejoinTable(): void {
    this.sendMessage({ type: 'REJOIN' });
  }

  public requestSplit(): void {
    this.sendMessage({ type: 'SPLIT_REQUEST' });
  }

  public respondSplit(accept: boolean): void {
    this.sendMessage({ type: 'SPLIT_RESPONSE', payload: { accept } });
  }

  private resolveLeaveAck(): void {
    const pending = this.leaveAckResolvers.splice(0);
    for (const resolve of pending) {
      try {
        resolve();
      } catch {
        // ignore
      }
    }
  }

  public leaveTable(): void {
    const { tableId, playerId } = useGameStore.getState();
    this.targetServerId = null;
    this.clearRecoveryTimer();
    this.sendMessage({
      type: 'LEAVE_TABLE',
      tableId,
      payload: { playerId },
    });
  }

  /** Sends LEAVE_TABLE and clears active session binding while keeping the WebSocket open for fast table switching. */
  public async leaveTableOnly(waitMs = 500): Promise<void> {
    if (this.leaveInProgress) return;
    this.leaveInProgress = true;
    const { playerId } = useGameStore.getState();
    try {
      const shouldWaitAck = Boolean(this.ws && this.ws.readyState === WebSocket.OPEN);
      const ackPromise = shouldWaitAck
        ? new Promise<void>((resolve) => {
            const timer = window.setTimeout(() => resolve(), waitMs);
            this.leaveAckResolvers.push(() => {
              window.clearTimeout(timer);
              resolve();
            });
          })
        : Promise.resolve();

      try {
        if (shouldWaitAck) {
          this.leaveTable();
        } else {
          this.targetServerId = null;
          this.clearRecoveryTimer();
        }
      } catch {
        // ignore send errors when offline
      }

      await Promise.all([ackPromise, clearActiveSessionRemote(playerId)]);
    } finally {
      this.leaveInProgress = false;
    }
  }

  public async leaveTableAndDisconnect(waitMs = 500): Promise<void> {
    if (this.leaveInProgress) return;
    this.leaveInProgress = true;
    const { playerId, leaveTable, setWalletBalance } = useGameStore.getState();
    try {
      const shouldWaitAck = Boolean(this.ws && this.ws.readyState === WebSocket.OPEN);
      const ackPromise = shouldWaitAck
        ? new Promise<void>((resolve) => {
            const timer = window.setTimeout(() => resolve(), waitMs);
            this.leaveAckResolvers.push(() => {
              window.clearTimeout(timer);
              resolve();
            });
          })
        : Promise.resolve();

      try {
        if (shouldWaitAck) {
          this.leaveTable();
        } else {
          this.targetServerId = null;
          this.clearRecoveryTimer();
        }
      } catch {
        // ignore send errors when offline
      }

      await Promise.all([ackPromise, clearActiveSessionRemote(playerId)]);
    } finally {
      this.disconnect();
      leaveTable();
      this.leaveInProgress = false;
    }

    if (playerId) {
      void authFetch(`${getApiBaseUrl()}/api/wallet/balance?playerId=${encodeURIComponent(playerId)}`)
        .then((res) => (res.ok ? res.json() : null))
        .then((data) => {
          if (data && data.balance != null) {
            setWalletBalance(Number(data.balance));
          }
        })
        .catch(() => {});
    }
  }
}

export const socketClient = new GameSocketClient();
