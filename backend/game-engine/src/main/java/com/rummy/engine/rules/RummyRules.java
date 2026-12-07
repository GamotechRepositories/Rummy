package com.rummy.engine.rules;

import com.rummy.engine.bot.HandEvaluator;
import com.rummy.engine.model.Card;
import com.rummy.engine.model.CardInstance;
import com.rummy.engine.model.PlayerState;

import java.util.ArrayList;
import java.util.List;

/**
 * Common interface for all Rummy game variants supported by the platform.
 */
public interface RummyRules {

    String getRulesetId();

    String getRulesetVersion();

    int getCardsPerPlayer();

    int getMinPlayers();

    int getMaxPlayers();

    int getDeckCount();

    int getPrintedJokersPerDeck();

    int getMinimumSequences();

    int getRequiredPureSequences();

    int getFirstDropPenalty();

    int getMiddleDropPenalty();

    int getAutoDropPenalty();

    int getWrongDeclarationPenalty();

    int getMaximumPenalty();

    /**
     * Validate a player's declared hand.
     */
    DeclarationResult validateDeclaration(List<CardGroup> groups, Card cutJoker);

    /**
     * Calculate losing penalty points for an undeclared hand.
     */
    int calculateLosingScore(List<CardGroup> groups, Card cutJoker);

    /**
     * Penalty for a loser's whole hand when another player declares or showdown times out.
     * Computes the lowest mathematically valid penalty the held cards support (matching Junglee Rummy).
     */
    default int scoreLosingHand(List<CardInstance> hand, Card cutJoker) {
        if (hand == null || hand.isEmpty()) {
            return 0;
        }
        if (hand.size() <= 16 && getRequiredPureSequences() < 3) {
            return ScoreCalculator.bestHandPoints(hand, cutJoker, getMaximumPenalty());
        }
        List<CardGroup> groups = HandEvaluator.bestGroupingForHand(hand, cutJoker, this);
        return calculateLosingScore(groups, cutJoker);
    }

    /**
     * Elimination threshold score (e.g. 101 for Pool 101, 201 for Pool 201).
     * 0 indicates non-elimination variant (e.g. Points Rummy).
     */
    default int getEliminationThreshold() {
        return 0;
    }

    /**
     * Whether this ruleset is a multi-deal elimination game.
     */
    default boolean isEliminationGame() {
        return getEliminationThreshold() > 0;
    }

    /**
     * Maximum cumulative score of the highest active player allowing an eliminated player to re-join.
     * Pool 101: 79. Pool 201: 174. 0 or negative indicates rejoin not allowed.
     */
    default int getRejoinMaxActiveThreshold() {
        return 0;
    }

    /**
     * Total deals for fixed-deal variants (e.g. 2 or 3 deals).
     * 1 indicates single-deal format (e.g. Points Rummy).
     */
    default int getTotalDeals() {
        return 1;
    }

    /**
     * Whether this ruleset is a fixed multi-deal game (Deals Rummy).
     */
    default boolean isDealsGame() {
        return getTotalDeals() > 1;
    }

    /**
     * Starting chips per player in Deals Rummy: totalDeals * maximumPenalty.
     */
    default int getInitialChipsPerPlayer() {
        return getTotalDeals() * getMaximumPenalty();
    }

    /**
     * Whether a voluntary manual drop (non-forfeit) is allowed with {@code nonEliminatedPlayers} contenders.
     * Matches real Junglee Rummy rules: manual drops are disallowed in 2-player Deals Rummy AND
     * 2-player Pool Rummy, while allowed in 3-to-6 player Deals/Pool and 2-to-6 player Points / 21-Card Rummy.
     */
    default boolean isManualDropAllowed(int nonEliminatedPlayers) {
        return (!isDealsGame() && !isEliminationGame()) || nonEliminatedPlayers > 2;
    }
}
