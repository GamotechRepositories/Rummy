package com.rummy.gameservice.tournament;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface TournamentRoundOutcomeRepository extends MongoRepository<TournamentRoundOutcomeDocument, String> {

    List<TournamentRoundOutcomeDocument> findByTournamentIdAndRoundNumber(String tournamentId, int roundNumber);

    long countByTournamentIdAndRoundNumber(String tournamentId, int roundNumber);
}
