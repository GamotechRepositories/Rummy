import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { CardInstance, PlayerGameView } from '../types/game';
import { useGameStore } from '../store/useGameStore';
import { soundEngine } from '../audio/soundEngine';
import { CardView } from './CardView';
import {
  detectTurnCardTransition,
  hasNewlyDroppedOpponent,
  measurePoint,
  TURN_FLIGHT_MS,
  type TurnCardMove,
} from '../utils/dealAnimationGeometry';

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
  faceUpCard: CardInstance | null;
  cutJoker: CardInstance | null;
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
  const prevViewRef = useRef<PlayerGameView | null>(null);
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
    }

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

      const from = measurePoint(table, move.fromSelectors);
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
      const arcLift = Math.max(12, Math.hypot(dx, dy) * 0.08);
      const mx = dx * 0.5;
      const my = dy * 0.5 - arcLift;
      const rot = ((Math.atan2(dy, dx) * 180) / Math.PI) * 0.05;
      const rotMid = rot * 1.3;
      const scaleStart = move.kind === 'DISCARD' ? (move.isSelf ? 0.92 : 0.65) : 0.96;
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
        }, Math.max(0, TURN_FLIGHT_MS - 30));
        timeoutsRef.current.add(revealTimer);
      }

      const cleanupTimer = window.setTimeout(() => {
        timeoutsRef.current.delete(cleanupTimer);
        setFlights((prev) => prev.filter((item) => item.id !== id));
      }, TURN_FLIGHT_MS + 40);
      timeoutsRef.current.add(cleanupTimer);
    });
    rafsRef.current.add(rafId);
  }, [gameState, dealPlaying]);

  if (!gameState || gameState.gameStatus !== 'IN_PROGRESS' || dealPlaying || flights.length === 0) {
    return null;
  }

  return (
    <div className="turn-fly-layer" aria-hidden>
      {flights.map((f) => (
        <div
          key={f.id}
          className="turn-fly-card"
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
            } as React.CSSProperties
          }
        >
          {f.faceUpCard ? (
            <CardView
              card={f.faceUpCard}
              wildJoker={f.cutJoker}
              size="normal"
              disableId
              className="turn-fly-face"
            />
          ) : (
            <div className="rummy-card-back turn-fly-face turn-fly-face--back" />
          )}
        </div>
      ))}
    </div>
  );
};
