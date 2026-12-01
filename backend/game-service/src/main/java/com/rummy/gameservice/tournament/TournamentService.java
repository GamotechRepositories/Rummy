package com.rummy.gameservice.tournament;

import com.rummy.engine.command.JoinCommand;
import com.rummy.engine.command.ReadyCommand;
import com.rummy.engine.model.PlayerState;
import com.rummy.engine.rules.DealsRummyRules;
import com.rummy.engine.rules.PointsRummyRules;
import com.rummy.engine.rules.RulesetRegistry;
import com.rummy.engine.rules.RummyRules;
import com.rummy.gameservice.actor.TableActor;
import com.rummy.gameservice.actor.TableManager;
import com.rummy.gameservice.cluster.ClusterNodeService;
import com.rummy.gameservice.notification.PlayerNotificationService;
import com.rummy.gameservice.persistence.document.GameDocument;
import com.rummy.gameservice.persistence.repository.GameRepository;
import com.rummy.gameservice.routing.TableRoutingRegistry;
import com.rummy.gameservice.wallet.WalletService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates 6-player Rummy multi-table tournaments at scale (hundreds of thousands of players
 * and multiple concurrent tournaments):
 * - Lock-free atomic slot reservation & normalized {@code tournament_entries} /
 *   {@code tournament_round_outcomes} collections (never hits MongoDB's 16MB doc cap)
 * - In-memory O(1) public lobby snapshot cache + Redis-pipelined batch routing
 * - Race-free STARTING -> RUNNING check-in handoff (tables/routing live before status flips)
 * - Parallel table creation & virtual-thread async refunds/payouts
 * - Admin-scheduled multi-round progression + bulk player notifications
 */
@Service
public class TournamentService {

    private static final Logger log = LoggerFactory.getLogger(TournamentService.class);
    private static final long PUBLIC_CACHE_TTL_MS = 400L;
    private static final int BULK_BATCH_SIZE = 1000;
    private static final List<String> ACTIVE_AND_RECENT_STATUSES =
            List.of("REGISTERING", "STARTING", "RUNNING", "COMPLETED", "CANCELLED");

    private final TournamentRepository tournamentRepository;
    private final TableManager tableManager;
    private final TableRoutingRegistry routingRegistry;
    private final WalletService walletService;

    /** Maps playerId -> currently assigned active tournament tableId for fast local auto-seating. */
    private final Map<String, String> playerActiveTable = new ConcurrentHashMap<>();
    private final Map<String, Object> tournamentLocks = new ConcurrentHashMap<>();
    private final ExecutorService schedulerWorkers = Executors.newVirtualThreadPerTaskExecutor();
    private final ExecutorService tableInitPool = Executors.newFixedThreadPool(
            Math.max(4, Math.min(32, Runtime.getRuntime().availableProcessors() * 2)));
    private final AtomicBoolean refundJobRunning = new AtomicBoolean(false);
    private final AtomicBoolean prizeJobRunning = new AtomicBoolean(false);
    private final AtomicBoolean indexesEnsured = new AtomicBoolean(false);
    private final Object cacheBuildLock = new Object();

    private volatile CachedPublicSnapshot cachedSnapshot;
    private volatile long cacheInvalidatedAt = 0L;

    private ClusterNodeService clusterNodes;
    private GameRepository gameRepository;
    private MongoTemplate mongoTemplate;
    private PlayerNotificationService notificationService;
    private TournamentEntryRepository entryRepository;
    private TournamentRoundOutcomeRepository outcomeRepository;
    private int roundAutoStartGraceSeconds = 10;

    public TournamentService(
            TournamentRepository tournamentRepository,
            TableManager tableManager,
            @Autowired(required = false) TableRoutingRegistry routingRegistry,
            @Autowired(required = false) WalletService walletService) {
        this.tournamentRepository = tournamentRepository;
        this.tableManager = tableManager;
        this.routingRegistry = routingRegistry;
        this.walletService = walletService;
        if (this.tableManager != null) {
            this.tableManager.setTournamentTableFinishedListener(this::onTournamentTableFinished);
        }
    }

    @Autowired(required = false)
    public void setClusterNodes(ClusterNodeService clusterNodes) {
        this.clusterNodes = clusterNodes;
    }

    @Autowired(required = false)
    public void setGameRepository(GameRepository gameRepository) {
        this.gameRepository = gameRepository;
    }

    @Autowired(required = false)
    public void setMongoTemplate(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
        ensureNormalizedIndexes();
    }

    @Autowired(required = false)
    public void setNotificationService(PlayerNotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @Autowired(required = false)
    public void setEntryRepository(TournamentEntryRepository entryRepository) {
        this.entryRepository = entryRepository;
    }

    @Autowired(required = false)
    public void setOutcomeRepository(TournamentRoundOutcomeRepository outcomeRepository) {
        this.outcomeRepository = outcomeRepository;
    }

    public void setRoundAutoStartGraceSeconds(int seconds) {
        this.roundAutoStartGraceSeconds = Math.max(1, seconds);
    }

    @PostConstruct
    public void ensureNormalizedIndexes() {
        if (mongoTemplate == null || !indexesEnsured.compareAndSet(false, true)) {
            return;
        }
        try {
            mongoTemplate.indexOps(TournamentEntryDocument.class).ensureIndex(
                    new Index()
                            .on("tournamentId", Sort.Direction.ASC)
                            .on("checkedIn", Sort.Direction.ASC)
                            .named("idx_trn_entry_checkin"));
            mongoTemplate.indexOps(TournamentEntryDocument.class).ensureIndex(
                    new Index()
                            .on("tournamentId", Sort.Direction.ASC)
                            .on("refunded", Sort.Direction.ASC)
                            .named("idx_trn_entry_refund"));
            mongoTemplate.indexOps(TournamentEntryDocument.class).ensureIndex(
                    new Index()
                            .on("tournamentId", Sort.Direction.ASC)
                            .on("qualifiedForNextRound", Sort.Direction.ASC)
                            .named("idx_trn_entry_qualified"));
            mongoTemplate.indexOps(TournamentEntryDocument.class).ensureIndex(
                    new Index()
                            .on("playerId", Sort.Direction.ASC)
                            .on("registeredAt", Sort.Direction.DESC)
                            .named("idx_trn_entry_player"));
            mongoTemplate.indexOps(TournamentRoundOutcomeDocument.class).ensureIndex(
                    new Index()
                            .on("tournamentId", Sort.Direction.ASC)
                            .on("roundNumber", Sort.Direction.ASC)
                            .named("idx_trn_outcome_round"));
        } catch (Exception e) {
            log.warn("[Tournament] Could not ensure normalized tournament indexes cleanly: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        schedulerWorkers.shutdownNow();
        tableInitPool.shutdownNow();
    }

    private boolean useExternalEntries() {
        return mongoTemplate != null && entryRepository != null;
    }

    private boolean useExternalOutcomes() {
        return mongoTemplate != null && outcomeRepository != null;
    }

    private void invalidatePublicCache() {
        cacheInvalidatedAt = System.currentTimeMillis();
    }

    private Object lockFor(String tournamentId) {
        return tournamentLocks.computeIfAbsent(tournamentId, k -> new Object());
    }

    private static String extractTournamentId(String tableId) {
        if (tableId == null || !tableId.startsWith("TBL_TRN_")) {
            return null;
        }
        String remainder = tableId.substring("TBL_TRN_".length());
        int rIdx = remainder.lastIndexOf("_R");
        return rIdx > 0 ? remainder.substring(0, rIdx) : remainder;
    }

    private static Integer extractRoundNumber(String tableId) {
        if (tableId == null || !tableId.startsWith("TBL_TRN_")) {
            return null;
        }
        String remainder = tableId.substring("TBL_TRN_".length());
        int rIdx = remainder.lastIndexOf("_R");
        if (rIdx <= 0) {
            return null;
        }
        String tail = remainder.substring(rIdx + 2);
        int underscore = tail.indexOf('_');
        String roundStr = underscore > 0 ? tail.substring(0, underscore) : tail;
        try {
            return Integer.parseInt(roundStr);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private TournamentDocument findTournamentMetadata(String tournamentId) {
        if (mongoTemplate != null) {
            Query q = Query.query(Criteria.where("tournamentId").is(tournamentId));
            q.fields()
                    .exclude("registrations")
                    .exclude("checkedInPlayerIds")
                    .exclude("playerActiveTables")
                    .exclude("rounds.tableOutcomes");
            TournamentDocument doc = mongoTemplate.findOne(q, TournamentDocument.class);
            if (doc != null) {
                return doc;
            }
        }
        return tournamentRepository.findByTournamentId(tournamentId).orElse(null);
    }

    // ── Public Query ──────────────────────────────────────────────────────────

    public Optional<String> getTournamentVariant(String tournamentId) {
        if (tournamentId == null || tournamentId.isBlank()) {
            return Optional.empty();
        }
        TournamentDocument doc = findTournamentMetadata(tournamentId);
        return Optional.ofNullable(doc)
                .map(t -> (t.getVariant() != null && !t.getVariant().isBlank()) ? t.getVariant() : "DEALS_3");
    }

    public List<Map<String, Object>> listPublicTournaments(String playerId) {
        return listPublicTournaments(playerId, null);
    }

    public List<Map<String, Object>> listPublicTournaments(String playerId, String variant) {
        if (useExternalEntries() || useExternalOutcomes()) {
            return listPublicTournamentsFast(playerId, variant);
        }
        return listPublicTournamentsLegacy(playerId, variant);
    }

    private List<Map<String, Object>> listPublicTournamentsFast(String playerId, String variant) {
        CachedPublicSnapshot snapshot = getOrBuildPublicSnapshot();
        Map<String, TournamentEntryDocument> myEntries = new HashMap<>();
        if (playerId != null && !playerId.isBlank() && entryRepository != null) {
            List<TournamentEntryDocument> entries = entryRepository.findByPlayerIdOrderByRegisteredAtDesc(playerId);
            if (entries != null) {
                for (TournamentEntryDocument e : entries) {
                    myEntries.put(e.getTournamentId(), e);
                }
            }
        }

        Instant cutoff = Instant.now().minus(7, ChronoUnit.DAYS);
        List<Map<String, Object>> result = new ArrayList<>();
        for (PublicTournamentSummary s : snapshot.summaries()) {
            if (variant != null && !variant.isBlank() && !variant.equalsIgnoreCase(s.variant())) {
                continue;
            }
            TournamentEntryDocument myEntry = myEntries.get(s.tournamentId());
            boolean isRegistered = myEntry != null;
            boolean isCheckedIn = myEntry != null && myEntry.isCheckedIn();
            String trnPrefix = "TBL_TRN_" + s.tournamentId() + "_";

            if (!isRegistered && s.hasLegacyData() && playerId != null) {
                isRegistered = s.legacyRegisteredIds().contains(playerId);
                isCheckedIn = s.legacyCheckedInIds().contains(playerId);
            }

            if ("CANCELLED".equals(s.status()) || "COMPLETED".equals(s.status())) {
                if (!isRegistered || (s.startsAt() != null && s.startsAt().isBefore(cutoff))) {
                    continue;
                }
            }

            String activeTbl = myEntry != null ? myEntry.getActiveTableId() : null;
            if (activeTbl == null && s.hasLegacyData() && playerId != null) {
                activeTbl = s.legacyActiveTables().get(playerId);
            }
            if (activeTbl == null && playerId != null) {
                String fromMem = playerActiveTable.get(playerId);
                if (fromMem != null && fromMem.startsWith(trnPrefix)) {
                    activeTbl = fromMem;
                } else if (routingRegistry != null) {
                    String fromRouting = routingRegistry.getTableForPlayer(playerId).orElse(null);
                    if (fromRouting != null && fromRouting.startsWith(trnPrefix)) {
                        activeTbl = fromRouting;
                    }
                }
            }

            String assignedTableId = null;
            boolean waitingForNextRound = false;
            boolean awaitingNextRoundSchedule = false;
            boolean eligibleForNextRound = false;
            boolean eliminated = false;
            Integer pendingRoundNumber = null;
            Instant nextRoundScheduledAt = null;
            int currentRoundNumber = s.currentRoundNumber();
            int finishedTables = s.finishedTables();
            int totalTablesInRound = s.totalTablesInRound();
            boolean isRoundTableWinner = false;

            if (isRegistered && isCheckedIn && "RUNNING".equals(s.status())) {
                if (currentRoundNumber > 0) {
                    if (s.awaitingNextRoundSchedule()) {
                        awaitingNextRoundSchedule = true;
                        pendingRoundNumber = s.pendingRoundNumber();
                        nextRoundScheduledAt = s.nextRoundScheduledAt();
                        eligibleForNextRound = playerId != null && s.pendingRoundPlayerSet().contains(playerId);
                        eliminated = !eligibleForNextRound;
                    } else if (activeTbl != null && s.currentRoundTableSet().contains(activeTbl)) {
                        String winnerFromSnapshot = s.tableWinnersByTableId().get(activeTbl);
                        boolean tblDone = winnerFromSnapshot != null;
                        if (winnerFromSnapshot != null && playerId != null && playerId.equals(winnerFromSnapshot)) {
                            isRoundTableWinner = true;
                        }
                        if (!tblDone) {
                            Optional<TableActor> actorOpt = tableManager.getTable(activeTbl);
                            if (actorOpt.isPresent() && actorOpt.get().getTournamentWinnerId() != null) {
                                tblDone = true;
                                if (playerId != null && playerId.equals(actorOpt.get().getTournamentWinnerId())) {
                                    isRoundTableWinner = true;
                                }
                            }
                        }
                        if (!tblDone) {
                            assignedTableId = activeTbl;
                        } else if (totalTablesInRound > 1) {
                            waitingForNextRound = true;
                        }
                    } else if (myEntry != null && myEntry.isEliminated()) {
                        eliminated = true;
                    } else {
                        eliminated = true;
                    }
                } else if (activeTbl != null) {
                    assignedTableId = activeTbl;
                }
            }

            Integer myRank = null;
            double myPrizeRs = 0.0;
            if ("COMPLETED".equals(s.status()) && playerId != null) {
                TournamentDocument.FinalRanking fr = s.finalRankingByPlayer().get(playerId);
                if (fr != null) {
                    myRank = fr.getRank();
                    myPrizeRs = fr.getPrizeRs();
                } else if (myEntry != null && myEntry.getFinalRank() != null) {
                    myRank = myEntry.getFinalRank();
                    myPrizeRs = myEntry.getPrizeRs();
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("tournamentId", s.tournamentId());
            item.put("title", s.title());
            item.put("variant", s.variant());
            item.put("entryFeeRs", s.entryFeeRs());
            item.put("prizePoolRs", s.fixedPrizeRs());
            item.put("isGuaranteed", true);
            item.put("minPlayers", s.minPlayers());
            item.put("maxPlayers", s.maxPlayers());
            item.put("registered", s.registeredCount());
            item.put("checkedInCount", s.checkedInCount());
            item.put("checkInWindowMinutes", s.checkInWindowMinutes());
            item.put("checkInEndsAt", s.checkInEndsAt());
            item.put("registrationStartsAt", s.registrationStartsAt());
            item.put("registrationEndsAt", s.registrationEndsAt());
            item.put("startsAt", s.startsAt());
            item.put("status", s.status());
            item.put("isRegistered", isRegistered);
            item.put("isCheckedIn", isCheckedIn);
            if (myRank != null) {
                item.put("myRank", myRank);
            }
            item.put("myPrizeRs", myPrizeRs);
            if (s.cancelledReason() != null) {
                item.put("cancelledReason", s.cancelledReason());
            }
            if (assignedTableId != null) {
                item.put("assignedTableId", assignedTableId);
            }
            if (currentRoundNumber > 0) {
                item.put("currentRoundNumber", currentRoundNumber);
                item.put("finishedTables", finishedTables);
                item.put("totalTablesInRound", totalTablesInRound);
                item.put("isRoundTableWinner", isRoundTableWinner);
            }
            if (waitingForNextRound) {
                item.put("waitingForNextRound", true);
            }
            if (awaitingNextRoundSchedule) {
                item.put("awaitingNextRoundSchedule", true);
                if (pendingRoundNumber != null) {
                    item.put("pendingRoundNumber", pendingRoundNumber);
                }
                if (nextRoundScheduledAt != null) {
                    item.put("nextRoundScheduledAt", nextRoundScheduledAt);
                }
                item.put("eligibleForNextRound", eligibleForNextRound);
            }
            if (eliminated) {
                item.put("eliminated", true);
            }
            result.add(item);
        }
        return result;
    }

    private CachedPublicSnapshot getOrBuildPublicSnapshot() {
        CachedPublicSnapshot current = cachedSnapshot;
        long nowMs = System.currentTimeMillis();
        if (current != null
                && (nowMs - current.builtAtMs()) < PUBLIC_CACHE_TTL_MS
                && current.builtAtMs() >= cacheInvalidatedAt) {
            return current;
        }
        synchronized (cacheBuildLock) {
            current = cachedSnapshot;
            nowMs = System.currentTimeMillis();
            if (current != null
                    && (nowMs - current.builtAtMs()) < PUBLIC_CACHE_TTL_MS
                    && current.builtAtMs() >= cacheInvalidatedAt) {
                return current;
            }
            CachedPublicSnapshot rebuilt = buildPublicSnapshot();
            cachedSnapshot = rebuilt;
            return rebuilt;
        }
    }

    private CachedPublicSnapshot buildPublicSnapshot() {
        long startBuild = System.currentTimeMillis();
        Query q = Query.query(Criteria.where("status").in(ACTIVE_AND_RECENT_STATUSES))
                .with(Sort.by(Sort.Direction.ASC, "startsAt"));
        // Exclude massive per-player / per-table nested payloads; playerActiveTables is tiny only in legacy docs
        q.fields()
                .exclude("registrations")
                .exclude("checkedInPlayerIds")
                .exclude("playerActiveTables")
                .exclude("rounds.tableOutcomes");
        List<TournamentDocument> docs = mongoTemplate.find(q, TournamentDocument.class);
        List<PublicTournamentSummary> summaries = new ArrayList<>(docs.size());

        for (TournamentDocument t : docs) {
            String docVariant = (t.getVariant() != null && !t.getVariant().isBlank()) ? t.getVariant() : "DEALS_3";
            int regCount = t.getRegisteredCount();
            int checkCount = t.getCheckedInCount();
            boolean hasLegacy = false;
            Set<String> legacyReg = Collections.emptySet();
            Set<String> legacyCheck = Collections.emptySet();
            Map<String, String> legacyActive = Collections.emptyMap();

            // Check if a tiny legacy tournament lacked normalized entries
            if (regCount == 0 && t.getRegistrations() != null && !t.getRegistrations().isEmpty()) {
                hasLegacy = true;
                regCount = t.getRegistrations().size();
                legacyReg = new HashSet<>();
                for (TournamentDocument.Registration r : t.getRegistrations()) {
                    legacyReg.add(r.getPlayerId());
                }
                legacyCheck = t.getCheckedInPlayerIds() != null
                        ? new HashSet<>(t.getCheckedInPlayerIds())
                        : Collections.emptySet();
                checkCount = legacyCheck.size();
                legacyActive = t.getPlayerActiveTables() != null
                        ? new HashMap<>(t.getPlayerActiveTables())
                        : Collections.emptyMap();
            }

            int currentRoundNumber = 0;
            int totalTablesInRound = 0;
            int finishedTables = 0;
            Set<String> currentRoundTableSet = Collections.emptySet();
            Map<String, String> tableWinnersByTableId = new HashMap<>();

            if ("RUNNING".equals(t.getStatus()) && t.getRounds() != null && !t.getRounds().isEmpty()) {
                TournamentDocument.RoundRecord currentRound = t.getRounds().get(t.getRounds().size() - 1);
                currentRoundNumber = currentRound.getRoundNumber();
                List<String> tableIds = currentRound.getTableIds() != null
                        ? currentRound.getTableIds()
                        : List.of();
                totalTablesInRound = Math.max(1, tableIds.size());
                currentRoundTableSet = new HashSet<>(tableIds);

                if (useExternalOutcomes()) {
                    List<TournamentRoundOutcomeDocument> outcomes = outcomeRepository
                            .findByTournamentIdAndRoundNumber(t.getTournamentId(), currentRoundNumber);
                    if (outcomes != null) {
                        for (TournamentRoundOutcomeDocument o : outcomes) {
                            if (o.getTableId() != null) {
                                tableWinnersByTableId.put(o.getTableId(),
                                        o.getWinnerId() != null ? o.getWinnerId() : "");
                            }
                        }
                    }
                }

                for (String tid : tableIds) {
                    if (tableWinnersByTableId.containsKey(tid)) {
                        finishedTables++;
                        continue;
                    }
                    Optional<TableActor> a = tableManager.getTable(tid);
                    if (a.isPresent() && a.get().getTournamentWinnerId() != null) {
                        finishedTables++;
                        tableWinnersByTableId.put(tid, a.get().getTournamentWinnerId());
                    }
                }
            }

            Set<String> pendingPlayers = t.getPendingRoundPlayerIds() != null
                    ? new HashSet<>(t.getPendingRoundPlayerIds())
                    : Collections.emptySet();
            Map<String, TournamentDocument.FinalRanking> rankingMap = new HashMap<>();
            if (t.getFinalRankings() != null) {
                for (TournamentDocument.FinalRanking fr : t.getFinalRankings()) {
                    rankingMap.put(fr.getPlayerId(), fr);
                }
            }

            summaries.add(new PublicTournamentSummary(
                    t.getTournamentId(),
                    t.getTitle(),
                    docVariant,
                    t.getEntryFeeRs(),
                    t.getFixedPrizeRs(),
                    t.getMinPlayers(),
                    t.getMaxPlayers(),
                    regCount,
                    checkCount,
                    t.getCheckInWindowMinutes(),
                    t.getCheckInEndsAt(),
                    t.getRegistrationStartsAt(),
                    t.getRegistrationEndsAt(),
                    t.getStartsAt(),
                    t.getStatus(),
                    t.getCancelledReason(),
                    currentRoundNumber,
                    finishedTables,
                    totalTablesInRound,
                    t.isAwaitingNextRoundSchedule(),
                    t.getPendingRoundNumber(),
                    t.getNextRoundScheduledAt(),
                    pendingPlayers,
                    currentRoundTableSet,
                    tableWinnersByTableId,
                    rankingMap,
                    hasLegacy,
                    legacyReg,
                    legacyCheck,
                    legacyActive
            ));
        }

        return new CachedPublicSnapshot(startBuild, summaries);
    }

    private List<Map<String, Object>> listPublicTournamentsLegacy(String playerId, String variant) {
        List<TournamentDocument> docs = tournamentRepository.findByStatusInOrderByStartsAtAsc(ACTIVE_AND_RECENT_STATUSES);

        Instant cutoff = Instant.now().minus(7, ChronoUnit.DAYS);
        List<Map<String, Object>> result = new ArrayList<>();
        for (TournamentDocument t : docs) {
            String docVariant = (t.getVariant() != null && !t.getVariant().isBlank()) ? t.getVariant() : "DEALS_3";
            if (variant != null && !variant.isBlank() && !variant.equalsIgnoreCase(docVariant)) {
                continue;
            }
            boolean isRegistered = playerId != null && t.getRegistrations().stream()
                    .anyMatch(r -> playerId.equals(r.getPlayerId()));
            if ("CANCELLED".equals(t.getStatus()) || "COMPLETED".equals(t.getStatus())) {
                if (!isRegistered || (t.getStartsAt() != null && t.getStartsAt().isBefore(cutoff))) {
                    continue;
                }
            }
            boolean isCheckedIn = playerId != null && t.getCheckedInPlayerIds().contains(playerId);
            String trnPrefix = "TBL_TRN_" + t.getTournamentId() + "_";
            String fromDoc = (playerId != null && t.getPlayerActiveTables() != null)
                    ? t.getPlayerActiveTables().get(playerId)
                    : null;
            String fromMem = playerId != null ? playerActiveTable.get(playerId) : null;
            String activeTbl = fromDoc != null
                    ? fromDoc
                    : (fromMem != null && fromMem.startsWith(trnPrefix) ? fromMem : null);

            String assignedTableId = null;
            boolean waitingForNextRound = false;
            boolean awaitingNextRoundSchedule = false;
            boolean eligibleForNextRound = false;
            boolean eliminated = false;
            Integer pendingRoundNumber = null;
            Instant nextRoundScheduledAt = null;
            int currentRoundNumber = 0;
            int finishedTables = 0;
            int totalTablesInRound = 0;
            boolean isRoundTableWinner = false;
            if (isRegistered && isCheckedIn && "RUNNING".equals(t.getStatus())) {
                TournamentDocument.RoundRecord currentRound = !t.getRounds().isEmpty()
                        ? t.getRounds().get(t.getRounds().size() - 1)
                        : null;
                if (currentRound != null) {
                    currentRoundNumber = currentRound.getRoundNumber();
                    totalTablesInRound = Math.max(1, currentRound.getTableIds().size());
                    for (String tid : currentRound.getTableIds()) {
                        TournamentDocument.RoundTableOutcome outcome = currentRound.getTableOutcomes() != null
                                ? currentRound.getTableOutcomes().get(tid)
                                : null;
                        if (outcome != null) {
                            finishedTables++;
                            if (playerId != null && playerId.equals(outcome.getWinnerId())) {
                                isRoundTableWinner = true;
                            }
                            continue;
                        }
                        Optional<TableActor> a = tableManager.getTable(tid);
                        if (a.isPresent() && a.get().getTournamentWinnerId() != null) {
                            finishedTables++;
                            if (activeTbl != null && activeTbl.equals(tid) && playerId != null && playerId.equals(a.get().getTournamentWinnerId())) {
                                isRoundTableWinner = true;
                            }
                        }
                    }

                    if (t.isAwaitingNextRoundSchedule()) {
                        awaitingNextRoundSchedule = true;
                        pendingRoundNumber = t.getPendingRoundNumber();
                        nextRoundScheduledAt = t.getNextRoundScheduledAt();
                        eligibleForNextRound = playerId != null
                                && t.getPendingRoundPlayerIds() != null
                                && t.getPendingRoundPlayerIds().contains(playerId);
                        eliminated = !eligibleForNextRound;
                    } else if (activeTbl != null && currentRound.getTableIds().contains(activeTbl)) {
                        boolean tblDone = (currentRound.getTableOutcomes() != null && currentRound.getTableOutcomes().containsKey(activeTbl))
                                || tableManager.getTable(activeTbl).map(a -> a.getTournamentWinnerId() != null).orElse(false);
                        if (!tblDone) {
                            assignedTableId = activeTbl;
                        } else if (totalTablesInRound > 1) {
                            waitingForNextRound = true;
                        }
                    } else {
                        eliminated = true;
                    }
                } else if (activeTbl != null) {
                    assignedTableId = activeTbl;
                }
            }

            Integer myRank = null;
            double myPrizeRs = 0.0;
            if ("COMPLETED".equals(t.getStatus()) && playerId != null && t.getFinalRankings() != null) {
                for (TournamentDocument.FinalRanking fr : t.getFinalRankings()) {
                    if (playerId.equals(fr.getPlayerId())) {
                        myRank = fr.getRank();
                        myPrizeRs = fr.getPrizeRs();
                        break;
                    }
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("tournamentId", t.getTournamentId());
            item.put("title", t.getTitle());
            item.put("variant", docVariant);
            item.put("entryFeeRs", t.getEntryFeeRs());
            item.put("prizePoolRs", t.getFixedPrizeRs());
            item.put("isGuaranteed", true);
            item.put("minPlayers", t.getMinPlayers());
            item.put("maxPlayers", t.getMaxPlayers());
            item.put("registered", t.effectiveRegisteredCount());
            item.put("checkedInCount", t.effectiveCheckedInCount());
            item.put("checkInWindowMinutes", t.getCheckInWindowMinutes());
            item.put("checkInEndsAt", t.getCheckInEndsAt());
            item.put("registrationStartsAt", t.getRegistrationStartsAt());
            item.put("registrationEndsAt", t.getRegistrationEndsAt());
            item.put("startsAt", t.getStartsAt());
            item.put("status", t.getStatus());
            item.put("isRegistered", isRegistered);
            item.put("isCheckedIn", isCheckedIn);
            if (myRank != null) {
                item.put("myRank", myRank);
            }
            item.put("myPrizeRs", myPrizeRs);
            if (t.getCancelledReason() != null) {
                item.put("cancelledReason", t.getCancelledReason());
            }
            if (assignedTableId != null) {
                item.put("assignedTableId", assignedTableId);
            }
            if (currentRoundNumber > 0) {
                item.put("currentRoundNumber", currentRoundNumber);
                item.put("finishedTables", finishedTables);
                item.put("totalTablesInRound", totalTablesInRound);
                item.put("isRoundTableWinner", isRoundTableWinner);
            }
            if (waitingForNextRound) {
                item.put("waitingForNextRound", true);
            }
            if (awaitingNextRoundSchedule) {
                item.put("awaitingNextRoundSchedule", true);
                if (pendingRoundNumber != null) {
                    item.put("pendingRoundNumber", pendingRoundNumber);
                }
                if (nextRoundScheduledAt != null) {
                    item.put("nextRoundScheduledAt", nextRoundScheduledAt);
                }
                item.put("eligibleForNextRound", eligibleForNextRound);
            }
            if (eliminated) {
                item.put("eliminated", true);
            }
            result.add(item);
        }
        return result;
    }

    /**
     * Player-scoped tournament history across all statuses (no 7-day cutoff),
     * optionally filtered by comma-separated variant ruleset IDs.
     */
    public List<Map<String, Object>> listMyTournaments(String playerId, String variantsCsv) {
        if (playerId == null || playerId.isBlank()) {
            return List.of();
        }
        Set<String> allowedVariants = new HashSet<>();
        if (variantsCsv != null && !variantsCsv.isBlank()) {
            for (String token : variantsCsv.split(",")) {
                String trimmed = token.trim().toUpperCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    allowedVariants.add(trimmed);
                }
            }
        }

        if (useExternalEntries()) {
            List<TournamentEntryDocument> entries = entryRepository.findByPlayerIdOrderByRegisteredAtDesc(playerId);
            Map<String, TournamentEntryDocument> entryByTrn = new LinkedHashMap<>();
            if (entries != null) {
                for (TournamentEntryDocument e : entries) {
                    entryByTrn.put(e.getTournamentId(), e);
                }
            }
            List<TournamentDocument> docs = new ArrayList<>();
            if (!entryByTrn.isEmpty()) {
                Query q = Query.query(Criteria.where("tournamentId").in(entryByTrn.keySet()));
                q.fields()
                        .exclude("registrations")
                        .exclude("checkedInPlayerIds")
                        .exclude("playerActiveTables")
                        .exclude("rounds.tableOutcomes");
                docs.addAll(mongoTemplate.find(q, TournamentDocument.class));
            }
            // Merge any legacy embedded matches not already present in normalized entries
            List<TournamentDocument> legacyDocs = tournamentRepository.findByRegistrationsPlayerIdOrderByStartsAtDesc(playerId);
            if (legacyDocs != null) {
                for (TournamentDocument ld : legacyDocs) {
                    if (!entryByTrn.containsKey(ld.getTournamentId())) {
                        docs.add(ld);
                    }
                }
            }

            return docs.stream()
                    .filter(t -> {
                        if (allowedVariants.isEmpty()) return true;
                        String docVariant = (t.getVariant() != null && !t.getVariant().isBlank())
                                ? t.getVariant().trim().toUpperCase(Locale.ROOT)
                                : "DEALS_3";
                        return allowedVariants.contains(docVariant);
                    })
                    .sorted((a, b) -> {
                        Instant ia = a.getStartsAt() != null ? a.getStartsAt() : Instant.EPOCH;
                        Instant ib = b.getStartsAt() != null ? b.getStartsAt() : Instant.EPOCH;
                        return ib.compareTo(ia);
                    })
                    .limit(50)
                    .map(t -> mapMyTournamentItem(t, playerId, entryByTrn.get(t.getTournamentId())))
                    .toList();
        }

        List<TournamentDocument> docs = tournamentRepository.findByRegistrationsPlayerIdOrderByStartsAtDesc(playerId);
        if (docs == null) {
            docs = tournamentRepository.findByStatusInOrderByStartsAtAsc(ACTIVE_AND_RECENT_STATUSES);
        }

        return docs.stream()
                .filter(t -> t.getRegistrations().stream().anyMatch(r -> playerId.equals(r.getPlayerId())))
                .filter(t -> {
                    if (allowedVariants.isEmpty()) return true;
                    String docVariant = (t.getVariant() != null && !t.getVariant().isBlank())
                            ? t.getVariant().trim().toUpperCase(Locale.ROOT)
                            : "DEALS_3";
                    return allowedVariants.contains(docVariant);
                })
                .sorted((a, b) -> {
                    Instant ia = a.getStartsAt() != null ? a.getStartsAt() : Instant.EPOCH;
                    Instant ib = b.getStartsAt() != null ? b.getStartsAt() : Instant.EPOCH;
                    return ib.compareTo(ia);
                })
                .limit(50)
                .map(t -> mapMyTournamentItem(t, playerId, null))
                .toList();
    }

    private Map<String, Object> mapMyTournamentItem(
            TournamentDocument t,
            String playerId,
            TournamentEntryDocument entry) {
        String docVariant = (t.getVariant() != null && !t.getVariant().isBlank())
                ? t.getVariant()
                : "DEALS_3";
        Integer myRank = null;
        double myPrizeRs = 0.0;
        String winnerName = null;
        if (t.getFinalRankings() != null && !t.getFinalRankings().isEmpty()) {
            for (TournamentDocument.FinalRanking fr : t.getFinalRankings()) {
                if (fr.getRank() == 1 && winnerName == null) {
                    winnerName = fr.getDisplayName();
                }
                if (playerId.equals(fr.getPlayerId())) {
                    myRank = fr.getRank();
                    myPrizeRs = fr.getPrizeRs();
                }
            }
        }
        if (myRank == null && entry != null && entry.getFinalRank() != null) {
            myRank = entry.getFinalRank();
            myPrizeRs = entry.getPrizeRs();
        }

        boolean checkedIn = entry != null
                ? entry.isCheckedIn()
                : t.getCheckedInPlayerIds().contains(playerId);

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("tournamentId", t.getTournamentId());
        item.put("title", t.getTitle());
        item.put("variant", docVariant);
        item.put("status", t.getStatus());
        item.put("entryFeeRs", t.getEntryFeeRs());
        item.put("prizePoolRs", t.getFixedPrizeRs());
        item.put("startsAt", t.getStartsAt());
        item.put("registered", t.effectiveRegisteredCount());
        item.put("maxPlayers", t.getMaxPlayers());
        item.put("isCheckedIn", checkedIn);
        item.put("roundsCount", t.getRounds() != null ? t.getRounds().size() : 0);
        if (myRank != null) {
            item.put("myRank", myRank);
        }
        item.put("myPrizeRs", myPrizeRs);
        if (winnerName != null) {
            item.put("winnerDisplayName", winnerName);
        }
        if (t.getCancelledReason() != null) {
            item.put("cancelledReason", t.getCancelledReason());
        }
        return item;
    }

    public Map<String, Object> getTournamentStatusByTable(String tableId, String playerId) {
        String tournamentId = extractTournamentId(tableId);
        if (tournamentId == null) {
            throw new IllegalArgumentException("Not a tournament table: " + tableId);
        }

        TournamentDocument t = findTournamentMetadata(tournamentId);
        if (t == null) {
            throw new IllegalArgumentException("Tournament not found: " + tournamentId);
        }

        int roundNumber = 1;
        boolean roundDone = false;
        boolean qualified = false;
        boolean isTableWinner = false;
        int totalTablesInRound = 1;
        int finishedTables = 0;

        for (TournamentDocument.RoundRecord rr : t.getRounds()) {
            if (rr.getTableIds().contains(tableId)) {
                roundNumber = rr.getRoundNumber();
                roundDone = "DONE".equals(rr.getStatus());
                totalTablesInRound = Math.max(1, rr.getTableIds().size());
                if (roundDone) {
                    finishedTables = totalTablesInRound;
                } else if (useExternalOutcomes()) {
                    finishedTables = (int) outcomeRepository.countByTournamentIdAndRoundNumber(tournamentId, roundNumber);
                } else {
                    for (String tid : rr.getTableIds()) {
                        boolean savedOutcome = rr.getTableOutcomes() != null && rr.getTableOutcomes().containsKey(tid);
                        if (savedOutcome) {
                            finishedTables++;
                            continue;
                        }
                        Optional<TableActor> a = tableManager.getTable(tid);
                        if (a.isPresent() && a.get().getTournamentWinnerId() != null) {
                            finishedTables++;
                        }
                    }
                }
                if (playerId != null) {
                    TournamentDocument.RoundTableOutcome thisOutcome = rr.getTableOutcomes() != null
                            ? rr.getTableOutcomes().get(tableId)
                            : null;
                    if (thisOutcome != null && playerId.equals(thisOutcome.getWinnerId())) {
                        isTableWinner = true;
                    } else if (useExternalOutcomes()) {
                        String docId = TournamentRoundOutcomeDocument.compositeId(tournamentId, roundNumber, tableId);
                        Optional<TournamentRoundOutcomeDocument> extOut = outcomeRepository.findById(docId);
                        if (extOut.isPresent() && playerId.equals(extOut.get().getWinnerId())) {
                            isTableWinner = true;
                        } else if (tableManager.getTable(tableId)
                                .map(a -> playerId.equals(a.getTournamentWinnerId()))
                                .orElse(false)) {
                            isTableWinner = true;
                        }
                    } else if (tableManager.getTable(tableId)
                            .map(a -> playerId.equals(a.getTournamentWinnerId()))
                            .orElse(false)) {
                        isTableWinner = true;
                    }
                }
                if (playerId != null && rr.getQualifiedPlayerIds().contains(playerId)) {
                    qualified = true;
                }
                break;
            }
        }

        String trnPrefix = "TBL_TRN_" + t.getTournamentId() + "_";
        String currentAssigned = null;
        if (playerId != null && useExternalEntries()) {
            currentAssigned = entryRepository.findById(TournamentEntryDocument.compositeId(tournamentId, playerId))
                    .map(TournamentEntryDocument::getActiveTableId)
                    .orElse(null);
        }
        if (currentAssigned == null && playerId != null && t.getPlayerActiveTables() != null) {
            currentAssigned = t.getPlayerActiveTables().get(playerId);
        }
        if (currentAssigned == null && playerId != null) {
            String fromMem = playerActiveTable.get(playerId);
            if (fromMem != null && fromMem.startsWith(trnPrefix)) {
                currentAssigned = fromMem;
            }
        }
        String nextTableId = (currentAssigned != null && !currentAssigned.equals(tableId)) ? currentAssigned : null;

        Integer myRank = null;
        double myPrizeRs = 0.0;
        if (playerId != null && t.getFinalRankings() != null) {
            for (TournamentDocument.FinalRanking fr : t.getFinalRankings()) {
                if (playerId.equals(fr.getPlayerId())) {
                    myRank = fr.getRank();
                    myPrizeRs = fr.getPrizeRs();
                    break;
                }
            }
        }

        String docVariant = (t.getVariant() != null && !t.getVariant().isBlank()) ? t.getVariant() : "DEALS_3";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("tournamentId", t.getTournamentId());
        out.put("title", t.getTitle());
        out.put("variant", docVariant);
        out.put("status", t.getStatus());
        out.put("fixedPrizeRs", t.getFixedPrizeRs());
        out.put("roundNumber", roundNumber);
        out.put("totalRounds", t.getRounds().size());
        out.put("isFinalTable", totalTablesInRound == 1);
        out.put("finishedTables", finishedTables);
        out.put("totalTablesInRound", totalTablesInRound);
        out.put("roundDone", roundDone);
        out.put("isTableWinner", isTableWinner);
        out.put("qualified", qualified);
        out.put("awaitingNextRoundSchedule", t.isAwaitingNextRoundSchedule());
        out.put("pendingRoundNumber", t.getPendingRoundNumber());
        out.put("nextRoundScheduledAt", t.getNextRoundScheduledAt());
        out.put("nextTableId", nextTableId);
        out.put("finalRankings", t.getFinalRankings() != null ? t.getFinalRankings() : List.of());
        out.put("myRank", myRank);
        out.put("myPrizeRs", myPrizeRs);
        return out;
    }

    // ── Player Registration + Seamless Wallet Debit (Lock-Free at Scale) ─────

    public Map<String, Object> registerPlayer(
            String tournamentId, String playerId, String displayName, String operatorId) {

        if (useExternalEntries()) {
            return registerPlayerScalable(tournamentId, playerId, displayName, operatorId);
        }

        synchronized (lockFor(tournamentId)) {
            TournamentDocument t = tournamentRepository.findByTournamentId(tournamentId)
                    .orElseThrow(() -> new IllegalArgumentException("Tournament not found: " + tournamentId));

            if (!"REGISTERING".equals(t.getStatus())) {
                throw new IllegalStateException("Registration is not open (status: " + t.getStatus() + ")");
            }
            Instant now = Instant.now();
            if (t.getRegistrationStartsAt() != null && now.isBefore(t.getRegistrationStartsAt())) {
                throw new IllegalStateException("Registration has not opened yet.");
            }
            if (t.getRegistrationEndsAt() != null && now.isAfter(t.getRegistrationEndsAt())) {
                throw new IllegalStateException("Registration is closed.");
            }
            if (t.getRegistrations().size() >= t.getMaxPlayers()) {
                throw new IllegalStateException("Tournament is already full.");
            }
            boolean already = t.getRegistrations().stream().anyMatch(r -> playerId.equals(r.getPlayerId()));
            if (already) {
                throw new IllegalStateException("Already registered for this tournament.");
            }

            String txnId = "TRN_ENTRY_" + tournamentId + "_" + playerId;
            if (t.getEntryFeeRs() > 0 && walletService != null) {
                walletService.debit(
                        playerId,
                        BigDecimal.valueOf(t.getEntryFeeRs()),
                        "TOURNAMENT_ENTRY",
                        txnId,
                        tournamentId,
                        "Tournament Entry: " + t.getTitle(),
                        Map.of("tournamentId", tournamentId)
                );
            }

            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId(playerId);
            reg.setDisplayName(displayName != null && !displayName.isBlank() ? displayName : playerId);
            reg.setOperatorId(operatorId != null && !operatorId.isBlank() ? operatorId : "DEFAULT");
            reg.setRegisteredAt(Instant.now());
            reg.setEntryTxnId(txnId);
            reg.setRefunded(false);

            t.getRegistrations().add(reg);
            t.setRegisteredCount(t.getRegistrations().size());
            t.setGrossPoolRs(t.getRegistrations().size() * t.getEntryFeeRs());
            t.setPlatformProfitRs(t.getGrossPoolRs() - t.getFixedPrizeRs());

            tournamentRepository.save(t);
            log.info("[Tournament] Player {} registered for {} ({}/{})",
                    playerId, tournamentId, t.getRegistrations().size(), t.getMaxPlayers());

            return Map.of(
                    "success", true,
                    "message", "Registration successful.",
                    "registered", t.getRegistrations().size(),
                    "maxPlayers", t.getMaxPlayers()
            );
        }
    }

    private Map<String, Object> registerPlayerScalable(
            String tournamentId, String playerId, String displayName, String operatorId) {

        ensureNormalizedIndexes();
        TournamentDocument t = findTournamentMetadata(tournamentId);
        if (t == null) {
            throw new IllegalArgumentException("Tournament not found: " + tournamentId);
        }
        if (!"REGISTERING".equals(t.getStatus())) {
            throw new IllegalStateException("Registration is not open (status: " + t.getStatus() + ")");
        }
        Instant now = Instant.now();
        if (t.getRegistrationStartsAt() != null && now.isBefore(t.getRegistrationStartsAt())) {
            throw new IllegalStateException("Registration has not opened yet.");
        }
        if (t.getRegistrationEndsAt() != null && now.isAfter(t.getRegistrationEndsAt())) {
            throw new IllegalStateException("Registration is closed.");
        }
        String compositeId = TournamentEntryDocument.compositeId(tournamentId, playerId);
        if (entryRepository.existsById(compositeId)) {
            throw new IllegalStateException("Already registered for this tournament.");
        }
        if (t.effectiveRegisteredCount() >= t.getMaxPlayers()) {
            throw new IllegalStateException("Tournament is already full.");
        }

        // Reserve capacity slot atomically BEFORE touching wallet (supports older docs without registeredCount)
        Query slotQ = Query.query(new Criteria().andOperator(
                Criteria.where("tournamentId").is(tournamentId),
                Criteria.where("status").is("REGISTERING"),
                new Criteria().orOperator(
                        Criteria.where("registeredCount").lt(t.getMaxPlayers()),
                        Criteria.where("registeredCount").exists(false)
                )
        ));
        double fee = t.getEntryFeeRs();
        Update slotInc = new Update()
                .inc("registeredCount", 1)
                .inc("grossPoolRs", fee)
                .inc("platformProfitRs", fee);
        TournamentDocument reserved = mongoTemplate.findAndModify(
                slotQ, slotInc, FindAndModifyOptions.options().returnNew(true), TournamentDocument.class);
        if (reserved == null) {
            TournamentDocument latest = findTournamentMetadata(tournamentId);
            if (latest != null && !"REGISTERING".equals(latest.getStatus())) {
                throw new IllegalStateException("Registration is not open (status: " + latest.getStatus() + ")");
            }
            throw new IllegalStateException("Tournament is already full.");
        }

        String txnId = "TRN_ENTRY_" + tournamentId + "_" + playerId;
        TournamentEntryDocument entry = new TournamentEntryDocument();
        entry.setId(compositeId);
        entry.setTournamentId(tournamentId);
        entry.setPlayerId(playerId);
        entry.setDisplayName(displayName != null && !displayName.isBlank() ? displayName : playerId);
        entry.setOperatorId(operatorId != null && !operatorId.isBlank() ? operatorId : "DEFAULT");
        entry.setRegisteredAt(now);
        entry.setEntryTxnId(txnId);
        entry.setRefunded(false);
        entry.setCheckedIn(false);

        try {
            mongoTemplate.insert(entry);
        } catch (DuplicateKeyException dup) {
            rollbackRegistrationSlot(tournamentId, fee);
            throw new IllegalStateException("Already registered for this tournament.");
        }

        if (fee > 0 && walletService != null) {
            try {
                walletService.debit(
                        playerId,
                        BigDecimal.valueOf(fee),
                        "TOURNAMENT_ENTRY",
                        txnId,
                        tournamentId,
                        "Tournament Entry: " + t.getTitle(),
                        Map.of("tournamentId", tournamentId)
                );
            } catch (RuntimeException ex) {
                mongoTemplate.remove(Query.query(Criteria.where("_id").is(compositeId)), TournamentEntryDocument.class);
                rollbackRegistrationSlot(tournamentId, fee);
                throw ex;
            }
        }

        invalidatePublicCache();
        int updatedRegistered = reserved.effectiveRegisteredCount();
        log.info("[Tournament] Player {} registered for {} ({}/{})",
                playerId, tournamentId, updatedRegistered, t.getMaxPlayers());

        return Map.of(
                "success", true,
                "message", "Registration successful.",
                "registered", updatedRegistered,
                "maxPlayers", t.getMaxPlayers()
        );
    }

    private void rollbackRegistrationSlot(String tournamentId, double fee) {
        try {
            Query q = Query.query(Criteria.where("tournamentId").is(tournamentId));
            Update u = new Update()
                    .inc("registeredCount", -1)
                    .inc("grossPoolRs", -fee)
                    .inc("platformProfitRs", -fee);
            mongoTemplate.updateFirst(q, u, TournamentDocument.class);
        } catch (Exception e) {
            log.warn("[Tournament] Failed registration slot rollback for {}: {}", tournamentId, e.getMessage());
        }
    }

    // ── Player Check-In (Waiting Lobby between startsAt and checkInEndsAt) ───

    public Map<String, Object> checkInPlayer(String tournamentId, String playerId) {
        if (useExternalEntries()) {
            return checkInPlayerScalable(tournamentId, playerId);
        }

        synchronized (lockFor(tournamentId)) {
            TournamentDocument t = tournamentRepository.findByTournamentId(tournamentId)
                    .orElseThrow(() -> new IllegalArgumentException("Tournament not found: " + tournamentId));

            if (!"STARTING".equals(t.getStatus())) {
                throw new IllegalStateException("Check-in is not open right now (status: " + t.getStatus() + ").");
            }
            if (t.getCheckInEndsAt() != null && Instant.now().isAfter(t.getCheckInEndsAt())) {
                throw new IllegalStateException("Check-in window has closed. You cannot join now.");
            }
            boolean registered = t.getRegistrations().stream().anyMatch(r -> playerId.equals(r.getPlayerId()));
            if (!registered) {
                throw new IllegalStateException("Only registered players can join this tournament.");
            }

            if (!t.getCheckedInPlayerIds().contains(playerId)) {
                t.getCheckedInPlayerIds().add(playerId);
                t.setCheckedInCount(t.getCheckedInPlayerIds().size());
                tournamentRepository.save(t);
                log.info("[Tournament] Player {} checked in to {} ({} checked in)",
                        playerId, tournamentId, t.getCheckedInPlayerIds().size());
            }

            return Map.of(
                    "success", true,
                    "message", "Joined waiting lobby.",
                    "checkedInCount", t.getCheckedInPlayerIds().size(),
                    "checkInEndsAt", t.getCheckInEndsAt()
            );
        }
    }

    private Map<String, Object> checkInPlayerScalable(String tournamentId, String playerId) {
        TournamentDocument t = findTournamentMetadata(tournamentId);
        if (t == null) {
            throw new IllegalArgumentException("Tournament not found: " + tournamentId);
        }
        if (!"STARTING".equals(t.getStatus())) {
            throw new IllegalStateException("Check-in is not open right now (status: " + t.getStatus() + ").");
        }
        Instant now = Instant.now();
        if (t.getCheckInEndsAt() != null && now.isAfter(t.getCheckInEndsAt())) {
            throw new IllegalStateException("Check-in window has closed. You cannot join now.");
        }

        String compositeId = TournamentEntryDocument.compositeId(tournamentId, playerId);
        Optional<TournamentEntryDocument> entryOpt = entryRepository.findById(compositeId);
        if (entryOpt.isEmpty()) {
            // Check legacy registration fallback if tournament started before migration
            TournamentDocument fullLegacy = tournamentRepository.findByTournamentId(tournamentId).orElse(null);
            boolean legacyRegistered = fullLegacy != null && fullLegacy.getRegistrations().stream()
                    .anyMatch(r -> playerId.equals(r.getPlayerId()));
            if (!legacyRegistered) {
                throw new IllegalStateException("Only registered players can join this tournament.");
            }
            TournamentEntryDocument migrated = new TournamentEntryDocument();
            migrated.setId(compositeId);
            migrated.setTournamentId(tournamentId);
            migrated.setPlayerId(playerId);
            migrated.setDisplayName(playerId);
            migrated.setRegisteredAt(now);
            migrated.setCheckedIn(false);
            try {
                mongoTemplate.insert(migrated);
            } catch (DuplicateKeyException ignored) {
                // concurrent insert
            }
        }

        Query eq = Query.query(Criteria.where("_id").is(compositeId).and("checkedIn").is(false));
        Update eu = new Update().set("checkedIn", true).set("checkedInAt", now);
        TournamentEntryDocument newlyCheckedIn = mongoTemplate.findAndModify(
                eq, eu, FindAndModifyOptions.options().returnNew(true), TournamentEntryDocument.class);

        int checkedCount;
        if (newlyCheckedIn != null) {
            Query tq = Query.query(Criteria.where("tournamentId").is(tournamentId));
            Update tu = new Update().inc("checkedInCount", 1);
            TournamentDocument updatedT = mongoTemplate.findAndModify(
                    tq, tu, FindAndModifyOptions.options().returnNew(true), TournamentDocument.class);
            checkedCount = updatedT != null ? updatedT.effectiveCheckedInCount() : t.effectiveCheckedInCount() + 1;
            invalidatePublicCache();
            log.info("[Tournament] Player {} checked in to {} ({} checked in)",
                    playerId, tournamentId, checkedCount);
        } else {
            TournamentDocument latest = findTournamentMetadata(tournamentId);
            checkedCount = latest != null ? latest.effectiveCheckedInCount() : t.effectiveCheckedInCount();
        }

        return Map.of(
                "success", true,
                "message", "Joined waiting lobby.",
                "checkedInCount", checkedCount,
                "checkInEndsAt", t.getCheckInEndsAt()
        );
    }

    // ── Scheduler Loop (every 1s) ─────────────────────────────────────────────

    @Scheduled(fixedDelay = 1000)
    public void tickTournaments() {
        try {
            processScheduledStarts();
            processCheckInCompletions();
            processRunningRounds();
            processScheduledNextRounds();
            if (useExternalEntries() || useExternalOutcomes()) {
                triggerAsyncRefundsAndPrizes();
                cachedSnapshot = buildPublicSnapshot();
            } else {
                processCancelledRefunds();
                processPendingPrizePayouts();
            }
        } catch (Exception e) {
            log.error("[Tournament] Scheduler tick error", e);
        }
    }

    private void triggerAsyncRefundsAndPrizes() {
        if (refundJobRunning.compareAndSet(false, true)) {
            schedulerWorkers.execute(() -> {
                try {
                    processCancelledRefunds();
                } catch (Exception e) {
                    log.error("[Tournament] Async refund pass error", e);
                } finally {
                    refundJobRunning.set(false);
                }
            });
        }
        if (prizeJobRunning.compareAndSet(false, true)) {
            schedulerWorkers.execute(() -> {
                try {
                    processPendingPrizePayouts();
                } catch (Exception e) {
                    log.error("[Tournament] Async prize pass error", e);
                } finally {
                    prizeJobRunning.set(false);
                }
            });
        }
    }

    private List<TournamentDocument> findTournamentsByStatusLightweight(String status) {
        if (mongoTemplate != null) {
            Query q = Query.query(Criteria.where("status").is(status));
            q.fields()
                    .exclude("registrations")
                    .exclude("checkedInPlayerIds")
                    .exclude("playerActiveTables")
                    .exclude("rounds.tableOutcomes");
            return mongoTemplate.find(q, TournamentDocument.class);
        }
        return tournamentRepository.findByStatus(status);
    }

    private void processScheduledStarts() {
        List<TournamentDocument> registering = findTournamentsByStatusLightweight("REGISTERING");
        Instant now = Instant.now();

        for (TournamentDocument t : registering) {
            if (t.getStartsAt() == null || t.getStartsAt().isAfter(now)) {
                continue;
            }
            int count = t.effectiveRegisteredCount();
            if (useExternalEntries() && count == 0) {
                count = (int) entryRepository.countByTournamentId(t.getTournamentId());
                if (count > 0) {
                    t.setRegisteredCount(count);
                }
            }
            if (count < t.getMinPlayers()) {
                log.info("[Tournament] {} has {}/{} players (< minPlayers). Auto-cancelling.",
                        t.getTournamentId(), count, t.getMinPlayers());
                if (mongoTemplate != null) {
                    Query q = Query.query(Criteria.where("tournamentId").is(t.getTournamentId())
                            .and("status").is("REGISTERING"));
                    Update u = new Update()
                            .set("status", "CANCELLED")
                            .set("cancelledReason", "Minimum players (" + t.getMinPlayers() + ") not met.");
                    TournamentDocument updated = mongoTemplate.findAndModify(
                            q, u, FindAndModifyOptions.options().returnNew(true), TournamentDocument.class);
                    if (updated != null) {
                        clearTournamentActiveTables(updated);
                        if (!useExternalEntries()) {
                            refundAllUnrefunded(updated);
                            tournamentRepository.save(updated);
                        }
                        invalidatePublicCache();
                    }
                } else {
                    t.setStatus("CANCELLED");
                    t.setCancelledReason("Minimum players (" + t.getMinPlayers() + ") not met.");
                    clearTournamentActiveTables(t);
                    refundAllUnrefunded(t);
                    tournamentRepository.save(t);
                }
            } else {
                int windowMins = Math.max(1, t.getCheckInWindowMinutes());
                Instant checkInEnd = t.getStartsAt().plus(windowMins, ChronoUnit.MINUTES);
                log.info("[Tournament] {} opening {}-min Check-In lobby until {} ({} registered).",
                        t.getTournamentId(), windowMins, checkInEnd, count);
                if (mongoTemplate != null) {
                    Query q = Query.query(Criteria.where("tournamentId").is(t.getTournamentId())
                            .and("status").is("REGISTERING"));
                    Update u = new Update()
                            .set("status", "STARTING")
                            .set("checkInEndsAt", checkInEnd);
                    TournamentDocument updated = mongoTemplate.findAndModify(
                            q, u, FindAndModifyOptions.options().returnNew(true), TournamentDocument.class);
                    if (updated != null) {
                        invalidatePublicCache();
                    }
                } else {
                    t.setStatus("STARTING");
                    t.setCheckInEndsAt(checkInEnd);
                    tournamentRepository.save(t);
                }
            }
        }
    }

    private void processCheckInCompletions() {
        List<TournamentDocument> starting = findTournamentsByStatusLightweight("STARTING");
        Instant now = Instant.now();
        List<TournamentDocument> due = new ArrayList<>();
        for (TournamentDocument t : starting) {
            if (t.getCheckInEndsAt() != null && !t.getCheckInEndsAt().isAfter(now)) {
                due.add(t);
            }
        }
        if (due.isEmpty()) {
            return;
        }
        if (due.size() == 1 || mongoTemplate == null) {
            for (TournamentDocument t : due) {
                completeCheckInForTournament(t);
            }
            return;
        }

        // Multiple due tournaments start simultaneously on virtual threads
        List<CompletableFuture<Void>> futures = new ArrayList<>(due.size());
        for (TournamentDocument t : due) {
            futures.add(CompletableFuture.runAsync(() -> completeCheckInForTournament(t), schedulerWorkers));
        }
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (CompletionException e) {
            log.warn("[Tournament] Parallel check-in start encountered error: {}", e.getMessage(), e);
        }
    }

    private void completeCheckInForTournament(TournamentDocument t) {
        synchronized (lockFor(t.getTournamentId())) {
            TournamentDocument claimed = claimStartingTournament(t);
            if (claimed == null) {
                return;
            }

            List<String> checkedIn = new ArrayList<>();
            Map<String, String> displayNames = new HashMap<>();

            if (useExternalEntries()) {
                List<TournamentEntryDocument> entries =
                        entryRepository.findByTournamentIdAndCheckedInTrue(claimed.getTournamentId());
                if (entries != null) {
                    for (TournamentEntryDocument entry : entries) {
                        checkedIn.add(entry.getPlayerId());
                        displayNames.put(entry.getPlayerId(),
                                entry.getDisplayName() != null ? entry.getDisplayName() : entry.getPlayerId());
                    }
                }
                if (claimed.getCheckedInPlayerIds() != null && !claimed.getCheckedInPlayerIds().isEmpty()) {
                    Set<String> existing = new HashSet<>(checkedIn);
                    for (String pid : claimed.getCheckedInPlayerIds()) {
                        if (existing.add(pid)) {
                            checkedIn.add(pid);
                        }
                    }
                    for (TournamentDocument.Registration r : claimed.getRegistrations()) {
                        displayNames.putIfAbsent(r.getPlayerId(), r.getDisplayName());
                    }
                }
            } else {
                checkedIn.addAll(claimed.getCheckedInPlayerIds());
                for (TournamentDocument.Registration reg : claimed.getRegistrations()) {
                    displayNames.put(reg.getPlayerId(), reg.getDisplayName());
                }
            }

            if (checkedIn.size() < 2) {
                String reason = checkedIn.isEmpty()
                        ? "No registered players checked in before match start."
                        : "Fewer than 2 players checked in before match start.";
                log.info("[Tournament] {} had {} checked-in player(s) by {}. Cancelling and refunding.",
                        claimed.getTournamentId(), checkedIn.size(), claimed.getCheckInEndsAt());
                claimed.setStatus("CANCELLED");
                claimed.setStartingClaimedAt(null);
                claimed.setCancelledReason(reason);
                clearTournamentActiveTables(claimed);
                if (!useExternalEntries()) {
                    refundAllUnrefunded(claimed);
                }
                tournamentRepository.save(claimed);
                invalidatePublicCache();
            } else {
                int regTotal = Math.max(claimed.effectiveRegisteredCount(), checkedIn.size());
                log.info("[Tournament] {} starting Round 1 with {}/{} checked-in players!",
                        claimed.getTournamentId(), checkedIn.size(), regTotal);
                // Keep status = STARTING while tables & routing initialize; flip to RUNNING only when ready
                claimed.setCheckedInCount(checkedIn.size());
                startRound(claimed, 1, checkedIn, displayNames);
                claimed.setStatus("RUNNING");
                claimed.setStartingClaimedAt(null);
                tournamentRepository.save(claimed);
                invalidatePublicCache();
                rearmCurrentRoundGrace(claimed);
            }
        }
    }

    /**
     * Claims a STARTING tournament via {@code startingClaimedAt} WITHOUT setting {@code status = RUNNING}
     * early, so players polling during table/routing creation stay in the Waiting Lobby until tables exist.
     */
    private TournamentDocument claimStartingTournament(TournamentDocument fallback) {
        if (mongoTemplate == null) {
            return "STARTING".equals(fallback.getStatus()) ? fallback : null;
        }
        Instant now = Instant.now();
        Instant staleBefore = now.minusSeconds(45);
        Query q = Query.query(new Criteria().andOperator(
                Criteria.where("tournamentId").is(fallback.getTournamentId()),
                Criteria.where("status").is("STARTING"),
                new Criteria().orOperator(
                        Criteria.where("startingClaimedAt").is(null),
                        Criteria.where("startingClaimedAt").lt(staleBefore)
                )
        ));
        Update u = new Update().set("startingClaimedAt", now);
        TournamentDocument claimed = mongoTemplate.findAndModify(
                q, u, FindAndModifyOptions.options().returnNew(true), TournamentDocument.class);
        if (claimed != null && !useExternalEntries()) {
            // Legacy path in Mongo test if entryRepo isn't set
            return claimed;
        }
        return claimed;
    }

    private void processCancelledRefunds() {
        List<TournamentDocument> cancelled = findTournamentsByStatusLightweight("CANCELLED");
        for (TournamentDocument t : cancelled) {
            if (useExternalEntries()) {
                refundAllUnrefunded(t);
            } else {
                boolean anyPending = t.getRegistrations().stream().anyMatch(r -> !r.isRefunded());
                if (anyPending) {
                    refundAllUnrefunded(t);
                    tournamentRepository.save(t);
                }
            }
        }
    }

    private void refundAllUnrefunded(TournamentDocument t) {
        if (useExternalEntries()) {
            if (t.getEntryFeeRs() <= 0 || walletService == null) {
                mongoTemplate.updateMulti(
                        Query.query(Criteria.where("tournamentId").is(t.getTournamentId()).and("refunded").is(false)),
                        new Update().set("refunded", true),
                        TournamentEntryDocument.class);
                return;
            }
            List<TournamentEntryDocument> pending =
                    entryRepository.findByTournamentIdAndRefundedFalse(t.getTournamentId());
            if (pending == null || pending.isEmpty()) {
                return;
            }
            List<String> refundedIds = new ArrayList<>();
            for (TournamentEntryDocument entry : pending) {
                try {
                    String refundKey = "TRN_REFUND_" + t.getTournamentId() + "_" + entry.getPlayerId();
                    walletService.credit(
                            entry.getPlayerId(),
                            BigDecimal.valueOf(t.getEntryFeeRs()),
                            "TOURNAMENT_REFUND",
                            refundKey,
                            t.getTournamentId(),
                            "Tournament Cancelled Refund: " + t.getTitle(),
                            Map.of("tournamentId", t.getTournamentId())
                    );
                    refundedIds.add(entry.getId());
                } catch (Exception e) {
                    log.error("[Tournament] Failed refund for player={} in {}",
                            entry.getPlayerId(), t.getTournamentId(), e);
                }
                if (refundedIds.size() >= BULK_BATCH_SIZE) {
                    markEntriesRefundedBatch(refundedIds);
                    refundedIds.clear();
                }
            }
            if (!refundedIds.isEmpty()) {
                markEntriesRefundedBatch(refundedIds);
            }
            return;
        }

        if (t.getEntryFeeRs() <= 0 || walletService == null) {
            t.getRegistrations().forEach(r -> r.setRefunded(true));
            return;
        }
        for (TournamentDocument.Registration reg : t.getRegistrations()) {
            if (!reg.isRefunded()) {
                try {
                    String refundKey = "TRN_REFUND_" + t.getTournamentId() + "_" + reg.getPlayerId();
                    walletService.credit(
                            reg.getPlayerId(),
                            BigDecimal.valueOf(t.getEntryFeeRs()),
                            "TOURNAMENT_REFUND",
                            refundKey,
                            t.getTournamentId(),
                            "Tournament Cancelled Refund: " + t.getTitle(),
                            Map.of("tournamentId", t.getTournamentId())
                    );
                    reg.setRefunded(true);
                } catch (Exception e) {
                    log.error("[Tournament] Failed refund for player={} in {}",
                            reg.getPlayerId(), t.getTournamentId(), e);
                }
            }
        }
    }

    private void markEntriesRefundedBatch(List<String> entryIds) {
        mongoTemplate.updateMulti(
                Query.query(Criteria.where("_id").in(entryIds)),
                new Update().set("refunded", true),
                TournamentEntryDocument.class);
    }

    public void onTournamentTableFinished(String tableId) {
        String tournamentId = extractTournamentId(tableId);
        if (tournamentId == null) {
            return;
        }

        if (useExternalOutcomes()) {
            Optional<TableActor> actorOpt = tableManager.getTable(tableId);
            if (actorOpt.isPresent() && actorOpt.get().getTournamentWinnerId() != null) {
                Integer roundNum = extractRoundNumber(tableId);
                int r = roundNum != null ? roundNum : 1;
                upsertRoundOutcomeDoc(tournamentId, r, buildOutcomeFromActor(tableId, actorOpt.get()));
                actorOpt.get().markTournamentResultRecorded();
                invalidatePublicCache();

                TournamentDocument meta = findTournamentMetadata(tournamentId);
                if (meta != null && !meta.getRounds().isEmpty()) {
                    TournamentDocument.RoundRecord currentRound = meta.getRounds().get(meta.getRounds().size() - 1);
                    if ("RUNNING".equals(currentRound.getStatus())) {
                        long doneCount = outcomeRepository.countByTournamentIdAndRoundNumber(
                                tournamentId, currentRound.getRoundNumber());
                        if (doneCount < currentRound.getTableIds().size()) {
                            return; // Wait for remaining tables without contending on tournament lock
                        }
                    }
                }
            }
        }

        synchronized (lockFor(tournamentId)) {
            TournamentDocument t = findTournamentMetadata(tournamentId);
            if (t == null) {
                return;
            }
            evaluateRunningTournament(t, Instant.now());
        }
    }

    private void upsertRoundOutcomeDoc(
            String tournamentId,
            int roundNumber,
            TournamentDocument.RoundTableOutcome outcome) {
        if (!useExternalOutcomes() || outcome == null || outcome.getTableId() == null) {
            return;
        }
        String docId = TournamentRoundOutcomeDocument.compositeId(tournamentId, roundNumber, outcome.getTableId());
        Query q = Query.query(Criteria.where("_id").is(docId));
        Update u = new Update()
                .set("_id", docId)
                .set("tournamentId", tournamentId)
                .set("roundNumber", roundNumber)
                .set("tableId", outcome.getTableId())
                .set("winnerId", outcome.getWinnerId())
                .set("tiedWinnerIds", outcome.getTiedWinnerIds() != null ? outcome.getTiedWinnerIds() : List.of())
                .set("players", outcome.getPlayers() != null ? outcome.getPlayers() : List.of())
                .set("recordedAt", Instant.now());
        mongoTemplate.upsert(q, u, TournamentRoundOutcomeDocument.class);
    }

    private void processRunningRounds() {
        List<TournamentDocument> running = findTournamentsByStatusLightweight("RUNNING");
        Instant now = Instant.now();
        for (TournamentDocument t : running) {
            synchronized (lockFor(t.getTournamentId())) {
                TournamentDocument fresh = mongoTemplate != null
                        ? findTournamentMetadata(t.getTournamentId())
                        : t;
                if (fresh != null) {
                    evaluateRunningTournament(fresh, now);
                }
            }
        }
    }

    private void evaluateRunningTournament(TournamentDocument t, Instant now) {
        if (t == null || !"RUNNING".equals(t.getStatus()) || t.getRounds().isEmpty()) {
            return;
        }
        TournamentDocument.RoundRecord currentRound = t.getRounds().get(t.getRounds().size() - 1);
        if (!"RUNNING".equals(currentRound.getStatus())) {
            return;
        }
        String hostNode = currentRound.getHostNodeId();
        if (hostNode != null
                && routingRegistry != null
                && !routingRegistry.getServerInstanceId().equals(hostNode)
                && clusterNodes != null
                && clusterNodes.isAlive(hostNode)) {
            return;
        }

        if (useExternalOutcomes()) {
            evaluateRunningTournamentScalable(t, currentRound, now);
            return;
        }

        if (currentRound.getTableOutcomes() == null) {
            currentRound.setTableOutcomes(new LinkedHashMap<>());
        }

        boolean allTablesFinished = true;
        boolean roundModified = false;

        for (String tableId : currentRound.getTableIds()) {
            if (currentRound.getTableOutcomes().containsKey(tableId)) {
                continue;
            }
            Optional<TableActor> actorOpt = tableManager.getTable(tableId);
            if (actorOpt.isPresent()) {
                TableActor actor = actorOpt.get();
                if (actor.getTournamentWinnerId() != null) {
                    currentRound.getTableOutcomes().put(tableId, buildOutcomeFromActor(tableId, actor));
                    roundModified = true;
                } else {
                    allTablesFinished = false;
                }
                continue;
            }

            if (routingRegistry != null && routingRegistry.isOwnedByRemoteServer(tableId)) {
                String owner = routingRegistry.getServerForTable(tableId).orElse(null);
                if (owner != null && (clusterNodes == null || clusterNodes.isAlive(owner))) {
                    allTablesFinished = false;
                    continue;
                }
            }

            TournamentDocument.RoundTableOutcome dbOutcome = tryLoadOutcomeFromDb(t, tableId);
            if (dbOutcome != null) {
                currentRound.getTableOutcomes().put(tableId, dbOutcome);
                roundModified = true;
                continue;
            }

            Instant started = currentRound.getStartedAt();
            if (started != null && now.isAfter(started.plusSeconds(60))) {
                log.warn("[Tournament] {} Round {} table {} vanished unexpectedly; cancelling and refunding.",
                        t.getTournamentId(), currentRound.getRoundNumber(), tableId);
                t.setStatus("CANCELLED");
                t.setCancelledReason("Tournament table closed unexpectedly during Round " + currentRound.getRoundNumber() + ".");
                clearTournamentActiveTables(t);
                refundAllUnrefunded(t);
                tournamentRepository.save(t);
                return;
            }
            allTablesFinished = false;
        }

        if (allTablesFinished) {
            advanceOrCompleteTournament(t, currentRound);
        } else if (roundModified) {
            tournamentRepository.save(t);
        }
    }

    private void evaluateRunningTournamentScalable(
            TournamentDocument t,
            TournamentDocument.RoundRecord currentRound,
            Instant now) {
        int roundNum = currentRound.getRoundNumber();
        List<TournamentRoundOutcomeDocument> recorded = outcomeRepository
                .findByTournamentIdAndRoundNumber(t.getTournamentId(), roundNum);
        Map<String, TournamentDocument.RoundTableOutcome> outcomesByTable = new HashMap<>();
        if (recorded != null) {
            for (TournamentRoundOutcomeDocument d : recorded) {
                TournamentDocument.RoundTableOutcome o = new TournamentDocument.RoundTableOutcome();
                o.setTableId(d.getTableId());
                o.setWinnerId(d.getWinnerId());
                o.setTiedWinnerIds(d.getTiedWinnerIds());
                o.setPlayers(d.getPlayers());
                outcomesByTable.put(d.getTableId(), o);
            }
        }

        boolean allTablesFinished = true;
        boolean anyOutcomeAdded = false;

        for (String tableId : currentRound.getTableIds()) {
            if (outcomesByTable.containsKey(tableId)) {
                continue;
            }
            Optional<TableActor> actorOpt = tableManager.getTable(tableId);
            if (actorOpt.isPresent()) {
                TableActor actor = actorOpt.get();
                if (actor.getTournamentWinnerId() != null) {
                    TournamentDocument.RoundTableOutcome outcome = buildOutcomeFromActor(tableId, actor);
                    upsertRoundOutcomeDoc(t.getTournamentId(), roundNum, outcome);
                    actor.markTournamentResultRecorded();
                    outcomesByTable.put(tableId, outcome);
                    anyOutcomeAdded = true;
                } else {
                    allTablesFinished = false;
                }
                continue;
            }

            if (routingRegistry != null && routingRegistry.isOwnedByRemoteServer(tableId)) {
                String owner = routingRegistry.getServerForTable(tableId).orElse(null);
                if (owner != null && (clusterNodes == null || clusterNodes.isAlive(owner))) {
                    allTablesFinished = false;
                    continue;
                }
            }

            TournamentDocument.RoundTableOutcome dbOutcome = tryLoadOutcomeFromDb(t, tableId);
            if (dbOutcome != null) {
                upsertRoundOutcomeDoc(t.getTournamentId(), roundNum, dbOutcome);
                outcomesByTable.put(tableId, dbOutcome);
                anyOutcomeAdded = true;
                continue;
            }

            Instant started = currentRound.getStartedAt();
            if (started != null && now.isAfter(started.plusSeconds(60))) {
                log.warn("[Tournament] {} Round {} table {} vanished unexpectedly; cancelling and refunding.",
                        t.getTournamentId(), roundNum, tableId);
                t.setStatus("CANCELLED");
                t.setCancelledReason("Tournament table closed unexpectedly during Round " + roundNum + ".");
                clearTournamentActiveTables(t);
                tournamentRepository.save(t);
                invalidatePublicCache();
                return;
            }
            allTablesFinished = false;
        }

        if (allTablesFinished) {
            advanceOrCompleteTournament(t, currentRound, outcomesByTable);
        } else if (anyOutcomeAdded) {
            invalidatePublicCache();
        }
    }

    private void processPendingPrizePayouts() {
        if (walletService == null) {
            return;
        }
        List<TournamentDocument> completed = findTournamentsByStatusLightweight("COMPLETED");
        if (completed == null) {
            return;
        }
        for (TournamentDocument t : completed) {
            if (t.getFinalRankings() == null || t.getFinalRankings().isEmpty()) {
                continue;
            }
            boolean hasPending = t.getFinalRankings().stream()
                    .anyMatch(fr -> fr.getPrizeRs() > 0 && !fr.isPrizeCredited());
            if (hasPending && creditPendingTournamentPrizes(t)) {
                tournamentRepository.save(t);
            }
        }
    }

    // ── Dynamic Table Balancing & Round Progression ───────────────────────────

    private void startRound(
            TournamentDocument t,
            int roundNum,
            List<String> playerIds,
            Map<String, String> displayNames) {
        clearTournamentActiveTables(t);
        if (!useExternalEntries() && t.getPlayerActiveTables() == null) {
            t.setPlayerActiveTables(new LinkedHashMap<>());
        }

        List<String> shuffled = new ArrayList<>(playerIds);
        Collections.shuffle(shuffled);

        int total = shuffled.size();
        int numTables = Math.max(1, (int) Math.ceil(total / 6.0));
        int baseSize = total / numTables;
        int remainder = total % numTables;

        String variant = (t.getVariant() != null && !t.getVariant().isBlank()) ? t.getVariant() : "DEALS_3";
        RummyRules rules = RulesetRegistry.getRuleset(variant)
                .orElseGet(() -> "POINTS_13".equalsIgnoreCase(variant)
                        ? new PointsRummyRules()
                        : new DealsRummyRules(3));

        List<TableSpec> specs = new ArrayList<>(numTables);
        List<String> tableIds = new ArrayList<>(numTables);
        Map<String, String> playerToTable = new ConcurrentHashMap<>(total * 2);

        int idx = 0;
        for (int i = 0; i < numTables; i++) {
            int seatCount = baseSize + (i < remainder ? 1 : 0);
            List<String> tablePlayers = new ArrayList<>(shuffled.subList(idx, idx + seatCount));
            idx += seatCount;

            String tableId = "TBL_TRN_" + t.getTournamentId() + "_R" + roundNum + "_" + (i + 1);
            tableIds.add(tableId);
            specs.add(new TableSpec(tableId, tablePlayers));
            for (String pid : tablePlayers) {
                playerToTable.put(pid, tableId);
            }
        }

        if (specs.size() < 16) {
            for (TableSpec spec : specs) {
                createAndSeatTournamentTable(spec, rules, displayNames);
            }
        } else {
            int workers = Math.min(32, Math.max(4, Runtime.getRuntime().availableProcessors() * 2));
            int chunkSize = Math.max(1, (specs.size() + workers - 1) / workers);
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int start = 0; start < specs.size(); start += chunkSize) {
                List<TableSpec> slice = specs.subList(start, Math.min(specs.size(), start + chunkSize));
                futures.add(CompletableFuture.runAsync(() -> {
                    for (TableSpec spec : slice) {
                        createAndSeatTournamentTable(spec, rules, displayNames);
                    }
                }, tableInitPool));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        }

        if (routingRegistry != null) {
            routingRegistry.registerTablesBatch(tableIds);
            routingRegistry.registerPlayersBatch(playerToTable);
        }
        playerActiveTable.putAll(playerToTable);

        if (useExternalEntries()) {
            bulkAssignPlayerTablesInEntries(t.getTournamentId(), playerToTable);
        } else {
            t.getPlayerActiveTables().putAll(playerToTable);
        }

        TournamentDocument.RoundRecord roundRecord = new TournamentDocument.RoundRecord();
        roundRecord.setRoundNumber(roundNum);
        roundRecord.setTableIds(tableIds);
        roundRecord.setStatus("RUNNING");
        roundRecord.setHostNodeId(routingRegistry != null ? routingRegistry.getServerInstanceId() : null);
        roundRecord.setStartedAt(Instant.now());
        t.getRounds().add(roundRecord);

        log.info("[Tournament] {} Round {} created {} table(s) for {} player(s)",
                t.getTournamentId(), roundNum, numTables, total);
    }

    private void createAndSeatTournamentTable(
            TableSpec spec,
            RummyRules rules,
            Map<String, String> displayNames) {
        String tableId = spec.tableId();
        List<String> tablePlayers = spec.players();
        TableActor actor = tableManager.getOrCreateTable(tableId, rules);
        actor.setExpectedPlayers(tablePlayers.size());
        actor.setStakeTier(0); // Settlement handled by TournamentService at final round

        for (int seat = 0; seat < tablePlayers.size(); seat++) {
            String pid = tablePlayers.get(seat);
            String name = displayNames.getOrDefault(pid, pid);
            actor.processCommand(new JoinCommand(
                    UUID.randomUUID().toString(),
                    actor.getState().getGameId(),
                    pid,
                    name,
                    seat,
                    false,
                    Instant.now()
            ), "TRN_SEAT");

            actor.processCommand(new ReadyCommand(
                    UUID.randomUUID().toString(),
                    actor.getState().getGameId(),
                    pid,
                    Instant.now()
            ), "TRN_READY");
        }

        actor.armTournamentStart(roundAutoStartGraceSeconds);
    }

    /**
     * Re-arms the auto-start grace window after DB state and public cache are flushed so persistence
     * latency does not eat into the time players have to see RUNNING and open their table socket.
     */
    private void rearmCurrentRoundGrace(TournamentDocument t) {
        if (t == null || t.getRounds() == null || t.getRounds().isEmpty()) {
            return;
        }
        TournamentDocument.RoundRecord round = t.getRounds().get(t.getRounds().size() - 1);
        if (round.getTableIds() == null) {
            return;
        }
        for (String tableId : round.getTableIds()) {
            tableManager.getTable(tableId).ifPresent(actor -> actor.armTournamentStart(roundAutoStartGraceSeconds));
        }
    }

    private void bulkAssignPlayerTablesInEntries(String tournamentId, Map<String, String> playerToTable) {
        if (playerToTable == null || playerToTable.isEmpty()) {
            return;
        }
        List<Map.Entry<String, String>> list = new ArrayList<>(playerToTable.entrySet());
        for (int start = 0; start < list.size(); start += BULK_BATCH_SIZE) {
            List<Map.Entry<String, String>> chunk = list.subList(start, Math.min(list.size(), start + BULK_BATCH_SIZE));
            BulkOperations ops = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, TournamentEntryDocument.class);
            for (Map.Entry<String, String> e : chunk) {
                Query q = Query.query(Criteria.where("_id").is(
                        TournamentEntryDocument.compositeId(tournamentId, e.getKey())));
                Update u = new Update()
                        .set("activeTableId", e.getValue())
                        .set("eliminated", false)
                        .set("qualifiedForNextRound", false);
                ops.updateOne(q, u);
            }
            ops.execute();
        }
    }

    private void advanceOrCompleteTournament(TournamentDocument t, TournamentDocument.RoundRecord currentRound) {
        advanceOrCompleteTournament(t, currentRound, null);
    }

    private void advanceOrCompleteTournament(
            TournamentDocument t,
            TournamentDocument.RoundRecord currentRound,
            Map<String, TournamentDocument.RoundTableOutcome> externalOutcomes) {

        Map<String, TournamentDocument.RoundTableOutcome> outcomes =
                externalOutcomes != null ? externalOutcomes : currentRound.getTableOutcomes();
        if (outcomes == null) {
            outcomes = new LinkedHashMap<>();
            if (externalOutcomes == null) {
                currentRound.setTableOutcomes(outcomes);
            }
        }

        for (String tableId : currentRound.getTableIds()) {
            Optional<TableActor> actorOpt = tableManager.getTable(tableId);
            if (actorOpt.isPresent()) {
                TableActor actor = actorOpt.get();
                if (!outcomes.containsKey(tableId) && actor.getTournamentWinnerId() != null) {
                    TournamentDocument.RoundTableOutcome built = buildOutcomeFromActor(tableId, actor);
                    outcomes.put(tableId, built);
                    if (useExternalOutcomes()) {
                        upsertRoundOutcomeDoc(t.getTournamentId(), currentRound.getRoundNumber(), built);
                    }
                }
                actor.markTournamentResultRecorded();
            }
        }

        currentRound.setStatus("DONE");
        currentRound.setFinishedAt(Instant.now());

        if (currentRound.getTableIds().size() == 1) {
            String finalTableId = currentRound.getTableIds().get(0);
            finalizeTournament(t, currentRound, finalTableId, outcomes.get(finalTableId));
            return;
        }

        List<String> tableWinners = new ArrayList<>();
        List<PlayerScore> runnersUp = new ArrayList<>();
        Set<String> allRoundPlayers = new HashSet<>();

        boolean isPoints = "POINTS_13".equalsIgnoreCase(t.getVariant());
        for (String tableId : currentRound.getTableIds()) {
            TournamentDocument.RoundTableOutcome outcome = outcomes.get(tableId);
            if (outcome == null) {
                continue;
            }
            String winnerId = outcome.getWinnerId();
            if (winnerId != null) {
                tableWinners.add(winnerId);
            }
            if (outcome.getPlayers() != null) {
                for (TournamentDocument.TablePlayerResult p : outcome.getPlayers()) {
                    allRoundPlayers.add(p.getPlayerId());
                }
            }
            List<TournamentDocument.TablePlayerResult> sorted = outcome.getPlayers().stream()
                    .filter(p -> !p.getPlayerId().equals(winnerId))
                    .sorted(isPoints
                            ? Comparator.comparingInt(TournamentDocument.TablePlayerResult::getScore)
                            : Comparator.comparingLong(TournamentDocument.TablePlayerResult::getChipBalance).reversed())
                    .toList();
            for (int r = 0; r < sorted.size(); r++) {
                TournamentDocument.TablePlayerResult runner = sorted.get(r);
                long tieMetric = isPoints ? -runner.getScore() : runner.getChipBalance();
                runnersUp.add(new PlayerScore(runner.getPlayerId(), tieMetric, r));
            }
        }

        runnersUp.sort(Comparator.comparingInt(PlayerScore::rankIndex)
                .thenComparing(Comparator.comparingLong(PlayerScore::chips).reversed()));

        int winnerCount = tableWinners.size();
        int targetNextSize = Math.max(6, ((winnerCount + 5) / 6) * 6);
        int wildcardsNeeded = Math.max(0, targetNextSize - winnerCount);

        List<String> qualified = new ArrayList<>(tableWinners);
        for (int i = 0; i < Math.min(wildcardsNeeded, runnersUp.size()); i++) {
            qualified.add(runnersUp.get(i).playerId());
        }

        if (qualified.size() < 2) {
            currentRound.setQualifiedPlayerIds(qualified);
            String finalTableId = currentRound.getTableIds().get(0);
            finalizeTournament(t, currentRound, finalTableId, outcomes.get(finalTableId));
            return;
        }

        currentRound.setQualifiedPlayerIds(qualified);
        clearTournamentActiveTables(t);
        if (useExternalEntries()) {
            markRoundQualificationInEntries(t.getTournamentId(), qualified, allRoundPlayers);
        }

        int nextRoundNum = currentRound.getRoundNumber() + 1;
        t.setAwaitingNextRoundSchedule(true);
        t.setPendingRoundNumber(nextRoundNum);
        t.setPendingRoundPlayerIds(new ArrayList<>(qualified));
        t.setNextRoundScheduledAt(null);
        t.setNextRoundScheduledByAdminId(null);
        t.setNextRoundNotificationSentAt(null);
        tournamentRepository.save(t);
        invalidatePublicCache();

        log.info("[Tournament] {} Round {} complete. {} winners + {} wildcards = {} eligible for Round {}. Awaiting admin schedule.",
                t.getTournamentId(), currentRound.getRoundNumber(),
                winnerCount, qualified.size() - winnerCount, qualified.size(), nextRoundNum);
    }

    private void markRoundQualificationInEntries(
            String tournamentId,
            List<String> qualified,
            Set<String> allRoundPlayers) {
        // Single multi-update marks all checked-in players eliminated first, then un-eliminates only qualifiers.
        mongoTemplate.updateMulti(
                Query.query(Criteria.where("tournamentId").is(tournamentId).and("checkedIn").is(true)),
                new Update().set("qualifiedForNextRound", false).set("eliminated", true),
                TournamentEntryDocument.class);

        List<String> qualifiedIds = new ArrayList<>(qualified.size());
        for (String pid : qualified) {
            qualifiedIds.add(TournamentEntryDocument.compositeId(tournamentId, pid));
        }

        for (int start = 0; start < qualifiedIds.size(); start += BULK_BATCH_SIZE) {
            List<String> chunk = qualifiedIds.subList(start, Math.min(qualifiedIds.size(), start + BULK_BATCH_SIZE));
            mongoTemplate.updateMulti(
                    Query.query(Criteria.where("_id").in(chunk)),
                    new Update().set("qualifiedForNextRound", true).set("eliminated", false),
                    TournamentEntryDocument.class);
        }
    }

    /**
     * Schedules the pending next round (after admin picks date/time) and notifies
     * strictly the eligible advancing players. Losing players do not receive a next-round notification.
     */
    public TournamentDocument scheduleNextRound(String tournamentId, Instant scheduledAt, String adminId) {
        synchronized (lockFor(tournamentId)) {
            TournamentDocument t = findTournamentMetadata(tournamentId);
            if (t == null) {
                throw new IllegalArgumentException("Tournament not found: " + tournamentId);
            }
            if (!"RUNNING".equals(t.getStatus())) {
                throw new IllegalStateException("Tournament is not RUNNING (status: " + t.getStatus() + ")");
            }
            if (!t.isAwaitingNextRoundSchedule() || t.getPendingRoundNumber() == null) {
                throw new IllegalStateException("Current round is not awaiting next round scheduling.");
            }
            if (t.getPendingRoundPlayerIds() == null || t.getPendingRoundPlayerIds().size() < 2) {
                throw new IllegalStateException("Fewer than 2 eligible players for next round.");
            }
            Instant effectiveAt = scheduledAt != null ? scheduledAt : Instant.now();
            t.setNextRoundScheduledAt(effectiveAt);
            t.setNextRoundScheduledByAdminId(adminId != null && !adminId.isBlank() ? adminId : "admin");
            t.setNextRoundNotificationSentAt(Instant.now());
            tournamentRepository.save(t);
            invalidatePublicCache();

            if (notificationService != null) {
                notificationService.notifyNextRoundScheduled(
                        t,
                        t.getPendingRoundNumber(),
                        t.getPendingRoundPlayerIds(),
                        effectiveAt
                );
            }
            return t;
        }
    }

    private void processScheduledNextRounds() {
        List<TournamentDocument> running = findTournamentsByStatusLightweight("RUNNING");
        Instant now = Instant.now();
        for (TournamentDocument candidate : running) {
            if (!candidate.isAwaitingNextRoundSchedule()
                    || candidate.getNextRoundScheduledAt() == null
                    || candidate.getNextRoundScheduledAt().isAfter(now)) {
                continue;
            }
            synchronized (lockFor(candidate.getTournamentId())) {
                TournamentDocument fresh = mongoTemplate != null
                        ? findTournamentMetadata(candidate.getTournamentId())
                        : candidate;
                if (fresh == null
                        || !"RUNNING".equals(fresh.getStatus())
                        || !fresh.isAwaitingNextRoundSchedule()
                        || fresh.getNextRoundScheduledAt() == null
                        || fresh.getNextRoundScheduledAt().isAfter(now)
                        || fresh.getPendingRoundNumber() == null) {
                    continue;
                }
                int expectedRound = fresh.getPendingRoundNumber();
                TournamentDocument claimed = claimScheduledNextRound(fresh, expectedRound);
                if (claimed == null) {
                    continue;
                }
                List<String> qualified = claimed.getPendingRoundPlayerIds() != null
                        ? new ArrayList<>(claimed.getPendingRoundPlayerIds())
                        : Collections.emptyList();
                if (qualified.size() < 2) {
                    continue;
                }
                if (notificationService != null && claimed.getNextRoundNotificationSentAt() == null) {
                    notificationService.notifyNextRoundScheduled(
                            claimed,
                            expectedRound,
                            qualified,
                            claimed.getNextRoundScheduledAt()
                    );
                }

                Map<String, String> displayNames = resolveDisplayNames(claimed, qualified);

                claimed.setAwaitingNextRoundSchedule(false);
                claimed.setPendingRoundNumber(null);
                claimed.setPendingRoundPlayerIds(new ArrayList<>());
                claimed.setNextRoundScheduledAt(null);
                claimed.setNextRoundScheduledByAdminId(null);
                claimed.setNextRoundNotificationSentAt(null);

                log.info("[Tournament] {} scheduled time reached — starting Round {} with {} eligible players.",
                        claimed.getTournamentId(), expectedRound, qualified.size());
                startRound(claimed, expectedRound, qualified, displayNames);
                tournamentRepository.save(claimed);
                invalidatePublicCache();
                rearmCurrentRoundGrace(claimed);
            }
        }
    }

    private Map<String, String> resolveDisplayNames(TournamentDocument t, List<String> playerIds) {
        Map<String, String> map = new HashMap<>(playerIds.size() * 2);
        if (useExternalEntries() && !playerIds.isEmpty()) {
            List<String> docIds = new ArrayList<>(playerIds.size());
            for (String pid : playerIds) {
                docIds.add(TournamentEntryDocument.compositeId(t.getTournamentId(), pid));
            }
            for (int start = 0; start < docIds.size(); start += BULK_BATCH_SIZE) {
                List<String> chunk = docIds.subList(start, Math.min(docIds.size(), start + BULK_BATCH_SIZE));
                List<TournamentEntryDocument> found = entryRepository.findAllById(chunk);
                for (TournamentEntryDocument e : found) {
                    if (e.getDisplayName() != null) {
                        map.put(e.getPlayerId(), e.getDisplayName());
                    }
                }
            }
        }
        if (t.getRegistrations() != null) {
            for (TournamentDocument.Registration r : t.getRegistrations()) {
                map.putIfAbsent(r.getPlayerId(), r.getDisplayName());
            }
        }
        return map;
    }

    private TournamentDocument claimScheduledNextRound(TournamentDocument fallback, int expectedRoundNumber) {
        if (mongoTemplate == null) {
            return (fallback.isAwaitingNextRoundSchedule()
                    && Integer.valueOf(expectedRoundNumber).equals(fallback.getPendingRoundNumber()))
                    ? fallback : null;
        }
        Query q = Query.query(Criteria.where("tournamentId").is(fallback.getTournamentId())
                .and("status").is("RUNNING")
                .and("awaitingNextRoundSchedule").is(true)
                .and("pendingRoundNumber").is(expectedRoundNumber));
        Update u = new Update().set("awaitingNextRoundSchedule", false);
        return mongoTemplate.findAndModify(
                q, u, FindAndModifyOptions.options().returnNew(true), TournamentDocument.class);
    }

    private void finalizeTournament(
            TournamentDocument t,
            TournamentDocument.RoundRecord finalRound,
            String finalTableId,
            TournamentDocument.RoundTableOutcome preloadedOutcome) {
        Optional<TableActor> actorOpt = tableManager.getTable(finalTableId);
        TournamentDocument.RoundTableOutcome outcome = preloadedOutcome != null
                ? preloadedOutcome
                : (finalRound.getTableOutcomes() != null ? finalRound.getTableOutcomes().get(finalTableId) : null);
        if (outcome == null && actorOpt.isPresent()) {
            outcome = buildOutcomeFromActor(finalTableId, actorOpt.get());
            if (useExternalOutcomes()) {
                upsertRoundOutcomeDoc(t.getTournamentId(), finalRound.getRoundNumber(), outcome);
            } else {
                if (finalRound.getTableOutcomes() == null) {
                    finalRound.setTableOutcomes(new LinkedHashMap<>());
                }
                finalRound.getTableOutcomes().put(finalTableId, outcome);
            }
        }
        actorOpt.ifPresent(TableActor::markTournamentResultRecorded);
        clearTournamentActiveTables(t);

        String explicitWinnerId = outcome != null ? outcome.getWinnerId() : null;
        Set<String> actorTiedWinners = outcome != null && outcome.getTiedWinnerIds() != null
                ? new HashSet<>(outcome.getTiedWinnerIds())
                : Collections.emptySet();
        boolean isPoints = "POINTS_13".equalsIgnoreCase(t.getVariant());

        List<TournamentDocument.TablePlayerResult> rawPlayers = outcome != null && outcome.getPlayers() != null
                ? outcome.getPlayers()
                : Collections.emptyList();

        List<TournamentDocument.TablePlayerResult> finalists = rawPlayers.stream()
                .sorted(isPoints
                        ? Comparator.<TournamentDocument.TablePlayerResult>comparingInt(
                                        p -> p.getPlayerId().equals(explicitWinnerId) ? 0 : 1)
                                .thenComparingInt(TournamentDocument.TablePlayerResult::getScore)
                        : Comparator
                                .comparingLong(TournamentDocument.TablePlayerResult::getChipBalance).reversed()
                                .thenComparingInt(p -> p.getPlayerId().equals(explicitWinnerId) ? 0 : 1))
                .toList();

        Map<Integer, Double> pctByRank = new HashMap<>();
        if (t.getPrizes() != null && !t.getPrizes().isEmpty()) {
            for (TournamentDocument.PrizeTier tier : t.getPrizes()) {
                if (tier != null && tier.getRank() > 0 && tier.getPercentage() > 0) {
                    pctByRank.merge(tier.getRank(), tier.getPercentage(), Double::sum);
                }
            }
        }
        if (pctByRank.isEmpty()) {
            pctByRank.put(1, 100.0);
        }

        List<TournamentDocument.FinalRanking> rankings = new ArrayList<>();
        int idx = 0;
        while (idx < finalists.size()) {
            int startRank = idx + 1;
            TournamentDocument.TablePlayerResult first = finalists.get(idx);
            int endIdx = idx + 1;
            while (endIdx < finalists.size() && sameRankGroup(first, finalists.get(endIdx), isPoints, explicitWinnerId, actorTiedWinners)) {
                endIdx++;
            }
            int groupSize = endIdx - idx;
            double combinedPct = 0.0;
            for (int r = startRank; r < startRank + groupSize; r++) {
                combinedPct += pctByRank.getOrDefault(r, 0.0);
            }
            double groupEachPrize = 0.0;
            if (combinedPct > 0.0 && t.getFixedPrizeRs() > 0) {
                groupEachPrize = BigDecimal.valueOf(t.getFixedPrizeRs())
                        .multiply(BigDecimal.valueOf(combinedPct))
                        .divide(BigDecimal.valueOf(100L * groupSize), 2, RoundingMode.HALF_UP)
                        .doubleValue();
            }

            for (int g = idx; g < endIdx; g++) {
                TournamentDocument.TablePlayerResult p = finalists.get(g);
                rankings.add(new TournamentDocument.FinalRanking(startRank, p.getPlayerId(), p.getDisplayName(), groupEachPrize));
            }
            idx = endIdx;
        }

        t.setFinalRankings(rankings);
        t.setAwaitingNextRoundSchedule(false);
        t.setPendingRoundNumber(null);
        t.setPendingRoundPlayerIds(new ArrayList<>());
        t.setNextRoundScheduledAt(null);
        t.setNextRoundScheduledByAdminId(null);
        t.setNextRoundNotificationSentAt(null);
        creditPendingTournamentPrizes(t);
        t.setStatus("COMPLETED");
        tournamentRepository.save(t);

        if (useExternalEntries() && !rankings.isEmpty()) {
            BulkOperations ops = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, TournamentEntryDocument.class);
            for (TournamentDocument.FinalRanking fr : rankings) {
                Query q = Query.query(Criteria.where("_id").is(
                        TournamentEntryDocument.compositeId(t.getTournamentId(), fr.getPlayerId())));
                Update u = new Update()
                        .set("finalRank", fr.getRank())
                        .set("prizeRs", fr.getPrizeRs())
                        .set("prizeCredited", fr.isPrizeCredited());
                ops.updateOne(q, u);
            }
            ops.execute();
        }

        invalidatePublicCache();
        log.info("[Tournament] {} COMPLETED! Winner: {} (prize Rs {})",
                t.getTournamentId(),
                rankings.isEmpty() ? "none" : rankings.get(0).getPlayerId(),
                t.getFixedPrizeRs());
    }

    private boolean sameRankGroup(TournamentDocument.TablePlayerResult a,
                                  TournamentDocument.TablePlayerResult b,
                                  boolean isPoints,
                                  String explicitWinnerId,
                                  Set<String> actorTiedWinners) {
        if (isPoints) {
            boolean aWin = a.getPlayerId().equals(explicitWinnerId);
            boolean bWin = b.getPlayerId().equals(explicitWinnerId);
            if (aWin != bWin) {
                return false;
            }
            return a.getScore() == b.getScore();
        }
        if (a.getChipBalance() != b.getChipBalance()) {
            return false;
        }
        return actorTiedWinners.isEmpty()
                || (actorTiedWinners.contains(a.getPlayerId()) && actorTiedWinners.contains(b.getPlayerId()))
                || (!a.getPlayerId().equals(explicitWinnerId) && !b.getPlayerId().equals(explicitWinnerId));
    }

    private boolean creditPendingTournamentPrizes(TournamentDocument t) {
        if (walletService == null || t.getFinalRankings() == null) {
            return false;
        }
        boolean anyUpdated = false;
        for (TournamentDocument.FinalRanking fr : t.getFinalRankings()) {
            if (fr.getPrizeRs() > 0 && !fr.isPrizeCredited()) {
                try {
                    String key = "TRN_PRIZE_" + t.getTournamentId() + "_R" + fr.getRank() + "_" + fr.getPlayerId();
                    walletService.credit(
                            fr.getPlayerId(),
                            BigDecimal.valueOf(fr.getPrizeRs()),
                            "TOURNAMENT_PRIZE",
                            key,
                            t.getTournamentId(),
                            "Tournament Prize (Rank #" + fr.getRank() + "): " + t.getTitle(),
                            Map.of("tournamentId", t.getTournamentId(), "rank", fr.getRank())
                    );
                    fr.setPrizeCredited(true);
                    anyUpdated = true;
                } catch (Exception e) {
                    log.error("[Tournament] Failed prize credit for rank {} player={} in {}: {}",
                            fr.getRank(), fr.getPlayerId(), t.getTournamentId(), e.getMessage(), e);
                }
            }
        }
        return anyUpdated;
    }

    private void clearTournamentActiveTables(TournamentDocument t) {
        String trnPrefix = "TBL_TRN_" + t.getTournamentId() + "_";
        List<String> clearedPlayers = new ArrayList<>();

        for (Map.Entry<String, String> e : playerActiveTable.entrySet()) {
            if (e.getValue() != null && e.getValue().startsWith(trnPrefix)) {
                clearedPlayers.add(e.getKey());
            }
        }
        for (String pid : clearedPlayers) {
            playerActiveTable.remove(pid);
        }

        if (t.getRegistrations() != null) {
            for (TournamentDocument.Registration r : t.getRegistrations()) {
                playerActiveTable.remove(r.getPlayerId());
                clearedPlayers.add(r.getPlayerId());
            }
        }
        if (t.getPlayerActiveTables() != null) {
            for (String pid : t.getPlayerActiveTables().keySet()) {
                playerActiveTable.remove(pid);
                clearedPlayers.add(pid);
            }
            t.getPlayerActiveTables().clear();
        }
        if (routingRegistry != null && !clearedPlayers.isEmpty()) {
            routingRegistry.unregisterPlayersBatch(clearedPlayers);
        }
        if (useExternalEntries()) {
            mongoTemplate.updateMulti(
                    Query.query(Criteria.where("tournamentId").is(t.getTournamentId())
                            .and("activeTableId").ne(null)),
                    new Update().set("activeTableId", null),
                    TournamentEntryDocument.class);
        }
    }

    private TournamentDocument.RoundTableOutcome buildOutcomeFromActor(String tableId, TableActor actor) {
        TournamentDocument.RoundTableOutcome outcome = new TournamentDocument.RoundTableOutcome();
        outcome.setTableId(tableId);
        outcome.setWinnerId(actor.getTournamentWinnerId());
        outcome.setTiedWinnerIds(new ArrayList<>(actor.getTiedWinnerIds()));
        List<TournamentDocument.TablePlayerResult> players = new ArrayList<>();
        for (PlayerState ps : actor.getState().getPlayers()) {
            players.add(new TournamentDocument.TablePlayerResult(
                    ps.getPlayerId(),
                    ps.getDisplayName(),
                    ps.getScore(),
                    ps.getCumulativeScore(),
                    ps.getChipBalance()
            ));
        }
        outcome.setPlayers(players);
        return outcome;
    }

    private TournamentDocument.RoundTableOutcome tryLoadOutcomeFromDb(TournamentDocument t, String tableId) {
        if (gameRepository == null) {
            return null;
        }
        List<GameDocument> games = gameRepository.findByTableId(tableId);
        if (games == null || games.isEmpty()) {
            return null;
        }
        GameDocument completed = games.stream()
                .filter(g -> g != null && "COMPLETED".equalsIgnoreCase(g.getStatus()))
                .reduce((first, second) -> second)
                .orElse(null);
        if (completed == null || completed.getWinnerPlayerId() == null) {
            return null;
        }
        TournamentDocument.RoundTableOutcome outcome = new TournamentDocument.RoundTableOutcome();
        outcome.setTableId(tableId);
        boolean isPoints = "POINTS_13".equalsIgnoreCase(t.getVariant());
        String resolvedWinnerId = completed.getWinnerPlayerId();
        List<TournamentDocument.TablePlayerResult> players = new ArrayList<>();
        if (completed.getPlayers() != null) {
            long bestChips = Long.MIN_VALUE;
            String chipWinner = null;
            for (GameDocument.PlayerSnapshot ps : completed.getPlayers()) {
                long chips = ps.chipBalance() != null
                        ? ps.chipBalance()
                        : (ps.playerId().equals(completed.getWinnerPlayerId()) ? 240L : 0L);
                if (!isPoints && ps.chipBalance() != null && chips > bestChips) {
                    bestChips = chips;
                    chipWinner = ps.playerId();
                }
                players.add(new TournamentDocument.TablePlayerResult(
                        ps.playerId(),
                        ps.displayName(),
                        ps.finalScore(),
                        ps.finalScore(),
                        chips
                ));
            }
            if (!isPoints && chipWinner != null) {
                resolvedWinnerId = chipWinner;
            }
        }
        outcome.setWinnerId(resolvedWinnerId);
        outcome.setPlayers(players);
        return outcome;
    }

    private record PlayerScore(String playerId, long chips, int rankIndex) {}
    private record TableSpec(String tableId, List<String> players) {}

    private record PublicTournamentSummary(
            String tournamentId,
            String title,
            String variant,
            double entryFeeRs,
            double fixedPrizeRs,
            int minPlayers,
            int maxPlayers,
            int registeredCount,
            int checkedInCount,
            int checkInWindowMinutes,
            Instant checkInEndsAt,
            Instant registrationStartsAt,
            Instant registrationEndsAt,
            Instant startsAt,
            String status,
            String cancelledReason,
            int currentRoundNumber,
            int finishedTables,
            int totalTablesInRound,
            boolean awaitingNextRoundSchedule,
            Integer pendingRoundNumber,
            Instant nextRoundScheduledAt,
            Set<String> pendingRoundPlayerSet,
            Set<String> currentRoundTableSet,
            Map<String, String> tableWinnersByTableId,
            Map<String, TournamentDocument.FinalRanking> finalRankingByPlayer,
            boolean hasLegacyData,
            Set<String> legacyRegisteredIds,
            Set<String> legacyCheckedInIds,
            Map<String, String> legacyActiveTables
    ) {}

    private record CachedPublicSnapshot(
            long builtAtMs,
            List<PublicTournamentSummary> summaries
    ) {}
}
