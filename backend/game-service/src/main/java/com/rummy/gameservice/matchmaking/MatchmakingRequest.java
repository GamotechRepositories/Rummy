package com.rummy.gameservice.matchmaking;

import com.fasterxml.jackson.annotation.JsonIgnore;

public class MatchmakingRequest {
    /** Server-assigned player pool (e.g. test players); never taken from the client. */
    @JsonIgnore
    private String pool;
    private String playerId;
    private String playerName;
    private String avatarId;
    private String rulesetId = "INDIAN_POINTS";
    private int stakeTier = 100;
    private int maxPlayers = 2;
    private boolean allowAiFallback = true;
    private boolean fastMatch = false;

    public MatchmakingRequest() {}

    public MatchmakingRequest(String playerId, String playerName, String rulesetId, int stakeTier, int maxPlayers, boolean allowAiFallback) {
        this(playerId, playerName, null, rulesetId, stakeTier, maxPlayers, allowAiFallback);
    }

    public MatchmakingRequest(String playerId, String playerName, String avatarId, String rulesetId, int stakeTier, int maxPlayers, boolean allowAiFallback) {
        this.playerId = playerId;
        this.playerName = playerName;
        this.avatarId = avatarId;
        this.rulesetId = rulesetId;
        this.stakeTier = stakeTier;
        this.maxPlayers = maxPlayers;
        this.allowAiFallback = allowAiFallback;
    }

    public String getPlayerId() {
        return playerId;
    }

    public void setPlayerId(String playerId) {
        this.playerId = playerId;
    }

    public String getPlayerName() {
        return playerName;
    }

    public void setPlayerName(String playerName) {
        this.playerName = playerName;
    }

    public String getAvatarId() {
        return avatarId;
    }

    public void setAvatarId(String avatarId) {
        this.avatarId = avatarId;
    }

    public String getRulesetId() {
        return rulesetId;
    }

    public void setRulesetId(String rulesetId) {
        this.rulesetId = rulesetId;
    }

    public int getStakeTier() {
        return stakeTier;
    }

    public void setStakeTier(int stakeTier) {
        this.stakeTier = stakeTier;
    }

    public int getMaxPlayers() {
        return maxPlayers;
    }

    public void setMaxPlayers(int maxPlayers) {
        this.maxPlayers = maxPlayers;
    }

    public boolean isAllowAiFallback() {
        return allowAiFallback;
    }

    public void setAllowAiFallback(boolean allowAiFallback) {
        this.allowAiFallback = allowAiFallback;
    }

    public boolean isFastMatch() {
        return fastMatch;
    }

    public void setFastMatch(boolean fastMatch) {
        this.fastMatch = fastMatch;
    }

    @JsonIgnore
    public String getPool() {
        return pool;
    }

    @JsonIgnore
    public void setPool(String pool) {
        this.pool = pool;
    }
}
