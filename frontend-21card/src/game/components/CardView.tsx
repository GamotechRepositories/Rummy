import React from 'react';
import type { CardInstance, Rank, Suit } from '../types/game';
import { isJoker } from '../rules/clientValidator';

interface CardViewProps {
  card: CardInstance;
  wildJoker: CardInstance | null;
  isSelected?: boolean;
  isNew?: boolean;
  onClick?: () => void;
  onDoubleClick?: () => void;
  isDraggable?: boolean;
  onDragStart?: (e: React.DragEvent<HTMLDivElement>) => void;
  onDragEnd?: (e: React.DragEvent<HTMLDivElement>) => void;
  className?: string;
  size?: 'normal' | 'small' | 'large';
  disableId?: boolean;
}

const SUIT_SYMBOLS: Record<Suit, string> = {
  HEARTS: '♥',
  DIAMONDS: '♦',
  CLUBS: '♣',
  SPADES: '♠',
  NONE: '★',
};

const RANK_SHORT: Record<Rank, string> = {
  TWO: '2',
  THREE: '3',
  FOUR: '4',
  FIVE: '5',
  SIX: '6',
  SEVEN: '7',
  EIGHT: '8',
  NINE: '9',
  TEN: '10',
  JACK: 'J',
  QUEEN: 'Q',
  KING: 'K',
  ACE: 'A',
  JOKER: 'JKR',
};

export const CardView: React.FC<CardViewProps> = React.memo(({
  card,
  wildJoker,
  isSelected = false,
  isNew = false,
  onClick,
  onDoubleClick,
  isDraggable = false,
  onDragStart,
  onDragEnd,
  className = '',
  size = 'normal',
  disableId = false,
}) => {
  const isRed = card.suit === 'HEARTS' || card.suit === 'DIAMONDS';
  const suitChar = SUIT_SYMBOLS[card.suit] || '';
  const rankStr = RANK_SHORT[card.rank] || '';
  const joker = isJoker(card, wildJoker);
  const isPrinted = card.printedJoker;
  const isWildNonPrinted = joker && !isPrinted;
  // PlayerHand moves cards with pointer events on mouse and touch.
  const useNativeDrag = false;

  const cornerMarks = isPrinted ? (
    <span className="card-corner-rank card-corner-rank--jkr">JKR</span>
  ) : (
    <>
      <span
        className={`card-corner-rank${rankStr.length > 1 ? ' card-corner-rank--wide' : ''}`}
      >
        {rankStr}
      </span>
      <span className="card-corner-suit">{suitChar}</span>
    </>
  );

  return (
    <div
      id={disableId ? undefined : `card-${card.instanceId}`}
      className={[
        'rummy-card',
        size !== 'normal' ? `rummy-card--${size}` : '',
        isSelected ? 'selected' : '',
        isNew ? 'rummy-card--new' : '',
        isDraggable ? 'is-draggable' : '',
        isPrinted ? 'rummy-card--printed-joker' : isWildNonPrinted ? 'rummy-card--wild-joker' : '',
        isRed ? 'is-red' : 'is-black',
        className,
      ]
        .filter(Boolean)
        .join(' ')}
      style={{
        cursor: isDraggable ? 'grab' : onClick ? 'pointer' : undefined,
      }}
      draggable={useNativeDrag}
      onDragStart={useNativeDrag ? onDragStart : undefined}
      onDragEnd={useNativeDrag ? onDragEnd : undefined}
      onClick={onClick}
      onDoubleClick={onDoubleClick}
      role="button"
      tabIndex={0}
      aria-label={isPrinted ? 'Printed Joker' : `${card.rank} of ${card.suit}${isWildNonPrinted ? ' (Wild Joker)' : ''}`}
    >
      {isNew && (
        <span className="card-new-badge" aria-label="Newly drawn card">
          NEW
        </span>
      )}

      {joker && (
        <div
          className={`card-wild-badge${isPrinted ? ' card-wild-badge--printed' : ''}`}
          title={isPrinted ? 'Printed Joker' : 'Wild Joker'}
          aria-label={isPrinted ? 'Printed Joker' : 'Wild Joker'}
        >
          <img
            src="/joker-icon.webp"
            alt=""
            aria-hidden="true"
            className="card-wild-badge-icon"
            draggable={false}
          />
        </div>
      )}

      <div className="card-corner card-corner--tl">{cornerMarks}</div>
      {isPrinted ? (
        <img
          src="/printed-joker.webp"
          alt=""
          aria-hidden="true"
          className="card-printed-joker-art"
          draggable={false}
        />
      ) : (
        <>
          {isWildNonPrinted && (
            <img
              src="/printed-joker.webp"
              alt=""
              aria-hidden="true"
              className="card-wild-watermark"
              draggable={false}
            />
          )}
          <div className="card-center-pip" aria-hidden>
            {suitChar}
          </div>
        </>
      )}
      <div className="card-corner card-corner--br">{cornerMarks}</div>
    </div>
  );
});

CardView.displayName = 'CardView';
