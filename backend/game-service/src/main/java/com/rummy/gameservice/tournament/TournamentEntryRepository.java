package com.rummy.gameservice.tournament;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface TournamentEntryRepository extends MongoRepository<TournamentEntryDocument, String> {

    List<TournamentEntryDocument> findByTournamentId(String tournamentId);

    List<TournamentEntryDocument> findByPlayerIdOrderByRegisteredAtDesc(String playerId);

    List<TournamentEntryDocument> findByTournamentIdAndCheckedInTrue(String tournamentId);

    List<TournamentEntryDocument> findByTournamentIdAndRefundedFalse(String tournamentId);

    Optional<TournamentEntryDocument> findByTournamentIdAndPlayerId(String tournamentId, String playerId);

    long countByTournamentId(String tournamentId);

    long countByTournamentIdAndCheckedInTrue(String tournamentId);
}
