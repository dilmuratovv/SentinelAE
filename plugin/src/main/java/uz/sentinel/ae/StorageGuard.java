package uz.sentinel.ae;

import uz.sentinel.common.chunk.ChunkFilter;
import uz.sentinel.common.chunk.Raycaster;
import uz.sentinel.common.chunk.WorldOccluder;
import uz.sentinel.common.nms.Reflect;

import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Storage ESP protection and the packet guards (main thread side). Every player gets a {@link PacketGuard} in their
 * connection. Storage blocks arrive as air; this class reveals each one with a real block change once the player has
 * line of sight to one of its exposed faces within {@code storage-reveal-distance}. A revealed block stays revealed
 * until its chunk is sent again (the client already knows it).
 */
final class StorageGuard {
    private final Plugin plugin;
    private final Nms nms;
    private final java.util.function.Supplier<boolean[]> occluding;
    private volatile Settings settings;
    private final Map<UUID, ViewState> views = new ConcurrentHashMap<>();
    private final Map<UUID, PacketGuard> guards = new ConcurrentHashMap<>();
    /** Block key -> entity id of who broke it, for two ticks (to drop a concealed breaker's break effects). */
    final Map<Long, Integer> breakers = new ConcurrentHashMap<>();
    private final Map<Long, Long> breakerExpiry = new ConcurrentHashMap<>();
    private long tick;
    private long reveals, rehides, probes, injected, failedInjections, rays, sealedCount;

    StorageGuard(Plugin plugin, Nms nms, Settings settings, java.util.function.Supplier<boolean[]> occluding) {
        this.plugin = plugin; this.nms = nms; this.settings = settings; this.occluding = occluding;
    }

    /** /sae reload. Blocks taken off the list are shown at once; new ones are hidden in every chunk sent from now on. */
    void apply(Settings s) {
        boolean blocks = !s.storageBlocks().equals(settings.storageBlocks());
        if (blocks) {
            try { nms.storage(s.storageBlocks()); }
            catch (ReflectiveOperationException | RuntimeException e) {
                plugin.getLogger().warning("storage-esp.blocks could not be applied, a restart is needed: " + e);
            }
        }
        settings = s;
        for (PacketGuard g : guards.values()) g.apply(s);
        if (blocks) for (Player p : Bukkit.getOnlinePlayers()) uz.sentinel.common.Sched.onEntity(plugin, p, () -> showUnlisted(p));
    }

    private void showUnlisted(Player p) {
        ViewState v = views.get(p.getUniqueId());
        if (v == null) return;
        List<Long> all = new ArrayList<>();
        for (Set<Long> set : v.hidden.values()) all.addAll(set);
        World w = p.getWorld();
        for (long k : all) {
            int x = Reflect.keyX(k), y = Reflect.keyY(k), z = Reflect.keyZ(k);
            if (w.isChunkLoaded(x >> 4, z >> 4) && !settings.storageBlocks().contains(w.getType(x, y, z))) sendReal(p, k, false);
        }
    }

    ViewState view(Player p) { return views.get(p.getUniqueId()); }

    // ------------------------------------------------------------------ connection

    void inject(Player p) {
        ViewState view = views.computeIfAbsent(p.getUniqueId(), ViewState::new);
        refresh(p, view);
        Object raw = Reflect.channel(p);
        if (!(raw instanceof Channel ch)) { failedInjections++; return; }
        PacketGuard guard = new PacketGuard(view, nms, settings, breakers);
        guards.put(p.getUniqueId(), guard);
        ch.eventLoop().execute(() -> {
            try {
                if (ch.pipeline().get(PacketGuard.NAME) != null) ch.pipeline().remove(PacketGuard.NAME);
                if (ch.pipeline().get("packet_handler") != null) ch.pipeline().addBefore("packet_handler", PacketGuard.NAME, guard);
                else ch.pipeline().addLast(PacketGuard.NAME, guard);
                injected++;
            } catch (RuntimeException e) {
                failedInjections++;
            }
        });
    }

    void remove(Player p) {
        views.remove(p.getUniqueId());
        guards.remove(p.getUniqueId());
        Object raw = Reflect.channel(p);
        if (raw instanceof Channel ch && ch.isOpen()) ch.eventLoop().execute(() -> {
            try { if (ch.pipeline().get(PacketGuard.NAME) != null) ch.pipeline().remove(PacketGuard.NAME); } catch (RuntimeException ignored) { }
        });
    }

    void removeAll() { for (Player p : Bukkit.getOnlinePlayers()) remove(p); }

    /** Plugin disable: give every player the real storage blocks back, then leave their connections. */
    void releaseAll() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            ViewState v = views.get(p.getUniqueId());
            if (v != null) { v.bypass = true; revealAll(p, v); }
        }
        removeAll();
    }

    private void refresh(Player p, ViewState v) {
        World w = p.getWorld();
        if (!w.getUID().equals(v.world)) { v.clear(); v.world = w.getUID(); v.minY = w.getMinHeight(); }
        v.bypass = p.getGameMode() == GameMode.SPECTATOR || p.hasPermission("sentinel.ae.bypass");
    }

    /** The client is about to get every chunk again (world change, respawn): forget what it had. */
    void resetView(Player p) {
        ViewState v = views.get(p.getUniqueId());
        if (v != null) { v.clear(); refresh(p, v); }
    }

    void chunkUnloaded(Player p, int cx, int cz) {
        ViewState v = views.get(p.getUniqueId());
        if (v != null) v.dropChunk(Reflect.chunkKey(cx, cz));
    }

    /**
     * A player clicked (used or started breaking) a block. A legitimate client cannot click a storage block it was
     * sent as air or stone; a hacked one can send clicks at guessed positions within reach to find chests behind
     * walls. Unless the block is really in sight, the click is refused and nothing is revealed.
     */
    boolean refuseProbe(Player p, Block b) {
        if (!settings.storageEsp()) return false;
        ViewState v = views.get(p.getUniqueId());
        if (v == null || v.bypass) return false;
        long key = Reflect.key(b.getX(), b.getY(), b.getZ());
        if (!v.isHidden(key)) return false;
        if (visible(p, b.getX(), b.getY(), b.getZ())) { show(p, v, key); return false; }
        probes++;
        if (settings.debug()) plugin.getLogger().info("[debug] storage probe refused " + b.getType() + " " + b.getX() + ","
                + b.getY() + "," + b.getZ() + " by " + p.getName());
        return true;
    }

    /**
     * A player placed a storage block: it is in plain sight of them by definition. Their client has already drawn
     * it; the server's block update (and the acknowledgement that follows) must not be held back, or the client rolls
     * the prediction back to air and the chest vanishes until the next scan puts it back.
     */
    void placed(Block b, Player placer) {
        if (!settings.storageEsp() || !settings.storageBlocks().contains(b.getType())) return;
        ViewState v = views.get(placer.getUniqueId());
        if (v == null || v.bypass) return;
        long key = Reflect.key(b.getX(), b.getY(), b.getZ());
        v.markRevealed(key);
        v.lastSeen.put(key, tick);
    }

    void broken(Block b, Player breaker) {
        long key = Reflect.key(b.getX(), b.getY(), b.getZ());
        breakers.put(key, breaker.getEntityId());
        breakerExpiry.put(key, tick + 3);
    }

    /** Concealed subjects for the sound/particle filter, set by the visibility engine every tick. */
    void concealed(UUID viewer, int[] ids, double[] pos) {
        ViewState v = views.get(viewer);
        if (v != null) { v.concealedIds = ids; v.concealedPos = pos; }
    }

    // ------------------------------------------------------------------ main tick

    /** Paper: every player in one pass on the main thread. */
    void tick(long now) {
        tickGlobal(now);
        long budget = System.nanoTime() + settings.storageMicrosPerTick() * 1000L;
        // the budget is shared: start from a different player every tick so the same ones do not always use it up
        List<Player> online = new ArrayList<>(Bukkit.getOnlinePlayers());
        int n = online.size(), first = n == 0 ? 0 : (int) (now % n);
        for (int i = 0; i < n; i++) tickPlayer(online.get((first + i) % n), now, budget);
    }

    /** Expires the breaker marks; Folia calls it from the global region, then {@link #tickPlayer} per player. */
    void tickGlobal(long now) {
        tick = now;
        if (!breakerExpiry.isEmpty()) {
            for (Iterator<Map.Entry<Long, Long>> it = breakerExpiry.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Long, Long> e = it.next();
                if (e.getValue() <= now) { breakers.remove(e.getKey()); it.remove(); }
            }
        }
    }

    /** One player's storage blocks, on the thread that owns the player, until {@code budget} (System.nanoTime). */
    void tickPlayer(Player p, long now, long budget) {
        Settings s = settings;
        {
            ViewState v = views.get(p.getUniqueId());
            if (v == null) return;
            if ((now + p.getEntityId()) % 20 == 0) refresh(p, v);
            for (long[] keys; (keys = v.resend.poll()) != null; ) for (long k : keys) sendReal(p, k, false);
            if (!s.storageEsp() || v.bypass) {
                if (!v.hidden.isEmpty()) revealAll(p, v);
                return;
            }
            // new chunks and new storage blocks first: the player may be looking right at them
            for (long[] keys; (keys = v.fresh.poll()) != null; ) for (long k : keys) if (v.isHidden(k)) consider(p, v, k);
            // then everything hidden near the player, a few times a second, while the budget lasts
            if ((now + p.getEntityId()) % s.storageCheckTicks() == 0 && System.nanoTime() < budget) scan(p, v, budget);
        }
    }

    private void scan(Player p, ViewState v, long budget) {
        Location eye = p.getEyeLocation();
        int pcx = eye.getBlockX() >> 4, pcz = eye.getBlockZ() >> 4;
        int reach = (int) Math.ceil(settings.storageRevealDistance() / 16.0) + 1;
        // Revealed blocks that have been out of sight for a while go back to hidden: an ESP that does not keep its
        // own record (most do not) loses them again. Not within 16 blocks, where the player may turn back any moment.
        long rehide = settings.storageRehideTicks();
        if (rehide > 0 && !v.revealed.isEmpty()) {
            // at most half of what is left, from where the last scan stopped, so a big base cannot starve the rest
            long rehideBudget = System.nanoTime() + Math.max(0, budget - System.nanoTime()) / 2;
            List<Long> all = new ArrayList<>();
            for (Set<Long> set : v.revealed.values()) all.addAll(set);
            int size = all.size(), start = size == 0 ? 0 : v.rehideCursor % size, done = 0;
            for (; done < size; done++) {
                if (System.nanoTime() > rehideBudget) break;
                long k = all.get((start + done) % size);
                int x = Reflect.keyX(k), y = Reflect.keyY(k), z = Reflect.keyZ(k);
                if (visible(p, x, y, z)) { v.lastSeen.put(k, tick); continue; }
                long seen = v.lastSeen.computeIfAbsent(k, kk -> tick);
                double dx = x + 0.5 - eye.getX(), dy = y + 0.5 - eye.getY(), dz = z + 0.5 - eye.getZ();
                if (tick - seen >= rehide && dx * dx + dy * dy + dz * dz > 256) rehideBlock(p, v, k);
            }
            v.rehideCursor = size == 0 ? 0 : (start + done) % size;
        }
        // Hidden blocks near the player, resuming where the last scan ran out of budget (the list always starts from
        // the same place, so blocks late in it would never be looked at on a big base).
        int start = v.scanCursor, index = 0;
        long here = ((long) pcx << 32) | (pcz & 0xFFFFFFFFL);
        if (here != v.scanChunk) { v.scanChunk = here; start = 0; }
        List<Map.Entry<Long, Set<Long>>> near = nearestFirst(v.open, pcx, pcz, reach);
        for (int pass = 0; pass < 2; pass++) {
            index = 0;
            for (Map.Entry<Long, Set<Long>> e : near) {
                for (Long k : e.getValue().toArray(new Long[0])) {
                    boolean early = index++ < start;
                    if (pass == 0 ? early : !early) continue;
                    if (v.isSealed(k)) continue;
                    if (System.nanoTime() > budget) { v.scanCursor = index - 1; return; }
                    consider(p, v, k);
                }
            }
            if (start == 0) break;
        }
        v.scanCursor = 0;
    }

    /**
     * The chunks within reach, nearest to the player first: what the player can see is usually close, so it is looked
     * at first when the budget is short (the order is stable while the player stays in the same chunk).
     */
    static List<Map.Entry<Long, Set<Long>>> nearestFirst(Map<Long, Set<Long>> byChunk, int pcx, int pcz, int reach) {
        List<Map.Entry<Long, Set<Long>>> out = new ArrayList<>();
        for (Map.Entry<Long, Set<Long>> e : byChunk.entrySet()) {
            long ck = e.getKey();
            int cx = (int) (ck >> 32), cz = (int) ck;
            if (Math.abs(cx - pcx) <= reach && Math.abs(cz - pcz) <= reach && !e.getValue().isEmpty()) out.add(e);
        }
        out.sort(java.util.Comparator.<Map.Entry<Long, Set<Long>>>comparingInt(e -> {
            long ck = e.getKey();
            int dx = (int) (ck >> 32) - pcx, dz = (int) ck - pcz;
            return dx * dx + dz * dz;
        }).thenComparingLong(Map.Entry::getKey));
        return out;
    }

    private void consider(Player p, ViewState v, long key) {
        int s = sight(p, Reflect.keyX(key), Reflect.keyY(key), Reflect.keyZ(key));
        if (s > 0) show(p, v, key);
        else if (s < 0) { v.seal(key); sealedCount++; }
    }

    private void show(Player p, ViewState v, long key) {
        sendReal(p, key, true);
        if (v.isRevealed(key)) v.lastSeen.put(key, tick);
    }

    /** Sends the stand-in block again (air, or stone for full blocks) and marks the block hidden. */
    private void rehideBlock(Player p, ViewState v, long key) {
        World w = p.getWorld();
        int x = Reflect.keyX(key), y = Reflect.keyY(key), z = Reflect.keyZ(key);
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return;
        Block b = w.getBlockAt(x, y, z);
        v.lastSeen.remove(key);
        if (!settings.storageBlocks().contains(b.getType())) { v.unhide(key); return; }
        v.hide(key);
        v.standIns.add(key);
        rehides++;
        p.sendBlockChange(b.getLocation(), (b.getType().isOccluding() ? org.bukkit.Material.STONE : org.bukkit.Material.AIR).createBlockData());
        if (settings.debug()) plugin.getLogger().info("[debug] storage rehide " + b.getType() + " " + x + "," + y + "," + z + " for " + p.getName());
    }

    private void revealAll(Player p, ViewState v) {
        List<Long> all = new ArrayList<>();
        for (Set<Long> set : v.hidden.values()) all.addAll(set);
        for (long k : all) sendReal(p, k, true);
    }

    /** Sends the real block (and its block entity data) to the player. */
    private void sendReal(Player p, long key, boolean reveal) {
        ViewState v = views.get(p.getUniqueId());
        if (v == null) return;
        World w = p.getWorld();
        int x = Reflect.keyX(key), y = Reflect.keyY(key), z = Reflect.keyZ(key);
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return;
        Block b = w.getBlockAt(x, y, z);
        BlockState state = b.getState(false);
        boolean storage = settings.storageBlocks().contains(b.getType());
        if (storage) v.markRevealed(key); else v.unhide(key);
        if (reveal) reveals++;
        if (settings.debug()) plugin.getLogger().info("[debug] storage " + (reveal ? "reveal " : "send ") + b.getType() + " " + x + "," + y + "," + z + " to " + p.getName());
        Location loc = b.getLocation();
        p.sendBlockChange(loc, b.getBlockData());
        if (state instanceof TileState tile) {
            try { p.sendBlockUpdate(loc, tile); } catch (RuntimeException ignored) { /* no client-side data for this one */ }
        }
    }

    /**
     * Line of sight from the player's eyes to an exposed face of the block (a point just outside each face that
     * points at the player, five points per face), within the reveal distance.
     */
    /**
     * Blocks that cover the face of a storage block next to them although light passes them: other chests and shulker
     * boxes. The face of a chest in the middle of a row cannot be seen through its neighbours, so it is not tested
     * (in a big storage room most hidden faces are of this kind).
     */
    private static final java.util.Set<org.bukkit.Material> COVERS = coverSet();

    private static java.util.Set<org.bukkit.Material> coverSet() {
        java.util.Set<org.bukkit.Material> s = java.util.EnumSet.of(org.bukkit.Material.CHEST, org.bukkit.Material.TRAPPED_CHEST,
                org.bukkit.Material.ENDER_CHEST);
        for (org.bukkit.Material m : org.bukkit.Material.values()) {
            if (!m.isLegacy() && m.name().endsWith("SHULKER_BOX")) s.add(m);
        }
        return s;
    }

    boolean visible(Player p, int bx, int by, int bz) { return sight(p, bx, by, bz) > 0; }

    /** 1: in sight; 0: not in sight now; -1: every face covered (cannot be seen until a neighbour changes). */
    int sight(Player p, int bx, int by, int bz) {
        // which faces are open at all: a block with none open is sealed, wherever the player is (checked first, so
        // blocks far away get sealed too and are never looked at again until something next to them changes)
        World world = p.getWorld();
        WorldOccluder occ = new WorldOccluder(world, occluding.get());
        int open = 0;
        for (int face = 0; face < 6; face++) {
            int nx = face == 0 ? -1 : face == 1 ? 1 : 0, ny = face == 2 ? -1 : face == 3 ? 1 : 0, nz = face == 4 ? -1 : face == 5 ? 1 : 0;
            if (occ.occludes(bx + nx, by + ny, bz + nz)) continue;                             // face covered
            // behind the next chest; a neighbour in an unloaded chunk is not read (getType would load it synchronously)
            // and counts as open, like the occluder treats it
            if (world.isChunkLoaded((bx + nx) >> 4, (bz + nz) >> 4)
                    && COVERS.contains(world.getType(bx + nx, by + ny, bz + nz))) continue;
            open |= 1 << face;
        }
        if (open == 0) return -1;
        Location eye = p.getEyeLocation();
        double ex = eye.getX(), ey = eye.getY(), ez = eye.getZ();
        double cx = bx + 0.5, cy = by + 0.5, cz = bz + 0.5;
        double d2 = (cx - ex) * (cx - ex) + (cy - ey) * (cy - ey) + (cz - ez) * (cz - ez);
        double max = settings.storageRevealDistance();
        if (d2 > max * max) return 0;
        if (d2 < 4) return 1; // inside the block's reach box
        for (int face = 0; face < 6; face++) {
            if ((open & (1 << face)) == 0) continue;
            int nx = face == 0 ? -1 : face == 1 ? 1 : 0, ny = face == 2 ? -1 : face == 3 ? 1 : 0, nz = face == 4 ? -1 : face == 5 ? 1 : 0;
            double fx = cx + nx * 0.55, fy = cy + ny * 0.55, fz = cz + nz * 0.55;
            if ((ex - fx) * nx + (ey - fy) * ny + (ez - fz) * nz <= 0) continue;              // face points away
            for (int k = 0; k < 5; k++) {
                double u = k == 1 ? -0.35 : k == 2 ? 0.35 : 0, w = k == 3 ? -0.35 : k == 4 ? 0.35 : 0;
                double px = fx, py = fy, pz = fz;
                if (nx != 0) { py += u; pz += w; } else if (ny != 0) { px += u; pz += w; } else { px += u; py += w; }
                rays++;
                if (Raycaster.clearToEye(px, py, pz, ex, ey, ez, occ)) return 1;
            }
        }
        return 0;
    }

    String status() {
        int hidden = 0, revealed = 0;
        long rewritten = 0, dropped = 0;
        for (ViewState v : views.values()) {
            for (Set<Long> s : v.hidden.values()) hidden += s.size();
            for (Set<Long> s : v.revealed.values()) revealed += s.size();
        }
        for (PacketGuard g : guards.values()) { rewritten += g.rewritten; dropped += g.dropped; }
        return "storage ESP " + (settings.storageEsp() ? "on" : "off") + " (" + nms.storageStates() + " block states): hidden="
                + hidden + ", revealed=" + revealed + ", reveals=" + reveals + ", rehides=" + rehides + ", probes refused=" + probes + ", chunks rewritten=" + rewritten
                + ", chunks unreadable/ambiguous/rejected=" + ChunkFilter.UNPARSED.sum() + "/" + ChunkFilter.AMBIGUOUS.sum() + "/" + ChunkFilter.REJECTED.sum()
                + ", packets dropped=" + dropped + ", connections=" + injected + (failedInjections > 0 ? ", injection failures=" + failedInjections : "")
                + ", rays=" + rays + ", sealed=" + sealedCount;
    }
}
