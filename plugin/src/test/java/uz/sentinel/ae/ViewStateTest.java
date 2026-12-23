package uz.sentinel.ae;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import uz.sentinel.common.nms.Reflect;

class ViewStateTest {
    /** "Last seen" times go away with the chunk, so a player who travels does not collect them without end. */
    @Test
    void lastSeenIsDroppedWithItsChunk() {
        ViewState v = new ViewState(UUID.randomUUID());
        long here = Reflect.key(5, 60, 5), other = Reflect.key(40, 60, 5), hiddenAgain = Reflect.key(6, 60, 5);
        for (long k : new long[]{here, other, hiddenAgain}) { v.hide(k); v.markRevealed(k); v.lastSeen.put(k, 1L); }
        v.hide(hiddenAgain);
        v.dropChunk(ViewState.chunkOf(here));
        assertEquals(Set.of(other), v.lastSeen.keySet());
        assertTrue(v.isRevealed(other));
        assertFalse(v.isRevealed(here));
    }
}
