/*
 * XLTournaments Plugin
 * Copyright (c) 2020 - 2025 Zithium Studios. All rights reserved.
 */

package net.zithium.tournaments.logging;

import net.zithium.tournaments.XLTournamentsPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Task that automatically deletes old tournament log files based on retention settings
 */
public class LogCleanupTask extends BukkitRunnable {

    private final XLTournamentsPlugin plugin;
    private final File logDirectory;
    private final Map<String, Integer> retentionDays;
    private final boolean deleteEmpty;

    public LogCleanupTask(XLTournamentsPlugin plugin, File logDirectory) {
        this.plugin = plugin;
        this.logDirectory = logDirectory;
        this.deleteEmpty = plugin.getConfig().getBoolean("tournament_logging.cleanup.delete_empty", true);
        
        // Load retention settings for each log type
        this.retentionDays = new HashMap<>();
        retentionDays.put("hourly", plugin.getConfig().getInt("tournament_logging.cleanup.retention.hourly", 7));
        retentionDays.put("daily", plugin.getConfig().getInt("tournament_logging.cleanup.retention.daily", 30));
        retentionDays.put("end", plugin.getConfig().getInt("tournament_logging.cleanup.retention.end", 90));
    }

    @Override
    public void run() {
        if (!logDirectory.exists() || !logDirectory.isDirectory()) {
            return;
        }

        int deletedCount = 0;
        int skippedCount = 0;

        try {
            File[] logFiles = logDirectory.listFiles((dir, name) -> name.endsWith(".txt"));
            
            if (logFiles == null || logFiles.length == 0) {
                return;
            }

            long currentTime = System.currentTimeMillis();

            for (File logFile : logFiles) {
                try {
                    // Check if file is empty and should be deleted
                    if (deleteEmpty && logFile.length() == 0) {
                        if (logFile.delete()) {
                            plugin.getLogger().fine("Deleted empty log file: " + logFile.getName());
                            deletedCount++;
                        }
                        continue;
                    }

                    // Determine log type from filename
                    String fileName = logFile.getName();
                    String logType = extractLogType(fileName);
                    
                    if (logType == null) {
                        skippedCount++;
                        continue;
                    }

                    // Get retention days for this log type
                    int retention = retentionDays.getOrDefault(logType, -1);
                    
                    // Skip if retention is -1 (disabled) or 0 (keep forever)
                    if (retention <= 0) {
                        continue;
                    }

                    // Get file creation/modification time
                    BasicFileAttributes attrs = Files.readAttributes(logFile.toPath(), BasicFileAttributes.class);
                    long fileTime = attrs.creationTime().toMillis();
                    
                    // Calculate age in days
                    long ageInDays = TimeUnit.MILLISECONDS.toDays(currentTime - fileTime);

                    // Delete if older than retention period
                    if (ageInDays > retention) {
                        if (logFile.delete()) {
                            plugin.getLogger().fine("Deleted old " + logType + " log: " + logFile.getName() + " (age: " + ageInDays + " days)");
                            deletedCount++;
                        }
                    }

                } catch (IOException e) {
                    plugin.getLogger().log(Level.WARNING, "Failed to check log file: " + logFile.getName(), e);
                }
            }

            if (deletedCount > 0) {
                plugin.getLogger().info("Tournament log cleanup: Deleted " + deletedCount + " old/empty log file(s)" + 
                    (skippedCount > 0 ? " (skipped " + skippedCount + " unknown files)" : ""));
            }

        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Error during tournament log cleanup", e);
        }
    }

    /**
     * Extracts the log type from filename
     * Expected format: {tournament}_{type}_{date}_{time}.txt
     */
    private String extractLogType(String fileName) {
        // Remove .txt extension
        String nameWithoutExt = fileName.replace(".txt", "");
        
        // Split by underscore
        String[] parts = nameWithoutExt.split("_");
        
        // Look for known log types
        for (String part : parts) {
            String lowerPart = part.toLowerCase();
            if (lowerPart.equals("hourly") || lowerPart.equals("daily") || lowerPart.equals("end")) {
                return lowerPart;
            }
        }
        
        return null;
    }

    /**
     * Force an immediate cleanup check
     */
    public void forceCleanup() {
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, this);
    }
}
