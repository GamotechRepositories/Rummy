package com.rummy.gameservice.routing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.redis.core.RedisCallback;

/**
 * Phase 17: Table-to-Server and Player-to-Table Distributed Routing Registry.
 * Supports Redis Cluster with an automatic graceful in-memory fallback for standalone/local mode.
 */
@Service
public class TableRoutingRegistry {

    private static final Logger log = LoggerFactory.getLogger(TableRoutingRegistry.class);

    private static final String TABLE_PREFIX = "rummy:table:server:";
    private static final String PLAYER_PREFIX = "rummy:player:table:";
    private static final Duration ROUTING_TTL = Duration.ofHours(4);

    private final String serverInstanceId;
    private final StringRedisTemplate redisTemplate;

    // In-memory fallback caches when Redis is unavailable or in mock mode
    private final ConcurrentHashMap<String, String> localTableServerMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> localPlayerTableMap = new ConcurrentHashMap<>();

    /**
     * The instance id gets a per-boot suffix: a restarted process (same pod name) must not inherit
     * ownership of tables that died with its previous JVM.
     */
    @Autowired
    public TableRoutingRegistry(
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Value("${server.instance-id:}") String configuredInstanceId,
            @Value("${rummy.cluster.unique-instance-id:true}") boolean uniquePerBoot) {
        this.redisTemplate = redisTemplate;
        String base = (configuredInstanceId == null || configuredInstanceId.isBlank()) ? "server" : configuredInstanceId.trim();
        boolean needsSuffix = uniquePerBoot || configuredInstanceId == null || configuredInstanceId.isBlank();
        this.serverInstanceId = needsSuffix ? base + "-" + UUID.randomUUID().toString().substring(0, 8) : base;
        log.info("[Routing] Initialized TableRoutingRegistry with serverInstanceId: {}, Redis: {}",
                this.serverInstanceId, (redisTemplate != null ? "ENABLED" : "IN-MEMORY"));
    }

    /** Uses {@code serverInstanceId} verbatim (tests). */
    public TableRoutingRegistry(StringRedisTemplate redisTemplate, String serverInstanceId) {
        this(redisTemplate, serverInstanceId, false);
    }

    public String getServerInstanceId() {
        return serverInstanceId;
    }

    /**
     * Registers table ownership by this server instance.
     */
    public void registerTableOwnership(String tableId) {
        localTableServerMap.put(tableId, serverInstanceId);
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(TABLE_PREFIX + tableId, serverInstanceId, ROUTING_TTL);
            } catch (Exception e) {
                log.warn("[Routing] Redis failed to register table ownership for {}: {}", tableId, e.getMessage());
            }
        }
        log.debug("[Routing] Registered table {} to server {}", tableId, serverInstanceId);
    }

    /**
     * Batch-registers table ownership for huge multi-table tournaments in pipelined Redis chunks.
     */
    public void registerTablesBatch(Collection<String> tableIds) {
        if (tableIds == null || tableIds.isEmpty()) return;
        for (String tid : tableIds) {
            if (tid != null) {
                localTableServerMap.put(tid, serverInstanceId);
            }
        }
        if (redisTemplate == null) return;
        List<String> list = new ArrayList<>(tableIds);
        long ttlSec = ROUTING_TTL.toSeconds();
        byte[] serverBytes = serverInstanceId.getBytes(StandardCharsets.UTF_8);
        for (int start = 0; start < list.size(); start += 2000) {
            List<String> chunk = list.subList(start, Math.min(list.size(), start + 2000));
            try {
                redisTemplate.executePipelined((RedisCallback<Object>) conn -> {
                    for (String tid : chunk) {
                        if (tid != null) {
                            conn.stringCommands().setEx(
                                    (TABLE_PREFIX + tid).getBytes(StandardCharsets.UTF_8), ttlSec, serverBytes);
                        }
                    }
                    return null;
                });
            } catch (Exception e) {
                log.warn("[Routing] Redis pipeline registerTablesBatch failed for chunk size {}: {}", chunk.size(), e.getMessage());
            }
        }
    }

    /**
     * Look up which game server owns the given table.
     * Prefer local map first so a down/slow Redis cannot block single-node resume.
     */
    public Optional<String> getServerForTable(String tableId) {
        String local = localTableServerMap.get(tableId);
        if (local != null) {
            return Optional.of(local);
        }
        if (redisTemplate != null) {
            try {
                String server = redisTemplate.opsForValue().get(TABLE_PREFIX + tableId);
                if (server != null) return Optional.of(server);
            } catch (Exception e) {
                log.warn("[Routing] Redis lookup failed for table {}: {}", tableId, e.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * Maps a player to their active table.
     */
    public void registerPlayerTable(String playerId, String tableId) {
        localPlayerTableMap.put(playerId, tableId);
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(PLAYER_PREFIX + playerId, tableId, ROUTING_TTL);
            } catch (Exception e) {
                log.warn("[Routing] Redis failed to register player table for {}: {}", playerId, e.getMessage());
            }
        }
    }

    /**
     * Batch-registers player -> table mappings in pipelined Redis chunks for large tournaments.
     */
    public void registerPlayersBatch(Map<String, String> playerToTable) {
        if (playerToTable == null || playerToTable.isEmpty()) return;
        localPlayerTableMap.putAll(playerToTable);
        if (redisTemplate == null) return;
        List<Map.Entry<String, String>> entries = new ArrayList<>(playerToTable.entrySet());
        long ttlSec = ROUTING_TTL.toSeconds();
        for (int start = 0; start < entries.size(); start += 2000) {
            List<Map.Entry<String, String>> chunk = entries.subList(start, Math.min(entries.size(), start + 2000));
            try {
                redisTemplate.executePipelined((RedisCallback<Object>) conn -> {
                    for (Map.Entry<String, String> entry : chunk) {
                        if (entry.getKey() != null && entry.getValue() != null) {
                            conn.stringCommands().setEx(
                                    (PLAYER_PREFIX + entry.getKey()).getBytes(StandardCharsets.UTF_8),
                                    ttlSec,
                                    entry.getValue().getBytes(StandardCharsets.UTF_8));
                        }
                    }
                    return null;
                });
            } catch (Exception e) {
                log.warn("[Routing] Redis pipeline registerPlayersBatch failed for chunk size {}: {}", chunk.size(), e.getMessage());
            }
        }
    }

    /**
     * Batch-clears player -> table mappings when a tournament round concludes.
     */
    public void unregisterPlayersBatch(Collection<String> playerIds) {
        if (playerIds == null || playerIds.isEmpty()) return;
        for (String pid : playerIds) {
            if (pid != null) {
                localPlayerTableMap.remove(pid);
            }
        }
        if (redisTemplate == null) return;
        List<String> keys = new ArrayList<>(playerIds.size());
        for (String pid : playerIds) {
            if (pid != null) {
                keys.add(PLAYER_PREFIX + pid);
            }
        }
        for (int start = 0; start < keys.size(); start += 2000) {
            List<String> chunk = keys.subList(start, Math.min(keys.size(), start + 2000));
            try {
                redisTemplate.delete(chunk);
            } catch (Exception e) {
                log.warn("[Routing] Redis batch delete failed for {} players: {}", chunk.size(), e.getMessage());
            }
        }
    }

    /**
     * Look up the active table for a player.
     * Local first — critical for soft-reconnect when Redis is unreachable.
     */
    public Optional<String> getTableForPlayer(String playerId) {
        String local = localPlayerTableMap.get(playerId);
        if (local != null) {
            return Optional.of(local);
        }
        if (redisTemplate != null) {
            try {
                String tableId = redisTemplate.opsForValue().get(PLAYER_PREFIX + playerId);
                if (tableId != null) return Optional.of(tableId);
            } catch (Exception e) {
                log.warn("[Routing] Redis lookup failed for player {}: {}", playerId, e.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * Clears table and associated player mappings when table is closed.
     */
    public void unregisterTable(String tableId) {
        localTableServerMap.remove(tableId);
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(TABLE_PREFIX + tableId);
            } catch (Exception e) {
                log.warn("[Routing] Redis delete failed for table {}: {}", tableId, e.getMessage());
            }
        }
    }

    /** Drops a routing entry that still points at {@code deadOwner}; leaves it if another node took over. */
    public void unregisterTableIfOwnedBy(String tableId, String deadOwner) {
        localTableServerMap.remove(tableId, deadOwner);
        if (redisTemplate != null) {
            try {
                if (deadOwner.equals(redisTemplate.opsForValue().get(TABLE_PREFIX + tableId))) {
                    redisTemplate.delete(TABLE_PREFIX + tableId);
                }
            } catch (Exception e) {
                log.warn("[Routing] Redis cleanup failed for table {}: {}", tableId, e.getMessage());
            }
        }
    }

    /**
     * Clears a player's table mapping on table exit.
     */
    public void unregisterPlayer(String playerId) {
        localPlayerTableMap.remove(playerId);
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(PLAYER_PREFIX + playerId);
            } catch (Exception e) {
                log.warn("[Routing] Redis delete failed for player {}: {}", playerId, e.getMessage());
            }
        }
    }

    public boolean isTableHostedLocally(String tableId) {
        return isOwnedByThisServer(tableId);
    }

    /**
     * True if this JVM owns the table (local map or Redis owner == this instance).
     */
    public boolean isOwnedByThisServer(String tableId) {
        if (localTableServerMap.containsKey(tableId)) {
            return true;
        }
        Optional<String> owner = getServerForTable(tableId);
        return owner.isPresent() && serverInstanceId.equals(owner.get());
    }

    /**
     * True when Redis (or local) says another instance owns this table.
     */
    public boolean isOwnedByRemoteServer(String tableId) {
        Optional<String> owner = getServerForTable(tableId);
        return owner.isPresent() && !serverInstanceId.equals(owner.get());
    }
}
