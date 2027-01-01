package cn.aqcraft.itemintegrity;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

public final class QingYuItemIntegrity extends JavaPlugin implements Listener, CommandExecutor {
    private final ConcurrentHashMap<UUID, String> knownOrigins = new ConcurrentHashMap<>();
    private volatile Settings settings;
    private long logMinute = -1;
    private int logCount;

    @Override public void onEnable() {
        saveDefaultConfig();
        reloadSettings();
        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("qyitem") != null) getCommand("qyitem").setExecutor(this);
    }

    @Override public void onDisable() { knownOrigins.clear(); }

    private void reloadSettings() {
        reloadConfig();
        FileConfiguration c = getConfig();
        Set<Material> watched = materials(c.getStringList("monitor.materials"));
        Set<Material> quarantined = materials(c.getStringList("quarantine.materials"));
        Set<String> worlds = new HashSet<>(c.getStringList("monitor.worlds"));
        String world = c.getString("quarantine.world", "");
        int minX = c.getInt("quarantine.min-x"), minY = c.getInt("quarantine.min-y"), minZ = c.getInt("quarantine.min-z");
        int maxX = c.getInt("quarantine.max-x"), maxY = c.getInt("quarantine.max-y"), maxZ = c.getInt("quarantine.max-z");
        boolean requested = c.getBoolean("quarantine.enabled", false);
        boolean valid = c.getBoolean("quarantine.acknowledge-risk", false)
            && world != null && !world.isBlank() && minX <= maxX && minY <= maxY && minZ <= maxZ
            && !quarantined.isEmpty() && (long)(maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1) <= 32768L;
        if (requested && !valid) getLogger().warning("Quarantine requested but safety conditions not met; staying observe-only.");
        settings = new Settings(c.getBoolean("monitor.enabled", true), watched, worlds,
            Math.max(1, c.getInt("monitor.max-logs-per-minute", 180)),
            requested && valid, quarantined, world, minX, minY, minZ, maxX, maxY, maxZ);
        getLogger().info("Observe=" + settings.observe + ", quarantine=" + settings.quarantine
            + ", watched=" + watched.size() + ", quarantineMaterials=" + quarantined.size());
    }

    private Set<Material> materials(List<String> names) {
        Set<Material> set = new HashSet<>();
        for (String name : names) {
            Material mat = Material.matchMaterial(name);
            if (mat != null && mat.isItem()) set.add(mat);
            else getLogger().warning("Unknown item material ignored: " + name);
        }
        return Set.copyOf(set);
    }

    private synchronized void evidence(String text) {
        long minute = System.currentTimeMillis() / 60000;
        if (minute != logMinute) { logMinute = minute; logCount = 0; }
        if (logCount++ < settings.maxLogs) getLogger().info(text);
    }

    private boolean watched(Item item) {
        Settings s = settings;
        return s.observe && s.watched.contains(item.getItemStack().getType())
            && (s.worlds.isEmpty() || s.worlds.contains(item.getWorld().getName()));
    }

    private String detail(Item item) {
        Location l = item.getLocation(); ItemStack stack = item.getItemStack();
        return "item=" + item.getUniqueId() + " material=" + stack.getType() + " count=" + stack.getAmount()
            + " world=" + l.getWorld().getName() + " xyz=" + l.getBlockX() + "," + l.getBlockY() + "," + l.getBlockZ();
    }

    private String spawnCallers() {
        StringBuilder out = new StringBuilder();
        int captured = 0;
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            String name = frame.getClassName();
            if (name.startsWith("java.") || name.startsWith("jdk.") || name.startsWith("sun.")
                || name.startsWith("cn.aqcraft.itemintegrity.")) continue;
            if (out.length() > 0) out.append(" <- ");
            out.append(frame.getClassName()).append('.').append(frame.getMethodName());
            if (++captured >= 18) break;
        }
        return out.toString();
    }

    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void onSpawn(ItemSpawnEvent e) {
        Item item = e.getEntity();
        Settings current = settings;
        if (current.quarantine && current.quarantined.contains(item.getItemStack().getType())
            && inside(item.getLocation(), current) && !knownOrigins.containsKey(item.getUniqueId())) {
            knownOrigins.put(item.getUniqueId(), "QUARANTINED_SPAWN");
            evidence("QUARANTINED_SPAWN " + detail(item));
            evidence("ORIGIN_STACK " + detail(item) + " callers=" + spawnCallers());
        }
        if (watched(item)) evidence("SPAWN " + detail(item) + " source="
            + knownOrigins.getOrDefault(item.getUniqueId(), "UNDETERMINED"));
    }

    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void onPlayerDrop(PlayerDropItemEvent e) {
        Item item = e.getItemDrop();
        if (watched(item)) {
            knownOrigins.put(item.getUniqueId(), "PLAYER_DROP");
            evidence("PLAYER_DROP " + detail(item) + " player=" + e.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void onBlockDrop(BlockDropItemEvent e) {
        for (Item item : e.getItems()) {
            if (watched(item)) {
                knownOrigins.put(item.getUniqueId(), "BLOCK_DROP");
                evidence("BLOCK_DROP " + detail(item) + " actor=" + e.getPlayer().getUniqueId());
            }
        }
    }

    @EventHandler(priority=EventPriority.HIGHEST, ignoreCancelled=true)
    public void onPickup(EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player player)) return;
        Item item = e.getItem();
        Settings s = settings;
        boolean scoped = s.quarantine && "QUARANTINED_SPAWN".equals(knownOrigins.get(item.getUniqueId()));
        if (scoped) e.setCancelled(true); // No item deletion or rollback.
        if (watched(item) || scoped) evidence((scoped ? "PICKUP_BLOCKED " : "PICKUP ") + detail(item)
            + " player=" + player.getUniqueId() + " source=" + knownOrigins.getOrDefault(item.getUniqueId(), "UNDETERMINED"));
        if (!scoped && e.getRemaining() == 0) knownOrigins.remove(item.getUniqueId());
    }

    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void onDespawn(ItemDespawnEvent e) { knownOrigins.remove(e.getEntity().getUniqueId()); }

    private boolean inside(Location l, Settings s) {
        return l.getWorld().getName().equals(s.world)
            && l.getBlockX() >= s.minX && l.getBlockX() <= s.maxX
            && l.getBlockY() >= s.minY && l.getBlockY() <= s.maxY
            && l.getBlockZ() >= s.minZ && l.getBlockZ() <= s.maxZ;
    }

    @Override public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("qyitem.admin")) return true;
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadSettings(); sender.sendMessage("QingYuItemIntegrity config reloaded. Quarantine=" + settings.quarantine);
        } else {
            sender.sendMessage("QingYuItemIntegrity observe=" + settings.observe + ", quarantine=" + settings.quarantine
                + ", watched=" + settings.watched.size() + ". /qyitem reload");
        }
        return true;
    }

    private record Settings(boolean observe, Set<Material> watched, Set<String> worlds, int maxLogs,
        boolean quarantine, Set<Material> quarantined, String world,
        int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {}
}
