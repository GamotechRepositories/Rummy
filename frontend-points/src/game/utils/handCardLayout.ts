export const HAND_CARD_SHOW_RATIO = 0.5;
export const HAND_CARD_21_SHOW_RATIO = 0.42;
export const HAND_CARD_MAX_WIDTH = 122;
export const HAND_CARD_HEIGHT_RATIO = 0.184;
export const HAND_CARD_ASPECT = 1.48;
export const HAND_CARD_21_MAX_ASPECT = 1.88;

export interface HandCardMetrics {
  cardW: number;
  cardH: number;
  overlap: number;
  gapPx: number;
}

/**
 * Computes responsive single-row hand card dimensions so cards grow large on
 * desktop/tablet AND fit cleanly without horizontal clipping on mobile landscape.
 * In 21-Card mode, tighter tuck overlap and taller card height close the vertical
 * gap beneath the center draw/discard piles while still fitting all 21+ cards.
 */
export function computeHandCardMetrics({
  trayWidth,
  stageHeight,
  groupLengths,
  is21Card,
}: {
  trayWidth: number;
  stageHeight: number;
  groupLengths: number[];
  is21Card?: boolean;
}): HandCardMetrics {
  const totalCards = groupLengths.reduce((sum, n) => sum + n, 0);
  const rummy21 = is21Card ?? totalCards > 15;
  const showRatio = rummy21 ? HAND_CARD_21_SHOW_RATIO : HAND_CARD_SHOW_RATIO;

  const groupCount = Math.max(1, groupLengths.length);
  const units = groupLengths.map((n) => 1 + Math.max(0, n - 1) * showRatio);
  const unitSum = units.reduce((sum, n) => sum + n, 0) || 1;

  const gapPx = rummy21
    ? Math.max(4, Math.min(8, Math.round(trayWidth * 0.007)))
    : Math.max(6, Math.min(12, Math.round(trayWidth * 0.012)));
  const gaps = Math.max(0, groupCount - 1) * gapPx;
  const avail = Math.max(80, trayWidth - (rummy21 ? 10 : 12) - gaps);
  const widthFit = avail / unitSum;
  const heightFit = stageHeight * HAND_CARD_HEIGHT_RATIO;

  const cardW = Math.min(HAND_CARD_MAX_WIDTH, widthFit, heightFit);
  const baseHeight = cardW * HAND_CARD_ASPECT;
  const cardH = rummy21
    ? Math.round(
        Math.max(
          baseHeight,
          Math.min(
            cardW * HAND_CARD_21_MAX_ASPECT,
            stageHeight * 0.265,
            HAND_CARD_MAX_WIDTH * HAND_CARD_ASPECT * 1.05,
          ),
        ),
      )
    : Math.round(baseHeight);
  const overlap = -(cardW * (1 - showRatio));

  return { cardW, cardH, overlap, gapPx };
}
