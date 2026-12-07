package com.rummy.gameservice.actor;

import com.rummy.engine.EngineResult;
import com.rummy.engine.command.DropCommand;
import com.rummy.engine.command.TimeoutCommand;
import com.rummy.engine.model.GameState;
import com.rummy.engine.model.GameStatus;
import com.rummy.engine.model.PlayerState;
import com.rummy.engine.model.TurnState;

import java.time.Instant;

public final class TurnTestSupport {

    private TurnTestSupport() {
    }

    /** Drops {@code playerId}, first handing them the turn (drops are only allowed on your own turn). */
    public static EngineResult dropOnTurn(TableActor actor, String commandId, String playerId) {
        GameState state = actor.getState();
        TurnState turn = state.getTurnState();
        if (turn != null && !turn.getCurrentPlayerId().equals(playerId)) {
            state.setTurnState(TurnState.startTurn(turn.getTurnNumber(), playerId, Instant.now(), 30));
        }
        return actor.processCommand(new DropCommand(commandId, state.getGameId(), playerId, Instant.now()), commandId);
    }

    /** Simulates 3 consecutive turn timeouts so {@code playerId} is auto-dropped (40 pts), even in 2-player Deals. */
    public static EngineResult autoDropByTimeouts(TableActor actor, String playerId) {
        GameState state = actor.getState();
        PlayerState target = state.requirePlayer(playerId);
        target.setExtraTimeSeconds(0);
        EngineResult last = null;
        for (int miss = 1; miss <= 3; miss++) {
            if (state.getStatus() != GameStatus.IN_PROGRESS) {
                break;
            }
            TurnState turn = state.getTurnState();
            if (turn != null && !turn.getCurrentPlayerId().equals(playerId)) {
                state.setTurnState(TurnState.startTurn(turn.getTurnNumber(), playerId, Instant.now(), 30));
            }
            String cid = "to-" + playerId + "-" + miss + "-" + System.nanoTime();
            last = actor.processCommand(new TimeoutCommand(cid, state.getGameId(), playerId, Instant.now()), cid);
        }
        return last;
    }

    public static void startNextDeal(TableActor actor) {
        actor.startNextDeal();
    }

    public static final int MAX_TIE_BREAKER_DEALS = TableActor.MAX_TIE_BREAKER_DEALS;
}
