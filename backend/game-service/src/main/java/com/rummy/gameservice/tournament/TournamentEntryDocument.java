package com.rummy.gameservice.tournament;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * Per-player registration & progression record stored outside TournamentDocument so tournaments
 * with 100,000+ players stay well below MongoDB's 16MB BSON document limit and avoid write contention.
 * Deterministic _id = tournamentId + "_" + playerId enforces uniqueness atomically at scale.
 */
@Document(collection = "tournament_entries")
public class TournamentEntryDocument {

    @Id
    private String id;

    private String tournamentId;
    private String playerId;
    private String displayName;
    private String operatorId;
    private Instant registeredAt;
    private String entryTxnId;
    private boolean refunded;
    private boolean checkedIn;
    private Instant checkedInAt;
    private String activeTableId;
    private boolean eliminated;
    private boolean qualifiedForNextRound;
    private Integer finalRank;
    private double prizeRs;
    private boolean prizeCredited;

    public TournamentEntryDocument() {}

    public static String compositeId(String tournamentId, String playerId) {
        return tournamentId + "_" + playerId;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTournamentId() { return tournamentId; }
    public void setTournamentId(String tournamentId) { this.tournamentId = tournamentId; }

    public String getPlayerId() { return playerId; }
    public void setPlayerId(String playerId) { this.playerId = playerId; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public String getOperatorId() { return operatorId; }
    public void setOperatorId(String operatorId) { this.operatorId = operatorId; }

    public Instant getRegisteredAt() { return registeredAt; }
    public void setRegisteredAt(Instant registeredAt) { this.registeredAt = registeredAt; }

    public String getEntryTxnId() { return entryTxnId; }
    public void setEntryTxnId(String entryTxnId) { this.entryTxnId = entryTxnId; }

    public boolean isRefunded() { return refunded; }
    public void setRefunded(boolean refunded) { this.refunded = refunded; }

    public boolean isCheckedIn() { return checkedIn; }
    public void setCheckedIn(boolean checkedIn) { this.checkedIn = checkedIn; }

    public Instant getCheckedInAt() { return checkedInAt; }
    public void setCheckedInAt(Instant checkedInAt) { this.checkedInAt = checkedInAt; }

    public String getActiveTableId() { return activeTableId; }
    public void setActiveTableId(String activeTableId) { this.activeTableId = activeTableId; }

    public boolean isEliminated() { return eliminated; }
    public void setEliminated(boolean eliminated) { this.eliminated = eliminated; }

    public boolean isQualifiedForNextRound() { return qualifiedForNextRound; }
    public void setQualifiedForNextRound(boolean qualifiedForNextRound) { this.qualifiedForNextRound = qualifiedForNextRound; }

    public Integer getFinalRank() { return finalRank; }
    public void setFinalRank(Integer finalRank) { this.finalRank = finalRank; }

    public double getPrizeRs() { return prizeRs; }
    public void setPrizeRs(double prizeRs) { this.prizeRs = prizeRs; }

    public boolean isPrizeCredited() { return prizeCredited; }
    public void setPrizeCredited(boolean prizeCredited) { this.prizeCredited = prizeCredited; }
}
