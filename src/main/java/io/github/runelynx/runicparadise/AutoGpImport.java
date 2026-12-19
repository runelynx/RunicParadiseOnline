package io.github.runelynx.runicparadise;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/**
 * Spec #16 (2026-12-19): one-off, console-only import of GriefPrevention claims as WorldGuard regions, from
 * plugins/RunicParadise/autogp-import.tsv (claim, region, world, x1, z1, x2, z2, ymin, ymax, owner uuid, member uuids|-).
 * "/rpautogp check" validates and reports; "/rpautogp import" creates missing regions. Never modifies or removes an
 * existing region: an ID that already exists is skipped. Owners/members are set by UUID; no flags, priority 0, no parent.
 */
final class AutoGpImport implements CommandExecutor {

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (s instanceof Player) { s.sendMessage("Console only."); return true; }
        boolean doImport = a.length > 0 && a[0].equalsIgnoreCase("import");
        if (a.length == 0 || !(doImport || a[0].equalsIgnoreCase("check"))) { s.sendMessage("Usage: rpautogp check|import"); return true; }
        File f = new File(RunicParadise.getInstance().getDataFolder(), "autogp-import.tsv");
        List<String> lines;
        try { lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8); }
        catch (Exception e) { s.sendMessage("[autogp] can't read " + f + ": " + e.getMessage()); return true; }

        int ok = 0, created = 0, skipped = 0, bad = 0;
        Set<RegionManager> touched = new HashSet<>();
        for (String line : lines) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] p = line.split("\t");
            String tag = p.length > 1 ? "#" + p[0] + " " + p[1] : line;
            try {
                if (p.length != 11) throw new IllegalArgumentException("expected 11 columns, got " + p.length);
                String id = p[1].toLowerCase(Locale.ROOT);
                if (!id.matches("autogp_[a-z0-9_]+_[0-9]+") || !ProtectedCuboidRegion.isValidId(id)) throw new IllegalArgumentException("bad region id");
                World w = Bukkit.getWorld(p[2]);
                if (w == null) throw new IllegalArgumentException("world not loaded: " + p[2]);
                RegionManager rm = WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(w));
                if (rm == null) throw new IllegalArgumentException("no region manager for " + p[2]);
                int x1 = Integer.parseInt(p[3]), z1 = Integer.parseInt(p[4]), x2 = Integer.parseInt(p[5]), z2 = Integer.parseInt(p[6]);
                int y1 = Integer.parseInt(p[7]), y2 = Integer.parseInt(p[8]);
                if (x1 > x2 || z1 > z2 || y1 > y2) throw new IllegalArgumentException("corners out of order");
                UUID owner = UUID.fromString(p[9]);
                List<UUID> members = new ArrayList<>();
                if (!p[10].equals("-")) for (String m : p[10].split(",")) members.add(UUID.fromString(m.trim()));
                ok++;
                if (rm.hasRegion(id)) { skipped++; s.sendMessage("[autogp] " + tag + ": already exists, skipped"); continue; }
                if (!doImport) continue;
                ProtectedCuboidRegion r = new ProtectedCuboidRegion(id, BlockVector3.at(x1, y1, z1), BlockVector3.at(x2, y2, z2));
                r.getOwners().addPlayer(owner);
                for (UUID m : members) r.getMembers().addPlayer(m);
                rm.addRegion(r);
                touched.add(rm);
                created++;
                Bukkit.getLogger().info("[autogp] created " + id + " in " + p[2] + " " + x1 + "," + y1 + "," + z1 + " -> " + x2 + "," + y2 + "," + z2
                        + " owner " + owner + " members " + members.size() + " (GP claim #" + p[0] + ")");
            } catch (Exception e) {
                bad++;
                s.sendMessage("[autogp] " + tag + ": ERROR " + e.getMessage());
            }
        }
        for (RegionManager rm : touched) {
            try { rm.saveChanges(); } catch (Exception e) { s.sendMessage("[autogp] save failed: " + e.getMessage()); }
        }
        s.sendMessage("[autogp] " + (doImport ? "import" : "check") + ": " + ok + " valid rows, " + created + " created, "
                + skipped + " already existed, " + bad + " errors" + (doImport ? "; saved " + touched.size() + " world(s)" : ""));
        return true;
    }
}
