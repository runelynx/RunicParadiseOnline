package io.github.runelynx.runicparadise;

import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;

/**
 * Marks an inventory as one of RunicParadise's own menus, and says which one.
 *
 * Click handlers identify menus by this holder, NEVER by the title text. Titles are not trustworthy:
 * - other menus can contain the same words (the /rs "Explorer's League" browser, or EL location #87
 *   "Runic Carnival Freakshow", were treated as /games menus, 2026-12-08);
 * - titles include player and location names, which nobody controls;
 * - any player can rename a chest in an anvil to e.g. "SkyNet Warp Orb" and its slots would act as the menu.
 * A holder is an object only this plugin can create, so none of that can match.
 *
 * Use {@link #create} instead of Bukkit.createInventory(null, ...), and {@link #of} in event handlers.
 */
public final class RunicMenu implements InventoryHolder {

	public enum Type {
		PROFILE_MAIN, PROFILE_KILLS, PROFILE_CHAT,
		SKYNET,
		CARNIVAL_MAIN, CARNIVAL_MAZES, CARNIVAL_PARKOURS, CARNIVAL_ARENAS, EXPLORERS,
		FAITH
	}

	private final Type type;
	private Inventory inventory;

	private RunicMenu(Type type) {
		this.type = type;
	}

	public Type type() {
		return type;
	}

	@Override
	public Inventory getInventory() {
		return inventory;
	}

	/** Create a menu inventory tagged with its type. The title is display-only. */
	public static Inventory create(Type type, int size, String title) {
		RunicMenu menu = new RunicMenu(type);
		menu.inventory = Bukkit.createInventory(menu, size, title);
		return menu.inventory;
	}

	/** The type of RunicParadise menu shown in this view, or null if the top inventory is not one of ours. */
	public static Type of(InventoryView view) {
		if (view == null) {
			return null;
		}
		// false = don't snapshot block inventories (chests etc.); we only care whether it is our holder
		InventoryHolder holder = view.getTopInventory().getHolder(false);
		return holder instanceof RunicMenu ? ((RunicMenu) holder).type : null;
	}
}
