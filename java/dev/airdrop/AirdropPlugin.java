package dev.airdrop;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.ShulkerBox;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionType;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Airdrop: раз в 1,5 часа в случайном месте обычного мира появляется аирдроп (неломаемый фиолетовый шалкер с лутом).
 * За 5 минут до появления всем игрокам приходит объявление с координатами, через 15 минут аирдроп исчезает.
 * Тип выбирается по шансам: мифический 1%, легендарный 4%, эпический 15%, редкий 30%, необычный 50%.
 * Если на сервере нет игроков, аирдроп не появляется.
 */
public final class AirdropPlugin extends JavaPlugin implements Listener, TabCompleter {

    // ---- настройки ----
    private static final long INTERVAL_TICKS = 90L * 60 * 20;   // раз в 1,5 часа
    private static final long WARNING_TICKS = 5L * 60 * 20;     // объявление за 5 минут до появления
    private static final long LIFETIME_TICKS = 15L * 60 * 20;   // живёт 15 минут
    private static final int RANGE = 10_000;                    // от -10000 до +10000 по X и Z от точки возрождения
    private static final int MAX_ATTEMPTS = 60;                 // попыток найти подходящее место

    private enum AirdropType {
        MYTHIC("mythic", "Мифический", NamedTextColor.RED, 1),
        LEGENDARY("legendary", "Легендарный", NamedTextColor.GOLD, 4),
        EPIC("epic", "Эпический", NamedTextColor.DARK_PURPLE, 15),
        RARE("rare", "Редкий", NamedTextColor.AQUA, 30),
        UNCOMMON("uncommon", "Необычный", NamedTextColor.GRAY, 50);

        final String id;
        final String display;
        final TextColor color;
        final int weight;

        AirdropType(String id, String display, TextColor color, int weight) {
            this.id = id;
            this.display = display;
            this.color = color;
            this.weight = weight;
        }

        static AirdropType byId(String s) {
            for (AirdropType t : values()) if (t.id.equalsIgnoreCase(s)) return t;
            return null;
        }
    }

    private static final class ActiveDrop {
        final Location loc;
        final AirdropType type;
        BukkitTask removal;

        ActiveDrop(Location loc, AirdropType type) {
            this.loc = loc;
            this.type = type;
        }
    }

    private final Map<String, ActiveDrop> active = new HashMap<>();
    private File activeFile;

    @Override
    public void onEnable() {
        activeFile = new File(getDataFolder(), "active.yml");
        cleanupLeftovers();
        Bukkit.getPluginManager().registerEvents(this, this);
        var cmd = getCommand("airdrop");
        if (cmd != null) cmd.setTabCompleter(this);
        Bukkit.getScheduler().runTaskTimer(this, () -> startCycle(null, false), INTERVAL_TICKS, INTERVAL_TICKS);
        getLogger().info("Airdrop включён.");
    }

    @Override
    public void onDisable() {
        for (ActiveDrop d : new ArrayList<>(active.values())) removeDrop(d);
    }

    // ------------------------------------------------------------------
    // Цикл: выбор типа и места, объявление, появление
    // ------------------------------------------------------------------

    private World mainWorld() {
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == World.Environment.NORMAL) return w;
        }
        return null;
    }

    private AirdropType roll() {
        int total = 0;
        for (AirdropType t : AirdropType.values()) total += t.weight;
        int r = ThreadLocalRandom.current().nextInt(total);
        for (AirdropType t : AirdropType.values()) {
            r -= t.weight;
            if (r < 0) return t;
        }
        return AirdropType.UNCOMMON;
    }

    /** immediate = true: без объявления за 5 минут, аирдроп появляется сразу (для проверки). */
    private void startCycle(AirdropType forced, boolean immediate) {
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            getLogger().info("На сервере нет игроков, аирдроп не появляется.");
            return;
        }
        World w = mainWorld();
        if (w == null) {
            getLogger().warning("Не найден обычный мир.");
            return;
        }
        AirdropType type = forced != null ? forced : roll();

        findSpot(w, MAX_ATTEMPTS, spot -> {
            if (spot == null) {
                getLogger().warning("Не удалось найти подходящее место для аирдропа.");
                return;
            }
            if (immediate) {
                placeDrop(type, spot);
                return;
            }
            announceSoon(type, spot);
            Bukkit.getScheduler().runTaskLater(this, () -> spawnPlanned(type, spot), WARNING_TICKS);
        });
    }

    /** Через 5 минут: проверяем игроков, заново находим поверхность в этом месте и ставим шалкер. */
    private void spawnPlanned(AirdropType type, Location planned) {
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            getLogger().info("К моменту появления на сервере нет игроков, аирдроп отменён.");
            return;
        }
        World w = planned.getWorld();
        int x = planned.getBlockX();
        int z = planned.getBlockZ();
        w.getChunkAtAsync(x >> 4, z >> 4, true).thenAccept(chunk ->
                Bukkit.getScheduler().runTask(this, () -> {
                    Block spot = surfaceSpot(w, x, z);
                    if (spot != null) {
                        placeDrop(type, spot.getLocation());
                    } else {
                        // Рельеф изменился (построили что-то): ищем новое место.
                        findSpot(w, MAX_ATTEMPTS, loc -> {
                            if (loc != null) placeDrop(type, loc);
                        });
                    }
                })
        ).exceptionally(ex -> {
            getLogger().warning("Не удалось загрузить чанк для аирдропа: " + ex.getMessage());
            return null;
        });
    }

    // ------------------------------------------------------------------
    // Поиск места на поверхности
    // ------------------------------------------------------------------

    private void findSpot(World w, int attempts, Consumer<Location> done) {
        if (attempts <= 0) {
            done.accept(null);
            return;
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        Location center = w.getSpawnLocation();
        int x = center.getBlockX() + rnd.nextInt(-RANGE, RANGE + 1);
        int z = center.getBlockZ() + rnd.nextInt(-RANGE, RANGE + 1);

        if (!w.getWorldBorder().isInside(new Location(w, x, 64, z))) {
            findSpot(w, attempts - 1, done);
            return;
        }
        w.getChunkAtAsync(x >> 4, z >> 4, true).thenAccept(chunk ->
                Bukkit.getScheduler().runTask(this, () -> {
                    Block spot = surfaceSpot(w, x, z);
                    if (spot == null) findSpot(w, attempts - 1, done);
                    else done.accept(spot.getLocation());
                })
        ).exceptionally(ex -> {
            Bukkit.getScheduler().runTask(this, () -> findSpot(w, attempts - 1, done));
            return null;
        });
    }

    /**
     * Блок, в который ставится шалкер: свободный блок над самой верхней твёрдой поверхностью.
     * Вода, лава, деревья над головой и т.п. не подходят (возвращает null).
     */
    private Block surfaceSpot(World w, int x, int z) {
        Block top = w.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        if (top.isLiquid() || !top.getType().isSolid()) return null;
        Block above = top.getRelative(BlockFace.UP);
        if (!(above.getType().isAir() || above.isReplaceable())) return null;
        if (above.getY() >= w.getMaxHeight() - 2) return null;
        return above;
    }

    // ------------------------------------------------------------------
    // Объявления
    // ------------------------------------------------------------------

    private void announceSoon(AirdropType type, Location loc) {
        String coords = "X: " + loc.getBlockX() + ", Z: " + loc.getBlockZ();
        Component line = Component.text("[Аирдроп] ", type.color, TextDecoration.BOLD)
                .append(Component.text(type.display + " аирдроп появится через 5 минут! " + coords, type.color));
        Bukkit.broadcast(line);
        showTitleToAll(type, "Через 5 минут. " + coords);
    }

    private void announceSpawned(AirdropType type, Location loc) {
        String coords = "X: " + loc.getBlockX() + ", Y: " + loc.getBlockY() + ", Z: " + loc.getBlockZ();
        Component line = Component.text("[Аирдроп] ", type.color, TextDecoration.BOLD)
                .append(Component.text(type.display + " аирдроп появился! " + coords
                        + ". Он исчезнет через 15 минут.", type.color));
        Bukkit.broadcast(line);
        showTitleToAll(type, "Появился! " + coords);
    }

    private void showTitleToAll(AirdropType type, String subtitle) {
        Title title = Title.title(
                Component.text(type.display + " аирдроп", type.color, TextDecoration.BOLD),
                Component.text(subtitle, type.color),
                Title.Times.times(Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofSeconds(1)));
        for (Player p : Bukkit.getOnlinePlayers()) p.showTitle(title);
    }

    // ------------------------------------------------------------------
    // Появление и исчезновение шалкера
    // ------------------------------------------------------------------

    private static String key(Block b) {
        return b.getWorld().getUID() + ":" + b.getX() + "," + b.getY() + "," + b.getZ();
    }

    private boolean isDrop(Block b) {
        return b != null && b.getType() == Material.PURPLE_SHULKER_BOX && active.containsKey(key(b));
    }

    private void placeDrop(AirdropType type, Location loc) {
        Block block = loc.getBlock();
        block.setType(Material.PURPLE_SHULKER_BOX, false);
        if (!(block.getState() instanceof ShulkerBox box)) {
            getLogger().warning("Не удалось поставить шалкер.");
            return;
        }
        Inventory inv = box.getSnapshotInventory();
        List<ItemStack> loot = buildLoot(type);
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < inv.getSize(); i++) slots.add(i);
        Collections.shuffle(slots);
        for (int i = 0; i < loot.size() && i < slots.size(); i++) {
            inv.setItem(slots.get(i), loot.get(i));
        }
        box.update();

        ActiveDrop drop = new ActiveDrop(block.getLocation(), type);
        drop.removal = Bukkit.getScheduler().runTaskLater(this, () -> removeDrop(drop), LIFETIME_TICKS);
        active.put(key(block), drop);
        saveActive();
        announceSpawned(type, block.getLocation());
    }

    private void removeDrop(ActiveDrop d) {
        if (d.removal != null) d.removal.cancel();
        Block b = d.loc.getBlock();
        if (b.getState() instanceof ShulkerBox box) {
            Inventory inv = box.getInventory();
            for (HumanEntity h : new ArrayList<>(inv.getViewers())) h.closeInventory();
            inv.clear();
        }
        if (b.getType() == Material.PURPLE_SHULKER_BOX) b.setType(Material.AIR, false);
        active.remove(key(b));
        saveActive();
    }

    // ------------------------------------------------------------------
    // Сохранение активных аирдропов (чтобы после сбоя убрать оставшиеся шалкеры)
    // ------------------------------------------------------------------

    private void saveActive() {
        YamlConfiguration cfg = new YamlConfiguration();
        List<String> list = new ArrayList<>();
        for (ActiveDrop d : active.values()) {
            list.add(d.loc.getWorld().getUID() + ";" + d.loc.getBlockX() + ";" + d.loc.getBlockY() + ";" + d.loc.getBlockZ());
        }
        cfg.set("drops", list);
        try {
            getDataFolder().mkdirs();
            cfg.save(activeFile);
        } catch (IOException ex) {
            getLogger().severe("Не удалось сохранить active.yml: " + ex.getMessage());
        }
    }

    private void cleanupLeftovers() {
        if (!activeFile.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(activeFile);
        for (String s : cfg.getStringList("drops")) {
            try {
                String[] p = s.split(";");
                World w = Bukkit.getWorld(java.util.UUID.fromString(p[0]));
                if (w == null) continue;
                Block b = w.getBlockAt(Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]));
                if (b.getState() instanceof ShulkerBox box) box.getInventory().clear();
                if (b.getType() == Material.PURPLE_SHULKER_BOX) b.setType(Material.AIR, false);
            } catch (RuntimeException ignored) {
                // повреждённая запись - пропускаем
            }
        }
        activeFile.delete();
    }

    // ------------------------------------------------------------------
    // Шалкер нельзя сломать, взорвать или сдвинуть
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBreak(BlockBreakEvent e) {
        if (isDrop(e.getBlock())) {
            e.setCancelled(true);
            e.getPlayer().sendActionBar(Component.text("Аирдроп нельзя сломать, только открыть", NamedTextColor.RED));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(this::isDrop);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(this::isDrop);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        for (Block b : e.getBlocks()) {
            if (isDrop(b)) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        for (Block b : e.getBlocks()) {
            if (isDrop(b)) {
                e.setCancelled(true);
                return;
            }
        }
    }

    /** Воронки не могут вытаскивать вещи из аирдропа или класть в него. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHopper(InventoryMoveItemEvent e) {
        Location from = e.getSource().getLocation();
        Location to = e.getDestination().getLocation();
        if ((from != null && isDrop(from.getBlock())) || (to != null && isDrop(to.getBlock()))) {
            e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------
    // Лут
    // ------------------------------------------------------------------

    private ItemStack ench(Material m, Object... kv) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            meta.addEnchant((Enchantment) kv[i], (Integer) kv[i + 1], true);
        }
        it.setItemMeta(meta);
        return it;
    }

    private ItemStack potion(PotionType type) {
        ItemStack it = new ItemStack(Material.POTION);
        PotionMeta meta = (PotionMeta) it.getItemMeta();
        meta.setBasePotionType(type);
        it.setItemMeta(meta);
        return it;
    }

    /** Медная броня есть только в новых версиях; если материала нет, подставляется кожаная. */
    private Material copper(String piece, Material fallback) {
        Material m = Material.matchMaterial("COPPER_" + piece);
        return m != null ? m : fallback;
    }

    private List<ItemStack> buildLoot(AirdropType type) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        List<ItemStack> loot = new ArrayList<>();
        Enchantment prot = Enchantment.PROTECTION;
        Enchantment unb = Enchantment.UNBREAKING;
        Enchantment mend = Enchantment.MENDING;

        switch (type) {
            case MYTHIC -> {
                // Лучшая незеритовая броня без шипов.
                loot.add(ench(Material.NETHERITE_HELMET, prot, 4, unb, 3, mend, 1,
                        Enchantment.RESPIRATION, 3, Enchantment.AQUA_AFFINITY, 1));
                loot.add(ench(Material.NETHERITE_CHESTPLATE, prot, 4, unb, 3, mend, 1));
                loot.add(ench(Material.NETHERITE_LEGGINGS, prot, 4, unb, 3, mend, 1,
                        Enchantment.SWIFT_SNEAK, 3));
                loot.add(ench(Material.NETHERITE_BOOTS, prot, 4, unb, 3, mend, 1,
                        Enchantment.FEATHER_FALLING, 4, Enchantment.DEPTH_STRIDER, 3, Enchantment.SOUL_SPEED, 3));
                loot.add(ench(Material.NETHERITE_SWORD, Enchantment.SHARPNESS, 5, Enchantment.LOOTING, 3,
                        Enchantment.FIRE_ASPECT, 2, Enchantment.SWEEPING_EDGE, 3, unb, 3, mend, 1));
                loot.add(ench(Material.NETHERITE_PICKAXE, Enchantment.EFFICIENCY, 5, Enchantment.FORTUNE, 3,
                        unb, 3, mend, 1));
                loot.add(ench(Material.NETHERITE_AXE, Enchantment.EFFICIENCY, 5, Enchantment.SHARPNESS, 5,
                        unb, 3, mend, 1));
                loot.add(new ItemStack(Material.ENCHANTED_GOLDEN_APPLE, rnd.nextInt(1, 4)));
                loot.add(new ItemStack(Material.GOLDEN_APPLE, rnd.nextInt(12, 33)));
                loot.add(potion(PotionType.STRONG_STRENGTH));
                loot.add(potion(PotionType.STRONG_SWIFTNESS));
                loot.add(potion(PotionType.FIRE_RESISTANCE));
                loot.add(potion(PotionType.STRONG_REGENERATION));
                loot.add(new ItemStack(Material.COOKED_BEEF, rnd.nextInt(32, 65)));
                loot.add(new ItemStack(Material.GOLDEN_CARROT, rnd.nextInt(16, 33)));
            }
            case LEGENDARY -> {
                loot.add(ench(Material.DIAMOND_HELMET, prot, 4, unb, 3, mend, 1,
                        Enchantment.RESPIRATION, 3, Enchantment.AQUA_AFFINITY, 1));
                loot.add(ench(Material.DIAMOND_CHESTPLATE, prot, 4, unb, 3, mend, 1));
                loot.add(ench(Material.DIAMOND_LEGGINGS, prot, 4, unb, 3, mend, 1));
                loot.add(ench(Material.DIAMOND_BOOTS, prot, 4, unb, 3, mend, 1,
                        Enchantment.FEATHER_FALLING, 4, Enchantment.DEPTH_STRIDER, 3));
                loot.add(ench(Material.DIAMOND_SWORD, Enchantment.SHARPNESS, 4, unb, 3, mend, 1));
                loot.add(ench(Material.DIAMOND_PICKAXE, Enchantment.EFFICIENCY, 5, Enchantment.FORTUNE, 3,
                        unb, 3, mend, 1));
                loot.add(ench(Material.DIAMOND_AXE, Enchantment.EFFICIENCY, 5, Enchantment.SHARPNESS, 4,
                        unb, 3, mend, 1));
                loot.add(new ItemStack(Material.GOLDEN_APPLE, rnd.nextInt(1, 11)));
                loot.add(potion(PotionType.STRENGTH));
                loot.add(potion(PotionType.SWIFTNESS));
                loot.add(new ItemStack(Material.COOKED_BEEF, rnd.nextInt(16, 49)));
            }
            case EPIC -> {
                loot.add(ench(Material.IRON_HELMET, prot, rnd.nextInt(1, 3)));
                loot.add(ench(Material.IRON_CHESTPLATE, prot, rnd.nextInt(1, 3)));
                loot.add(ench(Material.IRON_LEGGINGS, prot, rnd.nextInt(1, 3)));
                loot.add(ench(Material.IRON_BOOTS, prot, rnd.nextInt(1, 3)));
                loot.add(new ItemStack(Material.GOLDEN_APPLE, rnd.nextInt(1, 6)));
                loot.add(new ItemStack(Material.COOKED_BEEF, rnd.nextInt(8, 25)));
            }
            case RARE -> {
                loot.add(new ItemStack(Material.GOLDEN_HELMET));
                loot.add(new ItemStack(Material.GOLDEN_CHESTPLATE));
                loot.add(new ItemStack(Material.GOLDEN_LEGGINGS));
                loot.add(new ItemStack(Material.GOLDEN_BOOTS));
                loot.add(new ItemStack(Material.COOKED_BEEF, rnd.nextInt(8, 17)));
            }
            case UNCOMMON -> {
                loot.add(new ItemStack(copper("HELMET", Material.LEATHER_HELMET)));
                loot.add(new ItemStack(copper("CHESTPLATE", Material.LEATHER_CHESTPLATE)));
                loot.add(new ItemStack(copper("LEGGINGS", Material.LEATHER_LEGGINGS)));
                loot.add(new ItemStack(copper("BOOTS", Material.LEATHER_BOOTS)));
                loot.add(new ItemStack(Material.BREAD, rnd.nextInt(8, 17)));
            }
        }
        // Ко всем типам добавляется немного обычных полезных вещей (не слишком сильных).
        int extras = switch (type) {
            case MYTHIC -> 6;
            case LEGENDARY -> 5;
            case EPIC -> 4;
            default -> 3;
        };
        addExtras(loot, extras);
        return loot;
    }

    /** Добавляет в лут несколько случайных обычных предметов: блоки, стрелы, жемчуг эндера, слитки, фейерверки и т.п. */
    private void addExtras(List<ItemStack> loot, int count) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        List<Supplier<ItemStack>> pool = new ArrayList<>();
        pool.add(() -> new ItemStack(Material.COBBLESTONE, rnd.nextInt(32, 65)));
        pool.add(() -> new ItemStack(Material.OAK_LOG, rnd.nextInt(16, 33)));
        pool.add(() -> new ItemStack(Material.STONE_BRICKS, rnd.nextInt(32, 65)));
        pool.add(() -> new ItemStack(Material.GLASS, rnd.nextInt(16, 33)));
        pool.add(() -> new ItemStack(Material.OBSIDIAN, rnd.nextInt(4, 13)));
        pool.add(() -> new ItemStack(Material.TORCH, rnd.nextInt(32, 65)));
        pool.add(() -> new ItemStack(Material.ARROW, rnd.nextInt(16, 49)));
        pool.add(() -> new ItemStack(Material.ENDER_PEARL, rnd.nextInt(1, 4)));
        pool.add(() -> new ItemStack(Material.GOLD_INGOT, rnd.nextInt(4, 17)));
        pool.add(() -> new ItemStack(Material.IRON_INGOT, rnd.nextInt(8, 25)));
        pool.add(() -> new ItemStack(Material.DIAMOND, rnd.nextInt(1, 4)));
        pool.add(() -> new ItemStack(Material.COAL, rnd.nextInt(16, 33)));
        pool.add(() -> new ItemStack(Material.REDSTONE, rnd.nextInt(16, 33)));
        pool.add(() -> new ItemStack(Material.FIREWORK_ROCKET, rnd.nextInt(8, 25)));
        pool.add(() -> new ItemStack(Material.EXPERIENCE_BOTTLE, rnd.nextInt(8, 25)));
        pool.add(() -> new ItemStack(Material.COOKED_PORKCHOP, rnd.nextInt(8, 25)));
        pool.add(() -> new ItemStack(Material.COOKED_SALMON, rnd.nextInt(8, 25)));
        pool.add(() -> new ItemStack(Material.WATER_BUCKET));
        pool.add(() -> new ItemStack(Material.SHIELD));
        pool.add(() -> new ItemStack(Material.BOW));
        Collections.shuffle(pool);
        for (int i = 0; i < count && i < pool.size(); i++) {
            loot.add(pool.get(i).get());
        }
    }

    // ------------------------------------------------------------------
    // Команда для админов
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("airdrop.admin")) {
            sender.sendMessage("Нет прав.");
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage("Использование: /airdrop start [тип] | /airdrop now [тип] | /airdrop clear");
            sender.sendMessage("Типы: mythic, legendary, epic, rare, uncommon");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "start", "now" -> {
                AirdropType forced = null;
                if (args.length > 1) {
                    forced = AirdropType.byId(args[1]);
                    if (forced == null) {
                        sender.sendMessage("Неизвестный тип. Типы: mythic, legendary, epic, rare, uncommon");
                        return true;
                    }
                }
                boolean immediate = args[0].equalsIgnoreCase("now");
                startCycle(forced, immediate);
                sender.sendMessage(immediate
                        ? "Аирдроп создаётся сейчас."
                        : "Аирдроп запущен: появится через 5 минут.");
            }
            case "clear" -> {
                int n = active.size();
                for (ActiveDrop d : new ArrayList<>(active.values())) removeDrop(d);
                sender.sendMessage("Убрано аирдропов: " + n);
            }
            default -> sender.sendMessage("Использование: /airdrop start [тип] | /airdrop now [тип] | /airdrop clear");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String s : List.of("start", "now", "clear")) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
            }
        } else if (args.length == 2 && !args[0].equalsIgnoreCase("clear")) {
            for (AirdropType t : AirdropType.values()) {
                if (t.id.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(t.id);
            }
        }
        return out;
    }
}
