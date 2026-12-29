package ua.grigo.charters.orders;

import java.util.Comparator;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.entity.memory.MemoryKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;

final class VillageMerchants {
    private static final List<String> NAMES=List.of("Остап","Орися","Левко","Марія","Сава","Лада",
        "Мирон","Соломія","Назар","Ярина","Тарас","Зоряна","Марко","Ганна","Роман","Уляна");

    private VillageMerchants() {}

    static void open(Player player,Location board,String pool,Runnable back) {
        // Only show merchants of the physical village that owns this board.
        if (!board.getWorld().isChunkLoaded(board.getBlockX()>>4,board.getBlockZ()>>4)) {
            player.sendMessage("Відкрий дошку села ще раз.");
            return;
        }
        var village=VillageFunds.find(board.getBlock());
        if (village==null || !village.pool().equals(pool)) {
            player.sendMessage("Перелік торговців доступний на дошці розпізнаного села.");
            return;
        }
        var villagers=board.getWorld().getNearbyEntities(village.bounds(),entity->entity instanceof Villager)
            .stream().map(Villager.class::cast)
            .filter(v->v.isAdult() && v.isValid()
                && v.getProfession()!=Villager.Profession.NONE && v.getProfession()!=Villager.Profession.NITWIT)
            .filter(v->!v.getRecipes().isEmpty())
            .sorted(Comparator.comparing((Villager v)->v.getProfession().getKey().getKey())
                .thenComparing(Villager::getUniqueId))
            .toList();
        list(player,villagers,0,back);
    }

    private static void list(Player player,List<Villager> villagers,int page,Runnable back) {
        var menu=new OrdersMenu("Торговці села · "+(page+1),36);
        int start=page*27;
        for (int slot=0;slot<27 && start+slot<villagers.size();slot++) {
            var villager=villagers.get(start+slot);
            var lines=new java.util.ArrayList<Component>();
            lines.add(title(villager));
            lines.add(Component.translatable("entity.minecraft.villager."+villager.getProfession().getKey().getKey()));
            lines.add(Component.text("Пропозицій · "+villager.getRecipeCount(),NamedTextColor.GRAY));
            menu.button(slot,Material.EMERALD,lines,()->offers(player,villager,0,()->list(player,villagers,page,back)));
        }
        if (villagers.isEmpty()) menu.button(13,Material.MAP,"Торговців не видно",
            List.of("Тут відображаються торговці із завантаженої частини села."),null);
        if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),()->list(player,villagers,page-1,back));
        menu.button(31,Material.OAK_SIGN,"До дошки",List.of(),back);
        if (start+27<villagers.size()) menu.button(35,Material.ARROW,"Далі",List.of(),()->list(player,villagers,page+1,back));
        menu.open(player);
    }

    private static void offers(Player player,Villager villager,int page,Runnable back) {
        if (!villager.isValid() || villager.isDead()) {
            player.sendMessage("Торговець зараз недоступний. Відкрий перелік торговців ще раз.");
            back.run();
            return;
        }
        var menu=new OrdersMenu("Пропозиції торговця · "+(page+1),36);
        List<MerchantRecipe> offers=villager.getRecipes();
        int start=page*27;
        for (int slot=0;slot<27 && start+slot<offers.size();slot++) {
            var offer=offers.get(start+slot);
            var lines=new java.util.ArrayList<Component>();
            lines.add(stack(offer.getResult()));
            for (var ingredient:offer.getIngredients()) {
                if (!ingredient.getType().isAir())
                    lines.add(Component.text("Базова ціна · ",NamedTextColor.GRAY).append(stack(ingredient)));
            }
            if (offer.getUses()>=offer.getMaxUses()) lines.add(Component.text("Партію розпродано",NamedTextColor.RED));
            menu.button(slot,offer.getResult(),lines,null);
        }
        var location=new java.util.ArrayList<Component>();
        location.add(title(villager));
        location.add(position("Торговець",villager.getLocation()));
        var work=villager.getMemory(MemoryKey.JOB_SITE);
        if (work!=null) location.add(position("Робоче місце",work));
        var home=villager.getMemory(MemoryKey.HOME);
        if (home!=null) location.add(position("Ліжко",home));
        location.add(Component.text("Ціну перед оплатою покаже торговець",NamedTextColor.GRAY));
        menu.button(33,Material.COMPASS,location,null);
        if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),()->offers(player,villager,page-1,back));
        menu.button(31,Material.OAK_SIGN,"До торговців",List.of(),back);
        if (start+27<offers.size()) menu.button(35,Material.ARROW,"Далі",List.of(),()->offers(player,villager,page+1,back));
        menu.open(player);
    }

    private static Component title(Villager villager) {
        var name=villager.customName();
        if (name==null) name=Component.text(NAMES.get(Math.floorMod(villager.getUniqueId().hashCode(),NAMES.size())));
        return name.colorIfAbsent(NamedTextColor.WHITE).decoration(TextDecoration.ITALIC,false);
    }

    private static Component stack(ItemStack stack) {
        return stack.displayName().append(Component.text(" × "+stack.getAmount())).decoration(TextDecoration.ITALIC,false);
    }

    private static Component position(String label,Location location) {
        return Component.text(label+" · "+location.getBlockX()+" "+location.getBlockY()+" "+location.getBlockZ(),
            NamedTextColor.GRAY);
    }
}
