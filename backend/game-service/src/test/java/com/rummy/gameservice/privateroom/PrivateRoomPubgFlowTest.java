package com.rummy.gameservice.privateroom;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rummy.engine.command.StartGameCommand;
import com.rummy.engine.model.GameStatus;
import com.rummy.gameservice.actor.TableActor;
import com.rummy.gameservice.actor.TableManager;
import com.rummy.gameservice.actor.TurnTestSupport;
import com.rummy.gameservice.cluster.ClusterNodeService;
import com.rummy.gameservice.routing.TableRoutingRegistry;
import com.rummy.gameservice.wallet.InsufficientBalanceException;
import com.rummy.gameservice.wallet.StakeEscrowService;
import com.rummy.gameservice.wallet.TestFunding;
import com.rummy.gameservice.wallet.WalletService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PrivateRoom PUBG-style Multi-Match & Ready Lobby Flow")
class PrivateRoomPubgFlowTest {

    private final List<PrivateRoomDocument> store = new CopyOnWriteArrayList<>();
    private PrivateRoomRepository repo;
    private WalletService walletService;
    private StakeEscrowService escrows;
    private TableRoutingRegistry routing;
    private TableManager tableManager;
    private PrivateRoomService roomService;

    @BeforeEach
    void setUp() {
        store.clear();
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        walletService = new WalletService();
        TestFunding.fund(walletService, "HOST1", "GUEST1", "GUEST2");
        routing = new TableRoutingRegistry(null, "node-test");
        escrows = new StakeEscrowService(null, walletService, new ClusterNodeService(routing, null, 45));
        tableManager = new TableManager(mapper, null, null, null, walletService);
        tableManager.setEscrows(escrows);

        repo = (PrivateRoomRepository) Proxy.newProxyInstance(
                PrivateRoomRepository.class.getClassLoader(),
                new Class<?>[]{PrivateRoomRepository.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("findByRoomCode".equals(name)) {
                        String code = (String) args[0];
                        return store.stream().filter(d -> code.equals(d.getRoomCode())).findFirst();
                    }
                    if ("findByTableId".equals(name)) {
                        String tid = (String) args[0];
                        return store.stream().filter(d -> tid.equals(d.getTableId())).findFirst();
                    }
                    if ("findByStatusIn".equals(name)) {
                        @SuppressWarnings("unchecked")
                        List<String> statuses = (List<String>) args[0];
                        return store.stream().filter(d -> statuses.contains(d.getStatus())).toList();
                    }
                    if ("findByPlayersPlayerIdOrderByCreatedAtDesc".equals(name)) {
                        String pid = (String) args[0];
                        return store.stream()
                                .filter(d -> d.getPlayers().stream().anyMatch(p -> pid.equals(p.getPlayerId())))
                                .sorted((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()))
                                .toList();
                    }
                    if ("save".equals(name)) {
                        PrivateRoomDocument doc = (PrivateRoomDocument) args[0];
                        if (!store.contains(doc)) {
                            store.add(doc);
                        }
                        return doc;
                    }
                    return null;
                }
        );

        roomService = new PrivateRoomService(repo, tableManager, walletService, routing);
        roomService.setEscrows(escrows);
    }

    @AfterEach
    void tearDown() {
        tableManager.shutdown();
    }

    @Test
    @DisplayName("Free room: requires guest ready, resets to WAITING lobby after match finish, and plays Match 2")
    void freeRoomReturnsToLobbyAndPlaysSecondMatch() {
        Map<String, Object> created = roomService.createRoom("HOST1", "Host", "POINTS_13", 4, 0);
        String code = (String) ((Map<?, ?>) created.get("room")).get("roomCode");

        roomService.joinRoom(code, "GUEST1", "Guest One");

        // Guest starts NOT READY -> host cannot start yet
        assertThatThrownBy(() -> roomService.startRoom(code, "HOST1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Ready");

        // Guest readies up -> host starts Match 1
        roomService.setReady(code, "GUEST1", true);
        Map<String, Object> started1 = roomService.startRoom(code, "HOST1");
        String table1 = (String) started1.get("tableId");
        assertThat(table1).isEqualTo("TBL_PRV_" + code);

        TableActor actor1 = tableManager.getTable(table1).orElseThrow();
        actor1.processCommand(new StartGameCommand("s1", actor1.getState().getGameId(), "HOST1", Instant.now()), "start1");
        assertThat(actor1.getState().getStatus()).isEqualTo(GameStatus.IN_PROGRESS);

        // Complete Match 1 by dropping current turn player (or other player)
        String loser = actor1.getState().getTurnState().getCurrentPlayerId();
        String expectedWinner = loser.equals("HOST1") ? "GUEST1" : "HOST1";
        TurnTestSupport.dropOnTurn(actor1, "drop1", loser);
        assertThat(actor1.getState().getStatus()).isEqualTo(GameStatus.COMPLETED);

        // Sync / return to lobby transitions room back to WAITING for Match 2 and archives Match 1
        Map<String, Object> hostReturn = roomService.returnToLobby(code, "HOST1");
        @SuppressWarnings("unchecked")
        Map<String, Object> roomView = (Map<String, Object>) hostReturn.get("room");
        assertThat(roomView.get("status")).isEqualTo("WAITING");
        assertThat(roomView.get("matchNumber")).isEqualTo(2);
        assertThat(roomView.get("tableId")).isEqualTo("TBL_PRV_" + code + "_M2");
        assertThat(roomView.get("lastWinnerPlayerId")).isEqualTo(expectedWinner);

        // Archive doc preserves Match 1 as COMPLETED
        PrivateRoomDocument archived1 = repo.findByRoomCode(code + "#M1").orElseThrow();
        assertThat(archived1.getStatus()).isEqualTo("COMPLETED");
        assertThat(archived1.getTableId()).isEqualTo(table1);
        assertThat(archived1.getWinnerPlayerId()).isEqualTo(expectedWinner);

        // Guest returns and readies up for Match 2 -> Host starts Match 2
        roomService.returnToLobby(code, "GUEST1");
        assertThatThrownBy(() -> roomService.startRoom(code, "HOST1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Ready");

        roomService.setReady(code, "GUEST1", true);
        Map<String, Object> started2 = roomService.startRoom(code, "HOST1");
        String table2 = (String) started2.get("tableId");
        assertThat(table2).isEqualTo("TBL_PRV_" + code + "_M2");

        TableActor actor2 = tableManager.getTable(table2).orElseThrow();
        actor2.processCommand(new StartGameCommand("s2", actor2.getState().getGameId(), "HOST1", Instant.now()), "start2");
        assertThat(actor2.getState().getStatus()).isEqualTo(GameStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Paid room: Match 1 settles & archives, Match 2 debits fresh stakes on Ready and Host Start")
    void paidRoomSettlesMatch1AndEscrowsMatch2OnReadyAndStart() {
        Map<String, Object> created = roomService.createRoom("HOST1", "Host", "POINTS_13", 2, 20);
        String code = (String) ((Map<?, ?>) created.get("room")).get("roomCode");
        roomService.joinRoom(code, "GUEST1", "Guest One");

        // Match 1 entry debited: 1000 - 20 = 980 each
        assertThat(walletService.getOrCreateWallet("HOST1").getBalance()).isEqualByComparingTo("980");
        assertThat(walletService.getOrCreateWallet("GUEST1").getBalance()).isEqualByComparingTo("980");

        roomService.setReady(code, "GUEST1", true);
        String table1 = (String) roomService.startRoom(code, "HOST1").get("tableId");
        TableActor actor1 = tableManager.getTable(table1).orElseThrow();
        actor1.processCommand(new StartGameCommand("s1", actor1.getState().getGameId(), "HOST1", Instant.now()), "start1");

        // Force GUEST1 to drop on turn -> HOST1 wins Match 1
        TurnTestSupport.dropOnTurn(actor1, "d1", "GUEST1");
        assertThat(actor1.getLastSettlement()).isNotNull();

        // Trigger sync via returnToLobby
        roomService.returnToLobby(code, "HOST1");
        roomService.returnToLobby(code, "GUEST1");

        PrivateRoomDocument liveRoom = repo.findByRoomCode(code).orElseThrow();
        assertThat(liveRoom.getStatus()).isEqualTo("WAITING");
        assertThat(liveRoom.getMatchNumber()).isEqualTo(2);
        assertThat(liveRoom.getGrossCollectionRs()).isZero();
        assertThat(liveRoom.getPlayers()).allMatch(p -> !p.isReady() && p.getDebitedAmount() == 0);

        PrivateRoomDocument archive1 = repo.findByRoomCode(code + "#M1").orElseThrow();
        assertThat(archive1.getStatus()).isEqualTo("COMPLETED");
        assertThat(archive1.getWinnerPlayerId()).isEqualTo(actor1.getLastSettlement().winnerPlayerId());
        assertThat(archive1.getWinnerPayoutRs()).isGreaterThan(0.0);

        BigDecimal hostBalBeforeM2 = walletService.getOrCreateWallet("HOST1").getBalance();
        BigDecimal guestBalBeforeM2 = walletService.getOrCreateWallet("GUEST1").getBalance();

        // Guest readies for Match 2 -> ₹20 debited for Match 2
        roomService.setReady(code, "GUEST1", true);
        assertThat(walletService.getOrCreateWallet("GUEST1").getBalance())
                .isEqualByComparingTo(guestBalBeforeM2.subtract(BigDecimal.valueOf(20)));
        // Toggling unready & ready again must NOT double-debit
        roomService.setReady(code, "GUEST1", false);
        roomService.setReady(code, "GUEST1", true);
        assertThat(walletService.getOrCreateWallet("GUEST1").getBalance())
                .isEqualByComparingTo(guestBalBeforeM2.subtract(BigDecimal.valueOf(20)));

        // Host starts Match 2 -> ₹20 debited for Host and Match 2 starts on _M2
        String table2 = (String) roomService.startRoom(code, "HOST1").get("tableId");
        assertThat(table2).isEqualTo("TBL_PRV_" + code + "_M2");
        assertThat(walletService.getOrCreateWallet("HOST1").getBalance())
                .isEqualByComparingTo(hostBalBeforeM2.subtract(BigDecimal.valueOf(20)));
    }

    @Test
    @DisplayName("Paid room Match 2: insufficient host balance throws 402 without breaking guest escrow; guest leave refunds")
    void paidRoomMatch2HostInsufficientBalanceAndGuestRefund() {
        // Give HOST_LOW only ₹25 (enough for Match 1, not Match 2)
        walletService.credit("HOST_LOW", BigDecimal.valueOf(25), "TEST", "FUND_HL", null, "Fund", null);
        String code = (String) ((Map<?, ?>) roomService.createRoom("HOST_LOW", "HostLow", "POOL_101", 2, 25).get("room")).get("roomCode");
        roomService.joinRoom(code, "GUEST1", "Guest One");
        roomService.setReady(code, "GUEST1", true);

        String table1 = (String) roomService.startRoom(code, "HOST_LOW").get("tableId");
        TableActor actor1 = tableManager.getTable(table1).orElseThrow();
        actor1.processCommand(new StartGameCommand("s1", actor1.getState().getGameId(), "HOST_LOW", Instant.now()), "start1");

        // Force HOST_LOW to lose Pool 101 via 3 timeouts (auto-drop 40 pts; 2p Pool disallows manual drop) so HOST_LOW finishes Match 1 with ₹0
        actor1.getState().requirePlayer("HOST_LOW").setCumulativeScore(90);
        TurnTestSupport.autoDropByTimeouts(actor1, "HOST_LOW");

        roomService.returnToLobby(code, "HOST_LOW");
        roomService.returnToLobby(code, "GUEST1");

        BigDecimal guestBalBeforeM2 = walletService.getOrCreateWallet("GUEST1").getBalance();
        roomService.setReady(code, "GUEST1", true);
        assertThat(walletService.getOrCreateWallet("GUEST1").getBalance())
                .isEqualByComparingTo(guestBalBeforeM2.subtract(BigDecimal.valueOf(25)));

        assertThatThrownBy(() -> roomService.startRoom(code, "HOST_LOW"))
                .isInstanceOf(InsufficientBalanceException.class);

        // Guest leaving Match 2 lobby gets full ₹25 refund
        roomService.leaveRoom(code, "GUEST1");
        assertThat(walletService.getOrCreateWallet("GUEST1").getBalance())
                .isEqualByComparingTo(guestBalBeforeM2);
    }

    @Test
    @DisplayName("Match 2: host leaving transfers host to returned guest; unreturned player is not blocked from joining another room")
    void hostTransferAndUnreturnedPlayerAutoCleanup() {
        String code = (String) ((Map<?, ?>) roomService.createRoom("HOST1", "Host", "POINTS_13", 3, 0).get("room")).get("roomCode");
        roomService.joinRoom(code, "GUEST1", "Guest One");
        roomService.joinRoom(code, "GUEST2", "Guest Two");
        roomService.setReady(code, "GUEST1", true);
        roomService.setReady(code, "GUEST2", true);

        String table1 = (String) roomService.startRoom(code, "HOST1").get("tableId");
        TableActor actor1 = tableManager.getTable(table1).orElseThrow();
        actor1.processCommand(new StartGameCommand("s1", actor1.getState().getGameId(), "HOST1", Instant.now()), "start1");
        String cur = actor1.getState().getTurnState().getCurrentPlayerId();
        TurnTestSupport.dropOnTurn(actor1, "d1", cur);
        String next = actor1.getState().getTurnState().getCurrentPlayerId();
        TurnTestSupport.dropOnTurn(actor1, "d2", next);
        assertThat(actor1.getState().getStatus()).isEqualTo(GameStatus.COMPLETED);

        // GUEST1 returns to room lobby; HOST1 leaves from result modal; GUEST2 closes tab without returning
        roomService.returnToLobby(code, "GUEST1");
        roomService.leaveRoom(code, "HOST1", false);

        PrivateRoomDocument updated = repo.findByRoomCode(code).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo("WAITING");
        assertThat(updated.getHostPlayerId()).isEqualTo("GUEST1");

        // Unreturned GUEST2 can create another room without being blocked
        Map<String, Object> other = roomService.createRoom("GUEST2", "Guest Two", "POINTS_13", 2, 0);
        assertThat(other.get("success")).isEqualTo(true);
        assertThat(updated.getPlayers()).extracting(PrivateRoomDocument.RoomPlayer::getPlayerId)
                .containsExactly("GUEST1");
    }

    @Test
    @DisplayName("PrivateRoom start coordinates waiting until joined guest connects so all players get WAITING -> IN_PROGRESS deal")
    void privateRoomWaitsForJoinedGuestBeforeDealing() throws Exception {
        String code = (String) ((Map<?, ?>) roomService.createRoom("HOST1", "Host", "POINTS_13", 2, 0).get("room")).get("roomCode");
        roomService.joinRoom(code, "GUEST1", "Guest One");
        roomService.setReady(code, "GUEST1", true);

        String tableId = (String) roomService.startRoom(code, "HOST1").get("tableId");
        TableActor actor = tableManager.getTable(tableId).orElseThrow();
        assertThat(actor.isTournamentAutoStart()).isTrue();
        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.WAITING_FOR_PLAYERS);

        List<String> hostFrames = new CopyOnWriteArrayList<>();
        List<String> guestFrames = new CopyOnWriteArrayList<>();
        WebSocketSession hostSession = stubOpenSession("ws-host", hostFrames);
        WebSocketSession guestSession = stubOpenSession("ws-guest", guestFrames);

        // Host connects first -> stays WAITING_FOR_PLAYERS while waiting for guest socket
        actor.registerSession("HOST1", hostSession);
        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.WAITING_FOR_PLAYERS);
        assertThat(hostFrames).anyMatch(f -> f.contains("\"WAITING_FOR_PLAYERS\""));

        // Guest connects slightly later -> receives WAITING_FOR_PLAYERS first, then auto-starts together (~400ms)
        actor.registerSession("GUEST1", guestSession);
        assertThat(guestFrames).anyMatch(f -> f.contains("\"WAITING_FOR_PLAYERS\""));

        long deadline = System.currentTimeMillis() + 3000;
        while (actor.getState().getStatus() != GameStatus.IN_PROGRESS && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(actor.getState().getStatus()).isEqualTo(GameStatus.IN_PROGRESS);

        // Both Host and Guest receive the IN_PROGRESS view with 13 dealt cards
        long viewDeadline = System.currentTimeMillis() + 1500;
        while (System.currentTimeMillis() < viewDeadline
                && (hostFrames.stream().noneMatch(f -> f.contains("\"IN_PROGRESS\""))
                || guestFrames.stream().noneMatch(f -> f.contains("\"IN_PROGRESS\"")))) {
            Thread.sleep(30);
        }
        assertThat(hostFrames).anyMatch(f -> f.contains("\"IN_PROGRESS\""));
        assertThat(guestFrames).anyMatch(f -> f.contains("\"IN_PROGRESS\""));
    }

    private static WebSocketSession stubOpenSession(String id, List<String> capturedPayloads) {
        return (WebSocketSession) Proxy.newProxyInstance(
                PrivateRoomPubgFlowTest.class.getClassLoader(),
                new Class<?>[]{WebSocketSession.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "isOpen" -> true;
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
