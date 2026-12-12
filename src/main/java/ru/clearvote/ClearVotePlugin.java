package ru.clearvote;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * ClearVote: периодическая очистка предметов на земле с голосованием за отмену.
 * Весь код плагина находится в этом одном файле.
 */
public final class ClearVotePlugin extends JavaPlugin {

    private Settings settings;
    private ClearManager manager;
    private DespawnGuard guard;

    // =====================================================================
    //  Жизненный цикл
    // =====================================================================

    @Override
    public void onEnable() {
        loadConfig();
        settings = new Settings(this);
        guard = new DespawnGuard(this);
        manager = new ClearManager(this);

        getServer().getPluginManager().registerEvents(guard, this);
        getServer().getPluginManager().registerEvents(manager, this);

        CommandHandler handler = new CommandHandler(this);
        PluginCommand pluginCommand = getCommand("clearvote");
        if (pluginCommand != null) {
            pluginCommand.setExecutor(handler);
            pluginCommand.setTabCompleter(handler);
        }

        manager.scheduleCycle();
        guard.applyAll();
        getLogger().info("ClearVote enabled.");
    }

    @Override
    public void onDisable() {
        if (manager != null) {
            manager.shutdown();
        }
        if (guard != null) {
            guard.releaseAll();
        }
    }

    /** Создаёт config.yml при первом запуске и подставляет значения по умолчанию для недостающих ключей. */
    private void loadConfig() {
        File file = new File(getDataFolder(), "config.yml");
        if (!file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            getDataFolder().mkdirs();
            try {
                Files.writeString(file.toPath(), DEFAULT_CONFIG, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                getLogger().warning("Could not write default config.yml: " + ex.getMessage());
            }
        }
        reloadConfig();
        getConfig().setDefaults(YamlConfiguration.loadConfiguration(new StringReader(DEFAULT_CONFIG)));
    }

    /** Перечитывает config.yml и применяет изменения. */
    public void reloadAll() {
        loadConfig();
        manager.scheduleCycle();
        guard.applyAll();
    }

    public Settings settings() {
        return settings;
    }

    public ClearManager manager() {
        return manager;
    }

    public DespawnGuard guard() {
        return guard;
    }

    // =====================================================================
    //  Настройки (обёртка над config.yml, кэша нет)
    // =====================================================================

    public static final class Settings {

        public enum Rounding { CEIL, ROUND, FLOOR }

        private final ClearVotePlugin plugin;
        private final MiniMessage mm = MiniMessage.miniMessage();

        public Settings(ClearVotePlugin plugin) {
            this.plugin = plugin;
        }

        private FileConfiguration c() {
            return plugin.getConfig();
        }

        public int cycleSeconds() {
            return Math.max(30, c().getInt("cycle-interval-seconds", 1800));
        }

        public int countdownSeconds() {
            return Math.min(600, Math.max(5, c().getInt("countdown-seconds", 90)));
        }

        public int stepSeconds() {
            return Math.min(countdownSeconds(), Math.max(1, c().getInt("message-step-seconds", 10)));
        }

        public double thresholdPercent() {
            return Math.min(100.0, Math.max(1.0, c().getDouble("vote-threshold-percent", 35.0)));
        }

        public Rounding rounding() {
            try {
                return Rounding.valueOf(c().getString("threshold-rounding", "CEIL").toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return Rounding.CEIL;
            }
        }

        public boolean singlePlayerInstantCancel() {
            return c().getBoolean("single-player-instant-cancel", true);
        }

        public boolean cancelImmediately() {
            return c().getBoolean("cancel-immediately-on-threshold", true);
        }

        public boolean countDisconnected() {
            return c().getBoolean("count-disconnected-voters", true);
        }

        public boolean preventVanillaDespawn() {
            return c().getBoolean("prevent-vanilla-despawn", true);
        }

        public boolean protectValuable() {
            return c().getBoolean("protect-valuable-items", false);
        }

        public Set<String> excludedWorlds() {
            Set<String> result = new HashSet<>();
            for (String name : c().getStringList("excluded-worlds")) {
                result.add(name.trim().toLowerCase(Locale.ROOT));
            }
            return result;
        }

        public Set<Material> valuableMaterials() {
            Set<Material> result = EnumSet.noneOf(Material.class);
            for (String name : c().getStringList("valuable-items")) {
                Material material = Material.matchMaterial(name.trim());
                if (material != null) {
                    result.add(material);
                } else {
                    plugin.getLogger().warning("Unknown material in valuable-items: " + name);
                }
            }
            return result;
        }

        public String raw(String key) {
            return c().getString("messages." + key, "<red>Missing message: " + key);
        }

        /** Сообщение из конфига через MiniMessage с плейсхолдером prefix и дополнительными резолверами. */
        public Component fmt(String key, TagResolver... extra) {
            TagResolver resolver = TagResolver.builder()
                    .resolver(Placeholder.parsed("prefix", raw("prefix")))
                    .resolvers(extra)
                    .build();
            return mm.deserialize(raw(key), resolver);
        }
    }

    // =====================================================================
    //  Защита от ванильного деспавна
    // =====================================================================

    public static final class DespawnGuard implements Listener {

        private final ClearVotePlugin plugin;

        public DespawnGuard(ClearVotePlugin plugin) {
            this.plugin = plugin;
        }

        private boolean shouldProtect(World world) {
            Settings s = plugin.settings();
            return s.preventVanillaDespawn()
                    && !s.excludedWorlds().contains(world.getName().toLowerCase(Locale.ROOT));
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onItemSpawn(ItemSpawnEvent event) {
            Item item = event.getEntity();
            if (shouldProtect(item.getWorld())) {
                item.setUnlimitedLifetime(true);
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onEntitiesLoad(EntitiesLoadEvent event) {
            if (!shouldProtect(event.getWorld())) {
                return;
            }
            for (Entity entity : event.getEntities()) {
                if (entity instanceof Item item) {
                    item.setUnlimitedLifetime(true);
                }
            }
        }

        /** Применяет текущие настройки ко всем загруженным предметам. */
        public void applyAll() {
            for (World world : Bukkit.getWorlds()) {
                boolean flag = shouldProtect(world);
                for (Item item : world.getEntitiesByClass(Item.class)) {
                    if (item.isUnlimitedLifetime() != flag) {
                        item.setUnlimitedLifetime(flag);
                    }
                }
            }
        }

        /** Возвращает ванильное поведение (при выключении плагина). */
        public void releaseAll() {
            for (World world : Bukkit.getWorlds()) {
                for (Item item : world.getEntitiesByClass(Item.class)) {
                    if (item.isUnlimitedLifetime()) {
                        item.setUnlimitedLifetime(false);
                    }
                }
            }
        }
    }

    // =====================================================================
    //  Цикл, голосование, очистка
    // =====================================================================

    public static final class ClearManager implements Listener {

        private record Tally(int votes, int total, int required) { }

        private final ClearVotePlugin plugin;
        private final Set<UUID> votes = new HashSet<>();

        private BukkitTask cycleTask;
        private BukkitTask stepTask;
        private boolean active;
        private int remaining;

        public ClearManager(ClearVotePlugin plugin) {
            this.plugin = plugin;
        }

        private Settings settings() {
            return plugin.settings();
        }

        /** (Пере)планирует следующий цикл, отсчитывая от текущего момента. */
        public void scheduleCycle() {
            if (cycleTask != null) {
                cycleTask.cancel();
            }
            cycleTask = Bukkit.getScheduler().runTaskLater(plugin, this::onCycle, settings().cycleSeconds() * 20L);
        }

        private void onCycle() {
            scheduleCycle();
            if (active || Bukkit.getOnlinePlayers().isEmpty()) {
                return;
            }
            start();
        }

        public void shutdown() {
            if (cycleTask != null) {
                cycleTask.cancel();
                cycleTask = null;
            }
            stopRound();
        }

        public boolean isActive() {
            return active;
        }

        /** Запускает голосование. false, если оно уже идёт. */
        public boolean start() {
            if (active) {
                return false;
            }
            active = true;
            votes.clear();
            remaining = settings().countdownSeconds();
            announce();
            scheduleStep();
            return true;
        }

        private void scheduleStep() {
            final int delay = Math.max(1, Math.min(settings().stepSeconds(), remaining));
            stepTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                remaining -= delay;
                if (remaining <= 0) {
                    finish();
                } else {
                    announce();
                    scheduleStep();
                }
            }, delay * 20L);
        }

        private void stopRound() {
            active = false;
            if (stepTask != null) {
                stepTask.cancel();
                stepTask = null;
            }
            votes.clear();
        }

        /** Принудительная отмена администратором. */
        public boolean forceCancel() {
            if (!active) {
                return false;
            }
            stopRound();
            Bukkit.broadcast(settings().fmt("cancelled-by-admin"));
            return true;
        }

        private void cancelByVote() {
            stopRound();
            Bukkit.broadcast(settings().fmt("cancelled-by-vote"));
        }

        private void finish() {
            Tally tally = tally();
            stopRound();
            if (tally.votes() > 0 && tally.votes() >= tally.required()) {
                Bukkit.broadcast(settings().fmt("cancelled-by-vote"));
                return;
            }
            int removed = performClear();
            Bukkit.broadcast(settings().fmt("cleared", Placeholder.unparsed("count", String.valueOf(removed))));
        }

        public void vote(Player player) {
            Settings s = settings();
            if (!active) {
                player.sendMessage(s.fmt("no-active-vote"));
                return;
            }
            if (!votes.add(player.getUniqueId())) {
                player.sendMessage(s.fmt("already-voted"));
                return;
            }
            Tally tally = tally();
            boolean single = Bukkit.getOnlinePlayers().size() == 1 && s.singlePlayerInstantCancel();
            boolean reached = tally.votes() >= tally.required();
            if (single || (s.cancelImmediately() && reached)) {
                cancelByVote();
                return;
            }
            player.sendMessage(s.fmt("voted", numbers(tally)));
        }

        @EventHandler
        public void onQuit(PlayerQuitEvent event) {
            if (!active || settings().countDisconnected()) {
                return;
            }
            // В момент события игрок ещё числится онлайн, поэтому проверяем на следующем тике.
            Bukkit.getScheduler().runTask(plugin, this::recheck);
        }

        private void recheck() {
            if (!active || !settings().cancelImmediately()) {
                return;
            }
            Tally tally = tally();
            if (tally.votes() > 0 && tally.votes() >= tally.required()) {
                cancelByVote();
            }
        }

        private Tally tally() {
            int online = Bukkit.getOnlinePlayers().size();
            int onlineVotes = 0;
            int offlineVotes = 0;
            for (UUID id : votes) {
                if (Bukkit.getPlayer(id) != null) {
                    onlineVotes++;
                } else {
                    offlineVotes++;
                }
            }
            boolean countDisconnected = settings().countDisconnected();
            int total = countDisconnected ? online + offlineVotes : online;
            int voteCount = countDisconnected ? onlineVotes + offlineVotes : onlineVotes;
            return new Tally(voteCount, total, required(total));
        }

        private int required(int total) {
            double raw = total * settings().thresholdPercent() / 100.0;
            double value;
            switch (settings().rounding()) {
                case FLOOR -> value = Math.floor(raw + 1e-9);
                case ROUND -> value = Math.floor(raw + 0.5);
                default -> value = Math.ceil(raw - 1e-9);
            }
            return Math.max(1, (int) value);
        }

        private TagResolver numbers(Tally tally) {
            return TagResolver.resolver(
                    Placeholder.unparsed("time", String.valueOf(Math.max(remaining, 0))),
                    Placeholder.unparsed("votes", String.valueOf(tally.votes())),
                    Placeholder.unparsed("required", String.valueOf(tally.required())),
                    Placeholder.unparsed("total", String.valueOf(tally.total())),
                    Placeholder.unparsed("percent", String.format(Locale.ROOT, "%.1f", settings().thresholdPercent())));
        }

        /** Сообщение с отсчётом: кликабельно целиком + подсказка при наведении. */
        private void announce() {
            Settings s = settings();
            TagResolver numbers = numbers(tally());
            Component hover = s.fmt("countdown-hover", numbers);
            Component message = s.fmt("countdown", numbers)
                    .clickEvent(ClickEvent.runCommand("/clearvote vote"))
                    .hoverEvent(HoverEvent.showText(hover));
            Bukkit.broadcast(message);
        }

        private int performClear() {
            Settings s = settings();
            Set<String> excluded = s.excludedWorlds();
            Set<Material> valuable = s.protectValuable() ? s.valuableMaterials() : Set.of();
            int removed = 0;
            for (World world : Bukkit.getWorlds()) {
                if (excluded.contains(world.getName().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                for (Item item : world.getEntitiesByClass(Item.class)) {
                    if (!valuable.isEmpty() && valuable.contains(item.getItemStack().getType())) {
                        continue;
                    }
                    item.remove();
                    removed++;
                }
            }
            return removed;
        }
    }

    // =====================================================================
    //  Команда /clearvote
    // =====================================================================

    public static final class CommandHandler implements CommandExecutor, TabCompleter {

        private static final String ADMIN = "clearvote.admin";

        private static final List<String> BOOLEAN_KEYS = List.of(
                "prevent-vanilla-despawn",
                "protect-valuable-items",
                "count-disconnected-voters",
                "single-player-instant-cancel",
                "cancel-immediately-on-threshold");

        private static final List<String> ALL_KEYS = List.of(
                "cycle-interval-seconds",
                "countdown-seconds",
                "message-step-seconds",
                "vote-threshold-percent",
                "threshold-rounding",
                "prevent-vanilla-despawn",
                "protect-valuable-items",
                "count-disconnected-voters",
                "single-player-instant-cancel",
                "cancel-immediately-on-threshold");

        private static final List<String> SUBS_PLAYER = List.of("vote");
        private static final List<String> SUBS_ADMIN = List.of(
                "vote", "start", "cancel", "reload", "set", "toggle", "status");

        private final ClearVotePlugin plugin;

        public CommandHandler(ClearVotePlugin plugin) {
            this.plugin = plugin;
        }

        @Override
        public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
            Settings s = plugin.settings();
            if (args.length == 0) {
                sender.sendMessage(s.fmt("usage"));
                return true;
            }
            String sub = args[0].toLowerCase(Locale.ROOT);

            if (sub.equals("vote")) {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(s.fmt("players-only"));
                    return true;
                }
                if (!player.hasPermission("clearvote.vote")) {
                    player.sendMessage(s.fmt("no-permission"));
                    return true;
                }
                plugin.manager().vote(player);
                return true;
            }

            if (!sender.hasPermission(ADMIN)) {
                sender.sendMessage(s.fmt("no-permission"));
                return true;
            }

            switch (sub) {
                case "start" -> sender.sendMessage(s.fmt(plugin.manager().start() ? "started" : "already-active"));
                case "cancel" -> sender.sendMessage(s.fmt(plugin.manager().forceCancel() ? "cancel-done" : "nothing-to-cancel"));
                case "reload" -> {
                    plugin.reloadAll();
                    sender.sendMessage(plugin.settings().fmt("reloaded"));
                }
                case "status" -> sendStatus(sender);
                case "set" -> {
                    if (args.length < 3) {
                        sender.sendMessage(s.fmt("usage-set"));
                    } else {
                        handleSet(sender, args[1].toLowerCase(Locale.ROOT), args[2]);
                    }
                }
                case "toggle" -> {
                    if (args.length < 2) {
                        sender.sendMessage(s.fmt("usage-toggle"));
                    } else {
                        String key = args[1].toLowerCase(Locale.ROOT);
                        if (!BOOLEAN_KEYS.contains(key)) {
                            sender.sendMessage(s.fmt("unknown-param", Placeholder.unparsed("key", key)));
                        } else {
                            handleSet(sender, key, String.valueOf(!plugin.getConfig().getBoolean(key)));
                        }
                    }
                }
                default -> sender.sendMessage(s.fmt("usage"));
            }
            return true;
        }

        private void sendStatus(CommandSender sender) {
            Settings s = plugin.settings();
            sender.sendMessage(s.fmt("status",
                    Placeholder.unparsed("active", String.valueOf(plugin.manager().isActive())),
                    Placeholder.unparsed("cycle", String.valueOf(s.cycleSeconds())),
                    Placeholder.unparsed("countdown", String.valueOf(s.countdownSeconds())),
                    Placeholder.unparsed("step", String.valueOf(s.stepSeconds())),
                    Placeholder.unparsed("percent", String.format(Locale.ROOT, "%.1f", s.thresholdPercent())),
                    Placeholder.unparsed("rounding", s.rounding().name()),
                    Placeholder.unparsed("despawn", String.valueOf(s.preventVanillaDespawn())),
                    Placeholder.unparsed("valuable", String.valueOf(s.protectValuable())),
                    Placeholder.unparsed("disc", String.valueOf(s.countDisconnected()))));
        }

        private void handleSet(CommandSender sender, String key, String raw) {
            Settings s = plugin.settings();
            if (!ALL_KEYS.contains(key)) {
                sender.sendMessage(s.fmt("unknown-param", Placeholder.unparsed("key", key)));
                return;
            }
            Object value;
            try {
                if (BOOLEAN_KEYS.contains(key)) {
                    value = parseBoolean(raw);
                } else if (key.equals("cycle-interval-seconds")) {
                    value = intInRange(raw, 30, 86400);
                } else if (key.equals("countdown-seconds")) {
                    value = intInRange(raw, 5, 600);
                } else if (key.equals("message-step-seconds")) {
                    value = intInRange(raw, 1, 600);
                } else if (key.equals("vote-threshold-percent")) {
                    value = doubleInRange(raw, 1.0, 100.0);
                } else {
                    value = Settings.Rounding.valueOf(raw.trim().toUpperCase(Locale.ROOT)).name();
                }
            } catch (IllegalArgumentException ex) {
                sender.sendMessage(s.fmt("invalid-value",
                        Placeholder.unparsed("key", key),
                        Placeholder.unparsed("value", raw)));
                return;
            }

            plugin.getConfig().set(key, value);
            plugin.saveConfig();

            if (key.equals("cycle-interval-seconds")) {
                plugin.manager().scheduleCycle();
            } else if (key.equals("prevent-vanilla-despawn")) {
                plugin.guard().applyAll();
            }

            sender.sendMessage(s.fmt("set-ok",
                    Placeholder.unparsed("key", key),
                    Placeholder.unparsed("value", String.valueOf(value))));
        }

        private static boolean parseBoolean(String raw) {
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "true", "on", "yes", "1", "да":
                    return true;
                case "false", "off", "no", "0", "нет":
                    return false;
                default:
                    throw new IllegalArgumentException("not a boolean");
            }
        }

        private static int intInRange(String raw, int min, int max) {
            int value = Integer.parseInt(raw.trim());
            if (value < min || value > max) {
                throw new IllegalArgumentException("out of range");
            }
            return value;
        }

        private static double doubleInRange(String raw, double min, double max) {
            double value = Double.parseDouble(raw.trim().replace(',', '.'));
            if (Double.isNaN(value) || value < min || value > max) {
                throw new IllegalArgumentException("out of range");
            }
            return value;
        }

        @Override
        public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
            boolean admin = sender.hasPermission(ADMIN);
            List<String> options = new ArrayList<>();
            if (args.length == 1) {
                options.addAll(admin ? SUBS_ADMIN : SUBS_PLAYER);
            } else if (admin && args.length == 2) {
                String sub = args[0].toLowerCase(Locale.ROOT);
                if (sub.equals("set")) {
                    options.addAll(ALL_KEYS);
                } else if (sub.equals("toggle")) {
                    options.addAll(BOOLEAN_KEYS);
                }
            } else if (admin && args.length == 3 && args[0].equalsIgnoreCase("set")) {
                String key = args[1].toLowerCase(Locale.ROOT);
                if (BOOLEAN_KEYS.contains(key)) {
                    options.addAll(List.of("true", "false"));
                } else if (key.equals("threshold-rounding")) {
                    for (Settings.Rounding r : Settings.Rounding.values()) {
                        options.add(r.name());
                    }
                } else if (key.equals("cycle-interval-seconds")) {
                    options.addAll(List.of("900", "1800", "3600"));
                } else if (key.equals("countdown-seconds")) {
                    options.addAll(List.of("60", "90", "120"));
                } else if (key.equals("message-step-seconds")) {
                    options.addAll(List.of("5", "10", "15"));
                } else if (key.equals("vote-threshold-percent")) {
                    options.addAll(List.of("30", "35", "40"));
                }
            }
            String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
            options.removeIf(o -> !o.toLowerCase(Locale.ROOT).startsWith(prefix));
            return options;
        }
    }

    // =====================================================================
    //  config.yml по умолчанию (создаётся при первом запуске)
    // =====================================================================

    private static final String DEFAULT_CONFIG = """
# ===================== ClearVote =====================
# Все сообщения используют формат MiniMessage.
# Параметры можно менять командами: /clearvote set <параметр> <значение> и /clearvote toggle <опция>

# Как часто запускается цикл очистки с голосованием (секунды, минимум 30). 1800 = 30 минут.
# Если на сервере 0 игроков, цикл пропускается.
cycle-interval-seconds: 1800

# Длительность обратного отсчёта (секунды, 5-600). Рекомендуется 60-120.
countdown-seconds: 90

# Как часто в чат отправляется сообщение с отсчётом (секунды).
message-step-seconds: 10

# Процент голосов (от числа игроков онлайн) для отмены очистки. Можно 30, 35, 40 и т.д.
vote-threshold-percent: 35.0

# Округление необходимого числа голосов: CEIL (вверх), ROUND (математическое), FLOOR (вниз).
# Минимум всегда 1 голос.
threshold-rounding: CEIL

# Если онлайн ровно 1 игрок, его голос сразу отменяет очистку.
# (при false решение принимается по общим правилам порога)
single-player-instant-cancel: true

# Отменять очистку сразу, как только набран порог (true),
# или дождаться конца отсчёта и проверить порог тогда (false).
cancel-immediately-on-threshold: true

# Учитывать ли голоса игроков, которые вышли с сервера до конца отсчёта.
# true  - голос остаётся, а игрок остаётся в общем числе участников;
# false - голос вышедшего игрока и он сам не учитываются.
count-disconnected-voters: true

# Запретить ванильное исчезновение предметов (стандартные 5 минут).
# Предметы будут удаляться только очисткой плагина.
# Миры из excluded-worlds не затрагиваются (там действует ванильный деспавн).
prevent-vanilla-despawn: true

# Миры, в которых очистка не выполняется. Пример: [world_nether, world_the_end]
excluded-worlds: []

# Сохранять ценные предметы при очистке (по умолчанию выключено).
protect-valuable-items: false

# Материалы, которые не удаляются, если protect-valuable-items: true.
valuable-items:
  - DIAMOND
  - DIAMOND_BLOCK
  - IRON_INGOT
  - IRON_BLOCK
  - GOLD_INGOT
  - GOLD_BLOCK
  - EMERALD
  - EMERALD_BLOCK
  - NETHERITE_INGOT
  - NETHERITE_BLOCK
  - ANCIENT_DEBRIS

# ===================== Сообщения =====================
# Плейсхолдеры: <prefix> <time> <votes> <required> <total> <percent> <count> <key> <value>
messages:
  prefix: '<gradient:#55ff55:#00aaaa><bold>[Очистка]</bold></gradient>'

  # Сообщение с отсчётом: кликабельно целиком, при наведении показывает подсказку
  countdown: '<prefix> <yellow>Предметы на земле будут удалены через <red><time></red> сек. <gray>Голосов за отмену: <green><votes></green>/<green><required></green> <dark_gray>(<total> игр. онлайн)</dark_gray> <gold><bold>[Нажмите, чтобы проголосовать за отмену]</bold></gold>'
  countdown-hover: '<green>Нажмите, чтобы проголосовать за отмену очистки!</green><newline><gray>Нужно голосов: <white><required></white> (порог <white><percent>%</white>)</gray>'

  voted: '<prefix> <green>Ваш голос за отмену принят. <gray>Голосов: <white><votes>/<required></white>'
  already-voted: '<prefix> <red>Вы уже голосовали в этом раунде.'
  no-active-vote: '<prefix> <red>Сейчас нет активного голосования.'

  cancelled-by-vote: '<prefix> <green>Очистка отменена голосованием игроков! Предметы на земле сохранены.'
  cancelled-by-admin: '<prefix> <yellow>Очистка отменена администратором. Предметы на земле сохранены.'
  cleared: '<prefix> <yellow>Очистка завершена! Удалено предметов: <red><count></red>.'

  # Команды
  usage: '<prefix> <gray>Использование: <white>/clearvote [vote | start | cancel | reload | set | toggle | status]'
  usage-set: '<prefix> <gray>Использование: <white>/clearvote set [параметр] [значение]'
  usage-toggle: '<prefix> <gray>Использование: <white>/clearvote toggle [опция]'
  no-permission: '<prefix> <red>У вас нет прав на эту команду.'
  players-only: '<prefix> <red>Эта подкоманда доступна только игрокам.'
  reloaded: '<prefix> <green>Конфигурация перезагружена.'
  started: '<prefix> <green>Голосование запущено.'
  already-active: '<prefix> <red>Голосование уже идёт.'
  nothing-to-cancel: '<prefix> <red>Нет активного голосования для отмены.'
  cancel-done: '<prefix> <green>Текущая очистка принудительно отменена.'
  unknown-param: '<prefix> <red>Неизвестный параметр: <white><key></white>'
  invalid-value: '<prefix> <red>Некорректное значение <white><value></white> для <white><key></white>.'
  set-ok: '<prefix> <green>Параметр <white><key></white> = <white><value></white> (сохранено в config.yml)'
  status: '<prefix> <gray>Голосование: <white><active></white> | цикл: <white><cycle></white> с | отсчёт: <white><countdown></white> с | шаг: <white><step></white> с | порог: <white><percent>%</white> (<white><rounding></white>)<newline><gray>prevent-vanilla-despawn: <white><despawn></white> | protect-valuable-items: <white><valuable></white> | count-disconnected-voters: <white><disc></white>'
""";
}
