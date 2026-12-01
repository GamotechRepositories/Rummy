import { describe, expect, it } from 'vitest';
import {
  HANDS_LEFT_PCT,
  HANDS_TOP_PCT,
  HANDS_X,
  HANDS_Y,
  computeDealFlightVectors,
} from '../utils/dealAnimationGeometry';
import { useGameStore } from '../store/useGameStore';

describe('DealAnimation dealer hand alignment', () => {
  it('anchors dealer stock and flight origins to the painted deck center percentage', () => {
    expect(HANDS_X).toBeCloseTo(0.4991, 4);
    expect(HANDS_Y).toBeCloseTo(0.3491, 4);
    expect(HANDS_LEFT_PCT).toBe('49.91%');
    expect(HANDS_TOP_PCT).toBe('34.91%');
  });

  it('recomputes flight vectors proportionally when stage resizes from portrait to simulated landscape', () => {
    const portraitCards = computeDealFlightVectors(
      395,
      204,
      [
        { id: 'self', dest: { x: 197.5, y: 163.2 } },
        { id: 'opp1', dest: { x: 40, y: 90 } },
      ],
      13,
    );

    const landscapeCards = computeDealFlightVectors(
      739,
      381,
      [
        { id: 'self', dest: { x: 369.5, y: 304.8 } },
        { id: 'opp1', dest: { x: 75, y: 168 } },
      ],
      13,
    );

    expect(portraitCards).toHaveLength(26);
    expect(landscapeCards).toHaveLength(26);
    expect(landscapeCards[0].key).toBe(portraitCards[0].key);
    expect(landscapeCards[0].delayMs).toBe(portraitCards[0].delayMs);

    const expectedOx = 739 * HANDS_X;
    const expectedOy = 381 * HANDS_Y;
    expect(landscapeCards[0].dx).toBeCloseTo(369.5 - expectedOx, 3);
    expect(landscapeCards[0].dy).toBeCloseTo(304.8 - expectedOy, 3);
    expect(landscapeCards[1].dx).toBeCloseTo(75 - expectedOx, 3);
    expect(landscapeCards[1].dy).toBeCloseTo(168 - expectedOy, 3);
  });

  it('preserves simulated landscape preference across private/tournament table transitions', () => {
    const store = useGameStore.getState();
    store.setSimulatedLandscape(true);
    store.toggleSimulatedFlipped();
    expect(useGameStore.getState().simulatedLandscape).toBe(true);
    expect(useGameStore.getState().simulatedFlipped).toBe(true);

    useGameStore.getState().switchTableSession('TBL_PRV_TEST_01');
    expect(useGameStore.getState().simulatedLandscape).toBe(true);
    expect(useGameStore.getState().simulatedFlipped).toBe(true);

    useGameStore.getState().switchTableSession('TBL_TRN_TEST_01');
    expect(useGameStore.getState().simulatedLandscape).toBe(true);

    useGameStore.getState().setSimulatedLandscape(false);
    expect(useGameStore.getState().simulatedLandscape).toBe(false);
    expect(useGameStore.getState().simulatedFlipped).toBe(false);
  });
});
