package uz.sentinel.ae;

import uz.sentinel.common.Msg;
import uz.sentinel.common.Sched;
import uz.sentinel.common.SentinelCommand;
import uz.sentinel.common.chunk.ChunkFilter;
import uz.sentinel.common.config.ConfigMigration;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import io.papermc.paper.event.player.PlayerTrackEntityEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Anti-ESP: protected entities are only sent to a player while that player could actually see them. */
public final class SentinelAE extends JavaPlugin implements Listener {
    private VisibilityEngine engine;
    private volatile StorageGuard guard;
    private final java.util.Set<java.util.UUID> exported = new java.util.HashSet<>();
    private final java.util.Map<java.util.UUID, Sched.Task> viewerTasks = new java.util.concurrent.ConcurrentHashMap<>();
    private final Msg msg = new Msg("SentinelAE");
    private volatile long ticks;
    private volatile boolean released;

    @Override public void onEnable() {
        // 2.x: debug was the last key; it is the same key in 3.0.0, only the header and messages are new
        ConfigMigration.run(this, java.util.Map.of(), java.util.Set.of(),
                java.util.Map.of("max-micros-per-tick", 2500, "storage-esp.max-micros-per-tick", 1500));
        ChunkFilter.expect(getServer().getMinecraftVersion());
        PacketGuard.warn = getLogger()::warning;
        Settings settings = load();
        // Folia keeps trackers per region, not in the map TrackerAccess reads: the public hide/show API is used there.
        TrackerAccess access = settings.apiOnly() || Sched.folia() || getServer().getWorlds().isEmpty() ? null
                : TrackerAccess.create(getServer().getWorlds().get(0), craftPlayerClass(), getLogger()::warning);
        if (settings.apiOnly() || Sched.folia()) getLogger().info("tracker-mode: api (hidden players leave the tab list while concealed).");
        engine = new VisibilityEngine(this, settings, access);
        released = false;
        getServer().getPluginManager().registerEvents(this, this);
        // The plugin may start while players are online and entities are already being sent to them (Paper only:
        // Folia cannot reload plugins).
        if (!Sched.folia()) for (Player viewer : getServer().getOnlinePlayers()) {
            for (Entity entity : viewer.getWorld().getEntities()) {
                if (entity.getTrackedBy().contains(viewer)) engine.adopt(viewer, entity);
            }
        }
        startGuard(settings);
        if (Sched.folia()) {
            Sched.globalTimer(this, () -> { ticks++; StorageGuard g = guard; if (g != null) g.tickGlobal(ticks); }, 1, 1);
            for (Player p : getServer().getOnlinePlayers()) startViewer(p);
        } else {
            Sched.globalTimer(this, this::tick, 1, 1);
        }
        SentinelCommand cmd = new SentinelCommand(this, "ae", msg, this::reload, this::stats)
                .sub("status", "status", "status", "himoya holati va statistika", (s, l, a) -> msg.send(s, "&7" + getProtectionStatus()))
                .sub("check", "check", "check <ko'ruvchi> <subyekt>", "bitta juftlik uchun qaror", this::check,
                        (s, a) -> a.length <= 2 ? SentinelCommand.players(s, a[a.length - 1]) : java.util.List.of());
        cmd.register("sae");
        getLogger().info("SentinelAE " + getPluginMeta().getVersion() + " enabled on " + Sched.serverName() + ".");
    }

    /** Starts the packet guard when the settings need one (on enable, or on a reload that turns the first of them on). */
    private void startGuard(Settings settings) {
        if (!settings.storageEsp() && !settings.hideSounds()) return;
        Nms nms = Nms.create(settings.storageBlocks(), getLogger()::warning);
        if (nms == null) return;
        StorageGuard g = new StorageGuard(this, nms, settings, engine::occluding);
        guard = g;
        for (Player p : getServer().getOnlinePlayers()) Sched.onEntity(this, p, () -> g.inject(p));
        getLogger().info("Packet guard on: storage ESP " + (settings.storageEsp() ? "hidden (" + nms.storageStates() + " block states)" : "off")
                + ", sounds and particles of concealed subjects " + (settings.hideSounds() ? "hidden" : "kept") + ".");
    }

    private java.util.Map<String, Object> stats() {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("Holat", engine == null ? "o'chiq" : engine.direct() ? "tracker (to'g'ridan)" : "hide/show API");
        out.put("Storage ESP", guard == null || !engineSettings.storageEsp() ? "o'chiq" : "yoqilgan");
        return out;
    }

    /** Folia: each viewer is checked on its own region thread, with an equal share of the per-tick budget. */
    private void startViewer(Player p) {
        Sched.Task old = viewerTasks.put(p.getUniqueId(), Sched.entityTimer(this, p, () -> tickViewer(p), 1, 1));
        if (old != null) old.cancel();
    }

    private void tickViewer(Player p) {
        if (released || engine == null) return;
        int n = Math.max(1, getServer().getOnlinePlayers().size());
        Settings s = engineSettings;
        engine.tickViewer(p, ticks, Math.max(50_000L, s.maxNanosPerTick() / n));
        StorageGuard g = guard;
        if (g == null) return;
        if (engine.settingsHideSounds()) {
            boolean[] any = {false};
            engine.exportConcealed(p.getUniqueId(), data -> { any[0] = true; g.concealed(p.getUniqueId(), (int[]) data[0], (double[]) data[1]); });
            if (!any[0]) g.concealed(p.getUniqueId(), new int[0], new double[0]);
        }
        g.tickPlayer(p, ticks, System.nanoTime() + Math.max(30_000L, s.storageMicrosPerTick() * 1000L / n));
    }

    private void tick() {
        engine.tick(++ticks);
        StorageGuard g = guard;
        if (g == null) return;
        if (engine.settingsHideSounds()) {
            java.util.Set<java.util.UUID> now = new java.util.HashSet<>();
            engine.exportConcealed((viewer, data) -> { now.add(viewer); g.concealed(viewer, (int[]) data[0], (double[]) data[1]); });
            for (java.util.UUID old : exported) if (!now.contains(old)) g.concealed(old, new int[0], new double[0]);
            exported.clear();
            exported.addAll(now);
        }
        g.tick(ticks);
    }

    private Class<?> craftPlayerClass() {
        try {
            String pkg = getServer().getClass().getPackageName();
            return Class.forName(pkg + ".entity.CraftPlayer");
        } catch (ClassNotFoundException e) {
            return Object.class; // TrackerAccess.create then reports the problem and the fallback is used
        }
    }

    private volatile Settings engineSettings;

    private Settings load() {
        reloadConfig();
        msg.load(getConfig().getConfigurationSection("messages"));
        Settings s = Settings.from(getConfig(), getLogger()::warning);
        engineSettings = s;
        return s;
    }

    private void reload() {
        Settings fresh = load();
        engine.apply(fresh);
        if (guard != null) guard.apply(fresh); else startGuard(fresh);
    }

    // ------------------------------------------------------------------ events

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void track(PlayerTrackEntityEvent event) {
        if (engine == null || released || engine.allowTrack(event.getPlayer(), event.getEntity())) return;
        event.setCancelled(true);
        engine.refused(event.getPlayer(), event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        Sched.Task t = viewerTasks.remove(event.getPlayer().getUniqueId());
        if (t != null) t.cancel();
        engine.forget(event.getPlayer());
        if (guard != null) guard.remove(event.getPlayer());
    }

    /** LOWEST: the guard must be in the connection before the first chunk goes out. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void join(org.bukkit.event.player.PlayerJoinEvent event) {
        if (guard != null) guard.inject(event.getPlayer());
        if (Sched.folia()) startViewer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void chunkUnload(io.papermc.paper.event.packet.PlayerChunkUnloadEvent event) {
        if (guard != null) guard.chunkUnloaded(event.getPlayer(), event.getChunk().getX(), event.getChunk().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blockBreak(org.bukkit.event.block.BlockBreakEvent event) {
        VisibilityEngine.blocksChanged();
        if (guard != null) guard.broken(event.getBlock(), event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blockPlace(org.bukkit.event.block.BlockPlaceEvent event) {
        VisibilityEngine.blocksChanged();
        if (guard != null) guard.placed(event.getBlockPlaced(), event.getPlayer());
    }

    // Other block changes only invalidate cached line-of-sight results (a full check runs at least once a second).
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void explode(org.bukkit.event.entity.EntityExplodeEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blockExplode(org.bukkit.event.block.BlockExplodeEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void pistonOut(org.bukkit.event.block.BlockPistonExtendEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void pistonIn(org.bukkit.event.block.BlockPistonRetractEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void burn(org.bukkit.event.block.BlockBurnEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void fade(org.bukkit.event.block.BlockFadeEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void form(org.bukkit.event.block.BlockFormEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void entityBlock(org.bukkit.event.entity.EntityChangeBlockEvent event) { VisibilityEngine.blocksChanged(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void grow(org.bukkit.event.world.StructureGrowEvent event) { VisibilityEngine.blocksChanged(); }

    /** Clicks on a hidden storage block that is not in sight are probes: refused (see StorageGuard#refuseProbe). */
    @EventHandler(priority = EventPriority.LOWEST)
    public void interact(org.bukkit.event.player.PlayerInteractEvent event) {
        if (guard == null || event.getClickedBlock() == null) return;
        var action = event.getAction();
        if (action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK && action != org.bukkit.event.block.Action.LEFT_CLICK_BLOCK) return;
        if (guard.refuseProbe(event.getPlayer(), event.getClickedBlock())) {
            event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
            event.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void damage(org.bukkit.event.block.BlockDamageEvent event) {
        if (guard != null && guard.refuseProbe(event.getPlayer(), event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void removed(EntityRemoveFromWorldEvent event) {
        if (!(event.getEntity() instanceof Player)) engine.forget(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void worldUnload(org.bukkit.event.world.WorldUnloadEvent event) { engine.forgetWorld(event.getWorld()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) { engine.resetMotion(event.getPlayer()); later(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void entityTeleport(org.bukkit.event.entity.EntityTeleportEvent event) {
        engine.resetMotion(event.getEntity());
        later(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void world(PlayerChangedWorldEvent event) {
        engine.resetMotion(event.getPlayer());
        later(event.getPlayer());
        if (guard != null) guard.resetView(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawn(PlayerRespawnEvent event) {
        engine.resetMotion(event.getPlayer());
        later(event.getPlayer());
        if (guard != null) guard.resetView(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void gameMode(PlayerGameModeChangeEvent event) { later(event.getPlayer()); }

    private void later(Entity entity) {
        Sched.entity(this, entity, () -> { if (engine != null) engine.touch(entity); });
    }

    /** Fired while this plugin is still enabled, so concealed entities can be handed back to the tracker. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void disabling(PluginDisableEvent event) {
        if (event.getPlugin() == this) release();
    }

    private void release() {
        if (released || engine == null) return;
        released = true;
        engine.releaseAll();
        if (guard != null) { guard.releaseAll(); guard = null; }
    }

    @Override public void onDisable() {
        release();
        viewerTasks.values().forEach(Sched.Task::cancel);
        viewerTasks.clear();
        Sched.cancelAll(this);
    }

    // ------------------------------------------------------------------ commands

    /** Read-only status for SentinelGuard. */
    public String getProtectionStatus() {
        return engine == null ? "disabled" : engine.status() + (guard == null ? "" : "; " + guard.status());
    }

    private void check(CommandSender sender, String label, String[] args) {
        if (args.length != 2) { msg.key(sender, "usage", "label", label, "usage", "check <ko'ruvchi> <subyekt>"); return; }
        Player viewer = Bukkit.getPlayerExact(args[0]);
        if (viewer == null) { msg.key(sender, "player-not-found"); return; }
        Sched.onEntity(this, viewer, () -> {
            Entity subject = Bukkit.getPlayerExact(args[1]);
            if (subject == null) for (Entity e : viewer.getWorld().getEntities()) if (e.getUniqueId().toString().equals(args[1])) subject = e;
            if (subject == null) { msg.key(sender, "player-not-found"); return; }
            msg.send(sender, "&7" + engine.explain(viewer, subject));
        });
    }
}
