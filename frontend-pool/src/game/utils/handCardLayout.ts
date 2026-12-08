export const HAND_CARD_SHOW_RATIO = 0.5;
export const HAND_CARD_MAX_WIDTH = 122;
export const HAND_CARD_HEIGHT_RATIO = 0.184;
export const HAND_CARD_ASPECT = 1.48;

export interface HandCardMetrics {
  cardW: number;
  cardH: number;
  overlap: number;
  gapPx: number;
}

/**
 * Computes responsive single-row hand card dimensions so cards grow large on
 * desktop/tablet AND fit cleanly without horizontal clipping on mobile landscape.
 */
export function computeHandCardMetrics({
  trayWidth,
  stageHeight,
  groupLengths,
}: {
  trayWidth: number;
  stageHeight: number;
  groupLengths: number[];
}): HandCardMetrics {
  const groupCount = Math.max(1, groupLengths.length);
  const units = groupLengths.map((n) => 1 + Math.max(0, n - 1) * HAND_CARD_SHOW_RATIO);
  const unitSum = units.reduce((sum, n) => sum + n, 0) || 1;

  const gapPx = Math.max(6, Math.min(12, Math.round(trayWidth * 0.012)));
  const gaps = Math.max(0, groupCount - 1) * gapPx;
  const avail = Math.max(80, trayWidth - 12 - gaps);
  const widthFit = avail / unitSum;
  const heightFit = stageHeight * HAND_CARD_HEIGHT_RATIO;

  const cardW = Math.min(HAND_CARD_MAX_WIDTH, widthFit, heightFit);
  const cardH = Math.round(cardW * HAND_CARD_ASPECT);
  const overlap = -(cardW * (1 - HAND_CARD_SHOW_RATIO));

  return { cardW, cardH, overlap, gapPx };
}
