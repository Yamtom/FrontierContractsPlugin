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
                material(required(s,"reward")).name(),s.getInt("amount"),s.getInt("hours"),s.getBoolean("team",false)));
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
        return new OrderRotation(pool, slots, List.copyOf(candidates),
            income(configuredSection(config,defaults,path+"income")),
            Math.max(0,config.getInt(path+"stale-hours",6))*3600L,
            life(configuredSection(config,defaults,"orders.life")));
    }

    static OrderEngine.Tuning tuning(ConfigurationSection config) {
        var defaults = config.getRoot().getDefaults();
        var s = configuredSection(config,defaults,"orders.engine");
        if (s == null || !s.getBoolean("enabled")) return OrderEngine.Tuning.NONE;
        int memory = s.getInt("tempo.memory",4), step = s.getInt("tempo.step-percent",20);
        int min = s.getInt("tempo.min-percent",60), max = s.getInt("tempo.max-percent",160);
        int days = s.getInt("crew.window-days",3), per = s.getInt("crew.players-per-extra-card",2);
        int slots = s.getInt("crew.max-cards",4);
        if (memory < 0 || step < 0 || min < 10 || min > 100 || max < 100 || max > 400
                || days < 1 || per < 0 || slots < 1 || slots > 27)
            throw new IllegalArgumentException("Перевірте числа в orders.engine.");
        return new OrderEngine.Tuning(memory,step,min,max,days*86400L,per,slots);
    }

    static VillageLife life(ConfigurationSection s) {
        if (s == null || !s.getBoolean("enabled")) return VillageLife.NONE;
        int seasonDays = s.getInt("season-days",7), eventHours = s.getInt("event-hours",12);
        int raidHours = s.getInt("raid.hours",48), urgent = s.getInt("urgent-shortage-percent",75);
        int batch = s.getInt("urgent-batch-percent",150), floor = s.getInt("price-floor-percent",80);
        int surplus = s.getInt("surplus-use-percent",25);
        if (seasonDays < 1 || eventHours < 1 || raidHours < 1 || urgent < 0 || urgent > 100
                || batch < 100 || batch > 400 || floor < 1 || floor > 100 || surplus < 0 || surplus > 100)
            throw new IllegalArgumentException("Перевірте числа в orders.life.");
        var raidSection = s.getConfigurationSection("raid");
        var raid = raidSection == null ? null : mood(raidSection.getValues(false));
        var reasons = new HashMap<String,String>();
        var lines = s.getConfigurationSection("reasons");
        if (lines != null) for (String item : lines.getKeys(false))
            reasons.put(material(item).name(), lines.getString(item,""));
        return new VillageLife(seasonDays*86400L, moods(s,"seasons"), eventHours*3600L, moods(s,"events"), raid,
            raidHours*3600L, urgent, batch, floor, surplus, Map.copyOf(reasons));
    }

    private static List<VillageLife.Mood> moods(ConfigurationSection s,String key) {
        return s.getMapList(key).stream().map(Templates::mood).toList();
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

    private static boolean atRate(Spec spec,String item,int goal,String reward,int amount) {
        return spec!=null && spec.kind()==Spec.Kind.SUPPLY && spec.target().equals(item)
            && spec.goal()==goal && spec.reward().equals(reward) && spec.amount()==amount;
    }

    private static Spec withReward(Spec s,int amount) {
        return new Spec(s.title(),s.kind(),s.target(),s.origin(),s.destination(),s.goal(),s.reward(),amount,s.hours());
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
        return new OrderStore.Rules(config.getInt("orders.reputation.daily-limit"),
            config.getInt("orders.reputation.limit-per-rank"), List.copyOf(ranks),
            material(config.getString("orders.reputation.gift-item", "EMERALD")).name());
    }

    static OrderRotation.Personal personal(ConfigurationSection config) {
        String path = "orders.personal.";
        if (!config.getBoolean(path+"enabled")) return OrderRotation.Personal.NONE;
        int hours = config.getInt(path+"hours"), specialHours = config.getInt(path+"special.every-hours");
        var sizes = config.getIntegerList(path+"sizes");
        var bonus = config.getIntegerList(path+"bonus-percent");
        if (hours < 1 || specialHours < 1 || sizes.isEmpty() || bonus.isEmpty())
            throw new IllegalArgumentException("Перевірте orders.personal: години, sizes і bonus-percent.");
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
            specialItems.add(new OrderRotation.SpecialItem(title, target, goal));
        }
        return new OrderRotation.Personal(hours*3600L, sizes, bonus,
            config.getInt(path+"special.min-rank"), specialHours*3600L,
            material(config.getString(path+"special.reward", "DIAMOND")).name(),
            config.getIntegerList(path+"special.amounts"),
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

    private static ConfigurationSection configuredSection(ConfigurationSection config, ConfigurationSection defaults, String path) {
        if (config.isSet(path)) return config.getConfigurationSection(path);
        return defaults == null ? null : defaults.getConfigurationSection(path);
    }

}
