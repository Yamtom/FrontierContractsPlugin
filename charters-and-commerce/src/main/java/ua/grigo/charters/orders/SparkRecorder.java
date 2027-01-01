package ua.grigo.charters.orders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Villager;
import org.bukkit.plugin.java.JavaPlugin;

/** Runs {@link SparkControl} on the server thread: looks around every few seconds and starts spark when everything fits. */
final class SparkRecorder {
    static final int PERIOD_TICKS=100;
    /** Players passing by do not count, so the place has to fit for a minute first. */
    private static final int STEADY_CHECKS=12;
    /** How long spark may take to write the file after its time is up. */
    private static final long WRITING=120;
    private static final long LAST_LOOKS=15;
    /** Only villagers this close are fully active, as they were in the baseline. */
    private static final int REACH=32;
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    record Memory(long firstBook,List<SparkControl.Attempt> attempts) {}
    private final JavaPlugin plugin;
    private final OrdersModule module;
    private final OrderStore store;
    private final SparkControl rules;
    private Memory memory;
    private long asked, started, notBefore;
    private int steady, good, checks;
    private boolean announced;
    private volatile boolean refused;

    SparkRecorder(JavaPlugin plugin,OrdersModule module,OrderStore store,SparkControl rules) {
        this.plugin=plugin;this.module=module;this.store=store;this.rules=rules;
    }

    void tick() {
        long now=Instant.now().getEpochSecond();
        if (started>0) {recording(now);return;}
        if (memory==null || memory.firstBook()==0) {
            if (now-asked<60) return;
            asked=now;
            module.submit(()->new Memory(store.firstBook(),store.sparkAttempts()),found->memory=found,module::logFailure);
            return;
        }
        // Looking for villagers costs time, so everything else has to fit first.
        if (now<notBefore || state(now,Integer.MAX_VALUE)!=SparkControl.State.READY) {steady=0;return;}
        int near=nearbyVillagers();
        steady=state(now,near)==SparkControl.State.READY ? steady+1 : 0;
        if (steady>=STEADY_CHECKS) start(now);
    }

    private SparkControl.State state(long now,int near) {
        return rules.state(now,memory.firstBook(),memory.attempts(),Bukkit.getOnlinePlayers().size(),near);
    }

    private void start(long now) {
        steady=0;
        if (Bukkit.getCommandMap().getCommand("spark")==null) {
            notBefore=Long.MAX_VALUE;
            plugin.getLogger().warning("Контроль spark: на сервері немає команди spark, запис неможливий.");
            return;
        }
        started=now;good=0;checks=0;announced=false;refused=false;
        var listener=Bukkit.createCommandSender(reply->{
            String said=PlainTextComponentSerializer.plainText().serialize(reply);
            plugin.getLogger().info("Контроль spark: "+said);
            if (said.contains("already running")) refused=true;
        });
        Bukkit.dispatchCommand(listener,rules.command());
    }
    private void recording(long now) {
        if (refused) {
            // Somebody measures on their own; that recording is theirs, and this attempt never happened.
            started=0;
            notBefore=now+SparkControl.PAUSE;
            plugin.getLogger().info("Контроль spark: зараз працює інший запис, спробую пізніше.");
            return;
        }
        if (!announced) {
            announced=true;
            plugin.getLogger().info("Контроль spark: триває запис на "+rules.minutes()+" хв. Селян поруч із гравцями: "+nearbyVillagers()+".");
            say("Сервер "+rules.minutes()+" хв вимірює навантаження. Грайте як завжди, але лишайтеся біля села.");
        }
        long over=now-started-rules.seconds();
        if (over<0) {
            checks++;
            // spark counts the villagers only once, at the very end, so nobody may be away by then.
            boolean fits=rules.fits(Bukkit.getOnlinePlayers().size(),nearbyVillagers());
            if (fits) good++; else if (over>=-LAST_LOOKS) good=0;
            return;
        }
        String file=written();
        if (!file.isEmpty() || over>=WRITING) finish(now,file);
    }
    /** The profile spark has written since the recording was due to end. */
    private String written() {
        Path folder=plugin.getDataFolder().toPath().resolveSibling("spark");
        if (!Files.isDirectory(folder)) return "";
        try (var files=Files.list(folder)) {
            for (var file:files.filter(f->f.toString().endsWith(".sparkprofile")).toList())
                if (Files.getLastModifiedTime(file).toMillis()/1000>=started+rules.seconds()-5) return file.getFileName().toString();
        } catch (IOException e) {module.logFailure(e);}
        return "";
    }
    private void finish(long now,String file) {
        var attempt=new SparkControl.Attempt(started>0 ? started : now,now,good,checks,file);
        started=0;
        var attempts=new ArrayList<>(memory.attempts());
        attempts.add(attempt);
        memory=new Memory(memory.firstBook(),List.copyOf(attempts));
        module.submit(()->{store.saveSparkAttempt(attempt);return null;},done->{},module::logFailure);
        if (attempt.worked()) {
            plugin.getLogger().info("Контроль spark готовий: plugins/spark/"+file
                +". Порівняти з базою: tools/pull_spark_control.py --compare --profile "+file);
        } else plugin.getLogger().warning("Контроль spark не вдався: "+(file.isEmpty() ? "spark не записав файл"
            : "гравці відходили від села або змінилася їхня кількість")+". "+describe());
        say("Вимір завершено, дякуємо!");
    }
    /** An administrator asks for one more recording, for example when the comparison was not conclusive. */
    void again() {
        if (started>0) throw new IllegalArgumentException("Запис ще триває.");
        if (notBefore<Long.MAX_VALUE) notBefore=0;
        module.submit(()->{store.forgetSparkAttempts();return new Memory(store.firstBook(),List.of());},found->memory=found,module::logFailure);
    }

    String describe() {
        if (started>0) return "Триває запис, почато "+TIME.format(Instant.ofEpochSecond(started))+".";
        if (memory==null) return "Читаю базу, спитай за хвилину.";
        long now=Instant.now().getEpochSecond();
        if (notBefore==Long.MAX_VALUE) return "На сервері немає команди spark, запис неможливий.";
        if (now<notBefore) return "Працював інший запис spark. Наступна спроба після "+TIME.format(Instant.ofEpochSecond(notBefore))+".";
        int online=Bukkit.getOnlinePlayers().size(), near=nearbyVillagers();
        return switch (rules.state(now,memory.firstBook(),memory.attempts(),online,near)) {
            case DONE -> "Запис готовий: plugins/spark/"+memory.attempts().stream().filter(SparkControl.Attempt::worked)
                .map(SparkControl.Attempt::file).findFirst().orElse("")+". Ще один: /orders spark again.";
            case GIVEN_UP -> "Запис не вдався "+SparkControl.TRIES+" разів. Почати спочатку: /orders spark again.";
            case NO_BOOK -> "Чекаю на першу книгу в Скрипторії: від неї лічиться "+rules.days()+" діб.";
            case TOO_EARLY -> "Запис можливий від "+TIME.format(Instant.ofEpochSecond(rules.earliest(memory.firstBook())))+".";
            case PAUSED -> "Наступна спроба після "+TIME.format(Instant.ofEpochSecond(memory.attempts().getLast().finishedAt()+SparkControl.PAUSE))+".";
            case PLAYERS -> "Чекаю, коли онлайн буде рівно "+rules.players()+" гравців. Зараз: "+online+".";
            case VILLAGERS -> "Чекаю гравців біля села: поруч із ними "+near+" селян, треба щонайменше "+rules.villagers()+".";
            case READY -> "Умови збіглися, запис почнеться за хвилину.";
        };
    }
    private static int nearbyVillagers() {
        HashSet<UUID> common=null;
        for (var player:Bukkit.getOnlinePlayers()) {
            var nearby=new HashSet<UUID>();
            var position=player.getLocation();
            for (var entity:player.getNearbyEntities(REACH,REACH,REACH)) {
                if (entity instanceof Villager && entity.getLocation().distanceSquared(position)<=REACH*REACH) {
                    nearby.add(entity.getUniqueId());
                }
            }
            if (common==null) common=nearby;
            else common.retainAll(nearby);
            if (common.isEmpty()) return 0;
        }
        return common==null?0:common.size();
    }
    private static void say(String text) {
        Bukkit.getOnlinePlayers().forEach(player->player.sendMessage(Component.text(text,NamedTextColor.GRAY)));
    }
}
