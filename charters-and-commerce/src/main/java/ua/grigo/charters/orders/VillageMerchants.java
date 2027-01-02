package ua.grigo.charters.orders;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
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
import org.bukkit.util.BoundingBox;

final class VillageMerchants {
    private static final List<String> NAMES=List.of("Остап","Орися","Левко","Марія","Сава","Лада",
        "Мирон","Соломія","Назар","Ярина","Тарас","Зоряна","Марко","Ганна","Роман","Уляна");

    private VillageMerchants() {}

    record OfferSnapshot(Map<String,Integer> boardUsed,Map<String,Long> pendingWork,long nowSeconds) {}

    static void open(Player player,Location board,String pool,Runnable back,MerchantOrder.Rules rules,
                     BiConsumer<Villager,Consumer<OfferSnapshot>> loadSnapshot,BiConsumer<Offer,Runnable> order) {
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
        list(player,villagers,0,back,village.bounds(),rules,loadSnapshot,order);
    }

    private static void list(Player player,List<Villager> villagers,int page,Runnable back,BoundingBox bounds,
                             MerchantOrder.Rules rules,BiConsumer<Villager,Consumer<OfferSnapshot>> loadSnapshot,
                             BiConsumer<Offer,Runnable> order) {
        var menu=new OrdersMenu("Торговці села · "+(page+1),36);
        int start=page*27;
        for (int slot=0;slot<27 && start+slot<villagers.size();slot++) {
            var villager=villagers.get(start+slot);
            var lines=new java.util.ArrayList<Component>();
            lines.add(title(villager));
            lines.add(Component.translatable("entity.minecraft.villager."+villager.getProfession().getKey().getKey()));
            int total=villager.getRecipeCount();
            int inStock=0;
            for (var r:villager.getRecipes()) if (r.getUses()<r.getMaxUses()) inStock++;
            lines.add(Component.text(inStock<total
                ? "В наявності · "+inStock+" із "+total
                : "Пропозицій · "+total,NamedTextColor.GRAY));
            Runnable reopenList=()->list(player,villagers,page,back,bounds,rules,loadSnapshot,order);
            menu.button(slot,Material.EMERALD,lines,()->openOffers(player,villager,0,reopenList,bounds,rules,loadSnapshot,order));
        }
        if (villagers.isEmpty()) menu.button(13,Material.MAP,"Торговців не видно",
            List.of("Тут відображаються торговці із завантаженої частини села."),null);
        if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),
            ()->list(player,villagers,page-1,back,bounds,rules,loadSnapshot,order));
        menu.button(31,Material.OAK_SIGN,"До дошки",List.of(),back);
        if (start+27<villagers.size()) menu.button(35,Material.ARROW,"Далі",List.of(),
            ()->list(player,villagers,page+1,back,bounds,rules,loadSnapshot,order));
        menu.open(player);
    }

    private static void openOffers(Player player,Villager villager,int page,Runnable back,BoundingBox bounds,
                                   MerchantOrder.Rules rules,BiConsumer<Villager,Consumer<OfferSnapshot>> loadSnapshot,
                                   BiConsumer<Offer,Runnable> order) {
        if (!villager.isValid() || villager.isDead()) {
            player.sendMessage("Торговець зараз недоступний. Відкрий перелік торговців ще раз.");
            back.run();
            return;
        }
        if (loadSnapshot==null) {
            offers(player,villager,page,back,bounds,rules,loadSnapshot,order,new OfferSnapshot(Map.of(),Map.of(),0));
            return;
        }
        loadSnapshot.accept(villager,snapshot->offers(player,villager,page,back,bounds,rules,loadSnapshot,order,snapshot));
    }

    private static void offers(Player player,Villager villager,int page,Runnable back,BoundingBox bounds,
                               MerchantOrder.Rules rules,BiConsumer<Villager,Consumer<OfferSnapshot>> loadSnapshot,
                               BiConsumer<Offer,Runnable> order,OfferSnapshot snapshot) {
        if (!player.isOnline()) return;
        if (!villager.isValid() || villager.isDead()) {
            player.sendMessage("Торговець зараз недоступний. Відкрий перелік торговців ще раз.");
            back.run();
            return;
        }
        var menu=new OrdersMenu("Пропозиції торговця · "+(page+1),36);
        List<MerchantRecipe> offers=villager.getRecipes();
        int start=page*27;
        for (int slot=0;slot<27 && start+slot<offers.size();slot++) {
            int index=start+slot;
            var offer=offers.get(index);
            var lines=new java.util.ArrayList<Component>();
            lines.add(stack(offer.getResult()));
            for (var ingredient:offer.getIngredients()) {
                if (!ingredient.getType().isAir())
                    lines.add(Component.text("Базова ціна · ",NamedTextColor.GRAY).append(stack(ingredient)));
            }
            int maxUses=Math.max(0,offer.getMaxUses());
            int left=Math.max(0,maxUses-offer.getUses());
            String offerKey=MerchantOrder.offerKey(villager.getUniqueId(),index);
            Long readyAt=snapshot.pendingWork().get(offerKey);
            if (left<=0) {
                lines.add(Component.text("Партію розпродано (0 із "+maxUses+")",NamedTextColor.RED));
            } else {
                lines.add(Component.text("Запас торговця · "+left+" із "+maxUses,NamedTextColor.GRAY));
            }
            if (readyAt!=null && snapshot.nowSeconds()>0) {
                lines.add(Component.text("Твоє замовлення в дорозі · "
                    +OrdersModule.timeLeft(Math.max(0,readyAt-snapshot.nowSeconds())),NamedTextColor.YELLOW));
            }
            Runnable action=null;
            if (rules.deferred() && order!=null && left>0) {
                var terms=quote(villager,index,offer);
                if (terms==null) {
                    lines.add(Component.text("Особливий товар · купуй напряму в торговця",NamedTextColor.GRAY));
                } else {
                    int usedOnBoard=snapshot.boardUsed().getOrDefault(terms.offer(),0);
                    int boardLeft=Math.max(0,rules.stock()-usedOnBoard);
                    int avail=MerchantOrder.available(offer.getUses(),maxUses,usedOnBoard,rules.stock());
                    if (avail>0) {
                        lines.add(Component.text("Через дошку · ще "+avail+" (ліміт "+boardLeft+"/"+rules.stock()
                            +" за "+rules.windowHours()+" год)",NamedTextColor.GREEN));
                        lines.add(Component.text("Натисни, щоб замовити · "+rules.waitMinutes()+" хв (списує 1 із запасу)",
                            NamedTextColor.GREEN));
                        Runnable reopenOffers=()->openOffers(player,villager,page,back,bounds,rules,loadSnapshot,order);
                        action=()->order.accept(new Offer(villager,index,bounds,terms),reopenOffers);
                    } else if (boardLeft==0) {
                        lines.add(Component.text("Ліміт дошки вичерпано ("+rules.stock()+"/"+rules.stock()
                            +" за "+rules.windowHours()+" год)",NamedTextColor.YELLOW));
                        lines.add(Component.text("Купи напряму в торговця або повернися пізніше",NamedTextColor.GRAY));
                    }
                }
            }
            menu.button(slot,offer.getResult(),lines,action);
        }
        var location=new java.util.ArrayList<Component>();
        location.add(title(villager));
        location.add(position("Торговець",villager.getLocation()));
        var work=villager.getMemory(MemoryKey.JOB_SITE);
        if (work!=null) location.add(position("Робоче місце",work));
        var home=villager.getMemory(MemoryKey.HOME);
        if (home!=null) location.add(position("Ліжко",home));
        location.add(Component.text("Для особистої ціни зі знижками звернись до торговця напряму",NamedTextColor.GRAY));
        menu.button(33,Material.COMPASS,location,null);
        if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),
            ()->openOffers(player,villager,page-1,back,bounds,rules,loadSnapshot,order));
        menu.button(31,Material.OAK_SIGN,"До торговців",List.of(),back);
        if (start+27<offers.size()) menu.button(35,Material.ARROW,"Далі",List.of(),
            ()->openOffers(player,villager,page+1,back,bounds,rules,loadSnapshot,order));
        menu.open(player);
    }

    record Offer(Villager merchant,int index,BoundingBox village,MerchantOrder terms) {
        boolean isCurrent(Player player) {
            return merchant.isValid() && !merchant.isDead() && merchant.getWorld().equals(player.getWorld())
                && village.contains(player.getLocation().toVector()) && village.contains(merchant.getLocation().toVector())
                && index>=0 && index<merchant.getRecipeCount()
                && terms.equals(quote(merchant,index,merchant.getRecipe(index)));
        }

        /** Reserves one unit of the villager's real recipe stock on the main thread before writing to SQLite. */
        String reserve(Player player) {
            if (!merchant.isValid() || merchant.isDead() || !merchant.getWorld().equals(player.getWorld())
                || !village.contains(player.getLocation().toVector()) || !village.contains(merchant.getLocation().toVector())
                || index<0 || index>=merchant.getRecipeCount()) {
                return "Пропозиція змінилася або торговець зараз недоступний.";
            }
            MerchantRecipe recipe=merchant.getRecipe(index);
            if (!sameOffer(merchant,index,recipe,terms)) {
                return "Пропозиція змінилася або торговець зараз недоступний.";
            }
            if (recipe.getUses()>=recipe.getMaxUses()) {
                return "Партію вже розпродано: у торговця не лишилося запасу.";
            }
            recipe.setUses(recipe.getUses()+1);
            merchant.setRecipe(index,recipe);
            if (merchant.isTrading() && merchant.getTrader() instanceof Player trader) {
                trader.closeInventory();
                trader.sendMessage(Component.text("Торговець оновив запаси після замовлення на дошці — відкрий торгівлю ще раз.",
                    NamedTextColor.YELLOW));
            }
            return null;
        }

        /** Releases one reserved unit if the SQLite transaction fails after reserve(). */
        void release() {
            if (!merchant.isValid() || merchant.isDead() || index<0 || index>=merchant.getRecipeCount()) return;
            MerchantRecipe recipe=merchant.getRecipe(index);
            if (sameOffer(merchant,index,recipe,terms) && recipe.getUses()>0) {
                recipe.setUses(recipe.getUses()-1);
                merchant.setRecipe(index,recipe);
            }
        }
    }

    static boolean sameOffer(Villager merchant,int index,MerchantRecipe recipe,MerchantOrder terms) {
        if (!plain(recipe.getResult())) return false;
        var price=plainPrice(recipe);
        if (price==null) return false;
        return terms.equals(new MerchantOrder(MerchantOrder.offerKey(merchant.getUniqueId(),index),price,
            recipe.getResult().getType().name(),recipe.getResult().getAmount()));
    }

    /** Returns true when a matching live recipe exists on the villager and none of them have remaining stock. */
    static boolean matchesLiveExhausted(Villager villager,MerchantRecipe trade) {
        if (!plain(trade.getResult())) return false;
        var tradePrice=plainPrice(trade);
        if (tradePrice==null) return false;
        boolean found=false;
        for (var live:villager.getRecipes()) {
            if (!plain(live.getResult())) continue;
            if (!live.getResult().getType().equals(trade.getResult().getType())
                || live.getResult().getAmount()!=trade.getResult().getAmount()
                || live.getMaxUses()!=trade.getMaxUses()) continue;
            if (!tradePrice.equals(plainPrice(live))) continue;
            found=true;
            if (live.getUses()<live.getMaxUses()) return false;
        }
        return found;
    }

    private static MerchantOrder quote(Villager merchant,int index,MerchantRecipe recipe) {
        if (recipe.getUses()>=recipe.getMaxUses() || !plain(recipe.getResult())) return null;
        var price=plainPrice(recipe);
        if (price==null) return null;
        return new MerchantOrder(MerchantOrder.offerKey(merchant.getUniqueId(),index),price,
            recipe.getResult().getType().name(),recipe.getResult().getAmount());
    }

    private static Map<String,Integer> plainPrice(MerchantRecipe recipe) {
        var price=new TreeMap<String,Integer>();
        for (var ingredient:recipe.getIngredients()) {
            if (ingredient==null || ingredient.getType().isAir()) continue;
            if (!plain(ingredient)) return null;
            price.merge(ingredient.getType().name(),ingredient.getAmount(),Integer::sum);
        }
        return price.isEmpty()?null:price;
    }

    private static boolean plain(ItemStack item) {
        return item!=null && !item.getType().isAir() && item.isSimilar(Items.stack(item.getType().name()));
    }

    static Component title(Villager villager) {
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
