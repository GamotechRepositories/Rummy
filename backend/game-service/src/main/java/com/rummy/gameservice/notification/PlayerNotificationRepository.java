package com.rummy.gameservice.notification;

import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PlayerNotificationRepository extends MongoRepository<PlayerNotificationDocument, String> {

    List<PlayerNotificationDocument> findByPlayerIdOrderByCreatedAtDesc(String playerId);

    long countByPlayerIdAndReadFalse(String playerId);

    Optional<PlayerNotificationDocument> findByDedupKey(String dedupKey);

    Optional<PlayerNotificationDocument> findByIdAndPlayerId(String id, String playerId);
}
