import { describe, expect, it } from 'vitest';
import { resolveLandscapeMode } from './useRequiresLandscape';

describe('resolveLandscapeMode', () => {
  it('auto-rotates Android, iPhone, and browser DevTools portrait viewports directly without popup', () => {
    const viewports = [
      { width: 390, height: 723, orientationPortraitMatches: true }, // DevTools screenshot size
      { width: 360, height: 800, orientationPortraitMatches: true }, // Android phone upright
      { width: 430, height: 932, orientationPortraitMatches: true }, // iPhone Pro Max upright
      { width: 768, height: 1024, orientationPortraitMatches: false }, // iPad portrait via dimensions fallback
    ];

    for (const vp of viewports) {
      expect(resolveLandscapeMode({ enabled: true, ...vp })).toEqual({
        needsRotate: false,
        shouldSimulateLandscape: true,
        compact: true,
      });
    }
  });

  it('switches cleanly to native landscape when phone/browser is horizontal', () => {
    expect(
      resolveLandscapeMode({
        enabled: true,
        width: 844,
        height: 390,
        orientationPortraitMatches: false,
      })
    ).toEqual({
      needsRotate: false,
      shouldSimulateLandscape: false,
      compact: true,
    });

    expect(
      resolveLandscapeMode({
        enabled: true,
        width: 1440,
        height: 900,
        orientationPortraitMatches: false,
      })
    ).toEqual({
      needsRotate: false,
      shouldSimulateLandscape: false,
      compact: false,
    });
  });

  it('never rotates when disabled (Lobby Hub) or on large wide-portrait desktop monitors', () => {
    expect(
      resolveLandscapeMode({
        enabled: false,
        width: 390,
        height: 844,
        orientationPortraitMatches: true,
      })
    ).toEqual({
      needsRotate: false,
      shouldSimulateLandscape: false,
      compact: false,
    });

    expect(
      resolveLandscapeMode({
        enabled: true,
        width: 960,
        height: 1050,
        orientationPortraitMatches: true,
      })
    ).toEqual({
      needsRotate: false,
      shouldSimulateLandscape: false,
      compact: false,
    });
  });
});
