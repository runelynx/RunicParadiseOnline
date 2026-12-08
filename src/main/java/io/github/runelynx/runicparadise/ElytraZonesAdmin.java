package io.github.runelynx.runicparadise;

import io.github.runelynx.runicuniverse.staff.*;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.*;

/**
 * /rs Server → Elytra zones (2026-12-08, Croc): view, add and remove the elytra guard's exclusion zones, and switch the
 * guard on or off. All staff can view and teleport; directors, admins and ops can change things. Changes are saved to
 * config.yml (elytraBlock.*) and take effect at once.
 */
final class ElytraZonesAdmin {

	private ElytraZonesAdmin() {}

	/** First corner of a zone being made, per staff member. */
	private static final Map<UUID, Location> CORNER = new HashMap<>();

	static boolean canEdit(Player p) {
		return p.isOp() || p.hasPermission("rp.staff.director") || p.hasPermission("rp.admin");
	}

	static void register() {
		StaffRegistry.register(StaffAction.of("elytrazones", "Server").icon("ELYTRA").playersOnly()
				.desc("Elytra guard: see where gliding is allowed in the sky worlds, add or remove exclusion zones")
				.menu(ElytraZonesAdmin::menu)
				.exec((s, a) -> menu((Player) s)));
	}

	static void menu(Player p) {
		boolean edit = canEdit(p);
		Gui g = new Gui(6, "&8Elytra zones");
		int slot = 0;
		for (ElytraGuard.Zone z : ElytraGuard.zones()) {
			if (slot >= 36) break;
			g.set(slot++, Gui.item("LIME_STAINED_GLASS", "&a" + z.name,
					"&7World: &f" + z.world,
					"&7From &f" + (int) z.x1 + " " + (int) z.y1 + " " + (int) z.z1,
					"&7to &f" + (int) z.x2 + " " + (int) z.y2 + " " + (int) z.z2,
					"&8Gliding is allowed inside this box.", "",
					"&eLeft-click: teleport to its middle", edit ? "&eRight-click: remove" : null), (pl, t) -> {
				if (t.isRightClick()) {
					if (!canEdit(pl)) return;
					Confirm.menu(pl, "Remove the elytra zone " + z.name, Collections.singletonList("&7Gliding will be blocked there again."), () -> {
						if (save(zonesWithout(z.name))) {
							Audit.log(pl, "elytra zone remove", z.name + " (" + z.world + ")");
							Ui.ok(pl, "Removed elytra zone " + z.name + ".");
						}
						menu(pl);
					}, () -> menu(pl));
				} else {
					World w = Bukkit.getWorld(z.world);
					if (w == null) {
						Ui.error(pl, z.world + " isn't loaded.");
						return;
					}
					pl.closeInventory();
					pl.teleport(new Location(w, (z.x1 + z.x2) / 2 + 0.5, Math.max(z.y1, z.y2), (z.z1 + z.z2) / 2 + 0.5));
				}
			});
		}
		if (ElytraGuard.zones().isEmpty()) {
			g.set(13, Gui.item("BARRIER", "&7No exclusion zones", "&7Gliding is blocked everywhere", "&7in the guarded worlds."), null);
		}
		g.set(40, Gui.item("BOOK", "&fHow the elytra guard works",
				"&7Guarded worlds: &f" + String.join(", ", ElytraGuard.worlds()),
				"&7Nobody can start gliding there, except",
				"&7inside an exclusion zone (below) or with",
				"&7the &frp.elytra.bypass &7permission.",
				"&7Stopping a glide is never blocked.",
				"&7After it stops someone, it watches them",
				"&7every tick for " + ElytraGuard.WATCH_TICKS / 20 + " seconds."), null);
		g.set(45, Gui.item("ARROW", "&7« Staff menu"), (pl, t) -> StaffMenu.main(pl));
		if (edit) {
			Location c1 = CORNER.get(p.getUniqueId());
			g.set(48, Gui.item("STRUCTURE_VOID", c1 == null ? "&a&lAdd a zone" : "&a&lFinish the zone",
					c1 == null ? "&7Stand at one corner and click," : "&7Corner 1: " + c1.getBlockX() + " " + c1.getBlockY() + " " + c1.getBlockZ(),
					c1 == null ? "&7then go to the opposite corner" : "&7Now stand at the opposite corner and click.",
					c1 == null ? "&7and click again. Height counts too." : "&eRight-click to start over"), (pl, t) -> {
				Location first = CORNER.get(pl.getUniqueId());
				if (first == null || t.isRightClick()) {
					CORNER.put(pl.getUniqueId(), pl.getLocation().getBlock().getLocation());
					pl.closeInventory();
					Ui.ok(pl, "Corner 1 set. Go to the opposite corner (lowest and highest points both count), then /rs elytrazones → Finish the zone.");
					return;
				}
				if (first.getWorld() != pl.getWorld()) {
					CORNER.remove(pl.getUniqueId());
					Ui.error(pl, "Both corners must be in the same world. Start again.");
					return;
				}
				Location second = pl.getLocation().getBlock().getLocation();
				ChatPrompt.ask(pl, "Name for this elytra zone (e.g. racetrack)", name -> {
					String n = name.trim().replaceAll("[^A-Za-z0-9 _-]", "");
					if (n.isEmpty()) {
						Ui.error(pl, "Use letters, numbers, spaces, - or _.");
						return;
					}
					CORNER.remove(pl.getUniqueId());
					List<Map<String, Object>> list = zonesWithout(n);
					Map<String, Object> z = new LinkedHashMap<>();
					z.put("name", n);
					z.put("world", first.getWorld().getName());
					z.put("x1", first.getBlockX());
					z.put("y1", first.getBlockY());
					z.put("z1", first.getBlockZ());
					z.put("x2", second.getBlockX());
					z.put("y2", second.getBlockY());
					z.put("z2", second.getBlockZ());
					list.add(z);
					if (save(list)) {
						Audit.log(pl, "elytra zone add", n + " (" + first.getWorld().getName() + " " + first.getBlockX() + "," + first.getBlockY() + ","
								+ first.getBlockZ() + " to " + second.getBlockX() + "," + second.getBlockY() + "," + second.getBlockZ() + ")");
						Ui.ok(pl, "Added elytra zone " + n + ". Gliding is now allowed inside it.");
					}
					menu(pl);
				});
			});
			boolean on = ElytraGuard.isEnabled();
			g.set(50, Gui.item(on ? "LIME_CONCRETE" : "RED_CONCRETE", "&fElytra guard: " + (on ? "&aON" : "&cOFF"), "&eClick to switch"),
					(pl, t) -> Confirm.menu(pl, (on ? "Switch OFF" : "Switch ON") + " the elytra guard",
							Collections.singletonList(on ? "&cGliding will be allowed in the sky worlds." : "&7Gliding will be blocked again."), () -> {
								FileConfiguration c = RunicParadise.getInstance().getConfig();
								c.set("elytraBlock.enabled", !on);
								RunicParadise.getInstance().saveConfig();
								ElytraGuard.load(c);
								Audit.log(pl, "elytra guard", on ? "off" : "on");
								menu(pl);
							}, () -> menu(pl)));
		}
		g.frameRow(5);
		g.openLater(p);
	}

	/** The current zones as config maps, minus the one with this name (case-insensitive). */
	private static List<Map<String, Object>> zonesWithout(String name) {
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map<?, ?> m : RunicParadise.getInstance().getConfig().getMapList("elytraBlock.exclusionZones")) {
			if (name.equalsIgnoreCase(String.valueOf(m.get("name")))) continue;
			Map<String, Object> copy = new LinkedHashMap<>();
			for (Map.Entry<?, ?> e : m.entrySet()) copy.put(String.valueOf(e.getKey()), e.getValue());
			out.add(copy);
		}
		return out;
	}

	private static boolean save(List<Map<String, Object>> zones) {
		try {
			FileConfiguration c = RunicParadise.getInstance().getConfig();
			c.set("elytraBlock.exclusionZones", zones);
			RunicParadise.getInstance().saveConfig();
			ElytraGuard.load(c);
			return true;
		} catch (RuntimeException e) {
			Bukkit.getLogger().warning("[RunicParadise] couldn't save elytra zones: " + e.getMessage());
			return false;
		}
	}
}
