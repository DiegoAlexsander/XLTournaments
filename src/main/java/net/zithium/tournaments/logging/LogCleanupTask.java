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
            long currentTime = System.currentTimeMillis();

            // Iterate through tournament directories
            File[] tournamentDirs = logDirectory.listFiles(File::isDirectory);
            
            if (tournamentDirs == null || tournamentDirs.length == 0) {
                return;
            }

            for (File tournamentDir : tournamentDirs) {
                // Iterate through type directories (hourly, daily, end)
                File[] typeDirs = tournamentDir.listFiles(File::isDirectory);
                
                if (typeDirs == null) continue;

                for (File typeDir : typeDirs) {
                    String logType = typeDir.getName().toLowerCase();
                    
                    // Get retention days for this log type
                    int retention = retentionDays.getOrDefault(logType, -1);
                    
                    // Skip if retention is -1 (disabled) or 0 (keep forever)
                    if (retention <= 0) {
                        continue;
                    }

                    // Process log files in this type directory
                    File[] logFiles = typeDir.listFiles((dir, name) -> name.endsWith(".txt"));
                    
                    if (logFiles == null) continue;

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

                            // Get file creation/modification time
                            BasicFileAttributes attrs = Files.readAttributes(logFile.toPath(), BasicFileAttributes.class);
                            long fileTime = attrs.creationTime().toMillis();
                            
                            // Calculate age in days
                            long ageInDays = TimeUnit.MILLISECONDS.toDays(currentTime - fileTime);

                            // Delete if older than retention period
                            if (ageInDays > retention) {
                                if (logFile.delete()) {
                                    plugin.getLogger().fine("Deleted old " + logType + " log: " + tournamentDir.getName() + "/" + logType + "/" + logFile.getName() + " (age: " + ageInDays + " days)");
                                    deletedCount++;
                                }
                            }

                        } catch (IOException e) {
                            plugin.getLogger().log(Level.WARNING, "Failed to check log file: " + logFile.getName(), e);
                        }
                    }

                    // Clean up empty directories
                    if (typeDir.listFiles() != null && typeDir.listFiles().length == 0) {
                        if (typeDir.delete()) {
                            plugin.getLogger().fine("Removed empty directory: " + typeDir.getPath());
                        }
                    }
                }

                // Clean up empty tournament directories
                if (tournamentDir.listFiles() != null && tournamentDir.listFiles().length == 0) {
                    if (tournamentDir.delete()) {
                        plugin.getLogger().fine("Removed empty tournament directory: " + tournamentDir.getName());
                    }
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
     * Force an immediate cleanup check
     */
    public void forceCleanup() {
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, this);
    }
}
