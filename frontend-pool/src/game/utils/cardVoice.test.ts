import { describe, expect, it } from 'vitest';
import type { CardInstance, Rank, Suit } from '../types/game';
import { VOICE_EXTRA_SLUGS, resolveCardVoiceSlug } from './cardVoice';

const RANKS: Rank[] = [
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
];

const SUITS: Suit[] = ['SPADES', 'HEARTS', 'DIAMONDS', 'CLUBS'];

function makeCard(overrides: Partial<CardInstance>): CardInstance {
  return {
    instanceId: 'C_1',
    rank: 'ACE',
    suit: 'SPADES',
    deckIndex: 1,
    printedJoker: false,
    ...overrides,
  };
}

describe('cardVoice slug resolution', () => {
  it('maps every standard 52-card rank and suit to its voice clip slug', () => {
    const slugs = new Set<string>();
    for (const suit of SUITS) {
      for (const rank of RANKS) {
        const slug = resolveCardVoiceSlug(makeCard({ rank, suit }));
        expect(slug).toBe(`${rank.toLowerCase()}_of_${suit.toLowerCase()}`);
        if (slug) slugs.add(slug);
      }
    }
    expect(slugs.size).toBe(52);
  });

  it('maps printed jokers and unprinted jokers appropriately', () => {
    expect(
      resolveCardVoiceSlug(
        makeCard({ rank: 'JOKER', suit: 'NONE', printedJoker: true }),
      ),
    ).toBe('printed_joker');

    expect(
      resolveCardVoiceSlug(
        makeCard({ rank: 'JOKER', suit: 'NONE', printedJoker: false }),
      ),
    ).toBe('joker');
  });

  it('returns null for missing or non-standard cards', () => {
    expect(resolveCardVoiceSlug(null)).toBeNull();
    expect(resolveCardVoiceSlug(undefined)).toBeNull();
    expect(resolveCardVoiceSlug(makeCard({ rank: 'ACE', suit: 'NONE' }))).toBeNull();
  });

  it('exposes the expected table callout extras', () => {
    expect(VOICE_EXTRA_SLUGS).toContain('your_turn');
    expect(VOICE_EXTRA_SLUGS).toContain('printed_joker');
    expect(VOICE_EXTRA_SLUGS).toContain('dropped');
    expect(VOICE_EXTRA_SLUGS).toContain('pure_sequence');
  });
});
