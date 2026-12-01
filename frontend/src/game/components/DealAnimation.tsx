import React, { useEffect, useMemo, useRef, useState } from 'react';
import { soundEngine } from '../audio/soundEngine';
import {
  computeDealFlightVectors,
  DEAL_FLIGHT_MS as FLIGHT_MS,
  DEAL_STAGGER_MS as STAGGER_MS,
  HANDS_LEFT_PCT,
  HANDS_TOP_PCT,
  HANDS_X,
  HANDS_Y,
  type DealFlyVector as FlyCard,
  type DealTargetPoint,
} from '../utils/dealAnimationGeometry';

export type DealTarget = {
  id: string;
  /** Optional DOM selector; defaults to `#seat-${id}` */
  selector?: string;
};

type Props = {
  active: boolean;
  /** Opponents + self — cards fly in this seat order, round-robin */
  targets: DealTarget[];
  cardsPerPlayer?: number;
  /** Client epoch ms beyond which starting a delayed animation (e.g. background tab wakeup) must skip. */
  dealMaxStartAtMs?: number | null;
  /** Client epoch ms when the server's deal animation window completes. */
  dealEndsAtMs?: number | null;
  onComplete: () => void;
  /** Fired when a card reaches a seat, so that seat's count can tick up. */
  onCardLanded?: (targetId: string) => void;
};



function getTableRotationDegrees(): number {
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

function measurePoint(
  table: HTMLElement,
  selector: string
): { x: number; y: number } | null {
  const el = table.querySelector(selector);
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
  // Screen delta from table center
  const dxScreen = sx - tcx;
  const dyScreen = sy - tcy;

  // Unrotate screen deltas back into table's local coordinate space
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

export const DealAnimation: React.FC<Props> = ({
  active,
  targets,
  cardsPerPlayer = 13,
  dealMaxStartAtMs,
  dealEndsAtMs,
  onComplete,
  onCardLanded,
}) => {
  const [cards, setCards] = useState<FlyCard[]>([]);
  const [ready, setReady] = useState(false);
  const doneRef = useRef(false);
  const onCompleteRef = useRef(onComplete);
  const onCardLandedRef = useRef(onCardLanded);
  const dealMaxStartAtRef = useRef(dealMaxStartAtMs);
  const dealEndsAtRef = useRef(dealEndsAtMs);
  onCompleteRef.current = onComplete;
  onCardLandedRef.current = onCardLanded;
  dealMaxStartAtRef.current = dealMaxStartAtMs;
  dealEndsAtRef.current = dealEndsAtMs;

  const targetsKey = useMemo(() => targets.map((t) => t.id).join('|'), [targets]);

  useEffect(() => {
    if (!active || targets.length === 0) {
      setCards([]);
      setReady(false);
      doneRef.current = false;
      return;
    }

    const isWindowMissed = () =>
      (dealMaxStartAtRef.current != null && Date.now() > dealMaxStartAtRef.current) ||
      (dealEndsAtRef.current != null && Date.now() >= dealEndsAtRef.current);

    if ((typeof document !== 'undefined' && document.hidden) || isWindowMissed()) {
      doneRef.current = true;
      onCompleteRef.current();
      return;
    }

    doneRef.current = false;
    const table = document.getElementById('game-felt-table');
    if (!table) {
      onCompleteRef.current();
      return;
    }

    let finishTimer = 0;
    let raf1 = 0;
    let raf2 = 0;
    let recalcRaf = 0;
    let cancelled = false;
    let started = false;
    const soundTimeouts: number[] = [];
    const frozenTargets = targets;

    const finishEarly = () => {
      if (cancelled || doneRef.current) return;
      cancelled = true;
      window.clearTimeout(finishTimer);
      soundTimeouts.forEach((t) => window.clearTimeout(t));
      doneRef.current = true;
      onCompleteRef.current();
    };

    const measureAndUpdateCards = (): FlyCard[] | null => {
      const rotDeg = getTableRotationDegrees();
      const tableRect = table.getBoundingClientRect();

      // Local dimensions of the unrotated table stage
      const tableW =
        table.offsetWidth ||
        table.clientWidth ||
        (rotDeg === 90 || rotDeg === 270 ? tableRect.height : tableRect.width);
      const tableH =
        table.offsetHeight ||
        table.clientHeight ||
        (rotDeg === 90 || rotDeg === 270 ? tableRect.width : tableRect.height);

      if (!tableW || !tableH) return null;

      const ox = tableW * HANDS_X;
      const oy = tableH * HANDS_Y;

      // Keep the seat order from the table. Last seat in that list is dealt last.
      const circle: DealTargetPoint[] = frozenTargets.map((t) => {
        const sel = t.selector ?? `#seat-${t.id}`;
        const dest = measurePoint(table, sel) ?? { x: ox, y: oy + tableH * 0.45 };
        return { id: t.id, dest };
      });

      const computed = computeDealFlightVectors(tableW, tableH, circle, cardsPerPlayer);
      setCards(computed);
      return computed;
    };

    const start = () => {
      if (cancelled || doneRef.current || started) return;
      if ((typeof document !== 'undefined' && document.hidden) || isWindowMissed()) {
        finishEarly();
        return;
      }
      const next = measureAndUpdateCards();
      if (!next) return;

      started = true;
      setReady(true);

      // Play authentic card flick sound for every single card as it leaves dealer's deck
      next.forEach((card, i) => {
        const flick = window.setTimeout(() => {
          if (!cancelled) {
            soundEngine.playCardDeal(i);
          }
        }, card.delayMs);
        const landed = window.setTimeout(() => {
          if (!cancelled) onCardLandedRef.current?.(card.targetId);
        }, card.delayMs + Math.round(FLIGHT_MS * 0.88));
        soundTimeouts.push(flick, landed);
      });

      const flights = frozenTargets.length * cardsPerPlayer;
      const baseTotalMs = Math.max(0, flights - 1) * STAGGER_MS + FLIGHT_MS + 280;
      const totalMs =
        dealEndsAtRef.current != null
          ? Math.min(baseTotalMs, Math.max(0, dealEndsAtRef.current - Date.now()))
          : baseTotalMs;
      finishTimer = window.setTimeout(() => {
        if (!doneRef.current) {
          doneRef.current = true;
          soundEngine.playCardFan();
          onCompleteRef.current();
        }
      }, totalMs);
    };

    const scheduleRecalc = () => {
      if (cancelled || doneRef.current) return;
      if (!started) {
        start();
        return;
      }
      if (recalcRaf) cancelAnimationFrame(recalcRaf);
      recalcRaf = requestAnimationFrame(() => {
        if (!cancelled && !doneRef.current && started) {
          measureAndUpdateCards();
        }
      });
    };

    const onVisibilityChange = () => {
      if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
        if (dealEndsAtRef.current != null && Date.now() >= dealEndsAtRef.current) {
          finishEarly();
        }
      }
    };

    let resizeObserver: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      resizeObserver = new ResizeObserver(scheduleRecalc);
      resizeObserver.observe(table);
    }

    let bodyObserver: MutationObserver | null = null;
    if (typeof MutationObserver !== 'undefined' && typeof document !== 'undefined' && document.body) {
      bodyObserver = new MutationObserver(scheduleRecalc);
      bodyObserver.observe(document.body, { attributes: true, attributeFilter: ['class'] });
    }

    if (typeof window !== 'undefined') {
      window.addEventListener('resize', scheduleRecalc);
      window.addEventListener('orientationchange', scheduleRecalc);
      window.visualViewport?.addEventListener('resize', scheduleRecalc);
    }
    if (typeof document !== 'undefined') {
      document.addEventListener('fullscreenchange', scheduleRecalc);
      document.addEventListener('visibilitychange', onVisibilityChange);
    }

    raf1 = requestAnimationFrame(() => {
      raf2 = requestAnimationFrame(start);
    });

    return () => {
      cancelled = true;
      cancelAnimationFrame(raf1);
      cancelAnimationFrame(raf2);
      if (recalcRaf) cancelAnimationFrame(recalcRaf);
      window.clearTimeout(finishTimer);
      soundTimeouts.forEach((t) => window.clearTimeout(t));
      resizeObserver?.disconnect();
      bodyObserver?.disconnect();
      if (typeof window !== 'undefined') {
        window.removeEventListener('resize', scheduleRecalc);
        window.removeEventListener('orientationchange', scheduleRecalc);
        window.visualViewport?.removeEventListener('resize', scheduleRecalc);
      }
      if (typeof document !== 'undefined') {
        document.removeEventListener('fullscreenchange', scheduleRecalc);
        document.removeEventListener('visibilitychange', onVisibilityChange);
      }
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- freeze on active + targetsKey
  }, [active, targetsKey, cardsPerPlayer]);

  if (!active || !ready) return null;

  return (
    <div className="deal-anim-layer" aria-hidden>

      {/* Stock in hands — cards peel off from here */}
      <div
        className="deal-hands-stock"
        style={{ left: HANDS_LEFT_PCT, top: HANDS_TOP_PCT }}
      >
        <div className="rummy-card-back deal-stock-card deal-stock-card--a" />
        <div className="rummy-card-back deal-stock-card deal-stock-card--b" />
        <div className="rummy-card-back deal-stock-card deal-stock-card--c" />
      </div>

      {cards.map((c) => (
        <div
          key={c.key}
          className="deal-fly-card"
          style={
            {
              left: HANDS_LEFT_PCT,
              top: HANDS_TOP_PCT,
              animationDuration: `${FLIGHT_MS}ms`,
              animationDelay: `${c.delayMs}ms`,
              '--deal-dx': `${c.dx}px`,
              '--deal-dy': `${c.dy}px`,
              '--deal-mx': `${c.mx}px`,
              '--deal-my': `${c.my}px`,
              '--deal-rot': `${c.rot}deg`,
              '--deal-rot-mid': `${c.rotMid}deg`,
            } as React.CSSProperties
          }
        >
          <div className="rummy-card-back deal-fly-face" />
        </div>
      ))}
    </div>
  );
};
