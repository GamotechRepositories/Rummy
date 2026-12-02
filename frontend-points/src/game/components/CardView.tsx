import React from 'react';
import type { CardInstance, Rank, Suit } from '../types/game';
import { isJoker } from '../rules/clientValidator';

interface CardViewProps {
  card: CardInstance;
  wildJoker: CardInstance | null;
  isSelected?: boolean;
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

function JokerHatIcon() {
  return (
    <svg
      viewBox="0 0 24 24"
      fill="none"
      aria-hidden="true"
      className="card-wild-badge-icon"
    >
      <path
        d="M4 17.5C4.5 11.5 7.2 8.2 9.5 11.2L12 5.5L14.5 11.2C16.8 8.2 19.5 11.5 20 17.5H4Z"
        fill="currentColor"
      />
      <rect x="4" y="18.2" width="16" height="2.4" rx="1.2" fill="currentColor" />
      <circle cx="4" cy="10" r="1.6" fill="currentColor" />
      <circle cx="12" cy="4" r="1.7" fill="currentColor" />
      <circle cx="20" cy="10" r="1.6" fill="currentColor" />
    </svg>
  );
}

export const CardView: React.FC<CardViewProps> = React.memo(({
  card,
  wildJoker,
  isSelected = false,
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
  // PlayerHand moves cards with pointer events on mouse and touch.
  const useNativeDrag = false;

  const cornerMarks = (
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
        isDraggable ? 'is-draggable' : '',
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
      aria-label={`${card.rank} of ${card.suit}`}
    >
      {joker && (
        <div
          className="card-wild-badge"
          title={isPrinted ? 'Printed Joker' : 'Wild Joker'}
          aria-label={isPrinted ? 'Printed Joker' : 'Wild Joker'}
        >
          <JokerHatIcon />
        </div>
      )}

      <div className="card-corner card-corner--tl">{cornerMarks}</div>
      <div className="card-center-pip" aria-hidden>
        {isPrinted ? '🃏' : suitChar}
      </div>
      <div className="card-corner card-corner--br">{cornerMarks}</div>
    </div>
  );
});

CardView.displayName = 'CardView';
