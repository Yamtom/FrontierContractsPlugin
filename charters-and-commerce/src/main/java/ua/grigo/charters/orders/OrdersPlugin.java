package ua.grigo.charters.orders;

import org.bukkit.*;
import org.bukkit.block.Sign;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import io.papermc.paper.event.inventory.ItemCraftedEvent;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class OrdersPlugin extends JavaPlugin implements Listener {
    private final ExecutorService writer=Executors.newSingleThreadExecutor(r->new Thread(r,"orders-sqlite"));
    private OrderStore store;
    private Map<String,Spec> templates;
    private final Map<UUID,OrderStore.Order> tracking=new HashMap<>();
    private final Set<UUID> transfers=new HashSet<>();
    private final Set<UUID> failedSaves=new HashSet<>();
    private final Set<UUID> surveying=new HashSet<>();
    private NamespacedKey receipt, selected, boardKey;
    private static final DateTimeFormatter UTC=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    @Override public void onEnable() {
        try {
            saveDefaultConfig();
            templates=Templates.load(getConfig());
            Files.createDirectories(getDataFolder().toPath());
            Class.forName("org.sqlite.JDBC");
            store=new OrderStore(getDataFolder().toPath().resolve("orders.db"),Clock.systemUTC());
            store.transaction(()->{store.expire();return null;});
        } catch(Exception ex) {
            getLogger().log(Level.SEVERE,"Не вдалося запустити Orders",ex);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        receipt=new NamespacedKey(this,"inventory_receipt");
        selected=new NamespacedKey(this,"selected");
        boardKey=new NamespacedKey(this,"board");
        getServer().getPluginManager().registerEvents(this,this);
        for(Player p:Bukkit.getOnlinePlayers()) restore(p);
        getServer().getScheduler().runTaskTimer(this,()->{
            submit(()->{store.expire();return null;},unused->{},this::logFailure);
            for(var p:Bukkit.getOnlinePlayers()) survey(p);
        },20,20*5);
    }
    @Override public void onDisable() {
        if(store!=null) writer.execute(()->{try {store.close();} catch(Exception e){logFailure(e);} });
        writer.shutdown();
        try {writer.awaitTermination(30,TimeUnit.SECONDS);} catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    private void logFailure(Exception e) { getLogger().log(Level.SEVERE,"Помилка операції Orders",e); }
    private void main(Runnable callback) {
        if(isEnabled()) getServer().getScheduler().runTask(this,callback);
    }
    private <T> void submit(OrderStore.Work<T> work,Consumer<T> ok, Consumer<Exception> error) {
        writer.execute(()->{
            try { T result=store.transaction(work); main(()->ok.accept(result)); }
            catch(Exception e) {main(()->error.accept(e));}
        });
    }
    private void report(CommandSender who,Exception e) {
        if(e instanceof IllegalArgumentException) who.sendMessage(e.getMessage());
        else {logFailure(e);who.sendMessage("Помилка сховища. Перевірте журнал сервера.");}
    }
    private <T> void run(CommandSender who,OrderStore.Work<T> work,Consumer<T> ok) {
        submit(work,ok,e->report(who,e));
    }
    private void restore(Player p) {
        recover(p);
        Long id=p.getPersistentDataContainer().get(selected,PersistentDataType.LONG);
        if(id!=null) run(p,()->store.order(id),o->{
            if(p.isOnline() && Objects.equals(id,p.getPersistentDataContainer().get(selected,PersistentDataType.LONG)) && open(o))
                tracking.put(p.getUniqueId(),o);
        });
    }
    private boolean open(OrderStore.Order o) {
        return o.state().equals("OPEN") && Instant.now().getEpochSecond()<o.end();
    }
    private static String actor(Player p) {return p.getUniqueId().toString();}
    private static int positive(String arg) {
        try {int n=Integer.parseInt(arg); if(n>0)return n;} catch(NumberFormatException ignored){}
        throw new IllegalArgumentException("Введіть додатну цілу кількість.");
    }
    private static String pool(String name) {
        if(!name.matches("[a-z0-9_-]{1,48}")) throw new IllegalArgumentException("ID фонду: a–z, 0–9, _ або -.");
        return name;
    }
    private static String arg(String[] args,int i) {
        if(i>=args.length) throw new IllegalArgumentException("Бракує аргументу. /orders help");
        return args[i];
    }
    private static void admin(CommandSender s) {
        if(!s.hasPermission("orders.admin")) throw new IllegalArgumentException("Потрібен дозвіл orders.admin.");
    }
    private static Player player(CommandSender s) {
        if(s instanceof Player p) return p;
        throw new IllegalArgumentException("Команда доступна гравцю.");
    }
    @Override public boolean onCommand(CommandSender s,Command command,String alias,String[] args) {
        try {
            String action=args.length==0?"list":args[0].toLowerCase(Locale.ROOT);
            switch(action) {
                case "help" -> {
                    s.sendMessage("/orders [list] · info <id> · track <id> · submit <кількість> · pickup <кількість>");
                    s.sendMessage("/orders deposit <кількість у руці> · wallet · claim <предмет> <кількість> · recover");
                    s.sendMessage("/orders fund <фонд> <предмет> <кількість> · balance <фонд>");
                    if(s.hasPermission("orders.admin")) s.sendMessage("/orders templates · publish <шаблон> <фонд> · cancel <id> · board");
                }
                case "templates" -> s.sendMessage(String.join(", ",templates.keySet()));
                case "list" -> list(player(s),0);
                case "info","track" -> {
                    long id=positive(arg(args,1));
                    if(action.equals("info")) run(s,()->store.order(id),o->describe(o).forEach(s::sendMessage));
                    else track(player(s),id);
                }
                case "board" -> {
                    admin(s);var p=player(s);
                    var block=p.getTargetBlockExact(5);
                    if(block==null || !(block.getState() instanceof Sign sign))
                        throw new IllegalArgumentException("Подивіться на табличку в межах п’яти блоків.");
                    sign.getPersistentDataContainer().set(boardKey,PersistentDataType.BYTE,(byte)1);
                    if(!sign.update()) throw new IllegalArgumentException("Табличка змінилася.");
                    s.sendMessage("Дошку замовлень прив’язано.");
                }
                case "wallet","balance" -> {
                    String owner=action.equals("wallet")?actor(player(s)):OrderStore.fund(pool(arg(args,1)));
                    run(s,()->store.balances(owner),rows->s.sendMessage(rows.isEmpty()?"Рахунок порожній.":String.join(", ",rows)));
                }
                case "deposit" -> {
                    var p=player(s); int n=positive(arg(args,1));
                    transfer(p,p.getInventory().getItemInMainHand().getType(),n);
                }
                case "claim" -> transfer(player(s),Templates.material(arg(args,1)),-positive(arg(args,2)));
                case "recover" -> recover(player(s));
                case "fund" -> {
                    String from=actor(player(s)),pool=pool(arg(args,1)),item=Templates.material(arg(args,2)).name();
                    int n=positive(arg(args,3));
                    run(s,()->{store.fund(from,pool,item,n);return n;},v->s.sendMessage("Внесено до фонду: "+v));
                }
                case "publish" -> {
                    admin(s);var spec=templates.get(arg(args,1));String pool=pool(arg(args,2));
                    if(spec==null) throw new IllegalArgumentException("Невідомий шаблон. /orders templates");
                    run(s,()->store.publish(pool,spec),id->s.sendMessage("Опубліковано замовлення #"+id));
                }
                case "cancel" -> {
                    admin(s);long id=positive(arg(args,1));
                    run(s,()->{store.cancel(id);return id;},v->s.sendMessage("Замовлення закрито, фонд розподілено."));
                }
                case "submit","pickup" -> manual(player(s),action,positive(arg(args,1)));
                default -> s.sendMessage("/orders help");
            }
        } catch(IllegalArgumentException e) {report(s,e);}
        return true;
    }

    private void track(Player p,long id) {
        run(p,()->store.order(id),o->{
            if(!p.isOnline())return;
            if(!open(o)){p.sendMessage("Замовлення закрите.");return;}
            tracking.put(p.getUniqueId(),o);
            p.getPersistentDataContainer().set(selected,PersistentDataType.LONG,o.id());
            describe(o).forEach(p::sendMessage);
            p.sendMessage(o.spec().itemSubmission() ? "Поповніть рахунок через /orders deposit, потім /orders submit <кількість>." : switch(o.spec().kind()){
                case DELIVER -> "На початку маршруту /orders pickup <кількість> з рахунку, в кінці /orders submit <кількість>.";
                default -> "Виконуйте вказану дію. Внески зараховуються автоматично.";
            });
            survey(p);
        });
    }
    private void manual(Player p,String action,int n) {
        var o=tracking.get(p.getUniqueId());
        if(o==null || !open(o)) throw new IllegalArgumentException("Оберіть відкрите замовлення через /orders.");
        var kind=o.spec().kind(); boolean pickup=action.equals("pickup");
        if(kind==Spec.Kind.DELIVER) {
            var point=Templates.Point.read(pickup?o.spec().origin():o.spec().destination());
            if(!point.contains(p.getLocation())) throw new IllegalArgumentException("Потрібна точка: "+point.label());
        } else if(pickup || !o.spec().itemSubmission()) throw new IllegalArgumentException("Ця дія недоступна для обраного типу.");
        String actor=actor(p);
        run(p,()->{
            if(pickup){store.pickup(o.id(),actor,n);return n;}
            return store.contribute(o.id(),actor,kind,n);
        },v->p.sendMessage((pickup?"Завантажено: ":"Зараховано: ")+v));
    }
    private void activity(Player p,Spec.Kind kind,String target,int n) {
        var o=tracking.get(p.getUniqueId());
        if(o==null || !open(o) || o.spec().kind()!=kind || !o.spec().target().equals(target) || n<=0)return;
        String actor=actor(p);
        submit(()->store.contribute(o.id(),actor,kind,n),v->{if(p.isOnline() && v>0)p.sendMessage("#"+o.id()+" · зараховано "+v);},e->{
            if(e instanceof IllegalArgumentException)tracking.remove(p.getUniqueId(),o); else report(p,e);
        });
    }
    private void survey(Player p) {
        var uuid=p.getUniqueId();var o=tracking.get(uuid);
        if(o==null || !open(o) || o.spec().kind()!=Spec.Kind.EXPLORE || surveying.contains(uuid))return;
        var s=o.spec();var loc=p.getLocation();
        boolean matches=s.destination().isEmpty()?loc.getBlock().getBiome().getKey().toString().equals(s.target()):
            Templates.Point.read(s.destination()).contains(loc);
        if(!matches)return;
        surveying.add(uuid);
        submit(()->store.contribute(o.id(),uuid.toString(),Spec.Kind.EXPLORE,1),v->{
            surveying.remove(uuid);tracking.remove(uuid,o);
            if(p.isOnline() && v>0)p.sendMessage("Відвідування зараховано в #"+o.id());
        },e->{surveying.remove(uuid);if(e instanceof IllegalArgumentException)tracking.remove(uuid,o);else report(p,e);});
    }
    @EventHandler public void craft(ItemCraftedEvent e){activity(e.getPlayer(),Spec.Kind.CRAFT,e.getCraftedItem().getType().name(),e.getCraftedItem().getAmount());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void hunt(EntityDeathEvent e){
        var p=e.getEntity().getKiller();if(p!=null)activity(p,Spec.Kind.HUNT,e.getEntityType().name(),1);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void fish(PlayerFishEvent e){
        if(e.getState()==PlayerFishEvent.State.CAUGHT_FISH && e.getCaught() instanceof Item item)
            activity(e.getPlayer(),Spec.Kind.FISH,item.getItemStack().getType().name(),item.getItemStack().getAmount());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void move(PlayerMoveEvent e){
        if(e.hasChangedBlock() && tracking.containsKey(e.getPlayer().getUniqueId())) {
            if(tracking.get(e.getPlayer().getUniqueId()).spec().kind()==Spec.Kind.EXPLORE) surveyAtDestination(e);
        }
    }
    private void surveyAtDestination(PlayerMoveEvent e) {
        // Location becomes authoritative after movement (including teleports).
        var p=e.getPlayer();var o=tracking.get(p.getUniqueId());
        var dest=e.getTo();
        if(dest==null)return;
        var s=o.spec();
        if(s.destination().isEmpty()?dest.getBlock().getBiome().getKey().toString().equals(s.target()):Templates.Point.read(s.destination()).contains(dest))
            main(()->{if(p.isOnline())survey(p);});
    }
    @EventHandler public void join(PlayerJoinEvent e){restore(e.getPlayer());}
    @EventHandler public void quit(PlayerQuitEvent e){
        var id=e.getPlayer().getUniqueId();tracking.remove(id);failedSaves.remove(id);
    }

    private List<String> describe(OrderStore.Order o) {
        var s=o.spec();var lines=new ArrayList<String>();
        lines.add("#"+o.id()+" "+s.title()+" · "+o.state());
        lines.add(s.kind()+" · "+s.itemKey()+" · "+o.done()+"/"+s.goal());
        lines.add("Фонд "+o.pool()+" · нагорода "+s.amount()+" × "+s.reward());
        if(o.state().equals("OPEN"))
            lines.add("За решту роботи: "+(s.amount()-(long)s.amount()*o.done()/s.goal())+" × "+s.reward());
        lines.add("До "+UTC.format(Instant.ofEpochSecond(o.end())));
        if(!s.origin().isEmpty())lines.add("Звідки: "+Templates.Point.read(s.origin()).label());
        if(!s.destination().isEmpty())lines.add("Куди: "+Templates.Point.read(s.destination()).label());
        return lines;
    }
    private final class Board implements InventoryHolder {
        final Inventory inventory;
        final List<OrderStore.Order> rows;
        final int page;
        Board(List<OrderStore.Order> rows,int page){
            this.rows=rows;this.page=page;
            inventory=Bukkit.createInventory(this,36,"Замовлення · "+(page+1));
            for(int i=0;i<Math.min(rows.size(),27);i++){
                var lines=describe(rows.get(i)); inventory.setItem(i,icon(Material.PAPER,lines.getFirst(),lines.subList(1,lines.size())));
            }
            if(page>0)inventory.setItem(27,icon(Material.ARROW,"Назад",List.of()));
            if(rows.size()>27)inventory.setItem(35,icon(Material.ARROW,"Далі",List.of()));
        }
        public Inventory getInventory(){return inventory;}
    }
    private ItemStack icon(Material type,String title,List<String> lore){
        var item=new ItemStack(type);var meta=item.getItemMeta();meta.setDisplayName(title);meta.setLore(lore);item.setItemMeta(meta);return item;
    }
    private void list(Player p,int page){run(p,()->store.board(page),rows->{if(p.isOnline())p.openInventory(new Board(rows,page).inventory);});}
    @EventHandler(priority=EventPriority.HIGHEST) public void click(InventoryClickEvent e){
        if(!(e.getView().getTopInventory().getHolder() instanceof Board board))return;
        e.setCancelled(true);
        if(!(e.getWhoClicked() instanceof Player p))return;
        int slot=e.getRawSlot();
        if(slot>=0 && slot<Math.min(27,board.rows.size()))main(()->{p.closeInventory();track(p,board.rows.get(slot).id());});
        else if(slot==27 && board.page>0)main(()->list(p,board.page-1));
        else if(slot==35 && board.rows.size()>27)main(()->list(p,board.page+1));
    }
    @EventHandler public void drag(InventoryDragEvent e){if(e.getView().getTopInventory().getHolder() instanceof Board)e.setCancelled(true);}
    @EventHandler public void sign(PlayerInteractEvent e){
        if(e.getHand()==EquipmentSlot.HAND && e.getAction()==Action.RIGHT_CLICK_BLOCK && e.getClickedBlock()!=null
            && e.getClickedBlock().getState() instanceof Sign sign && sign.getPersistentDataContainer().has(boardKey,PersistentDataType.BYTE)){
            e.setCancelled(true);list(e.getPlayer(),0);
        }
    }

    private void recover(Player p) {
        UUID uuid=p.getUniqueId();String actor=uuid.toString();
        if(failedSaves.contains(uuid)){p.sendMessage("Увійдіть повторно для звірки збережених даних.");return;}
        if(!transfers.add(uuid))return;
        String last=p.getPersistentDataContainer().get(receipt,PersistentDataType.STRING);
        submit(()->{
            var pending=store.pending(actor);
            if(pending!=null)store.resolve(pending,pending.token().equals(last));
            return pending!=null;
        },had->{transfers.remove(uuid);if(had && p.isOnline())p.sendMessage("Предметний рахунок звірено.");},
        e->{transfers.remove(uuid);report(p,e);});
    }
    private void transfer(Player p,Material item,int delta) {
        if(item.isAir() || Math.abs((long)delta)>item.getMaxStackSize())
            throw new IllegalArgumentException("Одна операція переносить до одного стека.");
        UUID uuid=p.getUniqueId();String actor=uuid.toString();
        if(failedSaves.contains(uuid))throw new IllegalArgumentException("Увійдіть повторно для звірки збережених даних.");
        if(!transfers.add(uuid))throw new IllegalArgumentException("Дочекайтеся звірки рахунку.");
        submit(()->store.prepare(actor,item.name(),delta),t->{
            boolean applied=false;
            if(p.isOnline()){
                PlayerInventory inv=p.getInventory();
                var plain=new ItemStack(item);var hand=inv.getItemInMainHand();
                if(delta>0 && hand.isSimilar(plain) && hand.getAmount()>=delta){
                    var left=hand.clone();left.setAmount(hand.getAmount()-delta);
                    inv.setItemInMainHand(left.getAmount()==0?null:left);applied=true;
                } else if(delta<0){
                    int wanted=-delta;
                    ItemStack[] slots=inv.getStorageContents();
                    int space=0;
                    for(var stack:slots) {
                        if(stack==null || stack.getType().isAir())space+=plain.getMaxStackSize();
                        else if(stack.isSimilar(plain))space+=plain.getMaxStackSize()-stack.getAmount();
                    }
                    if(space>=wanted){plain.setAmount(wanted);inv.addItem(plain);applied=true;}
                }
                if(applied){
                    // Inventory and receipt go into the same persisted player snapshot.
                    p.getPersistentDataContainer().set(receipt,PersistentDataType.STRING,t.token());
                    try { p.saveData(); }
                    catch(RuntimeException ex) {
                        failedSaves.add(uuid);transfers.remove(uuid);logFailure(ex);
                        p.sendMessage("Помилка збереження. Увійдіть повторно для звірки.");
                        return;
                    }
                }
            }
            boolean saved=applied;
            submit(()->{store.resolve(t,saved);return saved;},v->{
                transfers.remove(uuid);
                if(p.isOnline())p.sendMessage(v?"Переказ завершено. /orders wallet":"Переказ скасовано. Перевірте звичайні предмети в руці або вільне місце.");
            },e->{transfers.remove(uuid);report(p,e);});
        },e->{transfers.remove(uuid);report(p,e);});
    }
}
