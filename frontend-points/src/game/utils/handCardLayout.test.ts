import { describe, expect, it } from 'vitest';
import { computeHandCardMetrics, HAND_CARD_21_SHOW_RATIO } from './handCardLayout';

describe('computeHandCardMetrics', () => {
  it('increases hand card size substantially on mobile rotated landscape while fitting in 1 row', () => {
    const mobile = computeHandCardMetrics({
      trayWidth: 711,
      stageHeight: 373,
      groupLengths: [4, 3, 4, 2],
    });

    expect(mobile.cardW).toBeGreaterThanOrEqual(66);
    expect(mobile.cardH).toBeGreaterThanOrEqual(98);

    // Total width of all 4 groups + gaps fits inside trayWidth without horizontal clipping
    const units = [4, 3, 4, 2].reduce((acc, n) => acc + 1 + (n - 1) * 0.5, 0);
    const totalW = units * mobile.cardW + 3 * mobile.gapPx;
    expect(totalW).toBeLessThanOrEqual(711);
  });

  it('scales cleanly up to larger sizes on tablet, laptop, and desktop viewports', () => {
    const tablet = computeHandCardMetrics({
      trayWidth: 1000,
      stageHeight: 528,
      groupLengths: [4, 3, 3, 3],
    });
    const desktop = computeHandCardMetrics({
      trayWidth: 1720,
      stageHeight: 901,
      groupLengths: [4, 3, 3, 3],
    });

    expect(tablet.cardW).toBeGreaterThan(92);
    expect(tablet.cardH).toBeGreaterThan(135);
    expect(desktop.cardW).toBe(122);
    expect(desktop.cardH).toBe(Math.round(122 * 1.48));
  });

  it('enlarges 21-Card Rummy group cards vertically and horizontally while fitting 1 row cleanly', () => {
    const mobile21 = computeHandCardMetrics({
      trayWidth: 711,
      stageHeight: 373,
      groupLengths: [4, 4, 3, 4, 4, 3],
    });
    const laptop21 = computeHandCardMetrics({
      trayWidth: 960,
      stageHeight: 540,
      groupLengths: [3, 3, 3, 2, 5, 1, 4],
    });

    const units = [4, 4, 3, 4, 4, 3].reduce((acc, n) => acc + 1 + (n - 1) * HAND_CARD_21_SHOW_RATIO, 0);
    const totalW = units * mobile21.cardW + 5 * mobile21.gapPx;
    expect(totalW).toBeLessThanOrEqual(711);
    expect(mobile21.cardW).toBeGreaterThanOrEqual(50);
    expect(mobile21.cardH).toBeGreaterThanOrEqual(95);
    expect(laptop21.cardW).toBeGreaterThanOrEqual(68);
    expect(laptop21.cardH).toBeGreaterThanOrEqual(130);
  });
});
