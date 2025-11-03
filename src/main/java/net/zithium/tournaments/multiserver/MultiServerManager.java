/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2025 Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.multiserver;

import net.zithium.tournaments.XLTournamentsPlugin;
import net.zithium.tournaments.tournament.Tournament;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Manages multi-server validations, world/server configurations, and score synchronization
 */
public class MultiServerManager {

    private final XLTournamentsPlugin plugin;
    private final RedisManager redisManager;
    private final String serverId;
    private final boolean isMaster;
    private final boolean enabled;
    
    // Cache de configurações de servidores habilitados por torneio
    private final Map<String, Map<String, List<String>>> tournamentServerConfigs;

    public MultiServerManager(XLTournamentsPlugin plugin, RedisManager redisManager) {
        this.plugin = plugin;
        this.redisManager = redisManager;
        this.enabled = plugin.getConfig().getBoolean("multi_server.enabled", false);
        this.serverId = plugin.getConfig().getString("multi_server.server_id", "unknown");
        this.isMaster = plugin.getConfig().getBoolean("multi_server.master", false);
        this.tournamentServerConfigs = new ConcurrentHashMap<>();
        
        if (enabled) {
            plugin.getLogger().info("Multi-server mode enabled!");
            plugin.getLogger().info("Server ID: " + serverId);
            plugin.getLogger().info("Master Server: " + (isMaster ? "YES" : "NO"));
            
            if (isMaster) {
                plugin.getLogger().info("This server will manage tournament lifecycle and rewards.");
            } else {
                plugin.getLogger().info("This server will only contribute scores and sync data.");
            }
        }
    }

    /**
     * Registers enabled_servers configuration for a tournament
     */
    public void registerTournamentConfig(String tournamentId, ConfigurationSection config) {
        if (!enabled) return;

        Map<String, List<String>> serverConfig = new HashMap<>();

        if (config != null && config.contains("enabled_servers")) {
            ConfigurationSection enabledServers = config.getConfigurationSection("enabled_servers");
            if (enabledServers != null) {
                for (String server : enabledServers.getKeys(false)) {
                    List<String> worlds = enabledServers.getStringList(server);
                    serverConfig.put(server.toLowerCase(), worlds);
                    
                    if (plugin.getConfig().getBoolean("multi_server.sync.debug", false)) {
                        plugin.getLogger().info("[Tournament: " + tournamentId + "] Server '" + server + 
                                "' enabled with worlds: " + (worlds.isEmpty() ? "ALL" : String.join(", ", worlds)));
                    }
                }
            }
        }

        tournamentServerConfigs.put(tournamentId, serverConfig);
    }

    /**
     * Checks if this server is enabled for the given tournament
     */
    public boolean isServerEnabled(Tournament tournament) {
        if (!enabled) return true; // Single-server mode, always enabled

        String tournamentId = tournament.getIdentifier();
        Map<String, List<String>> serverConfig = tournamentServerConfigs.get(tournamentId);

        if (serverConfig == null || serverConfig.isEmpty()) {
            // No enabled_servers config, use legacy disabled_worlds (backwards compatibility)
            return true;
        }

        // Check if this server is in the enabled list
        boolean serverEnabled = serverConfig.containsKey(serverId.toLowerCase());
        
        if (!serverEnabled && plugin.getConfig().getBoolean("multi_server.sync.debug", false)) {
            plugin.getLogger().fine("Server '" + serverId + "' is not enabled for tournament '" + tournamentId + "'");
        }
        
        return serverEnabled;
    }

    /**
     * Checks if a specific world is enabled for the tournament on this server
     */
    public boolean isWorldEnabled(Tournament tournament, World world) {
        return isWorldEnabled(tournament, world.getName());
    }

    /**
     * Checks if a specific world name is enabled for the tournament on this server
     */
    public boolean isWorldEnabled(Tournament tournament, String worldName) {
        if (!enabled) {
            // Single-server mode, use legacy disabled_worlds
            return !tournament.getDisabledWorlds().contains(worldName);
        }

        String tournamentId = tournament.getIdentifier();
        Map<String, List<String>> serverConfig = tournamentServerConfigs.get(tournamentId);

        if (serverConfig == null || serverConfig.isEmpty()) {
            // No config, use legacy system
            return !tournament.getDisabledWorlds().contains(worldName);
        }

        List<String> enabledWorlds = serverConfig.get(serverId.toLowerCase());
        
        if (enabledWorlds == null) {
            // This server is not in the enabled_servers list
            return false;
        }

        if (enabledWorlds.isEmpty()) {
            // Empty list means ALL worlds are enabled
            return true;
        }

        // Check if world is in the enabled list
        return enabledWorlds.contains(worldName);
    }

    /**
     * Validates if a player can contribute to the tournament (server + world check)
     */
    public boolean canContribute(Tournament tournament, Player player) {
        if (!isServerEnabled(tournament)) {
            return false;
        }

        if (!isWorldEnabled(tournament, player.getWorld())) {
            return false;
        }

        return true;
    }

    /**
     * Synchronizes a score update to the network
     */
    public void syncScoreToNetwork(String tournamentId, UUID playerUuid, int score) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return;
        }

        // Cache in Redis
        redisManager.cacheScore(tournamentId, playerUuid, score);

        // Publish to other servers
        redisManager.publishScoreUpdate(tournamentId, playerUuid, score, serverId);
    }

    /**
     * Attempts to acquire a distributed lock for tournament operations
     */
    public boolean acquireTournamentLock(String tournamentId, int ttlSeconds) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return true; // No locking in single-server mode
        }

        return redisManager.acquireLock(tournamentId, ttlSeconds);
    }

    /**
     * Releases a distributed lock
     */
    public void releaseTournamentLock(String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return;
        }

        redisManager.releaseLock(tournamentId);
    }

    /**
     * Gets the synchronized leaderboard from Redis
     */
    public Map<UUID, Integer> getSyncedLeaderboard(String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return new LinkedHashMap<>();
        }

        return redisManager.getCachedLeaderboard(tournamentId);
    }

    /**
     * Publishes a tournament state change to the network
     */
    public void publishStateChange(String tournamentId, String state) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return;
        }

        redisManager.publishStateChange(tournamentId, state);
    }

    /**
     * Publishes a lifecycle event (START/STOP) to the network
     */
    public void publishLifecycleEvent(String event, String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return;
        }

        redisManager.publishLifecycleEvent(event, tournamentId, serverId);
    }

    /**
     * Clears tournament data from Redis
     */
    public void clearTournamentData(String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return;
        }

        redisManager.clearTournamentScores(tournamentId);
    }

    /**
     * Marks a reward as delivered to prevent duplicates across servers
     */
    public boolean markRewardDelivered(String tournamentId, UUID playerUuid, int position) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return true; // No tracking in single-server mode
        }

        return redisManager.markRewardDelivered(tournamentId, playerUuid, position);
    }

    /**
     * Checks if a reward has already been delivered
     */
    public boolean isRewardDelivered(String tournamentId, UUID playerUuid, int position) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return false; // No tracking in single-server mode
        }

        return redisManager.isRewardDelivered(tournamentId, playerUuid, position);
    }

    /**
     * Clears all reward delivery tracking for a tournament (called when tournament starts)
     */
    public void clearRewardDeliveryTracking(String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return; // No tracking in single-server mode
        }

        redisManager.clearRewardDeliveryTracking(tournamentId);
    }

    /**
     * Clears a specific player's score from Redis cache
     */
    public void clearPlayerScore(String tournamentId, UUID playerUuid) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return; // No Redis in single-server mode
        }

        redisManager.clearPlayerScore(tournamentId, playerUuid);
    }

    /**
     * Clears all scores for a tournament from Redis cache
     */
    public void clearTournamentScores(String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return; // No Redis in single-server mode
        }

        redisManager.clearTournamentScores(tournamentId);
    }

    /**
     * Publishes player clear event to all servers
     */
    public void publishPlayerClear(String tournamentId, UUID playerUuid) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return; // No Redis in single-server mode
        }

        redisManager.publishPlayerClear(tournamentId, playerUuid, serverId);
    }

    /**
     * Publishes tournament clear event to all servers (clears all participants)
     */
    public void publishTournamentClear(String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return; // No Redis in single-server mode
        }

        redisManager.publishTournamentClear(tournamentId, serverId);
    }

    /**
     * Publishes force update event to all servers
     */
    public void publishForceUpdate() {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return; // No Redis in single-server mode
        }

        redisManager.publishForceUpdate(serverId);
    }

    /**
     * Publishes force rejoin event for a tournament to all servers
     */
    public void publishForceRejoin(String tournamentId) {
        if (!enabled || redisManager == null || !redisManager.isEnabled()) {
            return; // No Redis in single-server mode
        }

        redisManager.publishForceRejoin(tournamentId);
    }

    // Getters

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isMasterServer() {
        return isMaster;
    }

    public String getServerId() {
        return serverId;
    }

    public RedisManager getRedisManager() {
        return redisManager;
    }

    /**
     * Gets enabled servers configuration for a tournament
     * Returns map of server_id -> list of enabled worlds (empty list means all worlds)
     */
    public Map<String, List<String>> getEnabledServersConfig(String tournamentId) {
        return tournamentServerConfigs.getOrDefault(tournamentId, new HashMap<>());
    }
}
