import { describe, expect, it } from 'vitest';
import { mapSimulatedTouchDeltas } from './useModalScroll';

describe('mapSimulatedTouchDeltas', () => {
  it('scrolls down when swiping visually up under 90deg clockwise rotation', () => {
    // Visual up = physical left -> right, so clientX increases and physDx = prevX - currX < 0
    const { deltaY } = mapSimulatedTouchDeltas(-120, 0, false);
    expect(deltaY).toBe(120);
  });

  it('scrolls up when swiping visually down under 90deg clockwise rotation', () => {
    const { deltaY } = mapSimulatedTouchDeltas(85, 0, false);
    expect(deltaY).toBe(-85);
  });

  it('scrolls down when swiping visually up under 270deg flipped rotation', () => {
    // Visual up = physical right -> left, so clientX decreases and physDx = prevX - currX > 0
    const { deltaY } = mapSimulatedTouchDeltas(120, 0, true);
    expect(deltaY).toBe(120);
  });

  it('maps horizontal table swipes in both 90deg and 270deg orientations', () => {
    // 90deg: visual left swipe (to scroll table right) moves physical bottom -> top, physDy > 0
    expect(mapSimulatedTouchDeltas(0, 60, false).deltaX).toBe(60);
    // 270deg: visual left swipe moves physical top -> bottom, physDy < 0
    expect(mapSimulatedTouchDeltas(0, -60, true).deltaX).toBe(60);
  });
});
