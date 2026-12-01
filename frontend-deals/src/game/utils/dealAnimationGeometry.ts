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

export const DEAL_FLIGHT_MS = 460;
export const DEAL_STAGGER_MS = 120;

/**
 * Center of the painted red card deck held between the dealer's hands
 * in `table-board.webp` (1746x901), matching `.casino-table-stage` 100% x 100%.
 */
export const HANDS_X = 0.4991;
export const HANDS_Y = 0.3491;
export const HANDS_LEFT_PCT = `${(HANDS_X * 100).toFixed(2)}%`;
export const HANDS_TOP_PCT = `${(HANDS_Y * 100).toFixed(2)}%`;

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
