package ua.grigo.charters.orders;

import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.EntityType;
import java.util.*;

final class Templates {
    record Point(String world, int x, int y, int z, int radius) {
        boolean contains(Location location) {
            return location.getWorld().getName().equals(world)
                && location.distanceSquared(new Location(location.getWorld(),x+.5,y+.5,z+.5)) <= (double)radius*radius;
        }
        /** Flat distance and an arrow relative to where the player faces. */
        String heading(Location from) {
            if (!from.getWorld().getName().equals(world)) return "інший світ";
            double dx=x+.5-from.getX(), dz=z+.5-from.getZ();
            return Math.round(Math.hypot(dx,dz))+" бл "+arrow(dx,dz,from.getYaw());
        }
        /** Yaw 0 looks towards +z and grows clockwise. */
        static char arrow(double dx,double dz,float yaw) {
            double turn=Math.toDegrees(Math.atan2(-dx,dz))-yaw;
            return "↑↗→↘↓↙←↖".charAt(Math.floorMod((int)Math.round(turn/45),8));
        }
        String encode() { return world+"\n"+x+"\n"+y+"\n"+z+"\n"+radius; }
        String label() { return world+" ("+x+", "+y+", "+z+"), r="+radius; }
        static Point read(String encoded) {
            String[] parts=encoded.split("\n");
            return new Point(parts[0],Integer.parseInt(parts[1]),Integer.parseInt(parts[2]),Integer.parseInt(parts[3]),Integer.parseInt(parts[4]));
        }
    }
    static Material material(String name) {
        var m=Material.matchMaterial(name);
        if (m==null || !m.isItem() || m.isAir() || m.isLegacy()) throw new IllegalArgumentException("Невідомий предмет: "+name);
        return m;
    }
    private static String required(ConfigurationSection s,String key) {
        String v=s.getString(key,"").trim();
        if(v.isEmpty()) throw new IllegalArgumentException("Пропущено "+s.getCurrentPath()+"."+key);
        return v;
    }
    private static String point(ConfigurationSection s,String key) {
        var p=s.getConfigurationSection(key);
        if(p==null || !p.isInt("x") || !p.isInt("y") || !p.isInt("z") || p.getInt("radius",4)<1)
            throw new IllegalArgumentException("Перевірте координати "+key);
        String world=required(p,"world");
        if(world.contains("\n")) throw new IllegalArgumentException("Некоректна назва світу.");
        return new Point(world,p.getInt("x"),p.getInt("y"),p.getInt("z"),p.getInt("radius",4)).encode();
    }
    static Map<String,Spec> load(ConfigurationSection root) {
        var result=new TreeMap<String,Spec>();
        var templates=Objects.requireNonNull(root.getConfigurationSection("templates"),"Відсутній розділ templates");
        for(String id:templates.getKeys(false)) {
            var s=Objects.requireNonNull(templates.getConfigurationSection(id));
            var kind=Spec.Kind.valueOf(required(s,"kind").toUpperCase(Locale.ROOT));
            if (kind==Spec.Kind.LIGHT) throw new IllegalArgumentException("Умови освітлення задаються в orders.lighting.");
            String origin="",destination="",target;
            if ("ITEM".equals(s.getString("mode"))) {
                if (kind!=Spec.Kind.HUNT && kind!=Spec.Kind.FISH) throw new IllegalArgumentException("mode ITEM доступний для HUNT та FISH.");
                target="ITEM:"+material(required(s,"target")).name();
            } else if (s.contains("mode")) {
                throw new IllegalArgumentException("Невідомий mode у шаблоні "+id);
            } else switch(kind) {
                case EXPLORE -> {
                    if(s.contains("biome")==s.contains("to")) throw new IllegalArgumentException("EXPLORE потребує biome або to.");
                    if(s.contains("to")) { destination=point(s,"to"); target="LOCATION"; }
                    else {
                        var key=NamespacedKey.fromString(required(s,"biome"));
                        if(key==null || Registry.BIOME.get(key)==null) throw new IllegalArgumentException("Невідомий біом.");
                        target=key.toString();
                    }
                }
                case HUNT -> {
                    var type=EntityType.valueOf(required(s,"target").toUpperCase(Locale.ROOT));
                    if(!type.isAlive() || type==EntityType.PLAYER) throw new IllegalArgumentException("Ціллю має бути моб.");
                    target=type.name();
                }
                default -> {
                    target=material(required(s,"target")).name();
                    if(kind==Spec.Kind.DELIVER) {
                        origin=point(s,"from"); destination=point(s,"to");
                        var a=Point.read(origin); var b=Point.read(destination);
                        double distance=Math.hypot(Math.hypot((double)a.x-b.x,(double)a.z-b.z),(double)a.y-b.y);
                        if(a.world.equals(b.world) && distance<=(double)a.radius+b.radius)
                            throw new IllegalArgumentException("Точки маршруту перетинаються.");
                    }
                }
            }
            result.put(id,new Spec(required(s,"title"),kind,target,origin,destination,s.getInt("goal"),
                material(required(s,"reward")).name(),s.getInt("amount"),s.getInt("hours"),s.getBoolean("team",false),
                resolveReason(root,s,id)));
        }
        return result;
    }
    static OrderRotation rotation(ConfigurationSection config, Map<String, Spec> templates) {
        if (!config.getBoolean("orders.rotation.enabled", true)) return new OrderRotation("", 0, List.of());
        String path = "orders.rotation.";
        String pool = config.getString(path+"pool", "system");
        int slots = config.getInt(path+"slots", 2);
        if (!pool.matches("[a-z0-9_-]{1,48}") || slots < 1 || slots > 27) {
            throw new IllegalArgumentException("Перевірте фонд і кількість місць orders.rotation (1–27).");
        }
        List<OrderRotation.Candidate> candidates = new ArrayList<>();
        var defaults = config.getRoot().getDefaults();
        var stock = configuredSection(config,defaults,path+"stock-goals");
        var catalog = new HashMap<>(templates);
        var rotation = configuredSection(config,defaults,"orders.rotation");
        if (defaults != null) {
            var base = defaults.getConfigurationSection("orders.rotation");
            if (base != null) catalog.putAll(load(base));
        }
        if (rotation != null && rotation.isSet("templates")) catalog.putAll(load(rotation));
        // Update legacy stock rates (60/20/20 and 48/16/16) to arbitrage-proof rates (44/15/16).
        if ((atRate(catalog.get("logs-for-stone"),"OAK_LOG",16,"COBBLESTONE",60)
                && atRate(catalog.get("wheat-for-logs"),"WHEAT",24,"OAK_LOG",20)
                && atRate(catalog.get("stone-for-wheat"),"COBBLESTONE",32,"WHEAT",20))
                || (atRate(catalog.get("logs-for-stone"),"OAK_LOG",16,"COBBLESTONE",48)
                && atRate(catalog.get("wheat-for-logs"),"WHEAT",24,"OAK_LOG",16)
                && atRate(catalog.get("stone-for-wheat"),"COBBLESTONE",32,"WHEAT",16))) {
            catalog.compute("logs-for-stone",(id,s)->withReward(s,44));
            catalog.compute("wheat-for-logs",(id,s)->withReward(s,15));
            catalog.compute("stone-for-wheat",(id,s)->withReward(s,16));
        }
        if (stock != null) for (String id : stock.getKeys(false)) {
            var spec = catalog.get(id);
            int target = stock.getInt(id);
            if (spec == null || !spec.itemSubmission() || target < 1 || spec.reward().equals(spec.itemKey())) {
                throw new IllegalArgumentException("Некоректний шаблон у ротації Orders: "+id);
            }
            candidates.add(new OrderRotation.Candidate(id, spec, target));
        }
        var setup = OrderRotation.configuredCarpentry(
            config.getBoolean(path+"carpentry.enabled",true),
            config.getInt(path+"carpentry.batch-seconds",(int)OrderRotation.DEFAULT_CARPENTRY_SECONDS),
            config.getInt(path+"carpentry.input-logs",OrderRotation.CARPENTRY.consumed()),
            config.getInt(path+"carpentry.output-planks",OrderRotation.CARPENTRY.produced()),
            config.getInt(path+"carpentry.plank-trade-stone",OrderRotation.DEFAULT_PLANK_TRADE_STONE));
        return new OrderRotation(pool, slots, List.copyOf(candidates),
            income(configuredSection(config,defaults,path+"income")),
            Math.max(0,config.getInt(path+"stale-hours",6))*3600L,setup.seconds(),
            upkeep(configuredSection(config,defaults,path+"consumption")),
            setup.recipe(),setup.plankTrade(),
            life(configuredSection(config,defaults,"orders.life")));
    }

    static OrderEngine.Tuning tuning(ConfigurationSection config) {
        var s = configuredSection(config,config.getRoot().getDefaults(),"orders.engine");
        if (s == null || !s.getBoolean("enabled")) return OrderEngine.Tuning.NONE;
        return new OrderEngine.Tuning(between(s,"tempo.memory",0,100), between(s,"tempo.step-percent",0,100),
            between(s,"tempo.min-percent",10,100), between(s,"tempo.max-percent",100,400),
            between(s,"crew.window-days",1,3650)*86400L, between(s,"crew.players-per-extra-card",0,1000),
            between(s,"crew.max-cards",1,27));
    }

    static OrderEngine.Pace pace(ConfigurationSection config) {
        var s = configuredSection(config,config.getRoot().getDefaults(),"orders.engine");
        if (s == null || !s.getBoolean("enabled")) return OrderEngine.Pace.ALWAYS;
        return new OrderEngine.Pace(between(s,"rest.after-minutes",1,1440)*60L, between(s,"rest.check-minutes",0,1440)*60L);
    }

    static OrderStore.StorageCap storage(ConfigurationSection config) {
        String path = "orders.storage";
        var defaults = config.getRoot().getDefaults();
        // A limit that quietly disappears because of a slip in the file would open the store to every farm.
        for (String each : List.of(path, path+".items"))
            if (config.isSet(each) && !config.isConfigurationSection(each))
                throw new IllegalArgumentException("Перевірте "+each+": тут має бути розділ із ключами.");
        var s = configuredSection(config,defaults,path);
        if (s == null || !s.getBoolean("enabled")) return OrderStore.StorageCap.UNLIMITED;
        var items = new TreeMap<String,Integer>();
        var list = configuredSection(config,defaults,path+".items");
        if (list != null) for (String key : list.getKeys(false)) {
            items.put(material(key).name(), between(list, key, 1, 100000));
        }
        return new OrderStore.StorageCap(between(s, "default-cap", 0, 100000), items);
    }

    /** Every material needs a stock goal, because its card names the price. */
    static Project project(ConfigurationSection config, OrderRotation rotation) {
        String path = "orders.project";
        var s = configuredSection(config,config.getRoot().getDefaults(),path);
        if (s == null || !s.getBoolean("enabled") || rotation.candidates().isEmpty()) return Project.NONE;
        var granary=projectStages(s,path,rotation,config.isSet(path),between(s,"stock-bonus-percent",0,400));
        boolean placeBlocks=s.getBoolean("place-blocks",true);
        var bakerySection=configuredSection(config,config.getRoot().getDefaults(),path+".bakery");
        if (!granary.enabled() || bakerySection==null || !bakerySection.getBoolean("enabled")) {
            return granary.enabled()
                ? new Project(granary.title(),granary.stockBonusPercent(),granary.stages(),null,0,placeBlocks)
                : granary;
        }
        var bakery=projectStages(bakerySection,path+".bakery",rotation,config.isSet(path+".bakery"),0);
        if (!bakery.enabled()) {
            return new Project(granary.title(),granary.stockBonusPercent(),granary.stages(),null,0,placeBlocks);
        }
        int vote=Math.min(between(bakerySection,"select-after",1,20736),Math.min(granary.total(1),bakery.total(1)));
        return new Project(granary.title(),granary.stockBonusPercent(),granary.stages(),bakery,vote,placeBlocks);
    }
    private static Project projectStages(ConfigurationSection s,String path,OrderRotation rotation,boolean explicit,int bonus) {
        var stages = new ArrayList<Project.Stage>();
        if (!s.isList("stages")) throw new IllegalArgumentException("У "+path+".stages має бути список від 1 до 9 етапів.");
        for (var listed : s.getList("stages")) {
            if (!(listed instanceof Map<?,?> entry)) throw new IllegalArgumentException("Кожен етап у "+path+".stages потребує title і needs.");
            var title = entry.get("title") instanceof String text ? text.trim() : "";
            var needs = new TreeMap<String,Integer>();
            if (entry.get("needs") instanceof Map<?,?> items) for (var item : items.entrySet()) {
                String name = material(String.valueOf(item.getKey())).name();
                if (!(item.getValue() instanceof Integer n) || n < 1 || n > 2304)
                    throw new IllegalArgumentException("Перевірте "+path+".stages: кількість "+name+" від 1 до 2304.");
                if (rotation.candidates().stream().noneMatch(c -> c.spec().itemKey().equals(name))) {
                    // An older configuration with its own stock goals should still start with this version.
                    if (!explicit) return Project.NONE;
                    throw new IllegalArgumentException("Матеріал "+name+" з "+path+".stages має бути в orders.rotation.stock-goals.");
                }
                needs.put(name, n);
            }
            if (title.isEmpty() || needs.isEmpty() || needs.size() > 9)
                throw new IllegalArgumentException("Кожен етап у "+path+".stages потребує title і від 1 до 9 матеріалів у needs.");
            stages.add(new Project.Stage(title, Collections.unmodifiableMap(needs)));
        }
        if (stages.isEmpty() || stages.size() > 9) throw new IllegalArgumentException("У "+path+".stages має бути від 1 до 9 етапів.");
        String title = s.getString("title");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Пропущено "+path+".title");
        return new Project(title.trim(),bonus,List.copyOf(stages));
    }

    static VillageLife life(ConfigurationSection s) {
        if (s == null || !s.getBoolean("enabled")) return VillageLife.NONE;
        var raid = s.getConfigurationSection("raid");
        return new VillageLife(between(s,"season-days",1,3650)*86400L, moods(s,"seasons"),
            between(s,"event-hours",1,87600)*3600L, moods(s,"events"),
            raid == null ? null : mood(raid.getValues(false)), raid == null ? 0 : between(raid,"hours",1,87600)*3600L,
            between(s,"urgent-shortage-percent",0,100), between(s,"urgent-batch-percent",100,400),
            between(s,"price-floor-percent",1,100));
    }

    private static List<VillageLife.Mood> moods(ConfigurationSection s,String key) {
        return s.getMapList(key).stream().map(Templates::mood).toList();
    }

    /** The built-in prices with the owner's changes on top, so a new material has a price in an old configuration. */
    static Values values(ConfigurationSection config) {
        var table=new HashMap<String,Integer>();
        var defaults=config.getRoot().getDefaults();
        for (var source:new ConfigurationSection[]{
                defaults==null ? null : defaults.getConfigurationSection("orders.values"),
                config.isSet("orders.values") ? config.getConfigurationSection("orders.values") : null}) {
            if (source==null) continue;
            for (var key:source.getKeys(false))
                table.put(material(key).name(),between(source,key,1,100000));
        }
        return new Values(Map.copyOf(table));
    }

    private static VillageLife.Mood mood(Map<?,?> entry) {
        var name = entry.get("name") instanceof String text ? text.trim() : "";
        if (name.isEmpty()) throw new IllegalArgumentException("Обставина в orders.life без name.");
        var need = new HashMap<String,Integer>();
        Object raw = entry.get("need");
        Map<?,?> items = raw instanceof ConfigurationSection section ? section.getValues(false)
            : raw instanceof Map<?,?> map ? map : Map.of();
        for (var item : items.entrySet()) {
            if (!(item.getValue() instanceof Integer percent) || percent < 10 || percent > 1000)
                throw new IllegalArgumentException("need у «"+name+"»: відсоток від 10 до 1000.");
            need.put(material(String.valueOf(item.getKey())).name(), percent);
        }
        var line = entry.get("line") instanceof String text ? text.trim() : "";
        return new VillageLife.Mood(name, line, Map.copyOf(need));
    }

    private static String resolveReason(ConfigurationSection root,ConfigurationSection templateSection,String id) {
        String defaultReason="";
        if (root.getRoot()!=null && root.getRoot().getDefaults()!=null) {
            String curPath=root.getCurrentPath();
            String defPrefix=(curPath==null || curPath.isEmpty()) ? "templates." : curPath+".templates.";
            defaultReason=root.getRoot().getDefaults().getString(defPrefix+id+".reason","");
        }
        return OrderRotation.resolveReason(templateSection.isSet("reason"),
            templateSection.getString("reason",""),defaultReason);
    }

    private static boolean atRate(Spec spec,String item,int goal,String reward,int amount) {
        return spec!=null && spec.kind()==Spec.Kind.SUPPLY && spec.target().equals(item)
            && spec.goal()==goal && spec.reward().equals(reward) && spec.amount()==amount;
    }

    private static Spec withReward(Spec s,int amount) {
        return s.resized(s.title(),s.goal(),s.reward(),amount,s.hours());
    }

    static OrderStore.Rules reputation(ConfigurationSection config) {
        var ranks = new ArrayList<OrderStore.Rank>();
        for (var entry : config.getMapList("orders.reputation.ranks")) {
            var name = String.valueOf(entry.get("name"));
            if (!(entry.get("items") instanceof Integer items) || !(entry.get("gift") instanceof Integer gift)
                    || items < 1 || gift < 0) throw new IllegalArgumentException("Перевірте ранг у orders.reputation: "+name);
            ranks.add(new OrderStore.Rank(name, items, gift));
        }
        ranks.sort(Comparator.comparingInt(OrderStore.Rank::items));
        return new OrderStore.Rules(Bounds.whole(config.get("orders.reputation.daily-limit"),"orders.reputation.daily-limit",0,1_000_000),
            Bounds.whole(config.get("orders.reputation.limit-per-rank"),"orders.reputation.limit-per-rank",0,1_000_000), List.copyOf(ranks),
            material(config.getString("orders.reputation.gift-item", "EMERALD")).name());
    }

    static OrderRotation.Personal personal(ConfigurationSection config) {
        String path = "orders.personal.";
        if (!config.getBoolean(path+"enabled")) return OrderRotation.Personal.NONE;
        int hours = config.getInt(path+"hours"), specialHours = config.getInt(path+"special.every-hours");
        var sizes = Bounds.wholeList(config.get(path+"sizes"),path+"sizes",1,2304);
        var bonus = Bounds.wholeList(config.get(path+"bonus-percent"),path+"bonus-percent",0,400);
        var amounts = Bounds.wholeList(config.get(path+"special.amounts"),path+"special.amounts",0,2304);
        if (hours < 1 || specialHours < 1)
            throw new IllegalArgumentException("Перевірте orders.personal: hours і special.every-hours.");
        var rawItems = config.getMapList(path + "special.items");
        if (rawItems.isEmpty() && config.getRoot() != null && config.getRoot().getDefaults() != null) {
            rawItems = config.getRoot().getDefaults().getMapList(path + "special.items");
        }
        var specialItems = new ArrayList<OrderRotation.SpecialItem>();
        for (var entry : rawItems) {
            String title = String.valueOf(entry.get("title")).trim();
            String target = material(String.valueOf(entry.get("target"))).name();
            if (!(entry.get("goal") instanceof Integer goal) || goal < 1 || title.isEmpty()) {
                throw new IllegalArgumentException("Перевірте orders.personal.special.items: " + title);
            }
            specialItems.add(new OrderRotation.SpecialItem(title, target, goal,
                entry.get("reason") instanceof String reason ? reason : ""));
        }
        return new OrderRotation.Personal(hours*3600L, sizes, bonus,
            config.getInt(path+"special.min-rank"), specialHours*3600L,
            material(config.getString(path+"special.reward", "DIAMOND")).name(),
            amounts,
            Math.clamp(config.getInt(path+"reserve-percent",40),0,100),
            List.copyOf(specialItems));
    }

    private static OrderRotation.Income income(ConfigurationSection section) {
        var items = new HashMap<String,OrderRotation.Stock>();
        if (section == null) return new OrderRotation.Income(0, Map.of());
        int hours = section.getInt("period-hours", 24);
        var list = section.getConfigurationSection("items");
        if (list != null) for (String name : list.getKeys(false)) {
            int amount = list.getInt(name+".amount"), cap = list.getInt(name+".cap");
            if (hours < 1 || amount < 1 || cap < 1) throw new IllegalArgumentException("Некоректний дохід села в orders.rotation.income: "+name);
            items.put(material(name).name(), new OrderRotation.Stock(amount, cap));
        }
        return new OrderRotation.Income(hours*3600L, Map.copyOf(items));
    }

    private static OrderRotation.Upkeep upkeep(ConfigurationSection section) {
        if (section == null || !section.getBoolean("enabled", true)) return OrderRotation.Upkeep.NONE;
        int hours = section.getInt("period-hours", 24), percent = section.getInt("percent", 25), keep = section.getInt("keep-percent", 50);
        if (hours < 1 || percent < 1 || percent > 100 || keep < 0 || keep > 99) throw new IllegalArgumentException(
            "Перевірте orders.rotation.consumption: period-hours від 1, percent 1–100, keep-percent 0–99.");
        return new OrderRotation.Upkeep(hours*3600L, percent, keep);
    }

    /** null when it is switched off. */
    static SparkControl sparkControl(ConfigurationSection config) {
        var s = configuredSection(config,config.getRoot().getDefaults(),"orders.spark-control");
        return s == null || !s.getBoolean("enabled") ? null : new SparkControl(
            between(s,"after-days",0,365), between(s,"players",1,100), between(s,"villagers",1,1000), between(s,"minutes",1,60));
    }

    static MerchantOrder.Rules merchants(ConfigurationSection config) {
        String path = "orders.merchants";
        if (config.isSet(path) && !config.isConfigurationSection(path))
            throw new IllegalArgumentException("Перевірте "+path+": тут має бути розділ із ключами.");
        var s = configuredSection(config,config.getRoot().getDefaults(),path);
        if (s == null || !s.getBoolean("deferred",true)) return MerchantOrder.OFF;
        return new MerchantOrder.Rules(true,
            between(s,"stock",1,64),
            between(s,"window-hours",1,168)*3600L,
            between(s,"minutes",1,1440)*60L);
    }

    static ItemValues itemValues(ConfigurationSection config) {
        String path="orders.values";
        if (config.isSet(path) && !config.isConfigurationSection(path))
            throw new IllegalArgumentException("Перевірте "+path+": тут має бути розділ із ключами.");
        var defaults=config.getRoot().getDefaults();
        var configured=config.isSet(path)?config.getConfigurationSection(path):null;
        var values=new TreeMap<String,Integer>();
        var fallback=defaults==null?null:defaults.getConfigurationSection(path);
        for (var section:java.util.Arrays.asList(fallback,configured)) {
            if (section==null) continue;
            for (String key:section.getKeys(false)) values.put(material(key).name(),between(section,key,1,10000));
        }
        return new ItemValues(values);
    }

    static Lighting lighting(ConfigurationSection config) {
        String path="orders.lighting";
        if (config.isSet(path) && !config.isConfigurationSection(path))
            throw new IllegalArgumentException("Перевірте "+path+": тут має бути розділ із ключами.");
        var s=configuredSection(config,config.getRoot().getDefaults(),path);
        if (s==null || !s.getBoolean("enabled",true)) return null;
        return new Lighting(between(s,"places",1,32),between(s,"spacing",4,12),
            between(s,"radius",12,48),between(s,"emeralds",1,8),between(s,"hours",1,168));
    }

    static Services services(ConfigurationSection config) {
        var defaults = config.getRoot().getDefaults();
        String path = "orders.services";
        var section = configuredSection(config,defaults,path);
        if (section == null || !section.getBoolean("enabled")) return Services.NONE;
        int keep = between(section,"keep-percent",0,100);
        var goods = new ArrayList<Services.Good>();
        String goodsPath=path+".goods";
        var list = configuredSection(config,defaults,goodsPath);
        var ids = new LinkedHashSet<String>();
        if (list!=null) ids.addAll(list.getKeys(false));
        // An older saved config can list every service it knew before a building opened one more.
        // An empty section still opts out of all goods, and custom lists keep their slot limit.
        var usual = defaults==null ? null : defaults.getConfigurationSection(goodsPath);
        if (!ids.isEmpty() && usual!=null) for (String id : usual.getKeys(false))
            if (ids.size()<18 && usual.isSet(id+".requires-project")) ids.add(id);
        for (String id : ids) {
            var s = configuredSection(config,defaults,goodsPath+"."+id);
            if (s == null) throw new IllegalArgumentException("Некоректна послуга в orders.services.goods: "+id);
            if (!s.getBoolean("enabled",true)) continue;
            var stock = items(config,defaults,path+".goods."+id+".stock");
            String requires=Objects.requireNonNullElse(s.getString("requires-project"),"");
            if (!requires.isEmpty() && !requires.equals(Project.STOREHOUSE) && !requires.equals(Project.BAKERY))
                throw new IllegalArgumentException("Невідомий проєкт для послуги "+id);
            goods.add(new Services.Good(id, required(s,"title"), stock,
                between(s,"emeralds",0,2304), material(required(s,"output")).name(), between(s,"amount",1,2304), between(s,"minutes",1,10080)*60L,
                voice(config,defaults,path+".goods."+id,stock),requires));
        }
        if (goods.size() > 18) throw new IllegalArgumentException("У orders.services.goods може бути до 18 послуг.");
        Services.Scriptorium scriptorium = null;
        var s = configuredSection(config,defaults,path+".scriptorium");
        if (s != null && s.getBoolean("enabled")) scriptorium = new Services.Scriptorium(
            between(s,"slots",1,54), between(s,"copies-per-sample",1,1000), between(s,"daily-copies",1,1000), between(s,"minutes",1,10080)*60L,
            between(s,"emeralds",0,2304), between(s,"emeralds-per-cost",0,2304),
            items(config,defaults,path+".scriptorium.materials"),
            between(s,"discovery-reputation",0,10000), between(s,"idle-days",1,3650)*86400L,
            specialization(configuredSection(config,defaults,path+".scriptorium.specialization")), s.getBoolean("on-site",true));
        var n = configuredSection(config,defaults,path+".news");
        var g = configuredSection(config,defaults,path+".guard");
        var guard=g==null || !g.getBoolean("enabled") ? null : new Services.Watch(
            between(g,"emeralds",1,2304),between(g,"bread-per-shift",1,2304),between(g,"shift-hours",1,168)*3600L);
        var c = configuredSection(config,defaults,path+".contract");
        var contract=c==null || !c.getBoolean("enabled") ? null : new Services.Contract(between(c,"emeralds",1,2304));
        return new Services(keep, scriptorium, List.copyOf(goods), n == null || !n.getBoolean("enabled") ? null
            : new Services.News(between(n,"settle-minutes",0,10080)*60L, between(n,"audience-days",1,3650)*86400L),guard,contract);
    }
    /** Words for goods the administrator has not described come from the defaults, if the material is the same. */
    private static Services.Voice voice(ConfigurationSection config, ConfigurationSection defaults, String path, Map<String,Integer> stock) {
        var usual = defaults == null ? null : defaults.getConfigurationSection(path+".stock");
        boolean same = usual != null && usual.getKeys(false).equals(stock.keySet());
        var own = config.isSet(path+".lacking") ? config.getConfigurationSection(path+".lacking") : null;
        if (own == null && config.isSet(path+".lacking"))
            throw new IllegalArgumentException("Перевірте "+path+".lacking: потрібно {ПРЕДМЕТ: \"текст\"}.");
        var texts = new HashMap<String,String>();
        for (String item : stock.keySet()) {
            String text = phrase(config,path+".lacking."+item);
            if (!text.isEmpty()) texts.put(item,text);
        }
        if (own != null) for (String name : own.getKeys(false)) {
            String item = material(name).name();
            if (!stock.containsKey(item)) throw new IllegalArgumentException("Перевірте "+path+".lacking: "+item+" немає в stock.");
            texts.put(item,phrase(config,path+".lacking."+name));
        }
        // An empty text means that the administrator wants the general words.
        texts.values().removeIf(String::isEmpty);
        return new Services.Voice(same || config.isSet(path+".working") ? phrase(config,path+".working") : "",Map.copyOf(texts));
    }
    private static String phrase(ConfigurationSection config, String path) {
        String text = Objects.requireNonNullElse(config.getString(path),"").trim();
        if (text.length() > 64 || text.contains("\n") || text.contains("§"))
            throw new IllegalArgumentException("Перевірте "+path+": один рядок до 64 символів.");
        return text;
    }

    private static Services.Specialization specialization(ConfigurationSection s) {
        if (s == null || !s.getBoolean("enabled")) return Services.Specialization.NONE;
        boolean strict = s.getBoolean("strict", false);
        int specEm = between(s,"specialty-emerald-percent",10,400);
        int specCp = between(s,"specialty-copies-percent",10,400);
        int specTm = between(s,"specialty-time-percent",10,400);
        int offEm = between(s,"off-specialty-emerald-percent",10,400);
        int offCp = between(s,"off-specialty-copies-percent",10,400);
        var biomes = new EnumMap<VillageTrade, Services.Specialty>(VillageTrade.class);
        var list = s.getConfigurationSection("biomes");
        if (list != null) for (String key : list.getKeys(false)) {
            VillageTrade trade;
            try {
                trade = VillageTrade.valueOf(key.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Невідомий біом у orders.services.scriptorium.specialization.biomes: "+key);
            }
            var entry = list.getConfigurationSection(key);
            if (entry == null) throw new IllegalArgumentException("Некоректна секція біому у specialization.biomes: "+key);
            String title = required(entry,"title");
            String summary = required(entry,"summary");
            var enchants = new LinkedHashSet<String>();
            for (String raw : entry.getStringList("enchantments")) {
                String normalized = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
                if (!normalized.isEmpty()) enchants.add(normalized);
            }
            if (enchants.isEmpty()) throw new IllegalArgumentException(
                "У orders.services.scriptorium.specialization.biomes."+key+".enchantments має бути хоча б один чар.");
            biomes.put(trade, new Services.Specialty(title, summary, Set.copyOf(enchants)));
        }
        return new Services.Specialization(strict, specEm, specCp, specTm, offEm, offCp, biomes);
    }

    /** A key that is missing here and in the defaults is an error too: a forgotten price must not make the goods free. */
    private static int between(ConfigurationSection section, String key, int least, int most) {
        int value = section.getInt(key);
        if (!section.isInt(key) || value < least || value > most)
            throw new IllegalArgumentException("Перевірте "+section.getCurrentPath()+"."+key+": ціле число від "+least+" до "+most+".");
        return value;
    }

    /** Emeralds are the fee and burn, so they cannot also be a material. */
    private static Map<String,Integer> items(ConfigurationSection config, ConfigurationSection defaults, String path) {
        var section = configuredSection(config,defaults,path);
        if (section == null) throw new IllegalArgumentException("Перевірте "+path+": потрібно {ПРЕДМЕТ: кількість} або {}, якщо матеріалів немає.");
        var items = new TreeMap<String,Integer>();
        for (String name : section.getKeys(false)) {
            String item = material(name).name();
            if (item.equals(Services.EMERALD)) throw new IllegalArgumentException("Смарагди задаються окремо, а не в "+path+".");
            items.put(item, between(section,name,1,2304));
        }
        return Collections.unmodifiableMap(items);
    }

    private static ConfigurationSection configuredSection(ConfigurationSection config, ConfigurationSection defaults, String path) {
        if (config.isSet(path)) return config.getConfigurationSection(path);
        return defaults == null ? null : defaults.getConfigurationSection(path);
    }

}
