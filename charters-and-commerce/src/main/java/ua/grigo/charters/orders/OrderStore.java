package ua.grigo.charters.orders;

import java.sql.*;
import java.util.*;
import java.time.Clock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** All calls belong to one database executor. Amounts are integer item counts. */
final class OrderStore implements AutoCloseable {
    record Order(long id, Spec spec, String pool, long end, int done, String state, boolean urgent) {}
    record Transfer(String actor, String token, String item, int delta) {}
    interface Work<T> { T run() throws SQLException; }
    interface Row<T> { T read(ResultSet rs) throws SQLException; }
    private final Connection db;
    private final Clock clock;

    record Rank(String name,int items,int gift) {}
    /** Ranks are sorted by items; a daily limit of 0 means no limit. */
    /** itemPoints: most reputation one material may bring at one settlement in a day, 0 for no such limit. */
    record Rules(int dailyLimit,int limitPerRank,List<Rank> ranks,String giftItem,int itemPoints,List<Integer> discounts) {
        static final Rules NONE=new Rules(0,0,List.of(),"");
        Rules(int dailyLimit,int limitPerRank,List<Rank> ranks,String giftItem) {
            this(dailyLimit,limitPerRank,ranks,giftItem,0,List.of());
        }
        /** Percent off the emerald part of a price; a short list repeats its last entry. */
        int discount(int rank) { return rank<1 || discounts.isEmpty() ? 0 : discounts.get(Math.min(rank,discounts.size())-1); }
    }
    record Standing(long items,Rank rank,Rank next,int today) {}
    private Rules rules=Rules.NONE;
    void rules(Rules value) { rules=value; }
    Rules rules() { return rules; }
    private long failPause=0, declinePause=0;
    /** How long a settlement offers a player nothing personal after a missed deadline or a request handed back. */
    void trust(long failSeconds,long declineSeconds) { failPause=failSeconds; declinePause=declineSeconds; }
    /** Weighted reputation earned by this player at one settlement. */
    long reputation(String pool,String actor) throws SQLException {
        int most=rules.itemPoints();
        return number("""
            SELECT coalesce(sum(CASE WHEN most>0 THEN min(most,points) ELSE points END),0) FROM (
                SELECT most,sum(points) AS points FROM (
                    SELECT l.item AS item,l.utc/86400 AS day,
                        (CASE
                            WHEN o.kind='EXPLORE' THEN l.n * 32
                            WHEN o.kind='CRAFT' THEN l.n * 4
                            WHEN o.kind='HUNT' THEN l.n * 3
                            WHEN o.kind='FISH' THEN l.n * 2
                            WHEN o.kind='DELIVER' THEN l.n * 2
                            WHEN o.target='COBBLESTONE' THEN max(1, l.n / 2)
                            ELSE l.n
                        END) * (CASE WHEN p.special=1 THEN 2 ELSE 1 END) AS points,
                        (CASE
                            WHEN ?=0 OR p.order_id IS NOT NULL OR l.utc<(SELECT since FROM rule_starts WHERE rule='item-points') THEN 0
                            WHEN o.kind='DELIVER' THEN 2*?
                            WHEN o.kind IN ('SUPPLY','CRAFT') OR o.target LIKE 'ITEM:%' THEN ?
                            ELSE 0
                        END) AS most
                    FROM ledger l
                    JOIN orders o ON o.id = l.order_id
                    LEFT JOIN personal p ON p.order_id = l.order_id
                    WHERE l.settlement_id=? AND l.actor=?
                ) GROUP BY most,CASE WHEN most>0 THEN item END,CASE WHEN most>0 THEN day END)
            """, most, most, most, pool, actor)
            +number("""
                SELECT coalesce(sum(t.reputation),0) FROM request_terms t
                JOIN personal p ON p.order_id=t.order_id JOIN orders o ON o.id=t.order_id
                WHERE p.pool=? AND p.owner=? AND o.state='COMPLETED'
                """,pool,actor)
            +number("SELECT coalesce(sum(reputation),0) FROM settlement_samples WHERE pool=? AND actor=?",pool,actor);
    }
    /** Remaining daily allowance at this settlement after subtracting cargo already carried there. */
    int deliveryAllowance(String pool,String actor) throws SQLException {
        int allowed=allowance(pool,actor);
        if (allowed==Integer.MAX_VALUE) return allowed;
        long carriedToPool=number("""
            SELECT coalesce(sum(c.n),0) FROM cargo c JOIN orders o ON c.order_id=o.id
            WHERE o.pool=? AND c.actor=?
            """,pool,actor);
        return (int)Math.max(0,allowed-carriedToPool);
    }
    /** Items this player may still hand in here during the rolling day. */
    int allowance(String pool,String actor) throws SQLException {
        if (rules.dailyLimit()<=0) return Integer.MAX_VALUE;
        long total=reputation(pool,actor);
        long ranked=rules.ranks().stream().filter(r->r.items()<=total).count();
        long used=number("""
            SELECT coalesce(sum(l.n),0) FROM ledger l JOIN orders o ON o.id=l.order_id
            WHERE l.settlement_id=? AND l.actor=? AND l.utc>?
              AND (o.kind IN ('SUPPLY','CRAFT','DELIVER') OR o.target LIKE 'ITEM:%')
              AND NOT EXISTS(SELECT 1 FROM personal p WHERE p.order_id=l.order_id AND p.special>=2)
            """,pool,actor,now()-86400);
        return (int)Math.clamp(rules.dailyLimit()+ranked*rules.limitPerRank()-used,0,Integer.MAX_VALUE);
    }
    /** The same for one order: an expedition or an errand has its own pace and uses none of the daily limit. */
    int allowance(Order o,String actor) throws SQLException {
        var kind=kind(o.id);
        return kind!=null && kind.ownPace() ? Integer.MAX_VALUE : allowance(o.pool,actor);
    }
    /** Percent off the emerald part of a price here. */
    int discount(String pool,String actor) throws SQLException { return rules.discount(rankIndex(pool,actor)); }
    /** 0 for a stranger, then 1 for the first rank and so on. */
    int rankIndex(String pool,String actor) throws SQLException {
        long total=reputation(pool,actor);
        return (int)rules.ranks().stream().filter(r->r.items()<=total).count();
    }
    Standing standing(String pool,String actor) throws SQLException {
        long total=reputation(pool,actor);
        Rank rank=null, next=null;
        for (var r:rules.ranks()) {
            if (r.items()<=total) rank=r;
            else {next=r;break;}
        }
        return new Standing(total,rank,next,allowance(pool,actor));
    }
    private int cargoMinutes=0, cargoPercent=100;
    /** minutes 0 keeps cargo until the order closes; percent 100 lets one player load everything. */
    void delivery(int minutes,int percent) { cargoMinutes=minutes; cargoPercent=percent; }
    record Load(String actor,String item,int n,boolean village) {}
    /** Takes this player's cargo off the road; returned to the account or handed back to the caller to drop. */
    List<Load> takeCargo(String actor,boolean toAccount) throws SQLException {
        var loads=query("""
            SELECT c.actor,o.target,c.n,d.order_id IS NOT NULL FROM cargo c JOIN orders o ON c.order_id=o.id
            LEFT JOIN village_delivery d ON d.order_id=o.id WHERE c.actor=?
            """,r->new Load(r.getString(1),r.getString(2),r.getInt(3),r.getBoolean(4)),actor);
        if (toAccount) for (var load:loads) if (!load.village) credit(load.actor,load.item,load.n);
        update("DELETE FROM cargo WHERE actor=?",actor);
        update("DELETE FROM cargo_deadline WHERE actor=?",actor);
        return loads;
    }
    /** Returns overdue cargo to its owners, which frees that part of the order for others. */
    List<Load> expireCargo() throws SQLException {
        var loads=query("""
            SELECT c.actor,o.target,c.n,c.order_id,v.order_id IS NOT NULL FROM cargo c JOIN orders o ON c.order_id=o.id
            JOIN cargo_deadline d ON d.order_id=c.order_id AND d.actor=c.actor
            LEFT JOIN village_delivery v ON v.order_id=o.id WHERE d.until<=?
            """,r->new Object[]{new Load(r.getString(1),r.getString(2),r.getInt(3),r.getBoolean(5)),r.getLong(4)},now());
        var result=new ArrayList<Load>();
        for (var row:loads) {
            var load=(Load)row[0];
            if (!load.village) credit(load.actor,load.item,load.n);
            update("DELETE FROM cargo WHERE order_id=? AND actor=?",row[1],load.actor);
            update("DELETE FROM cargo_deadline WHERE order_id=? AND actor=?",row[1],load.actor);
            result.add(load);
        }
        return result;
    }
    /** How much more this player may load for one order. */
    private long loadRoom(Order o,String actor) throws SQLException {
        long mode=deliveryMode(o.id);
        long cap=mode==2 ? Math.min(o.spec.goal()-1,(o.spec.goal()+1L)/2)
            : mode==1 ? o.spec.goal() : ((long)o.spec.goal()*cargoPercent+99)/100;
        if (mode==2) cap-=contributed(o.id,actor);
        return Math.max(0,cap-number("SELECT coalesce(sum(n),0) FROM cargo WHERE order_id=? AND actor=?",o.id,actor));
    }
    OrderStore(Path file, Clock clock) throws SQLException {
        this.clock = clock;
        db = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=FULL");
            s.execute("PRAGMA foreign_keys=ON");
            try (ResultSet version = s.executeQuery("PRAGMA user_version")) {
                if (version.next() && version.getInt(1) > 8) throw new SQLException("Unsupported orders database version");
            }
            db.setAutoCommit(false);
            s.executeUpdate("CREATE TABLE IF NOT EXISTS balance(owner TEXT,item TEXT,n INTEGER NOT NULL CHECK(n>=0),PRIMARY KEY(owner,item))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS orders(id INTEGER PRIMARY KEY,title TEXT,kind TEXT,target TEXT,origin TEXT,destination TEXT,goal INTEGER,reward TEXT,amount INTEGER,hours INTEGER,pool TEXT,ends INTEGER,done INTEGER DEFAULT 0,state TEXT DEFAULT 'OPEN')");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS deadlines ON orders(state,ends)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ledger(id INTEGER PRIMARY KEY,order_id INTEGER REFERENCES orders,actor TEXT,settlement_id TEXT,item TEXT,n INTEGER CHECK(n>0),utc INTEGER)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS contributions ON ledger(order_id,actor)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS cargo(order_id INTEGER REFERENCES orders,actor TEXT,n INTEGER CHECK(n>0),PRIMARY KEY(order_id,actor))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS transfers(actor TEXT PRIMARY KEY,token TEXT UNIQUE,item TEXT,delta INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS rotating_orders(order_id INTEGER PRIMARY KEY REFERENCES orders, pool TEXT NOT NULL, template TEXT NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS rotation_history ON rotating_orders(pool,template,order_id)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS settlement_funds(pool TEXT PRIMARY KEY)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_trade(pool TEXT PRIMARY KEY REFERENCES settlement_funds,profile TEXT NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_starter_grants(pool TEXT PRIMARY KEY REFERENCES settlement_funds)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS payouts(order_id INTEGER REFERENCES orders,actor TEXT,n INTEGER NOT NULL,PRIMARY KEY(order_id,actor))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS notices(id INTEGER PRIMARY KEY,actor TEXT NOT NULL,order_id INTEGER REFERENCES orders,reward INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_income(pool TEXT PRIMARY KEY,last INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS cargo_deadline(order_id INTEGER,actor TEXT,until INTEGER NOT NULL,PRIMARY KEY(order_id,actor))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_delivery(order_id INTEGER PRIMARY KEY REFERENCES orders,mode INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS trade_routes(order_id INTEGER PRIMARY KEY REFERENCES village_delivery(order_id),source TEXT NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS trade_routes_source ON trade_routes(source)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_forges(pool TEXT PRIMARY KEY)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS personal(order_id INTEGER PRIMARY KEY REFERENCES orders,owner TEXT NOT NULL,pool TEXT NOT NULL,special INTEGER NOT NULL,created INTEGER NOT NULL)");
            if (number("SELECT count(*) FROM pragma_table_info('orders') WHERE name='reason'")==0)
                s.executeUpdate("ALTER TABLE orders ADD COLUMN reason TEXT NOT NULL DEFAULT ''");
            if (number("SELECT count(*) FROM pragma_table_info('orders') WHERE name='urgent'")==0)
                s.executeUpdate("ALTER TABLE orders ADD COLUMN urgent INTEGER NOT NULL DEFAULT 0");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_raid(pool TEXT PRIMARY KEY,until INTEGER NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS village_work ON ledger(settlement_id,utc,actor)");
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS workshop_batches(
                    batch_id INTEGER PRIMARY KEY, pool TEXT NOT NULL REFERENCES settlement_funds,
                    recipe TEXT NOT NULL, input TEXT NOT NULL, consumed INTEGER NOT NULL CHECK(consumed>0),
                    output TEXT NOT NULL, produced INTEGER NOT NULL CHECK(produced>0),
                    started_at INTEGER NOT NULL, ready_at INTEGER NOT NULL CHECK(ready_at>started_at),
                    completed_at INTEGER CHECK(completed_at>=ready_at))
                """);
            s.executeUpdate("CREATE INDEX IF NOT EXISTS workshop_due ON workshop_batches(ready_at) WHERE completed_at IS NULL");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS workshop_history ON workshop_batches(pool,batch_id)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS workshop_active ON workshop_batches(pool) WHERE completed_at IS NULL");
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS workshop_contributors(
                    pool TEXT NOT NULL REFERENCES settlement_funds,
                    item TEXT NOT NULL,
                    actor TEXT NOT NULL,
                    PRIMARY KEY(pool, item, actor))
                """);
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS workshop_notices(
                    batch_id INTEGER NOT NULL REFERENCES workshop_batches,
                    actor TEXT NOT NULL,
                    PRIMARY KEY(batch_id, actor))
                """);
            s.executeUpdate("CREATE INDEX IF NOT EXISTS workshop_notices_actor ON workshop_notices(actor)");
            // One row per item and period. It is not a player's contribution, so it stays out of ledger and reputation.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS consumption(id INTEGER PRIMARY KEY,pool TEXT NOT NULL,item TEXT NOT NULL,n INTEGER NOT NULL CHECK(n>0),utc INTEGER NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS consumption_history ON consumption(pool,utc)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_upkeep(pool TEXT PRIMARY KEY,last INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_names(pool TEXT PRIMARY KEY,name TEXT NOT NULL,generated_at INTEGER NOT NULL)");
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS village_bells(
                    pool TEXT PRIMARY KEY,
                    world TEXT NOT NULL,
                    x INTEGER NOT NULL,
                    y INTEGER NOT NULL,
                    z INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL)
                """);
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS village_biomes(
                    pool TEXT PRIMARY KEY,
                    biome_key TEXT NOT NULL,
                    updated_at INTEGER NOT NULL)
                """);
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS transcription_jobs(
                    job_id INTEGER PRIMARY KEY,
                    idempotency_key TEXT UNIQUE,
                    pool TEXT NOT NULL REFERENCES settlement_funds,
                    actor TEXT NOT NULL,
                    enchantment_key TEXT NOT NULL,
                    level INTEGER NOT NULL CHECK(level>0),
                    fee_item TEXT NOT NULL,
                    fee_amount INTEGER NOT NULL CHECK(fee_amount>=0),
                    started_at INTEGER NOT NULL,
                    ready_at INTEGER NOT NULL CHECK(ready_at>started_at),
                    completed_at INTEGER CHECK(completed_at>=ready_at),
                    claimed_at INTEGER CHECK(claimed_at>=completed_at))
                """);
            s.executeUpdate("CREATE INDEX IF NOT EXISTS transcription_due ON transcription_jobs(ready_at) WHERE completed_at IS NULL");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS transcription_actor ON transcription_jobs(actor,claimed_at)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS transcription_pool ON transcription_jobs(pool,job_id)");
            // Version 5 allowed fewer kinds of entries, and SQLite cannot change a CHECK in place.
            boolean widen=number("SELECT count(*) FROM sqlite_master WHERE name='economy_journal' AND sql NOT LIKE '%TRADE_CARGO%'")>0;
            if (widen) s.executeUpdate("ALTER TABLE economy_journal RENAME TO economy_journal_v5");
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS economy_journal(
                    id INTEGER PRIMARY KEY,
                    idempotency_key TEXT UNIQUE,
                    pool TEXT NOT NULL,
                    actor TEXT NOT NULL DEFAULT '',
                    kind TEXT NOT NULL CHECK(kind IN (
                        'SINK','CONSUMPTION','WORKSHOP_DEBIT','WORKSHOP_CREDIT',
                        'TRANSCRIPTION_COST','PROJECT_CONSUME',
                        'TRANSCRIPTION_CREDIT','SERVICE_DEBIT','SERVICE_CREDIT','TRADE_CARGO'
                    )),
                    ref_id INTEGER NOT NULL DEFAULT 0,
                    item TEXT NOT NULL,
                    delta INTEGER NOT NULL CHECK(delta<>0),
                    reason TEXT NOT NULL DEFAULT '',
                    utc INTEGER NOT NULL)
                """);
            if (widen) {
                s.executeUpdate("INSERT INTO economy_journal SELECT * FROM economy_journal_v5");
                s.executeUpdate("DROP TABLE economy_journal_v5");
            }
            s.executeUpdate("CREATE INDEX IF NOT EXISTS economy_journal_pool ON economy_journal(pool,utc,id)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS economy_journal_kind ON economy_journal(kind,utc)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS transcription_book ON transcription_jobs(pool,enchantment_key,level)");
            // Goods made to order from the settlement's stock; they are timed and handed over like transcriptions.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS service_jobs(
                    job_id INTEGER PRIMARY KEY,
                    pool TEXT NOT NULL REFERENCES settlement_funds,
                    actor TEXT NOT NULL,
                    service TEXT NOT NULL,
                    output TEXT NOT NULL,
                    n INTEGER NOT NULL CHECK(n>0),
                    started_at INTEGER NOT NULL,
                    ready_at INTEGER NOT NULL CHECK(ready_at>started_at),
                    completed_at INTEGER CHECK(completed_at>=ready_at),
                    claimed_at INTEGER CHECK(claimed_at>=completed_at))
                """);
            s.executeUpdate("CREATE INDEX IF NOT EXISTS service_due ON service_jobs(ready_at) WHERE completed_at IS NULL");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS service_actor ON service_jobs(actor,claimed_at)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS lighting_places(pool TEXT NOT NULL,world TEXT NOT NULL,x INTEGER NOT NULL,y INTEGER NOT NULL,z INTEGER NOT NULL,PRIMARY KEY(pool,world,x,z))");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS service_stock ON service_jobs(service,started_at)");
            // job_id is the free copy for the first discoverer; every other transcription uses up one of the copies.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS settlement_samples(
                    sample_id INTEGER PRIMARY KEY,
                    pool TEXT NOT NULL REFERENCES settlement_funds,
                    enchantment_key TEXT NOT NULL,
                    level INTEGER NOT NULL CHECK(level>0),
                    actor TEXT NOT NULL,
                    actor_name TEXT NOT NULL,
                    copies INTEGER NOT NULL CHECK(copies>0),
                    withdrawn INTEGER NOT NULL DEFAULT 0,
                    reputation INTEGER NOT NULL,
                    job_id INTEGER UNIQUE REFERENCES transcription_jobs,
                    utc INTEGER NOT NULL)
                """);
            s.executeUpdate("CREATE INDEX IF NOT EXISTS samples_by_book ON settlement_samples(pool,enchantment_key,level)");
            // Nothing to keep in step: the catalog is what the samples allow minus the copies already ordered.
            s.executeUpdate("""
                CREATE VIEW IF NOT EXISTS settlement_catalog AS
                SELECT s.pool,s.enchantment_key,s.level,
                    (SELECT f.actor_name FROM settlement_samples f WHERE f.pool=s.pool
                        AND f.enchantment_key=s.enchantment_key AND f.level=s.level ORDER BY f.sample_id LIMIT 1) AS discoverer,
                    max(0,sum(s.copies-s.withdrawn)+count(s.job_id)-(SELECT count(*) FROM transcription_jobs j
                        WHERE j.pool=s.pool AND j.enchantment_key=s.enchantment_key AND j.level=s.level)) AS copies_left
                FROM settlement_samples s GROUP BY s.pool,s.enchantment_key,s.level
                """);
            // stage counts the finished ones; shown is the stage the plaque was last written for.
            // A project's number is part of its journal keys, so a number is never given out twice.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS projects(
                    project_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    pool TEXT NOT NULL REFERENCES settlement_funds,
                    kind TEXT NOT NULL,
                    stage INTEGER NOT NULL DEFAULT 0,
                    started_at INTEGER NOT NULL,
                    completed_at INTEGER,
                    plaque TEXT,
                    shown INTEGER,
                    UNIQUE(pool,kind))
                """);
            s.executeUpdate("CREATE TABLE IF NOT EXISTS project_priority(pool TEXT PRIMARY KEY,kind TEXT NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS project_sites(project_id INTEGER PRIMARY KEY,world TEXT NOT NULL,x INTEGER NOT NULL,y INTEGER NOT NULL,z INTEGER NOT NULL,status TEXT NOT NULL,updated_at INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS project_orders(order_id INTEGER PRIMARY KEY REFERENCES orders,project_id INTEGER NOT NULL REFERENCES projects)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS orders_by_project ON project_orders(project_id)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS project_notices(actor TEXT NOT NULL,project_id INTEGER NOT NULL REFERENCES projects,stage INTEGER NOT NULL,PRIMARY KEY(actor,project_id,stage))");
            // lacking is what stops the service, '' while it works; told is the last change players were told about.
            // No foreign key: a server that goes back to 0.3.6 must still be able to move a settlement.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS service_states(
                    pool TEXT NOT NULL,
                    service TEXT NOT NULL,
                    lacking TEXT NOT NULL,
                    why TEXT NOT NULL,
                    since INTEGER NOT NULL,
                    told INTEGER NOT NULL,
                    launched INTEGER NOT NULL,
                    PRIMARY KEY(pool,service))
                """);
            // knows is what this player believes. There is news for them whenever it differs from service_states.told.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS service_news(actor TEXT NOT NULL,pool TEXT NOT NULL,service TEXT NOT NULL,knows INTEGER NOT NULL,PRIMARY KEY(actor,pool,service))");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS service_news_by_service ON service_news(pool,service)");
            // Additive v8 tables. Older releases have no watch logic and leave these rows alone.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS village_watch(pool TEXT PRIMARY KEY,sponsor TEXT NOT NULL,paid_until INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS watch_news(actor TEXT NOT NULL,pool TEXT NOT NULL,event TEXT NOT NULL,PRIMARY KEY(actor,pool))");
            // Who gave bread lately: they feed the golem, so its news is theirs too.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS watch_donors(pool TEXT NOT NULL,actor TEXT NOT NULL,utc INTEGER NOT NULL,PRIMARY KEY(pool,actor))");
            // hired_at stays empty until a villager takes the job; kept is set once the world with that villager is saved.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS job_contracts(contract_id INTEGER PRIMARY KEY AUTOINCREMENT,pool TEXT NOT NULL,actor TEXT NOT NULL,profession TEXT NOT NULL,signed_at INTEGER NOT NULL,hired_at INTEGER,kept INTEGER NOT NULL DEFAULT 0)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS job_contracts_open ON job_contracts(actor,pool) WHERE hired_at IS NULL");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS spark_attempts(attempt_id INTEGER PRIMARY KEY,started_at INTEGER NOT NULL,finished_at INTEGER NOT NULL,good INTEGER NOT NULL,checks INTEGER NOT NULL,file TEXT NOT NULL)");
            // Filled only while an administrator measures a playtest round.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS playtest_rounds(round_id INTEGER PRIMARY KEY,variant TEXT NOT NULL,started_at INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS playtest_players(round_id INTEGER NOT NULL REFERENCES playtest_rounds,actor TEXT NOT NULL,name TEXT NOT NULL,PRIMARY KEY(round_id,actor))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS playtest_visits(id INTEGER PRIMARY KEY,round_id INTEGER NOT NULL REFERENCES playtest_rounds,actor TEXT NOT NULL,pool TEXT NOT NULL,utc INTEGER NOT NULL)");
            // 0.4.0 non-destructive extensions: established trade routes, world milestones, material mix, fortification cycles, route cooldowns.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS established_routes(pair_key TEXT PRIMARY KEY,completed INTEGER NOT NULL DEFAULT 0,last_completed_at INTEGER NOT NULL DEFAULT 0)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS world_milestones(milestone TEXT PRIMARY KEY,unlocked_at INTEGER NOT NULL,unlocked_by TEXT NOT NULL DEFAULT '')");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS project_material_mix(project_id INTEGER NOT NULL,group_key TEXT NOT NULL,material TEXT NOT NULL,qty INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(project_id,group_key,material))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS fortification_cycles(pool TEXT NOT NULL,kind TEXT NOT NULL,cycles INTEGER NOT NULL DEFAULT 0,last_completed_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(pool,kind))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS route_cooldowns(source TEXT NOT NULL,destination TEXT NOT NULL,item TEXT NOT NULL,last_published_at INTEGER NOT NULL,PRIMARY KEY(source,destination,item))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS request_terms(order_id INTEGER PRIMARY KEY REFERENCES personal(order_id),card TEXT NOT NULL,reputation INTEGER NOT NULL,bonus TEXT NOT NULL,source TEXT NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS request_source ON request_terms(source) WHERE source<>''");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS trust_pauses(pool TEXT NOT NULL,actor TEXT NOT NULL,until INTEGER NOT NULL,PRIMARY KEY(pool,actor))");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS personal_owner ON personal(owner,special,created)");
            // A new reputation rule counts from the day it arrives, so nobody loses a rank to it.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS rule_starts(rule TEXT PRIMARY KEY,since INTEGER NOT NULL)");
            s.executeUpdate("INSERT OR IGNORE INTO rule_starts VALUES('item-points',"+now()+")");
            s.execute("PRAGMA user_version=8");
            db.commit();
            db.setAutoCommit(true);
        } catch (SQLException e) {
            db.close();
            throw e;
        }
    }
    public void close() throws SQLException { db.close(); }
    private long now() { return clock.instant().getEpochSecond(); }
    long time() { return now(); }
    /** When the stock or the orders of a pool last changed, or a player last opened its board. Kept in memory only. */
    private final Map<String,Long> stirred=new HashMap<>();
    private boolean poolsChanged=true;
    void stir(String pool) { if (stirred.put(pool,now())==null) poolsChanged=true; }
    /** False for a pool nothing has happened to since the server started. A time from the future counts as recent. */
    boolean stirredWithin(String pool,long seconds) {
        Long last=stirred.get(pool);
        return last!=null && now()-last<seconds;
    }
    /** True once after start and once after each new or renamed pool. */
    boolean takePoolsChanged() {
        boolean changed=poolsChanged;
        poolsChanged=false;
        return changed;
    }

    <T> T read(Work<T> work) throws SQLException {
        return work.run();
    }
    <T> T transaction(Work<T> work) throws SQLException {
        db.setAutoCommit(false);
        try {
            T value = work.run();
            db.commit();
            return value;
        } catch (SQLException | RuntimeException ex) {
            db.rollback();
            throw ex;
        } finally { db.setAutoCommit(true); }
    }
    private PreparedStatement statement(String sql, Object... args) throws SQLException {
        PreparedStatement ps = db.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
        return ps;
    }
    private int update(String sql, Object... args) throws SQLException {
        try (var ps = statement(sql,args)) { return ps.executeUpdate(); }
    }
    private <T> List<T> query(String sql, Row<T> mapper, Object... args) throws SQLException {
        try (var ps = statement(sql,args); var rows = ps.executeQuery()) {
            var result = new ArrayList<T>();
            while (rows.next()) result.add(mapper.read(rows));
            return result;
        }
    }
    private long number(String sql, Object... args) throws SQLException {
        return query(sql, r -> r.getLong(1), args).getFirst();
    }
    private static void require(boolean condition,String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
    private static void positive(int n) { require(n > 0,"Кількість має бути додатною."); }
    static boolean breaksHaul(String causeName, boolean sameWorld, double distanceSquared) {
        if (!sameWorld) return true;
        return switch (causeName == null ? "" : causeName) {
            case "ENDER_PEARL", "CHORUS_FRUIT", "CONSUMABLE_EFFECT", "NETHER_PORTAL", "END_PORTAL", "END_GATEWAY" -> true;
            case "COMMAND", "PLUGIN" -> distanceSquared >= 32.0 * 32.0;
            default -> false;
        };
    }
    static boolean hasWalkedEnough(String startWorld, double sx, double sy, double sz,
                                   String curWorld, double cx, double cy, double cz, int minDistance) {
        if (startWorld == null || !startWorld.equals(curWorld)) return false;
        double dx = cx - sx, dy = cy - sy, dz = cz - sz;
        return dx * dx + dy * dy + dz * dz >= (double) minDistance * minDistance;
    }
    private void credit(String owner,String item,long n) throws SQLException {
        if (n == 0) return;
        update("INSERT INTO balance VALUES(?,?,?) ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",owner,item,n);
        stirFund(owner);
    }
    private void debit(String owner,String item,int n) throws SQLException {
        positive(n);
        require(update("UPDATE balance SET n=n-? WHERE owner=? AND item=? AND n>=?",n,owner,item,n)==1,"На рахунку бракує предметів.");
        stirFund(owner);
    }
    private void stirFund(String owner) { if (owner.startsWith("fund/")) stir(owner.substring("fund/".length())); }
    record Balance(String item, long quantity) {}
    List<Balance> wallet(String owner) throws SQLException {
        return query("SELECT item,n FROM balance WHERE owner=? AND n>0 ORDER BY item",
            r -> new Balance(r.getString(1), r.getLong(2)), owner);
    }
    List<String> balances(String owner) throws SQLException {
        return wallet(owner).stream().map(b -> b.item()+" × "+b.quantity()).toList();
    }
    long quantity(String owner, String item) throws SQLException {
        return number("SELECT coalesce(sum(n),0) FROM balance WHERE owner=? AND item=?", owner,item);
    }
    long activeRotationCount(String pool) throws SQLException {
        return number("""
            SELECT count(*) FROM rotating_orders r JOIN orders o ON r.order_id=o.id
            WHERE r.pool=? AND o.state='OPEN'
            """,pool);
    }
    /** Stock with all that is on its way: open cards, a running batch and the village's own cargo until its delivery is closed. */
    long projectedStock(String pool,String item,long replacedOrder) throws SQLException {
        long incoming=number("""
            SELECT coalesce(sum(goal-done),0) FROM orders
            WHERE pool=? AND target IN (?,?) AND kind IN ('SUPPLY','CRAFT','HUNT','FISH','DELIVER')
                AND (kind NOT IN ('HUNT','FISH') OR target=?) AND state='OPEN' AND id<>?
                AND (ends>? OR id IN (SELECT order_id FROM village_delivery))
                AND id NOT IN (SELECT order_id FROM project_orders)
            """,pool,item,"ITEM:"+item,"ITEM:"+item,replacedOrder,now());
        long inProduction=number("""
            SELECT coalesce(sum(produced),0) FROM workshop_batches
            WHERE pool=? AND output=? AND completed_at IS NULL
            """,pool,item);
        long returnable=number("""
            SELECT coalesce(sum(o.goal-o.done),0) FROM trade_routes r JOIN orders o ON o.id=r.order_id
            WHERE r.source=? AND o.target=? AND o.state='OPEN'
            """,pool,item);
        return quantity(fund(pool),item)+incoming+inProduction+returnable;
    }
    long lastRotationOrder(String pool,String template) throws SQLException {
        return number("SELECT coalesce(max(order_id),0) FROM rotating_orders WHERE pool=? AND template=?",pool,template);
    }
    /** Open rotation cards at least this old with no contribution, oldest first. */
    List<Order> untouchedRotation(String pool,long age) throws SQLException {
        return query("""
            SELECT o.* FROM rotating_orders r JOIN orders o ON r.order_id=o.id
            WHERE r.pool=? AND o.state='OPEN' AND o.done=0 AND o.ends>? AND o.ends-o.hours*3600<=?
            ORDER BY o.id
            """,this::row,pool,now(),now()-age);
    }
    /** This player's own open requests in one settlement, the ordinary one first. */
    List<Order> personal(String pool,String owner) throws SQLException {
        return query("""
            SELECT o.* FROM personal p JOIN orders o ON p.order_id=o.id
            WHERE p.pool=? AND p.owner=? AND o.state='OPEN' AND o.ends>? ORDER BY p.special,o.id
            """,this::row,pool,owner,now());
    }

    List<Order> playerOrders(String actor,long tracked,int page) throws SQLException {
        return query("""
            SELECT o.* FROM orders o
            LEFT JOIN personal p ON p.order_id=o.id
            WHERE o.state='OPEN' AND o.ends>? AND (p.owner IS NULL OR p.owner=?)
            AND (p.owner=? OR o.id=?
                 OR EXISTS(SELECT 1 FROM ledger l WHERE l.order_id=o.id AND l.actor=?)
                 OR EXISTS(SELECT 1 FROM cargo c WHERE c.order_id=o.id AND c.actor=?))
            ORDER BY (o.id=?) DESC,o.ends,o.id LIMIT 28 OFFSET ?
            """,this::row,now(),actor,actor,tracked,actor,actor,tracked,27L*page);
    }
    /** null for a shared card. */
    RequestKind kind(long id) throws SQLException {
        return query("SELECT special FROM personal WHERE order_id=?",r->RequestKind.of(r.getInt(1)),id).stream().findFirst().orElse(null);
    }
    boolean isSpecial(long id) throws SQLException { return kind(id)==RequestKind.ELDER; }
    long specialCount(String pool,String owner) throws SQLException {
        return number("SELECT count(*) FROM personal WHERE pool=? AND owner=? AND special=1",pool,owner);
    }
    /**
     * What a request promises besides the reward on the card: reputation and one more item for finishing it all.
     * card is its ID in the configuration, source the trader who gave it; each of them may be empty.
     */
    record Terms(String card,int reputation,String bonus,String source) {
        static final Terms NONE=new Terms("",0,"","");
    }
    Terms terms(long id) throws SQLException {
        return query("SELECT card,reputation,bonus,source FROM request_terms WHERE order_id=?",
            r->new Terms(r.getString(1),r.getInt(2),r.getString(3),r.getString(4)),id).stream().findFirst().orElse(Terms.NONE);
    }
    /** When this player last took a request of this kind in any settlement, or 0. */
    long lastAsked(String owner,RequestKind kind) throws SQLException {
        return number("SELECT coalesce(max(created),0) FROM personal WHERE owner=? AND special=?",owner,kind.code());
    }
    long askedSince(String owner,RequestKind kind,long seconds) throws SQLException {
        return number("SELECT count(*) FROM personal WHERE owner=? AND special=? AND created>?",owner,kind.code(),now()-seconds);
    }
    /** The open request of this kind that this player has anywhere, or null. */
    Order openRequest(String owner,RequestKind kind) throws SQLException {
        return query("""
            SELECT o.* FROM personal p JOIN orders o ON o.id=p.order_id
            WHERE p.owner=? AND p.special=? AND o.state='OPEN' AND o.ends>? ORDER BY o.id LIMIT 1
            """,this::row,owner,kind.code(),now()).stream().findFirst().orElse(null);
    }
    boolean requestOpenAt(String pool,RequestKind kind) throws SQLException {
        return number("""
            SELECT EXISTS(SELECT 1 FROM personal p JOIN orders o ON o.id=p.order_id
            WHERE p.pool=? AND p.special=? AND o.state='OPEN' AND o.ends>?)
            """,pool,kind.code(),now())!=0;
    }
    /** One trader gives one errand, whoever took it and however it ended. */
    boolean sourceUsed(String source) throws SQLException {
        return number("SELECT EXISTS(SELECT 1 FROM request_terms WHERE source=?)",source)!=0;
    }
    /** Seconds until this settlement trusts the player with something personal again; 0 while it does. */
    long trustPause(String pool,String actor) throws SQLException {
        return Math.max(0,number("SELECT coalesce(max(until),0) FROM trust_pauses WHERE pool=? AND actor=?",pool,actor)-now());
    }
    private void pauseTrust(String pool,String actor,long seconds) throws SQLException {
        if (seconds>0) update("""
            INSERT INTO trust_pauses VALUES(?,?,?) ON CONFLICT(pool,actor) DO UPDATE SET until=max(until,excluded.until)
            """,pool,actor,now()+seconds);
    }
    /** The player hands a request back. What was brought stays paid for, and the settlement waits before asking again. */
    void decline(long id,String actor) throws SQLException {
        var o=open(id);
        require(number("SELECT count(*) FROM personal WHERE order_id=? AND owner=?",id,actor)>0,"Відмовитися можна лише від свого особистого замовлення.");
        closeOrder(o,"CANCELLED");
        pauseTrust(o.pool,actor,declinePause);
    }
    /** True if a request of this kind is open or was made less than every seconds ago. */
    boolean askedRecently(String pool,String owner,boolean special,long every) throws SQLException {
        return askedRecently(pool,owner,special?RequestKind.ELDER:RequestKind.ORDINARY,every);
    }
    boolean askedRecently(String pool,String owner,RequestKind kind,long every) throws SQLException {
        return number("""
            SELECT count(*) FROM personal p JOIN orders o ON p.order_id=o.id
            WHERE p.pool=? AND p.owner=? AND p.special=? AND (o.state='OPEN' OR p.created>?)
            """,pool,owner,kind.code(),now()-every)>0;
    }
    /** A special reward is a bonus on top of the fund; an ordinary one is reserved from it. */
    long personalBudget(String pool,String item,int percent) throws SQLException {
        long free=quantity(fund(pool),item);
        long reserved=reservedRewards(pool,item,true);
        return Math.max(0,(free+reserved)*percent/100-reserved);
    }
    long reservedRewards(String pool,String item,boolean personalOnly) throws SQLException {
        return number("""
            SELECT coalesce(sum(o.amount-coalesce((SELECT sum(n) FROM payouts WHERE order_id=o.id),0)),0)
            FROM orders o LEFT JOIN personal p ON p.order_id=o.id
            WHERE o.pool=? AND o.reward=? AND o.state='OPEN' AND coalesce(p.special,0)=0
                AND (?=0 OR p.order_id IS NOT NULL)
            """,pool,item,personalOnly?1:0);
    }
    long publishPersonal(String pool,String owner,boolean special,Spec spec) throws SQLException {
        return publishPersonal(pool,owner,special?RequestKind.ELDER:RequestKind.ORDINARY,spec,Terms.NONE);
    }
    long publishPersonal(String pool,String owner,RequestKind kind,Spec spec,Terms terms) throws SQLException {
        long id=kind.minted()?insert(pool,spec):publish(pool,spec);
        update("INSERT INTO personal VALUES(?,?,?,?,?)",id,owner,pool,kind.code(),now());
        if (!terms.equals(Terms.NONE)) update("INSERT INTO request_terms VALUES(?,?,?,?,?)",
            id,terms.card(),terms.reputation(),terms.bonus(),terms.source());
        if (kind==RequestKind.COURIER) update("UPDATE orders SET urgent=1 WHERE id=?",id);
        return id;
    }
    void publishRotating(String pool,String template,Spec spec,boolean urgent) throws SQLException {
        long id=publish(pool,spec);
        update("INSERT INTO rotating_orders VALUES(?,?,?)",id,pool,template);
        if (urgent) update("UPDATE orders SET urgent=1 WHERE id=?",id);
    }
    record Outcome(boolean completed,int done) {}
    /** How the latest finished cards of one kind ended here, newest first. */
    List<Outcome> outcomes(String pool,String template,int limit) throws SQLException {
        return query("""
            SELECT o.state,o.done FROM rotating_orders r JOIN orders o ON r.order_id=o.id
            WHERE r.pool=? AND r.template=? AND o.state<>'OPEN' ORDER BY r.order_id DESC LIMIT ?
            """,r->new Outcome(r.getString(1).equals("COMPLETED"),r.getInt(2)),pool,template,limit);
    }
    /** For a card the settlement itself withdrew: it says nothing about what players will take on. */
    void withdrawRotation(long orderId) throws SQLException {
        cancel(orderId);
        update("DELETE FROM rotating_orders WHERE order_id=?",orderId);
    }
    boolean regionalOrder(long orderId) throws SQLException {
        return number("SELECT EXISTS(SELECT 1 FROM rotating_orders WHERE order_id=? AND template LIKE 'region-%')",orderId)!=0;
    }
    /** Players who have contributed to this settlement lately. */
    long workers(String pool,long seconds) throws SQLException {
        return number("SELECT count(DISTINCT actor) FROM ledger WHERE settlement_id=? AND utc>? AND utc<=?",pool,now()-seconds,now());
    }
    void raid(String pool,long seconds) throws SQLException {
        update("INSERT INTO village_raid VALUES(?,?) ON CONFLICT(pool) DO UPDATE SET until=excluded.until",pool,now()+seconds);
        stir(pool);
    }
    /** An end further away than a raid lasts was written by a clock once set ahead. */
    boolean raided(String pool,long seconds) throws SQLException {
        return number("SELECT count(*) FROM village_raid WHERE pool=? AND until>? AND until<=?",pool,now(),now()+seconds)>0;
    }
    int available(Order o, String actor, boolean pickup) throws SQLException {
        long remaining = o.spec.goal() - o.done;
        if (pickup) {
            remaining = loadable(o,actor);
            if (deliveryMode(o.id)>0) return (int)remaining;
        } else if (o.spec.kind() == Spec.Kind.DELIVER) {
            remaining = Math.min(remaining, allowance(o,actor));
            return (int)Math.min(remaining, number("SELECT coalesce(sum(n),0) FROM cargo WHERE order_id=? AND actor=?",o.id,actor));
        }
        long owned = number("SELECT coalesce(sum(n),0) FROM balance WHERE owner=? AND item=?",actor,o.spec.itemKey());
        if (!pickup) remaining = Math.min(remaining, allowance(o,actor));
        return (int)Math.min(remaining, owned);
    }
    /** How much this player could still load for one delivery, whatever they own. */
    int loadable(Order o,String actor) throws SQLException {
        long free=o.spec.goal()-o.done-number("SELECT coalesce(sum(n),0) FROM cargo WHERE order_id=?",o.id);
        long room=Math.min(loadRoom(o,actor),deliveryAllowance(o.pool,actor));
        return (int)Math.max(0,Math.min(free,room));
    }
    /** What this player has on the road for one order. */
    int carried(long id,String actor) throws SQLException {
        return (int)number("SELECT coalesce(sum(n),0) FROM cargo WHERE order_id=? AND actor=?",id,actor);
    }
    static String fund(String pool) { return "fund/"+pool; }
    /** Human-readable Ukrainian label derived from a village pool ID ({@code v-<hex>_<x36>_<z36>}). */
    static String villageLabel(String pool) {
        if (pool == null || !pool.startsWith("v-")) return "Сільські замовлення";
        String[] parts = pool.split("_");
        if (parts.length != 3) return "Сільські замовлення";
        try {
            int chunkX = Integer.parseInt(parts[1], 36);
            int chunkZ = Integer.parseInt(parts[2], 36);
            int ax = chunkX * 16 + 48;
            int az = chunkZ * 16 + 48;
            if (Math.hypot(ax, az) <= 120) return "Село · Центр";
            int rx = (int) Math.round(ax / 10.0) * 10;
            int rz = (int) Math.round(az / 10.0) * 10;
            String[] dirs = {"Пн", "Пн-Сх", "Сх", "Пд-Сх", "Пд", "Пд-Зх", "Зх", "Пн-Зх"};
            int idx = Math.floorMod((int) Math.round(Math.toDegrees(Math.atan2(ax, -az)) / 45.0), 8);
            return "Село · " + dirs[idx] + " (" + rx + ", " + rz + ")";
        } catch (NumberFormatException ignored) {
            return "Сільські замовлення";
        }
    }
    void registerSettlement(String pool) throws SQLException {
        if (update("INSERT OR IGNORE INTO settlement_funds VALUES(?)",pool)==1) poolsChanged=true;
    }
    boolean registerVillageTrade(String pool,VillageTrade profile) throws SQLException {
        registerSettlement(pool);
        return update("INSERT OR IGNORE INTO village_trade VALUES(?,?)",pool,profile.name())==1;
    }
    VillageTrade villageTrade(String pool) throws SQLException {
        return query("SELECT profile FROM village_trade WHERE pool=?",r->VillageTrade.valueOf(r.getString(1)),pool)
            .stream().findFirst().orElse(null);
    }
    boolean hasForge(String pool) throws SQLException {
        return number("SELECT count(*) FROM village_forges WHERE pool=?",pool)>0;
    }
    void registerForge(String pool) throws SQLException {
        if (update("INSERT OR IGNORE INTO village_forges VALUES(?)",pool)==1) stir(pool);
    }
    String villageName(String pool) throws SQLException {
        return query("SELECT name FROM village_names WHERE pool=?",r->r.getString(1),pool)
            .stream().findFirst().orElse(null);
    }
    Map<String,String> allVillageNames() throws SQLException {
        var result=new HashMap<String,String>();
        query("SELECT pool,name FROM village_names",r->{result.put(r.getString(1),r.getString(2));return null;});
        return result;
    }
    record BellPos(String world, int x, int y, int z) {}
    BellPos villageBell(String pool) throws SQLException {
        return query("SELECT world,x,y,z FROM village_bells WHERE pool=?",
            r -> new BellPos(r.getString(1), r.getInt(2), r.getInt(3), r.getInt(4)), pool)
            .stream().findFirst().orElse(null);
    }
    Map<String,BellPos> allVillageBells() throws SQLException {
        var result=new HashMap<String,BellPos>();
        query("SELECT pool,world,x,y,z FROM village_bells",
            r->{result.put(r.getString(1), new BellPos(r.getString(2), r.getInt(3), r.getInt(4), r.getInt(5)));return null;});
        return result;
    }
    String villageBiome(String pool) throws SQLException {
        return query("SELECT biome_key FROM village_biomes WHERE pool=?",r->r.getString(1),pool)
            .stream().findFirst().orElse(null);
    }
    Map<String,String> allVillageBiomes() throws SQLException {
        var result=new HashMap<String,String>();
        query("SELECT pool,biome_key FROM village_biomes",
            r->{result.put(r.getString(1), r.getString(2));return null;});
        return result;
    }
    void saveVillageBiome(String pool,String biomeKey,boolean overwrite) throws SQLException {
        if (pool==null || biomeKey==null || biomeKey.isBlank()) return;
        String norm=BiomeNames.normalizeKey(biomeKey);
        if (overwrite) {
            update("""
                INSERT INTO village_biomes(pool,biome_key,updated_at) VALUES(?,?,?)
                ON CONFLICT(pool) DO UPDATE SET biome_key=excluded.biome_key,updated_at=excluded.updated_at
                """,pool,norm,now());
        } else {
            update("INSERT OR IGNORE INTO village_biomes(pool,biome_key,updated_at) VALUES(?,?,?)",
                pool,norm,now());
        }
    }
    void saveVillageBell(String pool, String world, int x, int y, int z, boolean overwrite) throws SQLException {
        if (overwrite) {
            update("""
                INSERT INTO village_bells(pool,world,x,y,z,updated_at) VALUES(?,?,?,?,?,?)
                ON CONFLICT(pool) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,z=excluded.z,updated_at=excluded.updated_at
                """, pool, world, x, y, z, now());
        } else {
            update("INSERT OR IGNORE INTO village_bells(pool,world,x,y,z,updated_at) VALUES(?,?,?,?,?,?)",
                pool, world, x, y, z, now());
        }
    }
    String ensureVillageName(String pool,VillageNames.Context ctx) throws SQLException {
        registerSettlement(pool);
        String existing=villageName(pool);
        if (existing!=null && !existing.isBlank()) return existing;
        var taken=new HashSet<String>(query("SELECT name FROM village_names",r->r.getString(1)));
        String generated=VillageNames.generate(pool,ctx,taken);
        update("INSERT OR IGNORE INTO village_names(pool,name,generated_at) VALUES(?,?,?)",pool,generated,now());
        String saved=villageName(pool);
        return saved!=null ? saved : generated;
    }
    List<OrderRotation.Candidate> villageCatalog(String pool) throws SQLException {
        var profile=villageTrade(pool);
        return profile==null ? List.of() : profile.catalog();
    }
    boolean regionalOrderOpen(String pool,long except) throws SQLException {
        return number("""
            SELECT EXISTS(SELECT 1 FROM rotating_orders r JOIN orders o ON o.id=r.order_id
              WHERE r.pool=? AND r.template LIKE 'region-%' AND o.state='OPEN' AND o.id<>?)
            """,pool,except)!=0;
    }

    enum JournalKind { SINK, CONSUMPTION, WORKSHOP_DEBIT, WORKSHOP_CREDIT, TRANSCRIPTION_COST, PROJECT_CONSUME,
        TRANSCRIPTION_CREDIT, SERVICE_DEBIT, SERVICE_CREDIT, TRADE_CARGO }
    record JournalEntry(long id, String idempotencyKey, String pool, String actor, JournalKind kind,
                        long refId, String item, long delta, String reason, long utc) {}
    record TranscriptionJob(long id, String idempotencyKey, String pool, String actor, String enchantmentKey,
                            int level, String feeItem, int feeAmount, long startedAt, long readyAt,
                            long completedAt, long claimedAt) {}
    record JournalSummary(long sinkItems, long consumedItems, long workshopDebits, long workshopCredits,
                          long transcriptionCosts, long projectConsumed, long activeTranscriptions,
                          long readyTranscriptions, long claimedTranscriptions, long closedOrderDiscrepancies) {}
    private static String normalizeKey(String key) {
        return (key == null || key.isBlank()) ? null : key;
    }
    private boolean appendJournal(String idempotencyKey, String pool, String actor, JournalKind kind,
                                  long refId, String item, long delta, String reason) throws SQLException {
        String key = normalizeKey(idempotencyKey);
        int inserted = update("""
            INSERT OR IGNORE INTO economy_journal(idempotency_key,pool,actor,kind,ref_id,item,delta,reason,utc)
            VALUES(?,?,?,?,?,?,?,?,?)
            """, key, pool, actor == null ? "" : actor, kind.name(), refId, item, delta,
            reason == null ? "" : reason, now());
        return inserted == 1;
    }
    boolean recordSink(String idempotencyKey, String pool, String actor, String item, int amount, String reason) throws SQLException {
        positive(amount);
        String key = normalizeKey(idempotencyKey);
        if (key != null && number("SELECT count(*) FROM economy_journal WHERE idempotency_key=?", key) > 0) return false;
        String owner = (actor == null || actor.isBlank()) ? fund(pool) : actor;
        debit(owner, item, amount);
        appendJournal(key, pool, actor == null ? "" : actor, JournalKind.SINK, 0, item, -amount, reason);
        return true;
    }
    /** Materials leave the game from the project's own reserve, never from the fund that pays for orders. */
    boolean recordProjectConsume(String idempotencyKey, Site site, String item, int amount, String reason) throws SQLException {
        positive(amount);
        String key = normalizeKey(idempotencyKey);
        if (key != null && number("SELECT count(*) FROM economy_journal WHERE idempotency_key=?", key) > 0) return false;
        debit(reserve(site.id()), item, amount);
        appendJournal(key, site.pool(), "", JournalKind.PROJECT_CONSUME, site.id(), item, -amount, reason);
        return true;
    }

    /** stage is how many are finished. */
    record Site(long id,String pool,String kind,int stage,boolean done) {
        Site(long id,String pool,int stage,boolean done) { this(id,pool,Project.STOREHOUSE,stage,done); }
    }
    record PlacedSite(long projectId,String world,int x,int y,int z,String status) {}
    record Contributor(String actor,long n) {}
    static String reserve(long project) { return "project/"+project; }
    private static Site site(ResultSet r) throws SQLException {
        return new Site(r.getLong("project_id"),r.getString("pool"),r.getString("kind"),r.getInt("stage"),r.getObject("completed_at")!=null);
    }
    PlacedSite placedSite(long projectId) throws SQLException {
        return query("SELECT project_id,world,x,y,z,status FROM project_sites WHERE project_id=?",
            r->new PlacedSite(r.getLong(1),r.getString(2),r.getInt(3),r.getInt(4),r.getInt(5),r.getString(6)),projectId)
            .stream().findFirst().orElse(null);
    }
    /** placed is what an earlier attempt left behind, or null. */
    record Unplaced(Site site,PlacedSite placed) {}
    /** Finished projects whose building is not known to stand. PLACING may stand already: a look at the place tells. */
    List<Unplaced> completedUnplacedProjects() throws SQLException {
        var result=new ArrayList<Unplaced>();
        for (var site:query("""
            SELECT p.* FROM projects p LEFT JOIN project_sites s ON s.project_id=p.project_id
            WHERE p.completed_at IS NOT NULL AND coalesce(s.status,'') NOT IN ('PLACED','NO_ROOM') ORDER BY p.project_id
            """,OrderStore::site)) result.add(new Unplaced(site,placedSite(site.id())));
        return result;
    }
    /** The building is there for good. */
    void confirmPlacedSite(long projectId) throws SQLException {
        update("UPDATE project_sites SET status='PLACED',updated_at=? WHERE project_id=? AND status='PLACING'",now(),projectId);
    }
    void recordPlacedSite(long projectId,String world,int x,int y,int z,String status) throws SQLException {
        update("""
            INSERT INTO project_sites(project_id,world,x,y,z,status,updated_at) VALUES(?,?,?,?,?,?,?)
            ON CONFLICT(project_id) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,
                z=excluded.z,status=excluded.status,updated_at=excluded.updated_at
            """,projectId,world,x,y,z,status,now());
    }
    Site project(String pool,String kind) throws SQLException {
        return query("SELECT * FROM projects WHERE pool=? AND kind=?",OrderStore::site,pool,kind).stream().findFirst().orElse(null);
    }
    Site startProject(String pool,String kind) throws SQLException {
        update("INSERT INTO projects(pool,kind,started_at) VALUES(?,?,?)",pool,kind,now());
        return project(pool,kind);
    }
    String projectPriority(String pool) throws SQLException {
        return query("SELECT kind FROM project_priority WHERE pool=?",r->r.getString(1),pool)
            .stream().findFirst().orElse(null);
    }
    void chooseProject(String pool,String kind) throws SQLException {
        update("INSERT INTO project_priority VALUES(?,?) ON CONFLICT(pool) DO NOTHING",pool,kind);
    }
    long projectMaterials(Site site) throws SQLException {
        return number("SELECT coalesce(sum(n),0) FROM balance WHERE owner=?",reserve(site.id()));
    }
    void pauseProjectKind(String kind) throws SQLException {
        for (var order:query("""
            SELECT o.* FROM project_orders po JOIN projects p ON p.project_id=po.project_id
            JOIN orders o ON o.id=po.order_id WHERE p.kind=? AND o.state='OPEN'
            """,this::row,kind)) dropProjectOrder(order);
    }
    /** Paid from the fund like any other order, but what players bring goes to the project's reserve. */
    long publishForProject(Site site,Spec spec) throws SQLException {
        long id=publish(site.pool(),spec);
        update("INSERT INTO project_orders VALUES(?,?)",id,site.id());
        return id;
    }
    /** Unlike cancel, this also takes a card whose time has just run out. */
    void dropProjectOrder(Order order) throws SQLException { closeOrder(order,"CANCELLED"); }
    /** A switched-off project keeps what it has, but nobody is asked for more. */
    void pauseProjects() throws SQLException {
        for (var order:query("SELECT o.* FROM project_orders p JOIN orders o ON o.id=p.order_id WHERE o.state='OPEN'",this::row)) closeOrder(order,"CANCELLED");
    }
    List<Order> openProjectOrders(long project) throws SQLException {
        return query("SELECT o.* FROM project_orders p JOIN orders o ON o.id=p.order_id WHERE p.project_id=? AND o.state='OPEN' ORDER BY o.id",this::row,project);
    }
    /** Uses the materials up and moves on, all in the caller's transaction. */
    void finishStage(Site site,Map<String,Integer> needs,boolean last) throws SQLException {
        int stage=site.stage()+1;
        if (update("UPDATE projects SET stage=?,completed_at=? WHERE project_id=? AND stage=?",stage,last?now():null,site.id(),site.stage())==0) return;
        for (var need:needs.entrySet())
            recordProjectConsume("pj:"+site.id()+":"+stage+":"+need.getKey(),site,need.getKey(),need.getValue(),"stage_"+stage);
        update("""
            INSERT OR IGNORE INTO project_notices
            SELECT DISTINCT l.actor,p.project_id,? FROM project_orders p JOIN ledger l ON l.order_id=p.order_id WHERE p.project_id=?
            """,stage,site.id());
        if (last) clearSite(site);
    }
    /** A finished project needs nothing more: its cards are settled and what is left over belongs to the settlement. */
    private void clearSite(Site site) throws SQLException {
        for (var order:openProjectOrders(site.id())) closeOrder(order,"CANCELLED");
        for (var row:wallet(reserve(site.id()))) credit(fund(site.pool()),row.item(),row.quantity());
        update("DELETE FROM balance WHERE owner=?",reserve(site.id()));
    }
    /** Whoever brought the most comes first. */
    List<Contributor> contributors(long project) throws SQLException {
        return query("""
            SELECT l.actor,sum(l.n) FROM project_orders p JOIN ledger l ON l.order_id=p.order_id
            WHERE p.project_id=? GROUP BY l.actor ORDER BY sum(l.n) DESC,min(l.id)
            """,r->new Contributor(r.getString(1),r.getLong(2)),project);
    }
    Map<String,Long> brought(long project,String actor) throws SQLException {
        var result=new HashMap<String,Long>();
        for (var row:query("""
            SELECT l.item,sum(l.n) FROM project_orders p JOIN ledger l ON l.order_id=p.order_id
            WHERE p.project_id=? AND l.actor=? GROUP BY l.item
            """,r->Map.entry(r.getString(1),r.getLong(2)),project,actor)) result.put(row.getKey(),row.getValue());
        return result;
    }
    /** stage is the one that was finished; own is everything this player has brought to the project. */
    record ProjectNotice(String pool,int stage,boolean last,long own,String kind) {
        ProjectNotice(String pool,int stage,boolean last,long own) { this(pool,stage,last,own,Project.STOREHOUSE); }
    }
    boolean hasProjectNotices(String actor) throws SQLException {
        return number("SELECT EXISTS(SELECT 1 FROM project_notices WHERE actor=?)",actor)!=0;
    }
    List<ProjectNotice> takeProjectNotices(String actor) throws SQLException {
        var rows=query("""
            SELECT p.pool,n.stage,p.completed_at IS NOT NULL AND n.stage=p.stage,(SELECT sum(l.n) FROM project_orders o JOIN ledger l ON l.order_id=o.order_id
                WHERE o.project_id=n.project_id AND l.actor=n.actor),p.kind
            FROM project_notices n JOIN projects p ON p.project_id=n.project_id WHERE n.actor=? ORDER BY n.project_id,n.stage
            """,r->new ProjectNotice(r.getString(1),r.getInt(2),r.getBoolean(3),r.getLong(4),r.getString(5)),actor);
        if (!rows.isEmpty()) update("DELETE FROM project_notices WHERE actor=?",actor);
        return rows;
    }
    /** A sign that names the contributors. place is written and read by the module only. */
    record Plaque(Site site,String place,List<Contributor> contributors) {}
    boolean bindPlaque(String pool,String kind,String place) throws SQLException {
        if (update("UPDATE projects SET plaque=?,shown=NULL WHERE pool=? AND kind=?",place,pool,kind)==0) return false;
        update("UPDATE projects SET plaque=NULL WHERE plaque=? AND NOT (pool=? AND kind=?)",place,pool,kind);
        return true;
    }
    /** A crash may have lost the text of a sign, and the configuration may have changed. */
    void rewritePlaques() throws SQLException { update("UPDATE projects SET shown=NULL WHERE plaque IS NOT NULL"); }
    /** Plaques that still show an earlier stage. */
    List<Plaque> stalePlaques() throws SQLException {
        var result=new ArrayList<Plaque>();
        for (var row:query("SELECT * FROM projects WHERE plaque IS NOT NULL AND shown IS NOT stage",
            r->Map.entry(site(r),r.getString("plaque")))) result.add(new Plaque(row.getKey(),row.getValue(),contributors(row.getKey().id())));
        return result;
    }
    /** written: the sign now shows this stage; otherwise it is gone. A sign bound in the meantime is left alone. */
    void plaqueDone(Plaque plaque,boolean written) throws SQLException {
        if (written) update("UPDATE projects SET shown=? WHERE project_id=? AND plaque=?",plaque.site().stage(),plaque.site().id(),plaque.place());
        else update("UPDATE projects SET plaque=NULL WHERE project_id=? AND plaque=?",plaque.site().id(),plaque.place());
    }
    private static int certainty(PlacedSite placed) {
        return switch (placed.status()) {case "PLACED" -> 2; case "PLACING" -> 1; default -> 0;};
    }
    /** Two bells of one village may each have started the same project before they were joined. */
    private void adoptProjects(String old,String pool) throws SQLException {
        for (var kind:query("SELECT kind FROM projects WHERE pool=?",r->r.getString(1),old)) {
            var from=project(old,kind); var to=project(pool,kind);
            if (to==null) {update("UPDATE projects SET pool=?,shown=NULL WHERE project_id=?",pool,from.id());continue;}
            for (var row:wallet(reserve(from.id()))) credit(reserve(to.id()),row.item(),row.quantity());
            update("DELETE FROM balance WHERE owner=?",reserve(from.id()));
            update("UPDATE project_orders SET project_id=? WHERE project_id=?",to.id(),from.id());
            update("INSERT OR IGNORE INTO project_notices SELECT actor,?,stage FROM project_notices WHERE project_id=?",to.id(),from.id());
            update("DELETE FROM project_notices WHERE project_id=?",from.id());
            update("""
                UPDATE projects SET stage=max(stage,?),completed_at=coalesce(completed_at,(SELECT completed_at FROM projects WHERE project_id=?)),
                    plaque=coalesce(plaque,(SELECT plaque FROM projects WHERE project_id=?)),shown=NULL WHERE project_id=?
                """,from.stage(),from.id(),from.id(),to.id());
            // The village keeps the building it has, whichever of the two projects put it up.
            var placed=placedSite(from.id()); var known=placedSite(to.id());
            if (placed!=null && (known==null || certainty(placed)>certainty(known)))
                recordPlacedSite(to.id(),placed.world(),placed.x(),placed.y(),placed.z(),placed.status());
            update("DELETE FROM project_sites WHERE project_id=?",from.id());
            update("DELETE FROM projects WHERE project_id=?",from.id());
            to=project(pool,kind);
            if (to.done()) clearSite(to);
        }
    }
    static boolean isValidEnchantmentKey(String key) {
        return key != null && key.matches("[a-z0-9_.-]+:[a-z0-9_./-]+");
    }
    private static TranscriptionJob transcriptionRow(ResultSet r) throws SQLException {
        return new TranscriptionJob(r.getLong("job_id"), r.getString("idempotency_key"), r.getString("pool"),
            r.getString("actor"), r.getString("enchantment_key"), r.getInt("level"), r.getString("fee_item"),
            r.getInt("fee_amount"), r.getLong("started_at"), r.getLong("ready_at"),
            r.getLong("completed_at"), r.getLong("claimed_at"));
    }
    TranscriptionJob startTranscription(String idempotencyKey, String pool, String actor, String enchantmentKey,
                                        int level, Map<String, Integer> materialCosts, String sinkItem,
                                        int sinkAmount, long durationSeconds) throws SQLException {
        require(isValidEnchantmentKey(enchantmentKey), "Некоректний ключ чарування.");
        positive(level);
        require(durationSeconds > 0, "Тривалість перепису має бути додатною.");
        require(sinkAmount >= 0, "Комісія не може бути від’ємною.");
        require(actor != null && !actor.isBlank(), "Не вказано замовника.");
        String key = normalizeKey(idempotencyKey);
        if (key != null) {
            var existing = query("SELECT * FROM transcription_jobs WHERE idempotency_key=?", OrderStore::transcriptionRow, key);
            if (!existing.isEmpty()) return existing.getFirst();
        }
        registerSettlement(pool);
        long started = now();
        long ready = Math.addExact(started, durationSeconds);
        String feeItemName = sinkAmount > 0 ? sinkItem : (sinkItem == null ? "" : sinkItem);
        if (sinkAmount > 0) require(feeItemName != null && !feeItemName.isBlank(), "Не вказано предмет комісії.");
        update("""
            INSERT INTO transcription_jobs(idempotency_key,pool,actor,enchantment_key,level,fee_item,fee_amount,started_at,ready_at)
            VALUES(?,?,?,?,?,?,?,?,?)
            """, key, pool, actor, enchantmentKey, level, feeItemName, sinkAmount, started, ready);
        long jobId = number("SELECT last_insert_rowid()");
        if (materialCosts != null && !materialCosts.isEmpty()) {
            for (var cost : new TreeMap<>(materialCosts).entrySet()) {
                positive(cost.getValue());
                debit(actor, cost.getKey(), cost.getValue());
                appendJournal("tr:cost:" + jobId + ":" + cost.getKey(), pool, actor,
                    JournalKind.TRANSCRIPTION_COST, jobId, cost.getKey(), -cost.getValue(),
                    enchantmentKey + "#" + level);
            }
        }
        if (sinkAmount > 0) {
            debit(actor, feeItemName, sinkAmount);
            appendJournal("tr:sink:" + jobId, pool, actor, JournalKind.SINK, jobId, feeItemName, -sinkAmount,
                "transcription_fee:" + enchantmentKey + "#" + level);
        }
        return transcriptionJob(jobId);
    }
    /** Runs even when the scriptorium has been switched off: the work is already paid for. */
    List<TranscriptionJob> finishTranscriptions() throws SQLException {
        long time = now();
        // A start in the future was written by a wrong system clock; the player must not wait for that date.
        var due = query("""
            SELECT * FROM transcription_jobs WHERE completed_at IS NULL AND (ready_at<=? OR started_at>?) ORDER BY ready_at,job_id
            """, OrderStore::transcriptionRow, time, time);
        var finished = new ArrayList<TranscriptionJob>();
        for (var job : due) {
            if (update("UPDATE transcription_jobs SET completed_at=max(?,ready_at) WHERE job_id=? AND completed_at IS NULL",
                    time, job.id()) == 1) {
                finished.add(transcriptionJob(job.id()));
            }
        }
        return finished;
    }
    /** Puts the finished copy on the account, once. */
    TranscriptionJob claimTranscription(long jobId, String actor) throws SQLException {
        long time = now();
        if (update("""
            UPDATE transcription_jobs SET claimed_at=max(?,completed_at)
            WHERE job_id=? AND actor=? AND completed_at IS NOT NULL AND claimed_at IS NULL
            """, time, jobId, actor) == 1) {
            var job = transcriptionJob(jobId);
            String copy = new Book(job.enchantmentKey(), job.level(), true).key();
            credit(actor, copy, 1);
            appendJournal("tr:credit:" + jobId, job.pool(), actor, JournalKind.TRANSCRIPTION_CREDIT, jobId, copy, 1,
                job.enchantmentKey() + "#" + job.level());
            return job;
        }
        return null;
    }
    TranscriptionJob transcriptionJob(long jobId) throws SQLException {
        return query("SELECT * FROM transcription_jobs WHERE job_id=?", OrderStore::transcriptionRow, jobId)
            .stream().findFirst().orElse(null);
    }
    List<TranscriptionJob> transcriptionJobs(String pool) throws SQLException {
        return query("SELECT * FROM transcription_jobs WHERE pool=? ORDER BY job_id", OrderStore::transcriptionRow, pool);
    }
    List<TranscriptionJob> pendingTranscriptions(String actor) throws SQLException {
        return query("SELECT * FROM transcription_jobs WHERE actor=? AND completed_at IS NULL ORDER BY ready_at,job_id",
            OrderStore::transcriptionRow, actor);
    }
    List<TranscriptionJob> readyTranscriptions(String actor) throws SQLException {
        return query("SELECT * FROM transcription_jobs WHERE actor=? AND completed_at IS NOT NULL AND claimed_at IS NULL ORDER BY completed_at,job_id",
            OrderStore::transcriptionRow, actor);
    }
    private static JournalEntry journalRow(ResultSet r) throws SQLException {
        return new JournalEntry(r.getLong("id"), r.getString("idempotency_key"), r.getString("pool"), r.getString("actor"),
            JournalKind.valueOf(r.getString("kind")), r.getLong("ref_id"), r.getString("item"),
            r.getLong("delta"), r.getString("reason"), r.getLong("utc"));
    }
    List<JournalEntry> journalEntries(String pool, JournalKind kind) throws SQLException {
        if (kind == null) return query("SELECT * FROM economy_journal WHERE pool=? ORDER BY id", OrderStore::journalRow, pool);
        return query("SELECT * FROM economy_journal WHERE pool=? AND kind=? ORDER BY id", OrderStore::journalRow, pool, kind.name());
    }
    /** Newest first; an empty pool means every settlement. */
    List<JournalEntry> latestJournal(String pool, int limit) throws SQLException {
        return query("SELECT * FROM economy_journal WHERE ?='' OR pool=? ORDER BY id DESC LIMIT ?", OrderStore::journalRow, pool, pool, limit);
    }
    long journalAbsTotal(String pool, JournalKind kind) throws SQLException {
        return number("SELECT coalesce(sum(abs(delta)),0) FROM economy_journal WHERE pool=? AND kind=?",
            pool, kind.name());
    }
    long reconcileClosedOrders() throws SQLException {
        return number("""
            SELECT count(*) FROM orders o
            LEFT JOIN personal p ON p.order_id=o.id
            WHERE o.state IN ('COMPLETED','EXPIRED','CANCELLED') AND coalesce(p.special,0)=0
              AND coalesce((SELECT sum(n) FROM payouts WHERE order_id=o.id), 0) <> (o.amount * o.done) / o.goal
            """);
    }
    JournalSummary journalSummary(String pool) throws SQLException {
        long active = number("SELECT count(*) FROM transcription_jobs WHERE pool=? AND completed_at IS NULL", pool);
        long ready = number("SELECT count(*) FROM transcription_jobs WHERE pool=? AND completed_at IS NOT NULL AND claimed_at IS NULL", pool);
        long claimed = number("SELECT count(*) FROM transcription_jobs WHERE pool=? AND claimed_at IS NOT NULL", pool);
        return new JournalSummary(
            journalAbsTotal(pool, JournalKind.SINK),
            journalAbsTotal(pool, JournalKind.CONSUMPTION),
            journalAbsTotal(pool, JournalKind.WORKSHOP_DEBIT),
            journalAbsTotal(pool, JournalKind.WORKSHOP_CREDIT),
            journalAbsTotal(pool, JournalKind.TRANSCRIPTION_COST),
            journalAbsTotal(pool, JournalKind.PROJECT_CONSUME),
            active, ready, claimed, reconcileClosedOrders());
    }

    record Batch(long id,String pool,String output,int produced,long readyAt) {}
    private static Batch batch(ResultSet r) throws SQLException {
        return new Batch(r.getLong("batch_id"),r.getString("pool"),r.getString("output"),
            r.getInt("produced"),r.getLong("ready_at"));
    }
    Batch pendingBatch(String pool) throws SQLException {
        return query("""
            SELECT * FROM workshop_batches WHERE pool=? AND completed_at IS NULL ORDER BY ready_at LIMIT 1
            """,OrderStore::batch,pool).stream().findFirst().orElse(null);
    }
    long completedBatchCount(String pool) throws SQLException {
        return number("SELECT count(*) FROM workshop_batches WHERE pool=? AND completed_at IS NOT NULL",pool);
    }
    /** Called on the SQLite writer inside the rotation transaction. Only free stock can be consumed. */
    void startBatch(String pool,OrderRotation.Recipe recipe,long seconds) throws SQLException {
        startBatch(pool,recipe,seconds,Map.of());
    }
    void startBatch(String pool,OrderRotation.Recipe recipe,long seconds,Map<String,Integer> extraInputs) throws SQLException {
        long started=now();
        int inserted=update("""
            INSERT INTO workshop_batches(pool,recipe,input,consumed,output,produced,started_at,ready_at)
            SELECT ?,?,?,?,?,?,?,? WHERE NOT EXISTS
              (SELECT 1 FROM workshop_batches WHERE pool=? AND completed_at IS NULL)
            """,pool,recipe.id(),recipe.input(),recipe.consumed(),recipe.output(),recipe.produced(),
                started,Math.addExact(started,seconds),pool);
        if (inserted==1) {
            long batchId=number("SELECT last_insert_rowid()");
            debit(fund(pool),recipe.input(),recipe.consumed());
            appendJournal("wb:debit:"+batchId,pool,"",JournalKind.WORKSHOP_DEBIT,batchId,recipe.input(),-recipe.consumed(),recipe.id());
            for (var input:extraInputs.entrySet()) {
                debit(fund(pool),input.getKey(),input.getValue());
                appendJournal("wb:debit:"+batchId+":"+input.getKey(),pool,"",JournalKind.WORKSHOP_DEBIT,batchId,
                    input.getKey(),-input.getValue(),recipe.id());
            }
            update("""
                INSERT OR IGNORE INTO workshop_notices(batch_id,actor)
                SELECT ?,actor FROM workshop_contributors WHERE pool=? AND item=?
                """,batchId,pool,recipe.input());
            if (quantity(fund(pool),recipe.input())<recipe.consumed()) {
                update("DELETE FROM workshop_contributors WHERE pool=? AND item=?",pool,recipe.input());
            }
        }
    }
    /** Settle even empty or disabled pools. The recipe and deadline were fixed at debit time. */
    void finishBatches() throws SQLException {
        long time=now();
        // As with paid jobs, a start in the future was written by a wrong system clock.
        var due=query("""
            SELECT * FROM workshop_batches WHERE completed_at IS NULL AND (ready_at<=? OR started_at>?) ORDER BY ready_at,batch_id
            """,OrderStore::batch,time,time);
        for (var batch:due) {
            if (update("UPDATE workshop_batches SET completed_at=max(?,ready_at) WHERE batch_id=? AND completed_at IS NULL",
                    time,batch.id())==1) {
                credit(fund(batch.pool()),batch.output(),batch.produced());
                appendJournal("wb:credit:"+batch.id(),batch.pool(),"",JournalKind.WORKSHOP_CREDIT,batch.id(),batch.output(),batch.produced(),"workshop_complete");
            }
        }
    }
    /** Moves everything recorded under an old settlement ID to its current one; does nothing the second time. */
    void adoptPool(String old,String pool) throws SQLException {
        if (old.equals(pool) || number("SELECT count(*) FROM settlement_funds WHERE pool=?",old)==0) return;
        registerSettlement(pool);
        stir(pool);
        poolsChanged=true;
        for (var row:wallet(fund(old))) credit(fund(pool),row.item(),row.quantity());
        update("DELETE FROM balance WHERE owner=?",fund(old));
        update("UPDATE orders SET pool=? WHERE pool=?",pool,old);
        update("UPDATE trade_routes SET source=? WHERE source=?",pool,old);
        update("INSERT OR IGNORE INTO village_forges SELECT ? FROM village_forges WHERE pool=?",pool,old);
        update("DELETE FROM village_forges WHERE pool=?",old);
        update("UPDATE ledger SET settlement_id=? WHERE settlement_id=?",pool,old);
        update("UPDATE rotating_orders SET pool=? WHERE pool=?",pool,old);
        update("UPDATE personal SET pool=? WHERE pool=?",pool,old);
        update("INSERT OR IGNORE INTO trust_pauses SELECT ?,actor,until FROM trust_pauses WHERE pool=?",pool,old);
        update("DELETE FROM trust_pauses WHERE pool=?",old);
        update("UPDATE workshop_batches SET pool=? WHERE pool=?",pool,old);
        update("UPDATE transcription_jobs SET pool=? WHERE pool=?",pool,old);
        update("UPDATE economy_journal SET pool=? WHERE pool=?",pool,old);
        update("UPDATE service_jobs SET pool=? WHERE pool=?",pool,old);
        update("INSERT OR IGNORE INTO lighting_places SELECT ?,world,x,y,z FROM lighting_places WHERE pool=?",pool,old);
        update("DELETE FROM lighting_places WHERE pool=?",old);
        update("UPDATE settlement_samples SET pool=? WHERE pool=?",pool,old);
        update("INSERT OR IGNORE INTO workshop_contributors SELECT ?,item,actor FROM workshop_contributors WHERE pool=?",pool,old);
        update("DELETE FROM workshop_contributors WHERE pool=?",old);
        update("INSERT OR IGNORE INTO village_starter_grants SELECT ? FROM village_starter_grants WHERE pool=?",pool,old);
        update("DELETE FROM village_starter_grants WHERE pool=?",old);
        update("INSERT OR IGNORE INTO village_names(pool,name,generated_at) SELECT ?,name,generated_at FROM village_names WHERE pool=?",pool,old);
        update("DELETE FROM village_names WHERE pool=?",old);
        update("INSERT OR IGNORE INTO village_bells(pool,world,x,y,z,updated_at) SELECT ?,world,x,y,z,updated_at FROM village_bells WHERE pool=?",pool,old);
        update("DELETE FROM village_bells WHERE pool=?",old);
        update("INSERT OR IGNORE INTO village_biomes(pool,biome_key,updated_at) SELECT ?,biome_key,updated_at FROM village_biomes WHERE pool=?",pool,old);
        update("DELETE FROM village_biomes WHERE pool=?",old);
        update("DELETE FROM village_income WHERE pool=?",old);
        update("UPDATE consumption SET pool=? WHERE pool=?",pool,old);
        update("DELETE FROM village_upkeep WHERE pool=?",old);
        update("UPDATE playtest_visits SET pool=? WHERE pool=?",pool,old);
        update("INSERT OR IGNORE INTO village_trade SELECT ?,profile FROM village_trade WHERE pool=?",pool,old);
        update("DELETE FROM village_trade WHERE pool=?",old);
        update("INSERT OR IGNORE INTO village_raid SELECT ?,until FROM village_raid WHERE pool=?",pool,old);
        update("DELETE FROM village_raid WHERE pool=?",old);
        adoptProjects(old,pool);
        update("INSERT OR IGNORE INTO project_priority SELECT ?,kind FROM project_priority WHERE pool=?",pool,old);
        update("DELETE FROM project_priority WHERE pool=?",old);
        update("DELETE FROM service_states WHERE pool=?",old);
        update("DELETE FROM service_news WHERE pool=?",old);
        update("INSERT OR IGNORE INTO village_watch(pool,sponsor,paid_until) SELECT ?,sponsor,paid_until FROM village_watch WHERE pool=?",pool,old);
        update("DELETE FROM village_watch WHERE pool=?",old);
        update("INSERT OR IGNORE INTO watch_donors SELECT ?,actor,utc FROM watch_donors WHERE pool=?",pool,old);
        update("DELETE FROM watch_donors WHERE pool=?",old);
        update("INSERT OR IGNORE INTO watch_news SELECT actor,?,event FROM watch_news WHERE pool=?",pool,old);
        update("DELETE FROM watch_news WHERE pool=?",old);
        update("UPDATE job_contracts SET pool=? WHERE pool=?",pool,old);
        update("DELETE FROM settlement_funds WHERE pool=?",old);
    }
    boolean grantVillageStock(String pool,Map<String,Integer> starter) throws SQLException {
        if (starter.isEmpty() || update("INSERT OR IGNORE INTO village_starter_grants VALUES(?)",pool)==0) return false;
        for (var entry:starter.entrySet()) seed(pool,entry.getKey(),entry.getValue());
        return true;
    }
    boolean isSettlement(String pool) throws SQLException {
        return number("SELECT count(*) FROM settlement_funds WHERE pool=?",pool)>0;
    }
    List<String> settlements() throws SQLException {
        return query("SELECT pool FROM settlement_funds ORDER BY pool",r -> r.getString(1));
    }
    record PoolSummary(String pool, boolean settlement, long openOrders, long openPersonal, List<Balance> stock) {}
    List<String> poolIds(String sharedPool) throws SQLException {
        return query("""
            SELECT pool FROM settlement_funds
            UNION SELECT pool FROM orders
            UNION SELECT substr(owner,6) FROM balance WHERE owner LIKE 'fund/%' AND n>0
            UNION SELECT ? WHERE coalesce(?, '')<>''
            ORDER BY 1
            """, r -> r.getString(1), sharedPool, sharedPool);
    }
    List<PoolSummary> poolSummaries(String sharedPool) throws SQLException {
        var settled = new HashSet<>(settlements());
        var result = new ArrayList<PoolSummary>();
        long t = now();
        for (var id : poolIds(sharedPool)) {
            long open = number("SELECT count(*) FROM orders WHERE state='OPEN' AND ends>? AND pool=? AND id NOT IN (SELECT order_id FROM personal)", t, id);
            long own = number("SELECT count(*) FROM orders WHERE state='OPEN' AND ends>? AND pool=? AND id IN (SELECT order_id FROM personal)", t, id);
            result.add(new PoolSummary(id, settled.contains(id), open, own, wallet(fund(id))));
        }
        return result;
    }
    List<Order> openOrdersInPool(String pool) throws SQLException {
        return query("SELECT * FROM orders WHERE state='OPEN' AND ends>? AND pool=? ORDER BY id", this::row, now(), pool);
    }
    /** Missed periods do not pile up; a pool seen for the first time, or dated by a wrong clock, starts its first period now. */
    void income(String pool,OrderRotation.Income income) throws SQLException {
        var last=query("SELECT last FROM village_income WHERE pool=?",r -> r.getLong(1),pool);
        long age=last.isEmpty() ? -1 : now()-last.getFirst();
        if (age>=0 && age<income.periodSeconds()) return;
        if (age>=0) for (var entry:income.items().entrySet()) {
            var stock=entry.getValue();
            long room=stock.cap()-quantity(fund(pool),entry.getKey());
            if (room>0) credit(fund(pool),entry.getKey(),Math.min(room,stock.amount()));
        }
        update("INSERT INTO village_income VALUES(?,?) ON CONFLICT(pool) DO UPDATE SET last=excluded.last",pool,
            age<0 ? now() : periodStart(last.getFirst(),age,income.periodSeconds()));
    }
    /**
     * A period that ended a little earlier than somebody looked, as in a resting settlement, keeps its hour, or the
     * delays would add up. After a longer stop the next period starts now, so that two do not end in a row.
     */
    private long periodStart(long last,long age,long period) { return age<period+period/4 ? last+period : now(); }
    /**
     * True once per period. Like income, missed periods do not pile up. The first sight only starts the clock, and so
     * does a time from the future, left by a wrong system clock.
     */
    boolean upkeepDue(String pool,long periodSeconds) throws SQLException {
        long last=lastUpkeep(pool), age=now()-last;
        if (last!=0 && age>=0 && age<periodSeconds) return false;
        boolean due=last!=0 && age>=0;
        update("INSERT INTO village_upkeep VALUES(?,?) ON CONFLICT(pool) DO UPDATE SET last=excluded.last",pool,
            due ? periodStart(last,age,periodSeconds) : now());
        return due;
    }
    /** 0 for a settlement whose clock has not started. */
    long lastUpkeep(String pool) throws SQLException {
        return number("SELECT coalesce(max(last),0) FROM village_upkeep WHERE pool=?",pool);
    }
    /** Called inside the rotation transaction. Takes free stock only: reserved rewards have already left the fund. */
    void consume(String pool,Map<String,Integer> needs) throws SQLException {
        for (var need:needs.entrySet()) {
            debit(fund(pool),need.getKey(),need.getValue());
            update("INSERT INTO consumption(pool,item,n,utc) VALUES(?,?,?,?)",pool,need.getKey(),need.getValue(),now());
            appendJournal(null,pool,"",JournalKind.CONSUMPTION,0,need.getKey(),-need.getValue(),"village_upkeep");
        }
    }
    /** What the settlement used up on itself during the last day. */
    List<Balance> consumed(String pool) throws SQLException {
        return query("SELECT item,sum(n) FROM consumption WHERE pool=? AND utc>? AND utc<=? GROUP BY item ORDER BY item",
            r -> new Balance(r.getString(1),r.getLong(2)),pool,now()-86400,now());
    }

    record CatalogEntry(Book book,String discoverer,int copiesLeft) {}
    private static CatalogEntry entry(ResultSet r) throws SQLException {
        return new CatalogEntry(new Book(r.getString("enchantment_key"),r.getInt("level")),r.getString("discoverer"),r.getInt("copies_left"));
    }
    List<CatalogEntry> catalog(String pool) throws SQLException {
        return query("SELECT * FROM settlement_catalog WHERE pool=? ORDER BY copies_left=0,enchantment_key,level",OrderStore::entry,pool);
    }
    CatalogEntry catalogEntry(String pool,Book book) throws SQLException {
        return query("SELECT * FROM settlement_catalog WHERE pool=? AND enchantment_key=? AND level=?",OrderStore::entry,
            pool,book.enchantment(),book.level()).stream().findFirst().orElse(null);
    }
    long booksInUse(String pool) throws SQLException {
        return number("SELECT count(*) FROM settlement_catalog WHERE pool=? AND copies_left>0",pool);
    }
    /** The book with copies left that nobody has ordered or brought for the longest time, at least this long. A date from a clock once set ahead does not count. */
    Book idleBook(String pool,long seconds) throws SQLException {
        return query("""
            SELECT * FROM (SELECT c.*,max(
                    coalesce((SELECT max(s.utc) FROM settlement_samples s WHERE s.pool=c.pool
                        AND s.enchantment_key=c.enchantment_key AND s.level=c.level AND s.utc<=?),0),
                    coalesce((SELECT max(j.started_at) FROM transcription_jobs j WHERE j.pool=c.pool
                        AND j.enchantment_key=c.enchantment_key AND j.level=c.level AND j.started_at<=?),0)) AS last_used
                FROM settlement_catalog c WHERE c.pool=? AND c.copies_left>0)
            WHERE last_used<=? ORDER BY last_used,enchantment_key,level LIMIT 1
            """,r->entry(r).book(),now(),now(),pool,now()-seconds).stream().findFirst().orElse(null);
    }
    /** Gives up the copies nobody ordered; those already paid for are still made. */
    void withdraw(String pool,Book book) throws SQLException {
        update("""
            UPDATE settlement_samples SET withdrawn=withdrawn+(SELECT copies_left FROM settlement_catalog c
                WHERE c.pool=settlement_samples.pool AND c.enchantment_key=settlement_samples.enchantment_key AND c.level=settlement_samples.level)
            WHERE sample_id=(SELECT max(sample_id) FROM settlement_samples WHERE pool=? AND enchantment_key=? AND level=?)
            """,pool,book.enchantment(),book.level());
    }
    /** seconds above 0 also makes a copy for the player who brought the sample. */
    void addSample(String pool,String actor,String name,Book book,int copies,int reputation,
                   Map<String,Integer> materials,long seconds) throws SQLException {
        long before=reputation(pool,actor);
        var used=new TreeMap<>(materials);
        used.put(book.key(),1);
        Long job=null;
        if (seconds>0) job=startTranscription(null,pool,actor,book.enchantment(),book.level(),used,Services.EMERALD,0,seconds).id();
        else for (var part:used.entrySet()) {
            debit(actor,part.getKey(),part.getValue());
            appendJournal(null,pool,actor,JournalKind.TRANSCRIPTION_COST,0,part.getKey(),-part.getValue(),
                "sample:"+book.enchantment()+"#"+book.level());
        }
        update("INSERT INTO settlement_samples(pool,enchantment_key,level,actor,actor_name,copies,reputation,job_id,utc) VALUES(?,?,?,?,?,?,?,?,?)",
            pool,book.enchantment(),book.level(),actor,name,copies,reputation,job,now());
        rankGifts(actor,before,reputation(pool,actor));
    }
    int copiesToday(String pool,String actor) throws SQLException {
        return (int)number("""
            SELECT count(*) FROM transcription_jobs j WHERE pool=? AND actor=? AND started_at>? AND started_at<=?
                AND NOT EXISTS (SELECT 1 FROM settlement_samples s WHERE s.job_id=j.job_id)
            """,pool,actor,now()-86400,now());
    }

    void checkMerchantOrder(String pool,MerchantOrder quote) throws SQLException {
        checkMerchantOrder(pool,quote,MerchantOrder.DEFAULT);
    }

    void checkMerchantOrder(String pool,MerchantOrder quote,MerchantOrder.Rules rules) throws SQLException {
        require(rules.deferred(),"Відкладені угоди вимкнено в налаштуваннях.");
        require(isSettlement(pool),"Відкладена угода доступна лише в розпізнаному селі.");
        long now=now();
        require(number("SELECT count(*) FROM service_jobs WHERE service=? AND started_at>? AND started_at<=?",
            quote.offer(),now-rules.windowSeconds(),now)<rules.stock(),
            "Запас відкладених угод вичерпано. Звернись до торговця або повернися пізніше.");
    }

    long startMerchantOrder(String pool,String actor,MerchantOrder quote) throws SQLException {
        return startMerchantOrder(pool,actor,quote,MerchantOrder.DEFAULT);
    }

    long startMerchantOrder(String pool,String actor,MerchantOrder quote,MerchantOrder.Rules rules) throws SQLException {
        checkMerchantOrder(pool,quote,rules);
        long started=now();
        update("INSERT INTO service_jobs(pool,actor,service,output,n,started_at,ready_at) VALUES(?,?,?,?,?,?,?)",
            pool,actor,quote.offer(),quote.output(),quote.amount(),started,Math.addExact(started,rules.waitSeconds()));
        long id=number("SELECT last_insert_rowid()");
        for (var part:quote.price().entrySet()) {
            debit(actor,part.getKey(),part.getValue());
            appendJournal("mt:sink:"+id+":"+part.getKey(),pool,actor,JournalKind.SINK,id,
                part.getKey(),-part.getValue(),"merchant_order");
        }
        return id;
    }

    Map<String,Integer> merchantBoardUsed(UUID villagerId,long windowSeconds) throws SQLException {
        long now=now();
        String prefix=MerchantOrder.villagerPrefix(villagerId);
        // '/' is ASCII 47, '0' is ASCII 48, so [prefix, end) matches exactly this villager's keys.
        String end=prefix.substring(0,prefix.length()-1)+"0";
        var used=new HashMap<String,Integer>();
        for (var row:query("""
                SELECT service,count(*) FROM service_jobs
                WHERE service>=? AND service<? AND started_at>? AND started_at<=?
                GROUP BY service
                """,r->Map.entry(r.getString(1),r.getInt(2)),prefix,end,now-windowSeconds,now)) {
            used.put(row.getKey(),row.getValue());
        }
        return used;
    }

    /** Takes the whole price and fixes the terms at once: materials from the fund, emeralds from the player. */
    long startService(String pool,String actor,Services.Good good) throws SQLException {
        long started=now();
        update("INSERT INTO service_jobs(pool,actor,service,output,n,started_at,ready_at) VALUES(?,?,?,?,?,?,?)",
            pool,actor,good.id(),good.output(),good.amount(),started,Math.addExact(started,good.seconds()));
        long id=number("SELECT last_insert_rowid()");
        for (var part:good.stock().entrySet()) {
            debit(fund(pool),part.getKey(),part.getValue());
            appendJournal("sv:debit:"+id+":"+part.getKey(),pool,"",JournalKind.SERVICE_DEBIT,id,part.getKey(),-part.getValue(),good.id());
        }
        if (good.emeralds()>0) {
            debit(actor,Services.EMERALD,good.emeralds());
            appendJournal("sv:sink:"+id,pool,actor,JournalKind.SINK,id,Services.EMERALD,-good.emeralds(),"service_fee:"+good.id());
        }
        return id;
    }

    /** Seconds until this player may order the same service here again. */
    long serviceWait(String pool,String actor,String service,long every) throws SQLException {
        if (every<=0) return 0;
        long last=number("SELECT coalesce(max(started_at),0) FROM service_jobs WHERE pool=? AND actor=? AND service=?",pool,actor,service);
        return last==0?0:Math.max(0,last+every-now());
    }

    record WatchDuty(String pool,String sponsor,long until) {}
    record WatchNews(String pool,Services.Watch.Event event) {}

    private static WatchDuty watchDuty(ResultSet row) throws SQLException {
        return new WatchDuty(row.getString(1),row.getString(2),row.getLong(3));
    }

    WatchDuty watchDuty(String pool) throws SQLException {
        return query("SELECT pool,sponsor,paid_until FROM village_watch WHERE pool=?",OrderStore::watchDuty,pool)
            .stream().findFirst().orElse(null);
    }

    Map<String,Long> activeWatch() throws SQLException {
        var active=new HashMap<String,Long>();
        for (var duty:query("SELECT pool,sponsor,paid_until FROM village_watch WHERE paid_until>?",OrderStore::watchDuty,now()))
            active.put(duty.pool(),duty.until());
        return Map.copyOf(active);
    }

    void checkWatchHire(String pool,Services.Watch guard) throws SQLException {
        require(villageTrade(pool)!=null,"Найняти варту можна лише в розпізнаному селі.");
        require(watchDuty(pool)==null,"У села вже є договір із вартою.");
        require(quantity(fund(pool),Services.Watch.FOOD)>=guard.bread(),"Спершу поповни запас хліба в коморі.");
    }

    void hireWatch(String pool,String actor,Services.Watch guard,long audience) throws SQLException {
        checkWatchHire(pool,guard);
        recordSink(null,pool,actor,Services.EMERALD,guard.emeralds(),"watch_hire");
        update("INSERT INTO village_watch(pool,sponsor,paid_until) VALUES(?,?,?)",pool,actor,now()+guard.seconds());
        supplyWatch(pool,guard);
        tellWatch(pool,actor,Services.Watch.Event.STARTED,audience);
    }

    /** Pays at most the new shift, even if several periods passed while the server was down. */
    void upkeepWatch(Services.Watch guard,long audience) throws SQLException {
        upkeepWatch(guard,audience,Project.NONE);
    }

    void upkeepWatch(Services.Watch guard,long audience,Project project) throws SQLException {
        long time=now();
        for (var duty:query("""
            SELECT w.pool,w.sponsor,w.paid_until
            FROM village_watch w LEFT JOIN balance b ON b.owner='fund/'||w.pool AND b.item=?
            WHERE w.paid_until<=? AND (w.paid_until>0 OR b.n>=1)
            """,OrderStore::watchDuty,Services.Watch.FOOD,time)) {
            int cost=watchBreadCost(duty.pool(),guard,project);
            if (duty.until()==0 && quantity(fund(duty.pool()),Services.Watch.FOOD)<cost) continue;
            boolean supplied=quantity(fund(duty.pool()),Services.Watch.FOOD)>=cost;
            if (supplied) supplyWatch(duty.pool(),cost);
            update("UPDATE village_watch SET paid_until=? WHERE pool=?",supplied?time+guard.seconds():0,duty.pool());
            var event=!supplied?Services.Watch.Event.PAUSED
                :duty.until()==0?Services.Watch.Event.RESUMED:Services.Watch.Event.SUPPLIED;
            tellWatch(duty.pool(),duty.sponsor(),event,audience);
        }
    }

    int watchBreadCost(String pool,Services.Watch guard,Project project) throws SQLException {
        int base=guard.bread();
        if (project==null || base<=1) return base;
        int discount=0;
        for (String kind:project.allKinds()) {
            var plan=project.of(kind);
            if (plan==null || plan.watchBreadDiscountPercent()<=0) continue;
            if (hasCompletedProject(pool,kind)) discount+=plan.watchBreadDiscountPercent();
        }
        discount=Math.clamp(discount,0,80);
        return discount==0?base:Math.max(1,(int)Math.round(base*(100-discount)/100.0));
    }

    private void supplyWatch(String pool,Services.Watch guard) throws SQLException {
        supplyWatch(pool,guard.bread());
    }

    private void supplyWatch(String pool,int bread) throws SQLException {
        debit(fund(pool),Services.Watch.FOOD,bread);
        appendJournal(null,pool,"",JournalKind.CONSUMPTION,0,Services.Watch.FOOD,-bread,"watch_shift");
    }

    private void tellWatch(String pool,String sponsor,Services.Watch.Event event,long audience) throws SQLException {
        // An offline player sees the latest state instead of a backlog of outdated shifts.
        update("""
            INSERT OR REPLACE INTO watch_news(actor,pool,event)
            SELECT audience.actor,?,? FROM (
                SELECT ? AS actor UNION SELECT actor FROM ledger WHERE settlement_id=? AND utc>?
                UNION SELECT actor FROM watch_donors WHERE pool=? AND utc>?
            ) audience
            WHERE ?<>'SUPPLIED' OR NOT EXISTS (
                SELECT 1 FROM watch_news n WHERE n.actor=audience.actor AND n.pool=? AND n.event IN ('STARTED','RESUMED')
            )
            """,pool,event.name(),sponsor,pool,now()-audience,pool,now()-audience,event.name(),pool);
    }

    boolean hasWatchNews(String actor) throws SQLException {
        return number("SELECT EXISTS(SELECT 1 FROM watch_news WHERE actor=?)",actor)!=0;
    }

    List<WatchNews> takeWatchNews(String actor) throws SQLException {
        var news=query("SELECT pool,event FROM watch_news WHERE actor=? ORDER BY pool",
            row->new WatchNews(row.getString(1),Services.Watch.Event.valueOf(row.getString(2))),actor);
        if (!news.isEmpty()) update("DELETE FROM watch_news WHERE actor=?",actor);
        return news;
    }
    void checkContract(String pool,String profession) throws SQLException {
        require(Services.Contract.knows(profession),"Такої професії в селі немає.");
        require(villageTrade(pool)!=null,"Контракт укладають лише в розпізнаному селі.");
    }
    /** The number of a contract this player has paid for but no villager has taken, or 0. */
    long openContract(String pool,String actor) throws SQLException {
        return number("SELECT coalesce(min(contract_id),0) FROM job_contracts WHERE pool=? AND actor=? AND hired_at IS NULL",pool,actor);
    }
    /** An open contract is used up first, for any profession; only a new one costs emeralds. */
    long signContract(String pool,String actor,String profession,Services.Contract rules) throws SQLException {
        checkContract(pool,profession);
        long id=openContract(pool,actor);
        if (id>0) {
            update("UPDATE job_contracts SET profession=? WHERE contract_id=?",profession,id);
            return id;
        }
        update("INSERT INTO job_contracts(pool,actor,profession,signed_at) VALUES(?,?,?,?)",pool,actor,profession,now());
        id=number("SELECT last_insert_rowid()");
        recordSink("jc:sink:"+id,pool,actor,Services.EMERALD,rules.emeralds(),"job_contract:"+profession);
        return id;
    }
    void fulfilContract(long id) throws SQLException {
        update("UPDATE job_contracts SET hired_at=? WHERE contract_id=? AND hired_at IS NULL",now(),id);
    }
    /** Longer than the server takes to save every chunk on its own. */
    static final long SAVED_AFTER=15*60;
    /** stopping: the server saves the whole world right after this. */
    void keepContracts(boolean stopping) throws SQLException {
        update("UPDATE job_contracts SET kept=1 WHERE kept=0 AND hired_at<=?",stopping ? Long.MAX_VALUE : now()-SAVED_AFTER);
    }
    /** After a crash the villager may have forgotten the job, so the contract waits for the player again. */
    void reopenContracts() throws SQLException { update("UPDATE job_contracts SET hired_at=NULL WHERE kept=0 AND hired_at IS NOT NULL"); }
    /** The same rules as for {@link #finishTranscriptions()}. */
    void finishServices() throws SQLException {
        update("UPDATE service_jobs SET completed_at=max(?,ready_at) WHERE completed_at IS NULL AND (ready_at<=? OR started_at>?)",
            now(),now(),now());
    }
    /** This player's unfinished work here: the key of the book or the id of the service, and when it will be ready. */
    Map<String,Long> pendingWork(String pool,String actor) throws SQLException {
        var result=new HashMap<String,Long>();
        for (var job:pendingTranscriptions(actor))
            if (job.pool().equals(pool)) result.put(new Book(job.enchantmentKey(),job.level()).key(),job.readyAt());
        for (var job:query("SELECT service,ready_at FROM service_jobs WHERE pool=? AND actor=? AND completed_at IS NULL",
            r->Map.entry(r.getString(1),r.getLong(2)),pool,actor)) result.put(job.getKey(),job.getValue());
        return result;
    }
    boolean hasFinishedWork(String actor) throws SQLException {
        return number("""
            SELECT EXISTS(SELECT 1 FROM transcription_jobs WHERE actor=? AND claimed_at IS NULL AND completed_at IS NOT NULL)
                OR EXISTS(SELECT 1 FROM service_jobs WHERE actor=? AND claimed_at IS NULL AND completed_at IS NOT NULL)
            """,actor,actor)!=0;
    }
    /** book: a transcription rather than a service. */
    record Finished(long id,String pool,boolean book,String item,int n) {}
    /** Puts everything that is ready on the account and returns each job once. */
    List<Finished> claimFinishedWork(String actor) throws SQLException {
        var result=new ArrayList<Finished>();
        for (var ready:readyTranscriptions(actor)) {
            var job=claimTranscription(ready.id(),actor);
            result.add(new Finished(job.id(),job.pool(),true,new Book(job.enchantmentKey(),job.level(),true).key(),1));
        }
        for (var job:query("SELECT * FROM service_jobs WHERE actor=? AND completed_at IS NOT NULL AND claimed_at IS NULL ORDER BY job_id",
            r->new Finished(r.getLong("job_id"),r.getString("pool"),false,r.getString("output"),r.getInt("n")),actor)) {
            update("UPDATE service_jobs SET claimed_at=max(?,completed_at) WHERE job_id=?",now(),job.id());
            credit(actor,job.item(),job.n());
            appendJournal("sv:credit:"+job.id(),job.pool(),actor,JournalKind.SERVICE_CREDIT,job.id(),job.item(),job.n(),"service_complete");
            result.add(job);
        }
        return result;
    }

    /** since: when it began to work or stopped. told: the last change players were told about. launched: it has worked before. */
    record ServiceState(String lacking,String why,long since,boolean told,boolean launched) {
        boolean works() { return lacking.isEmpty(); }
    }
    Map<String,ServiceState> serviceStates(String pool) throws SQLException {
        var result=new HashMap<String,ServiceState>();
        for (var row:query("SELECT * FROM service_states WHERE pool=?",r->Map.entry(r.getString("service"),new ServiceState(
            r.getString("lacking"),r.getString("why"),r.getLong("since"),r.getBoolean("told"),r.getBoolean("launched"))),pool))
            result.put(row.getKey(),row.getValue());
        return result;
    }
    /** Settlements where a service has stopped or gone on and nobody has been told yet. */
    Set<String> unsettledServices() throws SQLException {
        return new HashSet<>(query("SELECT DISTINCT pool FROM service_states WHERE (lacking='')<>told",r->r.getString(1)));
    }
    /** Whether players know this service from earlier. A book is in the catalog only because copies of it were made. */
    boolean serviceKnown(String pool,String service) throws SQLException {
        return Book.is(service) || number("SELECT EXISTS(SELECT 1 FROM service_jobs WHERE pool=? AND service=?)",pool,service)!=0;
    }
    void saveService(String pool,String service,ServiceState state) throws SQLException {
        update("INSERT OR REPLACE INTO service_states VALUES(?,?,?,?,?,?,?)",pool,service,state.lacking(),state.why(),state.since(),
            state.told() ? 1 : 0,state.launched() ? 1 : 0);
    }
    void forgetService(String pool,String service) throws SQLException {
        update("DELETE FROM service_states WHERE pool=? AND service=?",pool,service);
        update("DELETE FROM service_news WHERE pool=? AND service=?",pool,service);
    }
    /**
     * A pause concerns those who worked for this settlement or used the service lately. That it goes on again concerns
     * only those who heard of the pause; the very first start concerns everybody again.
     */
    void tellService(String pool,String service,boolean works,boolean first,long seconds) throws SQLException {
        if (works) update("DELETE FROM service_news WHERE pool=? AND service=? AND knows=1",pool,service);
        if (works && !first) return;
        long from=now()-seconds;
        if (Book.is(service)) {
            var book=Book.parse(service);
            update("""
                INSERT OR IGNORE INTO service_news SELECT DISTINCT actor,?,?,? FROM (
                    SELECT actor FROM transcription_jobs WHERE pool=? AND enchantment_key=? AND level=? AND started_at>?
                    UNION SELECT actor FROM settlement_samples WHERE pool=? AND enchantment_key=? AND level=? AND utc>?)
                """,pool,service,works ? 0 : 1,pool,book.enchantment(),book.level(),from,pool,book.enchantment(),book.level(),from);
        } else update("""
            INSERT OR IGNORE INTO service_news SELECT DISTINCT actor,?,?,? FROM (
                SELECT actor FROM ledger WHERE settlement_id=? AND utc>?
                UNION SELECT actor FROM service_jobs WHERE pool=? AND service=? AND started_at>?)
            """,pool,service,works ? 0 : 1,pool,from,pool,service,from);
    }
    private static final String WANTED="""
        EXISTS(SELECT 1 FROM orders o WHERE o.pool=%s AND o.target=%s AND o.kind='SUPPLY' AND o.state='OPEN' AND o.ends>?
            AND NOT EXISTS(SELECT 1 FROM personal p WHERE p.order_id=o.id)
            AND NOT EXISTS(SELECT 1 FROM project_orders p WHERE p.order_id=o.id))
        """;
    /** Whether an order open to everybody would bring this item into the settlement's own stock. */
    boolean wanted(String pool,String item) throws SQLException {
        return number("SELECT "+WANTED.formatted("?","?"),pool,item,now())!=0;
    }
    /** lacking is "" when the service works. wanted: an order on the board would help. */
    record ServiceNews(String pool,String service,String lacking,String why,boolean wanted) {
        boolean works() { return lacking.isEmpty(); }
    }
    /** A change that has not settled yet would make the message false, so it waits. */
    private static final String SERVICE_NEWS="""
         FROM service_news n JOIN service_states s ON s.pool=n.pool AND s.service=n.service
        WHERE n.actor=? AND n.knows<>s.told AND (s.lacking='')=s.told
        """;
    boolean hasServiceNews(String actor) throws SQLException {
        return number("SELECT EXISTS(SELECT 1"+SERVICE_NEWS+")",actor)!=0;
    }
    List<String> newsPools(String actor) throws SQLException {
        return query("SELECT DISTINCT n.pool"+SERVICE_NEWS,r->r.getString(1),actor);
    }
    /** What has changed since this player last heard, each change once. */
    List<ServiceNews> takeServiceNews(String actor) throws SQLException {
        var rows=query("SELECT s.pool,s.service,s.lacking,s.why,"+WANTED.formatted("s.pool","s.lacking")+SERVICE_NEWS
            +" ORDER BY s.pool,s.told,s.since,s.service",
            r->new ServiceNews(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBoolean(5)),now(),actor);
        for (var row:rows) {
            if (row.works()) update("DELETE FROM service_news WHERE actor=? AND pool=? AND service=?",actor,row.pool(),row.service());
            else update("UPDATE service_news SET knows=0 WHERE actor=? AND pool=? AND service=?",actor,row.pool(),row.service());
        }
        return rows;
    }

    /** Emeralds destroyed since the given time; an empty pool means every settlement. */
    long burned(String pool,long since) throws SQLException {
        return number("SELECT -coalesce(sum(delta),0) FROM economy_journal WHERE kind='SINK' AND item=? AND utc>? AND (?='' OR pool=?)",
            Services.EMERALD,since,pool,pool);
    }
    /** When the Scriptorium took its first book anywhere, or 0. */
    long firstBook() throws SQLException { return number("SELECT coalesce(min(started_at),0) FROM transcription_jobs"); }
    List<SparkControl.Attempt> sparkAttempts() throws SQLException {
        return List.copyOf(query("SELECT * FROM spark_attempts ORDER BY attempt_id",r->new SparkControl.Attempt(
            r.getLong("started_at"),r.getLong("finished_at"),r.getInt("good"),r.getInt("checks"),r.getString("file"))));
    }
    void saveSparkAttempt(SparkControl.Attempt attempt) throws SQLException {
        update("INSERT INTO spark_attempts(started_at,finished_at,good,checks,file) VALUES(?,?,?,?,?)",
            attempt.startedAt(),attempt.finishedAt(),attempt.good(),attempt.checks(),attempt.file());
    }
    void forgetSparkAttempts() throws SQLException { update("DELETE FROM spark_attempts"); }
    /** Returns true if this database already holds hand-ins or batches, which would skew the comparison. */
    boolean startPlaytest(String variant,Map<String,String> players) throws SQLException {
        boolean used=number("SELECT EXISTS(SELECT 1 FROM ledger) OR EXISTS(SELECT 1 FROM workshop_batches)")!=0;
        update("INSERT INTO playtest_rounds(variant,started_at) VALUES(?,?)",variant,now());
        long id=number("SELECT last_insert_rowid()");
        for (var player:players.entrySet())
            update("INSERT INTO playtest_players VALUES(?,?,?)",id,player.getKey(),player.getValue());
        return used;
    }
    /** Remembers that a tester opened a board during the current round; does nothing for anyone else. */
    void visit(String actor,String pool) throws SQLException {
        update("""
            INSERT INTO playtest_visits(round_id,actor,pool,utc)
            SELECT r.round_id,p.actor,?,? FROM playtest_rounds r JOIN playtest_players p ON p.round_id=r.round_id
            WHERE r.round_id=(SELECT max(round_id) FROM playtest_rounds) AND p.actor=? AND ? BETWEEN r.started_at AND r.started_at+?
            """,pool,now(),actor,now(),Playtest.SECONDS);
    }
    private long since(long from,String sql,Object... args) throws SQLException {
        long utc=number(sql,args);
        return utc==0 ? -1 : utc-from;
    }
    private record PlaytestRow(long id,String variant,long from) {}
    /** The latest round, or null. Only what happened inside its time counts. */
    Playtest playtest() throws SQLException {
        var round=query("SELECT * FROM playtest_rounds ORDER BY round_id DESC LIMIT 1",
            r->new PlaytestRow(r.getLong("round_id"),r.getString("variant"),r.getLong("started_at"))).stream().findFirst().orElse(null);
        return round==null ? null : playtestByRow(round.id,round.variant,round.from);
    }
    /** Every round, oldest first, except those a new start cut short: both would claim the same hand-ins. */
    List<Playtest> playtests() throws SQLException {
        var rows=query("""
            SELECT * FROM playtest_rounds r WHERE NOT EXISTS (SELECT 1 FROM playtest_rounds later
                WHERE later.round_id>r.round_id AND later.started_at<r.started_at+?) ORDER BY round_id
            """,r->new PlaytestRow(r.getLong("round_id"),r.getString("variant"),r.getLong("started_at")),Playtest.SECONDS);
        var result=new ArrayList<Playtest>(rows.size());
        for (var r:rows) result.add(playtestByRow(r.id,r.variant,r.from));
        return result;
    }
    /** Rounds of finished sessions, whose databases the host keeps in this folder: every session starts from a fresh one. */
    static List<Playtest> playtests(Path folder,Clock clock) throws SQLException {
        var result=new ArrayList<Playtest>();
        if (!Files.isDirectory(folder)) return result;
        List<Path> files;
        try (var all=Files.list(folder)) {files=all.filter(file->file.toString().endsWith(".db")).sorted().toList();}
        catch (IOException e) {throw new SQLException("Не вдалося прочитати "+folder,e);}
        for (var file:files) try (var session=new OrderStore(file,clock)) {result.addAll(session.playtests());}
        return result;
    }
    private Playtest playtestByRow(long id,String variant,long from) throws SQLException {
        long to=from+Playtest.SECONDS;
        var testers=new ArrayList<Playtest.Tester>();
        for (var player:query("SELECT actor,name FROM playtest_players WHERE round_id=? ORDER BY rowid",
                r->Map.entry(r.getString(1),r.getString(2)),id)) {
            String actor=player.getKey();
            long board=since(from,"SELECT coalesce(min(utc),0) FROM playtest_visits WHERE round_id=? AND actor=?",id,actor);
            long order=number("SELECT coalesce(min(order_id),0) FROM ledger WHERE id=(SELECT min(id) FROM ledger WHERE actor=? AND utc BETWEEN ? AND ?)",actor,from,to);
            long first=since(from,"SELECT coalesce(min(utc),0) FROM ledger WHERE actor=? AND utc BETWEEN ? AND ?",actor,from,to);
            long closed=since(from,"SELECT coalesce(max(l.utc),0) FROM ledger l JOIN orders o ON o.id=l.order_id WHERE o.id=? AND o.state='COMPLETED'",order);
            if (closed>Playtest.SECONDS) closed=-1;
            // Only the board already served counts: an empty one sends players to other villages.
            long returned=first<0 ? -1 : since(from,"""
                SELECT coalesce(min(utc),0) FROM playtest_visits WHERE round_id=? AND actor=? AND utc>?
                    AND pool=(SELECT pool FROM orders WHERE id=?)
                """,id,actor,from+first,order);
            long next=since(from,"SELECT coalesce(min(utc),0) FROM ledger WHERE actor=? AND order_id<>? AND utc BETWEEN ? AND ?",actor,order,from,to);
            testers.add(new Playtest.Tester(player.getValue(),board,first,closed,returned,next,
                number("""
                    SELECT count(DISTINCT l.item) FROM ledger l JOIN orders o ON o.id=l.order_id
                    WHERE l.actor=? AND l.utc BETWEEN ? AND ? AND o.state='COMPLETED'
                        AND NOT EXISTS (SELECT 1 FROM ledger x WHERE x.order_id=o.id AND x.utc>?)
                    """,actor,from,to,to),
                number("""
                    SELECT count(*) FROM (SELECT pool FROM playtest_visits WHERE round_id=? AND actor=?
                        UNION SELECT settlement_id FROM ledger WHERE actor=? AND utc BETWEEN ? AND ?)
                    """,id,actor,actor,from,to)));
        }
        String pair="""
            WITH pair AS (SELECT * FROM ledger WHERE actor IN (SELECT actor FROM playtest_players WHERE round_id=?)
                AND utc BETWEEN ? AND ?)
            """;
        return new Playtest(id,variant,Math.max(0,now()-from),testers,since(from,pair+"""
            SELECT coalesce(min(l.utc),0) FROM pair l JOIN pair e ON e.settlement_id=l.settlement_id AND e.item<>l.item AND e.id<l.id
            JOIN village_trade t ON t.pool=l.settlement_id AND t.profile='TAIGA'
            """,id,from,to),
            number(pair+"""
                SELECT count(*) FROM workshop_batches WHERE pool IN (SELECT settlement_id FROM pair) AND started_at BETWEEN ? AND ?
                """,id,from,to,from,to),
            since(from,pair+"""
                SELECT coalesce(min(completed_at),0) FROM workshop_batches
                WHERE pool IN (SELECT settlement_id FROM pair) AND started_at>=? AND completed_at<=?
                """,id,from,to,from,to));
    }
    boolean hasStock(String pool) throws SQLException {
        return number("SELECT count(*) FROM balance WHERE owner=? AND n>0",fund(pool))>0;
    }
    record StorageCap(int defaultCap, Map<String, Integer> items) {
        static final StorageCap UNLIMITED = new StorageCap(0, Map.of());
        StorageCap {
            items = items == null ? Map.of() : Map.copyOf(items);
        }
        boolean enabled() { return defaultCap > 0 || !items.isEmpty(); }
        int baseLimit(String item) { return items.getOrDefault(item, defaultCap); }
        int limit(String item, int capacityPercent) {
            int base = baseLimit(item);
            if (base <= 0) return 0;
            return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, (long) base * capacityPercent / 100L));
        }
    }

    void fund(String actor,String pool,String item,int n) throws SQLException {
        fund(actor,pool,item,n,0);
    }
    /**
     * Room for one material. limit 0 means unlimited. taken is what open cards and a running batch may still bring
     * into the fund or give back to it, so that no card can lift the stock over the limit later.
     */
    record Room(int limit,long stock,long taken) {
        long free() { return limit<=0 ? Long.MAX_VALUE : Math.max(0,limit-stock-taken); }
        /** Why nothing or not everything fits. */
        String refusal() {
            String now=stock+"/"+limit;
            if (stock>=limit) return "Склад цього поселення для цього матеріалу вже заповнений ("+now+").";
            if (free()<=0) return "На складі зараз "+now+", а решту місця зайнято відкритими замовленнями ("+taken+").";
            return "У склад вміститься ще щонайбільше "+free()+" (зараз "+now+(taken>0 ? ", під замовлення зайнято "+taken : "")+").";
        }
    }
    Room room(String pool,String item,int limit) throws SQLException {
        long stock=quantity(fund(pool),item);
        return new Room(limit,stock,projectedStock(pool,item,0)-stock+reservedRewards(pool,item,false));
    }
    void fund(String actor,String pool,String item,int n,int capacity) throws SQLException {
        positive(n);
        var room=room(pool,item,capacity);
        require(n<=room.free(),room.refusal());
        debit(actor,item,n);
        credit(fund(pool),item,n);
        if (item.equals(Services.Watch.FOOD)) update("INSERT OR REPLACE INTO watch_donors VALUES(?,?,?)",pool,actor,now());
    }
    void seed(String pool,String item,int n) throws SQLException {
        require(pool.matches("[a-z0-9_-]{1,48}"),"Некоректний ID фонду.");
        positive(n);
        credit(fund(pool),item,n);
    }
    Transfer pending(String actor) throws SQLException {
        return query("SELECT actor,token,item,delta FROM transfers WHERE actor=?",r -> new Transfer(r.getString(1),r.getString(2),r.getString(3),r.getInt(4)),actor).stream().findFirst().orElse(null);
    }
    Transfer prepare(String actor,String item,int delta) throws SQLException {
        require(pending(actor)==null,"Попередній переказ ще звіряється. Спробуй ще раз або зайди на сервер повторно.");
        require(delta!=0 && delta!=Integer.MIN_VALUE,"Некоректна кількість.");
        if (delta<0) debit(actor,item,-delta);
        var transfer = new Transfer(actor,UUID.randomUUID().toString(),item,delta);
        update("INSERT INTO transfers VALUES(?,?,?,?)",actor,transfer.token,item,delta);
        return transfer;
    }
    void resolve(Transfer t,boolean applied) throws SQLException {
        if (update("DELETE FROM transfers WHERE actor=? AND token=?",t.actor,t.token)==0) return;
        if (t.delta>0 && applied || t.delta<0 && !applied) credit(t.actor,t.item,Math.abs(t.delta));
    }
    long publish(String pool,Spec s) throws SQLException {
        require(pool.matches("[a-z0-9_-]{1,48}"),"Некоректний ID фонду.");
        debit(fund(pool),s.reward(),s.amount());
        if (s.kind()==Spec.Kind.DELIVER) debit(fund(pool),s.itemKey(),s.goal());
        long id=insert(pool,s);
        if (s.kind()==Spec.Kind.DELIVER)
            update("INSERT INTO village_delivery VALUES(?,?)",id,s.team()?2:1);
        return id;
    }

    long publishRoute(String source,String destination,Spec spec,int capacity) throws SQLException {
        require(!source.equals(destination) && spec.kind()==Spec.Kind.DELIVER
            && villageTrade(source)!=null && villageTrade(destination)!=null,"Потрібні два різні села.");
        var room=room(destination,spec.itemKey(),capacity);
        require(spec.goal()<=room.free(),room.refusal());
        debit(fund(source),spec.itemKey(),spec.goal());
        debit(fund(destination),spec.reward(),spec.amount());
        long id=insert(destination,spec);
        update("INSERT INTO village_delivery VALUES(?,?)",id,spec.team()?2:1);
        update("INSERT INTO trade_routes VALUES(?,?)",id,source);
        appendJournal("trade:load:"+id,source,"",JournalKind.TRADE_CARGO,id,spec.itemKey(),-spec.goal(),destination);
        return id;
    }

    String routeSource(long orderId) throws SQLException {
        return query("SELECT source FROM trade_routes WHERE order_id=?",r->r.getString(1),orderId)
            .stream().findFirst().orElse(null);
    }

    long activeRoutes(String destination) throws SQLException {
        return number("""
            SELECT count(*) FROM trade_routes r JOIN orders o ON o.id=r.order_id
            WHERE o.pool=? AND o.state='OPEN'
            """,destination);
    }

    boolean hasActiveRoute(String destination,String item) throws SQLException {
        return number("""
            SELECT EXISTS(SELECT 1 FROM trade_routes r JOIN orders o ON o.id=r.order_id
            WHERE o.pool=? AND o.target=? AND o.state='OPEN')
            """,destination,item)!=0;
    }

    boolean hasActiveRouteBetween(String poolA,String poolB,String item) throws SQLException {
        return number("""
            SELECT EXISTS(SELECT 1 FROM trade_routes r JOIN orders o ON o.id=r.order_id
            WHERE o.state='OPEN' AND o.target=? AND ((r.source=? AND o.pool=?) OR (r.source=? AND o.pool=?)))
            """,item,poolA,poolB,poolB,poolA)!=0;
    }

    record RouteStanding(String pairKey,int completed,long lastCompletedAt) {
        boolean established(int threshold) { return completed>=threshold; }
    }

    record Milestone(String key,long unlockedAt,String unlockedBy) {}

    void recordCompletedRoute(String poolA,String poolB) throws SQLException {
        if (poolA==null || poolB==null || poolA.equals(poolB)) return;
        String pair=HaulConfig.pairKey(poolA,poolB);
        update("""
            INSERT INTO established_routes(pair_key,completed,last_completed_at) VALUES(?,1,?)
            ON CONFLICT(pair_key) DO UPDATE SET completed=completed+1,last_completed_at=excluded.last_completed_at
            """,pair,now());
    }

    int routeCompletions(String poolA,String poolB) throws SQLException {
        if (poolA==null || poolB==null || poolA.equals(poolB)) return 0;
        return (int)number("SELECT coalesce(max(completed),0) FROM established_routes WHERE pair_key=?",
            HaulConfig.pairKey(poolA,poolB));
    }

    boolean isEstablishedRoute(String poolA,String poolB,int threshold) throws SQLException {
        return threshold>0 && routeCompletions(poolA,poolB)>=threshold;
    }

    boolean hasAnyEstablishedRoute(String pool,int threshold) throws SQLException {
        if (pool==null || threshold<=0) return false;
        return number("""
            SELECT EXISTS(SELECT 1 FROM established_routes
            WHERE completed>=? AND (pair_key LIKE ? OR pair_key LIKE ?))
            """,threshold,pool+"|%", "%|"+pool)!=0;
    }

    List<RouteStanding> establishedRoutes(int threshold) throws SQLException {
        return query("SELECT pair_key,completed,last_completed_at FROM established_routes WHERE completed>=? ORDER BY completed DESC,pair_key",
            r->new RouteStanding(r.getString(1),r.getInt(2),r.getLong(3)),Math.max(1,threshold));
    }

    long lastRoutePublished(String source,String destination,String item) throws SQLException {
        return number("SELECT coalesce(max(last_published_at),0) FROM route_cooldowns WHERE source=? AND destination=? AND item=?",
            source,destination,item);
    }

    void markRoutePublished(String source,String destination,String item) throws SQLException {
        update("""
            INSERT INTO route_cooldowns(source,destination,item,last_published_at) VALUES(?,?,?,?)
            ON CONFLICT(source,destination,item) DO UPDATE SET last_published_at=excluded.last_published_at
            """,source,destination,item,now());
    }

    boolean unlockMilestone(String key,String actor) throws SQLException {
        if (key==null || key.isBlank()) return false;
        String who=actor==null?"":actor;
        return update("INSERT OR IGNORE INTO world_milestones(milestone,unlocked_at,unlocked_by) VALUES(?,?,?)",
            key.trim(),now(),who)==1;
    }

    boolean hasMilestone(String key) throws SQLException {
        if (key==null || key.isBlank()) return false;
        return number("SELECT EXISTS(SELECT 1 FROM world_milestones WHERE milestone=?)",key.trim())!=0;
    }

    Milestone milestone(String key) throws SQLException {
        if (key==null || key.isBlank()) return null;
        return query("SELECT milestone,unlocked_at,unlocked_by FROM world_milestones WHERE milestone=?",
            r->new Milestone(r.getString(1),r.getLong(2),r.getString(3)),key.trim()).stream().findFirst().orElse(null);
    }

    boolean hasCompletedProject(String pool,String kind) throws SQLException {
        if (pool==null || kind==null || kind.isBlank()) return false;
        var site=project(pool,kind);
        if (site!=null && site.done()) return true;
        return completedProjectCycles(pool,kind)>0;
    }

    int completedProjectCycles(String pool,String kind) throws SQLException {
        if (pool==null || kind==null) return 0;
        return (int)number("SELECT coalesce(max(cycles),0) FROM fortification_cycles WHERE pool=? AND kind=?",pool,kind);
    }

    void resetRepeatableProject(Site site) throws SQLException {
        if (site==null) return;
        update("""
            INSERT INTO fortification_cycles(pool,kind,cycles,last_completed_at) VALUES(?,?,1,?)
            ON CONFLICT(pool,kind) DO UPDATE SET cycles=cycles+1,last_completed_at=excluded.last_completed_at
            """,site.pool(),site.kind(),now());
        update("UPDATE projects SET stage=0,completed_at=NULL WHERE project_id=?",site.id());
        update("DELETE FROM balance WHERE owner=?",reserve(site.id()));
    }

    void recordProjectMaterial(long projectId,String groupKey,String material,long qty) throws SQLException {
        if (projectId<=0 || qty<=0 || material==null || material.isBlank()) return;
        String grp=groupKey==null?"":MaterialGroups.normalizeKey(groupKey);
        String mat=MaterialGroups.normalizeKey(material);
        update("""
            INSERT INTO project_material_mix(project_id,group_key,material,qty) VALUES(?,?,?,?)
            ON CONFLICT(project_id,group_key,material) DO UPDATE SET qty=qty+excluded.qty
            """,projectId,grp,mat,qty);
    }

    Map<String,Map<String,Long>> projectMaterialMix(long projectId) throws SQLException {
        var result=new HashMap<String,Map<String,Long>>();
        for (var row:query("SELECT group_key,material,qty FROM project_material_mix WHERE project_id=? ORDER BY qty DESC",
            r->new Object[]{r.getString(1),r.getString(2),r.getLong(3)},projectId)) {
            result.computeIfAbsent((String)row[0],k->new java.util.LinkedHashMap<>())
                .put((String)row[1],(Long)row[2]);
        }
        return result;
    }

    int villageRaidDiscount(String pool,Project project) throws SQLException {
        if (pool==null || project==null) return 0;
        int discount=0;
        for (String kind:project.allKinds()) {
            var plan=project.of(kind);
            if (plan==null || plan.raidReductionPercent()<=0) continue;
            if (hasCompletedProject(pool,kind)) discount+=plan.raidReductionPercent();
        }
        return Math.clamp(discount,0,80);
    }

    int extraRouteSlotsFor(String pool,Project project) throws SQLException {
        if (pool==null || project==null) return 0;
        int extra=0;
        for (String kind:project.allKinds()) {
            var plan=project.of(kind);
            if (plan==null || plan.extraRouteSlots()<=0) continue;
            if (hasCompletedProject(pool,kind)) extra+=plan.extraRouteSlots();
        }
        return extra;
    }

    int extraScriptoriumSlotsFor(String pool,Project project) throws SQLException {
        if (pool==null || project==null) return 0;
        int extra=0;
        for (String kind:project.allKinds()) {
            var plan=project.of(kind);
            if (plan==null || plan.extraScriptoriumSlots()<=0) continue;
            if (hasCompletedProject(pool,kind)) extra+=plan.extraScriptoriumSlots();
        }
        return extra;
    }
    record LightPoint(String world,int x,int y,int z) {}
    record LightResult(int added,boolean completed,int done,int goal) {}

    Order lightingOrder(String pool) throws SQLException {
        return query("""
            SELECT * FROM orders WHERE pool=? AND kind='LIGHT'
            AND (state='COMPLETED' OR (state='OPEN' AND ends>?)) ORDER BY id DESC LIMIT 1
            """,this::row,pool,now()).stream().findFirst().orElse(null);
    }

    List<LightPoint> lightingPlaces(String pool) throws SQLException {
        return query("SELECT world,x,y,z FROM lighting_places WHERE pool=?",
            r->new LightPoint(r.getString("world"),r.getInt("x"),r.getInt("y"),r.getInt("z")),pool);
    }

    long publishLighting(String pool,Spec spec) throws SQLException {
        require(isSettlement(pool),"Контракт доступний лише в розпізнаному селі.");
        var existing=lightingOrder(pool);
        return existing==null?publish(pool,spec):existing.id();
    }

    long publishLighting(String pool,Lighting lighting,String area,ItemValues values) throws SQLException {
        require(isSettlement(pool),"Контракт доступний лише в розпізнаному селі.");
        var existing=lightingOrder(pool);
        if (existing!=null) return existing.id();
        var stock=new HashMap<String,Long>();
        for (var b:wallet(fund(pool))) stock.put(b.item(),b.quantity());
        return publish(pool,lighting.chooseContract(area,values,stock));
    }

    int light(long orderId,String actor,String world,int x,int y,int z,int spacing) throws SQLException {
        var order=open(orderId);
        require(order.spec().kind()==Spec.Kind.LIGHT,"Цей контракт не приймає освітлення.");
        if (number("""
            SELECT EXISTS(SELECT 1 FROM lighting_places WHERE pool=? AND world=?
            AND (x-?)*(x-?)+(z-?)*(z-?)<?)
            """,order.pool(),world,x,x,z,z,spacing*spacing)!=0) return 0;
        update("INSERT INTO lighting_places(pool,world,x,y,z) VALUES(?,?,?,?,?)",order.pool(),world,x,y,z);
        return contribute(orderId,actor,Spec.Kind.LIGHT,1);
    }

    LightResult lightPlace(long orderId,String actor,String world,int x,int y,int z,int spacing) throws SQLException {
        int added=light(orderId,actor,world,x,y,z,spacing);
        var updated=order(orderId);
        return new LightResult(added,"COMPLETED".equals(updated.state()),updated.done(),updated.spec().goal());
    }

    int deliveryMode(long id) throws SQLException {
        return (int)number("SELECT coalesce(max(mode),0) FROM village_delivery WHERE order_id=?",id);
    }
    private long insert(String pool,Spec s) throws SQLException {
        update("INSERT INTO orders(title,kind,target,origin,destination,goal,reward,amount,hours,pool,ends,reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
            s.title(),s.kind().name(),s.target(),s.origin(),s.destination(),s.goal(),s.reward(),s.amount(),s.hours(),pool,now()+s.hours()*3600L,s.reason());
        return number("SELECT last_insert_rowid()");
    }
    private Order row(ResultSet r) throws SQLException {
        return new Order(r.getLong("id"),new Spec(r.getString("title"),Spec.Kind.valueOf(r.getString("kind")),r.getString("target"),
            r.getString("origin"),r.getString("destination"),r.getInt("goal"),r.getString("reward"),r.getInt("amount"),r.getInt("hours"),
            r.getString("kind").equals("DELIVER") && deliveryMode(r.getLong("id"))==2,r.getString("reason")),
            r.getString("pool"),r.getLong("ends"),r.getInt("done"),r.getString("state"),r.getInt("urgent")!=0);
    }
    List<Order> board(int page) throws SQLException {
        return query("SELECT * FROM orders WHERE state='OPEN' AND ends>? AND id NOT IN (SELECT order_id FROM personal) ORDER BY id LIMIT 28 OFFSET ?",this::row,now(),27L*page);
    }
    List<Order> board(int page, String pool) throws SQLException {
        if (pool == null || pool.isEmpty()) return board(page);
        return query("""
            SELECT * FROM orders WHERE state='OPEN' AND ends>?
            AND (pool=? OR id IN (SELECT order_id FROM trade_routes WHERE source=?))
            AND id NOT IN (SELECT order_id FROM personal) ORDER BY id LIMIT 28 OFFSET ?
            """,this::row,now(),pool,pool,27L*page);
    }
    Order order(long id) throws SQLException {
        var list=query("SELECT * FROM orders WHERE id=?",this::row,id);
        require(!list.isEmpty(),"Замовлення не знайдено.");
        return list.getFirst();
    }
    private Order open(long id) throws SQLException {
        var o=order(id);
        require(o.state.equals("OPEN") && now()<o.end,"Замовлення закрите.");
        return o;
    }
    void pickup(long id,String actor,int n) throws SQLException {
        positive(n);
        var o=open(id);
        require(o.spec.kind()==Spec.Kind.DELIVER,"Потрібне замовлення доставки.");
        long assigned=number("SELECT coalesce(sum(n),0) FROM cargo WHERE order_id=?",id);
        require(n<=o.spec.goal()-o.done-assigned,"Цю кількість уже розподілено.");
        int canDeliver=deliveryAllowance(o.pool,actor);
        require(n<=canDeliver,canDeliver==0
            ? "У поселенні призначення на сьогодні вичерпано добовий ліміт здачі."
            : "У поселенні призначення сьогодні можна здати ще лише "+canDeliver+".");
        require(n<=loadRoom(o,actor),"Перевищено ліміт вантажу на цього перевізника.");
        if (deliveryMode(id)==0) debit(actor,o.spec.target(),n);
        // The clock starts with the first load and is not reset by adding to it.
        if (cargoMinutes>0) update("INSERT OR IGNORE INTO cargo_deadline VALUES(?,?,?)",id,actor,now()+cargoMinutes*60L);
        update("INSERT INTO cargo VALUES(?,?,?) ON CONFLICT(order_id,actor) DO UPDATE SET n=n+excluded.n",id,actor,n);
    }
    /** Reward already credited to this player for one order. */
    long paid(long id,String actor) throws SQLException {
        return number("SELECT coalesce(sum(n),0) FROM payouts WHERE order_id=? AND actor=?",id,actor);
    }
    private long contributed(long id,String actor) throws SQLException {
        return number("SELECT coalesce(sum(n),0) FROM ledger WHERE order_id=? AND actor=?",id,actor);
    }
    /** Fewest items that earn this player one more reward unit; the last items of an order are always accepted. */
    int minimum(Order o,String actor) throws SQLException {
        long amount=o.spec.amount(), goal=o.spec.goal(), units=contributed(o.id,actor);
        long next=amount*units/goal+1;
        long needed=(next*goal+amount-1)/amount-units;
        return (int)Math.max(1,Math.min(needed,goal-o.done));
    }
    record HandInQuote(int quantity,long reward) {}

    HandInQuote quoteHandIn(long id,String actor,int available) throws SQLException {
        var order=open(id);
        require(order.spec.itemSubmission(),"Це замовлення не приймає предмети.");
        require(number("SELECT count(*) FROM personal WHERE order_id=? AND owner<>?",id,actor)==0,
            "Це прохання звернене до іншого гравця.");
        int n=Math.min(available,Math.min(allowance(order,actor),order.spec.goal()-order.done));
        int least=minimum(order,actor);
        if (n<least) return new HandInQuote(0,0);
        long units=contributed(id,actor)+n;
        long due=units*order.spec.amount()/order.spec.goal();
        if (order.done+n==order.spec.goal()) {
            var shares=shares(id);
            shares.removeIf(share->share.actor.equals(actor));
            shares.add(new Share(actor,units));
            due=apportion(order.spec,order.done+n,shares).get(actor);
        }
        return new HandInQuote(n,Math.max(0,due-paid(id,actor)));
    }
    private void pay(Order o,String actor,long total) throws SQLException {
        long due=total-paid(o.id,actor);
        if (due<=0) return;
        credit(actor,o.spec.reward(),due);
        update("INSERT INTO payouts VALUES(?,?,?) ON CONFLICT(order_id,actor) DO UPDATE SET n=n+excluded.n",o.id,actor,due);
    }
    /** pause: seconds until the settlement offers something personal again, when a deadline was missed. */
    record Notice(Order order,long reward,Terms terms,long pause) {}
    record WorkshopNotice(long batchId,String pool,String output,int produced) {}
    boolean hasNotices(String actor) throws SQLException {
        return number("SELECT count(*) FROM notices WHERE actor=?",actor)>0;
    }
    /** Returns and removes the closing messages waiting for this player. */
    List<Notice> takeNotices(String actor) throws SQLException {
        var rows=query("SELECT order_id,reward FROM notices WHERE actor=? ORDER BY id",r->new long[]{r.getLong(1),r.getLong(2)},actor);
        var result=new ArrayList<Notice>();
        for (var row:rows) {
            var order=order(row[0]);
            boolean missed=order.state.equals("EXPIRED") && kind(order.id)!=null;
            result.add(new Notice(order,row[1],terms(order.id),missed?trustPause(order.pool,actor):0));
        }
        if (!rows.isEmpty()) update("DELETE FROM notices WHERE actor=?",actor);
        return result;
    }
    boolean hasWorkshopNotices(String actor) throws SQLException {
        return number("""
            SELECT count(*) FROM workshop_notices n
            JOIN workshop_batches b ON b.batch_id=n.batch_id
            WHERE n.actor=? AND b.completed_at IS NOT NULL
            """,actor)>0;
    }
    /** Returns and removes finished workshop notices waiting for this player. */
    List<WorkshopNotice> takeWorkshopNotices(String actor) throws SQLException {
        var rows=query("""
            SELECT b.batch_id,b.pool,b.output,b.produced
            FROM workshop_notices n JOIN workshop_batches b ON b.batch_id=n.batch_id
            WHERE n.actor=? AND b.completed_at IS NOT NULL
            ORDER BY b.completed_at,b.batch_id
            """,r->new WorkshopNotice(r.getLong(1),r.getString(2),r.getString(3),r.getInt(4)),actor);
        for (var row:rows) {
            update("DELETE FROM workshop_notices WHERE batch_id=? AND actor=?",row.batchId(),actor);
        }
        return rows;
    }
    int contribute(long id,String actor,Spec.Kind kind,int requested) throws SQLException {
        return contributeWithItem(id,actor,kind,requested,null,MaterialGroups.EMPTY);
    }
    int contributeWithItem(long id,String actor,Spec.Kind kind,int requested,String actualItem,MaterialGroups groups) throws SQLException {
        positive(requested);
        var o=open(id);
        require(o.spec.kind()==kind,"Тип замовлення змінився.");
        require(number("SELECT count(*) FROM personal WHERE order_id=? AND owner<>?",id,actor)==0,"Це прохання звернене до іншого гравця.");
        int n=Math.min(requested,o.spec.goal()-o.done);
        // Only items are refused: a kill, a craft or a visit costs the player nothing extra.
        if (o.spec.itemSubmission() || kind==Spec.Kind.DELIVER) {
            int least=minimum(o,actor);
            int allowed=allowance(o,actor);
            require(n<=allowed,allowed==0 ? "Сьогодні це поселення більше від тебе не прийме. Повернися пізніше."
                : "Сьогодні тут можна здати ще "+allowed+".");
            if (kind!=Spec.Kind.DELIVER || deliveryMode(id)==0)
                require(n>=least,"Замало для нагороди: потрібно щонайменше "+least+".");
        }
        String debitedItem=o.spec.itemKey();
        if (o.spec.itemSubmission()) {
            require(n==requested,"Оновіть кількість за залишком.");
            if (actualItem!=null && !actualItem.isBlank()) {
                var matcher=groups==null?MaterialGroups.EMPTY:groups;
                require(matcher.matches(o.spec.itemKey(),actualItem),"Цей предмет не підходить до замовлення.");
                debitedItem=MaterialGroups.normalizeKey(actualItem);
            }
            debit(actor,debitedItem,n);
        } else switch (kind) {
            case DELIVER -> {
                long held=number("SELECT coalesce(sum(n),0) FROM cargo WHERE order_id=? AND actor=?",id,actor);
                require(n==requested && held>=n,"Бракує вантажу в накладній.");
                update("DELETE FROM cargo WHERE order_id=? AND actor=?",id,actor);
                if (held>n) update("INSERT INTO cargo VALUES(?,?,?)",id,actor,held-n);
                else update("DELETE FROM cargo_deadline WHERE order_id=? AND actor=?",id,actor);
            }
            case EXPLORE -> {
                if (number("SELECT count(*) FROM ledger WHERE order_id=? AND actor=?",id,actor)>0) return 0;
                n=1;
            }
            default -> { }
        }
        long reputationBefore=reputation(o.pool,actor);
        update("INSERT INTO ledger(order_id,actor,settlement_id,item,n,utc) VALUES(?,?,?,?,?,?)",id,actor,o.pool,o.spec.itemKey(),n,now());
        if (kind(id)==RequestKind.EXPEDITION) {
            // Nobody in the village uses these, and a full shelf of them would close the board for good.
            appendJournal(null,o.pool,actor,JournalKind.SINK,id,o.spec.itemKey(),-n,"expedition");
        } else if (o.spec.itemSubmission() || kind==Spec.Kind.DELIVER) {
            long project=number("SELECT coalesce(max(project_id),0) FROM project_orders WHERE order_id=?",id);
            credit(project==0 ? fund(o.pool) : reserve(project),o.spec.itemKey(),n);
            if (project>0 && o.spec.itemSubmission()) {
                recordProjectMaterial(project,o.spec.itemKey(),debitedItem,n);
            }
            if (kind==Spec.Kind.DELIVER) {
                String source=routeSource(id);
                if (source!=null) appendJournal(null,o.pool,actor,JournalKind.TRADE_CARGO,id,o.spec.itemKey(),n,source);
            }
            if (project==0) update("""
                INSERT OR IGNORE INTO workshop_contributors(pool,item,actor)
                SELECT ?,?,? WHERE EXISTS (SELECT 1 FROM settlement_funds WHERE pool=?)
                """,o.pool,o.spec.itemKey(),actor,o.pool);
        }
        update("UPDATE orders SET done=done+? WHERE id=?",n,id);
        stir(o.pool);
        pay(o,actor,(long)o.spec.amount()*contributed(id,actor)/o.spec.goal());
        if (o.done+n==o.spec.goal()) closeOrder(order(id),"COMPLETED");
        // After the closing: finishing a request may bring reputation of its own.
        rankGifts(actor,reputationBefore,reputation(o.pool,actor));
        return n;
    }
    /** Reputation only grows, so each threshold is crossed exactly once. */
    private void rankGifts(String actor,long before,long total) throws SQLException {
        for (var rank:rules.ranks())
            if (before<rank.items() && rank.items()<=total) credit(actor,rules.giftItem(),rank.gift());
    }
    void expire() throws SQLException {
        for (var o:query("SELECT * FROM orders WHERE state='OPEN' AND ends<=?",this::row,now())) closeOrder(o,"EXPIRED");
    }
    void cancel(long id) throws SQLException { closeOrder(open(id),"CANCELLED"); }

    private record Share(String actor,long units) {}
    private List<Share> shares(long id) throws SQLException {
        return query("SELECT actor,sum(n) FROM ledger WHERE order_id=? GROUP BY actor",r->new Share(r.getString(1),r.getLong(2)),id);
    }
    private static Map<String,Long> apportion(Spec spec,int done,List<Share> shares) {
        long amount=spec.amount(), goal=spec.goal(), earned=amount*done/goal;
        long floors=0;
        var due=new HashMap<String,Long>();
        for (Share s:shares) {
            long units=amount*s.units/goal;
            due.put(s.actor,units);
            floors+=units;
        }
        shares.sort(Comparator.<Share>comparingLong(s->amount*s.units%goal).reversed().thenComparing(Share::actor));
        for (int i=0;i<earned-floors;i++) due.merge(shares.get(i).actor,1L,Long::sum);
        return due;
    }
    private void closeOrder(Order o,String state) throws SQLException {
        require(update("UPDATE orders SET state=? WHERE id=? AND state='OPEN'",state,o.id)==1,"Вже закрито.");
        stir(o.pool);
        var shares=shares(o.id);
        var due=apportion(o.spec,o.done,shares);
        long earned=(long)o.spec.amount()*o.done/o.spec.goal();
        for (Share s:shares) {
            pay(o,s.actor,due.get(s.actor));
            update("INSERT INTO notices(actor,order_id,reward) VALUES(?,?,?)",s.actor,o.id,paid(o.id,s.actor));
        }
        var kind=kind(o.id);
        if (kind!=null) {
            String owner=query("SELECT owner FROM personal WHERE order_id=?",r->r.getString(1),o.id).getFirst();
            if (state.equals("COMPLETED")) {
                String bonus=terms(o.id).bonus();
                if (!bonus.isEmpty()) credit(owner,bonus,1);
            } else if (state.equals("EXPIRED")) {
                pauseTrust(o.pool,owner,failPause);
                if (shares.stream().noneMatch(share->share.actor.equals(owner)))
                    update("INSERT INTO notices(actor,order_id,reward) VALUES(?,?,0)",owner,o.id);
            }
        }
        // Nothing was reserved for a minted reward, so nothing goes back.
        if (kind==null || !kind.minted()) credit(fund(o.pool),o.spec.reward(),o.spec.amount()-earned);
        if (deliveryMode(o.id)>0) {
            String source=routeSource(o.id);
            int left=o.spec.goal()-o.done;
            credit(fund(source==null?o.pool:source),o.spec.target(),left);
            if (source!=null && left>0) {
                appendJournal("trade:return:"+o.id,source,"",JournalKind.TRADE_CARGO,o.id,o.spec.target(),left,state);
                stir(source);
            }
            if (source!=null && "COMPLETED".equals(state)) {
                recordCompletedRoute(source,o.pool);
            }
        }
        else for (var cargo:query("SELECT actor,n FROM cargo WHERE order_id=?",r->new Share(r.getString(1),r.getLong(2)),o.id))
            credit(cargo.actor,o.spec.target(),cargo.units);
        update("DELETE FROM cargo WHERE order_id=?",o.id);
        update("DELETE FROM cargo_deadline WHERE order_id=?",o.id);
    }
}
