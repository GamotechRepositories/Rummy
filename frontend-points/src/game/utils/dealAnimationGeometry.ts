import type { CardInstance, PlayerGameView } from '../types/game';

export interface DealTargetPoint {
  id: string;
  dest: { x: number; y: number };
}

export interface DealFlyVector {
  key: string;
  targetId: string;
  dx: number;
  dy: number;
  mx: number;
  my: number;
  rot: number;
  rotMid: number;
  delayMs: number;
}

export interface TurnCardMove {
  kind: 'DRAW_CLOSED' | 'DRAW_OPEN' | 'DISCARD';
  playerId: string;
  isSelf: boolean;
  fromSelectors: string[];
  toSelectors: string[];
  /** Shown face-up for open-pile picks and discards; closed deck draws stay null. */
  faceUpCard: CardInstance | null;
  /** Top discard card visible before this transition (keeps discard pile seamless mid-flight). */
  prevTopDiscard: CardInstance | null;
  /** True when triggered automatically on turn timeout rather than manual discard. */
  isAutoDiscard?: boolean;
}

export const DEAL_FLIGHT_MS = 460;
export const DEAL_STAGGER_MS = 120;
export const TURN_FLIGHT_MS = 340;
export const AUTO_DISCARD_FLIGHT_MS = 850;

/**
 * Center of the painted red card deck held between the dealer's hands
 * in `table-board.webp` (1746x901), matching `.casino-table-stage` 100% x 100%.
 */
export const HANDS_X = 0.4991;
export const HANDS_Y = 0.3491;
export const HANDS_LEFT_PCT = `${(HANDS_X * 100).toFixed(2)}%`;
export const HANDS_TOP_PCT = `${(HANDS_Y * 100).toFixed(2)}%`;

export function getTableRotationDegrees(): number {
  if (typeof document === 'undefined') return 0;
  try {
    const root = document.getElementById('root');
    if (root) {
      const transform = window.getComputedStyle(root).transform;
      if (transform && transform !== 'none') {
        const m = new DOMMatrix(transform);
        const deg = Math.round(Math.atan2(m.b, m.a) * (180 / Math.PI));
        return (deg + 360) % 360;
      }
    }
  } catch {
    // fallback
  }
  if (document.body.classList.contains('simulated-flipped')) return 270;
  if (document.body.classList.contains('simulated-landscape')) return 90;
  return 0;
}

/** Measures an element's center in `#game-felt-table` local (unrotated) pixel space. */
export function measurePoint(
  table: HTMLElement,
  selectors: string | string[],
): { x: number; y: number } | null {
  const list = Array.isArray(selectors) ? selectors : [selectors];
  let el: Element | null = null;
  for (const sel of list) {
    el = table.querySelector(sel);
    if (el) break;
  }
  if (!el) return null;

  const tableW = table.offsetWidth || table.clientWidth;
  const tableH = table.offsetHeight || table.clientHeight;
  const t = table.getBoundingClientRect();
  const r = el.getBoundingClientRect();

  const sx = r.left + r.width / 2;
  const sy = r.top + r.height / 2;

  const tcx = t.left + t.width / 2;
  const tcy = t.top + t.height / 2;

  const rotDeg = getTableRotationDegrees();

  if (rotDeg === 0) {
    return {
      x: sx - t.left,
      y: sy - t.top,
    };
  }

  // When rotated (e.g. simulated-landscape on iPhone / auto-rotate off):
  const dxScreen = sx - tcx;
  const dyScreen = sy - tcy;

  const rad = (rotDeg * Math.PI) / 180;
  const cos = Math.cos(rad);
  const sin = Math.sin(rad);

  const localDx = dxScreen * cos + dyScreen * sin;
  const localDy = -dxScreen * sin + dyScreen * cos;

  return {
    x: tableW / 2 + localDx,
    y: tableH / 2 + localDy,
  };
}

/** Computes card flight deltas from dealer hands center to each seat center. */
export function computeDealFlightVectors(
  tableW: number,
  tableH: number,
  targets: DealTargetPoint[],
  cardsPerPlayer: number,
): DealFlyVector[] {
  const ox = tableW * HANDS_X;
  const oy = tableH * HANDS_Y;
  const next: DealFlyVector[] = [];
  let idx = 0;
  for (let round = 0; round < cardsPerPlayer; round++) {
    for (let p = 0; p < targets.length; p++) {
      const dest = targets[p].dest;
      const dx = dest.x - ox;
      const dy = dest.y - oy;
      const rot = ((Math.atan2(dy, dx) * 180) / Math.PI) * 0.06;
      next.push({
        key: `deal-${idx}`,
        targetId: targets[p].id,
        dx,
        dy,
        mx: dx * 0.72,
        my: dy * 0.72,
        rot,
        rotMid: rot * 0.4,
        delayMs: idx * DEAL_STAGGER_MS,
      });
      idx += 1;
    }
  }
  return next;
}

export function hasNewlyDroppedOpponent(
  prev: PlayerGameView | null,
  next: PlayerGameView | null,
  dealInProgress = false,
): boolean {
  if (!prev || !next || dealInProgress) return false;
  if (prev.gameStatus !== 'IN_PROGRESS' || next.gameStatus !== 'IN_PROGRESS') return false;
  if (prev.tableId !== next.tableId || prev.gameId !== next.gameId) return false;
  if ((prev.dealNumber ?? 1) !== (next.dealNumber ?? 1)) return false;
  return next.opponents.some((opp) => {
    if (opp.status !== 'DROPPED' || opp.wrongShow) return false;
    const prevOpp = prev.opponents.find((p) => p.playerId === opp.playerId);
    return Boolean(prevOpp && prevOpp.status !== 'DROPPED');
  });
}

/**
 * Infers a single player draw/discard transition between consecutive IN_PROGRESS views
 * without exposing closed-deck opponents' cards.
 */
export function detectTurnCardTransition(
  prev: PlayerGameView | null,
  next: PlayerGameView | null,
  dealInProgress = false,
): TurnCardMove | null {
  if (!prev || !next || dealInProgress) return null;
  if (prev.gameStatus !== 'IN_PROGRESS' || next.gameStatus !== 'IN_PROGRESS') return null;
  if (prev.tableId !== next.tableId || prev.gameId !== next.gameId) return null;
  if ((prev.dealNumber ?? 1) !== (next.dealNumber ?? 1)) return null;
  if (
    typeof prev.sequence === 'number' &&
    typeof next.sequence === 'number' &&
    next.sequence <= prev.sequence
  ) {
    return null;
  }

  const seatSelectorsFor = (playerId: string, isSelf: boolean): string[] =>
    isSelf
      ? ['#seat-self']
      : [`#seat-${playerId} .opponent-card-fan`, `#seat-${playerId}`];

  const prevDiscardLen = prev.discardHistory?.length ?? (prev.topDiscard ? 1 : 0);
  const nextDiscardLen = next.discardHistory?.length ?? (next.topDiscard ? 1 : 0);

  if (
    (prev.turnPhase === 'AWAITING_DRAW' || prev.turnPhase === 'DRAW') &&
    (next.turnPhase === 'AWAITING_DISCARD' || next.turnPhase === 'DISCARD')
  ) {
    const actorId = next.activePlayerId ?? prev.activePlayerId;
    if (!actorId) return null;
    const isSelf = actorId === next.viewerPlayerId;
    const closedUnchanged = next.closedDeckRemaining === prev.closedDeckRemaining;
    const drewFromOpen =
      Boolean(prev.topDiscard) &&
      closedUnchanged &&
      (nextDiscardLen < prevDiscardLen ||
        next.topDiscard?.instanceId !== prev.topDiscard?.instanceId);

    const prevHandIds = new Set((prev.hand ?? []).map((c) => c.instanceId));
    const selfDrawnCard = isSelf
      ? ((next.drawnCardInstanceId &&
          next.hand?.find(
            (c) => c.instanceId === next.drawnCardInstanceId && !prevHandIds.has(c.instanceId),
          )) ||
          next.hand?.find((c) => !prevHandIds.has(c.instanceId)) ||
          null)
      : null;

    const toSelectors = isSelf
      ? [
          ...(selfDrawnCard ? [`#card-${selfDrawnCard.instanceId}`] : []),
          '.player-hand-tray .hand-group:last-of-type .hand-card-slot:last-child',
          '#seat-self',
        ]
      : seatSelectorsFor(actorId, isSelf);

    return drewFromOpen
      ? {
          kind: 'DRAW_OPEN',
          playerId: actorId,
          isSelf,
          fromSelectors: ['#pile-discard'],
          toSelectors,
          faceUpCard: prev.topDiscard,
          prevTopDiscard: prev.topDiscard,
        }
      : {
          kind: 'DRAW_CLOSED',
          playerId: actorId,
          isSelf,
          fromSelectors: ['#deck-closed'],
          toSelectors,
          faceUpCard: null,
          prevTopDiscard: prev.topDiscard,
        };
  }

  if (prev.turnPhase === 'AWAITING_DISCARD' && next.turnPhase === 'AWAITING_DRAW') {
    const actorId = prev.activePlayerId;
    if (!actorId || !next.topDiscard) return null;
    const discardedNewTop =
      nextDiscardLen > prevDiscardLen ||
      next.topDiscard.instanceId !== prev.topDiscard?.instanceId;
    if (!discardedNewTop) return null;

    const isSelf = actorId === next.viewerPlayerId;
    return {
      kind: 'DISCARD',
      playerId: actorId,
      isSelf,
      fromSelectors: isSelf ? [`#card-${next.topDiscard.instanceId}`, '#seat-self'] : seatSelectorsFor(actorId, false),
      toSelectors: ['#pile-discard'],
      faceUpCard: next.topDiscard,
      prevTopDiscard: prev.topDiscard,
      isAutoDiscard: Boolean(next.lastDiscardAuto),
    };
  }

  return null;
}
