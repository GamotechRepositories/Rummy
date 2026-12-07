package com.rummy.gameservice.tournament;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rummy.engine.command.DropCommand;
import com.rummy.engine.command.StartGameCommand;
import com.rummy.engine.model.GameStatus;
import com.rummy.gameservice.actor.TableActor;
import com.rummy.gameservice.actor.TableManager;
import com.rummy.gameservice.actor.TurnTestSupport;
import com.rummy.gameservice.cluster.ClusterNodeService;
import com.rummy.gameservice.handler.GameWebSocketHandler;
import com.rummy.gameservice.notification.PlayerNotificationController;
import com.rummy.gameservice.notification.PlayerNotificationDocument;
import com.rummy.gameservice.notification.PlayerNotificationService;
import com.rummy.gameservice.persistence.document.GameDocument;
import com.rummy.gameservice.persistence.repository.GameRepository;
import com.rummy.gameservice.routing.TableRoutingRegistry;
import com.rummy.gameservice.security.AuthenticatedPlayer;
import com.rummy.gameservice.security.RateLimitingService;
import com.rummy.gameservice.security.VariantAccessPolicy;
import com.rummy.gameservice.session.PlayerSessionService;
import com.rummy.gameservice.wallet.WalletService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PointsTournamentTest {

    private TableManager tableManager;
    private final List<TournamentDocument> store = new CopyOnWriteArrayList<>();
    private TournamentRepository repo;
    private PlayerNotificationService notificationService;
    private TournamentService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        tableManager = new TableManager(mapper, null, null, null, null);
        store.clear();

        repo = (TournamentRepository) Proxy.newProxyInstance(
                TournamentRepository.class.getClassLoader(),
                new Class<?>[]{TournamentRepository.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("findByStatusInOrderByStartsAtAsc".equals(name)) {
                        @SuppressWarnings("unchecked")
                        List<String> statuses = (List<String>) args[0];
                        return store.stream().filter(t -> statuses.contains(t.getStatus())).toList();
                    }
                    if ("findByStatus".equals(name)) {
                        String status = (String) args[0];
                        return store.stream().filter(t -> status.equals(t.getStatus())).toList();
                    }
                    if ("findByTournamentId".equals(name)) {
                        String id = (String) args[0];
                        return store.stream().filter(t -> id.equals(t.getTournamentId())).findFirst();
                    }
                    if ("save".equals(name)) {
                        TournamentDocument doc = (TournamentDocument) args[0];
                        if (!store.contains(doc)) {
                            store.add(doc);
                        }
                        return doc;
                    }
                    return null;
                }
        );

        notificationService = new PlayerNotificationService(null);
        service = new TournamentService(repo, tableManager, null, null);
        service.setNotificationService(notificationService);
    }

    @AfterEach
    void tearDown() {
        tableManager.shutdown();
    }

    private static TournamentDocument makeTournament(String id, String variant, String status) {
        TournamentDocument t = new TournamentDocument();
        t.setTournamentId(id);
        t.setTitle("Test " + variant);
        t.setVariant(variant);
        t.setStatus(status);
        t.setMinPlayers(2);
        t.setMaxPlayers(6);
        t.setFixedPrizeRs(500.0);
        return t;
    }

    @Test
    @DisplayName("listPublicTournaments filters by variant when specified")
    void listFiltersByVariant() {
        TournamentDocument pts = makeTournament("TRN-PTS", "POINTS_13", "REGISTERING");
        TournamentDocument dls = makeTournament("TRN-DLS", "DEALS_3", "REGISTERING");
        TournamentDocument legacyNull = makeTournament("TRN-LEGACY", null, "REGISTERING");
        store.add(pts);
        store.add(dls);
        store.add(legacyNull);

        List<Map<String, Object>> onlyPoints = service.listPublicTournaments("P1", "POINTS_13");
        assertThat(onlyPoints).hasSize(1);
        assertThat(onlyPoints.get(0).get("tournamentId")).isEqualTo("TRN-PTS");

        List<Map<String, Object>> onlyDeals = service.listPublicTournaments("P1", "DEALS_3");
        assertThat(onlyDeals).hasSize(2);
        assertThat(onlyDeals).extracting(m -> m.get("tournamentId")).containsExactly("TRN-DLS", "TRN-LEGACY");

        List<Map<String, Object>> all = service.listPublicTournaments("P1", null);
        assertThat(all).hasSize(3);
    }

    @Test
    @DisplayName("POINTS_13 tournament uses single-deal rules and completes after 1 hand")
    void pointsTournamentCompletesInSingleDeal() {
        TournamentDocument t = makeTournament("TRN-PTS-1", "POINTS_13", "STARTING");
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));

        for (int i = 1; i <= 2; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("P" + i);
            reg.setDisplayName("Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("P" + i);
        }
        store.add(t);

        // Start Round 1
        service.tickTournaments();

        assertThat(t.getStatus()).isEqualTo("RUNNING");
        assertThat(t.getRounds()).hasSize(1);
        String tableId = t.getRounds().get(0).getTableIds().get(0);
        TableActor actor = tableManager.getTable(tableId).orElseThrow();
        assertThat(actor.getState().getRulesetId()).isEqualTo("POINTS_13");
        actor.processCommand(
                new StartGameCommand("start-1", actor.getState().getGameId(), "P1", Instant.now()),
                "start-1"
        );
        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.IN_PROGRESS);

        // One player drops -> single-deal Point Rummy hand ends immediately and sets tournamentWinnerId
        String loserId = actor.getState().getTurnState().getCurrentPlayerId();
        String expectedWinnerId = loserId.equals("P1") ? "P2" : "P1";
        actor.processCommand(
                new DropCommand("drop-1", actor.getState().getGameId(), loserId, Instant.now()),
                "drop-1"
        );

        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.COMPLETED);
        assertThat(actor.getTournamentWinnerId()).isEqualTo(expectedWinnerId);

        // Next tick finalizes tournament immediately (no 2nd/3rd deal)
        service.tickTournaments();

        assertThat(t.getStatus()).isEqualTo("COMPLETED");
        assertThat(t.getFinalRankings()).hasSize(2);
        assertThat(t.getFinalRankings().get(0).getRank()).isEqualTo(1);
        assertThat(t.getFinalRankings().get(0).getPlayerId()).isEqualTo(expectedWinnerId);
        assertThat(t.getFinalRankings().get(0).getPrizeRs()).isEqualTo(500.0);
        assertThat(t.getFinalRankings().get(1).getRank()).isEqualTo(2);
        assertThat(t.getFinalRankings().get(1).getPlayerId()).isEqualTo(loserId);
        assertThat(t.getFinalRankings().get(1).getPrizeRs()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("12-player POINTS_13 tournament advances Round 1 winners + lowest-penalty wildcards to Round 2 Final")
    void multiRoundPointsTournamentAdvancesAndFinalizes() {
        TournamentDocument t = makeTournament("TRN-PTS-12", "POINTS_13", "STARTING");
        t.setMinPlayers(6);
        t.setMaxPlayers(12);
        t.setFixedPrizeRs(1000.0);
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));

        for (int i = 1; i <= 12; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("P" + i);
            reg.setDisplayName("Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("P" + i);
        }
        store.add(t);

        // Start Round 1 (12 players -> 2 tables of 6)
        service.tickTournaments();
        assertThat(t.getStatus()).isEqualTo("RUNNING");
        assertThat(t.getRounds()).hasSize(1);
        assertThat(t.getRounds().get(0).getTableIds()).hasSize(2);

        for (String tid : t.getRounds().get(0).getTableIds()) {
            TableActor actor = tableManager.getTable(tid).orElseThrow();
            assertThat(actor.getState().getRulesetId()).isEqualTo("POINTS_13");
            String firstPlayer = actor.getState().getPlayers().get(0).getPlayerId();
            actor.processCommand(new StartGameCommand("s-" + tid, actor.getState().getGameId(), firstPlayer, Instant.now()), "s-" + tid);
            int guard = 0;
            while (actor.getState().getStatus() == GameStatus.IN_PROGRESS && guard++ < 10) {
                String curr = actor.getState().getTurnState().getCurrentPlayerId();
                actor.processCommand(new DropCommand("d-" + tid + "-" + guard, actor.getState().getGameId(), curr, Instant.now()), "d-" + tid + "-" + guard);
            }
            assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.COMPLETED);
            assertThat(actor.getTournamentWinnerId()).isNotBlank();
        }

        // Round 1 completes -> pauses for admin scheduling instead of auto-starting Round 2 immediately
        service.tickTournaments();
        assertThat(t.getStatus()).isEqualTo("RUNNING");
        assertThat(t.getRounds()).hasSize(1);
        assertThat(t.getRounds().get(0).getStatus()).isEqualTo("DONE");
        assertThat(t.getRounds().get(0).getQualifiedPlayerIds()).hasSize(6);
        assertThat(t.isAwaitingNextRoundSchedule()).isTrue();
        assertThat(t.getPendingRoundNumber()).isEqualTo(2);

        // Schedule Round 2 now -> only eligible players are notified, then tick launches Round 2
        service.scheduleNextRound("TRN-PTS-12", Instant.now().minusSeconds(1), "admin-1");
        service.tickTournaments();
        assertThat(t.getRounds()).hasSize(2);
        assertThat(t.isAwaitingNextRoundSchedule()).isFalse();
        assertThat(t.getRounds().get(1).getTableIds()).hasSize(1);

        String finalTableId = t.getRounds().get(1).getTableIds().get(0);
        TableActor finalActor = tableManager.getTable(finalTableId).orElseThrow();
        String finalFirst = finalActor.getState().getPlayers().get(0).getPlayerId();
        finalActor.processCommand(new StartGameCommand("s-final", finalActor.getState().getGameId(), finalFirst, Instant.now()), "s-final");
        int guard = 0;
        while (finalActor.getState().getStatus() == GameStatus.IN_PROGRESS && guard++ < 10) {
            String curr = finalActor.getState().getTurnState().getCurrentPlayerId();
            finalActor.processCommand(new DropCommand("d-final-" + guard, finalActor.getState().getGameId(), curr, Instant.now()), "d-final-" + guard);
        }

        // Finalize tournament
        service.tickTournaments();
        assertThat(t.getStatus()).isEqualTo("COMPLETED");
        assertThat(t.getFinalRankings()).hasSize(6);
        assertThat(t.getFinalRankings().get(0).getPlayerId()).isEqualTo(finalActor.getTournamentWinnerId());
        assertThat(t.getFinalRankings().get(0).getPrizeRs()).isEqualTo(1000.0);
    }

    @Test
    @DisplayName("listMyTournaments returns registered tournaments beyond 7-day cutoff and filters by variant CSV")
    void listMyTournamentsIncludesOldCompletedAndFiltersVariants() {
        TournamentDocument oldPts = makeTournament("TRN-OLD-PTS", "POINTS_13", "COMPLETED");
        oldPts.setStartsAt(Instant.now().minusSeconds(30L * 24 * 3600));
        TournamentDocument.Registration r1 = new TournamentDocument.Registration();
        r1.setPlayerId("P1");
        r1.setDisplayName("Player One");
        oldPts.getRegistrations().add(r1);
        oldPts.setFinalRankings(List.of(new TournamentDocument.FinalRanking(1, "P1", "Player One", 500.0)));

        TournamentDocument dls = makeTournament("TRN-DLS", "DEALS_3", "CANCELLED");
        dls.setStartsAt(Instant.now().minusSeconds(60));
        TournamentDocument.Registration r2 = new TournamentDocument.Registration();
        r2.setPlayerId("P1");
        r2.setDisplayName("Player One");
        dls.getRegistrations().add(r2);

        TournamentDocument otherPlayerPts = makeTournament("TRN-OTHER", "POINTS_13", "COMPLETED");
        TournamentDocument.Registration rOther = new TournamentDocument.Registration();
        rOther.setPlayerId("P2");
        rOther.setDisplayName("Other");
        otherPlayerPts.getRegistrations().add(rOther);

        store.add(oldPts);
        store.add(dls);
        store.add(otherPlayerPts);

        List<Map<String, Object>> ptsOnly = service.listMyTournaments("P1", "POINTS_13");
        assertThat(ptsOnly).hasSize(1);
        assertThat(ptsOnly.get(0).get("tournamentId")).isEqualTo("TRN-OLD-PTS");
        assertThat(ptsOnly.get(0).get("myRank")).isEqualTo(1);
        assertThat(ptsOnly.get(0).get("myPrizeRs")).isEqualTo(500.0);

        List<Map<String, Object>> allMine = service.listMyTournaments("P1", null);
        assertThat(allMine).hasSize(2);
        assertThat(allMine.get(0).get("tournamentId")).isEqualTo("TRN-DLS");
        assertThat(allMine.get(1).get("tournamentId")).isEqualTo("TRN-OLD-PTS");
    }

    @Test
    @DisplayName("TournamentController checkIn and byTable enforce VariantAccessPolicy")
    void controllerCheckInAndByTableEnforceVariantPolicy() {
        TournamentDocument t = makeTournament("TRN-PTS-CHK", "POINTS_13", "STARTING");
        t.setCheckInEndsAt(Instant.now().plusSeconds(120));
        TournamentDocument.Registration reg = new TournamentDocument.Registration();
        reg.setPlayerId("P1");
        reg.setDisplayName("Player One");
        t.getRegistrations().add(reg);
        store.add(t);

        VariantAccessPolicy policy = new VariantAccessPolicy(
                "https://points.example.com=POINTS_13;https://deals.example.com=DEALS_RUMMY,DEALS_2,DEALS_3",
                ""
        );
        TournamentController controller = new TournamentController(service, policy);

        MockHttpServletRequest dealsReq = new MockHttpServletRequest();
        dealsReq.setAttribute(AuthenticatedPlayer.REQUEST_ATTRIBUTE, "P1");
        dealsReq.addHeader("Origin", "https://deals.example.com");

        ResponseEntity<?> deniedCheckIn = controller.checkIn(dealsReq, "TRN-PTS-CHK", Map.of());
        assertThat(deniedCheckIn.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<?> deniedByTable = controller.byTable(dealsReq, "TBL_TRN_TRN-PTS-CHK_R1_1", "P1");
        assertThat(deniedByTable.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        MockHttpServletRequest pointsReq = new MockHttpServletRequest();
        pointsReq.setAttribute(AuthenticatedPlayer.REQUEST_ATTRIBUTE, "P1");
        pointsReq.addHeader("Origin", "https://points.example.com");

        ResponseEntity<?> allowedCheckIn = controller.checkIn(pointsReq, "TRN-PTS-CHK", Map.of());
        assertThat(allowedCheckIn.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<?> allowedByTable = controller.byTable(pointsReq, "TBL_TRN_TRN-PTS-CHK_R1_1", "P1");
        assertThat(allowedByTable.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("Check-in with fewer than 2 players cancels the tournament and refunds entry fees")
    void fewerThanTwoCheckInsCancelsAndRefunds() {
        WalletService wallet = new WalletService();
        wallet.credit("P1", BigDecimal.valueOf(100), "DEPOSIT", "DEP_CHK1", null, "seed", null);
        wallet.credit("P2", BigDecimal.valueOf(100), "DEPOSIT", "DEP_CHK2", null, "seed", null);

        TournamentService walletServiceTrn = new TournamentService(repo, tableManager, null, wallet);

        TournamentDocument t = makeTournament("TRN-LOW-CHK", "POINTS_13", "REGISTERING");
        t.setEntryFeeRs(100.0);
        t.setMinPlayers(2);
        t.setRegistrationStartsAt(Instant.now().minusSeconds(60));
        t.setRegistrationEndsAt(Instant.now().plusSeconds(60));
        t.setStartsAt(Instant.now().minusSeconds(30));
        store.add(t);

        walletServiceTrn.registerPlayer("TRN-LOW-CHK", "P1", "Player 1", "DEFAULT");
        walletServiceTrn.registerPlayer("TRN-LOW-CHK", "P2", "Player 2", "DEFAULT");
        t.setStatus("STARTING");
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));
        t.getCheckedInPlayerIds().add("P1"); // Only 1 checked in

        walletServiceTrn.tickTournaments();

        assertThat(t.getStatus()).isEqualTo("CANCELLED");
        assertThat(t.getCancelledReason()).contains("Fewer than 2");
        assertThat(t.getRegistrations()).allMatch(TournamentDocument.Registration::isRefunded);
        assertThat(wallet.getOrCreateWallet("P1").getBalance()).isEqualByComparingTo("100");
        assertThat(wallet.getOrCreateWallet("P2").getBalance()).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("Multi-rank PrizeTier payouts credit withdrawable winningsBalance and retry on transient failure")
    void multiRankPrizeTiersAndRetry() {
        // Fail winner's credit in both finalizeTournament and immediate processPendingPrizePayouts() scan of tick 1
        AtomicInteger winnerCreditFailures = new AtomicInteger(2);
        final String[] failingWinnerRef = new String[1];
        WalletService flakyWallet = new WalletService() {
            @Override
            public com.rummy.gameservice.persistence.document.WalletTransactionDocument credit(
                    String playerId, BigDecimal amount, String type, String idempotencyKey,
                    String gameId, String description, Map<String, Object> meta) {
                if ("TOURNAMENT_PRIZE".equals(type)
                        && playerId.equals(failingWinnerRef[0])
                        && winnerCreditFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new IllegalStateException("temporary wallet glitch");
                }
                return super.credit(playerId, amount, type, idempotencyKey, gameId, description, meta);
            }
        };
        TournamentService trn = new TournamentService(repo, tableManager, null, flakyWallet);

        TournamentDocument t = makeTournament("TRN-TIERS", "POINTS_13", "STARTING");
        t.setMinPlayers(2);
        t.setMaxPlayers(6);
        t.setFixedPrizeRs(1000.0);
        t.setPrizes(List.of(
                new TournamentDocument.PrizeTier(1, 50.0),
                new TournamentDocument.PrizeTier(2, 30.0),
                new TournamentDocument.PrizeTier(3, 20.0)
        ));
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));
        for (int i = 1; i <= 3; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("P" + i);
            reg.setDisplayName("Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("P" + i);
        }
        store.add(t);

        trn.tickTournaments();
        String tableId = t.getRounds().get(0).getTableIds().get(0);
        TableActor actor = tableManager.getTable(tableId).orElseThrow();
        actor.processCommand(new StartGameCommand("s-tier", actor.getState().getGameId(), "P1", Instant.now()), "s-tier");

        // Drop P2 (20 pts) and P3 (20 pts on separate turns? Drop P2 first drop 20, then force P3 score 40 on turn or drop)
        String first = actor.getState().getTurnState().getCurrentPlayerId();
        actor.processCommand(new DropCommand("d-t1", actor.getState().getGameId(), first, Instant.now()), "d-t1");
        String second = actor.getState().getTurnState().getCurrentPlayerId();
        // Give second player higher penalty so rank 2 != rank 3
        actor.processCommand(new DropCommand("d-t2", actor.getState().getGameId(), second, Instant.now(), true), "d-t2");
        actor.getState().requirePlayer(second).setScore(60);

        // Manually ensure distinct scores for rank 2 and rank 3 before finalize
        String winner = actor.getTournamentWinnerId();
        assertThat(winner).isNotNull();
        failingWinnerRef[0] = winner;

        trn.tickTournaments();

        assertThat(t.getStatus()).isEqualTo("COMPLETED");
        TournamentDocument.FinalRanking r1 = t.getFinalRankings().get(0);
        assertThat(r1.getPrizeRs()).isEqualTo(500.0);
        assertThat(r1.isPrizeCredited()).isFalse(); // Tick 1 failed
        assertThat(t.getFinalRankings().get(1).getPrizeRs()).isEqualTo(300.0);
        assertThat(t.getFinalRankings().get(2).getPrizeRs()).isEqualTo(200.0);

        // Next tick retries pending prize payout idempotently
        trn.tickTournaments();
        assertThat(r1.isPrizeCredited()).isTrue();
        assertThat(flakyWallet.getOrCreateWallet(r1.getPlayerId()).getWinningsBalance())
                .isEqualByComparingTo("500");
        BigDecimal rank2Plus3 = t.getFinalRankings().stream()
                .filter(fr -> fr.getRank() >= 2)
                .map(fr -> flakyWallet.getOrCreateWallet(fr.getPlayerId()).getWinningsBalance())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(rank2Plus3).isEqualByComparingTo("500");
    }

    @Test
    @DisplayName("Captured table outcome in RoundRecord survives table eviction before round completes")
    void capturedRoundOutcomeSurvivesTableEviction() {
        TournamentDocument t = makeTournament("TRN-EVICT", "POINTS_13", "STARTING");
        t.setMinPlayers(6);
        t.setMaxPlayers(12);
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));
        for (int i = 1; i <= 12; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("P" + i);
            reg.setDisplayName("Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("P" + i);
        }
        store.add(t);

        service.tickTournaments();
        List<String> round1Tables = t.getRounds().get(0).getTableIds();
        assertThat(round1Tables).hasSize(2);

        // Finish only Table 1 first
        TableActor t1 = tableManager.getTable(round1Tables.get(0)).orElseThrow();
        t1.processCommand(new StartGameCommand("s1", t1.getState().getGameId(), t1.getState().getPlayers().get(0).getPlayerId(), Instant.now()), "s1");
        int guard = 0;
        while (t1.getState().getStatus() == GameStatus.IN_PROGRESS && guard++ < 10) {
            t1.processCommand(new DropCommand("d1-" + guard, t1.getState().getGameId(), t1.getState().getTurnState().getCurrentPlayerId(), Instant.now()), "d1-" + guard);
        }
        String table1Winner = t1.getTournamentWinnerId();
        assertThat(table1Winner).isNotBlank();

        // Tick saves Table 1 outcome in TournamentDocument even though Table 2 is still running
        service.tickTournaments();
        assertThat(t.getStatus()).isEqualTo("RUNNING");
        assertThat(t.getRounds().get(0).getTableOutcomes()).containsKey(round1Tables.get(0));

        // Evict Table 1 from memory cleanly before Table 2 finishes
        tableManager.removeTable(round1Tables.get(0));
        assertThat(tableManager.getTable(round1Tables.get(0))).isEmpty();

        // Now finish Table 2
        TableActor t2 = tableManager.getTable(round1Tables.get(1)).orElseThrow();
        t2.processCommand(new StartGameCommand("s2", t2.getState().getGameId(), t2.getState().getPlayers().get(0).getPlayerId(), Instant.now()), "s2");
        guard = 0;
        while (t2.getState().getStatus() == GameStatus.IN_PROGRESS && guard++ < 10) {
            t2.processCommand(new DropCommand("d2-" + guard, t2.getState().getGameId(), t2.getState().getTurnState().getCurrentPlayerId(), Instant.now()), "d2-" + guard);
        }
        String table2Winner = t2.getTournamentWinnerId();

        service.tickTournaments();
        assertThat(t.getRounds()).hasSize(1);
        assertThat(t.getRounds().get(0).getStatus()).isEqualTo("DONE");
        assertThat(t.getRounds().get(0).getQualifiedPlayerIds()).contains(table1Winner, table2Winner);
        assertThat(t.isAwaitingNextRoundSchedule()).isTrue();

        service.scheduleNextRound("TRN-EVICT", Instant.now().minusSeconds(1), "admin-1");
        service.tickTournaments();
        assertThat(t.getRounds()).hasSize(2);
        assertThat(t.getRounds().get(0).getQualifiedPlayerIds()).contains(table1Winner, table2Winner);
    }

    @Test
    @DisplayName("Deals tournament splits top prize equally when finalists remain tied on chips after tie-breakers")
    void dealsTournamentSplitsTopPrizeOnUnbreakableTie() {
        WalletService wallet = new WalletService();
        TournamentService trn = new TournamentService(repo, tableManager, null, wallet);

        TournamentDocument t = makeTournament("TRN-DEALS-TIE", "DEALS_2", "STARTING");
        t.setMinPlayers(2);
        t.setMaxPlayers(2);
        t.setFixedPrizeRs(500.0);
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));
        for (int i = 1; i <= 2; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("P" + i);
            reg.setDisplayName("Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("P" + i);
        }
        store.add(t);

        trn.tickTournaments();
        String finalTableId = t.getRounds().get(0).getTableIds().get(0);
        TableActor actor = tableManager.getTable(finalTableId).orElseThrow();
        actor.processCommand(new StartGameCommand("sdt1", actor.getState().getGameId(), "P1", Instant.now()), "sdt1");

        // Deal 1: P2 auto-drops (40 pts) -> P1=200, P2=120
        com.rummy.gameservice.actor.TurnTestSupport.autoDropByTimeouts(actor, "P2");
        for (int deal = 2; deal <= 2 + com.rummy.gameservice.actor.TurnTestSupport.MAX_TIE_BREAKER_DEALS; deal++) {
            com.rummy.gameservice.actor.TurnTestSupport.startNextDeal(actor);
            actor.getState().requirePlayer("P1").setChipBalance(140);
            actor.getState().requirePlayer("P2").setChipBalance(220);
            com.rummy.gameservice.actor.TurnTestSupport.autoDropByTimeouts(actor, "P2");
        }
        assertThat(actor.getTiedWinnerIds()).containsExactlyInAnyOrder("P1", "P2");

        trn.tickTournaments();
        assertThat(t.getStatus()).isEqualTo("COMPLETED");
        assertThat(t.getFinalRankings()).hasSize(2);
        assertThat(t.getFinalRankings()).allSatisfy(fr -> assertThat(fr.getPrizeRs()).isEqualTo(250.0));
        assertThat(wallet.getOrCreateWallet("P1").getWinningsBalance()).isEqualByComparingTo("250");
        assertThat(wallet.getOrCreateWallet("P2").getWinningsBalance()).isEqualByComparingTo("250");
    }

    private static void waitUntil(BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertThat(cond.getAsBoolean()).isTrue();
    }

    private static void finishPointsTableWithWinnerDrop(TableActor actor) {
        String firstPlayer = actor.getState().getPlayers().get(0).getPlayerId();
        actor.processCommand(
                new StartGameCommand("s-" + actor.getTableId(), actor.getState().getGameId(), firstPlayer, Instant.now()),
                "s-" + actor.getTableId());
        int guard = 0;
        while (actor.getState().getStatus() == GameStatus.IN_PROGRESS && guard++ < 12) {
            String curr = actor.getState().getTurnState().getCurrentPlayerId();
            actor.processCommand(
                    new DropCommand("d-" + actor.getTableId() + "-" + guard, actor.getState().getGameId(), curr, Instant.now()),
                    "d-" + actor.getTableId() + "-" + guard);
        }
    }

    private static void finishDealsTableAllDeals(TableActor actor, int scheduledDeals) {
        String firstPlayer = actor.getState().getPlayers().get(0).getPlayerId();
        actor.processCommand(
                new StartGameCommand("s-" + actor.getTableId(), actor.getState().getGameId(), firstPlayer, Instant.now()),
                "s-" + actor.getTableId());
        int guard = 0;
        while (actor.getTournamentWinnerId() == null && guard++ < scheduledDeals + 8) {
            if (actor.getState().getStatus() == GameStatus.COMPLETED) {
                TurnTestSupport.startNextDeal(actor);
                continue;
            }
            while (actor.getState().getStatus() == GameStatus.IN_PROGRESS) {
                String curr = actor.getState().getTurnState().getCurrentPlayerId();
                actor.processCommand(
                        new DropCommand("d-" + actor.getTableId() + "-g" + guard + "-" + curr,
                                actor.getState().getGameId(), curr, Instant.now()),
                        "drop");
            }
        }
    }

    @Test
    @DisplayName("4-round POINTS_13 tournament (R1->R2->R3->R4) pauses after each round, notifies only eligible players when admin schedules, and completes Final")
    void fourRoundPointsTournamentAutoAdvancesWithoutManualTicks() throws InterruptedException {
        WalletService wallet = new WalletService();
        PlayerNotificationService notifs = new PlayerNotificationService(null);
        TournamentService trn = new TournamentService(repo, tableManager, null, wallet);
        trn.setNotificationService(notifs);

        // 252 players -> R1: 42 tables -> R2: 7 tables (42) -> R3: 2 tables (12) -> R4 Final: 1 table (6)
        TournamentDocument t = makeTournament("TRN-PTS-252", "POINTS_13", "STARTING");
        t.setMinPlayers(252);
        t.setMaxPlayers(252);
        t.setFixedPrizeRs(5000.0);
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));
        for (int i = 1; i <= 252; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("P" + i);
            reg.setDisplayName("Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("P" + i);
        }
        store.add(t);

        trn.tickTournaments();
        assertThat(t.getStatus()).isEqualTo("RUNNING");
        int[] expectedTables = {42, 7, 2, 1};

        for (int roundIdx = 0; roundIdx < expectedTables.length; roundIdx++) {
            int roundNum = roundIdx + 1;
            assertThat(t.getRounds()).hasSize(roundNum);
            TournamentDocument.RoundRecord rr = t.getRounds().get(roundIdx);
            assertThat(rr.getTableIds()).hasSize(expectedTables[roundIdx]);

            // Finish all tables except the last one
            for (int i = 0; i < rr.getTableIds().size() - 1; i++) {
                TableActor actor = tableManager.getTable(rr.getTableIds().get(i)).orElseThrow();
                finishPointsTableWithWinnerDrop(actor);
                assertThat(actor.getTournamentWinnerId()).isNotBlank();
            }

            // While last table is still running in multi-table rounds, lobby hides finished tableId and flags waiting
            String firstTblId = rr.getTableIds().get(0);
            String firstWinnerId = tableManager.getTable(firstTblId).orElseThrow().getTournamentWinnerId();
            if (rr.getTableIds().size() > 1) {
                Map<String, Object> lobbyItem = trn.listPublicTournaments(firstWinnerId, "POINTS_13").get(0);
                assertThat(lobbyItem.get("assignedTableId")).isNull();
                assertThat(lobbyItem.get("waitingForNextRound")).isEqualTo(true);
            }

            // Finish final table of this round -> immediate callback captures round outcome
            TableActor lastActor = tableManager.getTable(rr.getTableIds().get(rr.getTableIds().size() - 1)).orElseThrow();
            finishPointsTableWithWinnerDrop(lastActor);

            if (roundNum < expectedTables.length) {
                // Non-final round MUST pause awaiting admin schedule (next round does NOT start immediately)
                waitUntil(() -> "DONE".equals(rr.getStatus()) && t.isAwaitingNextRoundSchedule(), 3000);
                assertThat(t.getRounds()).hasSize(roundNum);
                assertThat(t.getPendingRoundNumber()).isEqualTo(roundNum + 1);
                assertThat(rr.getQualifiedPlayerIds()).contains(firstWinnerId);
                assertThat(notifs.listForPlayer(firstWinnerId)).hasSize(roundNum - 1);

                String nonQualId = rr.getTableOutcomes().get(firstTblId).getPlayers().stream()
                        .map(TournamentDocument.TablePlayerResult::getPlayerId)
                        .filter(pid -> !rr.getQualifiedPlayerIds().contains(pid))
                        .findFirst()
                        .orElseThrow();

                Map<String, Object> winStatus = trn.getTournamentStatusByTable(firstTblId, firstWinnerId);
                assertThat(winStatus.get("roundDone")).isEqualTo(true);
                assertThat(winStatus.get("qualified")).isEqualTo(true);
                assertThat(winStatus.get("awaitingNextRoundSchedule")).isEqualTo(true);
                assertThat(winStatus.get("nextTableId")).isNull();

                Map<String, Object> loseStatus = trn.getTournamentStatusByTable(firstTblId, nonQualId);
                assertThat(loseStatus.get("roundDone")).isEqualTo(true);
                assertThat(loseStatus.get("qualified")).isEqualTo(false);
                assertThat(loseStatus.get("awaitingNextRoundSchedule")).isEqualTo(true);

                // Scheduling for future notifies eligible players ONLY, and keeps next round paused until time arrives
                Instant futureTime = Instant.now().plusSeconds(120);
                trn.scheduleNextRound("TRN-PTS-252", futureTime, "admin-1");
                trn.tickTournaments();
                assertThat(t.getRounds()).hasSize(roundNum);
                assertThat(notifs.listForPlayer(firstWinnerId)).hasSize(roundNum);
                assertThat(notifs.listForPlayer(nonQualId).stream()
                        .filter(n -> Integer.valueOf(roundNum + 1).equals(n.getRoundNumber()))
                        .toList()).isEmpty();

                Map<String, Object> lobbyScheduled = trn.listPublicTournaments(firstWinnerId, "POINTS_13").get(0);
                assertThat(lobbyScheduled.get("eligibleForNextRound")).isEqualTo(true);
                assertThat(lobbyScheduled.get("nextRoundScheduledAt")).isEqualTo(futureTime);

                Map<String, Object> lobbyEliminated = trn.listPublicTournaments(nonQualId, "POINTS_13").get(0);
                assertThat(lobbyEliminated.get("eliminated")).isEqualTo(true);
                assertThat(lobbyEliminated.get("eligibleForNextRound")).isEqualTo(false);

                // Admin sets scheduled time <= now -> tick launches next round
                trn.scheduleNextRound("TRN-PTS-252", Instant.now().minusSeconds(1), "admin-1");
                trn.tickTournaments();
                assertThat(t.getRounds()).hasSize(roundNum + 1);
                assertThat(t.isAwaitingNextRoundSchedule()).isFalse();

                Map<String, Object> byTblAfterStart = trn.getTournamentStatusByTable(firstTblId, firstWinnerId);
                String nextTableId = (String) byTblAfterStart.get("nextTableId");
                assertThat(nextTableId).startsWith("TBL_TRN_TRN-PTS-252_R" + (roundNum + 1) + "_");
            } else {
                waitUntil(() -> "COMPLETED".equals(t.getStatus()), 3000);
            }
        }

        assertThat(t.getStatus()).isEqualTo("COMPLETED");
        assertThat(t.getRounds()).hasSize(4);
        assertThat(t.getFinalRankings()).hasSize(6);
        String champId = t.getFinalRankings().get(0).getPlayerId();
        assertThat(wallet.getOrCreateWallet(champId).getWinningsBalance()).isEqualByComparingTo("5000");

        // Verify notification REST controller for champion
        PlayerNotificationController notifCtrl = new PlayerNotificationController(notifs);
        MockHttpServletRequest req = new MockHttpServletRequest();
        ResponseEntity<Map<String, Object>> listed = notifCtrl.listNotifications(req, champId);
        assertThat(listed.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<PlayerNotificationDocument> items = (List<PlayerNotificationDocument>) listed.getBody().get("notifications");
        assertThat(items).hasSize(3); // R2, R3, R4 scheduled notifications
        assertThat(listed.getBody().get("unreadCount")).isEqualTo(3L);
        notifCtrl.markRead(req, items.get(0).getId(), Map.of("playerId", champId));
        assertThat(notifs.countUnread(champId)).isEqualTo(2L);
        notifCtrl.markAllRead(req, Map.of("playerId", champId));
        assertThat(notifs.countUnread(champId)).isEqualTo(0L);
    }

    @Test
    @DisplayName("3-round DEALS_3 tournament pauses between rounds for admin schedule, notifies eligible only, and crowns winner")
    void threeRoundDealsTournamentAutoAdvancesThroughFinal() throws InterruptedException {
        WalletService wallet = new WalletService();
        PlayerNotificationService notifs = new PlayerNotificationService(null);
        TournamentService trn = new TournamentService(repo, tableManager, null, wallet);
        trn.setNotificationService(notifs);

        // 42 players -> R1: 7 tables -> R2: 2 tables (12) -> R3 Final: 1 table (6)
        TournamentDocument t = makeTournament("TRN-DLS-42", "DEALS_3", "STARTING");
        t.setMinPlayers(42);
        t.setMaxPlayers(42);
        t.setFixedPrizeRs(3000.0);
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));
        for (int i = 1; i <= 42; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("D" + i);
            reg.setDisplayName("Deals Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("D" + i);
        }
        store.add(t);

        trn.tickTournaments();
        int[] expectedTables = {7, 2, 1};
        for (int roundIdx = 0; roundIdx < expectedTables.length; roundIdx++) {
            int roundNum = roundIdx + 1;
            TournamentDocument.RoundRecord rr = t.getRounds().get(roundIdx);
            assertThat(rr.getTableIds()).hasSize(expectedTables[roundIdx]);

            for (String tid : rr.getTableIds()) {
                TableActor actor = tableManager.getTable(tid).orElseThrow();
                assertThat(actor.getState().getRulesetId()).isEqualTo("DEALS_3");
                assertThat(actor.getState().getDealNumber()).isEqualTo(1);
                finishDealsTableAllDeals(actor, 3);
                assertThat(actor.getTournamentWinnerId()).isNotBlank();
            }

            if (roundNum < expectedTables.length) {
                waitUntil(() -> "DONE".equals(rr.getStatus()) && t.isAwaitingNextRoundSchedule(), 3000);
                trn.scheduleNextRound("TRN-DLS-42", Instant.now().minusSeconds(1), "admin-1");
                trn.tickTournaments();
                assertThat(t.getRounds()).hasSize(roundNum + 1);
            } else {
                waitUntil(() -> "COMPLETED".equals(t.getStatus()), 3000);
            }
        }

        assertThat(t.getStatus()).isEqualTo("COMPLETED");
        assertThat(t.getRounds()).hasSize(3);
        String champId = t.getFinalRankings().get(0).getPlayerId();
        assertThat(wallet.getOrCreateWallet(champId).getWinningsBalance()).isEqualByComparingTo("3000");
    }

    @Test
    @DisplayName("Server auto-starts tournament Round 2 table when all humans join or grace expires, ignoring early client START_GAME")
    void serverAutoStartsRoundTablesAndHandlesWebSocketSwitch() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        TableRoutingRegistry routing = new TableRoutingRegistry(null, "node-1");
        PlayerSessionService sessions = new PlayerSessionService(routing, tableManager);
        GameWebSocketHandler wsHandler = new GameWebSocketHandler(
                tableManager, mapper, new RateLimitingService(100, 100.0), routing, sessions);

        TournamentService trn = new TournamentService(repo, tableManager, routing, null);
        trn.setRoundAutoStartGraceSeconds(2);

        TournamentDocument t = makeTournament("TRN-WS-R2", "POINTS_13", "STARTING");
        t.setMinPlayers(12);
        t.setMaxPlayers(12);
        t.setCheckInEndsAt(Instant.now().minusSeconds(5));
        for (int i = 1; i <= 12; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("W" + i);
            reg.setDisplayName("WS Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("W" + i);
        }
        store.add(t);

        trn.tickTournaments();
        for (String r1Tid : t.getRounds().get(0).getTableIds()) {
            finishPointsTableWithWinnerDrop(tableManager.getTable(r1Tid).orElseThrow());
        }
        waitUntil(() -> t.isAwaitingNextRoundSchedule(), 3000);
        trn.scheduleNextRound("TRN-WS-R2", Instant.now().minusSeconds(1), "admin-1");
        trn.tickTournaments();
        assertThat(t.getRounds()).hasSize(2);

        String r2TableId = t.getRounds().get(1).getTableIds().get(0);
        TableActor r2Actor = tableManager.getTable(r2TableId).orElseThrow();
        assertThat(r2Actor.isTournamentAutoStart()).isTrue();
        assertThat(r2Actor.getState().getStatus()).isEqualTo(GameStatus.WAITING_FOR_PLAYERS);

        // First human switches from R1 table -> R2 table and sends premature START_GAME -> must NOT start with 1/6 connected
        List<String> r2Players = t.getRounds().get(0).getQualifiedPlayerIds();
        String firstQual = r2Players.get(0);
        WebSocketSession s0 = mock(WebSocketSession.class);
        Map<String, Object> attrs0 = new HashMap<>();
        attrs0.put("playerId", firstQual);
        attrs0.put("tableId", t.getPlayerActiveTables().isEmpty() ? "" : t.getRounds().get(0).getTableIds().get(0));
        when(s0.getId()).thenReturn("sess-0");
        when(s0.isOpen()).thenReturn(true);
        when(s0.getAttributes()).thenReturn(attrs0);

        wsHandler.handleMessage(s0, new TextMessage(
                "{\"type\":\"JOIN_TABLE\",\"tableId\":\"" + r2TableId + "\",\"requestId\":\"j0\",\"payload\":{\"displayName\":\"First\"}}"));
        wsHandler.handleMessage(s0, new TextMessage(
                "{\"type\":\"START_GAME\",\"tableId\":\"" + r2TableId + "\",\"requestId\":\"premature\",\"payload\":{}}"));
        assertThat(r2Actor.getState().getStatus()).isEqualTo(GameStatus.WAITING_FOR_PLAYERS);

        // Connect remaining 5 qualified players -> server fast-starts Round 2 automatically
        for (int i = 1; i < r2Players.size(); i++) {
            String pid = r2Players.get(i);
            WebSocketSession si = mock(WebSocketSession.class);
            Map<String, Object> attrs = new HashMap<>();
            attrs.put("playerId", pid);
            when(si.getId()).thenReturn("sess-" + i);
            when(si.isOpen()).thenReturn(true);
            when(si.getAttributes()).thenReturn(attrs);
            wsHandler.handleMessage(si, new TextMessage(
                    "{\"type\":\"JOIN_TABLE\",\"tableId\":\"" + r2TableId + "\",\"requestId\":\"j" + i + "\",\"payload\":{\"displayName\":\"P" + i + "\"}}"));
        }

        waitUntil(() -> r2Actor.getState().getStatus() == GameStatus.IN_PROGRESS, 3000);

        // Offline fallback grace check: standalone tournament table with no open sockets still auto-starts after grace
        TableActor graceActor = tableManager.getOrCreateTable("TBL_TRN_GRACE_R1_1", com.rummy.engine.rules.RulesetRegistry.requireRuleset("POINTS_13"));
        String gid = graceActor.getState().getGameId();
        graceActor.processCommand(new com.rummy.engine.command.JoinCommand("g1", gid, "G1", "One", 0, false, Instant.now()), "g1");
        graceActor.processCommand(new com.rummy.engine.command.JoinCommand("g2", gid, "G2", "Two", 1, false, Instant.now()), "g2");
        graceActor.armTournamentStart(1);
        waitUntil(() -> graceActor.getState().getStatus() == GameStatus.IN_PROGRESS, 3500);
    }

    @Test
    @DisplayName("Cluster hostNodeId guard skips remote-owned rounds and Deals DB fallback resolves winner by chipBalance")
    void clusterHostGuardAndDealsDbFallbackResolveWinnerByChips() throws InterruptedException {
        // Part A: Node 2 must not cancel Node 1's running round while Node 1 is alive
        TableRoutingRegistry node2Routing = new TableRoutingRegistry(null, "node-2");
        ClusterNodeService cluster = mock(ClusterNodeService.class);
        when(cluster.isAlive("node-1")).thenReturn(true);

        TournamentService node2Service = new TournamentService(repo, tableManager, node2Routing, null);
        node2Service.setClusterNodes(cluster);

        TournamentDocument live = makeTournament("TRN-NODE1", "DEALS_3", "RUNNING");
        TournamentDocument.RoundRecord r1 = new TournamentDocument.RoundRecord();
        r1.setRoundNumber(1);
        r1.setStatus("RUNNING");
        r1.setHostNodeId("node-1");
        r1.setStartedAt(Instant.now().minusSeconds(180));
        r1.setTableIds(List.of("TBL_TRN_TRN-NODE1_R1_1", "TBL_TRN_TRN-NODE1_R1_2"));
        live.getRounds().add(r1);
        store.add(live);

        node2Service.tickTournaments();
        assertThat(live.getStatus()).isEqualTo("RUNNING");
        assertThat(live.getCancelledReason()).isNull();

        // Part B: Deals DB fallback picks overall chip leader even if another player won the last deal
        GameRepository gameRepo = mock(GameRepository.class);
        TournamentService dbFallbackService = new TournamentService(repo, tableManager, null, null);
        dbFallbackService.setGameRepository(gameRepo);

        List<GameDocument.PlayerSnapshot> snapshots = List.of(
                new GameDocument.PlayerSnapshot("D1", "Chip Leader", 0, 20, "ACTIVE", false, false, 360L),
                new GameDocument.PlayerSnapshot("D2", "Deal3 Winner", 1, 0, "ACTIVE", false, true, 120L)
        );

        TournamentDocument dbTrn = makeTournament("TRN-DB", "DEALS_3", "STARTING");
        dbTrn.setMinPlayers(12);
        dbTrn.setMaxPlayers(12);
        dbTrn.setCheckInEndsAt(Instant.now().minusSeconds(5));
        for (int i = 1; i <= 12; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("D" + i);
            reg.setDisplayName("D" + i);
            dbTrn.getRegistrations().add(reg);
            dbTrn.getCheckedInPlayerIds().add("D" + i);
        }
        store.add(dbTrn);

        // Simulate missing Table 1 outcome loaded from DB while Table 2 finishes normally
        dbFallbackService.tickTournaments();
        List<String> r1Tbls = dbTrn.getRounds().get(0).getTableIds();
        String realT1 = r1Tbls.get(0);
        when(gameRepo.findByTableId(realT1)).thenReturn(List.of(
                new GameDocument("G_D3", realT1, "DEALS_3", "COMPLETED", Instant.now().minusSeconds(60), Instant.now(),
                        "D2", null, snapshots, 10, 60)));
        tableManager.removeTable(realT1);
        finishDealsTableAllDeals(tableManager.getTable(r1Tbls.get(1)).orElseThrow(), 3);

        waitUntil(() -> "DONE".equals(dbTrn.getRounds().get(0).getStatus()) && dbTrn.isAwaitingNextRoundSchedule(), 3000);
        assertThat(dbTrn.getRounds().get(0).getTableOutcomes().get(realT1).getWinnerId()).isEqualTo("D1");
        assertThat(dbTrn.getRounds()).hasSize(1);
        dbFallbackService.scheduleNextRound("TRN-DB", Instant.now().minusSeconds(1), "admin-1");
        dbFallbackService.tickTournaments();
        assertThat(dbTrn.getRounds()).hasSize(2);
    }

    @Test
    @DisplayName("Simultaneous tournaments & 6,000-player 1,000-table round start and assign every player cleanly")
    void highScaleAndMultiTournamentCheckInTransition() {
        TableRoutingRegistry routing = new TableRoutingRegistry(null, "scale-node");
        TableManager scaleManager = new TableManager(
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),
                null,
                null,
                null,
                null,
                routing,
                100000,
                180,
                600);
        TournamentService scaleService = new TournamentService(repo, scaleManager, routing, null);
        scaleService.setRoundAutoStartGraceSeconds(300);

        // Two simultaneous STARTING tournaments expiring check-in together
        TournamentDocument tA = makeTournament("TRN-SIMUL-A", "POINTS_13", "STARTING");
        tA.setMinPlayers(6);
        tA.setMaxPlayers(6000);
        tA.setCheckInEndsAt(Instant.now().minusSeconds(1));
        for (int i = 1; i <= 6000; i++) {
            String pid = "SA_" + i;
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId(pid);
            reg.setDisplayName("Scale Player " + i);
            tA.getRegistrations().add(reg);
            tA.getCheckedInPlayerIds().add(pid);
        }

        TournamentDocument tB = makeTournament("TRN-SIMUL-B", "DEALS_3", "STARTING");
        tB.setMinPlayers(6);
        tB.setMaxPlayers(12);
        tB.setCheckInEndsAt(Instant.now().minusSeconds(1));
        for (int i = 1; i <= 12; i++) {
            String pid = "SB_" + i;
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId(pid);
            reg.setDisplayName("Simultaneous B " + i);
            tB.getRegistrations().add(reg);
            tB.getCheckedInPlayerIds().add(pid);
        }

        store.add(tA);
        store.add(tB);

        long startMs = System.currentTimeMillis();
        scaleService.tickTournaments();
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertThat(tA.getStatus()).isEqualTo("RUNNING");
        assertThat(tB.getStatus()).isEqualTo("RUNNING");
        assertThat(tA.getRounds()).hasSize(1);
        assertThat(tA.getRounds().get(0).getTableIds()).hasSize(1000);
        assertThat(tB.getRounds()).hasSize(1);
        assertThat(tB.getRounds().get(0).getTableIds()).hasSize(2);
        assertThat(elapsedMs).isLessThan(15_000L);

        // Every checked-in player across both simultaneous tournaments has an active live table & routing entry
        for (int i = 1; i <= 6000; i++) {
            String pid = "SA_" + i;
            assertThat(tA.getPlayerActiveTables().get(pid)).startsWith("TBL_TRN_TRN-SIMUL-A_R1_");
            assertThat(routing.getTableForPlayer(pid)).isPresent();
        }
        List<Map<String, Object>> publicViewB = scaleService.listPublicTournaments("SB_12", "DEALS_3");
        assertThat(publicViewB).hasSize(1);
        assertThat(publicViewB.get(0).get("assignedTableId")).asString().startsWith("TBL_TRN_TRN-SIMUL-B_R1_");

        scaleManager.shutdown();
    }
}
