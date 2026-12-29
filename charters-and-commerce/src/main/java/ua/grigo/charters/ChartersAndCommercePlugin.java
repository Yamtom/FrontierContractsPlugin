package ua.grigo.charters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import org.bukkit.plugin.java.JavaPlugin;
import ua.grigo.charters.orders.OrdersModule;

public final class ChartersAndCommercePlugin extends JavaPlugin {
    private OrdersModule orders;

    @Override
    public void onEnable() {
        try {
            adoptPreviewData();
            saveDefaultConfig();
            orders = new OrdersModule(this);
            orders.enable();
        } catch (Exception ex) {
            getLogger().log(Level.SEVERE, "Не вдалося запустити Charters & Commerce", ex);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void adoptPreviewData() throws IOException {
        if (getServer().getPluginManager().getPlugin("ChartersOrders") != null) {
            throw new IOException("Зупиніть сервер і вилучіть попередню збірку ChartersOrders.jar із plugins/.");
        }
        Path current = getDataFolder().toPath();
        Path preview = current.resolveSibling("ChartersOrders");
        if (Files.isDirectory(preview)) {
            if (Files.exists(current)) {
                throw new IOException("Існують обидва каталоги даних. Збережіть резервну копію та оберіть актуальний каталог для ChartersAndCommerce.");
            }
            Files.move(preview, current);
            getLogger().info("Перенесено конфігурацію та дані Orders у " + current);
        }
    }

    @Override
    public void onDisable() {
        if (orders != null) {
            orders.disable();
        }
    }
}
