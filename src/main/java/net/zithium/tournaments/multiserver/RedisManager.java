/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2025 Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.multiserver;

import com.google.gson.Gson;
import net.zithium.tournaments.XLTournamentsPlugin;
import redis.clients.jedis.*;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.resps.Tuple;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Manages Redis connections, Pub/Sub messaging, caching, and distributed locks
 * for multi-server tournament synchronization.
 */
public class RedisManager {

    private final XLTournamentsPlugin plugin;
    private final Gson gson;
    private JedisPool jedisPool;
    private RedisMessageListener messageListener;
    private Thread subscriberThread;
    private boolean enabled;
    private boolean debug;
    private String keyPrefix; // Redis key prefix (e.g., "xltournaments:")

    // Cache local para reduzir chamadas ao Redis
    private final Map<String, Map<UUID, Integer>> cachedLeaderboards;
    private final Map<String, Long> cacheTimestamps;
    private static final long CACHE_TTL = 5000; // 5 segundos

    public RedisManager(XLTournamentsPlugin plugin) {
        this.plugin = plugin;
        this.gson = new Gson();
        this.cachedLeaderboards = new ConcurrentHashMap<>();
        this.cacheTimestamps = new ConcurrentHashMap<>();
    }

    /**
     * Initializes Redis connection and starts Pub/Sub subscriber
     */
    public void onEnable() {
        if (!plugin.getConfig().getBoolean("multi_server.enabled", false)) {
            enabled = false;
            plugin.getLogger().info("Multi-server mode is disabled.");
            return;
        }

        debug = plugin.getConfig().getBoolean("multi_server.sync.debug", false);
        
        // Load key prefix from config (default: "xltournaments:")
        keyPrefix = plugin.getConfig().getString("multi_server.redis.key_prefix", "xltournaments:");
        if (!keyPrefix.endsWith(":")) {
            keyPrefix += ":"; // Ensure it ends with colon
        }
        plugin.getLogger().info("Redis key prefix set to: " + keyPrefix);

        try {
            String host = plugin.getConfig().getString("multi_server.redis.host", "localhost");
            int port = plugin.getConfig().getInt("multi_server.redis.port", 6379);
            String username = plugin.getConfig().getString("multi_server.redis.username", "");
            String password = plugin.getConfig().getString("multi_server.redis.password", "");
            boolean ssl = plugin.getConfig().getBoolean("multi_server.redis.ssl", false);
            int timeout = plugin.getConfig().getInt("multi_server.redis.timeout", 2000);
            int poolSize = plugin.getConfig().getInt("multi_server.redis.pool_size", 10);
            int database = plugin.getConfig().getInt("multi_server.redis.database", 0);

            JedisPoolConfig poolConfig = new JedisPoolConfig();
            poolConfig.setMaxTotal(poolSize);
            poolConfig.setMaxIdle(poolSize / 2);
            poolConfig.setMinIdle(2);
            poolConfig.setTestOnBorrow(true);
            poolConfig.setTestOnReturn(true);
            poolConfig.setTestWhileIdle(true);

            // Redis 6+ with ACL (username + password)
            if (!username.isEmpty() && !password.isEmpty()) {
                jedisPool = new JedisPool(poolConfig, host, port, timeout, username, password, database, ssl);
                plugin.getLogger().info("Connecting to Redis with username authentication (ACL)...");
                plugin.getLogger().info("Redis Config: username=" + username + ", database=" + database + ", ssl=" + ssl);
            }
            // Redis 5 or Redis 6 without ACL (only password)
            else if (!password.isEmpty()) {
                jedisPool = new JedisPool(poolConfig, host, port, timeout, password, database, ssl);
                plugin.getLogger().info("Connecting to Redis with password authentication...");
                plugin.getLogger().info("Redis Config: database=" + database + ", ssl=" + ssl);
            }
            // No authentication
            else {
                jedisPool = new JedisPool(poolConfig, host, port, timeout, ssl);
                plugin.getLogger().info("Connecting to Redis without authentication...");
                plugin.getLogger().info("Redis Config: database=" + database + ", ssl=" + ssl);
            }

            // Test connection
            try (Jedis jedis = jedisPool.getResource()) {
                jedis.ping();
                plugin.getLogger().info("Successfully connected to Redis server at " + host + ":" + port);
            }

            // Start Pub/Sub subscriber in separate thread
            startSubscriber();

            // Start heartbeat task
            startHeartbeat();

            enabled = true;
            plugin.getLogger().info("Multi-server mode enabled with Redis support!");

        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to connect to Redis! Multi-server mode will be disabled.", e);
            enabled = false;
            if (jedisPool != null) {
                jedisPool.close();
                jedisPool = null;
            }
        }
    }

    /**
     * Helper method to generate Redis keys with configured prefix
     */
    private String key(String suffix) {
        return keyPrefix + suffix;
    }

    /**
     * Shuts down Redis connections and stops Pub/Sub
     */
    public void onDisable() {
        if (!enabled) return;

        try {
            // Stop subscriber thread
            if (subscriberThread != null && subscriberThread.isAlive()) {
                if (messageListener != null) {
                    messageListener.unsubscribe();
                }
                subscriberThread.interrupt();
            }

            // Close pool
            if (jedisPool != null && !jedisPool.isClosed()) {
                jedisPool.close();
            }

            plugin.getLogger().info("Redis connection closed.");
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Error while closing Redis connection", e);
        }
    }

    /**
     * Starts the Pub/Sub subscriber thread
     */
    private void startSubscriber() {
        messageListener = new RedisMessageListener(plugin);

        subscriberThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try (Jedis jedis = jedisPool.getResource()) {
                    debugLog("Starting Redis Pub/Sub subscriber...");
                    jedis.subscribe(messageListener,
                            key("scores"),
                            key("state"),
                            key("lifecycle"),
                            key("rewards"),
                            key("player-clear"),
                            key("tournament-clear"),
                            key("force-update"),
                            key("force-rejoin"));
                } catch (Exception e) {
                    if (!Thread.currentThread().isInterrupted()) {
                        plugin.getLogger().log(Level.WARNING, "Redis Pub/Sub connection lost, reconnecting in 5 seconds...", e);
                        try {
                            Thread.sleep(5000);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        }, "XLT-Redis-Subscriber");

        subscriberThread.setDaemon(true);
        subscriberThread.start();
    }

    /**
     * Starts heartbeat task to indicate this server is alive
     */
    private void startHeartbeat() {
        String serverId = plugin.getConfig().getString("multi_server.server_id", "unknown");
        plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, () -> {
            try (Jedis jedis = jedisPool.getResource()) {
                String heartbeatKey = key("server:" + serverId + ":heartbeat");
                jedis.setex(heartbeatKey, 10, String.valueOf(System.currentTimeMillis()));
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to send heartbeat to Redis", e);
            }
        }, 0L, 100L); // Every 5 seconds
    }

    // ==================== SCORE MANAGEMENT ====================

    /**
     * Updates a player's score in Redis cache
     */
    public void cacheScore(String tournamentId, UUID playerUuid, int score) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                // Update hash
                jedis.hset(key("tournament:" + tournamentId + ":scores"), playerUuid.toString(), String.valueOf(score));

                // Update sorted set (leaderboard)
                jedis.zadd(key("tournament:" + tournamentId + ":leaderboard"), score, playerUuid.toString());

                debugLog("Cached score for " + playerUuid + " in tournament " + tournamentId + ": " + score);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to cache score in Redis", e);
            }
        });
    }

    /**
     * Removes a player's score from Redis cache
     */
    public void clearPlayerScore(String tournamentId, UUID playerUuid) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                // Remove from hash
                jedis.hdel(key("tournament:" + tournamentId + ":scores"), playerUuid.toString());

                // Remove from sorted set (leaderboard)
                jedis.zrem(key("tournament:" + tournamentId + ":leaderboard"), playerUuid.toString());

                debugLog("Cleared score for " + playerUuid + " in tournament " + tournamentId);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to clear player score in Redis", e);
            }
        });
    }

    /**
     * Publishes score update to all servers via Pub/Sub
     */
    public void publishScoreUpdate(String tournamentId, UUID playerUuid, int score, String serverId) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                Map<String, Object> message = new HashMap<>();
                message.put("tournament", tournamentId);
                message.put("player", playerUuid.toString());
                message.put("score", score);
                message.put("server", serverId);
                message.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(message);
                jedis.publish(key("scores"), json);

                debugLog("Published score update: " + json);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to publish score update", e);
            }
        });
    }

    /**
     * Gets cached leaderboard from Redis
     */
    public Map<UUID, Integer> getCachedLeaderboard(String tournamentId) {
        if (!enabled) return new LinkedHashMap<>();

        // Check local cache first
        Long cachedTime = cacheTimestamps.get(tournamentId);
        if (cachedTime != null && System.currentTimeMillis() - cachedTime < CACHE_TTL) {
            return new LinkedHashMap<>(cachedLeaderboards.getOrDefault(tournamentId, new LinkedHashMap<>()));
        }

        // Fetch from Redis
        try (Jedis jedis = jedisPool.getResource()) {
            Map<UUID, Integer> leaderboard = new LinkedHashMap<>();

            // Get from sorted set (already sorted by score DESC)
            List<Tuple> results = jedis.zrevrangeWithScores(key("tournament:" + tournamentId + ":leaderboard"), 0, -1);

            for (Tuple tuple : results) {
                try {
                    UUID uuid = UUID.fromString(tuple.getElement());
                    int score = (int) tuple.getScore();
                    leaderboard.put(uuid, score);
                } catch (IllegalArgumentException e) {
                    plugin.getLogger().warning("Invalid UUID in leaderboard: " + tuple.getElement());
                }
            }

            // Update local cache
            cachedLeaderboards.put(tournamentId, leaderboard);
            cacheTimestamps.put(tournamentId, System.currentTimeMillis());

            debugLog("Fetched leaderboard for " + tournamentId + " from Redis: " + leaderboard.size() + " players");

            return leaderboard;
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to fetch leaderboard from Redis", e);
            return new LinkedHashMap<>();
        }
    }

    /**
     * Clears all scores for a tournament
     */
    public void clearTournamentScores(String tournamentId) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                jedis.del(key("tournament:" + tournamentId + ":scores"));
                jedis.del(key("tournament:" + tournamentId + ":leaderboard"));
                cachedLeaderboards.remove(tournamentId);
                cacheTimestamps.remove(tournamentId);

                debugLog("Cleared tournament scores for " + tournamentId);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to clear tournament scores from Redis", e);
            }
        });
    }

    // ==================== STATE MANAGEMENT ====================

    /**
     * Publishes tournament state change to all servers
     */
    public void publishStateChange(String tournamentId, String state) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                Map<String, Object> message = new HashMap<>();
                message.put("tournament", tournamentId);
                message.put("state", state);
                message.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(message);
                jedis.publish(key("state"), json);

                // Also store in Redis
                jedis.set(key("tournament:" + tournamentId + ":state"), state);

                debugLog("Published state change: " + json);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to publish state change", e);
            }
        });
    }

    /**
     * Publishes tournament lifecycle event (START/STOP)
     */
    public void publishLifecycleEvent(String event, String tournamentId, String serverId) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                Map<String, Object> message = new HashMap<>();
                message.put("event", event);
                message.put("tournament", tournamentId);
                message.put("server", serverId);
                message.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(message);
                jedis.publish(key("lifecycle"), json);

                debugLog("Published lifecycle event: " + json);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to publish lifecycle event", e);
            }
        });
    }

    /**
     * Publishes player clear event to notify all servers to remove player from memory
     */
    public void publishPlayerClear(String tournamentId, UUID playerUuid, String serverId) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                Map<String, Object> message = new HashMap<>();
                message.put("tournament", tournamentId);
                message.put("player", playerUuid.toString());
                message.put("server", serverId);
                message.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(message);
                jedis.publish(key("player-clear"), json);

                debugLog("Published player clear event: " + json);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to publish player clear event", e);
            }
        });
    }

    /**
     * Publishes tournament clear event to notify all servers to clear all participants from memory
     */
    public void publishTournamentClear(String tournamentId, String serverId) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                Map<String, Object> message = new HashMap<>();
                message.put("tournament", tournamentId);
                message.put("server", serverId);
                message.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(message);
                jedis.publish(key("tournament-clear"), json);

                debugLog("Published tournament clear event: " + json);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to publish tournament clear event", e);
            }
        });
    }

    /**
     * Publishes force update event to notify all servers to update their active tournaments
     */
    public void publishForceUpdate(String serverId) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                Map<String, Object> message = new HashMap<>();
                message.put("server", serverId);
                message.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(message);
                jedis.publish(key("force-update"), json);

                debugLog("Published force update event: " + json);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to publish force update event", e);
            }
        });
    }

    /**
     * Publishes a force rejoin event to all servers for a specific tournament
     *
     * @param tournamentId Tournament identifier
     */
    public void publishForceRejoin(String tournamentId) {
        if (!enabled) return;

        CompletableFuture.runAsync(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                Map<String, Object> message = new HashMap<>();
                message.put("tournament", tournamentId);
                message.put("timestamp", System.currentTimeMillis());

                String json = gson.toJson(message);
                jedis.publish(key("force-rejoin"), json);

                debugLog("Published force rejoin event for tournament " + tournamentId + ": " + json);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to publish force rejoin event for " + tournamentId, e);
            }
        });
    }

    // ==================== DISTRIBUTED LOCKS ====================

    /**
     * Attempts to acquire a distributed lock for a tournament
     *
     * @param tournamentId Tournament identifier
     * @param ttlSeconds   Time-to-live for the lock in seconds
     * @return true if lock was acquired, false otherwise
     */
    public boolean acquireLock(String tournamentId, int ttlSeconds) {
        if (!enabled) return true; // No locking needed in single-server mode

        String serverId = plugin.getConfig().getString("multi_server.server_id", "unknown");
        try (Jedis jedis = jedisPool.getResource()) {
            String lockKey = key("tournament:" + tournamentId + ":lock");
            SetParams params = SetParams.setParams().nx().ex(ttlSeconds);
            String result = jedis.set(lockKey, serverId, params);

            boolean acquired = "OK".equals(result);
            if (acquired) {
                debugLog("Acquired lock for tournament " + tournamentId);
            } else {
                debugLog("Failed to acquire lock for tournament " + tournamentId);
            }

            return acquired;
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to acquire lock for tournament " + tournamentId, e);
            return false;
        }
    }

    /**
     * Releases a distributed lock for a tournament
     */
    public void releaseLock(String tournamentId) {
        if (!enabled) return;

        String serverId = plugin.getConfig().getString("multi_server.server_id", "unknown");
        try (Jedis jedis = jedisPool.getResource()) {
            String lockKey = key("tournament:" + tournamentId + ":lock");
            String currentHolder = jedis.get(lockKey);

            // Only release if this server holds the lock
            if (serverId.equals(currentHolder)) {
                jedis.del(lockKey);
                debugLog("Released lock for tournament " + tournamentId);
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to release lock for tournament " + tournamentId, e);
        }
    }

    // ==================== REWARD TRACKING ====================

    /**
     * Marks a reward as delivered to prevent duplicates
     */
    public boolean markRewardDelivered(String tournamentId, UUID playerUuid, int position) {
        if (!enabled) return true;

        try (Jedis jedis = jedisPool.getResource()) {
            String rewardKey = key("tournament:" + tournamentId + ":reward:" + playerUuid + ":" + position);
            SetParams params = SetParams.setParams().nx().ex(86400); // 24 hours
            String result = jedis.set(rewardKey, "delivered", params);

            return "OK".equals(result);
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to mark reward as delivered", e);
            return false;
        }
    }

    /**
     * Checks if a reward has already been delivered
     */
    public boolean isRewardDelivered(String tournamentId, UUID playerUuid, int position) {
        if (!enabled) return false;

        try (Jedis jedis = jedisPool.getResource()) {
            String rewardKey = key("tournament:" + tournamentId + ":reward:" + playerUuid + ":" + position);
            return jedis.exists(rewardKey);
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to check reward delivery status", e);
            return false;
        }
    }

    /**
     * Clears all reward delivery tracking for a tournament
     */
    public void clearRewardDeliveryTracking(String tournamentId) {
        if (!enabled) return;

        try (Jedis jedis = jedisPool.getResource()) {
            // Delete all reward keys for this tournament
            String pattern = key("tournament:" + tournamentId + ":reward:*");
            Set<String> keys = jedis.keys(pattern);
            
            if (!keys.isEmpty()) {
                jedis.del(keys.toArray(new String[0]));
                if (plugin.getConfig().getBoolean("multi_server.sync.debug", false)) {
                    plugin.getLogger().info("[Redis Debug] Cleared " + keys.size() + " reward tracking entries for tournament " + tournamentId);
                }
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to clear reward delivery tracking", e);
        }
    }

    // ==================== UTILITIES ====================

    /**
     * Invalidates local cache for a tournament
     */
    public void invalidateCache(String tournamentId) {
        cachedLeaderboards.remove(tournamentId);
        cacheTimestamps.remove(tournamentId);
    }

    /**
     * Gets the Jedis pool (use with try-with-resources)
     */
    public JedisPool getJedisPool() {
        return jedisPool;
    }

    public boolean isEnabled() {
        return enabled;
    }

    private void debugLog(String message) {
        if (debug) {
            plugin.getLogger().info("[Redis Debug] " + message);
        }
    }
}
