package uz.sentinel.ae;

import uz.sentinel.common.chunk.ChunkFilter;
import uz.sentinel.common.chunk.ChunkPackets;
import uz.sentinel.common.nms.Reflect;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Outbound packet filter for one player (Netty thread). Rewrites chunk data so storage blocks arrive as air, keeps
 * later block updates of hidden storage blocks away, and drops the sounds, particles and block-break animations that
 * would give away a concealed subject or a hidden chest. Every rule fails open: an unexpected packet shape is sent
 * unchanged.
 */
final class PacketGuard extends ChannelOutboundHandlerAdapter {
    static final String NAME = "sentinel_ae";

    private final ViewState view;
    private final Nms nms;
    private volatile Settings settings;
    private final Map<Long, Integer> breakers; // block key -> entity id of the player breaking it (main thread writes)
    volatile long rewritten, dropped;
    /** Where chunk packets that are left alone are reported (set by the plugin). */
    static volatile java.util.function.Consumer<String> warn = s -> { };
    private static final java.util.concurrent.atomic.AtomicLong LAST_WARN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicBoolean COPY_WARNED = new java.util.concurrent.atomic.AtomicBoolean();

    void apply(Settings s) { settings = s; }

    PacketGuard(ViewState view, Nms nms, Settings settings, Map<Long, Integer> breakers) {
        this.view = view; this.nms = nms; this.settings = settings; this.breakers = breakers;
    }

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        Object out;
        try { out = filter(msg); } catch (Throwable t) { out = msg; }
        if (out == null) { dropped++; promise.trySuccess(); return; }
        super.write(ctx, out, promise);
    }

    /** Returns the packet to send (possibly a new one), or null to drop it. */
    private Object filter(Object msg) throws Exception {
        if (view.bypass) return msg;
        String name = msg.getClass().getSimpleName();
        switch (name) {
            case "ClientboundBundlePacket": {
                Object subs = Reflect.call(msg, "subPackets");
                if (!(subs instanceof Iterable<?> it)) return msg;
                List<Object> kept = new ArrayList<>();
                boolean changed = false;
                for (Object p : it) {
                    Object f = filter(p);
                    if (f != p) changed = true;
                    if (f != null) kept.add(f);
                }
                return changed ? nms.bundle(kept) : msg;
            }
            case "ClientboundLevelChunkWithLightPacket": return settings.storageEsp() ? chunk(msg) : msg;
            case "ClientboundBlockUpdatePacket": return settings.storageEsp() ? blockUpdate(msg) : msg;
            case "ClientboundSectionBlocksUpdatePacket": return settings.storageEsp() ? sectionUpdate(msg) : msg;
            case "ClientboundBlockEventPacket":
            case "ClientboundBlockEntityDataPacket": {
                Object pos = Reflect.call(msg, "getPos", "pos");
                return pos != null && view.isHidden(Reflect.blockKey(pos)) ? null : msg;
            }
            case "ClientboundSoundPacket": {
                double[] p = position(msg, true);
                if (p == null) return msg;
                if (settings.hideSounds() && view.nearConcealed(p[0], p[1], p[2])) return null;
                return settings.storageEsp() && view.nearHidden(p[0], p[1], p[2]) ? null : msg;
            }
            case "ClientboundSoundEntityPacket": {
                int id = Reflect.i(msg, "getId", "id");
                return settings.hideSounds() && view.concealedId(id) ? null : msg;
            }
            case "ClientboundLevelParticlesPacket": {
                if (!settings.hideSounds()) return msg;
                double[] p = position(msg, false);
                return p != null && view.nearConcealed(p[0], p[1], p[2]) ? null : msg;
            }
            case "ClientboundBlockDestructionPacket": {
                int id = Reflect.i(msg, "getId", "id");
                return settings.hideSounds() && view.concealedId(id) ? null : msg;
            }
            case "ClientboundLevelEventPacket": {
                Object pos = Reflect.call(msg, "getPos", "pos");
                if (pos == null) return msg;
                long key = Reflect.blockKey(pos);
                if (settings.storageEsp() && view.isHidden(key)) return null;
                Integer breaker = breakers.get(key); // block broken by a concealed player: its particles and sound
                return settings.hideSounds() && breaker != null && view.concealedId(breaker) ? null : msg;
            }
            default: return msg;
        }
    }

    private static double[] position(Object msg, boolean fixedPoint) {
        Object x = Reflect.call(msg, "getX", "x"), y = Reflect.call(msg, "getY", "y"), z = Reflect.call(msg, "getZ", "z");
        if (!(x instanceof Number nx) || !(y instanceof Number ny) || !(z instanceof Number nz)) return null;
        // the sound packet stores 1/8 blocks as ints; its class getters return blocks, a record accessor the raw int
        double f = fixedPoint && x instanceof Integer ? 8.0 : 1.0;
        return new double[]{nx.doubleValue() / f, ny.doubleValue() / f, nz.doubleValue() / f};
    }

    /** Returns the packet to send: the original, or this player's copy with storage blocks hidden. */
    private Object chunk(Object packet) {
        Object data = Reflect.call(packet, "getChunkData", "chunkData");
        int cx = Reflect.i(packet, "getX", "x"), cz = Reflect.i(packet, "getZ", "z");
        if (data == null || cx == Integer.MIN_VALUE) return packet;
        Object raw = Reflect.get(data, "buffer");
        if (!(raw instanceof byte[] buf)) return packet;
        long chunk = Reflect.chunkKey(cx, cz);
        view.dropChunk(chunk); // a resend replaces everything the client knew about this chunk
        long before = ChunkFilter.UNPARSED.sum() + ChunkFilter.AMBIGUOUS.sum() + ChunkFilter.REJECTED.sum();
        ChunkFilter.Result r = ChunkFilter.hide(buf, nms::replacement);
        if (r == null) {
            // A chunk this filter cannot read exactly is also one a packet reader (an anticheat) may choke on; name it.
            long now = System.currentTimeMillis(), last = LAST_WARN.get();
            if (ChunkFilter.UNPARSED.sum() + ChunkFilter.AMBIGUOUS.sum() + ChunkFilter.REJECTED.sum() > before
                    && now - last > 30_000 && LAST_WARN.compareAndSet(last, now)) {
                StringBuilder head = new StringBuilder();
                for (int i = 0; i < Math.min(24, buf.length); i++) head.append(String.format("%02x", buf[i]));
                warn.accept("Chunk packet left unchanged (x=" + cx + " z=" + cz + ", " + buf.length + " bytes, starts " + head + "): unreadable="
                        + ChunkFilter.UNPARSED.sum() + " ambiguous=" + ChunkFilter.AMBIGUOUS.sum() + " rejected=" + ChunkFilter.REJECTED.sum());
            }
            return packet;
        }
        if (!r.changed()) return packet;
        rewritten++;
        int minY = view.minY;
        long[] keys = new long[r.hidden().length];
        for (int i = 0; i < keys.length; i++) {
            int h = r.hidden()[i], section = h >>> 12, local = h & 0xFFF;
            keys[i] = Reflect.key((cx << 4) + (local & 15), minY + (section << 4) + (local >>> 8), (cz << 4) + ((local >>> 4) & 15));
            view.hide(keys[i]);
        }
        // The block entity list would name every chest: this player's copy leaves out the entries of hidden blocks.
        Object list = Reflect.get(data, "blockEntitiesData");
        List<Object> kept = null;
        if (list instanceof List<?> l) {
            kept = new ArrayList<>(l.size());
            for (Object info : l) if (!hiddenEntity(info, cx, cz)) kept.add(info);
        }
        Map<String, Object> changes = new java.util.HashMap<>(4);
        changes.put("buffer", r.data());
        if (kept != null) changes.put("blockEntitiesData", kept);
        Object out = ChunkPackets.withData(packet, changes);
        if (out == null) {
            // Unknown packet shape: fall back to rewriting the packet's own data (correct unless Paper shares it).
            System.arraycopy(r.data(), 0, buf, 0, buf.length);
            if (list instanceof List<?> l) {
                try { l.removeIf(info -> hiddenEntity(info, cx, cz)); }
                catch (UnsupportedOperationException ignored) { /* an immutable list: the block entities stay, their blocks are air */ }
            }
            out = packet;
            if (!COPY_WARNED.getAndSet(true)) warn.accept("Chunk packets cannot be copied on this server version; rewriting them in place.");
        }
        view.fresh.add(keys);
        return out;
    }

    private boolean hiddenEntity(Object info, int cx, int cz) {
        Object xz = Reflect.get(info, "packedXZ"), y = Reflect.get(info, "y");
        if (!(xz instanceof Integer p) || !(y instanceof Integer yy)) return false;
        int lx = (p >> 4) & 15, lz = p & 15;
        return view.isHidden(Reflect.key((cx << 4) + lx, yy, (cz << 4) + lz));
    }

    private Object blockUpdate(Object packet) {
        Object pos = Reflect.call(packet, "getPos", "pos");
        Object state = Reflect.call(packet, "getBlockState", "blockState");
        if (pos == null || state == null) return packet;
        long key = Reflect.blockKey(pos);
        view.unsealAround(key);
        if (nms.isStorage(nms.stateId(state))) {
            if (view.isRevealed(key)) return packet;
            view.hide(key);
            view.fresh.add(new long[]{key});
            return null; // the client keeps what it has; the main thread reveals it once it is in sight
        }
        if (view.standIns.remove(key)) return packet; // our own rehide: the block is still there and still hidden
        view.unhide(key);
        return packet;
    }

    /**
     * The same section update object goes to every player near the chunk, so it is never changed here. When it would
     * show this player a hidden or new storage block, it is dropped for this player and the main thread sends the
     * other blocks of it one by one.
     */
    private Object sectionUpdate(Object packet) {
        Object section = Reflect.get(packet, "sectionPos");
        Object positions = Reflect.get(packet, "positions");
        Object states = Reflect.get(packet, "states");
        if (section == null || !(positions instanceof short[] ps) || !(states instanceof Object[] ss)) return packet;
        int sx = Reflect.i(section, "getX", "x") << 4, sy = Reflect.i(section, "getY", "y") << 4, sz = Reflect.i(section, "getZ", "z") << 4;
        long[] keys = new long[ps.length];
        boolean[] storage = new boolean[ps.length];
        boolean drop = false;
        for (int i = 0; i < ps.length && i < ss.length; i++) {
            short s = ps[i];
            keys[i] = Reflect.key(sx + ((s >>> 8) & 15), sy + (s & 15), sz + ((s >>> 4) & 15));
            view.unsealAround(keys[i]);
            storage[i] = nms.isStorage(nms.stateId(ss[i]));
            if (storage[i] && !view.isRevealed(keys[i])) drop = true;
        }
        if (!drop) {
            for (int i = 0; i < keys.length; i++) if (!storage[i]) view.unhide(keys[i]);
            return packet;
        }
        List<Long> fresh = new ArrayList<>(), others = new ArrayList<>();
        for (int i = 0; i < keys.length; i++) {
            if (storage[i] && !view.isRevealed(keys[i])) { view.hide(keys[i]); fresh.add(keys[i]); }
            else { if (!storage[i]) view.unhide(keys[i]); others.add(keys[i]); }
        }
        view.fresh.add(fresh.stream().mapToLong(Long::longValue).toArray());
        if (!others.isEmpty()) view.resend.add(others.stream().mapToLong(Long::longValue).toArray());
        return null;
    }
}
