import { useCallback, useLayoutEffect, useState } from 'react';
import { useGameStore } from '../store/useGameStore';

export function isCompactPlayViewportDimensions(width: number, height: number): boolean {
  const shortSide = Math.min(width, height);
  // Typical phone short side, or portrait width under tablet breakpoint
  return shortSide <= 720 || (width <= 900 && height > width);
}

export function resolveLandscapeMode(params: {
  enabled: boolean;
  width: number;
  height: number;
  orientationPortraitMatches: boolean;
}): {
  needsRotate: false;
  shouldSimulateLandscape: boolean;
  compact: boolean;
} {
  if (!params.enabled) {
    return { needsRotate: false, shouldSimulateLandscape: false, compact: false };
  }
  const compact = isCompactPlayViewportDimensions(params.width, params.height);
  const portrait = params.orientationPortraitMatches || params.height > params.width + 24;
  return {
    needsRotate: false,
    shouldSimulateLandscape: portrait && compact,
    compact,
  };
}

/**
 * Phone / narrow tablet play surface — NOT only mobile UA.
 * Desktop DevTools device mode + real phones both match.
 */
function isCompactPlayViewport(): boolean {
  if (typeof window === 'undefined') return false;
  return isCompactPlayViewportDimensions(window.innerWidth, window.innerHeight);
}

function isLikelyTouchOrPhone(): boolean {
  if (typeof window === 'undefined') return false;
  const ua = /Android|iPhone|iPad|iPod|Mobile|webOS|BlackBerry|IEMobile|Opera Mini/i.test(
    navigator.userAgent
  );
  const coarse = window.matchMedia('(pointer: coarse)').matches;
  return ua || coarse || isCompactPlayViewport();
}

/**
 * Try locking orientation to landscape.
 * On mobile browsers (Chromium on Android), orientation.lock() requires the
 * document to be in fullscreen mode first.
 */
export async function tryLockLandscape(): Promise<boolean> {
  if (typeof window === 'undefined') return false;

  let locked = false;

  // 1. Enter fullscreen if supported (required for screen.orientation.lock on Android)
  try {
    const doc = document as Document & {
      webkitFullscreenElement?: Element;
      mozFullScreenElement?: Element;
      msFullscreenElement?: Element;
    };
    const docEl = document.documentElement as HTMLElement & {
      webkitRequestFullscreen?: () => Promise<void>;
      mozRequestFullScreen?: () => Promise<void>;
      msRequestFullscreen?: () => Promise<void>;
    };

    const isFs = Boolean(
      doc.fullscreenElement ||
      doc.webkitFullscreenElement ||
      doc.mozFullScreenElement ||
      doc.msFullscreenElement
    );

    if (!isFs) {
      const reqFs =
        docEl.requestFullscreen ||
        docEl.webkitRequestFullscreen ||
        docEl.mozRequestFullScreen ||
        docEl.msRequestFullscreen;

      if (reqFs) {
        await reqFs.call(docEl);
      }
    }
  } catch (err) {
    console.warn('requestFullscreen warning:', err);
  }

  // 2. Lock screen orientation to landscape
  try {
    const orientation = screen.orientation as ScreenOrientation & {
      lock?: (orientation: string) => Promise<void>;
    };
    if (orientation && typeof orientation.lock === 'function') {
      await orientation.lock('landscape');
      locked = true;
    } else if ((screen as any).lockOrientation) {
      locked = Boolean((screen as any).lockOrientation('landscape'));
    } else if ((screen as any).webkitLockOrientation) {
      locked = Boolean((screen as any).webkitLockOrientation('landscape'));
    } else if ((screen as any).mozLockOrientation) {
      locked = Boolean((screen as any).mozLockOrientation('landscape'));
    }
  } catch (err) {
    console.warn('orientation.lock warning:', err);
  }

  return locked;
}

export function useRequiresLandscape(enabled: boolean) {
  const simulatedLandscape = useGameStore((s) => s.simulatedLandscape);
  const isFlipped = useGameStore((s) => s.simulatedFlipped);
  const setSimulatedLandscape = useGameStore((s) => s.setSimulatedLandscape);
  const toggleFlip = useGameStore((s) => s.toggleSimulatedFlipped);

  const [isMobile, setIsMobile] = useState(() => isLikelyTouchOrPhone());

  const initialResolved =
    typeof window === 'undefined'
      ? { needsRotate: false as const, shouldSimulateLandscape: false, compact: false }
      : resolveLandscapeMode({
          enabled,
          width: window.innerWidth,
          height: window.innerHeight,
          orientationPortraitMatches: window.matchMedia('(orientation: portrait)').matches,
        });

  const activeSimulated = Boolean(
    enabled && (simulatedLandscape || initialResolved.shouldSimulateLandscape)
  );

  const recompute = useCallback(() => {
    const mobileLike = isLikelyTouchOrPhone();
    setIsMobile(mobileLike);

    if (typeof window === 'undefined') {
      setSimulatedLandscape(false);
      return;
    }

    const resolved = resolveLandscapeMode({
      enabled,
      width: window.innerWidth,
      height: window.innerHeight,
      orientationPortraitMatches: window.matchMedia('(orientation: portrait)').matches,
    });

    // Auto-rotate portrait compact viewports straight into simulated landscape with no popup;
    // when native landscape activates (physical rotation / fullscreen lock), clear CSS rotation.
    setSimulatedLandscape(resolved.shouldSimulateLandscape);
  }, [enabled, setSimulatedLandscape]);

  useLayoutEffect(() => {
    recompute();
    const onChange = () => recompute();
    window.addEventListener('resize', onChange);
    window.addEventListener('orientationchange', onChange);
    window.visualViewport?.addEventListener('resize', onChange);
    const mqPortrait = window.matchMedia('(orientation: portrait)');
    const mqCoarse = window.matchMedia('(pointer: coarse)');
    mqPortrait.addEventListener?.('change', onChange);
    mqCoarse.addEventListener?.('change', onChange);
    return () => {
      window.removeEventListener('resize', onChange);
      window.removeEventListener('orientationchange', onChange);
      window.visualViewport?.removeEventListener('resize', onChange);
      mqPortrait.removeEventListener?.('change', onChange);
      mqCoarse.removeEventListener?.('change', onChange);
    };
  }, [recompute]);

  useLayoutEffect(() => {
    document.body.classList.remove('landscape-gate-active');
    document.body.classList.toggle(
      'mobile-landscape-play',
      Boolean(enabled && isMobile)
    );
    document.body.classList.toggle('simulated-landscape', activeSimulated);
    document.body.classList.toggle('simulated-flipped', Boolean(activeSimulated && isFlipped));

    return () => {
      document.body.classList.remove('landscape-gate-active');
      document.body.classList.remove('mobile-landscape-play');
      document.body.classList.remove('simulated-landscape');
      document.body.classList.remove('simulated-flipped');
    };
  }, [enabled, isMobile, activeSimulated, isFlipped]);

  const requestLandscape = useCallback(async () => {
    await tryLockLandscape();
    await new Promise((resolve) => setTimeout(resolve, 180));
    recompute();
  }, [recompute]);

  return {
    needsRotate: false,
    isMobile,
    simulatedLandscape: activeSimulated,
    isFlipped,
    toggleFlip,
    requestLandscape,
  };
}

