package io.github.runelynx.runicparadise;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import io.github.runelynx.runicuniverse.ChatCensor;
import io.github.runelynx.runicuniverse.LinkWatch;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;

import java.sql.*;
import java.util.*;
import java.util.logging.Level;
import java.util.regex.Pattern;

/**
 * Spec #13 (2026-12-18): /autoregion, self-service full-height square WorldGuard regions for players.
 * Only regions named ar<number>_<name> in the three RunicKingdom worlds can be managed; every other region is
 * invisible except to create's overlap check. No flags are set on create. Requested by Croc.
 */
final class AutoRegion implements TabExecutor {

    static final String PERM_USE = "rp.autoregion.use";
    static final String PERM_GREETING = "rp.autoregion.greeting";
    private static final String MAXRANGE = "rp.autoregion.maxrange.";
    private static final String MAXCOUNT = "rp.autoregion.maxcount.";
    private static final List<String> WORLDS = List.of("RunicKingdom", "RunicKingdom_nether", "RunicKingdom_the_end");
    private static final Pattern AR_ID = Pattern.compile("^ar\\d+_[a-z0-9_-]{1,24}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_-]{1,24}$");
    private static final int NETHER_TOP = 126;   // the nether roof region nuhuhnogohere covers y 127-255 (Croc: option 1A)
    private static final int GREETING_MAX = 150;

    private static final String P = ChatColor.DARK_GREEN + "[AutoRegion] " + ChatColor.RESET;

    static void createTable() {
        try (Connection c = RunicUtilities.getMysqlFromPlugin(RunicParadise.getInstance()).openConnection();
             Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rp_autoregions ("
                    + "id INT NOT NULL AUTO_INCREMENT PRIMARY KEY, region_id VARCHAR(64) NULL, world VARCHAR(64) NOT NULL,"
                    + " owner_uuid CHAR(36) NOT NULL, created_at DATETIME NOT NULL, abandoned_at DATETIME NULL,"
                    + " KEY idx_owner (owner_uuid))");
        } catch (SQLException e) {
            Bukkit.getLogger().log(Level.WARNING, "[AutoRegion] couldn't create rp_autoregions: " + e.getMessage());
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!(sender instanceof Player)) { sender.sendMessage("Players only."); return true; }
        Player p = (Player) sender;
        if (!p.hasPermission(PERM_USE)) { err(p, "You don't have permission to use autoregions."); return true; }
        String sub = a.length == 0 ? "help" : a[0].toLowerCase(Locale.ROOT);
        try {
            switch (sub) {
                case "create": create(p, a); break;
                case "abandon": abandon(p, isConfirm(a, 1)); break;
                case "addplayer": member(p, a, true); break;
                case "removeplayer": member(p, a, false); break;
                case "greeting": greeting(p, a); break;
                case "cleargreeting": clearGreeting(p, isConfirm(a, 1)); break;
                default: help(p); break;
            }
        } catch (Exception e) {
            Bukkit.getLogger().log(Level.WARNING, "[AutoRegion] " + sub + " failed for " + p.getName(), e);
            err(p, "Something went wrong; please tell staff.");
        }
        return true;
    }

    private static boolean isConfirm(String[] a, int i) { return a.length > i && a[i].equalsIgnoreCase("confirm"); }

    private static void help(Player p) {
        p.sendMessage(ChatColor.GOLD + "" + ChatColor.BOLD + "AutoRegion commands");
        line(p, "/autoregion create <radius> <name>", "Protect a square centred on you (full height)");
        line(p, "/autoregion abandon", "Show which of your autoregions here would be removed");
        line(p, "/autoregion abandon confirm", "Remove your autoregion(s) where you stand");
        line(p, "/autoregion addplayer <name>", "Let a player build in your autoregion(s) where you stand");
        line(p, "/autoregion removeplayer <name>", "Remove a player from them");
        if (p.hasPermission(PERM_GREETING)) {
            line(p, "/autoregion greeting <text>", "Set the greeting (& colour codes, max " + GREETING_MAX + ")");
            line(p, "/autoregion cleargreeting", "Remove the greeting");
        }
        p.sendMessage(ChatColor.GRAY + "Where two of your autoregions overlap, commands act on both and ask you to confirm first"
                + " (add " + ChatColor.WHITE + "confirm" + ChatColor.GRAY + " at the end; for greetings: "
                + ChatColor.WHITE + "/autoregion greeting confirm <text>" + ChatColor.GRAY + ").");
        int range = highest(p, MAXRANGE), count = highest(p, MAXCOUNT);
        p.sendMessage(ChatColor.GRAY + "Your limits: radius " + (range < 0 ? "none" : range) + ", regions " + (count < 0 ? "none" : count)
                + " (you own " + ownedCount(p.getUniqueId()) + ").");
    }

    private static void create(Player p, String[] a) throws SQLException {
        if (a.length < 3) { err(p, "Usage: /autoregion create <radius> <name>"); return; }
        boolean confirm = isConfirm(a, 3);
        World w = p.getWorld();
        if (!WORLDS.contains(w.getName())) { err(p, "Autoregions can only be made in the Survival overworld, nether and end."); return; }
        int r;
        try { r = Integer.parseInt(a[1]); } catch (NumberFormatException e) { err(p, "The radius must be a whole number."); return; }
        if (r < 1) { err(p, "The radius must be at least 1."); return; }
        int maxRange = highest(p, MAXRANGE);
        if (maxRange < 0) { err(p, "You don't have a maximum radius set."); return; }
        if (r > maxRange) { err(p, "Your maximum radius is " + maxRange + "."); return; }
        String name = a[2];
        if (!NAME.matcher(name).matches()) { err(p, "Names are 1-24 characters: letters, numbers, _ and - only."); return; }
        int maxCount = highest(p, MAXCOUNT);
        if (maxCount < 0) { err(p, "You don't have a region limit set."); return; }
        int owned = ownedCount(p.getUniqueId());
        if (owned >= maxCount) { err(p, "You own " + owned + " of your maximum " + maxCount + " autoregions."); return; }

        RegionManager rm = manager(w);
        if (rm == null) { err(p, "Regions aren't available in this world right now."); return; }
        Location l = p.getLocation();
        int x = l.getBlockX(), z = l.getBlockZ();
        int minY = w.getMinHeight();
        int maxY = w.getName().equals("RunicKingdom_nether") ? NETHER_TOP : w.getMaxHeight() - 1;
        BlockVector3 lo = BlockVector3.at(x - r, minY, z - r), hi = BlockVector3.at(x + r, maxY, z + r);

        // Croc (2026-12-18): overlapping only the player's OWN autoregions is allowed after a warning + confirm;
        // overlapping anything else (others' autoregions, staff regions, the nether roof) is always refused.
        ApplicableRegionSet hits = rm.getApplicableRegions(new ProtectedCuboidRegion("ar_probe", lo, hi));
        List<String> ownOverlaps = new ArrayList<>();
        for (ProtectedRegion hit : hits) {
            if (hit.getId().equalsIgnoreCase(ProtectedRegion.GLOBAL_REGION)) continue;
            if (isOwnAutoregion(hit, p.getUniqueId())) { ownOverlaps.add(hit.getId()); continue; }
            err(p, "That area overlaps a protected region that isn't one of your autoregions. Move away or use a smaller radius.");
            return;
        }
        if (!ownOverlaps.isEmpty() && !confirm) {
            warn(p, "This would overlap your autoregion(s) " + ids(ownOverlaps) + ". Friends you add need adding to each region"
                    + " to build where they overlap. Run " + ChatColor.WHITE + "/autoregion create " + r + " " + name + " confirm"
                    + ChatColor.YELLOW + " to create it anyway.");
            return;
        }

        int id;
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO rp_autoregions (world, owner_uuid, created_at) VALUES (?, ?, NOW())", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, w.getName());
            ps.setString(2, p.getUniqueId().toString());
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) { k.next(); id = k.getInt(1); }
        }
        String regionId = ("ar" + id + "_" + name).toLowerCase(Locale.ROOT);
        ProtectedCuboidRegion region = new ProtectedCuboidRegion(regionId, lo, hi);
        region.getOwners().addPlayer(p.getUniqueId());
        rm.addRegion(region);
        save(rm);
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement("UPDATE rp_autoregions SET region_id = ? WHERE id = ?")) {
            ps.setString(1, regionId);
            ps.setInt(2, id);
            ps.executeUpdate();
        }
        int side = 2 * r + 1;
        ok(p, "Created " + ChatColor.AQUA + regionId + ChatColor.GREEN + ": " + side + " x " + side + " blocks, y " + minY + " to " + maxY
                + (ownOverlaps.isEmpty() ? "." : ", overlapping " + ids(ownOverlaps) + "."));
        Bukkit.getLogger().info("[AutoRegion] " + p.getName() + " created " + regionId + " in " + w.getName() + " " + lo + " -> " + hi
                + (ownOverlaps.isEmpty() ? "" : " overlapping own " + ownOverlaps));
    }

    private static void abandon(Player p, boolean confirm) throws SQLException {
        List<ProtectedRegion> rs = ownedHere(p);
        if (rs == null) return;
        if (!confirm) {
            warn(p, "This would remove " + ids(rs) + (rs.size() > 1 ? " (you're standing where they overlap; move to remove just one)" : "")
                    + ". Run " + ChatColor.WHITE + "/autoregion abandon confirm" + ChatColor.YELLOW + " to remove " + (rs.size() > 1 ? "them" : "it") + ".");
            return;
        }
        RegionManager rm = manager(p.getWorld());
        for (ProtectedRegion r : rs) {
            rm.removeRegion(r.getId());
            try (Connection c = db(); PreparedStatement ps = c.prepareStatement(
                    "UPDATE rp_autoregions SET abandoned_at = NOW() WHERE region_id = ? AND abandoned_at IS NULL")) {
                ps.setString(1, r.getId().toLowerCase(Locale.ROOT));
                ps.executeUpdate();
            }
        }
        save(rm);
        ok(p, "Removed " + ids(rs) + ".");
        Bukkit.getLogger().info("[AutoRegion] " + p.getName() + " abandoned " + ids(rs) + " in " + p.getWorld().getName());
    }

    private static void member(Player p, String[] a, boolean add) {
        String cmd = add ? "addplayer" : "removeplayer";
        if (a.length < 2) { err(p, "Usage: /autoregion " + cmd + " <name>"); return; }
        List<ProtectedRegion> rs = ownedHere(p);
        if (rs == null) return;
        UUID target = uuidOf(a[1]);
        if (target == null) { err(p, "No player called " + a[1] + " has played on this server."); return; }
        if (target.equals(p.getUniqueId())) { err(p, "You already own " + (rs.size() > 1 ? "these regions" : "this region") + "."); return; }
        if (!add) rs.removeIf(r -> !r.getMembers().contains(target));
        if (rs.isEmpty()) { err(p, a[1] + " isn't a member of your autoregion here."); return; }
        if (rs.size() > 1 && !isConfirm(a, 2)) {
            warn(p, "You're standing in more than one of your autoregions: " + ids(rs) + ". This would " + (add ? "add " : "remove ") + a[1]
                    + (add ? " to" : " from") + " all of them. Run " + ChatColor.WHITE + "/autoregion " + cmd + " " + a[1] + " confirm"
                    + ChatColor.YELLOW + ", or move to where they don't overlap.");
            return;
        }
        for (ProtectedRegion r : rs) { if (add) r.getMembers().addPlayer(target); else r.getMembers().removePlayer(target); }
        save(manager(p.getWorld()));
        ok(p, a[1] + (add ? " can now build in " : " was removed from ") + ids(rs) + ".");
    }

    private static void greeting(Player p, String[] a) {
        if (!p.hasPermission(PERM_GREETING)) { err(p, "You don't have permission to set greetings."); return; }
        boolean confirm = isConfirm(a, 1);   // greeting text is free text, so confirm goes straight after the subcommand
        int from = confirm ? 2 : 1;
        if (a.length <= from) { err(p, "Usage: /autoregion greeting <text>"); return; }
        String raw = String.join(" ", Arrays.copyOfRange(a, from, a.length));
        if (raw.length() > GREETING_MAX) { err(p, "Greetings can be at most " + GREETING_MAX + " characters (yours is " + raw.length() + ")."); return; }
        String plain = ChatColor.stripColor(ChatColor.translateAlternateColorCodes('&', raw));
        if (ChatCensor.containsBadWord(plain)) { err(p, "That greeting contains a word that isn't allowed here."); return; }
        if (LinkWatch.wouldBlockLink(p, plain)) { err(p, "Greetings can't contain links."); return; }
        List<ProtectedRegion> rs = ownedHere(p);
        if (rs == null) return;
        if (rs.size() > 1 && !confirm) {
            warn(p, "You're standing in more than one of your autoregions: " + ids(rs) + ". This would set the greeting on all of them. Run "
                    + ChatColor.WHITE + "/autoregion greeting confirm <text>" + ChatColor.YELLOW + ", or move to where they don't overlap.");
            return;
        }
        String colored = ChatColor.translateAlternateColorCodes('&', raw);
        for (ProtectedRegion r : rs) r.setFlag(Flags.GREET_MESSAGE, colored);
        save(manager(p.getWorld()));
        ok(p, "Greeting set for " + ids(rs) + ".");
    }

    private static void clearGreeting(Player p, boolean confirm) {
        if (!p.hasPermission(PERM_GREETING)) { err(p, "You don't have permission to set greetings."); return; }
        List<ProtectedRegion> rs = ownedHere(p);
        if (rs == null) return;
        if (rs.size() > 1 && !confirm) {
            warn(p, "You're standing in more than one of your autoregions: " + ids(rs) + ". This would clear the greeting on all of them. Run "
                    + ChatColor.WHITE + "/autoregion cleargreeting confirm" + ChatColor.YELLOW + ", or move to where they don't overlap.");
            return;
        }
        for (ProtectedRegion r : rs) r.setFlag(Flags.GREET_MESSAGE, null);
        save(manager(p.getWorld()));
        ok(p, "Greeting cleared for " + ids(rs) + ".");
    }

    private static boolean isOwnAutoregion(ProtectedRegion r, UUID u) {
        return AR_ID.matcher(r.getId()).matches() && r.getOwners().contains(u);
    }

    /** The player's own autoregions at their position (others' autoregions there are ignored); null + message if none. */
    private static List<ProtectedRegion> ownedHere(Player p) {
        World w = p.getWorld();
        RegionManager rm = WORLDS.contains(w.getName()) ? manager(w) : null;
        if (rm == null) { err(p, "You aren't standing in one of your autoregions."); return null; }
        Location l = p.getLocation();
        List<ProtectedRegion> own = new ArrayList<>();
        boolean others = false;
        for (ProtectedRegion r : rm.getApplicableRegions(BlockVector3.at(l.getBlockX(), l.getBlockY(), l.getBlockZ()))) {
            if (!AR_ID.matcher(r.getId()).matches()) continue;
            if (r.getOwners().contains(p.getUniqueId())) own.add(r); else others = true;
        }
        if (own.isEmpty()) {
            err(p, others ? "You don't own this autoregion." : "You aren't standing in one of your autoregions.");
            return null;
        }
        own.sort(Comparator.comparing(ProtectedRegion::getId));
        return own;
    }

    private static String ids(List<?> list) {
        StringBuilder sb = new StringBuilder();
        for (Object o : list) {
            if (sb.length() > 0) sb.append(ChatColor.GRAY).append(", ");
            sb.append(ChatColor.AQUA).append(o instanceof ProtectedRegion ? ((ProtectedRegion) o).getId() : String.valueOf(o));
        }
        return sb.append(ChatColor.RESET).toString();
    }

    private static void warn(Player p, String m) { p.sendMessage(P + ChatColor.YELLOW + m); }

    private static int ownedCount(UUID u) {
        int n = 0;
        for (String wn : WORLDS) {
            World w = Bukkit.getWorld(wn);
            RegionManager rm = w == null ? null : manager(w);
            if (rm == null) continue;
            for (ProtectedRegion r : rm.getRegions().values())
                if (AR_ID.matcher(r.getId()).matches() && r.getOwners().contains(u)) n++;
        }
        return n;
    }

    /** Highest N among the player's granted <prefix>N permissions, or -1 if none. */
    static int highest(Player p, String prefix) {
        int best = -1;
        for (PermissionAttachmentInfo pai : p.getEffectivePermissions()) {
            if (!pai.getValue()) continue;
            String perm = pai.getPermission().toLowerCase(Locale.ROOT);
            if (!perm.startsWith(prefix)) continue;
            try { best = Math.max(best, Integer.parseInt(perm.substring(prefix.length()))); } catch (NumberFormatException ignored) { }
        }
        return best;
    }

    private static UUID uuidOf(String name) {
        Player on = Bukkit.getPlayerExact(name);
        if (on != null) return on.getUniqueId();
        OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(name);
        return op != null && op.hasPlayedBefore() ? op.getUniqueId() : null;
    }

    private static RegionManager manager(World w) {
        return WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(w));
    }

    private static void save(RegionManager rm) {
        if (rm == null) return;
        Bukkit.getScheduler().runTaskAsynchronously(RunicParadise.getInstance(), () -> {
            try { rm.saveChanges(); } catch (Exception e) { Bukkit.getLogger().log(Level.WARNING, "[AutoRegion] region save failed: " + e.getMessage()); }
        });
    }

    private static Connection db() throws SQLException {
        return RunicUtilities.getMysqlFromPlugin(RunicParadise.getInstance()).openConnection();
    }

    private static void err(Player p, String m) { p.sendMessage(P + ChatColor.RED + m); }
    private static void ok(Player p, String m) { p.sendMessage(P + ChatColor.GREEN + m); }
    private static void line(Player p, String c, String d) { p.sendMessage(ChatColor.YELLOW + c + ChatColor.GRAY + " - " + d); }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length == 1) {
            List<String> subs = new ArrayList<>(List.of("help", "create", "abandon", "addplayer", "removeplayer"));
            if (s.hasPermission(PERM_GREETING)) { subs.add("greeting"); subs.add("cleargreeting"); }
            return subs.stream().filter(x -> x.startsWith(a[0].toLowerCase(Locale.ROOT))).toList();
        }
        String sub = a[0].toLowerCase(Locale.ROOT);
        if (a.length == 2 && (sub.equals("abandon") || sub.equals("cleargreeting") || sub.equals("greeting"))) return List.of("confirm");
        if (a.length == 2 && (sub.equals("addplayer") || sub.equals("removeplayer"))) return null; // player names
        if (a.length == 3 && (sub.equals("addplayer") || sub.equals("removeplayer"))) return List.of("confirm");
        if (a.length == 4 && sub.equals("create")) return List.of("confirm");
        return List.of();
    }
}
