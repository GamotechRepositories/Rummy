import type { CardInstance } from '../types/game';

const VOICE_RANKS = [
  'ACE',
  'TWO',
  'THREE',
  'FOUR',
  'FIVE',
  'SIX',
  'SEVEN',
  'EIGHT',
  'NINE',
  'TEN',
  'JACK',
  'QUEEN',
  'KING',
] as const;

const VOICE_SUITS = ['SPADES', 'HEARTS', 'DIAMONDS', 'CLUBS'] as const;

export const VOICE_EXTRA_SLUGS = [
  'your_turn',
  'please_discard',
  'wrong_show',
  'joker',
  'printed_joker',
  'dropped',
  'pure_sequence',
  'one_card_left',
  'two_cards_left',
] as const;

/** Maps a playing card to its pre-recorded neural voice clip slug in `/sounds/voice/`. */
export function resolveCardVoiceSlug(card: CardInstance | null | undefined): string | null {
  if (!card) return null;
  if (card.printedJoker) return 'printed_joker';
  if (card.rank === 'JOKER') return 'joker';
  const rank = String(card.rank || '').toUpperCase();
  const suit = String(card.suit || '').toUpperCase();
  if (
    (VOICE_RANKS as readonly string[]).includes(rank) &&
    (VOICE_SUITS as readonly string[]).includes(suit)
  ) {
    return `${rank.toLowerCase()}_of_${suit.toLowerCase()}`;
  }
  return null;
}
