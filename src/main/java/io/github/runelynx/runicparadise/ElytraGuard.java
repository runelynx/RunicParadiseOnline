package io.github.runelynx.runicparadise;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.util.*;

/**
 * Elytra guard for the Survival sky worlds (spec #1, requested by Croc, 2026-11-30). Replaces the old toggleGlideEvent,
 * which cancelled every glide toggle in RunicSky (starting AND stopping), so players who arrived gliding got stuck.
 *
 * - Starting a glide is blocked in the listed worlds, outside every exclusion zone, unless the player has rp.elytra.bypass.
 * - Stopping a glide is never blocked, anywhere.
 * - 1 tick after a teleport, world change, join or respawn, and every 5 ticks, an active glide where it isn't allowed is ended.
 * - Whenever it blocks or ends a glide: gold italic action bar "Strong winds force you to lower your wings..." (max once a second).
 * - All game modes. Settings in config.yml under elytraBlock (enabled, worlds, exclusionZones), re-read by /rpreload.
 */
public final class ElytraGuard implements Listener {

	static final String BYPASS = "rp.elytra.bypass";
	private static final Component MESSAGE = Component.text("Strong winds force you to lower your wings...", NamedTextColor.GOLD)
			.decorate(TextDecoration.ITALIC);

	static final class Zone {
		String name, world;
		double x1, y1, z1, x2, y2, z2;

		boolean contains(Location l) {
			if (l.getWorld() == null || !l.getWorld().getName().equalsIgnoreCase(world)) return false;
			return l.getX() >= Math.min(x1, x2) && l.getX() <= Math.max(x1, x2) + 1
					&& l.getY() >= Math.min(y1, y2) && l.getY() <= Math.max(y1, y2) + 1
					&& l.getZ() >= Math.min(z1, z2) && l.getZ() <= Math.max(z1, z2) + 1;
		}
	}

	private static volatile boolean enabled = true;
	private static volatile Set<String> worlds = new HashSet<>();
	private static volatile List<Zone> zones = new ArrayList<>();
	private static final Map<UUID, Long> LAST_MESSAGE = new HashMap<>();

	static void start(Plugin plugin) {
		load(plugin.getConfig());
		Bukkit.getPluginManager().registerEvents(new ElytraGuard(), plugin);
		// safety sweep: ends any glide that slipped through (and frees anyone stuck under the old handler)
		Bukkit.getScheduler().runTaskTimer(plugin, () -> {
			if (!enabled) return;
			for (Player p : Bukkit.getOnlinePlayers()) {
				if (p.isGliding() && blocked(p)) end(p);
			}
		}, 20, 5);
		// close watch: every tick, only for players the guard recently stopped
		Bukkit.getScheduler().runTaskTimer(plugin, () -> {
			if (enabled) watchTick();
		}, 20, 1);
	}

	static boolean isEnabled() { return enabled; }
	static List<Zone> zones() { return new ArrayList<>(zones); }
	static Set<String> worlds() { return new TreeSet<>(worlds); }

	/** Read the settings (startup and /rpreload). Missing settings use the spec's defaults. */
	static void load(FileConfiguration c) {
		enabled = c.getBoolean("elytraBlock.enabled", true);
		List<String> w = c.isList("elytraBlock.worlds") ? c.getStringList("elytraBlock.worlds")
				: Arrays.asList("RunicSky", "RunicSkyNether", "RunicSkyEnd");
		Set<String> ws = new HashSet<>();
		for (String s : w) ws.add(s.toLowerCase(Locale.ROOT));
		List<Zone> zs = new ArrayList<>();
		for (Map<?, ?> m : c.getMapList("elytraBlock.exclusionZones")) {
			try {
				Zone z = new Zone();
				z.name = String.valueOf(m.containsKey("name") ? m.get("name") : "zone");
				z.world = String.valueOf(m.get("world"));
				z.x1 = num(m.get("x1"));
				z.y1 = num(m.get("y1"));
				z.z1 = num(m.get("z1"));
				z.x2 = num(m.get("x2"));
				z.y2 = num(m.get("y2"));
				z.z2 = num(m.get("z2"));
				zs.add(z);
			} catch (RuntimeException e) {
				Bukkit.getLogger().warning("[RunicParadise] elytraBlock.exclusionZones: skipping a zone with missing or bad values: " + m);
			}
		}
		worlds = ws;
		zones = zs;
		Bukkit.getLogger().info("[RunicParadise] Elytra guard " + (enabled ? "on" : "off") + ": worlds " + w + ", " + zs.size() + " exclusion zone(s)");
	}

	private static double num(Object o) {
		if (o instanceof Number) return ((Number) o).doubleValue();
		return Double.parseDouble(String.valueOf(o)); // throws for missing values, so the zone is skipped
	}

	/** True when this player may not glide where they are now. */
	static boolean blocked(Player p) {
		if (!enabled || p.getWorld() == null || !worlds.contains(p.getWorld().getName().toLowerCase(Locale.ROOT))) return false;
		if (p.hasPermission(BYPASS)) return false;
		Location l = p.getLocation();
		for (Zone z : zones) if (z.contains(l)) return false;
		return true;
	}

	private static void end(Player p) {
		p.setGliding(false);
		tell(p);
		watch(p);
	}

	// ------------------------------------------------------------------ close watch (2026-12-08, Croc)
	// After the guard blocks or ends a glide, that player is checked EVERY tick for the next 100 ticks, so spamming
	// the elytra between the 5-tick sweeps no longer gets a partial glide.

	static final int WATCH_TICKS = 100;
	private static final Map<UUID, Integer> WATCH = new HashMap<>();

	private static void watch(Player p) {
		WATCH.put(p.getUniqueId(), WATCH_TICKS);
	}

	private static void watchTick() {
		if (WATCH.isEmpty()) return;
		Iterator<Map.Entry<UUID, Integer>> it = WATCH.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<UUID, Integer> e = it.next();
			Player p = Bukkit.getPlayer(e.getKey());
			if (p == null || e.getValue() <= 1) {
				it.remove();
				continue;
			}
			e.setValue(e.getValue() - 1);
			if (p.isGliding() && blocked(p)) {
				p.setGliding(false);
				tell(p);
				e.setValue(WATCH_TICKS); // still trying: keep watching
			}
		}
	}

	private static void tell(Player p) {
		long now = System.currentTimeMillis();
		Long last = LAST_MESSAGE.get(p.getUniqueId());
		if (last != null && now - last < 1000) return;
		LAST_MESSAGE.put(p.getUniqueId(), now);
		p.sendActionBar(MESSAGE);
	}

	/** Only STARTING a glide is ever cancelled; stopping always goes through. */
	@EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
	public void onToggleGlide(EntityToggleGlideEvent e) {
		if (!(e.getEntity() instanceof Player) || !e.isGliding()) return;
		Player p = (Player) e.getEntity();
		if (blocked(p)) {
			e.setCancelled(true);
			tell(p);
			watch(p);
		}
	}

	private static void checkSoon(Player p) {
		Bukkit.getScheduler().runTaskLater(RunicParadise.getInstance(), () -> {
			if (p.isOnline() && p.isGliding() && blocked(p)) end(p);
		}, 1);
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onTeleport(PlayerTeleportEvent e) {
		checkSoon(e.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onChangedWorld(PlayerChangedWorldEvent e) {
		checkSoon(e.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onJoin(PlayerJoinEvent e) {
		checkSoon(e.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onRespawn(PlayerRespawnEvent e) {
		checkSoon(e.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onQuit(PlayerQuitEvent e) {
		LAST_MESSAGE.remove(e.getPlayer().getUniqueId());
	}
}
