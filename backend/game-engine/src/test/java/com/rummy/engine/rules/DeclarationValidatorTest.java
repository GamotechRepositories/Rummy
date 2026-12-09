package com.rummy.engine.rules;

import com.rummy.engine.model.Card;
import com.rummy.engine.model.CardInstance;
import com.rummy.engine.model.Rank;
import com.rummy.engine.model.Suit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DeclarationValidatorTest {

    private static CardInstance card(Suit suit, Rank rank, String id) {
        return new CardInstance(id, Card.of(suit, rank), 1);
    }

    private static CardInstance joker(String id) {
        return new CardInstance(id, Card.printedJoker(), 1);
    }

    @Test
    @DisplayName("Valid 13-card declaration with 1 pure sequence, 1 impure sequence, and 2 sets")
    void testValid13CardDeclaration() {
        // Group 1: Pure Sequence (4♥ 5♥ 6♥ 7♥) - 4 cards
        CardGroup g1 = CardGroup.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                card(Suit.HEARTS, Rank.SIX, "3"),
                card(Suit.HEARTS, Rank.SEVEN, "4")
        );

        // Group 2: Impure Sequence (9♣ 10♣ [Joker]) - 3 cards
        CardGroup g2 = CardGroup.of(
                card(Suit.CLUBS, Rank.NINE, "5"),
                card(Suit.CLUBS, Rank.TEN, "6"),
                joker("J1")
        );

        // Group 3: Set (K♠ K♥ K♦) - 3 cards
        CardGroup g3 = CardGroup.of(
                card(Suit.SPADES, Rank.KING, "7"),
                card(Suit.HEARTS, Rank.KING, "8"),
                card(Suit.DIAMONDS, Rank.KING, "9")
        );

        // Group 4: Set (3♠ 3♥ 3♦) - 3 cards
        CardGroup g4 = CardGroup.of(
                card(Suit.SPADES, Rank.THREE, "10"),
                card(Suit.HEARTS, Rank.THREE, "11"),
                card(Suit.DIAMONDS, Rank.THREE, "12"),
                card(Suit.CLUBS, Rank.THREE, "13")
        );
        // Wait, 4 + 3 + 3 + 4 = 14 cards! Let's make g4 have 3 cards:
        CardGroup g4Three = CardGroup.of(
                card(Suit.SPADES, Rank.THREE, "10"),
                card(Suit.HEARTS, Rank.THREE, "11"),
                card(Suit.DIAMONDS, Rank.THREE, "12")
        );
        // 4 + 3 + 3 + 3 = 13 cards

        DeclarationResult result = DeclarationValidator.validate(List.of(g1, g2, g3, g4Three), null);

        assertThat(result.isValid()).isTrue();
        assertThat(result.pureSequencesCount()).isEqualTo(1);
        assertThat(result.impureSequencesCount()).isEqualTo(1);
        assertThat(result.validSetsCount()).isEqualTo(2);
        assertThat(result.errors()).isEmpty();
    }

    @Test
    @DisplayName("Invalid declaration if missing pure sequence")
    void testMissingPureSequence() {
        // Group 1: Impure sequence (4♥ 5♥ [Joker])
        CardGroup g1 = CardGroup.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                joker("J1")
        );

        // Group 2: Impure sequence (9♣ 10♣ [Joker2])
        CardGroup g2 = CardGroup.of(
                card(Suit.CLUBS, Rank.NINE, "3"),
                card(Suit.CLUBS, Rank.TEN, "4"),
                joker("J2")
        );

        // Group 3: Set (4 cards)
        CardGroup g3 = CardGroup.of(
                card(Suit.SPADES, Rank.KING, "5"),
                card(Suit.HEARTS, Rank.KING, "6"),
                card(Suit.DIAMONDS, Rank.KING, "7"),
                card(Suit.CLUBS, Rank.KING, "8")
        );

        // Group 4: Set (3 cards)
        CardGroup g4 = CardGroup.of(
                card(Suit.SPADES, Rank.THREE, "9"),
                card(Suit.HEARTS, Rank.THREE, "10"),
                card(Suit.DIAMONDS, Rank.THREE, "11")
        );

        // 3 + 3 + 4 + 3 = 13 cards
        DeclarationResult result = DeclarationValidator.validate(List.of(g1, g2, g3, g4), null);

        assertThat(result.isValid()).isFalse();
        assertThat(result.pureSequencesCount()).isEqualTo(0);
        assertThat(result.errors()).anyMatch(err -> err.contains("at least one pure sequence"));
    }

    @Test
    @DisplayName("Invalid declaration if only 1 sequence exists (even if pure)")
    void testOnlyOneSequence() {
        // Pure Sequence (4 cards)
        CardGroup g1 = CardGroup.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                card(Suit.HEARTS, Rank.SIX, "3"),
                card(Suit.HEARTS, Rank.SEVEN, "4")
        );

        // Three Sets (3 cards each = 9 cards)
        CardGroup g2 = CardGroup.of(
                card(Suit.SPADES, Rank.KING, "5"),
                card(Suit.HEARTS, Rank.KING, "6"),
                card(Suit.DIAMONDS, Rank.KING, "7")
        );
        CardGroup g3 = CardGroup.of(
                card(Suit.SPADES, Rank.THREE, "8"),
                card(Suit.HEARTS, Rank.THREE, "9"),
                card(Suit.DIAMONDS, Rank.THREE, "10")
        );
        CardGroup g4 = CardGroup.of(
                card(Suit.SPADES, Rank.NINE, "11"),
                card(Suit.HEARTS, Rank.NINE, "12"),
                card(Suit.DIAMONDS, Rank.NINE, "13")
        );

        // Total 13 cards, 1 pure sequence, 3 sets
        DeclarationResult result = DeclarationValidator.validate(List.of(g1, g2, g3, g4), null);

        assertThat(result.isValid()).isFalse();
        assertThat(result.pureSequencesCount()).isEqualTo(1);
        assertThat(result.errors()).anyMatch(err -> err.contains("at least 2 sequences"));
    }

    @Test
    @DisplayName("Invalid declaration if card count is not exactly 13")
    void testWrongCardCount() {
        // Only 10 cards declared
        CardGroup g1 = CardGroup.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                card(Suit.HEARTS, Rank.SIX, "3")
        );
        CardGroup g2 = CardGroup.of(
                card(Suit.CLUBS, Rank.EIGHT, "4"),
                card(Suit.CLUBS, Rank.NINE, "5"),
                card(Suit.CLUBS, Rank.TEN, "6")
        );
        CardGroup g3 = CardGroup.of(
                card(Suit.SPADES, Rank.KING, "7"),
                card(Suit.HEARTS, Rank.KING, "8"),
                card(Suit.DIAMONDS, Rank.KING, "9"),
                card(Suit.CLUBS, Rank.KING, "10")
        );

        DeclarationResult result = DeclarationValidator.validate(List.of(g1, g2, g3), null);

        assertThat(result.isValid()).isFalse();
        assertThat(result.errors()).anyMatch(err -> err.contains("must contain exactly 13 cards"));
    }

    @Test
    @DisplayName("Valid declaration when 4+4+4 valid melds plus 1 standalone wild/printed joker card (13 cards)")
    void testStandaloneSingleJokerAllowedWhenOtherMeldsValid() {
        Card cutSeven = Card.of(Suit.SPADES, Rank.SEVEN);
        CardGroup pure4 = CardGroup.of(
                card(Suit.HEARTS, Rank.FOUR, "1"),
                card(Suit.HEARTS, Rank.FIVE, "2"),
                card(Suit.HEARTS, Rank.SIX, "3"),
                card(Suit.HEARTS, Rank.SEVEN, "4")
        ); // natural 4-card pure sequence (wild-ranked 7H acts naturally)
        // Use cutFive so 7H stays natural in pure4, and use 5C as wild joker
        Card cutFive = Card.of(Suit.SPADES, Rank.FIVE);
        CardGroup pureFour = CardGroup.of(
                card(Suit.DIAMONDS, Rank.JACK, "p1"),
                card(Suit.DIAMONDS, Rank.QUEEN, "p2"),
                card(Suit.DIAMONDS, Rank.KING, "p3"),
                card(Suit.DIAMONDS, Rank.ACE, "p4")
        );
        CardGroup impureFour = CardGroup.of(
                card(Suit.CLUBS, Rank.EIGHT, "i1"),
                card(Suit.CLUBS, Rank.NINE, "i2"),
                joker("i3"),
                card(Suit.CLUBS, Rank.JACK, "i4")
        );
        CardGroup setFour = CardGroup.of(
                card(Suit.SPADES, Rank.NINE, "s1"),
                card(Suit.HEARTS, Rank.NINE, "s2"),
                card(Suit.DIAMONDS, Rank.NINE, "s3"),
                card(Suit.CLUBS, Rank.NINE, "s4")
        );
        CardGroup singleWildJoker = CardGroup.of(card(Suit.HEARTS, Rank.FIVE, "j_single"));

        DeclarationResult valid4441 = DeclarationValidator.validate(
                List.of(pureFour, impureFour, setFour, singleWildJoker), cutFive);
        assertThat(valid4441.isValid()).isTrue();
        assertThat(valid4441.errors()).isEmpty();

        // Also valid with 3+3+3+3 + 1 standalone Printed Joker
        CardGroup g1 = CardGroup.of(
                card(Suit.HEARTS, Rank.TWO, "a1"),
                card(Suit.HEARTS, Rank.THREE, "a2"),
                card(Suit.HEARTS, Rank.FOUR, "a3")
        );
        CardGroup g2 = CardGroup.of(
                card(Suit.SPADES, Rank.EIGHT, "b1"),
                card(Suit.SPADES, Rank.NINE, "b2"),
                joker("b3")
        );
        CardGroup g3 = CardGroup.of(
                card(Suit.SPADES, Rank.KING, "c1"),
                card(Suit.HEARTS, Rank.KING, "c2"),
                card(Suit.DIAMONDS, Rank.KING, "c3")
        );
        CardGroup g4 = CardGroup.of(
                card(Suit.CLUBS, Rank.TEN, "d1"),
                card(Suit.DIAMONDS, Rank.TEN, "d2"),
                card(Suit.HEARTS, Rank.TEN, "d3")
        );
        DeclarationResult valid33331 = DeclarationValidator.validate(
                List.of(g1, g2, g3, g4, CardGroup.of(joker("pj"))), cutSeven);
        assertThat(valid33331.isValid()).isTrue();

        // Invalid if only 1 sequence exists (Pure 4 + Set 4 + Set 4 + 1 Joker)
        CardGroup setFourTens = CardGroup.of(
                card(Suit.SPADES, Rank.TEN, "t1"),
                card(Suit.HEARTS, Rank.TEN, "t2"),
                card(Suit.DIAMONDS, Rank.TEN, "t3"),
                card(Suit.CLUBS, Rank.TEN, "t4")
        );
        DeclarationResult onlyOneSeq = DeclarationValidator.validate(
                List.of(pureFour, setFour, setFourTens, singleWildJoker), cutFive);
        assertThat(onlyOneSeq.isValid()).isFalse();

        // Invalid if standalone group contains a loose natural card + joker
        CardGroup looseNaturalPlusJoker = CardGroup.of(card(Suit.SPADES, Rank.TWO, "nat"), joker("pj2"));
        DeclarationResult invalidWithNatural = DeclarationValidator.validate(
                List.of(pureFour, impureFour, g3, looseNaturalPlusJoker), cutFive);
        assertThat(invalidWithNatural.isValid()).isFalse();
    }
}
