/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2025 Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.multiserver;

import net.zithium.tournaments.XLTournamentsPlugin;
import net.zithium.tournaments.storage.StorageHandler;
import net.zithium.tournaments.tournament.Tournament;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Periodically synchronizes scores between Redis cache and MySQL database
 * Runs batch updates to optimize performance
 */
public class ScoreSyncTask extends BukkitRunnable {

    private final XLTournamentsPlugin plugin;
    private final MultiServerManager multiServerManager;
    private final StorageHandler storageHandler;
    
    // Buffer para acumular updates antes de enviar em batch para o MySQL
    private final Map<String, Map<UUID, Integer>> pendingUpdates;
    private final int batchSize;

    public ScoreSyncTask(XLTournamentsPlugin plugin, MultiServerManager multiServerManager) {
        this.plugin = plugin;
        this.multiServerManager = multiServerManager;
        this.storageHandler = plugin.getStorageManager().getStorageHandler();
        this.pendingUpdates = new ConcurrentHashMap<>();
        this.batchSize = plugin.getConfig().getInt("multi_server.sync.batch_size", 50);
    }

    @Override
    public void run() {
        if (!multiServerManager.isEnabled()) {
            return;
        }

        try {
            // 1. Push local scores to Redis
            pushScoresToRedis();

            // 2. Flush pending updates to MySQL in batches
            flushPendingUpdates();

            // 3. Pull updated leaderboard from Redis
            pullLeaderboardFromRedis();

        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Error during score synchronization", e);
        }
    }

    /**
     * Pushes all active tournament scores to Redis cache
     */
    private void pushScoresToRedis() {
        for (Tournament tournament : plugin.getTournamentManager().getTournaments()) {
            if (tournament.getStatus() != net.zithium.tournaments.tournament.TournamentStatus.ACTIVE) {
                continue;
            }

            String tournamentId = tournament.getIdentifier();
            Map<UUID, Integer> participants = tournament.getParticipants();

            if (participants.isEmpty()) {
                continue;
            }

            // Cache each participant's score in Redis
            for (Map.Entry<UUID, Integer> entry : participants.entrySet()) {
                UUID playerUuid = entry.getKey();
                int score = entry.getValue();

                // Add to pending updates for MySQL
                pendingUpdates
                        .computeIfAbsent(tournamentId, k -> new ConcurrentHashMap<>())
                        .put(playerUuid, score);

                // Push to Redis immediately
                multiServerManager.getRedisManager().cacheScore(tournamentId, playerUuid, score);
            }

            debugLog("Pushed " + participants.size() + " scores to Redis for tournament " + tournamentId);
        }
    }

    /**
     * Flushes pending score updates to MySQL database in batches
     */
    private void flushPendingUpdates() {
        if (pendingUpdates.isEmpty()) {
            return;
        }

        int totalFlushed = 0;

        for (Map.Entry<String, Map<UUID, Integer>> tournamentEntry : pendingUpdates.entrySet()) {
            String tournamentId = tournamentEntry.getKey();
            Map<UUID, Integer> scores = tournamentEntry.getValue();

            if (scores.isEmpty()) {
                continue;
            }

            // Process in batches
            List<Map.Entry<UUID, Integer>> entries = new ArrayList<>(scores.entrySet());
            int batchCount = 0;

            for (int i = 0; i < entries.size(); i += batchSize) {
                int end = Math.min(i + batchSize, entries.size());
                List<Map.Entry<UUID, Integer>> batch = entries.subList(i, end);

                // Update each score in the batch
                for (Map.Entry<UUID, Integer> entry : batch) {
                    storageHandler.updateParticipant(tournamentId, entry.getKey(), entry.getValue());
                    totalFlushed++;
                }

                batchCount++;
            }

            debugLog("Flushed " + scores.size() + " scores to MySQL in " + batchCount + " batches for tournament " + tournamentId);

            // Clear processed updates
            scores.clear();
        }

        if (totalFlushed > 0) {
            debugLog("Total scores flushed to MySQL: " + totalFlushed);
        }
    }

    /**
     * Pulls updated leaderboard from Redis and updates local cache
     */
    private void pullLeaderboardFromRedis() {
        for (Tournament tournament : plugin.getTournamentManager().getTournaments()) {
            if (tournament.getStatus() != net.zithium.tournaments.tournament.TournamentStatus.ACTIVE) {
                continue;
            }

            String tournamentId = tournament.getIdentifier();

            // Get fresh leaderboard from Redis
            Map<UUID, Integer> syncedLeaderboard = multiServerManager.getSyncedLeaderboard(tournamentId);

            if (!syncedLeaderboard.isEmpty()) {
                // Update local sorted participants (this will be used for display)
                tournament.updateSortedParticipantsFromSync(syncedLeaderboard);
                debugLog("Pulled leaderboard from Redis for tournament " + tournamentId + ": " + syncedLeaderboard.size() + " players");
            }
        }
    }

    /**
     * Manually adds a score update to the pending queue
     */
    public void queueScoreUpdate(String tournamentId, UUID playerUuid, int score) {
        pendingUpdates
                .computeIfAbsent(tournamentId, k -> new ConcurrentHashMap<>())
                .put(playerUuid, score);
    }

    /**
     * Forces immediate flush of all pending updates
     */
    public void forceFlush() {
        flushPendingUpdates();
    }

    private void debugLog(String message) {
        if (plugin.getConfig().getBoolean("multi_server.sync.debug", false)) {
            plugin.getLogger().info("[Score Sync] " + message);
        }
    }
}
