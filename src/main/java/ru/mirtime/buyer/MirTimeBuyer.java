package ru.mirtime.buyer;

import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MirTimeBuyer extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {

    private static final String GUI_TITLE = "&#0055ff&l⚡ &#00E5FF&lБиржа Скупщика &8| &#00FF66Mir-Time";
    private Object vaultEconomy;
    private Method depositMethod;

    public static class PoolItem {
        public final Material mat;
        public final String displayName;
        public final double basePrice;
        public final double minPrice;
        public final int serverLimit;

        public PoolItem(Material mat, String displayName, double basePrice, double minPrice, int serverLimit) {
            this.mat = mat;
            this.displayName = displayName;
            this.basePrice = basePrice;
            this.minPrice = minPrice;
            this.serverLimit = serverLimit;
        }
    }

    public static class BuyerHolder implements InventoryHolder {
        private Inventory inv;
        @Override public Inventory getInventory() { return inv; }
        public void setInventory(Inventory inv) { this.inv = inv; }
    }

    private final List<PoolItem> pool = new ArrayList<>();
    private final Map<Material, PoolItem> activeMap = new LinkedHashMap<>();
    private final Map<Material, Integer> serverSold = new HashMap<>();

    private final Map<UUID, Double> playerXp = new HashMap<>();
    private final Map<UUID, Boolean> autoSell = new HashMap<>();

    private File dataFile;
    private YamlConfiguration dataCfg;
    private long nextRotationTime;

    @Override
    public void onEnable() {
        if (!setupEconomy()) {
            getLogger().severe("Vault или плагин экономики не найден! Отключение MirTimeBuyer...");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        saveDefaultConfig();
        loadPool();
        loadPlayerData();
        rotateAssortment(false);

        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (System.currentTimeMillis() >= nextRotationTime) {
                rotateAssortment(true);
            }
        }, 200L, 200L);

        if (getCommand("buyer") != null) {
            getCommand("buyer").setExecutor(this);
            getCommand("buyer").setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("MirTimeBuyer v1.0.0 (Биржа 21 случайного товара + динамическая цена) запущен!");
    }

    @Override
    public void onDisable() {
        savePlayerData();
    }

    private boolean setupEconomy() {
        try {
            Class<?> econClass = Class.forName("net.milkbowl.vault.economy.Economy");
            RegisteredServiceProvider<?> rsp = getServer().getServicesManager().getRegistration(econClass);
            if (rsp == null) return false;
            vaultEconomy = rsp.getProvider();
            depositMethod = econClass.getMethod("depositPlayer", OfflinePlayer.class, double.class);
            return vaultEconomy != null;
        } catch (Exception e) {
            return false;
        }
    }

    private void depositMoney(Player p, double amount) {
        try {
            if (vaultEconomy != null && depositMethod != null) {
                depositMethod.invoke(vaultEconomy, p, amount);
            }
        } catch (Exception ignored) {}
    }

    private void loadPool() {
        pool.clear();
        ConfigurationSection sec = getConfig().getConfigurationSection("pool");
        if (sec == null) return;

        for (String matName : sec.getKeys(false)) {
            Material mat = Material.matchMaterial(matName);
            if (mat == null) continue;
            String name = sec.getString(matName + ".name", mat.name());
            double base = sec.getDouble(matName + ".base-price", 1.0);
            double min = sec.getDouble(matName + ".min-price", base * 0.4);
            int limit = sec.getInt(matName + ".server-limit", 1280);
            pool.add(new PoolItem(mat, name, base, min, limit));
        }
    }

    public void rotateAssortment(boolean announce) {
        activeMap.clear();
        serverSold.clear();

        List<PoolItem> copy = new ArrayList<>(pool);
        Collections.shuffle(copy);
        int count = Math.min(28, Math.max(1, getConfig().getInt("settings.active-items-count", 21)));

        for (int i = 0; i < Math.min(count, copy.size()); i++) {
            PoolItem pi = copy.get(i);
            activeMap.put(pi.mat, pi);
        }

        long mins = Math.max(1, getConfig().getLong("settings.rotation-minutes", 30));
        nextRotationTime = System.currentTimeMillis() + mins * 60_000L;

        if (announce) {
            Bukkit.broadcastMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &#00FF66Ассортимент и цены на бирже обновлены! &fНовые &#00E5FF" + activeMap.size() + " товаров &fуже ждут в &#00FF66/buyer"));
        }
    }
    public int getLevel(UUID uuid) {
        double xp = playerXp.getOrDefault(uuid, 0.0);
        double perLvl = Math.max(100.0, getConfig().getDouble("settings.xp-per-level", 2500.0));
        int maxLvl = Math.max(1, getConfig().getInt("settings.max-level", 10));
        return Math.min(maxLvl, 1 + (int) (xp / perLvl));
    }

    public double getPlayerMultiplier(UUID uuid) {
        int lvl = getLevel(uuid);
        double step = getConfig().getDouble("settings.multiplier-step-per-level", 0.15);
        return 1.0 + (lvl - 1) * step;
    }

    public double getCurrentMarketPrice(PoolItem pi) {
        int sold = serverSold.getOrDefault(pi.mat, 0);
        double stacksSold = sold / 64.0;
        double dropPct = getConfig().getDouble("settings.price-drop-percent-per-stack", 3.0) / 100.0;
        double factor = Math.max(0.1, 1.0 - (stacksSold * dropPct));
        return Math.max(pi.minPrice, pi.basePrice * factor);
    }

    public int getRemainingServerLimit(PoolItem pi) {
        return Math.max(0, pi.serverLimit - serverSold.getOrDefault(pi.mat, 0));
    }

    public void openBuyerMenu(Player p) {
        BuyerHolder holder = new BuyerHolder();
        Inventory inv = Bukkit.createInventory(holder, 54, color(GUI_TITLE));
        holder.setInventory(inv);

        ItemStack blue = makeItem(Material.BLUE_STAINED_GLASS_PANE, "&#0055ff▪", null, false);
        ItemStack cyan = makeItem(Material.LIGHT_BLUE_STAINED_GLASS_PANE, "&#00E5FF▫", null, false);
        ItemStack dark = makeItem(Material.BLACK_STAINED_GLASS_PANE, " ", null, false);

        for (int i = 0; i < 54; i++) inv.setItem(i, dark);
        for (int s : new int[]{0, 1, 7, 8, 9, 17, 18, 26, 27, 35, 36, 44, 45, 53}) inv.setItem(s, blue);
        for (int s : new int[]{2, 3, 5, 6, 46, 52}) inv.setItem(s, cyan);

        long minsLeft = Math.max(1, (nextRotationTime - System.currentTimeMillis()) / 60_000L);

        inv.setItem(4, makeItem(Material.CLOCK, "&#0055ff&l⚡ &#00E5FF&lДИНАМИЧЕСКАЯ БИРЖА MIR-TIME", List.of(
                "&7Каждые &#00E5FF" + getConfig().getInt("settings.rotation-minutes", 30) + " мин. &7Скупщик выбирает",
                "&7новый набор случайных товаров из пула.",
                "",
                " &#00FF66● &fЧем больше сдают товар игроки,",
                "   &fтем ниже падает его биржевая цена!",
                " &#00E5FF● &fДо смены товаров: &#00FF66&l" + minsLeft + " мин."
        ), true));

        UUID uuid = p.getUniqueId();
        int lvl = getLevel(uuid);
        double mult = getPlayerMultiplier(uuid);
        double xp = playerXp.getOrDefault(uuid, 0.0);
        double perLvl = getConfig().getDouble("settings.xp-per-level", 2500.0);
        int maxLvl = getConfig().getInt("settings.max-level", 10);

        String nextLvlText = (lvl >= maxLvl)
                ? "&#FFD700Максимальный уровень достигнут!"
                : "&7До Ур. " + (lvl + 1) + ": &#00FF66" + String.format("%.0f", (lvl * perLvl) - xp) + " очков";
        inv.setItem(47, makeItem(Material.EXPERIENCE_BOTTLE, "&#0055ff&l⚡ &#00E5FF&lВАШ УРОВЕНЬ: &#00FF66" + lvl + " УР.", List.of(
                "&7Личный бонус к цене: &#00FF66&lx" + String.format("%.2f", mult),
                nextLvlText
        ), true));

        inv.setItem(49, makeItem(Material.EMERALD_BLOCK, "&#00FF66&l💰 СДАТЬ ВСЕ АКТУАЛЬНЫЕ ТОВАРЫ", List.of(
                "&7Продать все предметы из инвентаря,",
                "&7которые сейчас скупаются на бирже.",
                "",
                "&#00FF66➥ Нажмите&f, чтобы продать!"
        ), true));

        boolean isAuto = autoSell.getOrDefault(uuid, false);
        inv.setItem(51, makeItem(
                isAuto ? Material.LIME_DYE : Material.GRAY_DYE,
                isAuto ? "&#00FF66&l✔ АВТО-СКУПКА: ВКЛЮЧЕНА" : "&c&l✖ АВТО-СКУПКА: ВЫКЛЮЧЕНА",
                List.of(
                        "&7Автоматически продаёт актуальные товары",
                        "&7сразу при подборе с земли.",
                        "",
                        "&#00E5FF➥ Нажмите&f, чтобы переключить!"
                ), isAuto
        ));

        int[] grid = {10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25, 28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43};
        List<PoolItem> items = new ArrayList<>(activeMap.values());

        for (int i = 0; i < Math.min(items.size(), grid.length); i++) {
            PoolItem pi = items.get(i);
            int sold = serverSold.getOrDefault(pi.mat, 0);
            int rem = getRemainingServerLimit(pi);
            double market1 = getCurrentMarketPrice(pi);
            double final1 = market1 * mult;
            int demandPct = (int) Math.round((market1 / pi.basePrice) * 100.0);
            int inInv = countInInventory(p, pi.mat);

            String trendColor = demandPct >= 90 ? "&#00FF66" : (demandPct >= 65 ? "&e" : "&c");
            List<String> lore = new ArrayList<>();
            lore.add("&#0055ff&m                              ");
            lore.add(" &#0055ff● &fКурс биржи: " + trendColor + demandPct + "% &8(база: " + String.format("%.1f", pi.basePrice) + "$)");
            lore.add(" &#0055ff● &fВаша цена (1 шт.): &#00FF66" + String.format("%.1f", final1) + "$");
            lore.add(" &#0055ff● &fЗа стак (64 шт.): &#00FF66" + String.format("%.0f", final1 * 64) + "$");
            lore.add(" &#0055ff● &fСдано сервером: " + (rem > 0 ? "&#00E5FF" + sold + " / " + pi.serverLimit + " шт." : "&c&lЛИМИТ ВЫБИТ (" + pi.serverLimit + ")"));
            lore.add(" &#0055ff● &fУ вас в инвентаре: &e" + inInv + " шт.");
            lore.add("&#0055ff&m                              ");
            if (rem > 0) {
                lore.add("&#00FF66[ЛКМ] &fПродать 1 стак (до 64 шт.)");
                lore.add("&#00E5FF[ПКМ] &fПродать всё (до лимита)");
            } else {
                lore.add("&cТовар полностью скуплен до смены ротации!");
            }

            inv.setItem(grid[i], makeItem(pi.mat, pi.displayName, lore, rem > 0 && inInv > 0));
        }

        p.openInventory(inv);
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (!(e.getView().getTopInventory().getHolder() instanceof BuyerHolder)) return;

        e.setCancelled(true);
        if (e.getRawSlot() >= 54) return;

        int slot = e.getRawSlot();
        UUID uuid = p.getUniqueId();

        if (slot == 51) {
            boolean next = !autoSell.getOrDefault(uuid, false);
            autoSell.put(uuid, next);
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, next ? 1.3f : 0.8f);
            openBuyerMenu(p);
            return;
        }

        if (slot == 49) {
            double totalEarned = 0;
            int totalSold = 0;
            for (PoolItem pi : activeMap.values()) {
                int rem = getRemainingServerLimit(pi);
                if (rem <= 0) continue;
                int has = countInInventory(p, pi.mat);
                if (has <= 0) continue;
                int toSell = Math.min(has, rem);
                double earned = sellMaterial(p, pi, toSell);
                if (earned > 0) {
                    totalEarned += earned;
                    totalSold += toSell;
                }
            }
            if (totalSold > 0) {
                p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &#00FF66Вы продали &l" + totalSold + " шт. &#00FF66на сумму &#00E5FF&l" + String.format("%.1f", totalEarned) + "$"));
                openBuyerMenu(p);
            } else {
                p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &cУ вас нет актуальных товаров с биржи или лимиты выбиты!"));
            }
            return;
        }

        ItemStack clicked = e.getCurrentItem();
        if (clicked == null || clicked.getType().isAir()) return;
        PoolItem pi = activeMap.get(clicked.getType());
        if (pi == null) return;

        int rem = getRemainingServerLimit(pi);
        if (rem <= 0) {
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &cОбщий серверный лимит на этот товар уже исчерпан!"));
            return;
        }

        int has = countInInventory(p, pi.mat);
        if (has <= 0) {
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &cУ вас нет этого предмета в инвентаре!"));
            return;
        }

        int maxWant = (e.getClick() == ClickType.RIGHT || e.getClick() == ClickType.SHIFT_RIGHT) ? has : Math.min(64, has);
        int toSell = Math.min(maxWant, rem);
        double earned = sellMaterial(p, pi, toSell);

        if (earned > 0) {
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
            p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &fПродано &#00E5FF" + toSell + " шт. &fза &#00FF66&l" + String.format("%.1f", earned) + "$"));
            openBuyerMenu(p);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAutoPickup(EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        UUID uuid = p.getUniqueId();
        if (!autoSell.getOrDefault(uuid, false)) return;

        ItemStack stack = e.getItem().getItemStack();
        if (stack.hasItemMeta()) return;

        PoolItem pi = activeMap.get(stack.getType());
        if (pi == null) return;

        int rem = getRemainingServerLimit(pi);
        if (rem <= 0) return;

        int amount = stack.getAmount();
        int toSell = Math.min(amount, rem);
        double earned = toSell * getCurrentMarketPrice(pi) * getPlayerMultiplier(uuid);

        depositMoney(p, earned);
        playerXp.put(uuid, playerXp.getOrDefault(uuid, 0.0) + earned);
        serverSold.put(pi.mat, serverSold.getOrDefault(pi.mat, 0) + toSell);

        if (toSell >= amount) {
            e.setCancelled(true);
            e.getItem().remove();
        } else {
            stack.setAmount(amount - toSell);
            e.getItem().setItemStack(stack);
        }

        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.4f, 1.5f);
        p.sendActionBar(color("&#0055ff⚡ &#00FF66+" + String.format("%.1f", earned) + "$ &7(Биржа &#00E5FFx" + String.format("%.2f", getPlayerMultiplier(uuid)) + "&7)"));
    }

    private double sellMaterial(Player p, PoolItem pi, int amountToRemove) {
        int removed = 0;
        ItemStack[] contents = p.getInventory().getContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack is = contents[i];
            if (is == null || is.getType() != pi.mat || is.hasItemMeta()) continue;
            int take = Math.min(is.getAmount(), amountToRemove - removed);
            is.setAmount(is.getAmount() - take);
            if (is.getAmount() <= 0) p.getInventory().setItem(i, null);
            removed += take;
            if (removed >= amountToRemove) break;
        }
        if (removed <= 0) return 0;

        UUID uuid = p.getUniqueId();
        double earned = removed * getCurrentMarketPrice(pi) * getPlayerMultiplier(uuid);
        depositMoney(p, earned);
        playerXp.put(uuid, playerXp.getOrDefault(uuid, 0.0) + earned);
        serverSold.put(pi.mat, serverSold.getOrDefault(pi.mat, 0) + removed);
        return earned;
    }

    private int countInInventory(Player p, Material mat) {
        int total = 0;
        for (ItemStack is : p.getInventory().getContents()) {
            if (is != null && is.getType() == mat && !is.hasItemMeta()) total += is.getAmount();
        }
        return total;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        List<String> list = Arrays.asList(args);
        if (!list.isEmpty()) {
            String sub = list.get(0).toLowerCase();
            if (sub.equals("reload") && sender.hasPermission("mirtime.buyer.admin")) {
                reloadConfig();
                loadPool();
                sender.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &#00FF66Пул товаров в config.yml перезагружен!"));
                return true;
            }
            if (sub.equals("refresh") && sender.hasPermission("mirtime.buyer.admin")) {
                rotateAssortment(true);
                return true;
            }
        }
        if (sender instanceof Player p) openBuyerMenu(p);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length == 1 && sender.hasPermission("mirtime.buyer.admin")) {
            return List.of("reload", "refresh");
        }
        return Collections.emptyList();
    }

    private void loadPlayerData() {
        dataFile = new File(getDataFolder(), "players.yml");
        if (!dataFile.exists()) {
            try { getDataFolder().mkdirs(); dataFile.createNewFile(); } catch (IOException ignored) {}
        }
        dataCfg = YamlConfiguration.loadConfiguration(dataFile);
        for (String key : dataCfg.getKeys(false)) {
            try {
                UUID u = UUID.fromString(key);
                playerXp.put(u, dataCfg.getDouble(key + ".xp", 0.0));
                autoSell.put(u, dataCfg.getBoolean(key + ".auto", false));
            } catch (Exception ignored) {}
        }
    }

    private void savePlayerData() {
        if (dataCfg == null) return;
        for (UUID u : playerXp.keySet()) {
            dataCfg.set(u.toString() + ".xp", playerXp.get(u));
            dataCfg.set(u.toString() + ".auto", autoSell.getOrDefault(u, false));
        }
        try { dataCfg.save(dataFile); } catch (IOException ignored) {}
    }

    private ItemStack makeItem(Material mat, String name, List<String> lore, boolean glow) {
        ItemStack is = new ItemStack(mat);
        ItemMeta m = is.getItemMeta();
        if (m != null) {
            m.setDisplayName(color(name));
            if (lore != null) {
                List<String> l = new ArrayList<>();
                for (String s : lore) l.add(color(s));
                m.setLore(l);
            }
            if (glow) m.addEnchant(Enchantment.UNBREAKING, 1, true);
            m.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS);
            is.setItemMeta(m);
        }
        return is;
    }

    public static String color(String text) {
        if (text == null) return "";
        Matcher m = Pattern.compile("&#([A-Fa-f0-9]{6})").matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            StringBuilder rep = new StringBuilder("§x");
            for (char c : m.group(1).toCharArray()) rep.append('§').append(c);
            m.appendReplacement(sb, rep.toString());
        }
        m.appendTail(sb);
        return ChatColor.translateAlternateColorCodes('&', sb.toString());
    }
}
