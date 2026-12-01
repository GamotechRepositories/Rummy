package com.rummy.gameservice.privateroom;

import com.rummy.engine.command.JoinCommand;
import com.rummy.engine.command.ReadyCommand;
import com.rummy.engine.model.PlayerState;
import com.rummy.engine.rules.PointsRummyRules;
import com.rummy.engine.rules.RummyRules;
import com.rummy.engine.rules.RulesetRegistry;
import com.rummy.gameservice.actor.TableActor;
import com.rummy.gameservice.actor.TableManager;
import com.rummy.gameservice.cluster.ClusterNodeService;
import com.rummy.gameservice.matchmaking.StakeTiers;
import com.rummy.gameservice.persistence.document.GameDocument;
import com.rummy.gameservice.persistence.document.SettlementJobDocument;
import com.rummy.gameservice.persistence.repository.GameRepository;
import com.rummy.gameservice.routing.TableRoutingRegistry;
import com.rummy.gameservice.wallet.GameSettlementResult;
import com.rummy.gameservice.wallet.SettlementJobStore;
import com.rummy.gameservice.wallet.StakeEscrowService;
import com.rummy.gameservice.wallet.WalletService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Manages player-created Private Rooms across all Rummy variants.
 * Reuses TableActor stake/escrow/rake settlement so every variant settles identically to Cash Games.
 */
@Service
public class PrivateRoomService {

    private static final Logger log = LoggerFactory.getLogger(PrivateRoomService.class);
    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RNG = new SecureRandom();
    private static final int ROOM_EXPIRY_MINUTES = 15;

    private final PrivateRoomRepository roomRepo;
    private final TableManager tableManager;
    private final WalletService walletService;
    private final TableRoutingRegistry routingRegistry;
    private StakeEscrowService escrows;
    private ClusterNodeService clusterNodes;
    private GameRepository gameRepo;
    private SettlementJobStore settlementJobs;

    public PrivateRoomService(
            PrivateRoomRepository roomRepo,
            TableManager tableManager,
            @Autowired(required = false) WalletService walletService,
            @Autowired(required = false) TableRoutingRegistry routingRegistry
    ) {
        this.roomRepo = roomRepo;
        this.tableManager = tableManager;
        this.walletService = walletService;
        this.routingRegistry = routingRegistry;
        if (this.tableManager != null) {
            this.tableManager.setPrivateRoomTableFinishedListener(this::onTableFinished);
        }
    }

    @Autowired(required = false)
    public void setEscrows(StakeEscrowService escrows) {
        this.escrows = escrows;
    }

    @Autowired(required = false)
    public void setClusterNodes(ClusterNodeService clusterNodes) {
        this.clusterNodes = clusterNodes;
    }

    @Autowired(required = false)
    public void setGameRepo(GameRepository gameRepo) {
        this.gameRepo = gameRepo;
    }

    @Autowired(required = false)
    public void setSettlementJobs(SettlementJobStore settlementJobs) {
        this.settlementJobs = settlementJobs;
    }

    public synchronized Map<String, Object> createRoom(
            String hostPlayerId,
            String hostDisplayName,
            String rawRulesetId,
            int requestedMaxPlayers,
            int stakeTier
    ) {
        String canonicalRuleset = StakeTiers.offeredRuleset(rawRulesetId)
                .orElseThrow(() -> new IllegalArgumentException("Unsupported game variant: " + rawRulesetId));

        if (stakeTier != 0 && !StakeTiers.stakesFor(canonicalRuleset).contains(stakeTier)) {
            throw new IllegalArgumentException(
                    "Invalid stake for " + friendlyVariantName(canonicalRuleset)
                            + ". Choose Free (0) or one of: " + StakeTiers.stakesFor(canonicalRuleset));
        }

        ensureNoOtherWaitingRoom(hostPlayerId, null);

        int maxPlayers = ("DEALS_2".equals(canonicalRuleset) || "DEALS_RUMMY".equals(canonicalRuleset))
                ? 2
                : Math.max(2, Math.min(6, requestedMaxPlayers));

        String roomCode = generateUniqueCode();
        String tableId = tableIdForMatch(roomCode, 1);
        String safeName = (hostDisplayName != null && !hostDisplayName.isBlank()) ? hostDisplayName : hostPlayerId;

        String escrowKey = matchEscrowKey(roomCode, 1, hostPlayerId);
        escrowPlayerStake(hostPlayerId, stakeTier, escrowKey, canonicalRuleset, roomCode);

        PrivateRoomDocument doc = new PrivateRoomDocument();
        doc.setRoomCode(roomCode);
        doc.setTableId(tableId);
        doc.setHostPlayerId(hostPlayerId);
        doc.setHostDisplayName(safeName);
        doc.setRulesetId(canonicalRuleset);
        doc.setMaxPlayers(maxPlayers);
        doc.setStakeTier(stakeTier);
        doc.setStatus("WAITING");
        doc.setMatchNumber(1);
        doc.setGrossCollectionRs(stakeTier);
        doc.setCreatedAt(Instant.now());
        doc.setExpiresAt(Instant.now().plus(ROOM_EXPIRY_MINUTES, ChronoUnit.MINUTES));

        PrivateRoomDocument.RoomPlayer host = new PrivateRoomDocument.RoomPlayer();
        host.setPlayerId(hostPlayerId);
        host.setDisplayName(safeName);
        host.setSeat(0);
        host.setEntryTxnId(escrowKey);
        host.setDebitedAmount(stakeTier);
        host.setRefunded(false);
        host.setReady(true);
        host.setReturnedToLobby(true);
        host.setJoinedAt(Instant.now());
        doc.getPlayers().add(host);

        roomRepo.save(doc);
        log.info("[PrivateRoom] Created room {} ({}, {}P, stake ₹{}) by {}",
                roomCode, canonicalRuleset, maxPlayers, stakeTier, hostPlayerId);

        return Map.of("success", true, "room", toView(doc, hostPlayerId));
    }

    public synchronized Map<String, Object> joinRoom(String rawCode, String playerId, String displayName) {
        return joinRoom(rawCode, playerId, displayName, null);
    }

    public synchronized Map<String, Object> joinRoom(
            String rawCode, String playerId, String displayName, Collection<String> allowedRulesets) {
        String roomCode = normalizeCode(rawCode);
        PrivateRoomDocument doc = roomRepo.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + roomCode));

        if (allowedRulesets != null && !allowedRulesets.isEmpty()) {
            Set<String> allowedUpper = new HashSet<>();
            for (String rs : allowedRulesets) {
                if (rs != null && !rs.isBlank()) {
                    allowedUpper.add(rs.trim().toUpperCase(Locale.ROOT));
                }
            }
            String roomRuleset = doc.getRulesetId() != null ? doc.getRulesetId().toUpperCase(Locale.ROOT) : "";
            if (!allowedUpper.isEmpty() && !allowedUpper.contains(roomRuleset)) {
                throw new IllegalArgumentException(
                        "Room " + roomCode + " is for " + friendlyVariantName(roomRuleset)
                                + ". Please join it from the " + friendlyVariantName(roomRuleset) + " lobby.");
            }
        }

        syncIfRunning(doc);
        if (!"WAITING".equals(doc.getStatus())) {
            throw new IllegalStateException("Room " + roomCode + " is no longer accepting players (" + doc.getStatus() + ").");
        }
        Optional<PrivateRoomDocument.RoomPlayer> existingOpt = doc.getPlayers().stream()
                .filter(p -> p.getPlayerId().equals(playerId))
                .findFirst();
        if (existingOpt.isPresent()) {
            PrivateRoomDocument.RoomPlayer existing = existingOpt.get();
            if (!existing.isReturnedToLobby()) {
                existing.setReturnedToLobby(true);
                roomRepo.save(doc);
            }
            return Map.of("success", true, "room", toView(doc, playerId));
        }
        ensureNoOtherWaitingRoom(playerId, roomCode);
        if (doc.getPlayers().size() >= doc.getMaxPlayers()) {
            throw new IllegalStateException("Room " + roomCode + " is full.");
        }

        String safeName = (displayName != null && !displayName.isBlank()) ? displayName : playerId;
        String escrowKey = matchEscrowKey(roomCode, doc.getMatchNumber(), playerId);
        escrowPlayerStake(playerId, doc.getStakeTier(), escrowKey, doc.getRulesetId(), roomCode);

        PrivateRoomDocument.RoomPlayer rp = new PrivateRoomDocument.RoomPlayer();
        rp.setPlayerId(playerId);
        rp.setDisplayName(safeName);
        rp.setSeat(doc.getPlayers().size());
        rp.setEntryTxnId(escrowKey);
        rp.setDebitedAmount(doc.getStakeTier());
        rp.setRefunded(false);
        rp.setReady(false);
        rp.setReturnedToLobby(true);
        rp.setJoinedAt(Instant.now());
        doc.getPlayers().add(rp);
        doc.setGrossCollectionRs(doc.getGrossCollectionRs() + doc.getStakeTier());

        roomRepo.save(doc);
        log.info("[PrivateRoom] Player {} joined room {} ({}/{})",
                playerId, roomCode, doc.getPlayers().size(), doc.getMaxPlayers());

        return Map.of("success", true, "room", toView(doc, playerId));
    }

    public synchronized Map<String, Object> setReady(String rawCode, String playerId, Boolean requestedReady) {
        String roomCode = normalizeCode(rawCode);
        PrivateRoomDocument doc = roomRepo.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + roomCode));

        syncIfRunning(doc);
        if (!"WAITING".equals(doc.getStatus())) {
            throw new IllegalStateException("Cannot change ready status while room is " + doc.getStatus());
        }

        PrivateRoomDocument.RoomPlayer rp = doc.getPlayers().stream()
                .filter(p -> p.getPlayerId().equals(playerId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("You are not seated in room " + roomCode));

        rp.setReturnedToLobby(true);

        boolean isHost = doc.getHostPlayerId().equals(playerId);
        boolean targetReady = isHost || (requestedReady != null ? requestedReady : !rp.isReady());

        if (targetReady && doc.getStakeTier() > 0 && (rp.getDebitedAmount() <= 0 || rp.isRefunded())) {
            String escrowKey = matchEscrowKey(roomCode, doc.getMatchNumber(), playerId);
            escrowPlayerStake(playerId, doc.getStakeTier(), escrowKey, doc.getRulesetId(), roomCode);
            rp.setEntryTxnId(escrowKey);
            rp.setDebitedAmount(doc.getStakeTier());
            rp.setRefunded(false);
            doc.setGrossCollectionRs(doc.getGrossCollectionRs() + doc.getStakeTier());
        }

        rp.setReady(targetReady);
        roomRepo.save(doc);
        log.info("[PrivateRoom] Player {} in room {} (match #{}) ready={}",
                playerId, roomCode, doc.getMatchNumber(), targetReady);

        return Map.of("success", true, "room", toView(doc, playerId));
    }

    public synchronized Map<String, Object> returnToLobby(String rawCode, String playerId) {
        String roomCode = normalizeCode(rawCode);
        PrivateRoomDocument doc = roomRepo.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + roomCode));

        syncIfRunning(doc);

        if ("WAITING".equals(doc.getStatus())) {
            doc.getPlayers().stream()
                    .filter(p -> p.getPlayerId().equals(playerId))
                    .findFirst()
                    .ifPresent(rp -> {
                        if (!rp.isReturnedToLobby()) {
                            rp.setReturnedToLobby(true);
                            roomRepo.save(doc);
                        }
                    });
        }
        return Map.of("success", true, "room", toView(doc, playerId));
    }

    public synchronized Map<String, Object> leaveRoom(String rawCode, String playerId) {
        return leaveRoom(rawCode, playerId, false);
    }

    public synchronized Map<String, Object> leaveRoom(String rawCode, String playerId, boolean explicitClose) {
        String roomCode = normalizeCode(rawCode);
        PrivateRoomDocument doc = roomRepo.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + roomCode));

        syncIfRunning(doc);

        if (!"WAITING".equals(doc.getStatus())) {
            if ("COMPLETED".equals(doc.getStatus()) || "CANCELLED".equals(doc.getStatus()) || "EXPIRED".equals(doc.getStatus())) {
                return Map.of("success", true, "room", toView(doc, playerId));
            }
            throw new IllegalStateException("Cannot leave a room that is already " + doc.getStatus());
        }

        boolean cancelled = removeOrTransferOnLeave(doc, playerId, explicitClose);
        roomRepo.save(doc);
        if (cancelled) {
            return Map.of("success", true, "cancelled", true, "room", toView(doc, playerId));
        }
        return Map.of("success", true, "room", toView(doc, playerId));
    }

    private boolean removeOrTransferOnLeave(PrivateRoomDocument doc, String playerId, boolean explicitClose) {
        Instant now = Instant.now();
        if (doc.getHostPlayerId().equals(playerId)) {
            Optional<PrivateRoomDocument.RoomPlayer> hostOpt = doc.getPlayers().stream()
                    .filter(p -> p.getPlayerId().equals(playerId))
                    .findFirst();
            List<PrivateRoomDocument.RoomPlayer> returnedOthers = doc.getPlayers().stream()
                    .filter(p -> !p.getPlayerId().equals(playerId) && p.isReturnedToLobby())
                    .toList();

            if (!explicitClose && doc.getMatchNumber() >= 2 && !returnedOthers.isEmpty()) {
                if (hostOpt.isPresent()) {
                    PrivateRoomDocument.RoomPlayer host = hostOpt.get();
                    refundSinglePlayer(doc, host, "Left private room between matches");
                    doc.getPlayers().remove(host);
                    doc.setGrossCollectionRs(Math.max(0, doc.getGrossCollectionRs() - host.getDebitedAmount()));
                }
                for (int i = 0; i < doc.getPlayers().size(); i++) {
                    doc.getPlayers().get(i).setSeat(i);
                }
                PrivateRoomDocument.RoomPlayer newHost = returnedOthers.get(0);
                doc.setHostPlayerId(newHost.getPlayerId());
                doc.setHostDisplayName(newHost.getDisplayName());
                newHost.setReady(true);
                log.info("[PrivateRoom] Host {} left room {} after match; transferred host to {}",
                        playerId, doc.getRoomCode(), newHost.getPlayerId());
                return false;
            }

            doc.setStatus("CANCELLED");
            doc.setCancelledReason("Host closed the room before start.");
            doc.setFinishedAt(now);
            refundAllUnrefunded(doc, "Host closed private room");
            return true;
        }

        Optional<PrivateRoomDocument.RoomPlayer> targetOpt = doc.getPlayers().stream()
                .filter(p -> p.getPlayerId().equals(playerId))
                .findFirst();
        if (targetOpt.isPresent()) {
            PrivateRoomDocument.RoomPlayer rp = targetOpt.get();
            refundSinglePlayer(doc, rp, "Left private room before start");
            doc.getPlayers().remove(rp);
            for (int i = 0; i < doc.getPlayers().size(); i++) {
                doc.getPlayers().get(i).setSeat(i);
            }
            doc.setGrossCollectionRs(Math.max(0, doc.getGrossCollectionRs() - rp.getDebitedAmount()));
        }
        return false;
    }

    public synchronized Map<String, Object> kickPlayer(String rawCode, String hostPlayerId, String targetPlayerId) {
        String roomCode = normalizeCode(rawCode);
        PrivateRoomDocument doc = roomRepo.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + roomCode));

        syncIfRunning(doc);
        if (!doc.getHostPlayerId().equals(hostPlayerId)) {
            throw new IllegalStateException("Only the room host can kick players.");
        }
        if (!"WAITING".equals(doc.getStatus())) {
            throw new IllegalStateException("Players can only be kicked while the room is WAITING.");
        }
        if (hostPlayerId.equals(targetPlayerId)) {
            throw new IllegalArgumentException("Host cannot kick themselves. Use Close Room instead.");
        }

        PrivateRoomDocument.RoomPlayer target = doc.getPlayers().stream()
                .filter(p -> p.getPlayerId().equals(targetPlayerId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Player is not in this room."));

        refundSinglePlayer(doc, target, "Removed from private room by host");
        doc.getPlayers().remove(target);
        for (int i = 0; i < doc.getPlayers().size(); i++) {
            doc.getPlayers().get(i).setSeat(i);
        }
        doc.setGrossCollectionRs(Math.max(0, doc.getGrossCollectionRs() - target.getDebitedAmount()));
        roomRepo.save(doc);

        log.info("[PrivateRoom] Host {} kicked {} from room {}", hostPlayerId, targetPlayerId, roomCode);
        return Map.of("success", true, "room", toView(doc, hostPlayerId));
    }

    private void ensureNoOtherWaitingRoom(String playerId, String allowedRoomCode) {
        List<PrivateRoomDocument> mine = roomRepo.findByPlayersPlayerIdOrderByCreatedAtDesc(playerId);
        for (PrivateRoomDocument d : mine) {
            if (d.getParentRoomCode() != null) {
                continue;
            }
            if ("WAITING".equals(d.getStatus())
                    && (allowedRoomCode == null || !allowedRoomCode.equals(d.getRoomCode()))) {
                PrivateRoomDocument.RoomPlayer rp = d.getPlayers().stream()
                        .filter(p -> p.getPlayerId().equals(playerId))
                        .findFirst()
                        .orElse(null);
                if (d.getMatchNumber() >= 2 && rp != null && !rp.isReturnedToLobby() && !rp.isReady() && rp.getDebitedAmount() <= 0) {
                    removeOrTransferOnLeave(d, playerId, false);
                    roomRepo.save(d);
                    continue;
                }
                throw new IllegalStateException(
                        "You are already in an active waiting room (" + d.getRoomCode() + "). Leave or close it first.");
            }
        }
    }

    public synchronized Map<String, Object> startRoom(String rawCode, String playerId) {
        String roomCode = normalizeCode(rawCode);
        PrivateRoomDocument doc = roomRepo.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + roomCode));

        syncIfRunning(doc);
        if (!doc.getHostPlayerId().equals(playerId)) {
            throw new IllegalStateException("Only the room host can start the game.");
        }
        if (!"WAITING".equals(doc.getStatus())) {
            throw new IllegalStateException("Room is already " + doc.getStatus());
        }
        if (doc.getPlayers().size() < 2) {
            throw new IllegalStateException("At least 2 players are required to start the room.");
        }

        List<String> unreadyNames = doc.getPlayers().stream()
                .filter(p -> !p.getPlayerId().equals(doc.getHostPlayerId()) && !p.isReady())
                .map(p -> p.getDisplayName() != null && !p.getDisplayName().isBlank() ? p.getDisplayName() : p.getPlayerId())
                .toList();
        if (!unreadyNames.isEmpty()) {
            throw new IllegalStateException("Waiting for players to Ready up: " + String.join(", ", unreadyNames));
        }

        if (doc.getStakeTier() > 0) {
            for (PrivateRoomDocument.RoomPlayer rp : doc.getPlayers()) {
                if (rp.getDebitedAmount() <= 0 || rp.isRefunded()) {
                    if (!rp.getPlayerId().equals(doc.getHostPlayerId())) {
                        throw new IllegalStateException("Player " + rp.getDisplayName() + " has not paid the match stake.");
                    }
                    String escrowKey = matchEscrowKey(roomCode, doc.getMatchNumber(), rp.getPlayerId());
                    escrowPlayerStake(rp.getPlayerId(), doc.getStakeTier(), escrowKey, doc.getRulesetId(), roomCode);
                    rp.setEntryTxnId(escrowKey);
                    rp.setDebitedAmount(doc.getStakeTier());
                    rp.setRefunded(false);
                    rp.setReady(true);
                    doc.setGrossCollectionRs(doc.getGrossCollectionRs() + doc.getStakeTier());
                }
            }
        }
        PrivateRoomDocument.RoomPlayer hostPlayer = doc.getPlayers().stream()
                .filter(p -> p.getPlayerId().equals(doc.getHostPlayerId()))
                .findFirst()
                .orElse(null);
        if (hostPlayer != null) {
            hostPlayer.setReady(true);
            hostPlayer.setReturnedToLobby(true);
        }

        RummyRules rules = RulesetRegistry.getRuleset(doc.getRulesetId()).orElseGet(PointsRummyRules::new);
        String tableId = doc.getTableId();
        TableActor actor = tableManager.getOrCreateTable(tableId, rules);
        if (routingRegistry != null) {
            routingRegistry.registerTableOwnership(tableId);
        }
        actor.setExpectedPlayers(doc.getPlayers().size());
        actor.setStakeTier(doc.getStakeTier());

        String gameId = actor.getState().getGameId();
        for (int i = 0; i < doc.getPlayers().size(); i++) {
            PrivateRoomDocument.RoomPlayer rp = doc.getPlayers().get(i);
            if (escrows != null && doc.getStakeTier() > 0 && rp.getEntryTxnId() != null) {
                escrows.assignToTable(rp.getEntryTxnId(), tableId, gameId);
            }
            if (routingRegistry != null) {
                routingRegistry.registerPlayerTable(rp.getPlayerId(), tableId);
            }
            actor.processCommand(new JoinCommand(
                    UUID.randomUUID().toString(),
                    gameId,
                    rp.getPlayerId(),
                    rp.getDisplayName(),
                    i,
                    false,
                    Instant.now()
            ), "PRV_JOIN");
            actor.processCommand(new ReadyCommand(
                    UUID.randomUUID().toString(),
                    gameId,
                    rp.getPlayerId(),
                    Instant.now()
            ), "PRV_READY");
        }
        actor.armPrivateRoomStart(5);

        doc.setStatus("RUNNING");
        doc.setStartedAt(Instant.now());
        roomRepo.save(doc);

        log.info("[PrivateRoom] Started room {} -> table {} ({} players, {}, stake ₹{})",
                roomCode, tableId, doc.getPlayers().size(), doc.getRulesetId(), doc.getStakeTier());

        return Map.of("success", true, "tableId", tableId, "room", toView(doc, playerId));
    }

    public synchronized Map<String, Object> getRoom(String rawCode, String playerId) {
        String roomCode = normalizeCode(rawCode);
        PrivateRoomDocument doc = roomRepo.findByRoomCode(roomCode)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + roomCode));
        syncIfRunning(doc);
        return Map.of("success", true, "room", toView(doc, playerId));
    }

    public List<Map<String, Object>> listMyRooms(String playerId) {
        return listMyRooms(playerId, null);
    }

    public synchronized List<Map<String, Object>> listMyRooms(String playerId, String rulesetsCsv) {
        Set<String> allowedRulesets = null;
        if (rulesetsCsv != null && !rulesetsCsv.isBlank()) {
            allowedRulesets = new HashSet<>();
            for (String token : rulesetsCsv.split(",")) {
                String trimmed = token.trim().toUpperCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    allowedRulesets.add(trimmed);
                }
            }
        }
        Set<String> filterSet = allowedRulesets;
        return roomRepo.findByPlayersPlayerIdOrderByCreatedAtDesc(playerId).stream()
                .filter(d -> d.getParentRoomCode() == null)
                .filter(d -> filterSet == null || filterSet.isEmpty() || (d.getRulesetId() != null && filterSet.contains(d.getRulesetId().toUpperCase(Locale.ROOT))))
                .limit(20)
                .map(d -> {
                    syncIfRunning(d);
                    return toView(d, playerId);
                })
                .toList();
    }

    public synchronized void onTableFinished(String tableId) {
        if (tableId == null || !tableId.startsWith("TBL_PRV_")) {
            return;
        }
        Optional<PrivateRoomDocument> opt = roomRepo.findByTableId(tableId);
        if (opt == null || opt.isEmpty()) {
            return;
        }
        PrivateRoomDocument doc = opt.get();
        if ("RUNNING".equals(doc.getStatus())) {
            syncRunningRoom(doc, Instant.now());
        }
    }

    private void syncIfRunning(PrivateRoomDocument doc) {
        if (doc != null && "RUNNING".equals(doc.getStatus())) {
            syncRunningRoom(doc, Instant.now());
        }
    }

    @Scheduled(fixedDelay = 3000)
    public synchronized void tickPrivateRooms() {
        List<PrivateRoomDocument> active = roomRepo.findByStatusIn(List.of("WAITING", "RUNNING", "CANCELLED"));
        Instant now = Instant.now();

        for (PrivateRoomDocument doc : active) {
            try {
                if ("WAITING".equals(doc.getStatus()) && doc.getExpiresAt() != null && now.isAfter(doc.getExpiresAt())) {
                    doc.setStatus("EXPIRED");
                    doc.setCancelledReason("Room expired after 15 minutes without starting.");
                    doc.setFinishedAt(now);
                    refundAllUnrefunded(doc, "Private room expired");
                    roomRepo.save(doc);
                } else if ("CANCELLED".equals(doc.getStatus())) {
                    String reason = doc.getCancelledReason() != null ? doc.getCancelledReason() : "Private room cancelled";
                    if (doc.getTableId() != null) {
                        tableManager.getTable(doc.getTableId()).ifPresent(actor -> {
                            String st = actor.getState().getStatus().name();
                            if (!"COMPLETED".equals(st) && !"ABORTED".equals(st)) {
                                actor.abortMatch(reason);
                            }
                        });
                    }
                    boolean anyUnrefunded = doc.getPlayers().stream().anyMatch(p -> !p.isRefunded() && p.getDebitedAmount() > 0);
                    if (anyUnrefunded) {
                        refundAllUnrefunded(doc, reason);
                        if (doc.getFinishedAt() == null) doc.setFinishedAt(now);
                        roomRepo.save(doc);
                    }
                } else if ("RUNNING".equals(doc.getStatus())) {
                    syncRunningRoom(doc, now);
                }
            } catch (Exception e) {
                log.warn("[PrivateRoom] Tick error for room {}: {}", doc.getRoomCode(), e.getMessage());
            }
        }
    }

    private void syncRunningRoom(PrivateRoomDocument doc, Instant now) {
        Optional<TableActor> actorOpt = tableManager.getTable(doc.getTableId());
        if (actorOpt.isEmpty()) {
            // Do not cancel if another healthy node hosts this table
            if (routingRegistry != null && routingRegistry.isOwnedByRemoteServer(doc.getTableId())) {
                String owner = routingRegistry.getServerForTable(doc.getTableId()).orElse(null);
                if (owner != null && (clusterNodes == null || clusterNodes.isAlive(owner))) {
                    return;
                }
            }

            // Check if the game already completed / settled before table eviction
            if (tryHydrateCompletedRoomFromDb(doc, now)) {
                return;
            }

            if (doc.getStartedAt() != null && now.isAfter(doc.getStartedAt().plusSeconds(10))) {
                doc.setStatus("CANCELLED");
                doc.setCancelledReason("Table closed or aborted");
                doc.setFinishedAt(now);
                refundAllUnrefunded(doc, "Private room table closed unexpectedly");
                roomRepo.save(doc);
            }
            return;
        }

        TableActor actor = actorOpt.get();
        GameSettlementResult settlement = actor.getLastSettlement();
        if (settlement == null && doc.getStakeTier() > 0 && actor.isMatchFinished() && walletService != null) {
            String gameId = actor.getState().getGameId();
            if (gameId != null) {
                settlement = walletService.getSettlement(gameId);
            }
        }
        if (settlement != null) {
            archiveCompletedMatchAndResetToLobby(doc, settlement, actor, settlement.winnerPlayerId(), now);
        } else if ("ABORTED".equals(actor.getState().getStatus().name())
                || (actor.isMatchFinished() && !"COMPLETED".equals(actor.getState().getStatus().name()))) {
            doc.setStatus("CANCELLED");
            doc.setCancelledReason("Table aborted");
            doc.setFinishedAt(now);
            refundAllUnrefunded(doc, "Private room aborted");
            roomRepo.save(doc);
        } else if (doc.getStakeTier() == 0
                && (actor.getTournamentWinnerId() != null || "COMPLETED".equals(actor.getState().getStatus().name()))) {
            String winnerId = actor.getTournamentWinnerId() != null
                    ? actor.getTournamentWinnerId()
                    : actor.getState().getWinnerPlayerId();
            archiveCompletedMatchAndResetToLobby(doc, null, actor, winnerId, now);
        }
    }

    private boolean tryHydrateCompletedRoomFromDb(PrivateRoomDocument doc, Instant now) {
        if (gameRepo == null || doc.getTableId() == null) {
            return false;
        }
        List<GameDocument> games = gameRepo.findByTableId(doc.getTableId());
        if (games == null || games.isEmpty()) {
            return false;
        }
        GameDocument completed = games.stream()
                .filter(g -> g != null && "COMPLETED".equalsIgnoreCase(g.getStatus()))
                .reduce((first, second) -> second)
                .orElse(null);
        if (completed == null) {
            return false;
        }
        String gameId = completed.getGameId();
        if (settlementJobs != null && gameId != null) {
            Optional<SettlementJobDocument> jobOpt = settlementJobs.find(gameId);
            if (jobOpt.isPresent()) {
                String jobStatus = jobOpt.get().getStatus();
                if ("PENDING".equals(jobStatus) || "RETRY".equals(jobStatus)) {
                    return true; // Wait for settlement retry to finish
                }
            }
        }
        GameSettlementResult cached = walletService != null && gameId != null ? walletService.getSettlement(gameId) : null;
        Instant finishedAt = completed.getFinishedAt() != null ? completed.getFinishedAt() : now;
        String winnerId = cached != null ? cached.winnerPlayerId() : completed.getWinnerPlayerId();
        archiveCompletedMatchAndResetToLobby(doc, cached, null, winnerId, finishedAt);
        return true;
    }

    private void archiveCompletedMatchAndResetToLobby(
            PrivateRoomDocument doc,
            GameSettlementResult settlement,
            TableActor actor,
            String fallbackWinnerId,
            Instant now
    ) {
        if (settlement != null) {
            applySettlementToRoom(doc, settlement, actor, now);
        } else {
            String winId = fallbackWinnerId;
            String winName = resolveWinnerName(doc, actor, winId);
            doc.setWinnerPlayerId(winId);
            doc.setWinnerDisplayName(winName);
            doc.setStatus("COMPLETED");
            doc.setFinishedAt(now);
        }

        int completedMatchNo = Math.max(1, doc.getMatchNumber());
        String archiveCode = doc.getRoomCode() + "#M" + completedMatchNo;
        if (roomRepo.findByRoomCode(archiveCode).isEmpty()) {
            PrivateRoomDocument archive = new PrivateRoomDocument();
            archive.setRoomCode(archiveCode);
            archive.setParentRoomCode(doc.getRoomCode());
            archive.setMatchNumber(completedMatchNo);
            archive.setTableId(doc.getTableId());
            archive.setHostPlayerId(doc.getHostPlayerId());
            archive.setHostDisplayName(doc.getHostDisplayName());
            archive.setRulesetId(doc.getRulesetId());
            archive.setMaxPlayers(doc.getMaxPlayers());
            archive.setStakeTier(doc.getStakeTier());
            archive.setStatus("COMPLETED");
            archive.setGrossCollectionRs(doc.getGrossCollectionRs());
            archive.setPlatformRakeRs(doc.getPlatformRakeRs());
            archive.setRakeRate(doc.getRakeRate());
            archive.setWinnerPayoutRs(doc.getWinnerPayoutRs());
            archive.setRefundedTotalRs(doc.getRefundedTotalRs());
            archive.setWinnerPlayerId(doc.getWinnerPlayerId());
            archive.setWinnerDisplayName(doc.getWinnerDisplayName());
            archive.setCreatedAt(doc.getStartedAt() != null ? doc.getStartedAt() : doc.getCreatedAt());
            archive.setExpiresAt(doc.getExpiresAt());
            archive.setStartedAt(doc.getStartedAt());
            archive.setFinishedAt(now);
            List<PrivateRoomDocument.RoomPlayer> copiedPlayers = new ArrayList<>();
            for (PrivateRoomDocument.RoomPlayer rp : doc.getPlayers()) {
                PrivateRoomDocument.RoomPlayer copy = new PrivateRoomDocument.RoomPlayer();
                copy.setPlayerId(rp.getPlayerId());
                copy.setDisplayName(rp.getDisplayName());
                copy.setSeat(rp.getSeat());
                copy.setEntryTxnId(rp.getEntryTxnId());
                copy.setDebitedAmount(rp.getDebitedAmount());
                copy.setRefunded(rp.isRefunded());
                copy.setPenaltyPoints(rp.getPenaltyPoints());
                copy.setLossAmount(rp.getLossAmount());
                copy.setRefundAmount(rp.getRefundAmount());
                copy.setWinAmount(rp.getWinAmount());
                copy.setNetWalletDelta(rp.getNetWalletDelta());
                copy.setReady(rp.isReady());
                copy.setReturnedToLobby(rp.isReturnedToLobby());
                copy.setJoinedAt(rp.getJoinedAt());
                copiedPlayers.add(copy);
            }
            archive.setPlayers(copiedPlayers);
            roomRepo.save(archive);
        }

        // Preserve summary of the match that just finished for the lobby banner
        doc.setLastMatchNumber(completedMatchNo);
        doc.setLastWinnerPlayerId(doc.getWinnerPlayerId());
        doc.setLastWinnerDisplayName(doc.getWinnerDisplayName());
        doc.setLastWinnerPayoutRs(doc.getWinnerPayoutRs());

        // Reset the room back to PUBG-style WAITING lobby for the next match
        int nextMatchNo = completedMatchNo + 1;
        doc.setMatchNumber(nextMatchNo);
        doc.setTableId(tableIdForMatch(doc.getRoomCode(), nextMatchNo));
        doc.setStatus("WAITING");
        doc.setCancelledReason(null);
        doc.setExpiresAt(now.plus(ROOM_EXPIRY_MINUTES, ChronoUnit.MINUTES));
        doc.setStartedAt(null);
        doc.setFinishedAt(null);
        doc.setGrossCollectionRs(0);
        doc.setPlatformRakeRs(0);
        doc.setRakeRate(0);
        doc.setWinnerPayoutRs(0);
        doc.setRefundedTotalRs(0);
        doc.setWinnerPlayerId(null);
        doc.setWinnerDisplayName(null);

        for (int i = 0; i < doc.getPlayers().size(); i++) {
            PrivateRoomDocument.RoomPlayer rp = doc.getPlayers().get(i);
            rp.setSeat(i);
            rp.setEntryTxnId(null);
            rp.setDebitedAmount(0);
            rp.setRefunded(false);
            rp.setPenaltyPoints(0);
            rp.setLossAmount(0);
            rp.setRefundAmount(0);
            rp.setWinAmount(0);
            rp.setNetWalletDelta(0);
            rp.setReady(false);
            rp.setReturnedToLobby(false);
        }

        roomRepo.save(doc);
        log.info("[PrivateRoom] Archived match #{} of room {} ({}) and reset lobby to WAITING for match #{} -> {}",
                completedMatchNo, doc.getRoomCode(), archiveCode, nextMatchNo, doc.getTableId());
    }

    private String resolveWinnerName(PrivateRoomDocument doc, TableActor actor, String winnerId) {
        if (winnerId == null) return null;
        if (actor != null) {
            String fromActor = actor.getState().getPlayers().stream()
                    .filter(p -> winnerId.equals(p.getPlayerId()))
                    .map(PlayerState::getDisplayName)
                    .findFirst()
                    .orElse(null);
            if (fromActor != null) return fromActor;
        }
        return doc.getPlayers().stream()
                .filter(p -> winnerId.equals(p.getPlayerId()))
                .map(PrivateRoomDocument.RoomPlayer::getDisplayName)
                .findFirst()
                .orElse(winnerId);
    }

    private void applySettlementToRoom(PrivateRoomDocument doc, GameSettlementResult settlement, TableActor actor, Instant now) {
        doc.setGrossCollectionRs(settlement.totalGrossPot().doubleValue());
        doc.setPlatformRakeRs(settlement.platformRakeAmount().doubleValue());
        doc.setRakeRate(settlement.platformRakeRate().doubleValue());
        doc.setWinnerPayoutRs(settlement.netWinnerPrize().doubleValue());
        doc.setWinnerPlayerId(settlement.winnerPlayerId());
        String winName = actor != null
                ? actor.getState().getPlayers().stream()
                        .filter(p -> p.getPlayerId().equals(settlement.winnerPlayerId()))
                        .map(PlayerState::getDisplayName)
                        .findFirst()
                        .orElse(null)
                : null;
        if (winName == null) {
            winName = doc.getPlayers().stream()
                    .filter(p -> p.getPlayerId().equals(settlement.winnerPlayerId()))
                    .map(PrivateRoomDocument.RoomPlayer::getDisplayName)
                    .findFirst()
                    .orElse(settlement.winnerPlayerId());
        }
        doc.setWinnerDisplayName(winName);
        if (settlement.playerDetails() != null) {
            for (PrivateRoomDocument.RoomPlayer rp : doc.getPlayers()) {
                GameSettlementResult.PlayerSettlementDetail det = settlement.playerDetails().get(rp.getPlayerId());
                if (det != null) {
                    rp.setPenaltyPoints(det.penaltyPoints());
                    rp.setLossAmount(det.lossAmount() != null ? det.lossAmount().doubleValue() : 0.0);
                    rp.setRefundAmount(det.refundAmount() != null ? det.refundAmount().doubleValue() : 0.0);
                    rp.setWinAmount(det.winAmount() != null ? det.winAmount().doubleValue() : 0.0);
                    rp.setNetWalletDelta(det.netWalletDelta() != null ? det.netWalletDelta().doubleValue() : 0.0);
                }
            }
        }
        doc.setStatus("COMPLETED");
        doc.setFinishedAt(now);
    }

    private void escrowPlayerStake(String playerId, int stakeTier, String escrowKey, String rulesetId, String roomCode) {
        if (walletService == null || stakeTier <= 0) return;
        if (escrows != null) {
            escrows.open(escrowKey, playerId, stakeTier, null, null);
        }
        try {
            walletService.debit(
                    playerId,
                    BigDecimal.valueOf(stakeTier),
                    "PRIVATE_ROOM_ENTRY",
                    escrowKey,
                    roomCode,
                    "Private Room Entry (" + rulesetId + "): " + roomCode,
                    Map.of("roomCode", roomCode, "rulesetId", rulesetId, "stakeTier", stakeTier)
            );
        } catch (RuntimeException e) {
            if (escrows != null) {
                escrows.discard(escrowKey);
            }
            throw e;
        }
    }

    private void refundAllUnrefunded(PrivateRoomDocument doc, String reason) {
        for (PrivateRoomDocument.RoomPlayer rp : doc.getPlayers()) {
            refundSinglePlayer(doc, rp, reason);
        }
    }

    private void refundSinglePlayer(PrivateRoomDocument doc, PrivateRoomDocument.RoomPlayer rp, String reason) {
        if (rp.isRefunded() || rp.getDebitedAmount() <= 0 || walletService == null) {
            rp.setRefunded(true);
            return;
        }
        String key = rp.getEntryTxnId() != null ? rp.getEntryTxnId() : ("PRV_" + doc.getRoomCode() + "_" + rp.getPlayerId());
        if (escrows != null && !escrows.claimRefund(key)) {
            rp.setRefunded(true);
            return;
        }
        try {
            walletService.credit(
                    rp.getPlayerId(),
                    BigDecimal.valueOf(rp.getDebitedAmount()),
                    "PRIVATE_ROOM_REFUND",
                    "REFUND_" + key,
                    doc.getRoomCode(),
                    reason + " (" + doc.getRoomCode() + ")",
                    Map.of("roomCode", doc.getRoomCode())
            );
            rp.setRefunded(true);
            doc.setRefundedTotalRs(doc.getRefundedTotalRs() + rp.getDebitedAmount());
        } catch (Exception e) {
            if (escrows != null) escrows.reopen(key);
            log.error("[PrivateRoom] Failed refund for {} in room {}: {}", rp.getPlayerId(), doc.getRoomCode(), e.getMessage());
        }
    }

    private static String friendlyVariantName(String rulesetId) {
        return switch (rulesetId) {
            case "POINTS_13" -> "Point Rummy";
            case "POOL_101", "POOL_201" -> "Pool Rummy";
            case "DEALS_2", "DEALS_3" -> "Deals Rummy";
            case "RUMMY_21" -> "21-Card Rummy";
            default -> rulesetId;
        };
    }

    private String generateUniqueCode() {
        for (int attempt = 0; attempt < 20; attempt++) {
            StringBuilder sb = new StringBuilder(6);
            for (int i = 0; i < 6; i++) {
                sb.append(CODE_CHARS.charAt(RNG.nextInt(CODE_CHARS.length())));
            }
            String code = sb.toString();
            if (roomRepo.findByRoomCode(code).isEmpty()) return code;
        }
        return "RM" + Long.toString(System.currentTimeMillis(), 36).toUpperCase().substring(0, 4);
    }

    private static String normalizeCode(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Room code is required.");
        return raw.trim().toUpperCase();
    }

    private static String tableIdForMatch(String roomCode, int matchNumber) {
        return matchNumber <= 1 ? ("TBL_PRV_" + roomCode) : ("TBL_PRV_" + roomCode + "_M" + matchNumber);
    }

    private static String matchEscrowKey(String roomCode, int matchNumber, String playerId) {
        return matchNumber <= 1
                ? ("PRV_" + roomCode + "_" + playerId)
                : ("PRV_" + roomCode + "_M" + matchNumber + "_" + playerId);
    }

    private Map<String, Object> toView(PrivateRoomDocument doc, String viewerId) {
        boolean matchSettling = false;
        if ("RUNNING".equals(doc.getStatus()) && doc.getTableId() != null && tableManager != null) {
            matchSettling = tableManager.getTable(doc.getTableId())
                    .map(TableActor::isMatchFinished)
                    .orElse(false);
        }
        boolean allGuestsReady = doc.getPlayers().size() >= 2 && doc.getPlayers().stream()
                .filter(p -> !p.getPlayerId().equals(doc.getHostPlayerId()))
                .allMatch(PrivateRoomDocument.RoomPlayer::isReady);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("roomCode", doc.getRoomCode());
        m.put("tableId", doc.getTableId());
        m.put("hostPlayerId", doc.getHostPlayerId());
        m.put("hostDisplayName", doc.getHostDisplayName());
        m.put("rulesetId", doc.getRulesetId());
        m.put("maxPlayers", doc.getMaxPlayers());
        m.put("stakeTier", doc.getStakeTier());
        m.put("status", doc.getStatus());
        m.put("matchNumber", Math.max(1, doc.getMatchNumber()));
        m.put("allReady", allGuestsReady);
        m.put("matchSettling", matchSettling);
        m.put("isHost", viewerId != null && viewerId.equals(doc.getHostPlayerId()));
        m.put("players", doc.getPlayers());
        m.put("grossCollectionRs", doc.getGrossCollectionRs());
        m.put("platformRakeRs", doc.getPlatformRakeRs());
        m.put("winnerPayoutRs", doc.getWinnerPayoutRs());
        m.put("winnerPlayerId", doc.getWinnerPlayerId());
        m.put("winnerDisplayName", doc.getWinnerDisplayName());
        m.put("lastMatchNumber", doc.getLastMatchNumber());
        m.put("lastWinnerPlayerId", doc.getLastWinnerPlayerId());
        m.put("lastWinnerDisplayName", doc.getLastWinnerDisplayName());
        m.put("lastWinnerPayoutRs", doc.getLastWinnerPayoutRs());
        m.put("createdAt", doc.getCreatedAt());
        m.put("expiresAt", doc.getExpiresAt());
        m.put("startedAt", doc.getStartedAt());
        m.put("finishedAt", doc.getFinishedAt());
        return m;
    }
}
