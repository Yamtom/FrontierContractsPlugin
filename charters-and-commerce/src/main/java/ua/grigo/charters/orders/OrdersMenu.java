package ua.grigo.charters.orders;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

final class OrdersMenu implements InventoryHolder {
    private final Inventory inventory;
    private final Map<Integer, Runnable> actions = new HashMap<>();

    OrdersMenu(String title, int size) {
        inventory = Bukkit.createInventory(this, size, Component.text(title));
    }

    void button(int slot, Material type, String label, List<String> details, Runnable action) {
        var icon = new ItemStack(type);
        var meta = icon.getItemMeta();
        meta.displayName(Component.text(label, NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false));
        if (details != null && !details.isEmpty()) {
            meta.lore(details.stream()
                .map(s -> (Component) Component.text(s, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false))
                .toList());
        }
        icon.setItemMeta(meta);
        inventory.setItem(slot, icon);
        if (action != null) actions.put(slot, action);
    }

    /** The first line is the item name, the rest is its lore. */
    void button(int slot, Material type, List<Component> lines, Runnable action) {
        button(slot, new ItemStack(type), lines, action);
    }
    void button(int slot, ItemStack item, List<Component> lines, Runnable action) {
        var icon = item.clone();
        var meta = icon.getItemMeta();
        meta.displayName(lines.getFirst());
        meta.lore(lines.subList(1,lines.size()));
        icon.setItemMeta(meta);
        inventory.setItem(slot, icon);
        if (action != null) actions.put(slot, action);
    }

    Runnable action(int slot) { return actions.get(slot); }
    void open(Player player) { player.openInventory(inventory); }
    @Override public Inventory getInventory() { return inventory; }
}
