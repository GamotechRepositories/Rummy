package com.rummy.gameservice.tournament;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rummy.engine.model.GameStatus;
import com.rummy.gameservice.actor.TableActor;
import com.rummy.gameservice.actor.TableManager;
import com.rummy.gameservice.handler.GameWebSocketHandler;
import com.rummy.gameservice.routing.TableRoutingRegistry;
import com.rummy.gameservice.security.RateLimitingService;
import com.rummy.gameservice.session.PlayerSessionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Tournament Start Coordination & Deal Sync")
class TournamentDealSyncTest {

    private TableManager tableManager;

    @AfterEach
    void tearDown() {
        if (tableManager != null) {
            tableManager.shutdown();
        }
    }

    @Test
    @DisplayName("Tournament waits for all seated players to open table WS, ignores premature START_GAME, and sends WAITING -> IN_PROGRESS to everyone")
    void waitsForAllPlayersBeforeDealingRound1() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        tableManager = new TableManager(mapper, null, null, null, null);
        List<TournamentDocument> store = new CopyOnWriteArrayList<>();

        TournamentRepository repo = (TournamentRepository) Proxy.newProxyInstance(
                TournamentRepository.class.getClassLoader(),
                new Class<?>[]{TournamentRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByStatusInOrderByStartsAtAsc" -> {
                        @SuppressWarnings("unchecked")
                        List<String> statuses = (List<String>) args[0];
                        yield store.stream().filter(t -> statuses.contains(t.getStatus())).toList();
                    }
                    case "findByStatus" -> {
                        String status = (String) args[0];
                        yield store.stream().filter(t -> status.equals(t.getStatus())).toList();
                    }
                    case "findByTournamentId" -> {
                        String id = (String) args[0];
                        yield store.stream().filter(t -> id.equals(t.getTournamentId())).findFirst();
                    }
                    case "save" -> {
                        TournamentDocument doc = (TournamentDocument) args[0];
                        if (!store.contains(doc)) {
                            store.add(doc);
                        }
                        yield doc;
                    }
                    default -> null;
                }
        );

        TableRoutingRegistry routing = new TableRoutingRegistry(null, "node-trn");
        PlayerSessionService sessions = new PlayerSessionService(routing, tableManager);
        GameWebSocketHandler wsHandler = new GameWebSocketHandler(
                tableManager, mapper, new RateLimitingService(100, 100.0), routing, sessions);
        TournamentService service = new TournamentService(repo, tableManager, routing, null);

        TournamentDocument t = new TournamentDocument();
        t.setTournamentId("TRN-SYNC-1");
        t.setTitle("Sync Test");
        t.setVariant("POINTS_13");
        t.setStatus("STARTING");
        t.setMinPlayers(3);
        t.setMaxPlayers(6);
        t.setFixedPrizeRs(500.0);
        t.setCheckInEndsAt(Instant.now().minusSeconds(3));
        for (int i = 1; i <= 3; i++) {
            TournamentDocument.Registration reg = new TournamentDocument.Registration();
            reg.setPlayerId("TP" + i);
            reg.setDisplayName("Tournament Player " + i);
            t.getRegistrations().add(reg);
            t.getCheckedInPlayerIds().add("TP" + i);
        }
        store.add(t);

        service.tickTournaments();
        assertThat(t.getStatus()).isEqualTo("RUNNING");
        assertThat(t.getRounds()).hasSize(1);

        String tableId = t.getRounds().get(0).getTableIds().get(0);
        TableActor actor = tableManager.getTable(tableId).orElseThrow();
        assertThat(actor.isTournamentAutoStart()).isTrue();
        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.WAITING_FOR_PLAYERS);

        List<String> p1Frames = new CopyOnWriteArrayList<>();
        List<String> p2Frames = new CopyOnWriteArrayList<>();
        List<String> p3Frames = new CopyOnWriteArrayList<>();
        WebSocketSession s1 = stubOpenSession("ws-tp1", p1Frames);
        WebSocketSession s2 = stubOpenSession("ws-tp2", p2Frames);
        WebSocketSession s3 = stubOpenSession("ws-tp3", p3Frames);

        // Players 1 and 2 connect and Player 1 sends client START_GAME after 500ms -> must still wait for Player 3
        wsHandler.handleMessage(s1, new TextMessage(
                "{\"type\":\"JOIN_TABLE\",\"tableId\":\"" + tableId + "\",\"requestId\":\"j1\",\"payload\":{\"playerId\":\"TP1\"}}"));
        wsHandler.handleMessage(s1, new TextMessage(
                "{\"type\":\"START_GAME\",\"tableId\":\"" + tableId + "\",\"requestId\":\"early\",\"payload\":{\"playerId\":\"TP1\"}}"));
        wsHandler.handleMessage(s2, new TextMessage(
                "{\"type\":\"JOIN_TABLE\",\"tableId\":\"" + tableId + "\",\"requestId\":\"j2\",\"payload\":{\"playerId\":\"TP2\"}}"));

        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.WAITING_FOR_PLAYERS);
        assertThat(p1Frames).anyMatch(f -> f.contains("\"WAITING_FOR_PLAYERS\""));
        assertThat(p2Frames).anyMatch(f -> f.contains("\"WAITING_FOR_PLAYERS\""));

        // Player 3 joins 400ms later -> receives WAITING_FOR_PLAYERS first, then all 3 auto-start together
        Thread.sleep(200);
        wsHandler.handleMessage(s3, new TextMessage(
                "{\"type\":\"JOIN_TABLE\",\"tableId\":\"" + tableId + "\",\"requestId\":\"j3\",\"payload\":{\"playerId\":\"TP3\"}}"));
        assertThat(p3Frames).anyMatch(f -> f.contains("\"WAITING_FOR_PLAYERS\""));

        long deadline = System.currentTimeMillis() + 3000;
        while (actor.getState().getStatus() != GameStatus.IN_PROGRESS && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.IN_PROGRESS);

        long viewDeadline = System.currentTimeMillis() + 1500;
        while (System.currentTimeMillis() < viewDeadline
                && (p1Frames.stream().noneMatch(f -> f.contains("\"IN_PROGRESS\""))
                || p2Frames.stream().noneMatch(f -> f.contains("\"IN_PROGRESS\""))
                || p3Frames.stream().noneMatch(f -> f.contains("\"IN_PROGRESS\"")))) {
            Thread.sleep(30);
        }
        assertThat(p1Frames).anyMatch(f -> f.contains("\"IN_PROGRESS\""));
        assertThat(p2Frames).anyMatch(f -> f.contains("\"IN_PROGRESS\""));
        assertThat(p3Frames).anyMatch(f -> f.contains("\"IN_PROGRESS\""));
    }

    private static WebSocketSession stubOpenSession(String id, List<String> capturedPayloads) {
        Map<String, Object> attrs = new ConcurrentHashMap<>();
        return (WebSocketSession) Proxy.newProxyInstance(
                TournamentDealSyncTest.class.getClassLoader(),
                new Class<?>[]{WebSocketSession.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "isOpen" -> true;
                    case "getAttributes" -> attrs;
                    case "sendMessage" -> {
                        if (args != null && args.length == 1 && args[0] instanceof TextMessage tm) {
                            capturedPayloads.add(tm.getPayload());
                        }
                        yield null;
                    }
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "StubWsSession(" + id + ")";
                    default -> null;
                }
        );
    }
}
