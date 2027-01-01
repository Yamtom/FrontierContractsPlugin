package ua.grigo.charters.orders;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bukkit.Bukkit;
import org.bukkit.Location;

/**
 * Asks CoreProtect, if the server has it, where players have placed or broken blocks. Plain dirt laid by hand or a hole
 * dug in a lawn cannot be told from nature by looking. Reflection keeps the plugin independent of CoreProtect.
 */
final class BlockHistory {
    record Spot(int x,int y,int z) {}
    private static final int SECONDS=180*86_400;
    private static final List<Integer> BROKEN_OR_PLACED=List.of(0,1);

    private BlockHistory() {}

    /**
     * Null if the server has no CoreProtect to ask, or keeps its API off.
     * @throws IllegalStateException if CoreProtect is there but did not start
     */
    static Object connect() {
        var plugin=Bukkit.getPluginManager().getPlugin("CoreProtect");
        if (plugin==null) return null;
        if (!plugin.isEnabled()) throw new IllegalStateException("CoreProtect не запустився");
        try {
            Object api=plugin.getClass().getMethod("getAPI").invoke(plugin);
            return api!=null && Boolean.TRUE.equals(api.getClass().getMethod("isEnabled").invoke(api)) ? api : null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("CoreProtect не відповів",e);
        }
    }

    /**
     * Blocks changed by players within a square around center, at any height. Reads a database, so never on the main thread.
     * @throws IllegalStateException if CoreProtect did not answer: then nobody knows, and nothing may be built
     */
    static Set<Spot> edited(Object api,Location center,int radius) {
        try {
            var rows=lookup(api,center,radius);
            // While its database is busy or away, CoreProtect says "no edits" as well. Ask again once it is surely there.
            if (rows!=null && rows.isEmpty()) rows=reachable(api) ? lookup(api,center,radius) : null;
            if (rows==null) throw new IllegalStateException("CoreProtect не відповів");
            var spots=new HashSet<Spot>();
            for (Object row : rows) {
                Object entry=api.getClass().getMethod("parseResult",String[].class).invoke(api,row);
                var type=entry.getClass();
                String who=(String)type.getMethod("getPlayer").invoke(entry);
                // Names like #water or #creeper are not players; what was rolled back is as it used to be.
                if (who==null || who.startsWith("#") || (boolean)type.getMethod("isRolledBack").invoke(entry)) continue;
                spots.add(new Spot((int)type.getMethod("getX").invoke(entry),(int)type.getMethod("getY").invoke(entry),
                    (int)type.getMethod("getZ").invoke(entry)));
            }
            return spots;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("CoreProtect не відповів",e);
        }
    }
    private static List<?> lookup(Object api,Location center,int radius) throws ReflectiveOperationException {
        return (List<?>)api.getClass().getMethod("performLookup",int.class,List.class,List.class,List.class,List.class,
                List.class,int.class,Location.class)
            .invoke(api,SECONDS,null,null,null,null,BROKEN_OR_PLACED,radius,center);
    }
    private static boolean reachable(Object api) throws ReflectiveOperationException {
        try (var connection=(Connection)Class.forName("net.coreprotect.database.Database",true,api.getClass().getClassLoader())
                .getMethod("getConnection",boolean.class,int.class).invoke(null,false,1000)) {
            return connection!=null;
        } catch (SQLException e) {
            return false;
        }
    }
}
