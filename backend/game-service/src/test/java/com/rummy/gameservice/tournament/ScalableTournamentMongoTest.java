package com.rummy.gameservice.tournament;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.rummy.engine.command.DropCommand;
import com.rummy.engine.command.StartGameCommand;
import com.rummy.engine.model.GameStatus;
import com.rummy.gameservice.actor.TableActor;
import com.rummy.gameservice.actor.TableManager;
import com.rummy.gameservice.notification.PlayerNotificationRepository;
import com.rummy.gameservice.notification.PlayerNotificationService;
import com.rummy.gameservice.routing.TableRoutingRegistry;
import com.rummy.gameservice.wallet.WalletService;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * End-to-end integration test against real local MongoDB verifying scalable tournament
 * storage ({@code tournament_entries}, {@code tournament_round_outcomes}), atomic concurrent
 * registration & check-in, race-free Waiting Lobby -> RUNNING transitions, and bulk notifications.
 */
@DisplayName("Scalable Tournament MongoDB Integration Test")
class ScalableTournamentMongoTest {

    private MongoClient client;
    private MongoTemplate mongo;
    private String dbName;
    private TableManager tableManager;
    private TournamentRepository tournamentRepository;
    private TournamentEntryRepository entryRepository;
    private TournamentRoundOutcomeRepository outcomeRepository;
    private PlayerNotificationService notificationService;
    private WalletService walletService;
    private TournamentService service;

    @BeforeEach
    void setUp() {
        client = MongoClients.create("mongodb://localhost:27017/?serverSelectionTimeoutMS=1500&connectTimeoutMS=1500");
        try {
            client.getDatabase("admin").runCommand(new Document("ping", 1));
        } catch (Exception e) {
            client.close();
            assumeTrue(false, "local MongoDB not available");
        }
        dbName = "rummy_trn_scale_test_" + UUID.randomUUID().toString().substring(0, 8);
        mongo = new MongoTemplate(client, dbName);

        MongoRepositoryFactory factory = new MongoRepositoryFactory(mongo);
        tournamentRepository = factory.getRepository(TournamentRepository.class);
        entryRepository = factory.getRepository(TournamentEntryRepository.class);
        outcomeRepository = factory.getRepository(TournamentRoundOutcomeRepository.class);
        PlayerNotificationRepository notifRepo = factory.getRepository(PlayerNotificationRepository.class);

        notificationService = new PlayerNotificationService(notifRepo);
        notificationService.setMongoTemplate(mongo);

        TableRoutingRegistry routing = new TableRoutingRegistry(null, "mongo-scale-node");
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        tableManager = new TableManager(mapper, null, null, null, null, routing, 100000, 180, 600);
        walletService = new WalletService();

        service = new TournamentService(tournamentRepository, tableManager, routing, walletService);
        service.setMongoTemplate(mongo);
        service.setEntryRepository(entryRepository);
        service.setOutcomeRepository(outcomeRepository);
        service.setNotificationService(notificationService);
        service.setRoundAutoStartGraceSeconds(300);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
        if (tableManager != null) {
            tableManager.shutdown();
        }
        if (client != null) {
            if (dbName != null) {
                try {
                    client.getDatabase(dbName).drop();
                } catch (Exception ignored) {
                    // ignore cleanup failure
                }
            }
            client.close();
        }
    }

    @Test
    @DisplayName("Concurrent registration, check-in, STARTING->RUNNING handoff, external outcomes & bulk notifications")
    void concurrentNormalizedLifecycleAndBulkNotifications() throws Exception {
        String trnId = "TRN-MONGO-120";
        TournamentDocument doc = new TournamentDocument();
        doc.setTournamentId(trnId);
        doc.setTitle("Lakhs Scale Points Cup");
        doc.setVariant("POINTS_13");
        doc.setMinPlayers(6);
        doc.setMaxPlayers(120);
        doc.setEntryFeeRs(10.0);
        doc.setFixedPrizeRs(1000.0);
        doc.setCheckInWindowMinutes(1);
        doc.setRegistrationStartsAt(Instant.now().minusSeconds(300));
        doc.setRegistrationEndsAt(Instant.now().plusSeconds(300));
        doc.setStartsAt(Instant.now().plusSeconds(60));
        doc.setStatus("REGISTERING");
        doc.setPrizes(List.of(new TournamentDocument.PrizeTier(1, 100.0)));
        tournamentRepository.save(doc);

        int playerCount = 120;
        for (int i = 1; i <= playerCount; i++) {
            walletService.credit("MP_" + i, BigDecimal.valueOf(100), "BONUS", "FUND_" + i, trnId, "Fund", Map.of());
        }

        // Concurrent registration burst + duplicate click prevention
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Void>> regFutures = new ArrayList<>();
            for (int i = 1; i <= playerCount; i++) {
                final String pid = "MP_" + i;
                regFutures.add(CompletableFuture.runAsync(
                        () -> service.registerPlayer(trnId, pid, "Player " + pid, "DEFAULT"), pool));
            }
            CompletableFuture.allOf(regFutures.toArray(new CompletableFuture[0])).join();
        }

        assertThatThrownBy(() -> service.registerPlayer(trnId, "MP_1", "Dup", "DEFAULT"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Already registered");
        assertThatThrownBy(() -> service.registerPlayer(trnId, "MP_999", "Overflow", "DEFAULT"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("full");

        TournamentDocument afterReg = tournamentRepository.findByTournamentId(trnId).orElseThrow();
        assertThat(afterReg.getRegisteredCount()).isEqualTo(playerCount);
        assertThat(afterReg.getRegistrations()).isEmpty();
        assertThat(entryRepository.countByTournamentId(trnId)).isEqualTo(playerCount);

        // Open Check-In lobby
        mongo.updateFirst(
                Query.query(Criteria.where("tournamentId").is(trnId)),
                new Update().set("startsAt", Instant.now().minusSeconds(2)),
                TournamentDocument.class);
        service.tickTournaments();

        TournamentDocument afterStartTick = tournamentRepository.findByTournamentId(trnId).orElseThrow();
        assertThat(afterStartTick.getStatus()).isEqualTo("STARTING");

        // Concurrent check-in burst (simulating Incognito tabs joining Waiting Lobby simultaneously)
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Void>> chkFutures = new ArrayList<>();
            for (int i = 1; i <= playerCount; i++) {
                final String pid = "MP_" + i;
                chkFutures.add(CompletableFuture.runAsync(() -> service.checkInPlayer(trnId, pid), pool));
            }
            CompletableFuture.allOf(chkFutures.toArray(new CompletableFuture[0])).join();
        }
        // Idempotent duplicate check-in does not inflate count
        Map<String, Object> dupCheckIn = service.checkInPlayer(trnId, "MP_1");
        assertThat(dupCheckIn.get("checkedInCount")).isEqualTo(playerCount);

        // Expire check-in timer -> Round 1 starts with 20 balanced tables & normalized activeTableId
        mongo.updateFirst(
                Query.query(Criteria.where("tournamentId").is(trnId)),
                new Update().set("checkInEndsAt", Instant.now().minusSeconds(2)),
                TournamentDocument.class);
        service.tickTournaments();

        TournamentDocument runningDoc = tournamentRepository.findByTournamentId(trnId).orElseThrow();
        assertThat(runningDoc.getStatus()).isEqualTo("RUNNING");
        assertThat(runningDoc.getStartingClaimedAt()).isNull();
        assertThat(runningDoc.getPlayerActiveTables()).isEmpty();
        assertThat(runningDoc.getRounds()).hasSize(1);
        assertThat(runningDoc.getRounds().get(0).getTableIds()).hasSize(20);

        for (int i = 1; i <= playerCount; i++) {
            String pid = "MP_" + i;
            List<Map<String, Object>> view = service.listPublicTournaments(pid, "POINTS_13");
            assertThat(view).hasSize(1);
            assertThat(view.get(0).get("assignedTableId")).asString().startsWith("TBL_TRN_" + trnId + "_R1_");
        }

        // Complete all 20 Round 1 tables -> outcomes saved in tournament_round_outcomes, Round 2 awaits admin schedule
        for (String tid : runningDoc.getRounds().get(0).getTableIds()) {
            TableActor actor = tableManager.getTable(tid).orElseThrow();
            String starter = actor.getState().getPlayers().get(0).getPlayerId();
            actor.processCommand(new StartGameCommand("st-" + tid, actor.getState().getGameId(), starter, Instant.now()), "st-" + tid);
            int guard = 0;
            while (actor.getState().getStatus() == GameStatus.IN_PROGRESS && guard++ < 10) {
                String curr = actor.getState().getTurnState().getCurrentPlayerId();
                actor.processCommand(new DropCommand("dr-" + tid + "-" + guard, actor.getState().getGameId(), curr, Instant.now()), "dr");
            }
            assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.COMPLETED);
        }

        service.tickTournaments();
        TournamentDocument roundDoneDoc = tournamentRepository.findByTournamentId(trnId).orElseThrow();
        assertThat(roundDoneDoc.isAwaitingNextRoundSchedule()).isTrue();
        assertThat(roundDoneDoc.getPendingRoundNumber()).isEqualTo(2);
        assertThat(roundDoneDoc.getPendingRoundPlayerIds()).hasSize(24);
        assertThat(roundDoneDoc.getRounds().get(0).getTableOutcomes()).isEmpty();
        assertThat(outcomeRepository.countByTournamentIdAndRoundNumber(trnId, 1)).isEqualTo(20);

        List<String> eligible = roundDoneDoc.getPendingRoundPlayerIds();
        String winnerPid = eligible.get(0);
        String loserPid = null;
        for (int i = 1; i <= playerCount; i++) {
            String candidate = "MP_" + i;
            if (!eligible.contains(candidate)) {
                loserPid = candidate;
                break;
            }
        }
        assertThat(loserPid).isNotNull();
        assertThat(entryRepository.findById(TournamentEntryDocument.compositeId(trnId, loserPid)).orElseThrow().isEliminated()).isTrue();

        // Schedule Round 2 -> bulk notifications strictly sent to eligible advancing players
        service.scheduleNextRound(trnId, Instant.now().plusSeconds(120), "admin-scale");
        assertThat(notificationService.countUnread(winnerPid)).isEqualTo(1);
        assertThat(notificationService.countUnread(loserPid)).isEqualTo(0);
    }
}
