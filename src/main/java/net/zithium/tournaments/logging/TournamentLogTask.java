/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2025 Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.logging;

import net.zithium.tournaments.XLTournamentsPlugin;
import net.zithium.tournaments.tournament.Tournament;
import net.zithium.tournaments.tournament.TournamentStatus;
import org.bukkit.scheduler.BukkitRunnable;

import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * Task that handles periodic tournament logging
 */
public class TournamentLogTask extends BukkitRunnable {

    private final XLTournamentsPlugin plugin;
    private final TournamentLogger logger;
    
    // Track last log times
    private final Map<String, Long> lastHourlyLog;
    private final Map<String, Long> lastDailyLog;
    private int lastHourChecked;
    private int lastDayChecked;

    public TournamentLogTask(XLTournamentsPlugin plugin, TournamentLogger logger) {
        this.plugin = plugin;
        this.logger = logger;
        this.lastHourlyLog = new HashMap<>();
        this.lastDailyLog = new HashMap<>();
        this.lastHourChecked = -1;
        this.lastDayChecked = -1;
    }

    @Override
    public void run() {
        if (!logger.isEnabled()) {
            return;
        }

        ZonedDateTime now = ZonedDateTime.now(logger.getTimezone());
        int currentHour = now.getHour();
        int currentDay = now.getDayOfYear();

        // Check hourly logs
        if (plugin.getConfig().getBoolean("tournament_logging.periodic.hourly.enabled", true)) {
            checkHourlyLogs(currentHour);
        }

        // Check daily logs
        if (plugin.getConfig().getBoolean("tournament_logging.periodic.daily.enabled", true)) {
            checkDailyLogs(now, currentDay);
        }
    }

    /**
     * Checks and creates hourly logs if needed
     */
    private void checkHourlyLogs(int currentHour) {
        int interval = logger.getHourlyInterval();
        
        // Check if we should log this hour
        if (lastHourChecked != currentHour && currentHour % interval == 0) {
            lastHourChecked = currentHour;
            
            // Log all active tournaments
            for (Tournament tournament : plugin.getTournamentManager().getTournaments()) {
                if (tournament.getStatus() != TournamentStatus.ACTIVE) {
                    continue;
                }

                String key = tournament.getIdentifier();
                long lastLog = lastHourlyLog.getOrDefault(key, 0L);
                long currentTime = System.currentTimeMillis();
                
                // Ensure at least 30 minutes passed since last log (prevent duplicates)
                if (currentTime - lastLog > 30 * 60 * 1000) {
                    plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                        logger.logTournament(tournament, TournamentLogger.LogType.HOURLY);
                    });
                    lastHourlyLog.put(key, currentTime);
                }
            }
        }
    }

    /**
     * Checks and creates daily logs if needed
     */
    private void checkDailyLogs(ZonedDateTime now, int currentDay) {
        int interval = logger.getDailyInterval();
        
        // Check if we should log today
        if (lastDayChecked != currentDay && currentDay % interval == 0) {
            // Parse configured time (HH:mm)
            String configTime = logger.getDailyLogTime();
            String[] parts = configTime.split(":");
            
            try {
                int targetHour = Integer.parseInt(parts[0]);
                int targetMinute = Integer.parseInt(parts[1]);
                
                LocalTime currentTime = now.toLocalTime();
                LocalTime targetTime = LocalTime.of(targetHour, targetMinute);
                
                // Check if current time is close to target time (within 1 minute)
                if (Math.abs(currentTime.toSecondOfDay() - targetTime.toSecondOfDay()) <= 60) {
                    lastDayChecked = currentDay;
                    
                    // Log all active tournaments
                    for (Tournament tournament : plugin.getTournamentManager().getTournaments()) {
                        if (tournament.getStatus() != TournamentStatus.ACTIVE) {
                            continue;
                        }

                        String key = tournament.getIdentifier();
                        long lastLog = lastDailyLog.getOrDefault(key, 0L);
                        long currentTimeMillis = System.currentTimeMillis();
                        
                        // Ensure at least 12 hours passed since last log (prevent duplicates)
                        if (currentTimeMillis - lastLog > 12 * 60 * 60 * 1000) {
                            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                                logger.logTournament(tournament, TournamentLogger.LogType.DAILY);
                            });
                            lastDailyLog.put(key, currentTimeMillis);
                        }
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Invalid daily log time format: " + configTime + " (use HH:mm)");
            }
        }
    }

    /**
     * Resets tracking for a specific tournament (call when tournament restarts)
     */
    public void resetTournament(String tournamentId) {
        lastHourlyLog.remove(tournamentId);
        lastDailyLog.remove(tournamentId);
    }
}
