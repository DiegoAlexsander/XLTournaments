/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2025 Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.logging;

import net.zithium.tournaments.XLTournamentsPlugin;
import net.zithium.tournaments.tournament.Tournament;
import org.bukkit.OfflinePlayer;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.time.ZoneId;
import java.util.*;
import java.util.logging.Level;

/**
 * Manages tournament logging to files
 */
public class TournamentLogger {

    private final XLTournamentsPlugin plugin;
    private final File logDirectory;
    private final boolean enabled;
    private final int topPlayersCount;
    private final String fileNameFormat;
    private final SimpleDateFormat dateFormat;
    private final SimpleDateFormat timeFormat;
    private final SimpleDateFormat timestampFormat;
    private final ZoneId timezone;

    public TournamentLogger(XLTournamentsPlugin plugin) {
        this.plugin = plugin;
        this.enabled = plugin.getConfig().getBoolean("tournament_logging.enabled", true);

        if (!enabled) {
            this.logDirectory = null;
            this.topPlayersCount = 5;
            this.fileNameFormat = null;
            this.dateFormat = null;
            this.timeFormat = null;
            this.timestampFormat = null;
            this.timezone = null;
            return;
        }

        // Setup timezone
        ZoneId detectedTimezone;
        boolean autoDetectTimezone = plugin.getConfig().getBoolean("tournament_logging.timezone.automatically_detect", true);
        if (autoDetectTimezone) {
            detectedTimezone = ZoneId.systemDefault();
        } else {
            String timezoneId = plugin.getConfig().getString("tournament_logging.timezone.force_timezone", "GMT");
            try {
                detectedTimezone = ZoneId.of(timezoneId);
            } catch (Exception e) {
                plugin.getLogger().warning("Invalid timezone ID '" + timezoneId + "', using GMT");
                detectedTimezone = ZoneId.of("GMT");
            }
        }
        this.timezone = detectedTimezone;

        // Setup log directory
        String dirPath = plugin.getConfig().getString("tournament_logging.file.directory", "tournament-logs");
        this.logDirectory = new File(plugin.getDataFolder(), dirPath);
        if (!logDirectory.exists()) {
            logDirectory.mkdirs();
        }

        // Setup file naming
        this.topPlayersCount = Math.max(1, Math.min(10, plugin.getConfig().getInt("tournament_logging.top_players_count", 5)));
        this.fileNameFormat = plugin.getConfig().getString("tournament_logging.file.format", "{tournament}_{type}_{date}_{time}.txt");
        
        String dateFmt = plugin.getConfig().getString("tournament_logging.file.date_format", "yyyy-MM-dd");
        String timeFmt = plugin.getConfig().getString("tournament_logging.file.time_format", "HH-mm");
        
        this.dateFormat = new SimpleDateFormat(dateFmt);
        this.timeFormat = new SimpleDateFormat(timeFmt);
        this.timestampFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss z");
        
        // Set timezone for formatters
        this.dateFormat.setTimeZone(TimeZone.getTimeZone(timezone));
        this.timeFormat.setTimeZone(TimeZone.getTimeZone(timezone));
        this.timestampFormat.setTimeZone(TimeZone.getTimeZone(timezone));

        plugin.getLogger().info("Tournament logging system enabled. Timezone: " + timezone.getId());
    }

    /**
     * Logs tournament standings to a file
     *
     * @param tournament Tournament to log
     * @param logType    Type of log (hourly, daily, end)
     */
    public void logTournament(Tournament tournament, LogType logType) {
        if (!enabled) return;

        // Check if this log type is enabled
        if (!isLogTypeEnabled(logType)) {
            return;
        }

        try {
            File logFile = createLogFile(tournament, logType);
            
            // Write log content
            try (PrintWriter writer = new PrintWriter(new FileWriter(logFile))) {
                writeLogHeader(writer, tournament, logType);
                writeTopPlayers(writer, tournament);
                writeLogFooter(writer);
            }

            plugin.getLogger().info("Tournament log created: " + logFile.getName());

        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to create tournament log for " + tournament.getIdentifier(), e);
        }
    }

    /**
     * Checks if a log type is enabled in config
     */
    private boolean isLogTypeEnabled(LogType logType) {
        switch (logType) {
            case HOURLY:
                return plugin.getConfig().getBoolean("tournament_logging.periodic.hourly.enabled", true);
            case DAILY:
                return plugin.getConfig().getBoolean("tournament_logging.periodic.daily.enabled", true);
            case END:
                return plugin.getConfig().getBoolean("tournament_logging.on_tournament_end.enabled", true);
            default:
                return false;
        }
    }

    /**
     * Creates the log file with proper naming and organized directory structure
     * Structure: tournament-logs/{tournament_name}/{log_type}/filename.txt
     */
    private File createLogFile(Tournament tournament, LogType logType) throws IOException {
        Date now = new Date();
        
        // Create organized directory structure: tournament-logs/{tournament}/{type}/
        File tournamentDir = new File(logDirectory, tournament.getIdentifier());
        File typeDir = new File(tournamentDir, logType.name().toLowerCase());
        
        // Create directories if they don't exist
        if (!typeDir.exists()) {
            typeDir.mkdirs();
        }
        
        String fileName = fileNameFormat
                .replace("{tournament}", tournament.getIdentifier())
                .replace("{type}", logType.name().toLowerCase())
                .replace("{date}", dateFormat.format(now))
                .replace("{time}", timeFormat.format(now));

        File logFile = new File(typeDir, fileName);

        return logFile;
    }

    /**
     * Writes the log header
     */
    private void writeLogHeader(PrintWriter writer, Tournament tournament, LogType logType) {
        writer.println("================================================================================");
        writer.println("                      TOURNAMENT LOG - " + tournament.getIdentifier().toUpperCase());
        writer.println("================================================================================");
        writer.println();
        writer.println("Log Type:        " + logType.getDisplayName());
        writer.println("Timestamp:       " + timestampFormat.format(new Date()));
        writer.println("Tournament:      " + tournament.getIdentifier());
        writer.println("Status:          " + tournament.getStatus());
        writer.println("Objective:       " + tournament.getObjective().getIdentifier());
        writer.println("Timeline:        " + tournament.getTimeline());
        
        if (tournament.getStatus() == net.zithium.tournaments.tournament.TournamentStatus.ACTIVE) {
            writer.println("Time Remaining:  " + tournament.getTimeRemaining());
        }
        
        writer.println("Participants:    " + getTotalParticipants(tournament));
        writer.println();
        writer.println("================================================================================");
        writer.println();
    }

    /**
     * Gets total participants count (considering multi-server)
     */
    private int getTotalParticipants(Tournament tournament) {
        int count = tournament.getParticipants().size();
        
        // Multi-server: get from Redis if enabled
        if (plugin.getConfig().getBoolean("multi_server.enabled", false) 
            && plugin.getMultiServerManager() != null) {
            Map<UUID, Integer> leaderboard = plugin.getMultiServerManager().getSyncedLeaderboard(tournament.getIdentifier());
            if (!leaderboard.isEmpty()) {
                count = leaderboard.size();
            }
        }
        
        return count;
    }

    /**
     * Writes the top players section
     */
    private void writeTopPlayers(PrintWriter writer, Tournament tournament) {
        writer.println("TOP " + topPlayersCount + " PLAYERS:");
        writer.println("--------------------------------------------------------------------------------");
        writer.println();
        writer.printf("%-6s %-20s %-15s%n", "Rank", "Player", "Score");
        writer.println("--------------------------------------------------------------------------------");

        // Get sorted participants (considering multi-server)
        Map<UUID, Integer> participants = tournament.getSortedParticipants();
        
        if (participants.isEmpty()) {
            writer.println("  No participants yet.");
        } else {
            int rank = 1;
            for (Map.Entry<UUID, Integer> entry : participants.entrySet()) {
                if (rank > topPlayersCount) break;

                UUID uuid = entry.getKey();
                int score = entry.getValue();
                
                OfflinePlayer player = plugin.getServer().getOfflinePlayer(uuid);
                String playerName = player.getName() != null ? player.getName() : uuid.toString();

                writer.printf("%-6s %-20s %-15s%n", "#" + rank, playerName, score);
                rank++;
            }
        }

        writer.println();
    }

    /**
     * Writes the log footer
     */
    private void writeLogFooter(PrintWriter writer) {
        writer.println("================================================================================");
        writer.println("End of log");
        writer.println("================================================================================");
    }

    /**
     * Gets the hourly log interval
     */
    public int getHourlyInterval() {
        return Math.max(1, plugin.getConfig().getInt("tournament_logging.periodic.hourly.interval", 1));
    }

    /**
     * Gets the daily log interval
     */
    public int getDailyInterval() {
        return Math.max(1, plugin.getConfig().getInt("tournament_logging.periodic.daily.interval", 1));
    }

    /**
     * Gets the daily log time (HH:mm)
     */
    public String getDailyLogTime() {
        return plugin.getConfig().getString("tournament_logging.periodic.daily.time", "23:59");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public ZoneId getTimezone() {
        return timezone;
    }

    public File getLogDirectory() {
        return logDirectory;
    }

    /**
     * Log types
     */
    public enum LogType {
        HOURLY("Hourly Log"),
        DAILY("Daily Log"),
        END("Tournament End");

        private final String displayName;

        LogType(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }
    }
}
