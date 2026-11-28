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

    private static final String TITLE_MINE = "&#0055ff&l⛏ &#00E5FF&lСкупщик: Статичный &8| &#00FF66Стр. ";
    private static final String TITLE_MARKET = "&#0055ff&l⚡ &#00E5FF&lСкупщик: Биржа &8| &#00FF66Mir-Time";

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

    public static class MineItem {
        public final Material mat;
        public final String displayName;
        public final double price;

        public MineItem(Material mat, String displayName, double price) {
            this.mat = mat;
            this.displayName = displayName;
            this.price = price;
        }
    }

    public static class BuyerHolder implements InventoryHolder {
        public final boolean isMineTab;
        public final int page;
        private Inventory inv;

        public BuyerHolder(boolean isMineTab, int page) {
            this.isMineTab = isMineTab;
            this.page = page;
        }

        @Override public Inventory getInventory() { return inv; }
        public void setInventory(Inventory inv) { this.inv = inv; }
    }

    private final Map<Material, MineItem> mineMap = new LinkedHashMap<>();
    private final List<PoolItem> pool = new ArrayList<>();
    private final Map<Material, PoolItem> activeMap = new LinkedHashMap<>();
    private final Map<Material, Integer> serverSold = new HashMap<>();

    private final Map<UUID, Double> playerXp = new HashMap<>();
    private final Map<UUID, Boolean> autoSellAll = new HashMap<>();
    private final Map<UUID, Set<Material>> autoSellItems = new HashMap<>();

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
        loadItems();
        loadPlayerData();
        rotateAssortment(false);

        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (System.currentTimeMillis() >= nextRotationTime) {
                rotateAssortment(true);
            }
        }, 200L, 200L);

        Bukkit.getScheduler().runTaskTimer(this, this::scanInventoriesForAutoSell, 30L, 30L);

        if (getCommand("buyer") != null) {
            getCommand("buyer").setExecutor(this);
            getCommand("buyer").setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("MirTimeBuyer v3.1 (Авто-скупка по инвентарю + 48 статичных товаров) запущен!");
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

    private void loadItems() {
        mineMap.clear();
        ConfigurationSection mineSec = getConfig().getConfigurationSection("infinite-mine");
        if (mineSec != null) {
            for (String matName : mineSec.getKeys(false)) {
                Material mat = Material.matchMaterial(matName);
                if (mat == null) continue;
                String name = mineSec.getString(matName + ".name", mat.name());
                double price = mineSec.getDouble(matName + ".price", 5.0);
                mineMap.put(mat, new MineItem(mat, name, price));
            }
        }

        pool.clear();
        ConfigurationSection sec = getConfig().getConfigurationSection("pool");
        if (sec != null) {
            for (String matName : sec.getKeys(false)) {
                Material mat = Material.matchMaterial(matName);
                if (mat == null) continue;
                String name = sec.getString(matName + ".name", mat.name());
                double base = sec.getDouble(matName + ".base-price", 35.0);
                double min = sec.getDouble(matName + ".min-price", base * 0.4);
                int limit = sec.getInt(matName + ".server-limit", 1280);
                pool.add(new PoolItem(mat, name, base, min, limit));
            }
        }
    }

    public void rotateAssortment(boolean announce) {
        activeMap.clear();
        serverSold.clear();

        List<PoolItem> copy = new ArrayList<>(pool);
        Collections.shuffle(copy);
        int count = Math.min(28, Math.max(1, getConfig().getInt("settings.active-items-count", 14)));

        for (int i = 0; i < Math.min(count, copy.size()); i++) {
            PoolItem pi = copy.get(i);
            activeMap.put(pi.mat, pi);
        }

        long mins = Math.max(1, getConfig().getLong("settings.rotation-minutes", 30));
        nextRotationTime = System.currentTimeMillis() + mins * 60_000L;

        if (announce) {
            Bukkit.broadcastMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &#00FF66Ассортимент биржи обновлён! &fСтатичная скупка и &#00E5FF" + activeMap.size() + " товаров &fждут в &#00FF66/buyer"));
        }
    }
    public int getLevel(UUID uuid) {
        double xp = playerXp.getOrDefault(uuid, 0.0);
        double perLvl = Math.max(1000.0, getConfig().getDouble("settings.xp-per-level", 25000.0));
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

    public boolean isItemAutoEnabled(UUID uuid, Material mat) {
        if (autoSellAll.getOrDefault(uuid, false)) return true;
        Set<Material> set = autoSellItems.get(uuid);
        return set != null && set.contains(mat);
    }

    public void openBuyerMenu(Player p, boolean isMineTab, int page) {
        int[] grid = {10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25, 28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43};
        int perPage = grid.length;

        List<MineItem> mineList = new ArrayList<>(mineMap.values());
        int totalPages = Math.max(1, (int) Math.ceil((double) mineList.size() / perPage));
        int safePage = Math.max(0, Math.min(page, totalPages - 1));

        BuyerHolder holder = new BuyerHolder(isMineTab, safePage);
        String title = isMineTab ? (TITLE_MINE + (safePage + 1) + "/" + totalPages) : TITLE_MARKET;
        Inventory inv = Bukkit.createInventory(holder, 54, color(title));
        holder.setInventory(inv);

        ItemStack blue = makeItem(Material.BLUE_STAINED_GLASS_PANE, "&#0055ff▪", null, false);
        ItemStack cyan = makeItem(Material.LIGHT_BLUE_STAINED_GLASS_PANE, "&#00E5FF▫", null, false);
        ItemStack dark = makeItem(Material.BLACK_STAINED_GLASS_PANE, " ", null, false);

        for (int i = 0; i < 54; i++) inv.setItem(i, dark);
        for (int s : new int[]{0, 1, 7, 8, 9, 17, 18, 26, 27, 35, 36, 44, 45, 53}) inv.setItem(s, blue);
        for (int s : new int[]{2, 4, 6, 46, 52}) inv.setItem(s, cyan);

        inv.setItem(3, makeItem(Material.NETHERITE_PICKAXE,
                isMineTab ? "&#00FF66&l⛏ СТАТИЧНАЯ СКУПКА [АКТИВНО]" : "&#00E5FF&l⛏ СТАТИЧНАЯ СКУПКА",
                List.of(
                        "&7Постоянная скупка 48 видов ресурсов",
                        "&7(шахта, дерево, лут) без лимитов!",
                        "",
                        isMineTab ? "&#00FF66✔ Вы сейчас в этом разделе" : "&#00E5FF➥ Нажмите&f, чтобы перейти!"
                ), isMineTab));

        long minsLeft = Math.max(1, (nextRotationTime - System.currentTimeMillis()) / 60_000L);
        inv.setItem(5, makeItem(Material.CLOCK,
                !isMineTab ? "&#00FF66&l⚡ ДИНАМИЧЕСКАЯ БИРЖА [АКТИВНО]" : "&#00E5FF&l⚡ ДИНАМИЧЕСКАЯ БИРЖА",
                List.of(
                        "&7Сменяемые редкие товары с высокой ценой.",
                        "&7До обновления ассортимента: &#00FF66" + minsLeft + " мин.",
                        "",
                        !isMineTab ? "&#00FF66✔ Вы сейчас в этом разделе" : "&#00E5FF➥ Нажмите&f, чтобы перейти!"
                ), !isMineTab));

        UUID uuid = p.getUniqueId();
        int lvl = getLevel(uuid);
        double mult = getPlayerMultiplier(uuid);
        double xp = playerXp.getOrDefault(uuid, 0.0);
        double perLvl = Math.max(1000.0, getConfig().getDouble("settings.xp-per-level", 25000.0));
        int maxLvl = Math.max(1, getConfig().getInt("settings.max-level", 10));

        if (isMineTab && totalPages > 1) {
            if (safePage > 0) {
                inv.setItem(46, makeItem(Material.ARROW, "&#00E5FF&l⬅ Предыдущая страница", List.of("&7Перейти на стр. " + safePage), false));
            }
            if (safePage < totalPages - 1) {
                inv.setItem(52, makeItem(Material.ARROW, "&#00E5FF&lСледующая страница ➡", List.of("&7Перейти на стр. " + (safePage + 2)), false));
            }
        }
        String nextLvlText = (lvl >= maxLvl)
                ? "&#FFD700Максимальный уровень достигнут!"
                : "&7До Ур. " + (lvl + 1) + ": &#00FF66" + String.format("%.0f", (lvl * perLvl) - xp) + "$";
        inv.setItem(47, makeItem(Material.EXPERIENCE_BOTTLE, "&#0055ff&l⚡ &#00E5FF&lВАШ УРОВЕНЬ: &#00FF66" + lvl + " УР.", List.of(
                "&7Личный бонус к цене: &#00FF66&lx" + String.format("%.2f", mult),
                nextLvlText
        ), true));

        inv.setItem(49, makeItem(Material.EMERALD_BLOCK, "&#00FF66&l💰 ПРОДАТЬ ВСЁ ИЗ ИНВЕНТАРЯ", List.of(
                "&7Сдать сразу все подходящие предметы",
                isMineTab ? "&7из &f«Статичной Скупки» &7(все страницы)!" : "&7из &f«Динамической Биржи»&7!",
                "",
                "&#00FF66➥ Нажмите&f, чтобы продать всё!"
        ), true));

        boolean isAllAuto = autoSellAll.getOrDefault(uuid, false);
        int selectedCount = autoSellItems.getOrDefault(uuid, Collections.emptySet()).size();
        inv.setItem(51, makeItem(
                isAllAuto ? Material.LIME_DYE : (selectedCount > 0 ? Material.LIGHT_BLUE_DYE : Material.GRAY_DYE),
                isAllAuto ? "&#00FF66&l✔ АВТО-СКУПКА: ВСЁ СРАЗУ" : (selectedCount > 0 ? "&#00E5FF&l⚙ АВТО-СКУПКА: ВЫБРАНО (" + selectedCount + ")" : "&c&l✖ АВТО-СКУПКА: ВЫКЛЮЧЕНА"),
                List.of(
                        "&7Мгновенно продаёт добытые ресурсы",
                        "&7при подборе с земли и из инвентаря!",
                        "",
                        " &#0055ff● &fОбщий режим: " + (isAllAuto ? "&#00FF66ВСЁ ВКЛЮЧЕНО" : "&7выкл"),
                        " &#0055ff● &fТочечно выбрано предметов: &#00E5FF" + selectedCount + " шт.",
                        " &8(Нажмите Shift+ЛКМ по предмету для выбора)",
                        "",
                        "&#00E5FF➥ ЛКМ&f — вкл/выкл авто-скупку на ВСЁ!"
                ), isAllAuto || selectedCount > 0
        ));

        if (isMineTab) {
            int startIdx = safePage * perPage;
            for (int i = 0; i < perPage; i++) {
                int idx = startIdx + i;
                if (idx >= mineList.size()) break;
                MineItem mi = mineList.get(idx);
                double final1 = mi.price * mult;
                int inInv = countInInventory(p, mi.mat);
                boolean itemAuto = isItemAutoEnabled(uuid, mi.mat);

                List<String> lore = List.of(
                        "&#0055ff&m                              ",
                        " &#0055ff● &fСтатус: &#00FF66∞ Статичная скупка",
                        " &#0055ff● &fАвто-скупка предмета: " + (itemAuto ? "&#00FF66&lВКЛ ✔" : "&7выкл"),
                        " &#0055ff● &fВаша цена (1 шт.): &#00FF66" + String.format("%.1f", final1) + "$",
                        " &#0055ff● &fЗа стак (64 шт.): &#00FF66" + String.format("%.0f", final1 * 64) + "$",
                        " &#0055ff● &fУ вас в инвентаре: &e" + inInv + " шт.",
                        "&#0055ff&m                              ",
                        "&#00FF66[ЛКМ] &fПродать 1 стак (до 64 шт.)",
                        "&#00E5FF[ПКМ] &fПродать всё из инвентаря",
                        "&#FFD700[Shift + ЛКМ] &fВкл/Выкл авто-скупку предмета"
                );
                inv.setItem(grid[i], makeItem(mi.mat, mi.displayName + (itemAuto ? " &#00FF66[АВТО]" : ""), lore, itemAuto || inInv > 0));
            }
        } else {
            List<PoolItem> items = new ArrayList<>(activeMap.values());
            for (int i = 0; i < Math.min(items.size(), grid.length); i++) {
                PoolItem pi = items.get(i);
                int sold = serverSold.getOrDefault(pi.mat, 0);
                int rem = getRemainingServerLimit(pi);
                double market1 = getCurrentMarketPrice(pi);
                double final1 = market1 * mult;
                int demandPct = (int) Math.round((market1 / pi.basePrice) * 100.0);
                int inInv = countInInventory(p, pi.mat);
                boolean itemAuto = isItemAutoEnabled(uuid, pi.mat);

                String trendColor = demandPct >= 90 ? "&#00FF66" : (demandPct >= 65 ? "&e" : "&c");
                List<String> lore = new ArrayList<>();
                lore.add("&#0055ff&m                              ");
                lore.add(" &#0055ff● &fКурс биржи: " + trendColor + demandPct + "% &8(база: " + String.format("%.0f", pi.basePrice) + "$)");
                lore.add(" &#0055ff● &fАвто-скупка предмета: " + (itemAuto ? "&#00FF66&lВКЛ ✔" : "&7выкл"));
                lore.add(" &#0055ff● &fВаша цена (1 шт.): &#00FF66" + String.format("%.1f", final1) + "$");
                lore.add(" &#0055ff● &fЗа стак (64 шт.): &#00FF66" + String.format("%.0f", final1 * 64) + "$");
                lore.add(" &#0055ff● &fСдано сервером: " + (rem > 0 ? "&#00E5FF" + sold + " / " + pi.serverLimit + " шт." : "&c&lЛИМИТ ВЫБИТ (" + pi.serverLimit + ")"));
                lore.add(" &#0055ff● &fУ вас в инвентаре: &e" + inInv + " шт.");
                lore.add("&#0055ff&m                              ");
                if (rem > 0) {
                    lore.add("&#00FF66[ЛКМ] &fПродать 1 стак (до 64 шт.)");
                    lore.add("&#00E5FF[ПКМ] &fПродать всё (до лимита)");
                    lore.add("&#FFD700[Shift + ЛКМ] &fВкл/Выкл авто-скупку предмета");
                } else {
                    lore.add("&cТовар полностью скуплен до смены ротации!");
                }
                inv.setItem(grid[i], makeItem(pi.mat, pi.displayName + (itemAuto ? " &#00FF66[АВТО]" : ""), lore, rem > 0 && (itemAuto || inInv > 0)));
            }
        }

        p.openInventory(inv);
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (!(e.getView().getTopInventory().getHolder() instanceof BuyerHolder holder)) return;

        e.setCancelled(true);
        if (e.getRawSlot() >= 54) return;

        int slot = e.getRawSlot();
        UUID uuid = p.getUniqueId();
        boolean isMine = holder.isMineTab;
        int page = holder.page;

        if (slot == 3) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
            openBuyerMenu(p, true, 0);
            return;
        }
        if (slot == 5) {
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
            openBuyerMenu(p, false, 0);
            return;
        }
        if (slot == 46 && isMine && page > 0) {
            p.playSound(p.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 1f, 1.2f);
            openBuyerMenu(p, true, page - 1);
            return;
        }
        if (slot == 52 && isMine) {
            p.playSound(p.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 1f, 1.2f);
            openBuyerMenu(p, true, page + 1);
            return;
        }

        if (slot == 51) {
            boolean next = !autoSellAll.getOrDefault(uuid, false);
            autoSellAll.put(uuid, next);
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, next ? 1.3f : 0.8f);
            openBuyerMenu(p, isMine, page);
            return;
        }

        if (slot == 49) {
            double totalEarned = 0;
            int totalSold = 0;

            if (isMine) {
                for (MineItem mi : mineMap.values()) {
                    int has = countInInventory(p, mi.mat);
                    if (has <= 0) continue;
                    double earned = sellGeneric(p, mi.mat, has, mi.price, false);
                    if (earned > 0) {
                        totalEarned += earned;
                        totalSold += has;
                    }
                }
            } else {
                for (PoolItem pi : activeMap.values()) {
                    int rem = getRemainingServerLimit(pi);
                    if (rem <= 0) continue;
                    int has = countInInventory(p, pi.mat);
                    if (has <= 0) continue;
                    int toSell = Math.min(has, rem);
                    double earned = sellGeneric(p, pi.mat, toSell, getCurrentMarketPrice(pi), true);
                    if (earned > 0) {
                        totalEarned += earned;
                        totalSold += toSell;
                    }
                }
            }

            if (totalSold > 0) {
                p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &#00FF66Вы продали &l" + totalSold + " шт. &#00FF66на сумму &#00E5FF&l" + String.format("%.0f", totalEarned) + "$"));
                openBuyerMenu(p, isMine, page);
            } else {
                p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &cУ вас нет подходящих ресурсов в инвентаре!"));
            }
            return;
        }

        ItemStack clicked = e.getCurrentItem();
        if (clicked == null || clicked.getType().isAir()) return;
        Material mat = clicked.getType();
        if ((isMine && !mineMap.containsKey(mat)) || (!isMine && !activeMap.containsKey(mat))) return;

        if (e.getClick() == ClickType.SHIFT_LEFT || e.getClick() == ClickType.MIDDLE) {
            Set<Material> set = autoSellItems.computeIfAbsent(uuid, k -> new HashSet<>());
            if (set.contains(mat)) {
                set.remove(mat);
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.8f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lАВТО-СКУПКА &8» &cВыключена &fдля предмета &e" + mat.name()));
            } else {
                set.add(mat);
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.4f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lАВТО-СКУПКА &8» &#00FF66Включена &fдля предмета &e" + mat.name()));
            }
            openBuyerMenu(p, isMine, page);
            return;
        }

        int has = countInInventory(p, mat);
        if (has <= 0) {
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &cУ вас нет этого предмета в инвентаре!"));
            return;
        }

        int maxWant = (e.getClick() == ClickType.RIGHT || e.getClick() == ClickType.SHIFT_RIGHT) ? has : Math.min(64, has);

        if (isMine) {
            MineItem mi = mineMap.get(mat);
            double earned = sellGeneric(p, mat, maxWant, mi.price, false);
            if (earned > 0) {
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
                p.sendMessage(color("&#0055ff&l⛏ &#00E5FF&lСТАТИЧНЫЙ &8» &fПродано &#00E5FF" + maxWant + " шт. &fза &#00FF66&l" + String.format("%.0f", earned) + "$"));
                openBuyerMenu(p, true, page);
            }
        } else {
            PoolItem pi = activeMap.get(mat);
            int rem = getRemainingServerLimit(pi);
            if (rem <= 0) {
                p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &cЛимит биржи на этот товар исчерпан!"));
                return;
            }
            int toSell = Math.min(maxWant, rem);
            double earned = sellGeneric(p, mat, toSell, getCurrentMarketPrice(pi), true);
            if (earned > 0) {
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
                p.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lБИРЖА &8» &fПродано &#00E5FF" + toSell + " шт. &fза &#00FF66&l" + String.format("%.0f", earned) + "$"));
                openBuyerMenu(p, false, 0);
            }
        }
    }
    private void scanInventoriesForAutoSell() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof BuyerHolder) continue;
            UUID uuid = p.getUniqueId();
            boolean isAll = autoSellAll.getOrDefault(uuid, false);
            Set<Material> selected = autoSellItems.get(uuid);
            if (!isAll && (selected == null || selected.isEmpty())) continue;

            double totalEarned = 0;
            ItemStack[] contents = p.getInventory().getStorageContents();
            for (int i = 0; i < contents.length; i++) {
                ItemStack is = contents[i];
                if (is == null || is.getType().isAir() || is.hasItemMeta()) continue;
                Material mat = is.getType();
                if (!isItemAutoEnabled(uuid, mat)) continue;

                int amt = is.getAmount();
                MineItem mi = mineMap.get(mat);
                if (mi != null) {
                    p.getInventory().setItem(i, null);
                    double earned = amt * mi.price * getPlayerMultiplier(uuid);
                    totalEarned += earned;
                    continue;
                }

                PoolItem pi = activeMap.get(mat);
                if (pi != null) {
                    int rem = getRemainingServerLimit(pi);
                    if (rem <= 0) continue;
                    int toSell = Math.min(amt, rem);
                    if (toSell >= amt) {
                        p.getInventory().setItem(i, null);
                    } else {
                        is.setAmount(amt - toSell);
                    }
                    serverSold.put(mat, serverSold.getOrDefault(mat, 0) + toSell);
                    double earned = toSell * getCurrentMarketPrice(pi) * getPlayerMultiplier(uuid);
                    totalEarned += earned;
                }
            }

            if (totalEarned > 0) {
                depositMoney(p, totalEarned);
                playerXp.put(uuid, playerXp.getOrDefault(uuid, 0.0) + totalEarned);
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.4f, 1.5f);
                p.sendActionBar(color("&#0055ff⛏ &#00FF66+" + String.format("%.0f", totalEarned) + "$ &7(Авто-скупка из инвентаря &#00E5FFx" + String.format("%.2f", getPlayerMultiplier(uuid)) + "&7)"));
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAutoPickup(EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        UUID uuid = p.getUniqueId();

        ItemStack stack = e.getItem().getItemStack();
        if (stack.hasItemMeta()) return;
        Material mat = stack.getType();
        if (!isItemAutoEnabled(uuid, mat)) return;

        int amount = stack.getAmount();

        MineItem mi = mineMap.get(mat);
        if (mi != null) {
            double earned = amount * mi.price * getPlayerMultiplier(uuid);
            depositMoney(p, earned);
            playerXp.put(uuid, playerXp.getOrDefault(uuid, 0.0) + earned);
            e.setCancelled(true);
            e.getItem().remove();
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.4f, 1.5f);
            p.sendActionBar(color("&#0055ff⛏ &#00FF66+" + String.format("%.0f", earned) + "$ &7(Авто-скупка &#00E5FFx" + String.format("%.2f", getPlayerMultiplier(uuid)) + "&7)"));
            return;
        }

        PoolItem pi = activeMap.get(mat);
        if (pi == null) return;
        int rem = getRemainingServerLimit(pi);
        if (rem <= 0) return;

        int toSell = Math.min(amount, rem);
        double earned = toSell * getCurrentMarketPrice(pi) * getPlayerMultiplier(uuid);
        depositMoney(p, earned);
        playerXp.put(uuid, playerXp.getOrDefault(uuid, 0.0) + earned);
        serverSold.put(mat, serverSold.getOrDefault(mat, 0) + toSell);

        if (toSell >= amount) {
            e.setCancelled(true);
            e.getItem().remove();
        } else {
            stack.setAmount(amount - toSell);
            e.getItem().setItemStack(stack);
        }

        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.4f, 1.5f);
        p.sendActionBar(color("&#0055ff⚡ &#00FF66+" + String.format("%.0f", earned) + "$ &7(Биржа &#00E5FFx" + String.format("%.2f", getPlayerMultiplier(uuid)) + "&7)"));
    }

    private double sellGeneric(Player p, Material mat, int amountToRemove, double unitPrice, boolean trackLimit) {
        int removed = 0;
        ItemStack[] contents = p.getInventory().getContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack is = contents[i];
            if (is == null || is.getType() != mat || is.hasItemMeta()) continue;
            int take = Math.min(is.getAmount(), amountToRemove - removed);
            is.setAmount(is.getAmount() - take);
            if (is.getAmount() <= 0) p.getInventory().setItem(i, null);
            removed += take;
            if (removed >= amountToRemove) break;
        }
        if (removed <= 0) return 0;

        UUID uuid = p.getUniqueId();
        double earned = removed * unitPrice * getPlayerMultiplier(uuid);
        depositMoney(p, earned);
        playerXp.put(uuid, playerXp.getOrDefault(uuid, 0.0) + earned);
        if (trackLimit) {
            serverSold.put(mat, serverSold.getOrDefault(mat, 0) + removed);
        }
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
                loadItems();
                sender.sendMessage(color("&#0055ff&l⚡ &#00E5FF&lСКУПЩИК &8» &#00FF66Конфигурация перезагружена!"));
                return true;
            }
            if (sub.equals("refresh") && sender.hasPermission("mirtime.buyer.admin")) {
                rotateAssortment(true);
                return true;
            }
        }
        if (sender instanceof Player p) openBuyerMenu(p, true, 0);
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
                autoSellAll.put(u, dataCfg.getBoolean(key + ".auto-all", false));
                List<String> mats = dataCfg.getStringList(key + ".auto-items");
                Set<Material> set = new HashSet<>();
                for (String mName : mats) {
                    Material m = Material.matchMaterial(mName);
                    if (m != null) set.add(m);
                }
                if (!set.isEmpty()) autoSellItems.put(u, set);
            } catch (Exception ignored) {}
        }
    }

    private void savePlayerData() {
        if (dataCfg == null) return;
        Set<UUID> allUsers = new HashSet<>();
        allUsers.addAll(playerXp.keySet());
        allUsers.addAll(autoSellAll.keySet());
        allUsers.addAll(autoSellItems.keySet());

        for (UUID u : allUsers) {
            dataCfg.set(u.toString() + ".xp", playerXp.getOrDefault(u, 0.0));
            dataCfg.set(u.toString() + ".auto-all", autoSellAll.getOrDefault(u, false));
            List<String> list = new ArrayList<>();
            for (Material m : autoSellItems.getOrDefault(u, Collections.emptySet())) {
                list.add(m.name());
            }
            dataCfg.set(u.toString() + ".auto-items", list);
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
