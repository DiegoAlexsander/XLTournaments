/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2025 Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.multiserver;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.zithium.tournaments.XLTournamentsPlugin;
import org.bukkit.Bukkit;
import redis.clients.jedis.JedisPubSub;

import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Listens to Redis Pub/Sub messages and handles multi-server events
 */
public class RedisMessageListener extends JedisPubSub {

    private final XLTournamentsPlugin plugin;
    private final Gson gson;
    private final String serverId;

    public RedisMessageListener(XLTournamentsPlugin plugin) {
        this.plugin = plugin;
        this.gson = new Gson();
        this.serverId = plugin.getConfig().getString("multi_server.server_id", "unknown");
    }

    @Override
    public void onMessage(String channel, String message) {
        try {
            JsonObject json = gson.fromJson(message, JsonObject.class);
            
            // Remove prefix from channel name for comparison
            String keyPrefix = plugin.getConfig().getString("multi_server.redis.key_prefix", "xltournaments:");
            String channelName = channel.replace(keyPrefix, "");

            switch (channelName) {
                case "scores":
                    handleScoreUpdate(json);
                    break;

                case "state":
                    handleStateChange(json);
                    break;

                case "lifecycle":
                    handleLifecycleEvent(json);
                    break;

                case "rewards":
                    handleRewardDistribution(json);
                    break;

                case "player-clear":
                    handlePlayerClear(json);
                    break;

                case "tournament-clear":
                    handleTournamentClear(json);
                    break;

                case "force-update":
                    handleForceUpdate(json);
                    break;

                case "force-rejoin":
                    handleForceRejoin(json);
                    break;

                default:
                    plugin.getLogger().warning("Received message on unknown channel: " + channel);
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Error processing Redis message on channel " + channel, e);
        }
    }

    /**
     * Handles score updates from other servers
     */
    private void handleScoreUpdate(JsonObject json) {
        String sourceServer = json.get("server").getAsString();
        
        // Ignore messages from this server
        if (sourceServer.equals(serverId)) {
            return;
        }

        String tournamentId = json.get("tournament").getAsString();
        UUID playerUuid = UUID.fromString(json.get("player").getAsString());
        int score = json.get("score").getAsInt();

        debugLog("Received score update from " + sourceServer + ": " +
                "Tournament=" + tournamentId + ", Player=" + playerUuid + ", Score=" + score);

        // Update local tournament participant score
        Bukkit.getScheduler().runTask(plugin, () -> {
            plugin.getTournamentManager().getTournaments().stream()
                    .filter(t -> t.getIdentifier().equals(tournamentId))
                    .findFirst()
                    .ifPresent(tournament -> {
                        // Update the participant's score locally WITHOUT re-syncing to Redis (syncToRedis=false)
                        tournament.addScore(playerUuid, score, true, false);
                        debugLog("Updated local score for player " + playerUuid + " in tournament " + tournamentId + ": " + score);
                    });
            
            // Also invalidate Redis cache to force refresh on next leaderboard request
            if (plugin.getRedisManager() != null) {
                plugin.getRedisManager().invalidateCache(tournamentId);
            }
        });
    }

    /**
     * Handles tournament state changes
     */
    private void handleStateChange(JsonObject json) {
        String tournamentId = json.get("tournament").getAsString();
        String newState = json.get("state").getAsString();

        debugLog("Received state change: Tournament=" + tournamentId + ", State=" + newState);

        // Update local tournament state if needed
        Bukkit.getScheduler().runTask(plugin, () -> {
            plugin.getTournamentManager().getTournaments().stream()
                    .filter(t -> t.getIdentifier().equals(tournamentId))
                    .findFirst()
                    .ifPresent(tournament -> {
                        // State will be synced through normal update cycle
                        debugLog("Tournament " + tournamentId + " state synced: " + newState);
                    });
        });
    }

    /**
     * Handles lifecycle events (START/STOP) from master server
     */
    private void handleLifecycleEvent(JsonObject json) {
        String event = json.get("event").getAsString();
        String tournamentId = json.get("tournament").getAsString();
        String sourceServer = json.get("server").getAsString();

        debugLog("Received lifecycle event from " + sourceServer + ": " +
                "Event=" + event + ", Tournament=" + tournamentId);

        // Only non-master servers should react to lifecycle events
        boolean isMaster = plugin.getConfig().getBoolean("multi_server.master", false);
        if (isMaster) {
            return; // Master server handles its own lifecycle
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            plugin.getTournamentManager().getTournaments().stream()
                    .filter(t -> t.getIdentifier().equals(tournamentId))
                    .findFirst()
                    .ifPresent(tournament -> {
                        switch (event) {
                            case "START":
                                debugLog("Starting tournament " + tournamentId + " due to master server command");
                                if (tournament.getStatus() != net.zithium.tournaments.tournament.TournamentStatus.ACTIVE) {
                                    // Update tournament status BEFORE starting (recalculates end time for recurring tournaments)
                                    tournament.updateStatus();
                                    tournament.start(false); // Don't clear participants
                                }
                                break;

                            case "STOP":
                                debugLog("Stopping tournament " + tournamentId + " due to master server command");
                                if (tournament.getStatus() == net.zithium.tournaments.tournament.TournamentStatus.ACTIVE) {
                                    // Non-master servers: update local state and clean up
                                    tournament.setStatus(net.zithium.tournaments.tournament.TournamentStatus.ENDED);
                                    
                                    // Cancel update task
                                    if (tournament.getUpdateTask() != null) {
                                        tournament.getUpdateTask().cancel();
                                    }
                                    
                                    // Clear local participants to prevent score accumulation
                                    tournament.clearParticipants();
                                    
                                    debugLog("Tournament " + tournamentId + " stopped and cleaned up on slave server");
                                }
                                break;
                        }
                    });
        });
    }

    /**
     * Handles reward distribution notifications
     */
    private void handleRewardDistribution(JsonObject json) {
        String tournamentId = json.get("tournament").getAsString();
        
        debugLog("Received reward distribution notification for tournament " + tournamentId);

        // This is mainly for logging/tracking purposes
        // Actual rewards are handled by master server only
    }

    /**
     * Handles player clear events from master server
     */
    private void handlePlayerClear(JsonObject json) {
        String sourceServer = json.get("server").getAsString();
        
        // Process even if from this server (to ensure consistency)
        
        String tournamentId = json.get("tournament").getAsString();
        UUID playerUuid = UUID.fromString(json.get("player").getAsString());

        debugLog("Received player clear for " + playerUuid + " in tournament " + tournamentId);

        // Remove player from tournament in memory
        Bukkit.getScheduler().runTask(plugin, () -> {
            plugin.getTournamentManager().getTournament(tournamentId).ifPresent(tournament -> {
                tournament.getParticipants().remove(playerUuid);
                tournament.getSortedParticipants().remove(playerUuid);
                debugLog("Removed player " + playerUuid + " from tournament " + tournamentId + " memory");
            });
        });
    }

    /**
     * Handles tournament clear events from master server (clear all participants)
     */
    private void handleTournamentClear(JsonObject json) {
        String sourceServer = json.get("server").getAsString();
        String tournamentId = json.get("tournament").getAsString();

        debugLog("Received tournament clear for " + tournamentId + " from " + sourceServer);

        // Clear all participants from tournament in memory (on ALL servers including master)
        Bukkit.getScheduler().runTask(plugin, () -> {
            plugin.getTournamentManager().getTournament(tournamentId).ifPresent(tournament -> {
                tournament.getParticipants().clear();
                tournament.getSortedParticipants().clear();
                debugLog("Cleared all participants from tournament " + tournamentId + " memory");
            });
        });
    }

    /**
     * Handles force update events from master server
     */
    private void handleForceUpdate(JsonObject json) {
        String sourceServer = json.get("server").getAsString();

        // Ignore if from this server (master already updated locally)
        if (sourceServer.equals(serverId)) {
            return;
        }

        debugLog("Received force update request from " + sourceServer);

        // Update all active tournaments
        Bukkit.getScheduler().runTask(plugin, () -> {
            int updatedCount = 0;
            for (net.zithium.tournaments.tournament.Tournament tournament : plugin.getTournamentManager().getTournaments()) {
                if (tournament.getStatus() == net.zithium.tournaments.tournament.TournamentStatus.ACTIVE) {
                    tournament.update();
                    updatedCount++;
                }
            }
            debugLog("Force updated " + updatedCount + " active tournament(s)");
        });
    }

    /**
     * Handles force rejoin event - adds all online players to the tournament
     */
    private void handleForceRejoin(JsonObject json) {
        String tournamentId = json.get("tournament").getAsString();

        debugLog("Received force rejoin request for tournament " + tournamentId);

        // Execute on main thread
        Bukkit.getScheduler().runTask(plugin, () -> {
            Optional<net.zithium.tournaments.tournament.Tournament> optionalTournament = 
                plugin.getTournamentManager().getTournament(tournamentId);

            if (optionalTournament.isEmpty()) {
                debugLog("Tournament " + tournamentId + " not found for force rejoin");
                return;
            }

            net.zithium.tournaments.tournament.Tournament tournament = optionalTournament.get();

            // Only process if tournament is active and force rejoin is enabled
            if (tournament.getStatus() != net.zithium.tournaments.tournament.TournamentStatus.ACTIVE 
                || !tournament.isForceRejoin()) {
                return;
            }

            int rejoinedCount = 0;
            for (org.bukkit.entity.Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                // Check if player has permission (if required)
                if (tournament.getParticipationPermission() != null 
                    && !onlinePlayer.hasPermission(tournament.getParticipationPermission())) {
                    continue;
                }

                // Check if player is in a disabled world
                if (tournament.getDisabledWorlds().contains(onlinePlayer.getWorld().getName())) {
                    continue;
                }

                // Check if player's gamemode is disabled
                if (tournament.getDisabledGamemodes().contains(onlinePlayer.getGameMode())) {
                    continue;
                }

                // Add player to tournament if not already participating
                if (!tournament.hasParticipant(onlinePlayer.getUniqueId())) {
                    tournament.addParticipant(onlinePlayer.getUniqueId(), 0, true);
                    
                    // Execute join actions for the player
                    if (tournament.getParticipationActions() != null && !tournament.getParticipationActions().isEmpty()) {
                        plugin.getActionManager().executeActions(onlinePlayer, tournament.getParticipationActions());
                    }
                    
                    rejoinedCount++;
                }
            }

            debugLog("Force rejoined " + rejoinedCount + " player(s) to tournament " + tournamentId);
        });
    }

    @Override
    public void onSubscribe(String channel, int subscribedChannels) {
        plugin.getLogger().info("Subscribed to Redis channel: " + channel);
    }

    @Override
    public void onUnsubscribe(String channel, int subscribedChannels) {
        plugin.getLogger().info("Unsubscribed from Redis channel: " + channel);
    }

    private void debugLog(String message) {
        if (plugin.getConfig().getBoolean("multi_server.sync.debug", false)) {
            plugin.getLogger().info("[Redis Listener] " + message);
        }
    }
}
