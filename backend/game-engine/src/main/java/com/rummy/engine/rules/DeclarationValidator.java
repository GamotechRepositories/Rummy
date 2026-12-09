package com.rummy.engine.rules;

import com.rummy.engine.model.Card;
import com.rummy.engine.model.CardInstance;

import java.util.*;

/**
 * Server-authoritative 13-card Indian Rummy declaration validator.
 * Enforces the core rules:
 * 1. Total cards must equal exactly 13.
 * 2. Every card instance must be unique across all groups (no card shared).
 * 3. Minimum 2 sequences required.
 * 4. Minimum 1 pure sequence required.
 * 5. All groups must be valid sequences or sets.
 */
public final class DeclarationValidator {

    private DeclarationValidator() {}

    /**
     * Validates a declared arrangement of cards.
     *
     * @param groups   list of card groups submitted by the declaring player
     * @param cutJoker cut wild joker card
     * @return DeclarationResult containing validity, classification, and audit errors
     */
    public static DeclarationResult validate(List<CardGroup> groups, Card cutJoker) {
        if (groups == null || groups.isEmpty()) {
            return DeclarationResult.invalid(0, 0, 0, 0,
                    List.of("Declaration contains no card groups"), Collections.emptyList());
        }

        List<String> errors = new ArrayList<>();
        Set<String> seenCardInstanceIds = new HashSet<>();
        int totalCards = 0;

        for (int i = 0; i < groups.size(); i++) {
            CardGroup group = groups.get(i);
            totalCards += group.size();
            for (CardInstance card : group.getCards()) {
                if (!seenCardInstanceIds.add(card.getInstanceId())) {
                    errors.add(String.format("Duplicate card instance %s found across groups", card.getInstanceId()));
                }
            }
        }

        if (totalCards != 13) {
            errors.add(String.format("Declaration must contain exactly 13 cards, but found %d cards", totalCards));
        }

        int pureSequences = 0;
        int impureSequences = 0;
        int validSets = 0;
        int nonJokerInvalidGroups = 0;
        List<CardInstance> danglingJokers = new ArrayList<>();
        List<String> danglingJokerErrors = new ArrayList<>();
        List<DeclarationResult.GroupClassification> classifications = new ArrayList<>(groups.size());

        for (int i = 0; i < groups.size(); i++) {
            CardGroup group = groups.get(i);
            GroupType type = classifyGroup(group, cutJoker);
            classifications.add(new DeclarationResult.GroupClassification(group, type));

            switch (type) {
                case PURE_SEQUENCE -> pureSequences++;
                case IMPURE_SEQUENCE -> impureSequences++;
                case SET -> validSets++;
                case INVALID -> {
                    if (isAllJokerGroup(group, cutJoker)) {
                        danglingJokers.addAll(group.getCards());
                        danglingJokerErrors.add(String.format("Group %d %s is neither a valid sequence nor a valid set", i + 1, group.getCards()));
                    } else {
                        nonJokerInvalidGroups++;
                        errors.add(String.format("Group %d %s is neither a valid sequence nor a valid set", i + 1, group.getCards()));
                    }
                }
            }
        }

        int totalSequences = pureSequences + impureSequences;
        if (pureSequences < 1) {
            errors.add("Declaration must have at least one pure sequence without jokers");
        }
        if (totalSequences < 2) {
            errors.add(String.format("Declaration requires at least 2 sequences, but only %d found", totalSequences));
        }

        boolean danglingJokersValid = danglingJokers.isEmpty()
                || (errors.isEmpty() && canAbsorbDanglingJokers(classifications, danglingJokers, cutJoker, 1));
        if (!danglingJokersValid) {
            errors.addAll(danglingJokerErrors);
        }

        int invalidGroups = nonJokerInvalidGroups + (danglingJokersValid ? 0 : danglingJokerErrors.size());

        if (errors.isEmpty() && invalidGroups == 0) {
            return DeclarationResult.valid(pureSequences, impureSequences, validSets, classifications);
        } else {
            return DeclarationResult.invalid(pureSequences, impureSequences, validSets, invalidGroups, errors, classifications);
        }
    }

    static boolean isAllJokerGroup(CardGroup group, Card cutJoker) {
        if (group == null || group.isEmpty()) {
            return false;
        }
        return group.getCards().stream()
                .allMatch(c -> c.isPrintedJoker() || c.getCard().isWildJoker(cutJoker));
    }

    /**
     * Checks whether all standalone/dangling joker cards could legally extend existing valid melds
     * (without sacrificing the mandatory {@code minPureSequences} pure runs).
     */
    static boolean canAbsorbDanglingJokers(
            List<DeclarationResult.GroupClassification> classifications,
            List<CardInstance> danglingJokers,
            Card cutJoker,
            int minPureSequences) {
        if (danglingJokers.isEmpty()) {
            return true;
        }
        int remaining = danglingJokers.size();
        int idx = 0;

        // 1. Existing impure sequences can absorb extra jokers without affecting pure sequence count
        for (DeclarationResult.GroupClassification gc : classifications) {
            if (remaining <= 0) return true;
            if (gc.type() == GroupType.IMPURE_SEQUENCE) {
                List<CardInstance> candidate = new ArrayList<>(gc.group().getCards());
                while (idx < danglingJokers.size()) {
                    candidate.add(danglingJokers.get(idx));
                    if (!SequenceValidator.isImpureSequence(candidate, cutJoker)) {
                        candidate.remove(candidate.size() - 1);
                        break;
                    }
                    idx++;
                    remaining--;
                }
            }
        }

        // 2. Existing 3-card sets can absorb 1 joker each (becoming valid 4-card sets)
        for (DeclarationResult.GroupClassification gc : classifications) {
            if (remaining <= 0) return true;
            if (gc.type() == GroupType.SET && gc.group().size() < 4 && idx < danglingJokers.size()) {
                List<CardInstance> candidate = new ArrayList<>(gc.group().getCards());
                candidate.add(danglingJokers.get(idx));
                if (SetValidator.validate(CardGroup.of(candidate), cutJoker) == GroupType.SET) {
                    idx++;
                    remaining--;
                }
            }
        }

        // 3. Excess pure sequences beyond minPureSequences can absorb jokers (as impure sequences)
        long totalPure = classifications.stream().filter(c -> c.type() == GroupType.PURE_SEQUENCE).count();
        long pureSpareBudget = totalPure - minPureSequences;
        for (DeclarationResult.GroupClassification gc : classifications) {
            if (remaining <= 0) return true;
            if (pureSpareBudget <= 0) break;
            if (gc.type() == GroupType.PURE_SEQUENCE) {
                List<CardInstance> candidate = new ArrayList<>(gc.group().getCards());
                boolean usedThisGroup = false;
                while (idx < danglingJokers.size()) {
                    candidate.add(danglingJokers.get(idx));
                    if (!SequenceValidator.isImpureSequence(candidate, cutJoker)) {
                        candidate.remove(candidate.size() - 1);
                        break;
                    }
                    usedThisGroup = true;
                    idx++;
                    remaining--;
                }
                if (usedThisGroup) {
                    pureSpareBudget--;
                }
            }
        }

        return remaining <= 0;
    }

    /**
     * Classifies a single group:
     * - SequenceValidator first (returns PURE_SEQUENCE or IMPURE_SEQUENCE)
     * - SetValidator second (returns SET)
     * - Otherwise INVALID
     */
    public static GroupType classifyGroup(CardGroup group, Card cutJoker) {
        GroupType seqType = SequenceValidator.validate(group, cutJoker);
        if (seqType != GroupType.INVALID) {
            return seqType;
        }

        return SetValidator.validate(group, cutJoker);
    }
}
