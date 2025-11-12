package net.zithium.tournaments.command;

import net.zithium.tournaments.XLTournamentsPlugin;
import net.zithium.tournaments.tournament.Tournament;
import net.zithium.tournaments.tournament.TournamentStatus;
import net.zithium.tournaments.config.Messages;
import me.mattstudios.mf.annotations.*;
import me.mattstudios.mf.base.CommandBase;
import net.zithium.tournaments.utility.ColorUtil;
import net.zithium.tournaments.utility.TextUtil;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Command("tournament")
@SuppressWarnings("unused")
public class TournamentsCommand extends CommandBase {

    private final XLTournamentsPlugin plugin;

    public TournamentsCommand(XLTournamentsPlugin plugin) {
        this.plugin = plugin;
        List<String> aliases = plugin.getConfig().getStringList("command_aliases");
        if (!aliases.isEmpty()) {
            this.setAliases(plugin.getConfig().getStringList("command_aliases"));
        }
    }

    @Default
    public void defaultCommand(final Player player) {
        plugin.getMenuManager().getTournamentGui().openInventory(player);
    }
    
    /**
     * Checks if multi-server is enabled and if this is the master server.
     * If multi-server is enabled but this is NOT the master, sends error message.
     * @return true if allowed to execute, false if should be blocked
     */
    private boolean checkMasterServer(final CommandSender sender) {
        if (plugin.getConfig().getBoolean("multi_server.enabled", false)) {
            boolean isMaster = plugin.getConfig().getBoolean("multi_server.master", false);
            if (!isMaster) {
                String serverId = plugin.getConfig().getString("multi_server.server_id", "unknown");
                Messages.NOT_MASTER_SERVER.send(sender);
                Messages.CURRENT_SERVER.send(sender, "{SERVER}", serverId);
                Messages.MASTER_REQUIRED.send(sender);
                return false;
            }
        }
        return true;
    }

    @SubCommand("help")
    @Permission({"tournaments.admin", "tournaments.command.help"})
    @WrongUsage("&c/tournament help")
    public void helpSubCommand(final CommandSender sender) {
        for (String s : plugin.getMessagesFile().getConfig().getStringList("general.help")) {
            sender.sendMessage(ColorUtil.color(s).replace("{VERSION}", plugin.getDescription().getVersion()));
        }
    }

    @SubCommand("reload")
    @Permission({"tournaments.admin", "tournaments.command.reload"})
    @WrongUsage("&c/tournament reload")
    public void reloadSubCommand(final CommandSender sender) {
        plugin.reload();
        Messages.RELOAD.send(sender);
    }

    @SubCommand("cleanlogs")
    @Permission({"tournaments.admin", "tournaments.command.cleanlogs"})
    @WrongUsage("&c/tournament cleanlogs")
    public void cleanLogsSubCommand(final CommandSender sender) {
        if (plugin.getLogCleanupTask() == null) {
            sender.sendMessage(ColorUtil.color("&cTournament logging system is disabled."));
            return;
        }

        sender.sendMessage(ColorUtil.color("&aStarting tournament log cleanup..."));
        plugin.getLogCleanupTask().forceCleanup();
        sender.sendMessage(ColorUtil.color("&aLog cleanup task started. Check console for details."));
    }

    @SubCommand("about")
    @WrongUsage("&c/tournament about")
    public void aboutSubCommand(final CommandSender sender) {
        sender.sendMessage("");
        sender.sendMessage(ColorUtil.color("&b&lXLTournaments"));
        sender.sendMessage(ColorUtil.color("&bVersion: &fv" + plugin.getDescription().getVersion()));
        sender.sendMessage(ColorUtil.color("&bAuthor: &fZithium Studios"));

        if (!TextUtil.isValidDownload()) {
            sender.sendMessage(ColorUtil.color("&4Registered to: &cFailed to find licensed owner to this plugin. Contact developer to report possible leak (itzsave)."));
        } else if (TextUtil.isMCMarket()) {
            sender.sendMessage(ColorUtil.color("&4Registered to: &chttps://builtbybit.com/members/%%__USER__%%/"));
        } else {
            sender.sendMessage(ColorUtil.color("&4Registered to: &chttps://www.spigotmc.org/members/%%__USER__%%/"));
        }
        sender.sendMessage("");
    }

    @SubCommand("update")
    @Permission({"tournaments.admin", "tournaments.command.update"})
    @WrongUsage("&c/tournament update")
    public void updateSubCommand(final CommandSender sender) {
        // Multi-server: Only master server can force update
        if (!checkMasterServer(sender)) return;
        
        for (Tournament tournament : plugin.getTournamentManager().getTournaments()) {
            if (tournament.getStatus() == TournamentStatus.ACTIVE) {
                tournament.update();
            }
        }
        
        // Multi-server: Notify all servers to update their tournaments
        if (plugin.getConfig().getBoolean("multi_server.enabled", false) 
            && plugin.getMultiServerManager() != null) {
            plugin.getMultiServerManager().publishForceUpdate();
        }
        
        Messages.FORCE_UPDATED_TOURNAMENTS.send(sender);
    }

    @SubCommand("info")
    @Permission({"tournaments.admin", "tournaments.command.info"})
    @WrongUsage("&c/tournament info <tournament>")
    @Completion("#tournaments")
    public void infoSubCommand(final CommandSender sender, final String input) {
        Optional<Tournament> optionalTournament = plugin.getTournamentManager().getTournament(input);
        if (optionalTournament.isEmpty()) {
            sender.sendMessage(ColorUtil.color("&cCould not find tournament with that ID"));
            return;
        }

        Tournament tournament = optionalTournament.get();
        boolean multiServerEnabled = plugin.getConfig().getBoolean("multi_server.enabled", false);

        // Get total participant count (from Redis in multi-server, or local in single-server)
        int totalParticipants = tournament.getParticipants().size();
        if (multiServerEnabled && plugin.getMultiServerManager() != null) {
            Map<UUID, Integer> leaderboard = plugin.getMultiServerManager().getSyncedLeaderboard(tournament.getIdentifier());
            totalParticipants = leaderboard.size();
        }

        sender.sendMessage("");
        sender.sendMessage(ColorUtil.color("&b&lTournament Information"));
        sender.sendMessage("");
        sender.sendMessage(ColorUtil.color("&bIdentifier: &f" + tournament.getIdentifier()));
        sender.sendMessage(ColorUtil.color("&bStatus: &f" + tournament.getStatus().toString()));
        sender.sendMessage(ColorUtil.color("&bParticipants Amount: &f" + totalParticipants));
        sender.sendMessage(ColorUtil.color("&bObjective: &f" + tournament.getObjective().getIdentifier()));
        sender.sendMessage(ColorUtil.color("&bTimeline: &f" + tournament.getTimeline()));
        sender.sendMessage(ColorUtil.color("&bTimezone: &f" + tournament.getZoneId().getId()));
        sender.sendMessage(ColorUtil.color("&bStart Date: &f" + DateTimeFormatter.ofPattern("yyyy/MM/dd - hh:mm:ss").format(tournament.getStartDate())));
        sender.sendMessage(ColorUtil.color("&bEnd Date: &f" + DateTimeFormatter.ofPattern("yyyy/MM/dd - hh:mm:ss").format(tournament.getEndDate())));
        
        // Multi-server: Show enabled servers and worlds instead of disabled_worlds
        if (multiServerEnabled && plugin.getMultiServerManager() != null) {
            Map<String, List<String>> enabledServers = plugin.getMultiServerManager().getEnabledServersConfig(tournament.getIdentifier());
            
            if (enabledServers.isEmpty()) {
                sender.sendMessage(ColorUtil.color("&bEnabled Servers: &fAll servers (legacy mode)"));
                sender.sendMessage(ColorUtil.color("&bDisabled Worlds: &f" + tournament.getDisabledWorlds()));
            } else {
                sender.sendMessage(ColorUtil.color("&bEnabled Servers Configuration:"));
                for (Map.Entry<String, List<String>> entry : enabledServers.entrySet()) {
                    String serverName = entry.getKey();
                    List<String> worlds = entry.getValue();
                    
                    if (worlds.isEmpty()) {
                        sender.sendMessage(ColorUtil.color("  &e" + serverName + "&7: &fAll worlds"));
                    } else {
                        sender.sendMessage(ColorUtil.color("  &e" + serverName + "&7: &f" + String.join(", ", worlds)));
                    }
                }
            }
        } else {
            // Single-server mode: Show disabled worlds
            sender.sendMessage(ColorUtil.color("&bDisabled Worlds: &f" + tournament.getDisabledWorlds()));
        }
        
        sender.sendMessage(ColorUtil.color("&bDisabled Gamemodes: &f" + tournament.getDisabledGamemodes()));
        sender.sendMessage(ColorUtil.color("&bAutomatic Participation: &f" + tournament.isAutomaticParticipation()));
        sender.sendMessage(ColorUtil.color("&bForce Rejoin: &f" + tournament.isForceRejoin()));
        sender.sendMessage(ColorUtil.color("&bParticipation Cost: &f" + tournament.getParticipationCost()));
        org.bukkit.permissions.Permission permission = tournament.getParticipationPermission();
        sender.sendMessage(ColorUtil.color("&bParticipation Permission: &f" + (permission == null ? "N/A" : permission.getName())));
        sender.sendMessage(ColorUtil.color("&bLeaderboard Refresh: &f" + tournament.getLeaderboardRefresh()));
        Set<String> metadata = tournament.getMeta().keySet();
        sender.sendMessage(ColorUtil.color("&bMetadata: &f" + (metadata.isEmpty() ? "N/A" : metadata)));
        sender.sendMessage("");
    }

    @SubCommand("clear")
    @Permission({"tournaments.admin", "tournaments.command.clear"})
    @WrongUsage("&c/tournament clear <tournament>")
    @Completion("#tournaments")
    public void clearSubCommand(final CommandSender sender, final String input) {
        // Multi-server: Only master server can clear tournaments
        if (!checkMasterServer(sender)) return;
        
        Optional<Tournament> optionalTournament = plugin.getTournamentManager().getTournament(input);
        if (optionalTournament.isEmpty()) {
            sender.sendMessage(ColorUtil.color("&cCould not find tournament with that ID"));
            return;
        }

        Tournament tournament = optionalTournament.get();
        tournament.clearParticipants();
        Messages.TOURNAMENT_CLEARED.send(sender, "{TOURNAMENT}", tournament.getIdentifier());
    }

    @SubCommand("clearplayer")
    @Permission({"tournaments.admin", "tournaments.command.clearplayer"})
    @WrongUsage("&c/tournament clearplayer <player> <tournament>")
    @Completion({"#players", "#tournaments"})
    public void clearPlayerSubCommand(final CommandSender sender, final String playerName, final String tournamentId) {
        // Multi-server: Only master server can clear player data
        if (!checkMasterServer(sender)) return;

        // Get tournament
        Optional<Tournament> optionalTournament = plugin.getTournamentManager().getTournament(tournamentId);
        if (optionalTournament.isEmpty()) {
            sender.sendMessage(ColorUtil.color("&cCould not find tournament with that ID"));
            return;
        }

        Tournament tournament = optionalTournament.get();
        
        // Try to find player UUID from tournament participants
        UUID playerUuid = null;
        boolean multiServerEnabled = plugin.getConfig().getBoolean("multi_server.enabled", false);
        
        // Get all participants (from Redis in multi-server, or local in single-server)
        Map<UUID, Integer> allParticipants = tournament.getParticipants();
        if (multiServerEnabled && plugin.getMultiServerManager() != null) {
            allParticipants = plugin.getMultiServerManager().getSyncedLeaderboard(tournament.getIdentifier());
        }
        
        // Search for player by exact name match (case-sensitive)
        for (Map.Entry<UUID, Integer> entry : allParticipants.entrySet()) {
            @SuppressWarnings("deprecation")
            org.bukkit.OfflinePlayer offlinePlayer = org.bukkit.Bukkit.getOfflinePlayer(entry.getKey());
            if (offlinePlayer.getName() != null && offlinePlayer.getName().equals(playerName)) {
                playerUuid = entry.getKey();
                break;
            }
        }
        
        // If still not found, player is not in tournament
        if (playerUuid == null) {
            sender.sendMessage(ColorUtil.color("&cThis player is not in this tournament."));
            sender.sendMessage(ColorUtil.color("&7Tip: Player name is case-sensitive. Check exact capitalization with /tournament info " + tournamentId));
            return;
        }
        
        // Clear participant (works offline!)
        tournament.clearParticipant(playerUuid);
        Messages.TOURNAMENT_CLEARED_PLAYER.send(sender, "{TOURNAMENT}", tournament.getIdentifier(), "{PLAYER}", playerName);
    }

    @SubCommand("set")
    @Permission({"tournaments.admin", "tournaments.command.set"})
    @WrongUsage("&c/tournament set <player> <tournament> <points>")
    @Completion({"#players", "#tournaments", "#range:1-1000"})
    public void setPointsSubCommand(final CommandSender sender, final String playerName, final String tournamentId, final String pointsStr) {
        // Multi-server: Only master server can set points
        if (!checkMasterServer(sender)) return;
        
        // Validate tournament exists
        Optional<Tournament> optionalTournament = plugin.getTournamentManager().getTournament(tournamentId);
        if (!optionalTournament.isPresent()) {
            sender.sendMessage(ColorUtil.color("&cTournament not found: &f" + tournamentId));
            return;
        }
        
        Tournament tournament = optionalTournament.get();
        
        // Validate points amount is a number
        int points;
        try {
            points = Integer.parseInt(pointsStr);
        } catch (NumberFormatException e) {
            Messages.INVALID_POINTS_AMOUNT.send(sender);
            return;
        }
        
        // Validate points are not negative
        if (points < 0) {
            Messages.INVALID_POINTS_AMOUNT.send(sender);
            sender.sendMessage(ColorUtil.color("&cPoints cannot be negative."));
            return;
        }
        
        // Try to find player UUID from tournament participants
        UUID playerUuid = null;
        boolean multiServerEnabled = plugin.getConfig().getBoolean("multi_server.enabled", false);
        
        // Get all participants (from Redis in multi-server, or local in single-server)
        Map<UUID, Integer> allParticipants = tournament.getParticipants();
        if (multiServerEnabled && plugin.getMultiServerManager() != null) {
            allParticipants = plugin.getMultiServerManager().getSyncedLeaderboard(tournament.getIdentifier());
        }
        
        // Search for player by name (case-sensitive)
        for (Map.Entry<UUID, Integer> entry : allParticipants.entrySet()) {
            UUID uuid = entry.getKey();
            String name = Bukkit.getOfflinePlayer(uuid).getName();
            if (name != null && name.equals(playerName)) {
                playerUuid = uuid;
                break;
            }
        }
        
        // If player not found in tournament, they can't receive points
        if (playerUuid == null) {
            Messages.PLAYER_NOT_IN_TOURNAMENT.send(sender, "{PLAYER}", playerName, "{TOURNAMENT}", tournamentId);
            sender.sendMessage(ColorUtil.color("&7Tip: Player must be participating in the tournament to set points."));
            sender.sendMessage(ColorUtil.color("&7Tip: Player name is case-sensitive. Check exact capitalization with /tournament info " + tournamentId));
            return;
        }
        
        // Get old score before setting new one
        int oldScore = tournament.getParticipants().getOrDefault(playerUuid, 0);
        if (multiServerEnabled && plugin.getMultiServerManager() != null) {
            Map<UUID, Integer> currentLeaderboard = plugin.getMultiServerManager().getSyncedLeaderboard(tournament.getIdentifier());
            oldScore = currentLeaderboard.getOrDefault(playerUuid, oldScore);
        }
        
        // Set points to player (replace=true means SET instead of ADD)
        // Works offline! addScore handles multi-server sync
        tournament.addScore(playerUuid, points, true, true);
        
        Messages.POINTS_SET.send(sender, 
            "{POINTS}", String.valueOf(points),
            "{PLAYER}", playerName,
            "{TOURNAMENT}", tournamentId,
            "{NEW_SCORE}", String.valueOf(points)
        );
    }

    @SubCommand("list")
    @Permission({"tournaments.admin", "tournaments.command.list"})
    @WrongUsage("&c/tournament list")
    public void listSubCommand(final CommandSender sender) {
        Messages.LIST_TOURNAMENTS.send(sender, "{LIST}", plugin.getTournamentManager().getTournaments().stream().map(Tournament::getIdentifier).collect(Collectors.joining(", ")));
    }

    @SubCommand("end")
    @Permission({"tournaments.admin", "tournaments.command.end"})
    @WrongUsage("&c/tournament end <tournament>")
    @Completion("#tournaments")
    public void endSubCommand(final CommandSender sender, final String input) {
        // Multi-server: Only master server can end tournaments
        if (!checkMasterServer(sender)) return;
        
        Optional<Tournament> optionalTournament = plugin.getTournamentManager().getTournament(input);

        if (optionalTournament.isPresent()) {
            Tournament tournament = optionalTournament.get();

            if (tournament.getStatus() == TournamentStatus.ENDED) {
                Messages.ALREADY_STOPPED.send(sender);
            } else {
                tournament.stop();
                tournament.setStatus(TournamentStatus.ENDED);
                // Removed duplicate clearParticipants() call - already handled in stop() method
                Messages.STOPPED_TOURNAMENT.send(sender, "{TOURNAMENT}", tournament.getIdentifier());
            }
        } else {
            sender.sendMessage(ColorUtil.color("&cCould not find a tournament with that ID."));
        }
    }

    @SubCommand("start")
    @Permission({"tournaments.admin", "tournaments.command.start"})
    @WrongUsage("&c/tournament start <tournament>")
    @Completion("#tournaments")
    public void startSubCommand(final CommandSender sender, final String input) {
        // Multi-server: Only master server can start tournaments
        if (!checkMasterServer(sender)) return;
        
        Optional<Tournament> optionalTournament = plugin.getTournamentManager().getTournament(input);

        if (optionalTournament.isPresent()) {
            Tournament tournament = optionalTournament.get();

            if (tournament.getStatus() == TournamentStatus.ACTIVE) {
                Messages.ALREADY_STARTED.send(sender);
            } else {
                tournament.start(false);
                tournament.setStatus(TournamentStatus.ACTIVE);
                Messages.STARTED_TOURNAMENT.send(sender, "{TOURNAMENT}", tournament.getIdentifier());
            }
        } else {
            sender.sendMessage(ColorUtil.color("&cCould not find a tournament with that ID."));
        }
    }


    @SubCommand("forcejoin")
    @Permission({"tournaments.admin", "tournaments.command.forcejoin"})
    @WrongUsage("&c/tournament forcejoin <player/all> <tournament>")
    @Completion({"#players", "#tournaments"})
    public void forceJoinCommand(final CommandSender sender, final String targetInput, final String tournamentInput) {
        // Multi-server: Only master server can force join players
        if (!checkMasterServer(sender)) return;

        Optional<Tournament> optionalTournament = plugin.getTournamentManager().getTournament(tournamentInput);

        // Check if the tournament exists
        if (optionalTournament.isEmpty()) {
            sender.sendMessage(ColorUtil.color("&cCould not find tournament with that ID"));
            return;
        }

        Tournament tournament = optionalTournament.get();

        // Case 1: Force join all players
        if (targetInput.equalsIgnoreCase("all")) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                tournament.addParticipant(player.getUniqueId(), 0, true);
                
                // Execute join actions for the player
                if (tournament.getParticipationActions() != null && !tournament.getParticipationActions().isEmpty()) {
                    plugin.getActionManager().executeActions(player, tournament.getParticipationActions());
                }
                
                Messages.FORCE_JOIN_PLAYER.send(sender, "{PLAYER}", player.getName(), "{TOURNAMENT}", tournament.getIdentifier());
            }
            Messages.FORCE_JOIN_ALL.send(sender, "{TOURNAMENT}", tournament.getIdentifier());
            return;
        }

        // Case 2: Force join a specific player
        Player targetPlayer = Bukkit.getPlayer(targetInput);

        if (targetPlayer == null || !targetPlayer.isOnline()) {
            sender.sendMessage(ColorUtil.color("&cThe player is invalid or offline."));
            return;
        }

        if (tournament.getParticipants().containsKey(targetPlayer.getUniqueId())) {
            sender.sendMessage(ColorUtil.color("&cThis player is already in this tournament."));
            return;
        }

        // Add the player to the tournament
        tournament.addParticipant(targetPlayer.getUniqueId(), 0, true);
        
        // Execute join actions for the player
        if (tournament.getParticipationActions() != null && !tournament.getParticipationActions().isEmpty()) {
            plugin.getActionManager().executeActions(targetPlayer, tournament.getParticipationActions());
        }
        
        Messages.FORCE_JOIN_PLAYER.send(sender, "{PLAYER}", targetPlayer.getName(), "{TOURNAMENT}", tournament.getIdentifier());
    }



}


