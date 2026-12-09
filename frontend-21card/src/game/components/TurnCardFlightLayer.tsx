import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { CardInstance, PlayerGameView } from '../types/game';
import { useGameStore } from '../store/useGameStore';
import { soundEngine } from '../audio/soundEngine';
import { CardView } from './CardView';
import {
  AUTO_DISCARD_FLIGHT_MS,
  detectTurnCardTransition,
  getTableRotationDegrees,
  hasNewlyDroppedOpponent,
  measurePoint,
  TURN_FLIGHT_MS,
  type TurnCardMove,
} from '../utils/dealAnimationGeometry';

function formatShortCardLabel(card: CardInstance): string {
  if (card.printedJoker || card.rank === 'JOKER') return 'Joker';
  const rankMap: Record<string, string> = {
    ACE: 'A', TWO: '2', THREE: '3', FOUR: '4', FIVE: '5', SIX: '6', SEVEN: '7',
    EIGHT: '8', NINE: '9', TEN: '10', JACK: 'J', QUEEN: 'Q', KING: 'K',
  };
  const suitMap: Record<string, string> = {
    SPADES: '♠', HEARTS: '♥', DIAMONDS: '♦', CLUBS: '♣',
  };
  return `${rankMap[card.rank] ?? card.rank}${suitMap[card.suit] ?? ''}`;
}

function measureRectCenterInTable(table: HTMLElement, r: { left: number; top: number; width: number; height: number }): { x: number; y: number } {
  const tableW = table.offsetWidth || table.clientWidth;
  const tableH = table.offsetHeight || table.clientHeight;
  const t = table.getBoundingClientRect();
  const sx = r.left + r.width / 2;
  const sy = r.top + r.height / 2;
  const rotDeg = getTableRotationDegrees();
  if (rotDeg === 0) {
    return { x: sx - t.left, y: sy - t.top };
  }
  const tcx = t.left + t.width / 2;
  const tcy = t.top + t.height / 2;
  const rad = (rotDeg * Math.PI) / 180;
  const cos = Math.cos(rad);
  const sin = Math.sin(rad);
  const dxScreen = sx - tcx;
  const dyScreen = sy - tcy;
  return {
    x: tableW / 2 + (dxScreen * cos + dyScreen * sin),
    y: tableH / 2 + (-dxScreen * sin + dyScreen * cos),
  };
}

interface TurnCardFlightLayerProps {
  gameState: PlayerGameView | null;
  dealPlaying: boolean;
}

interface ActiveTurnFlight {
  id: number;
  fromX: number;
  fromY: number;
  dx: number;
  dy: number;
  mx: number;
  my: number;
  rot: number;
  rotMid: number;
  scaleStart: number;
  scaleEnd: number;
  durationMs: number;
  isAutoDiscard: boolean;
  faceUpCard: CardInstance | null;
  cutJoker: CardInstance | null;
}

interface AutoDiscardNotice {
  id: number;
  text: string;
}

function clearDiscardOverlayIfMatching(move: TurnCardMove): void {
  if (move.kind !== 'DISCARD' || !move.faceUpCard) return;
  const cur = useGameStore.getState().pendingDiscardOverlay;
  if (cur && cur.cardId === move.faceUpCard.instanceId) {
    useGameStore.getState().setPendingDiscardOverlay(null);
  }
}

export const TurnCardFlightLayer: React.FC<TurnCardFlightLayerProps> = ({
  gameState,
  dealPlaying,
}) => {
  const [flights, setFlights] = useState<ActiveTurnFlight[]>([]);
  const [autoNotice, setAutoNotice] = useState<AutoDiscardNotice | null>(null);
  const prevViewRef = useRef<PlayerGameView | null>(null);
  const cachedHandPointsRef = useRef<Map<string, { x: number; y: number }>>(new Map());
  const flightSeqRef = useRef(0);
  const timeoutsRef = useRef<Set<number>>(new Set());
  const rafsRef = useRef<Set<number>>(new Set());

  useEffect(() => {
    const timers = timeoutsRef.current;
    const rafs = rafsRef.current;
    return () => {
      timers.forEach((t) => window.clearTimeout(t));
      timers.clear();
      rafs.forEach((r) => window.cancelAnimationFrame(r));
      rafs.clear();
      useGameStore.getState().setPendingDiscardOverlay(null);
    };
  }, []);

  useEffect(() => {
    if (!gameState || gameState.gameStatus !== 'IN_PROGRESS' || dealPlaying) {
      return;
    }
    const table = document.getElementById('game-felt-table');
    if (!table) return;
    const nextMap = new Map<string, { x: number; y: number }>();
    table.querySelectorAll<HTMLElement>('.player-hand-tray [data-card-id]').forEach((slot) => {
      const cid = slot.dataset.cardId;
      if (!cid) return;
      nextMap.set(cid, measureRectCenterInTable(table, slot.getBoundingClientRect()));
    });
    if (nextMap.size > 0) {
      cachedHandPointsRef.current = nextMap;
    }
  });

  useLayoutEffect(() => {
    const prevView = prevViewRef.current;
    prevViewRef.current = gameState;

    if (!gameState || gameState.gameStatus !== 'IN_PROGRESS') {
      if (useGameStore.getState().pendingDiscardOverlay) {
        useGameStore.getState().setPendingDiscardOverlay(null);
      }
      return;
    }

    const isPageHidden = typeof document !== 'undefined' && document.hidden;
    const becameMyTurn = Boolean(
      !dealPlaying &&
        !isPageHidden &&
        prevView &&
        prevView.gameStatus === 'IN_PROGRESS' &&
        !prevView.isMyTurn &&
        gameState.isMyTurn &&
        !gameState.viewerDropped &&
        !gameState.viewerIsEliminated,
    );

    const newlyDroppedOpponent =
      !isPageHidden && !dealPlaying && hasNewlyDroppedOpponent(prevView, gameState, dealPlaying);
    if (newlyDroppedOpponent) {
      soundEngine.play('drop');
      soundEngine.playVoiceClip('dropped');
    }

    const move = detectTurnCardTransition(prevView, gameState, dealPlaying);
    if (!move || isPageHidden) {
      if (newlyDroppedOpponent && becameMyTurn) {
        soundEngine.playTurnPrompt(true);
      }
      return;
    }
    if (newlyDroppedOpponent && becameMyTurn && move.kind !== 'DISCARD') {
      soundEngine.playTurnPrompt(true);
    }

    if (!move.isSelf) {
      const launchSound =
        move.kind === 'DISCARD'
          ? 'throw'
          : move.kind === 'DRAW_OPEN'
            ? 'pickOpen'
            : 'draw';
      soundEngine.play(launchSound);
    }

    if (move.kind === 'DISCARD' && move.faceUpCard) {
      useGameStore.getState().setPendingDiscardOverlay({
        cardId: move.faceUpCard.instanceId,
        prevTopDiscard: move.prevTopDiscard,
      });
      if (move.isAutoDiscard && !isPageHidden) {
        const cardText = formatShortCardLabel(move.faceUpCard);
        const actorName = move.isSelf
          ? null
          : gameState.opponents.find((o) => o.playerId === move.playerId)?.displayName || 'Player';
        const noticeId = ++flightSeqRef.current;
        setAutoNotice({
          id: noticeId,
          text: move.isSelf ? `Time out · ${cardText} auto-discarded` : `${actorName} timed out · ${cardText} auto-discarded`,
        });
        const noticeTimer = window.setTimeout(() => {
          timeoutsRef.current.delete(noticeTimer);
          setAutoNotice((cur) => (cur?.id === noticeId ? null : cur));
        }, 2500);
        timeoutsRef.current.add(noticeTimer);
      }
    }

    const cachedFrom =
      move.kind === 'DISCARD' && move.isSelf && move.faceUpCard
        ? (cachedHandPointsRef.current.get(move.faceUpCard.instanceId) ?? null)
        : null;
    const isAutoDiscard = Boolean(move.kind === 'DISCARD' && move.isAutoDiscard);
    const flightDurationMs = isAutoDiscard ? AUTO_DISCARD_FLIGHT_MS : TURN_FLIGHT_MS;

    const rafId = window.requestAnimationFrame(() => {
      rafsRef.current.delete(rafId);
      const table = document.getElementById('game-felt-table');
      if (!table) {
        clearDiscardOverlayIfMatching(move);
        if (move.kind === 'DISCARD' && move.faceUpCard) {
          soundEngine.playCardCallout(move.faceUpCard, !move.isSelf);
        }
        if (becameMyTurn && move.kind === 'DISCARD') {
          soundEngine.playTurnPrompt(true);
        }
        return;
      }

      const from = cachedFrom ?? measurePoint(table, move.fromSelectors);
      const to = measurePoint(table, move.toSelectors);
      if (!from || !to) {
        clearDiscardOverlayIfMatching(move);
        if (move.kind === 'DISCARD' && move.faceUpCard) {
          soundEngine.playCardCallout(move.faceUpCard, !move.isSelf);
        }
        if (becameMyTurn && move.kind === 'DISCARD') {
          soundEngine.playTurnPrompt(true);
        }
        return;
      }

      const dx = to.x - from.x;
      const dy = to.y - from.y;
      const arcLift = Math.max(isAutoDiscard ? 28 : 12, Math.hypot(dx, dy) * (isAutoDiscard ? 0.14 : 0.08));
      const mx = dx * 0.5;
      const my = dy * 0.5 - arcLift;
      const rot = ((Math.atan2(dy, dx) * 180) / Math.PI) * 0.05;
      const rotMid = rot * 1.3;
      const scaleStart = move.kind === 'DISCARD' ? (move.isSelf ? 0.94 : 0.68) : 0.96;
      const scaleEnd = move.kind === 'DISCARD' ? 1 : (move.isSelf ? 0.9 : 0.65);

      const id = ++flightSeqRef.current;
      const flight: ActiveTurnFlight = {
        id,
        fromX: from.x,
        fromY: from.y,
        dx,
        dy,
        mx,
        my,
        rot,
        rotMid,
        scaleStart,
        scaleEnd,
        durationMs: flightDurationMs,
        isAutoDiscard,
        faceUpCard: move.faceUpCard,
        cutJoker: gameState.cutJoker ?? null,
      };

      setFlights((prev) => [...prev.slice(-4), flight]);

      if (move.kind === 'DISCARD' && move.faceUpCard) {
        const landedCard = move.faceUpCard;
        const revealTimer = window.setTimeout(() => {
          timeoutsRef.current.delete(revealTimer);
          clearDiscardOverlayIfMatching(move);
          soundEngine.playCardCallout(landedCard, !move.isSelf);
          if (becameMyTurn) {
            soundEngine.playTurnPrompt(true);
          }
        }, Math.max(0, flightDurationMs - 30));
        timeoutsRef.current.add(revealTimer);
      }

      const cleanupTimer = window.setTimeout(() => {
        timeoutsRef.current.delete(cleanupTimer);
        setFlights((prev) => prev.filter((item) => item.id !== id));
      }, flightDurationMs + 50);
      timeoutsRef.current.add(cleanupTimer);
    });
    rafsRef.current.add(rafId);
  }, [gameState, dealPlaying]);

  if (!gameState || gameState.gameStatus !== 'IN_PROGRESS' || dealPlaying || (flights.length === 0 && !autoNotice)) {
    return null;
  }

  return (
    <div className="turn-fly-layer" aria-hidden>
      {autoNotice && (
        <div className="auto-discard-toast" role="status">
          {autoNotice.text}
        </div>
      )}
      {flights.map((f) => (
        <div
          key={f.id}
          className={`turn-fly-card${f.isAutoDiscard ? ' turn-fly-card--auto' : ''}`}
          style={
            {
              left: f.fromX,
              top: f.fromY,
              '--fly-dx': `${f.dx}px`,
              '--fly-dy': `${f.dy}px`,
              '--fly-mx': `${f.mx}px`,
              '--fly-my': `${f.my}px`,
              '--fly-rot': `${f.rot}deg`,
              '--fly-rot-mid': `${f.rotMid}deg`,
              '--fly-scale-start': f.scaleStart,
              '--fly-scale-end': f.scaleEnd,
              '--fly-duration': `${f.durationMs}ms`,
            } as React.CSSProperties
          }
        >
          {f.faceUpCard ? (
            <>
              <CardView
                card={f.faceUpCard}
                wildJoker={f.cutJoker}
                size="normal"
                disableId
                className="turn-fly-face"
              />
              {f.isAutoDiscard && <span className="turn-fly-auto-tag">AUTO</span>}
            </>
          ) : (
            <div className="rummy-card-back turn-fly-face turn-fly-face--back" />
          )}
        </div>
      ))}
    </div>
  );
};
