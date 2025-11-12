package net.zithium.tournaments;

import dev.triumphteam.gui.guis.BaseGui;
import net.zithium.tournaments.action.ActionManager;
import net.zithium.tournaments.command.TournamentsCommand;
import net.zithium.tournaments.config.ConfigHandler;
import net.zithium.tournaments.discord.WebhookListener;
import net.zithium.tournaments.hook.HookManager;
import net.zithium.tournaments.hook.hooks.PlaceholderAPIHook;
import net.zithium.tournaments.logging.LogCleanupTask;
import net.zithium.tournaments.logging.TournamentLogTask;
import net.zithium.tournaments.logging.TournamentLogger;
import net.zithium.tournaments.menu.MenuManager;
import net.zithium.tournaments.multiserver.MultiServerManager;
import net.zithium.tournaments.multiserver.RedisManager;
import net.zithium.tournaments.multiserver.ScoreSyncTask;
import net.zithium.tournaments.objective.ObjectiveManager;
import net.zithium.tournaments.objective.XLObjective;
import net.zithium.tournaments.storage.StorageManager;
import net.zithium.tournaments.tournament.Tournament;
import net.zithium.tournaments.tournament.TournamentManager;
import net.zithium.tournaments.config.Messages;
import me.mattstudios.mf.base.CommandManager;
import org.bstats.bukkit.Metrics;
import org.bukkit.Bukkit;
import org.bukkit.entity.HumanEntity;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.stream.Collectors;

public final class XLTournamentsPlugin extends JavaPlugin implements XLTournamentsAPI {

    private ActionManager actionManager;
    private StorageManager storageManager;
    private TournamentManager tournamentManager;
    private ObjectiveManager objectiveManager;
    private MenuManager menuManager;
    private HookManager hookManager;
    private RedisManager redisManager;
    private MultiServerManager multiServerManager;
    private ScoreSyncTask scoreSyncTask;
    private TournamentLogger tournamentLogger;
    private TournamentLogTask tournamentLogTask;
    private LogCleanupTask logCleanupTask;
    private static boolean debugMode;

    private ConfigHandler messagesFile, menuFile;

    @Override
    public void onEnable() {
        getLogger().info("");
        getLogger().info("\\/|      XLTournaments v" + getDescription().getVersion());
        getLogger().info("/\\|_     Author: " + getDescription().getAuthors());
        getLogger().info("         Copyright (c) Zithium Studios 2023. All Rights Reserved.");
        getLogger().info("");
        getLogger().info("Loading plugin..");

        loadMetrics();


        saveDefaultConfig();
        (messagesFile = new ConfigHandler(this, "messages")).saveDefaultConfig();
        (menuFile = new ConfigHandler(this, "menu")).saveDefaultConfig();
        Messages.setConfiguration(messagesFile.getConfig());

        (hookManager = new HookManager(this)).onEnable();
        (storageManager = new StorageManager(this)).onEnable();
        (actionManager = new ActionManager(this)).onEnable();
        
        // Initialize multi-server components
        if (getConfig().getBoolean("multi_server.enabled", false)) {
            getLogger().info("Initializing multi-server mode...");
            
            // Validate MySQL is being used
            String storageType = getConfig().getString("storage.type", "SQLITE");
            if (!storageType.equalsIgnoreCase("MYSQL")) {
                getLogger().severe("=================================================");
                getLogger().severe("ERROR: Multi-server mode requires MYSQL storage!");
                getLogger().severe("Please set storage.type to MYSQL in config.yml");
                getLogger().severe("Multi-server mode will be DISABLED.");
                getLogger().severe("=================================================");
                getConfig().set("multi_server.enabled", false);
            } else {
                redisManager = new RedisManager(this);
                redisManager.onEnable();
                
                multiServerManager = new MultiServerManager(this, redisManager);
                
                // Start score sync task
                if (multiServerManager.isEnabled()) {
                    int pushInterval = getConfig().getInt("multi_server.sync.score_push_interval", 100);
                    scoreSyncTask = new ScoreSyncTask(this, multiServerManager);
                    scoreSyncTask.runTaskTimerAsynchronously(this, pushInterval, pushInterval);
                    getLogger().info("Score sync task started (interval: " + (pushInterval / 20) + "s)");
                }
            }
        }

        objectiveManager = new ObjectiveManager(this);
        tournamentManager = new TournamentManager(this);
        menuManager = new MenuManager(this);

        // Initialize tournament logging system
        tournamentLogger = new TournamentLogger(this);
        if (tournamentLogger.isEnabled()) {
            tournamentLogTask = new TournamentLogTask(this, tournamentLogger);
            tournamentLogTask.runTaskTimerAsynchronously(this, 20L * 60L, 20L * 60L); // Check every minute
            getLogger().info("Tournament logging system started.");
            
            // Initialize log cleanup task
            if (getConfig().getBoolean("tournament_logging.cleanup.enabled", true)) {
                logCleanupTask = new LogCleanupTask(this, tournamentLogger.getLogDirectory());
                
                // Get cleanup interval in hours (default: 24 hours)
                int cleanupInterval = getConfig().getInt("tournament_logging.cleanup.check_interval", 24);
                long intervalTicks = 20L * 60L * 60L * cleanupInterval; // Convert hours to ticks
                
                // Start cleanup task (first run after 1 hour, then every X hours)
                logCleanupTask.runTaskTimerAsynchronously(this, 20L * 60L * 60L, intervalTicks);
                getLogger().info("Tournament log cleanup task started (interval: " + cleanupInterval + " hours).");
            }
        }

        // Load Command Manager
        CommandManager commandManager = new CommandManager(this, true);
        commandManager.getMessageHandler().register("cmd.no.permission", Messages.NO_PERMISSION::send);
        commandManager.getCompletionHandler().register("#tournaments", input -> tournamentManager.getTournaments().stream().map(Tournament::getIdentifier).collect(Collectors.toList()));

        // Register commands
        commandManager.register(new TournamentsCommand(this));

        setDebugMode();

        getLogger().info("");

        if (getConfig().getBoolean("discord_webhook.enable", false)) {
            new WebhookListener(this);
        }

        Bukkit.getScheduler().scheduleSyncDelayedTask(this, () -> {
            objectiveManager.onEnable();
            tournamentManager.onEnable();

            if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
                new PlaceholderAPIHook(this).register();
            }
        });
    }

    @Override
    public void onDisable() {
        Bukkit.getOnlinePlayers().stream().filter(player -> player.getOpenInventory().getTopInventory().getHolder() instanceof BaseGui).forEach(HumanEntity::closeInventory);

        // Stop tournament log task
        if (tournamentLogTask != null) {
            tournamentLogTask.cancel();
            getLogger().info("Tournament logging task stopped.");
        }

        // Stop log cleanup task
        if (logCleanupTask != null) {
            logCleanupTask.cancel();
            getLogger().info("Tournament log cleanup task stopped.");
        }

        // Stop score sync task
        if (scoreSyncTask != null) {
            scoreSyncTask.cancel();
            scoreSyncTask.forceFlush(); // Flush any pending updates
            getLogger().info("Score sync task stopped and flushed.");
        }

        if (tournamentManager != null) {
            tournamentManager.onDisable(false);
        }

        if (storageManager != null) {
            storageManager.onDisable();
        }
        
        // Shutdown Redis connection
        if (redisManager != null) {
            redisManager.onDisable();
        }
    }

    public void reload() {
        reloadConfig();
        messagesFile.reload();
        menuFile.reload();
        Messages.setConfiguration(messagesFile.getConfig());
        menuManager = new MenuManager(this);
        setDebugMode();

        tournamentManager.onDisable(true);
        tournamentManager.onEnable();

    }

    private void loadMetrics() {
        if (getConfig().getBoolean("enable_metrics")) {
            getLogger().log(Level.INFO, "Loading bstats metrics.");
            int pluginId = 19726;
            @SuppressWarnings("unused")
            Metrics metrics = new Metrics(this, pluginId);
        }
        getLogger().log(Level.INFO, "Metrics are disabled.");
    }

    public HookManager getHookManager() {
        return hookManager;
    }

    public ActionManager getActionManager() {
        return actionManager;
    }

    public StorageManager getStorageManager() {
        return storageManager;
    }

    public MenuManager getMenuManager() {
        return menuManager;
    }

    public TournamentManager getTournamentManager() {
        return tournamentManager;
    }

    public ObjectiveManager getObjectiveManager() {
        return objectiveManager;
    }
    
    public RedisManager getRedisManager() {
        return redisManager;
    }
    
    public MultiServerManager getMultiServerManager() {
        return multiServerManager;
    }
    
    public ScoreSyncTask getScoreSyncTask() {
        return scoreSyncTask;
    }

    public TournamentLogger getTournamentLogger() {
        return tournamentLogger;
    }

    public TournamentLogTask getTournamentLogTask() {
        return tournamentLogTask;
    }

    public LogCleanupTask getLogCleanupTask() {
        return logCleanupTask;
    }

    public ConfigHandler getMenuFile() {
        return menuFile;
    }

    public ConfigHandler getMessagesFile() {
        return messagesFile;
    }

    public static boolean isDebugMode() {
        return debugMode;
    }

    public void setDebugMode() {
        debugMode = getConfig().getBoolean("debug", false);
    }

    @Override
    public void registerObjective(XLObjective objective) {
        objectiveManager.registerObjective(objective);
    }

    @Override
    public void registerObjective(XLObjective objective, String requiredPlugin) {
        objectiveManager.registerObjective(objective, requiredPlugin);
    }

    @Override
    public Optional<Tournament> getTournament(String identifier) {
        return tournamentManager.getTournament(identifier);
    }

    @Override
    public List<Tournament> getTournaments(){
        return tournamentManager.getTournaments();
    }

}
