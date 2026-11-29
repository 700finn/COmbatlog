package me.anticombatlog;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerExpChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AntiCombatLog extends JavaPlugin implements Listener, CommandExecutor {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private record SavedXp(int level, float exp) {}

    /** Spieler-UUID -> Zeitpunkt (ms), an dem der Combat endet */
    private final Map<UUID, Long> tagged = new HashMap<>();
    /** Ursprüngliches XP des Spielers, wird nach dem Combat wiederhergestellt */
    private final Map<UUID, SavedXp> savedXp = new HashMap<>();
    /** XP-Punkte, die im Kampf eingesammelt wurden und danach gutgeschrieben werden */
    private final Map<UUID, Integer> pendingXp = new HashMap<>();

    private int durationSeconds;
    private boolean spawnOnDeath;
    private boolean spawnOnJoin;
    private final Set<String> blockedCommands = new HashSet<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        Bukkit.getPluginManager().registerEvents(this, this);
        getCommand("spawn").setExecutor(this);
        getCommand("setspawn").setExecutor(this);

        // alle 2 Ticks aktualisieren -> flüssige XP-Leiste
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 2L, 2L);
    }

    @Override
    public void onDisable() {
        for (UUID id : List.copyOf(tagged.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                untag(p, false);
            }
        }
    }

    private void loadSettings() {
        durationSeconds = Math.max(1, getConfig().getInt("combat-duration", 15));
        spawnOnDeath = getConfig().getBoolean("spawn-on-death", true);
        spawnOnJoin = getConfig().getBoolean("spawn-on-join", true);
        blockedCommands.clear();
        for (String s : getConfig().getStringList("blocked-commands")) {
            blockedCommands.add(s.toLowerCase(Locale.ROOT));
        }
    }

    private Location getSpawn() {
        Location spawn = getConfig().getLocation("spawn");
        if (spawn == null || spawn.getWorld() == null) {
            return null;
        }
        return spawn;
    }

    // ------------------------------------------------------------------
    // Combat-Logik
    // ------------------------------------------------------------------

    public boolean isInCombat(Player p) {
        return tagged.containsKey(p.getUniqueId());
    }

    private void tag(Player p) {
        UUID id = p.getUniqueId();
        if (!tagged.containsKey(id)) {
            savedXp.put(id, new SavedXp(p.getLevel(), p.getExp()));
            pendingXp.put(id, 0);
            send(p, "combat-start");
        }
        tagged.put(id, System.currentTimeMillis() + durationSeconds * 1000L);
    }

    private void untag(Player p, boolean message) {
        UUID id = p.getUniqueId();
        if (tagged.remove(id) == null) {
            return;
        }
        SavedXp s = savedXp.remove(id);
        Integer pending = pendingXp.remove(id);
        if (s != null) {
            p.setLevel(s.level());
            p.setExp(s.exp());
        }
        if (pending != null && pending > 0) {
            p.giveExp(pending);
        }
        if (message) {
            send(p, "combat-end");
        }
    }

    private void tick() {
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Long> entry : new HashMap<>(tagged).entrySet()) {
            Player p = Bukkit.getPlayer(entry.getKey());
            if (p == null) {
                tagged.remove(entry.getKey());
                savedXp.remove(entry.getKey());
                pendingXp.remove(entry.getKey());
                continue;
            }
            long remaining = entry.getValue() - now;
            if (remaining <= 0) {
                untag(p, true);
                continue;
            }
            p.setLevel((int) Math.ceil(remaining / 1000.0));
            p.setExp(Math.min(1f, remaining / (durationSeconds * 1000f)));
        }
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player victim)) {
            return;
        }
        Player attacker = null;
        if (e.getDamager() instanceof Player p) {
            attacker = p;
        } else if (e.getDamager() instanceof Projectile proj && proj.getShooter() instanceof Player shooter) {
            attacker = shooter;
        }
        if (attacker == null || attacker.equals(victim)) {
            return;
        }
        tag(victim);
        tag(attacker);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (!isInCombat(p)) {
            return;
        }
        String label = e.getMessage().substring(1).split(" ")[0].toLowerCase(Locale.ROOT);
        int colon = label.indexOf(':');
        if (colon >= 0) {
            label = label.substring(colon + 1); // z.B. essentials:spawn -> spawn
        }
        if (blockedCommands.contains(label)) {
            e.setCancelled(true);
            send(p, "command-blocked");
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        if (!isInCombat(p)) {
            return;
        }
        untag(p, false);
        Bukkit.broadcast(MM.deserialize(
                getConfig().getString("messages.combat-logged", ""),
                Placeholder.unparsed("player", p.getName())));
        p.setHealth(0.0); // Spieler stirbt, Items droppen
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        if (!isInCombat(p)) {
            return;
        }
        untag(p, false); // stellt das echte XP wieder her
        if (!e.getKeepLevel()) {
            e.setDroppedExp(Math.min(p.getLevel() * 7, 100));
        }
    }

    /** Nach dem Tod immer am /spawn respawnen */
    @EventHandler(priority = EventPriority.HIGH)
    public void onRespawn(PlayerRespawnEvent e) {
        if (!spawnOnDeath) {
            return;
        }
        Location spawn = getSpawn();
        if (spawn != null) {
            e.setRespawnLocation(spawn);
        }
    }

    /** Nach dem Leave beim nächsten Join zum /spawn teleportieren */
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (!spawnOnJoin) {
            return;
        }
        Player p = e.getPlayer();
        Location spawn = getSpawn();
        if (spawn == null || p.isDead()) {
            return; // Tote Spieler landen über das Respawn-Event am Spawn
        }
        p.teleportAsync(spawn);
    }

    @EventHandler
    public void onExpChange(PlayerExpChangeEvent e) {
        Player p = e.getPlayer();
        if (!isInCombat(p)) {
            return;
        }
        // XP im Kampf merken und erst nach dem Combat gutschreiben,
        // damit die Timer-Anzeige nicht gestört wird
        pendingXp.merge(p.getUniqueId(), e.getAmount(), Integer::sum);
        e.setAmount(0);
    }

    // ------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage(msg("players-only"));
            return true;
        }

        if (cmd.getName().equalsIgnoreCase("setspawn")) {
            getConfig().set("spawn", p.getLocation());
            saveConfig();
            send(p, "spawn-set");
            return true;
        }

        // /spawn
        if (isInCombat(p)) {
            send(p, "command-blocked");
            return true;
        }
        Location spawn = getSpawn();
        if (spawn == null) {
            send(p, "spawn-not-set");
            return true;
        }
        p.teleportAsync(spawn).thenAccept(ok -> {
            if (ok) {
                send(p, "teleported");
            }
        });
        return true;
    }

    // ------------------------------------------------------------------
    // Helfer
    // ------------------------------------------------------------------

    private Component msg(String key) {
        return MM.deserialize(getConfig().getString("messages." + key, key));
    }

    private void send(Player p, String key) {
        p.sendMessage(msg(key));
    }
}
