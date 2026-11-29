import React from 'react';
import { useLandscapeGate } from '../components/LandscapeGate';

/**
 * Converts physical touch deltas (`prev - curr`) into visual `scrollTop` / `scrollLeft`
 * deltas under CSS rotation:
 * - 90deg clockwise (!isFlipped): visual +Y (down) = physical -X, visual +X (right) = physical +Y
 * - 270deg clockwise (isFlipped): visual +Y (down) = physical +X, visual +X (right) = physical -Y
 */
export function mapSimulatedTouchDeltas(
  physDx: number,
  physDy: number,
  isFlipped: boolean
): { deltaY: number; deltaX: number } {
  return {
    deltaY: isFlipped ? physDx : -physDx,
    deltaX: isFlipped ? -physDy : physDy,
  };
}

function findHorizontalScroller(start: EventTarget | null, boundary: HTMLElement): HTMLElement | null {
  let cur = start instanceof HTMLElement ? start : null;
  while (cur && cur !== boundary) {
    if (cur.scrollWidth > cur.clientWidth + 2) {
      const overflowX = window.getComputedStyle(cur).overflowX;
      if (overflowX === 'auto' || overflowX === 'scroll') {
        return cur;
      }
    }
    cur = cur.parentElement;
  }
  return null;
}

/**
 * Ensures smooth, reliable scrolling inside modal dialog cards, sheets, and pages on:
 * 1. iPhone Safari / Auto-Rotate-Off Android (translates touch gestures across 90° / 270° rotated
 *    simulated-landscape coordinates, and prevents iOS Safari rubber-band page cancellation).
 * 2. Desktop Browser & Mobile Chrome (translates mouse wheel & touch delta across all orientations).
 */
export function useModalScroll<T extends HTMLElement = HTMLDivElement>() {
  const { simulatedLandscape, isFlipped } = useLandscapeGate();
  const touchStart = React.useRef({ x: 0, y: 0, originX: 0, originY: 0, dragged: false, isTracking: false });
  const ref = React.useRef<T | null>(null);
  const [node, setNode] = React.useState<T | null>(null);

  const containerRef = React.useCallback((el: T | null) => {
    ref.current = el;
    setNode(el);
  }, []);

  const handleScrollDelta = React.useCallback(
    (target: HTMLElement, rawDeltaX: number, rawDeltaY: number) => {
      const delta = simulatedLandscape
        ? mapSimulatedTouchDeltas(rawDeltaX, rawDeltaY, isFlipped).deltaY
        : rawDeltaY;

      if (delta !== 0 && target.scrollHeight > target.clientHeight) {
        target.scrollTop += delta;
        return true;
      }
      return false;
    },
    [simulatedLandscape, isFlipped]
  );

  // JSX Synthetic Event Handlers (fallback only when ref isn't attached and simulatedLandscape is active)
  const onTouchStart = React.useCallback((e: React.TouchEvent<HTMLElement>) => {
    if (ref.current || !simulatedLandscape || !e.touches[0]) return;
    const tx = e.touches[0].clientX;
    const ty = e.touches[0].clientY;
    touchStart.current = {
      x: tx,
      y: ty,
      originX: tx,
      originY: ty,
      dragged: false,
      isTracking: true,
    };
  }, [simulatedLandscape]);

  const onTouchMove = React.useCallback(
    (e: React.TouchEvent<HTMLElement>) => {
      if (ref.current || !simulatedLandscape) return;
      if (!touchStart.current.isTracking || !e.touches[0]) return;
      const target = e.currentTarget;
      if (!target) return;
      const touch = e.touches[0];
      if (!touchStart.current.dragged) {
        const totalDist = Math.hypot(
          touch.clientX - touchStart.current.originX,
          touch.clientY - touchStart.current.originY
        );
        if (totalDist <= 6) return;
        touchStart.current.dragged = true;
      }
      const dx = touchStart.current.x - touch.clientX;
      const dy = touchStart.current.y - touch.clientY;

      const scrolled = handleScrollDelta(target, dx, dy);
      if (scrolled) {
        touchStart.current.x = touch.clientX;
        touchStart.current.y = touch.clientY;
        e.stopPropagation();
      }
    },
    [handleScrollDelta, simulatedLandscape]
  );

  const onTouchEnd = React.useCallback(() => {
    touchStart.current.isTracking = false;
    touchStart.current.dragged = false;
  }, []);

  const onWheel = React.useCallback(
    (e: React.WheelEvent<HTMLElement>) => {
      if (ref.current) return;
      const target = e.currentTarget;
      if (!target) return;
      // In desktop browser or simulated landscape, determine dominant wheel delta
      const dominantDelta = Math.abs(e.deltaY) >= Math.abs(e.deltaX) ? e.deltaY : e.deltaX;
      if (dominantDelta !== 0 && target.scrollHeight > target.clientHeight) {
        target.scrollTop += dominantDelta;
      }
    },
    []
  );

  // Active Native Listeners with passive: false only when simulatedLandscape rotates coordinates
  React.useEffect(() => {
    const el = node;
    if (!el || !simulatedLandscape) return;

    let originX = 0;
    let originY = 0;
    let lastX = 0;
    let lastY = 0;
    let axis: 'v' | 'h' | null = null;
    let tracking = false;
    let hScroller: HTMLElement | null = null;

    const nativeTouchStart = (e: TouchEvent) => {
      if (!e.touches[0]) return;
      originX = e.touches[0].clientX;
      originY = e.touches[0].clientY;
      lastX = originX;
      lastY = originY;
      axis = null;
      tracking = true;
      hScroller = findHorizontalScroller(e.target, el);
    };

    const nativeTouchMove = (e: TouchEvent) => {
      if (!tracking || !e.touches[0]) return;
      const touch = e.touches[0];
      if (!axis) {
        if (Math.hypot(touch.clientX - originX, touch.clientY - originY) <= 6) {
          return;
        }
        const total = mapSimulatedTouchDeltas(originX - touch.clientX, originY - touch.clientY, isFlipped);
        axis = hScroller && Math.abs(total.deltaX) > Math.abs(total.deltaY) * 1.15 ? 'h' : 'v';
      }

      const physDx = lastX - touch.clientX;
      const physDy = lastY - touch.clientY;
      lastX = touch.clientX;
      lastY = touch.clientY;

      const { deltaY, deltaX } = mapSimulatedTouchDeltas(physDx, physDy, isFlipped);

      if (axis === 'h' && hScroller) {
        if (deltaX !== 0) {
          hScroller.scrollLeft += deltaX;
        }
        if (e.cancelable) {
          e.preventDefault();
        }
        return;
      }

      if (axis === 'v' && el.scrollHeight > el.clientHeight) {
        if (deltaY !== 0) {
          el.scrollTop += deltaY;
        }
        if (e.cancelable) {
          e.preventDefault();
        }
      }
    };

    const nativeTouchEnd = () => {
      tracking = false;
      axis = null;
      hScroller = null;
    };

    const nativeWheel = (e: WheelEvent) => {
      const delta = Math.abs(e.deltaY) >= Math.abs(e.deltaX) ? e.deltaY : e.deltaX;
      if (delta !== 0 && el.scrollHeight > el.clientHeight) {
        el.scrollTop += delta;
        if (e.cancelable) {
          e.preventDefault();
        }
      }
    };

    el.addEventListener('touchstart', nativeTouchStart, { passive: true });
    el.addEventListener('touchmove', nativeTouchMove, { passive: false });
    el.addEventListener('touchend', nativeTouchEnd, { passive: true });
    el.addEventListener('touchcancel', nativeTouchEnd, { passive: true });
    el.addEventListener('wheel', nativeWheel, { passive: false });

    return () => {
      el.removeEventListener('touchstart', nativeTouchStart);
      el.removeEventListener('touchmove', nativeTouchMove);
      el.removeEventListener('touchend', nativeTouchEnd);
      el.removeEventListener('touchcancel', nativeTouchEnd);
      el.removeEventListener('wheel', nativeWheel);
    };
  }, [node, simulatedLandscape, isFlipped]);

  return { containerRef, ref, onTouchStart, onTouchMove, onTouchEnd, onWheel };
}
