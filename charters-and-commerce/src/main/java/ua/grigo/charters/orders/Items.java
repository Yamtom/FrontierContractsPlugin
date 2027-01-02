package ua.grigo.charters.orders;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.persistence.PersistentDataType;

/** Real items behind the keys kept in accounts. */
final class Items {
    private static final NamespacedKey COPY=NamespacedKey.fromString("chartersorders:copy");
    private static final NamespacedKey BALE_ORDER=NamespacedKey.fromString("chartersorders:bale_order");
    private static final NamespacedKey BALE_ITEM=NamespacedKey.fromString("chartersorders:bale_item");
    private static final NamespacedKey BALE_QTY=NamespacedKey.fromString("chartersorders:bale_qty");
    record CargoBale(long orderId,String itemKey,int units) {}
    private Items() {}

    /** Builds an unstackable cargo bale carrying {@code units} of {@code itemKey} for a {@code DELIVER} route. */
    static ItemStack cargoBale(long orderId,String itemKey,int units,String destLabel) {
        var stack=new ItemStack(Material.BARREL);
        var meta=stack.getItemMeta();
        meta.setMaxStackSize(1);
        var pdc=meta.getPersistentDataContainer();
        pdc.set(BALE_ORDER,PersistentDataType.LONG,orderId);
        pdc.set(BALE_ITEM,PersistentDataType.STRING,itemKey);
        pdc.set(BALE_QTY,PersistentDataType.INTEGER,Math.max(1,units));
        meta.displayName(Component.text("Тюк вантажу: ",NamedTextColor.GOLD)
            .append(name(itemKey).color(NamedTextColor.YELLOW))
            .append(Component.text(" × "+units,NamedTextColor.WHITE))
            .decoration(TextDecoration.ITALIC,false));
        meta.lore(List.of(
            Component.text("Рейс #"+orderId+(destLabel==null || destLabel.isBlank()?"":" → "+destLabel),NamedTextColor.GRAY)
                .decoration(TextDecoration.ITALIC,false),
            Component.text("Не складається · клади у віслюка, човен чи вагонетку зі скринею",NamedTextColor.DARK_GRAY)
                .decoration(TextDecoration.ITALIC,false)));
        stack.setItemMeta(meta);
        return stack;
    }

    static CargoBale readBale(ItemStack stack) {
        if (stack==null || stack.isEmpty() || !stack.hasItemMeta()) return null;
        var pdc=stack.getItemMeta().getPersistentDataContainer();
        Long orderId=pdc.get(BALE_ORDER,PersistentDataType.LONG);
        String itemKey=pdc.get(BALE_ITEM,PersistentDataType.STRING);
        Integer qty=pdc.get(BALE_QTY,PersistentDataType.INTEGER);
        if (orderId==null || itemKey==null || qty==null || qty<=0) return null;
        return new CargoBale(orderId,itemKey,qty);
    }

    /** One item, or null if this server no longer knows its material or enchantment. */
    static ItemStack stack(String key) {
        if (!Book.is(key)) {
            var material=Material.matchMaterial(key);
            return material==null || !material.isItem() || material.isAir() ? null : new ItemStack(material);
        }
        var book=Book.parse(key);
        var enchantment=enchantment(book);
        if (enchantment==null) return null;
        var stack=new ItemStack(Material.ENCHANTED_BOOK);
        var meta=(EnchantmentStorageMeta)stack.getItemMeta();
        meta.addStoredEnchant(enchantment,book.level(),true);
        if (book.copy()) {
            meta.getPersistentDataContainer().set(COPY,PersistentDataType.BYTE,(byte)1);
            meta.lore(List.of(Component.text("Копія зі Скрипторію",NamedTextColor.GRAY).decoration(TextDecoration.ITALIC,false)));
        }
        stack.setItemMeta(meta);
        return stack;
    }
    static Component name(String key) {
        if (MaterialGroups.isGroup(key)) {
            String label=MaterialGroups.DEFAULT.labelUk(key);
            return Component.text(label!=null?label:key);
        }
        if (!Book.is(key)) {
            var material=Material.matchMaterial(key);
            return material==null ? Component.text(key) : Component.translatable(material.translationKey());
        }
        var book=Book.parse(key);
        var enchantment=enchantment(book);
        // The enchantment brings its own colour, which would look like a state in a menu.
        var name=Component.translatable(Material.ENCHANTED_BOOK.translationKey()).append(Component.text(": "))
            .append(enchantment==null ? Component.text(book.enchantment()+" "+book.level())
                : enchantment.displayName(book.level()).color(null));
        return book.copy() ? name.append(Component.text(" (копія)")) : name;
    }
    static Component count(String key,long n) { return name(key).append(Component.text(" × "+n)); }

    /** The sample in this stack, or null: a book that a plain one could not replace exactly, such as a renamed one, is refused. */
    static Book sample(ItemStack held) {
        if (!(held.getItemMeta() instanceof EnchantmentStorageMeta meta) || meta.getStoredEnchants().size()!=1) return null;
        var stored=meta.getStoredEnchants().entrySet().iterator().next();
        if (stored.getValue()<1 || stored.getValue()>stored.getKey().getMaxLevel()) return null;
        var book=new Book(stored.getKey().getKey().toString(),stored.getValue());
        return held.isSimilar(stack(book.key())) ? book : null;
    }
    /** How much an anvil values one level of this enchantment: 1 for common ones, up to 8 for the rarest. */
    static int anvilCost(Book book) {
        var enchantment=enchantment(book);
        return enchantment==null ? 0 : Math.max(1,enchantment.getAnvilCost());
    }
    private static Enchantment enchantment(Book book) {
        var key=NamespacedKey.fromString(book.enchantment());
        return key==null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(key);
    }
}
