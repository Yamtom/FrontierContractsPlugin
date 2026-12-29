import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Reads a profile saved with "/spark profiler stop --save-to-file" and prints how much of the entity ticking goes to villagers.
 * java -cp SPARK.jar SparkShare.java before.sparkprofile [after.sparkprofile ...]
 */
public class SparkShare {
    record Node(String type,String method,double time,List<Node> children) {}

    public static void main(String[] args) throws Exception {
        if (args.length==0) {
            System.err.println("java -cp SPARK.jar SparkShare.java FILE.sparkprofile [FILE ...]");
            System.exit(2);
        }
        System.out.println("| Profile | Seconds | Server tick, ms | Entities, ms | Villagers, ms | Villagers in entities |");
        System.out.println("|---|---|---|---|---|---|");
        for (String name:args) {
            var file=Path.of(name);
            var data=parse(Files.readAllBytes(file));
            var meta=call(data,"getMetadata");
            var roots=new ArrayList<Node>();
            for (var thread:(List<?>)call(data,"getThreadsList")) {
                var all=(List<?>)call(thread,"getChildrenList");
                var refs=new ArrayList<Node>();
                for (var ref:(List<?>)call(thread,"getChildrenRefsList")) refs.add(node(all,(Integer)ref));
                roots.addAll(refs);
            }
            double seconds=((Long)call(meta,"getEndTime")-(Long)call(meta,"getStartTime"))/1000.0;
            double ticks=Math.max(1,(Integer)call(meta,"getNumberOfTicks"));
            double server=sum(roots,n->n.method().equals("tickServer"));
            var entities=find(roots,n->n.method().equals("tickNonPassenger"));
            double entity=entities.stream().mapToDouble(Node::time).sum();
            double villager=sum(entities,n->n.type().endsWith(".Villager"));
            System.out.printf(Locale.ROOT,"| %s | %.0f | %.3f | %.3f | %.3f | %s |%n",file.getFileName(),seconds,server/ticks,entity/ticks,villager/ticks,
                entity==0 ? "no entity ticks found" : String.format(Locale.ROOT,"%.1f%%",100*villager/entity));
        }
    }
    /** The plugin and the copy bundled with Paper keep the same classes in different packages. */
    private static Object parse(byte[] bytes) throws Exception {
        for (String root:List.of("me.lucko.spark.","me.lucko.spark.paper.")) try {
            return Class.forName(root+"proto.SparkSamplerProtos$SamplerData").getMethod("parseFrom",byte[].class).invoke(null,bytes);
        } catch (ClassNotFoundException missing) { /* the other one */ }
        throw new IllegalStateException("Add the spark jar to the class path: java -cp SPARK.jar SparkShare.java ...");
    }
    private static Object call(Object target,String method) throws Exception { return target.getClass().getMethod(method).invoke(target); }
    private static Node node(List<?> all,int index) throws Exception {
        var raw=all.get(index);
        double time=0;
        for (var part:(List<?>)call(raw,"getTimesList")) time+=(Double)part;
        var children=new ArrayList<Node>();
        for (var ref:(List<?>)call(raw,"getChildrenRefsList")) children.add(node(all,(Integer)ref));
        return new Node((String)call(raw,"getClassName"),(String)call(raw,"getMethodName"),time,children);
    }
    /** The outermost matching frames; a frame's time already includes everything below it. */
    private static List<Node> find(List<Node> nodes,Predicate<Node> wanted) {
        var found=new ArrayList<Node>();
        for (var node:nodes) if (wanted.test(node)) found.add(node); else found.addAll(find(node.children(),wanted));
        return found;
    }
    private static double sum(List<Node> nodes,Predicate<Node> wanted) { return find(nodes,wanted).stream().mapToDouble(Node::time).sum(); }
}
