package com.rummy.gameservice.tournament;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Per-table outcome stored outside TournamentDocument so rounds with 10,000+ tables
 * never overflow the 16MB TournamentDocument limit or rewrite the whole tournament on every table finish.
 */
@Document(collection = "tournament_round_outcomes")
public class TournamentRoundOutcomeDocument {

    @Id
    private String id;

    private String tournamentId;
    private int roundNumber;
    private String tableId;
    private String winnerId;
    private List<String> tiedWinnerIds = new ArrayList<>();
    private List<TournamentDocument.TablePlayerResult> players = new ArrayList<>();
    private Instant recordedAt;

    public TournamentRoundOutcomeDocument() {}

    public static String compositeId(String tournamentId, int roundNumber, String tableId) {
        return tournamentId + "_R" + roundNumber + "_" + tableId;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTournamentId() { return tournamentId; }
    public void setTournamentId(String tournamentId) { this.tournamentId = tournamentId; }

    public int getRoundNumber() { return roundNumber; }
    public void setRoundNumber(int roundNumber) { this.roundNumber = roundNumber; }

    public String getTableId() { return tableId; }
    public void setTableId(String tableId) { this.tableId = tableId; }

    public String getWinnerId() { return winnerId; }
    public void setWinnerId(String winnerId) { this.winnerId = winnerId; }

    public List<String> getTiedWinnerIds() { return tiedWinnerIds; }
    public void setTiedWinnerIds(List<String> tiedWinnerIds) { this.tiedWinnerIds = tiedWinnerIds; }

    public List<TournamentDocument.TablePlayerResult> getPlayers() { return players; }
    public void setPlayers(List<TournamentDocument.TablePlayerResult> players) { this.players = players; }

    public Instant getRecordedAt() { return recordedAt; }
    public void setRecordedAt(Instant recordedAt) { this.recordedAt = recordedAt; }
}
