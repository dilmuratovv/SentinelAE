package uz.sentinel.ae;

import uz.sentinel.common.nms.Reflect;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * What the network thread needs to know about one viewer, written by the main thread. Storage positions are packed
 * block keys ({@link Nms#key}), grouped by chunk so a chunk resend or unload can drop them at once.
 */
final class ViewState {
    final UUID id;
    volatile UUID world;
    volatile int minY;
    volatile boolean bypass;
    /** Storage blocks the client has as air. */
    final Map<Long, Set<Long>> hidden = new ConcurrentHashMap<>();
    /** Storage blocks the client has really (revealed after line of sight); updates for them pass. */
    final Map<Long, Set<Long>> revealed = new ConcurrentHashMap<>();
    /**
     * Hidden blocks with every face covered (by an opaque block or another chest): nothing can see them until a block
     * next to them changes, so scans skip them. The network thread unseals them when it passes a block change next to
     * them or a chunk next to theirs (the client is told about every change it could ever see).
     */
    final Map<Long, Set<Long>> sealed = new ConcurrentHashMap<>();
    /**
     * Positions the main thread is hiding again with a stand-in block change of its own: the packet filter must not
     * read that stand-in (air or stone) as "no storage block here any more" and forget the block.
     */
    final Set<Long> standIns = ConcurrentHashMap.newKeySet();
    /** Newly hidden positions for the main thread to check (chunk sends, block updates). */
    final ConcurrentLinkedQueue<long[]> fresh = new ConcurrentLinkedQueue<>();
    /** Blocks whose update was held back with a hidden one in the same packet: the main thread sends them. */
    final ConcurrentLinkedQueue<long[]> resend = new ConcurrentLinkedQueue<>();
    /** Concealed subjects: entity ids and positions (x, y, z per id), replaced as a whole every tick. */
    volatile int[] concealedIds = new int[0];
    volatile double[] concealedPos = new double[0];

    /** When each revealed storage block was last in sight (for hiding it again); dropped with its chunk. */
    final Map<Long, Long> lastSeen = new ConcurrentHashMap<>();

    /** Main thread only: where the last scan of hidden / revealed blocks stopped (see StorageGuard#scan). */
    int scanCursor, rehideCursor;
    /** Main thread only: the chunk the player was in at the last scan (a new one starts the scan nearest again). */
    long scanChunk = Long.MIN_VALUE;

    ViewState(UUID id) { this.id = id; }

    /**
     * Hidden blocks that are not sealed: the only ones a scan has to look at. Kept in step with {@link #hidden} and
     * {@link #sealed} under this object's lock (the network thread hides and unseals, the main thread seals).
     */
    final Map<Long, Set<Long>> open = new ConcurrentHashMap<>();

    static long chunkOf(long key) { return Reflect.chunkKey(Reflect.keyX(key) >> 4, Reflect.keyZ(key) >> 4); }

    boolean isHidden(long key) {
        Set<Long> s = hidden.get(chunkOf(key));
        return s != null && s.contains(key);
    }

    boolean isRevealed(long key) {
        Set<Long> s = revealed.get(chunkOf(key));
        return s != null && s.contains(key);
    }

    private static void add(Map<Long, Set<Long>> m, long key) {
        m.computeIfAbsent(chunkOf(key), k -> ConcurrentHashMap.newKeySet()).add(key);
    }

    private static boolean remove(Map<Long, Set<Long>> m, long key) {
        Set<Long> s = m.get(chunkOf(key));
        return s != null && s.remove(key);
    }

    synchronized void hide(long key) {
        add(hidden, key);
        if (remove(revealed, key)) lastSeen.remove(key);
        remove(sealed, key);
        add(open, key);
    }

    synchronized void unhide(long key) {
        remove(hidden, key);
        remove(open, key);
        remove(sealed, key);
    }

    synchronized void markRevealed(long key) {
        unhide(key);
        add(revealed, key);
    }

    boolean isSealed(long key) {
        Set<Long> s = sealed.get(chunkOf(key));
        return s != null && s.contains(key);
    }

    /** Every face of this hidden block is covered: scans skip it until a block next to it changes. */
    synchronized void seal(long key) {
        if (!isHidden(key)) return;
        add(sealed, key);
        remove(open, key);
    }

    /** A block changed at {@code key}: it and its six neighbours may be in sight again. */
    void unsealAround(long key) {
        if (sealed.isEmpty()) return;
        int x = Reflect.keyX(key), y = Reflect.keyY(key), z = Reflect.keyZ(key);
        synchronized (this) {
            unseal(key);
            unseal(Reflect.key(x - 1, y, z)); unseal(Reflect.key(x + 1, y, z));
            unseal(Reflect.key(x, y - 1, z)); unseal(Reflect.key(x, y + 1, z));
            unseal(Reflect.key(x, y, z - 1)); unseal(Reflect.key(x, y, z + 1));
        }
    }

    private void unseal(long key) {
        if (remove(sealed, key) && isHidden(key)) add(open, key);
    }

    /** A chunk was (re)sent: what is sealed in it and along the edges of the chunks around it is judged again. */
    synchronized void dropChunk(long chunk) {
        Set<Long> shown = revealed.remove(chunk);
        if (shown != null) lastSeen.keySet().removeAll(shown);
        hidden.remove(chunk); sealed.remove(chunk); open.remove(chunk);
        if (sealed.isEmpty()) return;
        int cx = (int) (chunk >> 32), cz = (int) chunk;
        // only the blocks of the neighbouring chunks that touch this one can have changed neighbours
        unsealEdge(Reflect.chunkKey(cx - 1, cz), 0, 15);  // west neighbour: its east column (x = 15)
        unsealEdge(Reflect.chunkKey(cx + 1, cz), 0, 0);   // east neighbour: its west column (x = 0)
        unsealEdge(Reflect.chunkKey(cx, cz - 1), 1, 15);  // north neighbour: its south row (z = 15)
        unsealEdge(Reflect.chunkKey(cx, cz + 1), 1, 0);   // south neighbour: its north row (z = 0)
    }

    private void unsealEdge(long chunk, int axis, int local) {
        Set<Long> s = sealed.get(chunk);
        if (s == null) return;
        for (Long k : s.toArray(new Long[0])) {
            if (((axis == 0 ? Reflect.keyX(k) : Reflect.keyZ(k)) & 15) == local) unseal(k);
        }
    }

    synchronized void clear() { scanCursor = 0; rehideCursor = 0; hidden.clear(); revealed.clear(); sealed.clear(); open.clear(); standIns.clear(); fresh.clear(); resend.clear(); lastSeen.clear(); }

    boolean concealedId(int entityId) {
        for (int i : concealedIds) if (i == entityId) return true;
        return false;
    }

    /** True when (x, y, z) is within the radius of a concealed living subject (x, y, z, radius per entry). */
    boolean nearConcealed(double x, double y, double z) {
        double[] p = concealedPos;
        for (int i = 0; i + 3 < p.length; i += 4) {
            double dx = p[i] - x, dy = p[i + 1] - y, dz = p[i + 2] - z, r = p[i + 3];
            if (dx * dx + dy * dy + dz * dz <= r * r) return true;
        }
        return false;
    }

    /** True when a hidden storage block is within one block of (x, y, z) (its open/close sound, its particles). */
    boolean nearHidden(double x, double y, double z) {
        int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
        for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
            if (isHidden(Reflect.key(bx + dx, by + dy, bz + dz))) return true;
        }
        return false;
    }
}
