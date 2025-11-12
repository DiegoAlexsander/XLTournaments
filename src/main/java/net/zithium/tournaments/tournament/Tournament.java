/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2023  Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.tournament;

import net.zithium.tournaments.XLTournamentsPlugin;
import net.zithium.tournaments.action.ActionManager;
import net.zithium.tournaments.events.CompletedChallengeEvent;
import net.zithium.tournaments.events.TournamentEndEvent;
import net.zithium.tournaments.events.TournamentStartEvent;
import net.zithium.tournaments.multiserver.MultiServerManager;
import net.zithium.tournaments.objective.XLObjective;
import net.zithium.tournaments.storage.StorageHandler;
import net.zithium.tournaments.utility.TimeUtil;
import net.zithium.tournaments.utility.Timeline;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.scheduler.BukkitTask;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class Tournament {

    private final XLTournamentsPlugin plugin;
    private final ActionManager actionManager;
    private final StorageHandler storageHandler;
    private final String identifier;

    private UUID gameUniqueId;
    private BukkitTask updateTask;
    private TournamentStatus status;
    private ZonedDateTime startDate, endDate;
    private long startTimeMillis, endTimeMillis;
    private ZoneId zoneId;
    private boolean updating;
    private XLObjective objective;
    private Timeline timeline;
    private int leaderboardRefresh;
    private List<String> disabledWorlds;
    private List<GameMode> disabledGamemodes;
    private Map<Integer, List<String>> rewards;
    private boolean challenge;
    private int challengeGoal;
    private List<String> startActions, endActions;

    private boolean automaticParticipation;
    private Permission participationPermission;
    private double participationCost;
    private List<String> participationActions;
    private boolean forceRejoin;  // New: Force players to auto-rejoin when tournament restarts
    private final Map<UUID, Integer> participants;
    private Map<UUID, Integer> sortedParticipants;

    private final Map<String, Object> meta;

    Tournament(XLTournamentsPlugin plugin, String identifier) {
        this.plugin = plugin;
        this.identifier = identifier;
        this.actionManager = plugin.getActionManager();
        this.storageHandler = plugin.getStorageManager().getStorageHandler();
        this.participants = new ConcurrentHashMap<>();
        this.sortedParticipants = new LinkedHashMap<>();
        this.challenge = false;
        this.challengeGoal = -1;
        this.leaderboardRefresh = 60;
        this.automaticParticipation = false;
        this.forceRejoin = false;  // Default: don't force rejoin
        this.updating = false;
        this.participationCost = 0.0;
        this.participationActions = new ArrayList<>();
        this.disabledWorlds = new ArrayList<>();
        this.disabledGamemodes = new ArrayList<>();
        this.rewards = new HashMap<>();
        this.startActions = new ArrayList<>();
        this.endActions = new ArrayList<>();
        this.meta = new HashMap<>();
    }

    public void updateStatus() {
        if (timeline != Timeline.SPECIFIC) {
            startDate = TimeUtil.getStartTime(timeline, zoneId);
            endDate = TimeUtil.getEndTime(timeline, zoneId);
        }

        startTimeMillis = startDate.toInstant().toEpochMilli();
        endTimeMillis = endDate.toInstant().toEpochMilli();

        if (TimeUtil.isWaiting(startDate)) {
            status = TournamentStatus.WAITING;
        } else if (!TimeUtil.isWaiting(startDate) && !TimeUtil.isEnded(endDate)) {
            status = TournamentStatus.ACTIVE;
        } else if (TimeUtil.isEnded(endDate)) {
            status = TournamentStatus.ENDED;
        }
    }

    /**
     * Starts the tournament, initializing necessary tasks and triggering associated actions.
     *
     * @param clearParticipants Should all tournament participants be cleared when this method is called.
     */
    public void start(boolean clearParticipants) {
        if (debug()) plugin.getLogger().log(Level.INFO, "Executing tournament start.");
        
        // Multi-server: Only master can start tournaments with lifecycle events
        MultiServerManager multiServerManager = plugin.getMultiServerManager();
        boolean isMultiServer = multiServerManager != null && multiServerManager.isEnabled();
        boolean isMaster = multiServerManager != null && multiServerManager.isMasterServer();
        
        if (isMultiServer && !isMaster && clearParticipants) {
            // Non-master servers don't initiate starts, they react to Pub/Sub
            if (debug()) plugin.getLogger().log(Level.WARNING, "Non-master server attempted to start tournament. Use master server!");
            return;
        }
        
        // If it's the first time, asynchronously clear participants.
        if (clearParticipants) {
            if (debug()) plugin.getLogger().log(Level.INFO, "Clearing tournament participants.");
            // Don't publish tournament clear event when starting - this would confuse slaves
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> this.clearParticipants(false));

            // If there are start actions defined, execute them for all online players.
            if (!startActions.isEmpty()) {
                if (debug()) plugin.getLogger().log(Level.INFO, "Executing start actions.");
                Bukkit.getScheduler().runTask(plugin, () -> actionManager.executeActions(null, startActions));
            }
        }

        // Set the tournament status to ACTIVE.
        status = TournamentStatus.ACTIVE;

        gameUniqueId = UUID.randomUUID();
        
        // Multi-server: Clear reward delivery tracking for new tournament instance (ALWAYS clear rewards on start)
        if (isMultiServer && isMaster) {
            if (debug()) plugin.getLogger().log(Level.INFO, "Clearing reward delivery tracking for new tournament");
            multiServerManager.clearRewardDeliveryTracking(identifier);
        }

        // Reset tournament log tracking for new tournament instance
        if (plugin.getTournamentLogTask() != null) {
            plugin.getTournamentLogTask().resetTournament(identifier);
            if (debug()) plugin.getLogger().log(Level.INFO, "Reset tournament log tracking for " + identifier);
        }

        // Schedule a task to periodically update the tournament (asynchronously).
        updateTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, () -> {
            // If not already updating, perform the update.
            if (!isUpdating()) update();
        }, 0, leaderboardRefresh * 20L);

        // Multi-server: Publish lifecycle event to network (always notify slaves)
        if (isMultiServer && isMaster) {
            multiServerManager.publishLifecycleEvent("START", identifier);
            multiServerManager.publishStateChange(identifier, "ACTIVE");
        }

        // Trigger a TournamentStartEvent to notify other plugins.
        Bukkit.getScheduler().runTask(plugin, () ->
                Bukkit.getPluginManager().callEvent(new TournamentStartEvent(this))
        );
        
        // Force rejoin: Automatically add all online players when tournament starts/restarts
        if (forceRejoin) {
            if (debug()) plugin.getLogger().log(Level.INFO, "Force rejoin enabled - adding all online players to tournament " + identifier);
            
            // Multi-server: Publish force rejoin event to all servers (including this one via Redis)
            if (isMultiServer && isMaster) {
                multiServerManager.publishForceRejoin(identifier);
                // Master server will receive its own event via Redis and execute then
                // This prevents duplicate execution
                if (debug()) plugin.getLogger().log(Level.INFO, "Published force rejoin event to Redis (will execute via listener)");
            } else if (!isMultiServer) {
                // Single server mode: execute directly
                executeForceRejoin();
            }
            // Slave servers will receive the event via Redis listener
        }
        
        if (debug()) plugin.getLogger().log(Level.INFO, "Tournament has been started.");
    }

    /**
     * Executes the force rejoin logic - adds all eligible online players to the tournament
     * Called either directly (single server) or via Redis listener (multi-server)
     */
    public void executeForceRejoin() {
        if (debug()) plugin.getLogger().log(Level.INFO, "Executing force rejoin for tournament " + identifier);
        
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            int rejoinedCount = 0;
            for (org.bukkit.entity.Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                // Check if player has permission (if required)
                if (participationPermission != null && !onlinePlayer.hasPermission(participationPermission)) {
                    continue;
                }
                
                // Check if player is in a disabled world
                if (disabledWorlds.contains(onlinePlayer.getWorld().getName())) {
                    continue;
                }
                
                // Check if player's gamemode is disabled
                if (disabledGamemodes.contains(onlinePlayer.getGameMode())) {
                    continue;
                }
                
                // Add player to tournament if not already participating
                if (!participants.containsKey(onlinePlayer.getUniqueId())) {
                    addParticipant(onlinePlayer.getUniqueId(), 0, true);
                    
                    // Execute join actions for the player
                    if (participationActions != null && !participationActions.isEmpty()) {
                        actionManager.executeActions(onlinePlayer, participationActions);
                    }
                    
                    rejoinedCount++;
                    if (debug()) plugin.getLogger().log(Level.INFO, "Force rejoined player: " + onlinePlayer.getName());
                }
            }
            if (debug()) plugin.getLogger().log(Level.INFO, "Force rejoined " + rejoinedCount + " player(s) to tournament " + identifier + " on this server");
        }, 20L);  // Wait 1 second after start to ensure everything is initialized
        
        if (debug()) plugin.getLogger().log(Level.INFO, "Tournament has been started.");
    }


    /**
     * Stops the tournament if it is currently active. This method cancels any ongoing update tasks,
     * processes rewards for participants, triggers the TournamentEndEvent if applicable,
     * executes end actions, and clears all participant data.
     * If the tournament is not in an active state, this method does nothing.
     *
     * @throws IllegalStateException if the tournament is in an invalid state for stopping.
     * @see TournamentEndEvent
     */
    public void stop() {
        if (debug()) plugin.getLogger().log(Level.INFO, "Executing tournament stop.");
        if (status != TournamentStatus.ACTIVE) throw new IllegalStateException("Attempted to stop a Tournament that is not ACTIVE");
        
        // Multi-server: Only master server can stop and distribute rewards
        MultiServerManager multiServerManager = plugin.getMultiServerManager();
        boolean isMultiServer = multiServerManager != null && multiServerManager.isEnabled();
        boolean isMaster = multiServerManager != null && multiServerManager.isMasterServer();
        
        if (isMultiServer && !isMaster) {
            // Non-master servers only update state, don't distribute rewards
            if (debug()) plugin.getLogger().log(Level.INFO, "Non-master server stopping tournament (state only).");
            status = TournamentStatus.ENDED;
            if (updateTask != null) updateTask.cancel();
            
            // Clear ONLY local participants (memory), don't touch Redis or MySQL
            // Master server will handle clearing Redis after distributing rewards
            participants.clear();
            sortedParticipants.clear();
            if (debug()) plugin.getLogger().log(Level.INFO, "Cleared local participants on non-master server (memory only).");
            
            return;
        }
        
        // Acquire distributed lock for safe shutdown
        if (isMultiServer && !multiServerManager.acquireTournamentLock(identifier, 30)) {
            plugin.getLogger().warning("Failed to acquire lock for stopping tournament " + identifier);
            return;
        }
        
        try {
            if (debug()) plugin.getLogger().log(Level.INFO, "[STOP DEBUG] Entered try block - Master server stopping tournament");
            
            if (updateTask != null) updateTask.cancel();
            if (debug()) plugin.getLogger().log(Level.INFO, "[STOP DEBUG] Calling update() method");
            update();

            // Multi-server: Get final leaderboard from Redis
            if (debug()) plugin.getLogger().log(Level.INFO, "[STOP DEBUG] About to fetch leaderboard from Redis. isMultiServer=" + isMultiServer);
            if (isMultiServer) {
                Map<UUID, Integer> syncedLeaderboard = multiServerManager.getSyncedLeaderboard(identifier);
                if (debug()) plugin.getLogger().log(Level.INFO, "[STOP DEBUG] Fetched leaderboard from Redis: " + syncedLeaderboard.size() + " players");
                if (!syncedLeaderboard.isEmpty()) {
                    sortedParticipants = syncedLeaderboard;
                    if (debug()) plugin.getLogger().log(Level.INFO, "[STOP DEBUG] Updated sortedParticipants with Redis data");
                }
            }

            // CRITICAL: Create end log BEFORE changing status to ENDED
            // This ensures the log captures the final state with all participants
            // Must be synchronous to complete BEFORE Redis cleanup
            if (plugin.getTournamentLogger() != null && plugin.getTournamentLogger().isEnabled()) {
                if (debug()) plugin.getLogger().log(Level.INFO, "[LOG DEBUG] Creating tournament end log (synchronous)");
                try {
                    plugin.getTournamentLogger().logTournament(this, net.zithium.tournaments.logging.TournamentLogger.LogType.END);
                } catch (Exception e) {
                    plugin.getLogger().warning("Failed to create tournament end log: " + e.getMessage());
                }
            }

            // Now set status to ENDED
            status = TournamentStatus.ENDED;

            if (debug()) plugin.getLogger().log(Level.INFO, "[STOP DEBUG] Calling TournamentEndEvent");
            Bukkit.getPluginManager().callEvent(new TournamentEndEvent(this, new TournamentData(identifier, gameUniqueId, new LinkedHashMap<>(sortedParticipants))));

            if (debug()) plugin.getLogger().log(Level.INFO, "[Reward Debug] Challenge mode: " + challenge + ", Rewards size: " + rewards.size() + ", Sorted participants: " + sortedParticipants.size());

            if (challenge) {
                // Publish lifecycle event for challenges too
                if (isMultiServer) {
                    multiServerManager.publishLifecycleEvent("STOP", identifier);
                    multiServerManager.publishStateChange(identifier, "ENDED");
                }
                return;
            }

            // Distribute rewards (ONLY on master server)
            if (debug()) plugin.getLogger().log(Level.INFO, "[Reward Debug] Starting reward distribution for " + rewards.size() + " positions");
            for (int position : rewards.keySet()) {
                if (debug()) plugin.getLogger().log(Level.INFO, "[Reward Debug] Processing position " + position);
                OfflinePlayer player = getPlayerFromPosition(position);
                if (debug()) plugin.getLogger().log(Level.INFO, "[Reward Debug] Player for position " + position + ": " + (player != null ? player.getName() : "NULL"));
                if (player == null) continue;
                
                // Multi-server: Check if reward was already delivered
                if (isMultiServer && multiServerManager.isRewardDelivered(identifier, player.getUniqueId(), position)) {
                    if (debug()) plugin.getLogger().log(Level.INFO, "Reward already delivered to " + player.getName() + " for position " + position);
                    continue;
                }
                
                if (player.isOnline()) {
                    Bukkit.getScheduler().runTask(plugin, () -> actionManager.executeActions(player.getPlayer(), rewards.get(position)));
                    if (debug()) plugin.getLogger().log(Level.INFO, "Executed end actions for " + player.getName() + "(" + player.getUniqueId() + ")");
                } else {
                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        for (String action : rewards.get(position)) {
                            storageHandler.addActionToQueue(player.getUniqueId().toString(), action);
                            if (debug()) plugin.getLogger().log(Level.INFO, "Queued end actions for " + player.getName() + "(" + player.getUniqueId() + ")");
                        }
                    });
                }
                
                // Multi-server: Mark reward as delivered
                if (isMultiServer) {
                    multiServerManager.markRewardDelivered(identifier, player.getUniqueId(), position);
                }
            }

            if (!endActions.isEmpty()) {
                if (debug()) plugin.getLogger().log(Level.INFO, "Executing end actions.");
                Bukkit.getScheduler().runTask(plugin, () -> actionManager.executeActions(null, endActions));
            }
            
            // Multi-server: Publish lifecycle event
            if (isMultiServer) {
                multiServerManager.publishLifecycleEvent("STOP", identifier);
                multiServerManager.publishStateChange(identifier, "ENDED");
            }
            
            if (debug()) plugin.getLogger().log(Level.INFO, "Tournament has been stopped.");

            // Delay clearing participants to ensure all rewards are distributed first
            // This is critical for automatic tournament endings where rewards are scheduled asynchronously
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                clearParticipants();
                
                // Multi-server: Clear tournament data from Redis after participants are cleared
                if (isMultiServer) {
                    multiServerManager.clearTournamentData(identifier);
                    if (debug()) plugin.getLogger().log(Level.INFO, "Cleared tournament data from Redis for " + identifier);
                }
            }, 40L);  // Wait 2 seconds (40 ticks) for all scheduled rewards to execute
            
        } finally {
            // Always release lock
            if (isMultiServer) {
                multiServerManager.releaseTournamentLock(identifier);
            }
        }
    }

    /**
     * Updates the tournament's participant information, including their scores or rankings,
     * and refreshes the list of sorted participants based on the updated data.
     * This method sets a flag to prevent concurrent updates while it's running.
     * It should be called periodically to ensure accurate participant data.
     */
    public void update() {
        updating = true;

        sortedParticipants.clear();
        for (Map.Entry<UUID, Integer> entry : participants.entrySet()) {
            storageHandler.updateParticipant(getIdentifier(), entry.getKey(), entry.getValue());
        }

        sortedParticipants = storageHandler.getTopPlayers(identifier);
        updating = false;
    }

    /**
     * Clears all participants from the target tournament.
     */
    public void clearParticipants() {
        clearParticipants(true);
    }

    /**
     * Clear all participants from the tournament and storage
     * @param publishClearEvent Whether to publish the tournament clear event to other servers
     */
    public void clearParticipants(boolean publishClearEvent) {
        if (debug()) plugin.getLogger().log(Level.INFO, "Clearing participants for " + identifier);
        participants.clear();
        sortedParticipants.clear();
        storageHandler.clearParticipants(identifier);
        
        // Multi-server: Clear all scores from Redis and notify all servers
        MultiServerManager multiServerManager = plugin.getMultiServerManager();
        if (multiServerManager != null && multiServerManager.isEnabled()) {
            multiServerManager.clearTournamentScores(identifier);
            if (publishClearEvent) {
                multiServerManager.publishTournamentClear(identifier);
                if (debug()) plugin.getLogger().log(Level.INFO, "[Redis Debug] Cleared all scores and published tournament clear event for " + identifier);
            } else {
                if (debug()) plugin.getLogger().log(Level.INFO, "[Redis Debug] Cleared all scores (no publish event) for " + identifier);
            }
        }
    }

    public void clearParticipant(UUID uuid) {
        participants.remove(uuid);
        sortedParticipants.remove(uuid);
        storageHandler.clearParticipant(identifier, uuid);
        
        // Multi-server: Clear from Redis cache and notify other servers
        MultiServerManager multiServerManager = plugin.getMultiServerManager();
        if (multiServerManager != null && multiServerManager.isEnabled()) {
            multiServerManager.clearPlayerScore(identifier, uuid);
            multiServerManager.publishPlayerClear(identifier, uuid);
            if (debug()) plugin.getLogger().log(Level.INFO, "[Redis Debug] Cleared score for " + uuid + " in tournament " + identifier);
        }
    }

    // Start of TournamentFactory methods //
    void setObjective(XLObjective objective) {
        this.objective = objective;
    }

    void setChallenge(boolean challenge) {
        this.challenge = challenge;
    }

    void setChallengeGoal(int amount) {
        this.challengeGoal = amount;
    }

    void setTimeline(Timeline timeline) {
        this.timeline = timeline;
    }

    void setStartDate(ZonedDateTime startDate) {
        this.startDate = startDate;
    }

    void setEndDate(ZonedDateTime endDate) {
        this.endDate = endDate;
    }

    void setUpdateTime(int time) {
        if (time < 10) time = 10;
        this.leaderboardRefresh = time;
    }

    void setAutomaticParticipation(boolean value) {
        this.automaticParticipation = value;
    }

    void setParticipationCost(double value) {
        this.participationCost = value;
    }

    void setParticipationPermission(Permission participationPermission) {
        this.participationPermission = participationPermission;
    }

    void setParticipationActions(List<String> actions) {
        this.participationActions = actions;
    }

    void setDisabledWorlds(List<String> worlds) {
        this.disabledWorlds = worlds;
    }

    void setDisabledGamemodes(List<GameMode> gamemodes) {
        this.disabledGamemodes = gamemodes;
    }

    void setRewards(Map<Integer, List<String>> rewards) {
        this.rewards = rewards;
    }

    void setStartActions(List<String> startActions) {
        this.startActions = startActions;
    }

    void setEndActions(List<String> endActions) {
        this.endActions = endActions;
    }

    void setZoneId(ZoneId zoneId) {
        this.zoneId = zoneId;
    }

    void setForceRejoin(boolean forceRejoin) {
        this.forceRejoin = forceRejoin;
    }

    // End of TournamentFactory methods //

    public String getTimeRemaining() {
        if (status == TournamentStatus.ACTIVE) {
            return TimeUtil.getStringBetweenDates(endDate);
        } else if (status == TournamentStatus.WAITING) {
            return TimeUtil.getStringBetweenDates(startDate);
        }
        return "N/A";
    }

    public int getPosition(UUID uuid) {
        if (sortedParticipants.containsKey(uuid)) {
            return (new ArrayList<>(sortedParticipants.keySet())).indexOf(uuid) + 1;
        }
        return 0;
    }

    public int getScore(UUID uuid) {
        return participants.getOrDefault(uuid, 0);
    }

    /**
     * Gets the OfflinePlayer associated with the specified position in the tournament.
     *
     * @param position The position in the tournament (1 for first place, 2 for second, etc.).
     * @return The OfflinePlayer associated with the given position or null if not found.
     */
    public OfflinePlayer getPlayerFromPosition(int position) {
        if (position < 1 || position > sortedParticipants.size()) return null;
        int count = 1;
        for (UUID uuid : sortedParticipants.keySet()) {
            if (count == position) {
                return Bukkit.getOfflinePlayer(uuid);
            }
            count++;
        }
        return null;
    }

    /**
     * Retrieves the score of the participant at the specified position in the sorted list of participants.
     * The position should be within the valid range of 1 to the size of the sorted participant list.
     *
     * @param position The position of the participant in the sorted list.
     * @return The score of the participant at the given position, or 0 if the position is invalid or the score is non-positive.
     */
    public int getScoreFromPosition(int position) {
        // Check if the specified position is out of bounds or non-positive.
        if (position < 1 || position > sortedParticipants.size()) {
            return 0;
        }

        // Get the UUID of the participant at the specified position.
        UUID uuid = (UUID) sortedParticipants.keySet().toArray()[position - 1];

        // Get the score of the participant at the specified position.
        int score = sortedParticipants.get(uuid);

        // Return the score (positive or 0).
        return Math.max(0, score);
    }

    /**
     * Adds a tournament participant.
     *
     * @param uuid           The target's uuid
     * @param score          The score to add to the target
     * @param insertDatabase Insert into the database true/false
     */

    public void addParticipant(UUID uuid, int score, boolean insertDatabase) {
        if (debug()) plugin.getLogger().log(Level.INFO, "[DEBUG] Adding " + uuid + " to a tournament");

        synchronized (participants) {
            participants.put(uuid, score);
        }
        if (insertDatabase) {
            storageHandler.addParticipant(getIdentifier(), uuid);
        }
    }

    public void addScore(UUID uuid, int amount) {
        addScore(uuid, amount, false);
    }

    public void addScore(UUID uuid, int amount, boolean replace) {
        addScore(uuid, amount, replace, true);
    }
    
    /**
     * Adds or sets a score for a player
     * @param uuid Player UUID
     * @param amount Score amount
     * @param replace If true, replace the score; if false, add to existing score
     * @param syncToRedis If true, sync to Redis (for local score changes); if false, skip sync (for remote updates)
     */
    public void addScore(UUID uuid, int amount, boolean replace, boolean syncToRedis) {
        int newScore;
        if (participants.containsKey(uuid)) {
            newScore = replace ? amount : participants.get(uuid) + amount;
            participants.put(uuid, newScore);
        } else {
            newScore = amount;
            participants.put(uuid, amount);
        }
        
        // Multi-server: Sync score to Redis network (only if syncToRedis is true)
        if (syncToRedis) {
            MultiServerManager multiServerManager = plugin.getMultiServerManager();
            if (multiServerManager != null && multiServerManager.isEnabled()) {
                multiServerManager.syncScoreToNetwork(identifier, uuid, newScore);
            }
        }

        if (hasFinishedChallenge(uuid)) {
            storageHandler.updateParticipant(getIdentifier(), uuid, participants.get(uuid));

            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                int position = getPlayersCompletedChallenge();
                Player player = Bukkit.getPlayer(uuid);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (rewards.containsKey(position)) {
                        actionManager.executeActions(player, rewards.get(position));
                    }

                    Bukkit.getPluginManager().callEvent(new CompletedChallengeEvent(player, position, this));
                });
            });
        }
    }

    public int getPlayersCompletedChallenge() {
        return storageHandler.getTopPlayersByScore(identifier, challengeGoal).size();
    }

    public String getStartDay() {
        return TimeUtil.getDay(startDate);
    }

    public String getEndDay() {
        return TimeUtil.getDay(endDate);
    }

    public String getStartMonth() {
        return TimeUtil.getMonthName(startDate);
    }

    public String getStartMonthNumber() {
        return TimeUtil.getMonthNumber(startDate);
    }

    public String getEndMonthNumber() {
        return TimeUtil.getMonthNumber(endDate);
    }

    public String getEndMonth() {
        return TimeUtil.getMonthName(endDate);
    }

    public boolean isParticipant(UUID uuid) {
        return participants.containsKey(uuid);
    }

    public Map<UUID, Integer> getParticipants() {
        return participants;
    }

    public boolean hasFinishedChallenge(UUID uuid) {
        return challenge && participants.get(uuid) >= challengeGoal;
    }

    public void removeParticipant(UUID uuid) {
        participants.remove(uuid);
    }

    public Map<UUID, Integer> getSortedParticipants() {
        return sortedParticipants;
    }

    public double getParticipationCost() {
        return participationCost;
    }

    public Permission getParticipationPermission() {
        return participationPermission;
    }

    public boolean isAutomaticParticipation() {
        return automaticParticipation;
    }

    public List<String> getParticipationActions() {
        return participationActions;
    }

    public boolean hasParticipant(UUID uuid) {
        return participants.containsKey(uuid);
    }

    public String getIdentifier() {
        return identifier;
    }

    public boolean isChallenge() {
        return challenge;
    }

    public int getChallengeGoal() {
        return challengeGoal;
    }

    public XLObjective getObjective() {
        return objective;
    }

    public Timeline getTimeline() {
        return timeline;
    }

    public int getLeaderboardRefresh() {
        return leaderboardRefresh;
    }

    public TournamentStatus getStatus() {
        return status;
    }

    public List<String> getDisabledWorlds() {
        return disabledWorlds;
    }

    public List<GameMode> getDisabledGamemodes() {
        return disabledGamemodes;
    }

    public Object getMeta(String identifier) {
        return meta.get(identifier);
    }

    public void setMeta(String identifier, Object data) {
        meta.put(identifier, data);
    }

    public Map<String, Object> getMeta() {
        return meta;
    }

    public boolean hasMeta(String identifier) {
        return meta.containsKey(identifier);
    }

    public boolean isUpdating() {
        return updating;
    }

    public ZoneId getZoneId() {
        return zoneId;
    }

    public ZonedDateTime getStartDate() {
        return startDate;
    }

    public ZonedDateTime getEndDate() {
        return endDate;
    }

    public BukkitTask getUpdateTask() {
        return updateTask;
    }

    public long getEndTimeMillis() {
        return endTimeMillis;
    }

    public long getStartTimeMillis() {
        return startTimeMillis;
    }

    public void setStatus(TournamentStatus status) {
        this.status = status;
    }
    
    /**
     * Updates sorted participants from synced data (used by multi-server)
     */
    public void updateSortedParticipantsFromSync(Map<UUID, Integer> syncedData) {
        this.sortedParticipants = new LinkedHashMap<>(syncedData);
    }

    public boolean isForceRejoin() {
        return forceRejoin;
    }

    public boolean debug() {
        return XLTournamentsPlugin.isDebugMode();
    }
}
