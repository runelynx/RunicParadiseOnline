package io.github.runelynx.runicparadise;

import io.github.runelynx.runicuniverse.staff.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;

import java.sql.*;
import java.util.*;

/**
 * Carnival Points (spec #8, 2026-12-15, requested by Croc).
 *
 * A per-player total that is always recalculated from source data and can't be set directly:
 *  - mazes / parkours: CarnivalPoints of each OPEN game the player has finished (once each);
 *  - Explorer's League: 2 / 3 / 4 per find at an ENABLED spot, by its difficulty (Easy / Medium / Hard);
 *  - permission yields (rp_CarnivalPermYields): points while the player has the node;
 *  - scoreboard yields (rp_CarnivalScoreYields): main-scoreboard score x multiplier (negative = 0).
 * Thresholds (rp_CarnivalThresholds) grant a LuckPerms node once the total reaches MinPoints; never removed.
 * Online players: calculate, store in rp_CarnivalPointTotals, grant thresholds. Offline: calculate and show only.
 * OPped players are never calculated.
 */
final class CarnivalPoints {

	private CarnivalPoints() {}

	static final String EDIT_PERM = "rp.staff.director";
	static final String OP_MESSAGE = ChatColor.RED + "Carnival Points can't be calculated while you're OPped. /deop and try again.";
	static final String MAZES = "Mazes", PARKOURS = "Parkours", EL = "Explorers' League", OTHER = "Other";

	static int elPoints(int difficulty) {
		return difficulty >= 3 ? 4 : difficulty == 2 ? 3 : 2;
	}

	// ------------------------------------------------------------------ data model

	static final class Category { int id; String keyword; String display; }
	static final class PermYield { String node; int points; String category; }
	static final class ScoreYield { String objective; int multiplier; String category; }
	static final class Threshold { int id; String node; int minPoints; }

	/** Everything the calculator needs from the database (safe to load off the main thread). */
	static final class Data {
		int mazes, parkours, el;
		final List<Category> categories = new ArrayList<>();
		final List<PermYield> perms = new ArrayList<>();
		final List<ScoreYield> scores = new ArrayList<>();
		final List<Threshold> thresholds = new ArrayList<>();
		final Set<String> directNodes = new HashSet<>();   // offline only: permanent direct LuckPerms nodes (lowercase)
	}

	/** Total plus per-category sums, in display order. */
	static final class Result {
		int total;
		final LinkedHashMap<String, Integer> byCategory = new LinkedHashMap<>();
	}

	private static MySQL db() {
		return RunicUtilities.getMysqlFromPlugin(RunicParadise.getInstance());
	}

	static Data load(UUID uuid, boolean offline) throws SQLException {
		Data d = new Data();
		try (Connection c = db().openConnection()) {
			try (PreparedStatement ps = c.prepareStatement("SELECT g.GameType, COALESCE(SUM(g.CarnivalPoints), 0) FROM rp_RunicGames g"
					+ " WHERE g.Status = 'Open' AND EXISTS (SELECT 1 FROM rp_RunicGameCompletions c WHERE c.GameID = g.ID AND c.UUID = ? AND c.Count > 0)"
					+ " GROUP BY g.GameType")) {
				ps.setString(1, uuid.toString());
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) {
						if ("Maze".equalsIgnoreCase(rs.getString(1))) d.mazes = rs.getInt(2);
						else if ("Parkour".equalsIgnoreCase(rs.getString(1))) d.parkours = rs.getInt(2);
					}
				}
			}
			try (PreparedStatement ps = c.prepareStatement("SELECT l.Difficulty, COUNT(*) FROM rp_ExplorerLocations l"
					+ " WHERE l.Status = 'Enabled' AND EXISTS (SELECT 1 FROM rp_ExplorerCompletions e WHERE e.LocID = l.ID AND e.UUID = ?)"
					+ " GROUP BY l.Difficulty")) {
				ps.setString(1, uuid.toString());
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) d.el += elPoints(rs.getInt(1)) * rs.getInt(2);
				}
			}
			loadRules(c, d);
			if (offline) {
				try (PreparedStatement ps = c.prepareStatement("SELECT permission FROM luckpermssur_user_permissions WHERE uuid = ? AND value = 1"
						+ " AND expiry = 0 AND server IN ('global', 'survival') AND world = 'global'")) {
					ps.setString(1, uuid.toString());
					try (ResultSet rs = ps.executeQuery()) {
						while (rs.next()) d.directNodes.add(rs.getString(1).toLowerCase(Locale.ROOT));
					}
				}
			}
		}
		return d;
	}

	static void loadRules(Connection c, Data d) throws SQLException {
		try (Statement st = c.createStatement()) {
			try (ResultSet rs = st.executeQuery("SELECT ID, Keyword, DisplayName FROM rp_CarnivalCategories ORDER BY ID")) {
				while (rs.next()) {
					Category k = new Category();
					k.id = rs.getInt(1); k.keyword = rs.getString(2); k.display = rs.getString(3);
					d.categories.add(k);
				}
			}
			try (ResultSet rs = st.executeQuery("SELECT Node, Points, Category FROM rp_CarnivalPermYields ORDER BY Node")) {
				while (rs.next()) {
					PermYield y = new PermYield();
					y.node = rs.getString(1); y.points = rs.getInt(2); y.category = rs.getString(3);
					d.perms.add(y);
				}
			}
			try (ResultSet rs = st.executeQuery("SELECT Objective, Multiplier, Category FROM rp_CarnivalScoreYields ORDER BY Objective")) {
				while (rs.next()) {
					ScoreYield y = new ScoreYield();
					y.objective = rs.getString(1); y.multiplier = rs.getInt(2); y.category = rs.getString(3);
					d.scores.add(y);
				}
			}
			try (ResultSet rs = st.executeQuery("SELECT ID, Node, MinPoints FROM rp_CarnivalThresholds ORDER BY MinPoints, ID")) {
				while (rs.next()) {
					Threshold t = new Threshold();
					t.id = rs.getInt(1); t.node = rs.getString(2); t.minPoints = rs.getInt(3);
					d.thresholds.add(t);
				}
			}
		}
	}

	/** Main thread only when op is online (permission and scoreboard reads). */
	static Result compute(OfflinePlayer op, Data d) {
		Result r = new Result();
		Map<String, String> catNames = new LinkedHashMap<>();
		for (Category k : d.categories) catNames.put(k.keyword, k.display);
		r.byCategory.put(MAZES, d.mazes);
		r.byCategory.put(PARKOURS, d.parkours);
		r.byCategory.put(EL, d.el);
		for (String display : catNames.values()) r.byCategory.put(display, 0);
		r.byCategory.put(OTHER, 0);

		Player online = op.getPlayer();
		for (PermYield y : d.perms) {
			boolean has = online != null
					? online.isPermissionSet(y.node) && online.hasPermission(y.node)
					: d.directNodes.contains(y.node.toLowerCase(Locale.ROOT));
			if (has) add(r, catNames, y.category, y.points);
		}
		String entry = op.getName();
		for (ScoreYield y : d.scores) {
			Objective o = entry == null ? null : Bukkit.getScoreboardManager().getMainScoreboard().getObjective(y.objective);
			if (o == null) continue;
			Score s = o.getScore(entry);
			int v = s.isScoreSet() ? s.getScore() : 0;
			if (v > 0) add(r, catNames, y.category, v * y.multiplier);
		}
		for (int v : r.byCategory.values()) r.total += v;
		return r;
	}

	private static void add(Result r, Map<String, String> catNames, String keyword, int points) {
		String display = keyword == null ? null : catNames.get(keyword);
		r.byCategory.merge(display == null ? OTHER : display, points, Integer::sum);
	}

	// ------------------------------------------------------------------ store / thresholds / entry points

	static void store(UUID uuid, int total) {
		try (Connection c = db().openConnection();
			 PreparedStatement ps = c.prepareStatement("INSERT INTO rp_CarnivalPointTotals (UUID, Total, CalculatedAt) VALUES (?, ?, ?)"
					 + " ON DUPLICATE KEY UPDATE Total = VALUES(Total), CalculatedAt = VALUES(CalculatedAt)")) {
			ps.setString(1, uuid.toString());
			ps.setInt(2, total);
			ps.setLong(3, System.currentTimeMillis());
			ps.executeUpdate();
		} catch (SQLException e) {
			RunicParadise.getInstance().getLogger().warning("[Carnival] store failed for " + uuid + ": " + e.getMessage());
		}
	}

	/** Main thread. Grants every threshold node the total has reached that the player doesn't have yet. */
	static void applyThresholds(Player p, Data d, int total) {
		for (Threshold t : d.thresholds) {
			if (t.minPoints <= total && !p.hasPermission(t.node)) {
				Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "lp user " + p.getName() + " permission set " + t.node + " true");
			}
		}
	}

	/**
	 * Online player, main thread: calculate, store, apply thresholds. Null if OPped or on error (already logged).
	 * Used by /games, slot 17, completions, EL finds, /rs player and /rs carnival.
	 */
	static Result recalcOnline(Player p) {
		if (p.isOp()) return null;
		try {
			Data d = load(p.getUniqueId(), false);
			Result r = compute(p, d);
			store(p.getUniqueId(), r.total);
			applyThresholds(p, d, r.total);
			return r;
		} catch (SQLException e) {
			RunicParadise.getInstance().getLogger().warning("[Carnival] calculation failed for " + p.getName() + ": " + e.getMessage());
			return null;
		}
	}

	/** Offline player: calculate and show only (no store, no grants). Null if OPped or on error. */
	static Result calcOffline(OfflinePlayer op) {
		if (op.isOp()) return null;
		try {
			return compute(op, load(op.getUniqueId(), true));
		} catch (SQLException e) {
			RunicParadise.getInstance().getLogger().warning("[Carnival] offline calculation failed for " + op.getName() + ": " + e.getMessage());
			return null;
		}
	}

	/** Login: database reads off the main thread, permission/scoreboard checks and grants on it. No message at all. */
	static void onLogin(Player p) {
		if (p.isOp()) return;
		UUID id = p.getUniqueId();
		Bukkit.getScheduler().runTaskAsynchronously(RunicParadise.getInstance(), () -> {
			Data d;
			try {
				d = load(id, false);
			} catch (SQLException e) {
				RunicParadise.getInstance().getLogger().warning("[Carnival] login calculation failed for " + p.getName() + ": " + e.getMessage());
				return;
			}
			Bukkit.getScheduler().runTask(RunicParadise.getInstance(), () -> {
				if (!p.isOnline() || p.isOp()) return;
				Result r = compute(p, d);
				applyThresholds(p, d, r.total);
				Bukkit.getScheduler().runTaskAsynchronously(RunicParadise.getInstance(), () -> store(id, r.total));
			});
		});
	}

	/** After a first maze/parkour completion or an EL find: recalc and tell the player what they earned. */
	static void earned(Player p, int points) {
		if (points <= 0) return;
		if (p.isOp()) {
			p.sendMessage(OP_MESSAGE);
			return;
		}
		Result r = recalcOnline(p);
		if (r != null) {
			p.sendMessage("§d✦ §dYou earned §e+" + points + " §dCarnival Points! Your total is now §e" + r.total + "§d.");
		}
	}

	// ------------------------------------------------------------------ display

	/** Category totals in order: Mazes, Parkours, Explorers' League, custom categories (creation order), Other. */
	static void sendBreakdown(CommandSender to, String who, Result r) {
		to.sendMessage(Component.text("✦ ", NamedTextColor.LIGHT_PURPLE)
				.append(Component.text(who == null ? "Carnival Points: " : who + "'s Carnival Points: ", NamedTextColor.LIGHT_PURPLE))
				.append(Component.text(String.valueOf(r.total), NamedTextColor.YELLOW, TextDecoration.BOLD)));
		for (Map.Entry<String, Integer> e : r.byCategory.entrySet()) {
			if (OTHER.equals(e.getKey()) && e.getValue() == 0) continue;
			to.sendMessage(Component.text("   " + e.getKey() + ": ", NamedTextColor.GRAY)
					.append(Component.text(String.valueOf(e.getValue()), NamedTextColor.YELLOW)));
		}
	}

	/** /rs player card line. */
	static Component cardLine(OfflinePlayer op) {
		if (op.isOp()) return CoreActions.fields("Carnival Points", Component.text("not calculated (player is OPped)", NamedTextColor.GRAY));
		Player p = op.getPlayer();
		Result r = p != null ? recalcOnline(p) : calcOffline(op);
		return CoreActions.fields("Carnival Points", r == null ? Component.text("unavailable", NamedTextColor.RED)
				: Component.text(String.valueOf(r.total), NamedTextColor.YELLOW));
	}

	// ------------------------------------------------------------------ /rs carnival and the Carnival Point Logics menu

	static void register() {
		StaffRegistry.register(StaffAction.of("carnival", "Players").icon("EMERALD").targetsPlayer()
				.desc("A player's Carnival Points with the category breakdown (online: recalculated, stored, thresholds applied; offline: shown only)")
				.usage("<player>")
				.complete((s, a) -> a.length == 1 ? CoreActions.onlineNames() : null)
				.exec((s, a) -> {
					if (a.length != 1) {
						Ui.error(s, "Usage: /rs carnival <player>");
						return;
					}
					Player on = Bukkit.getPlayerExact(a[0]);
					OfflinePlayer op = on != null ? on : Bukkit.getOfflinePlayerIfCached(a[0]);
					if (op == null) {
						Ui.error(s, "No player called " + a[0] + " has played on this server.");
						return;
					}
					if (op.isOp()) {
						Ui.info(s, op.getName() + "'s Carnival Points: not calculated (player is OPped).");
						return;
					}
					Result r = on != null ? recalcOnline(on) : calcOffline(op);
					if (r == null) {
						Ui.error(s, "Couldn't calculate " + op.getName() + "'s Carnival Points (see console).");
						return;
					}
					sendBreakdown(s, op.getName(), r);
					if (on == null) Ui.info(s, op.getName() + " is offline: shown only (not stored, no thresholds granted).");
				}));

		StaffRegistry.register(StaffAction.of("carnivallogic", "Events & Games").icon("COMPARATOR").perm(EDIT_PERM).playersOnly()
				.desc("Carnival Point Logics: categories, permission and scoreboard yields, thresholds")
				.menu(CarnivalPoints::logicMenu)
				.exec((s, a) -> logicMenu((Player) s)));
	}

	private static Data rules() {
		Data d = new Data();
		try (Connection c = db().openConnection()) {
			loadRules(c, d);
		} catch (SQLException e) {
			RunicParadise.getInstance().getLogger().warning("[Carnival] rules load failed: " + e.getMessage());
		}
		return d;
	}

	private static boolean write(CommandSender s, String sql, Object... params) {
		try (Connection c = db().openConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
			for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
			ps.executeUpdate();
			return true;
		} catch (SQLException e) {
			Ui.error(s, "Couldn't save: " + e.getMessage());
			return false;
		}
	}

	private static String catDisplay(Data d, String keyword) {
		if (keyword == null) return "none (Other)";
		for (Category k : d.categories) if (k.keyword.equals(keyword)) return k.display;
		return keyword + " (deleted, counts as Other)";
	}

	static void logicMenu(Player p) {
		Data d = rules();
		Gui g = new Gui(3, "&8Carnival Point Logics");
		g.set(10, Gui.item("NAME_TAG", "&fCategories", "&7" + d.categories.size() + " custom categor" + (d.categories.size() == 1 ? "y" : "ies"),
				"&7Group permission and scoreboard", "&7yields in the breakdown.", "&eClick to manage"), (pl, t) -> categories(pl));
		g.set(12, Gui.item("PAPER", "&fManage Carnival Point permission yields", "&7" + d.perms.size() + " node(s)", "&eClick to manage"), (pl, t) -> permYields(pl));
		g.set(14, Gui.item("TARGET", "&fManage Carnival Point scoreboard yields", "&7" + d.scores.size() + " objective(s)", "&eClick to manage"), (pl, t) -> scoreYields(pl));
		g.set(16, Gui.item("BEACON", "&fThresholds", "&7" + d.thresholds.size() + " threshold(s)", "&7Grant a node once a player's", "&7total reaches a minimum.", "&eClick to manage"),
				(pl, t) -> thresholds(pl));
		g.set(18, Gui.item("ARROW", "&7« Back"), (pl, t) -> StaffMenu.area(pl, "Events & Games"));
		g.frameRow(0).frameRow(2);
		g.openLater(p);
	}

	// ---- categories

	static void categories(Player p) {
		Data d = rules();
		Gui g = new Gui(6, "&8Carnival categories");
		int slot = 0;
		for (Category k : d.categories) {
			if (slot >= 45) break;
			int used = 0;
			for (PermYield y : d.perms) if (k.keyword.equals(y.category)) used++;
			for (ScoreYield y : d.scores) if (k.keyword.equals(y.category)) used++;
			final int uses = used;
			g.set(slot++, Gui.item("NAME_TAG", "&b" + k.display, "&7Keyword: &f" + k.keyword + " &8(can't change)", "&7Used by &f" + used + " &7yield(s)",
					"", "&eLeft-click: rename  &8·  &cRight-click: delete"), (pl, t) -> {
				if (t.isRightClick()) {
					Confirm.menu(pl, "Delete category " + k.display, Collections.singletonList("&7Its " + uses + " yield(s) move to Other."), () -> {
						if (write(pl, "UPDATE rp_CarnivalPermYields SET Category = NULL WHERE Category = ?", k.keyword)
								&& write(pl, "UPDATE rp_CarnivalScoreYields SET Category = NULL WHERE Category = ?", k.keyword)
								&& write(pl, "DELETE FROM rp_CarnivalCategories WHERE ID = ?", k.id)) {
							Audit.log(pl, "carnival category delete", k.keyword + " (" + k.display + "), " + uses + " yield(s) -> Other");
						}
						categories(pl);
					}, () -> categories(pl));
				} else {
					ChatPrompt.ask(pl, "New display name for " + k.keyword + " (now \"" + k.display + "\")", txt -> {
						String name = txt.trim();
						if (name.isEmpty() || name.length() > 40) { Ui.error(pl, "Display names need 1-40 characters."); categories(pl); return; }
						if (write(pl, "UPDATE rp_CarnivalCategories SET DisplayName = ? WHERE ID = ?", name, k.id)) {
							Audit.log(pl, "carnival category rename", k.keyword + ": " + k.display + " -> " + name);
						}
						categories(pl);
					});
				}
			});
		}
		g.set(45, Gui.item("ARROW", "&7« Back"), (pl, t) -> logicMenu(pl));
		g.set(49, Gui.item("EMERALD", "&a&lAdd a category", "&7Keyword (a-z, 0-9, _; can't change", "&7later), then a display name."),
				(pl, t) -> ChatPrompt.ask(pl, "Keyword for the new category (a-z 0-9 _, max 32; can't be changed later)", kw -> {
					String key = kw.trim().toLowerCase(Locale.ROOT);
					if (!key.matches("[a-z0-9_]{1,32}")) { Ui.error(pl, "Keywords use a-z, 0-9 and _ only (1-32)."); categories(pl); return; }
					for (Category k : rules().categories) if (k.keyword.equals(key)) { Ui.error(pl, "That keyword already exists."); categories(pl); return; }
					ChatPrompt.ask(pl, "Display name for " + key + " (shown to players in the breakdown)", dn -> {
						String name = dn.trim();
						if (name.isEmpty() || name.length() > 40) { Ui.error(pl, "Display names need 1-40 characters."); categories(pl); return; }
						if (write(pl, "INSERT INTO rp_CarnivalCategories (Keyword, DisplayName, CreatedBy, CreatedAt) VALUES (?, ?, ?, ?)",
								key, name, pl.getName(), System.currentTimeMillis())) {
							Audit.log(pl, "carnival category add", key + " (" + name + ")");
							Ui.ok(pl, "Added category " + name + ".");
						}
						categories(pl);
					});
				}));
		g.frameRow(5);
		g.openLater(p);
	}

	/** Pick a category (or none) for a yield, then run done with the keyword (null = none). */
	static void pickCategory(Player p, String title, java.util.function.Consumer<String> done, Runnable back) {
		Data d = rules();
		Gui g = new Gui(6, title);
		int slot = 0;
		for (Category k : d.categories) {
			if (slot >= 45) break;
			g.set(slot++, Gui.item("NAME_TAG", "&b" + k.display, "&7" + k.keyword, "&eClick to pick"), (pl, t) -> done.accept(k.keyword));
		}
		g.set(45, Gui.item("ARROW", "&7« Back"), (pl, t) -> back.run());
		g.set(49, Gui.item("GRAY_DYE", "&fNo category", "&7Counts under Other"), (pl, t) -> done.accept(null));
		g.frameRow(5);
		g.openLater(p);
	}

	// ---- permission yields

	static void permYields(Player p) {
		Data d = rules();
		Gui g = new Gui(6, "&8Permission yields (" + d.perms.size() + ")");
		int slot = 0;
		for (PermYield y : d.perms) {
			if (slot >= 45) break;
			g.set(slot++, Gui.item("PAPER", "&f" + y.node, "&7Points: &e" + y.points, "&7Category: &f" + catDisplay(d, y.category), "",
					"&eLeft-click: points  &8·  &eShift-click: category", "&cRight-click: remove"), (pl, t) -> {
				if (t.isRightClick()) {
					Confirm.menu(pl, "Remove permission yield " + y.node, null, () -> {
						if (write(pl, "DELETE FROM rp_CarnivalPermYields WHERE Node = ?", y.node)) Audit.log(pl, "carnival perm yield remove", y.node);
						permYields(pl);
					}, () -> permYields(pl));
				} else if (t.isShiftClick()) {
					pickCategory(pl, "&8Category for " + y.node, kw -> {
						if (write(pl, "UPDATE rp_CarnivalPermYields SET Category = ? WHERE Node = ?", kw, y.node)) {
							Audit.log(pl, "carnival perm yield category", y.node + ": " + y.category + " -> " + kw);
						}
						permYields(pl);
					}, () -> permYields(pl));
				} else {
					askPoints(pl, "Points for " + y.node + " (now " + y.points + ")", v -> {
						if (write(pl, "UPDATE rp_CarnivalPermYields SET Points = ? WHERE Node = ?", v, y.node)) {
							Audit.log(pl, "carnival perm yield points", y.node + ": " + y.points + " -> " + v);
						}
						permYields(pl);
					}, () -> permYields(pl));
				}
			});
		}
		g.set(45, Gui.item("ARROW", "&7« Back"), (pl, t) -> logicMenu(pl));
		g.set(49, Gui.item("EMERALD", "&a&lAdd a permission yield", "&7Node (exact), then points, then", "&7an optional category."),
				(pl, t) -> ChatPrompt.ask(pl, "Permission node (exact match)", nodeTxt -> {
					String node = nodeTxt.trim();
					if (!node.matches("[A-Za-z0-9_.\\-*]{1,200}")) { Ui.error(pl, "That doesn't look like a permission node."); permYields(pl); return; }
					for (PermYield y : rules().perms) if (y.node.equalsIgnoreCase(node)) { Ui.error(pl, node + " already has a yield; edit it instead."); permYields(pl); return; }
					askPoints(pl, "Points for " + node, v -> pickCategory(pl, "&8Category for " + node, kw -> {
						if (write(pl, "INSERT INTO rp_CarnivalPermYields (Node, Points, Category) VALUES (?, ?, ?)", node, v, kw)) {
							Audit.log(pl, "carnival perm yield add", node + " = " + v + " (" + (kw == null ? "no category" : kw) + ")");
							Ui.ok(pl, "Added: " + node + " gives " + v + " point(s).");
						}
						permYields(pl);
					}, () -> permYields(pl)), () -> permYields(pl));
				}));
		g.frameRow(5);
		g.openLater(p);
	}

	// ---- scoreboard yields

	static void scoreYields(Player p) {
		Data d = rules();
		Gui g = new Gui(6, "&8Scoreboard yields (" + d.scores.size() + ")");
		int slot = 0;
		for (ScoreYield y : d.scores) {
			if (slot >= 45) break;
			boolean exists = Bukkit.getScoreboardManager().getMainScoreboard().getObjective(y.objective) != null;
			g.set(slot++, Gui.item("TARGET", "&f" + y.objective, "&7Multiplier: &e" + y.multiplier, "&7Category: &f" + catDisplay(d, y.category),
					exists ? "&8Objective exists" : "&c⚠ No such objective right now (counts 0)", "",
					"&eLeft-click: multiplier  &8·  &eShift-click: category", "&cRight-click: remove"), (pl, t) -> {
				if (t.isRightClick()) {
					Confirm.menu(pl, "Remove scoreboard yield " + y.objective, null, () -> {
						if (write(pl, "DELETE FROM rp_CarnivalScoreYields WHERE Objective = ?", y.objective)) Audit.log(pl, "carnival score yield remove", y.objective);
						scoreYields(pl);
					}, () -> scoreYields(pl));
				} else if (t.isShiftClick()) {
					pickCategory(pl, "&8Category for " + y.objective, kw -> {
						if (write(pl, "UPDATE rp_CarnivalScoreYields SET Category = ? WHERE Objective = ?", kw, y.objective)) {
							Audit.log(pl, "carnival score yield category", y.objective + ": " + y.category + " -> " + kw);
						}
						scoreYields(pl);
					}, () -> scoreYields(pl));
				} else {
					askPoints(pl, "Multiplier for " + y.objective + " (now " + y.multiplier + "; 0 allowed)", v -> {
						if (write(pl, "UPDATE rp_CarnivalScoreYields SET Multiplier = ? WHERE Objective = ?", v, y.objective)) {
							Audit.log(pl, "carnival score yield multiplier", y.objective + ": " + y.multiplier + " -> " + v);
						}
						scoreYields(pl);
					}, () -> scoreYields(pl));
				}
			});
		}
		g.set(45, Gui.item("ARROW", "&7« Back"), (pl, t) -> logicMenu(pl));
		g.set(49, Gui.item("EMERALD", "&a&lAdd a scoreboard yield", "&7Exact objective name, then a", "&7multiplier (0 or more), then an", "&7optional category."),
				(pl, t) -> ChatPrompt.ask(pl, "Exact scoreboard objective name", objTxt -> {
					String obj = objTxt.trim();
					if (!obj.matches("\\S{1,64}")) { Ui.error(pl, "Objective names have no spaces (max 64)."); scoreYields(pl); return; }
					for (ScoreYield y : rules().scores) if (y.objective.equals(obj)) { Ui.error(pl, obj + " already has a yield; edit it instead."); scoreYields(pl); return; }
					askPoints(pl, "Multiplier for " + obj + " (0 or more)", v -> pickCategory(pl, "&8Category for " + obj, kw -> {
						if (write(pl, "INSERT INTO rp_CarnivalScoreYields (Objective, Multiplier, Category) VALUES (?, ?, ?)", obj, v, kw)) {
							Audit.log(pl, "carnival score yield add", obj + " x" + v + " (" + (kw == null ? "no category" : kw) + ")");
							Ui.ok(pl, "Added: " + obj + " score x " + v + ".");
							if (Bukkit.getScoreboardManager().getMainScoreboard().getObjective(obj) == null) {
								Ui.info(pl, "Heads-up: there's no objective called " + obj + " right now; it counts 0 until it exists.");
							}
						}
						scoreYields(pl);
					}, () -> scoreYields(pl)), () -> scoreYields(pl));
				}));
		g.frameRow(5);
		g.openLater(p);
	}

	// ---- thresholds

	static void thresholds(Player p) {
		Data d = rules();
		Gui g = new Gui(6, "&8Carnival thresholds (" + d.thresholds.size() + ")");
		int slot = 0;
		for (Threshold th : d.thresholds) {
			if (slot >= 45) break;
			g.set(slot++, Gui.item("BEACON", "&f" + th.node, "&7Granted at &e" + th.minPoints + " &7points", "&8Never removed once granted", "",
					"&eLeft-click: minimum  &8·  &cRight-click: remove"), (pl, t) -> {
				if (t.isRightClick()) {
					Confirm.menu(pl, "Remove threshold " + th.node + " @ " + th.minPoints, Collections.singletonList("&7Players who already got it keep it."), () -> {
						if (write(pl, "DELETE FROM rp_CarnivalThresholds WHERE ID = ?", th.id)) Audit.log(pl, "carnival threshold remove", th.node + " @ " + th.minPoints);
						thresholds(pl);
					}, () -> thresholds(pl));
				} else {
					askPoints(pl, "Minimum total for " + th.node + " (now " + th.minPoints + ")", v -> {
						if (write(pl, "UPDATE rp_CarnivalThresholds SET MinPoints = ? WHERE ID = ?", v, th.id)) {
							Audit.log(pl, "carnival threshold edit", th.node + ": " + th.minPoints + " -> " + v);
						}
						thresholds(pl);
					}, () -> thresholds(pl));
				}
			});
		}
		g.set(45, Gui.item("ARROW", "&7« Back"), (pl, t) -> logicMenu(pl));
		g.set(49, Gui.item("EMERALD", "&a&lAdd a threshold", "&7Exact node, then the minimum total."),
				(pl, t) -> ChatPrompt.ask(pl, "Permission node to grant (exact)", nodeTxt -> {
					String node = nodeTxt.trim();
					if (!node.matches("[A-Za-z0-9_.\\-]{1,200}")) { Ui.error(pl, "That doesn't look like a permission node."); thresholds(pl); return; }
					askPoints(pl, "Minimum Carnival Points total for " + node, v -> {
						if (write(pl, "INSERT INTO rp_CarnivalThresholds (Node, MinPoints) VALUES (?, ?)", node, v)) {
							Audit.log(pl, "carnival threshold add", node + " @ " + v);
							Ui.ok(pl, "Added: " + node + " at " + v + " points. Players get it on their next recalculation.");
						}
						thresholds(pl);
					}, () -> thresholds(pl));
				}));
		g.frameRow(5);
		g.openLater(p);
	}

	private static void askPoints(Player p, String question, java.util.function.IntConsumer then, Runnable back) {
		ChatPrompt.ask(p, question + " (whole number, 0 or more)", txt -> {
			if (!txt.trim().matches("\\d{1,7}")) {
				Ui.error(p, "Use a whole number, 0 or more.");
				back.run();
				return;
			}
			then.accept(Integer.parseInt(txt.trim()));
		});
	}
}
