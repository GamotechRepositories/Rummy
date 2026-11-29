package com.rummy.gameservice.notification;

import com.rummy.gameservice.tournament.TournamentDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages player-facing notifications (both Mongo-backed in production and
 * in-memory fallback for isolated unit tests).
 */
@Service
public class PlayerNotificationService {

    private static final Logger log = LoggerFactory.getLogger(PlayerNotificationService.class);
    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a")
            .withZone(ZoneId.of("Asia/Kolkata"));

    private final PlayerNotificationRepository repository;
    private final Map<String, CopyOnWriteArrayList<PlayerNotificationDocument>> memoryStore = new ConcurrentHashMap<>();
    private MongoTemplate mongoTemplate;

    @Autowired
    public PlayerNotificationService(@Autowired(required = false) PlayerNotificationRepository repository) {
        this.repository = repository;
    }

    @Autowired(required = false)
    public void setMongoTemplate(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    /** Sends an idempotent next-round scheduled notification strictly to eligible advancing players. */
    public int notifyNextRoundScheduled(
            TournamentDocument tournament,
            int nextRoundNumber,
            Collection<String> eligiblePlayerIds,
            Instant scheduledAt) {
        if (tournament == null || eligiblePlayerIds == null || eligiblePlayerIds.isEmpty()) {
            return 0;
        }
        String trnTitle = tournament.getTitle() != null ? tournament.getTitle() : tournament.getTournamentId();
        String timeText = scheduledAt != null ? DISPLAY_FMT.format(scheduledAt) + " IST" : "shortly";
        String notifTitle = "Round " + nextRoundNumber + " Scheduled — " + trnTitle;
        String msg = "You are eligible for Round " + nextRoundNumber + " of " + trnTitle
                + ". Next round starts at " + timeText + ".";

        Set<String> uniquePlayers = new LinkedHashSet<>();
        for (String pid : eligiblePlayerIds) {
            if (pid != null && !pid.isBlank()) {
                uniquePlayers.add(pid);
            }
        }
        if (uniquePlayers.isEmpty()) {
            return 0;
        }

        if (mongoTemplate != null) {
            List<String> list = new ArrayList<>(uniquePlayers);
            Instant now = Instant.now();
            for (int start = 0; start < list.size(); start += 1000) {
                List<String> chunk = list.subList(start, Math.min(list.size(), start + 1000));
                BulkOperations ops = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, PlayerNotificationDocument.class);
                for (String pid : chunk) {
                    String dedupKey = "TRN_NEXT_ROUND_" + tournament.getTournamentId() + "_R" + nextRoundNumber + "_" + pid;
                    Query q = Query.query(Criteria.where("dedupKey").is(dedupKey));
                    Update u = new Update()
                            .setOnInsert("_id", UUID.randomUUID().toString())
                            .setOnInsert("createdAt", now)
                            .set("dedupKey", dedupKey)
                            .set("playerId", pid)
                            .set("type", "TOURNAMENT_NEXT_ROUND_SCHEDULED")
                            .set("tournamentId", tournament.getTournamentId())
                            .set("tournamentTitle", trnTitle)
                            .set("variant", tournament.getVariant())
                            .set("roundNumber", nextRoundNumber)
                            .set("scheduledAt", scheduledAt)
                            .set("title", notifTitle)
                            .set("message", msg)
                            .set("read", false);
                    ops.upsert(q, u);
                }
                ops.execute();
            }
            log.info("[Notifications] Bulk-sent {} Round {} schedule notification(s) for tournament {} (scheduledAt={})",
                    uniquePlayers.size(), nextRoundNumber, tournament.getTournamentId(), scheduledAt);
            return uniquePlayers.size();
        }

        int sent = 0;
        for (String pid : uniquePlayers) {
            String dedupKey = "TRN_NEXT_ROUND_" + tournament.getTournamentId() + "_R" + nextRoundNumber + "_" + pid;
            PlayerNotificationDocument doc = findByDedupKey(pid, dedupKey).orElseGet(PlayerNotificationDocument::new);
            if (doc.getId() == null) {
                doc.setId(UUID.randomUUID().toString());
                doc.setCreatedAt(Instant.now());
            }
            doc.setDedupKey(dedupKey);
            doc.setPlayerId(pid);
            doc.setType("TOURNAMENT_NEXT_ROUND_SCHEDULED");
            doc.setTournamentId(tournament.getTournamentId());
            doc.setTournamentTitle(trnTitle);
            doc.setVariant(tournament.getVariant());
            doc.setRoundNumber(nextRoundNumber);
            doc.setScheduledAt(scheduledAt);
            doc.setTitle(notifTitle);
            doc.setMessage(msg);
            doc.setRead(false);
            saveDoc(doc);
            sent++;
        }
        log.info("[Notifications] Sent {} Round {} schedule notification(s) for tournament {} (scheduledAt={})",
                sent, nextRoundNumber, tournament.getTournamentId(), scheduledAt);
        return sent;
    }

    public List<PlayerNotificationDocument> listForPlayer(String playerId) {
        if (playerId == null || playerId.isBlank()) {
            return List.of();
        }
        if (repository != null) {
            return repository.findByPlayerIdOrderByCreatedAtDesc(playerId);
        }
        List<PlayerNotificationDocument> list = new ArrayList<>(
                memoryStore.getOrDefault(playerId, new CopyOnWriteArrayList<>()));
        list.sort((a, b) -> {
            Instant ia = a.getCreatedAt() != null ? a.getCreatedAt() : Instant.EPOCH;
            Instant ib = b.getCreatedAt() != null ? b.getCreatedAt() : Instant.EPOCH;
            return ib.compareTo(ia);
        });
        return list;
    }

    public long countUnread(String playerId) {
        if (playerId == null || playerId.isBlank()) {
            return 0;
        }
        if (repository != null) {
            return repository.countByPlayerIdAndReadFalse(playerId);
        }
        return memoryStore.getOrDefault(playerId, new CopyOnWriteArrayList<>())
                .stream()
                .filter(n -> !n.isRead())
                .count();
    }

    public boolean markRead(String playerId, String notificationId) {
        if (playerId == null || playerId.isBlank() || notificationId == null || notificationId.isBlank()) {
            return false;
        }
        if (repository != null) {
            Optional<PlayerNotificationDocument> found = repository.findByIdAndPlayerId(notificationId, playerId);
            if (found.isEmpty()) {
                return false;
            }
            PlayerNotificationDocument doc = found.get();
            if (!doc.isRead()) {
                doc.setRead(true);
                repository.save(doc);
            }
            return true;
        }
        for (PlayerNotificationDocument doc : memoryStore.getOrDefault(playerId, new CopyOnWriteArrayList<>())) {
            if (notificationId.equals(doc.getId())) {
                doc.setRead(true);
                return true;
            }
        }
        return false;
    }

    public int markAllRead(String playerId) {
        if (playerId == null || playerId.isBlank()) {
            return 0;
        }
        if (repository != null) {
            List<PlayerNotificationDocument> list = repository.findByPlayerIdOrderByCreatedAtDesc(playerId);
            int updated = 0;
            for (PlayerNotificationDocument doc : list) {
                if (!doc.isRead()) {
                    doc.setRead(true);
                    repository.save(doc);
                    updated++;
                }
            }
            return updated;
        }
        int updated = 0;
        for (PlayerNotificationDocument doc : memoryStore.getOrDefault(playerId, new CopyOnWriteArrayList<>())) {
            if (!doc.isRead()) {
                doc.setRead(true);
                updated++;
            }
        }
        return updated;
    }

    private Optional<PlayerNotificationDocument> findByDedupKey(String playerId, String dedupKey) {
        if (repository != null) {
            return repository.findByDedupKey(dedupKey);
        }
        return memoryStore.getOrDefault(playerId, new CopyOnWriteArrayList<>())
                .stream()
                .filter(n -> dedupKey.equals(n.getDedupKey()))
                .findFirst();
    }

    private void saveDoc(PlayerNotificationDocument doc) {
        if (repository != null) {
            repository.save(doc);
            return;
        }
        CopyOnWriteArrayList<PlayerNotificationDocument> list =
                memoryStore.computeIfAbsent(doc.getPlayerId(), k -> new CopyOnWriteArrayList<>());
        list.removeIf(existing -> doc.getId().equals(existing.getId()));
        list.add(doc);
    }
}
