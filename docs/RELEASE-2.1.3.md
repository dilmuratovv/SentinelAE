SentinelAE 2.1.3: chests no longer vanish, and big storage rooms are shown in time.

- **A chest hidden again never came back.** A revealed storage block that had been out of sight for a while (and more
  than 16 blocks away) is sent to the player as air or stone again. AE's own packet filter then read that stand-in as
  "there is no chest here any more" and forgot the block, so it was never shown again, not even in plain sight, until
  the chunk was sent again (relog, teleport far away). This is the "chest disappears / blinks" report. The filter now
  knows its own stand-ins.
- **Storage rooms with many chests.** Hidden blocks were always checked in the same order and the per-tick budget ran out
  on the same blocks, so with a few thousand chests in range (a big base, a storage floor) chests in plain sight could
  stay invisible for minutes. Now:
  - the scan only walks the hidden blocks that can still be seen at all: a hidden block whose every face is against
    an opaque block or another chest / shulker box is *sealed* and set aside until a block next to it changes (every
    such change reaches the player as a block update or a chunk, and those unseal it);
  - the scan starts with the chunks nearest to the player, resumes where the last one ran out of budget, and the
    players take turns using the budget;
  - line-of-sight rays start at the block and walk towards the eyes, so a buried block stops after a step or two.
  On a test base with 28 800 hidden chests, 240 chests in sight and 3 players: 2.1.2 showed 0 of the 240 chests to two
  of the players and never showed them again after a walk away and back; 2.1.3 shows them within 2-6 s on arrival and
  1-2 s on return, with about 100 times fewer rays.
- **Placing a storage block** marks it as seen by the player who placed it: its block update always reaches them.

Tests: 33 unit tests (new: walking from the target to the eyes gives the same answer, skips both end cells and stops at
once for a buried target). Live: `ae_probe` 21/21 (new: a placed chest reaches the placer before the placement is
acknowledged and is never sent as air), `refresh_probe` 15/15, new `tools/storage_room_probe.py` (corridor of 240
chests above 28 800 hidden ones, 3 players, leave and come back: 2.1.2 fails both checks, 2.1.3 passes), on Paper 26.2,
26.3 and 1.21.11, together with the other Sentinel plugins.

The attached JAR is signed with the Sentinel suite certificate (`CN=Sentinel Suite`, SHA-256 `64:10:FE:2E:43:F2:23:F6:BD:55:94:BA:20:26:F2:54:0B:36:D7:26:F1:2D:69:4E:4C:B5:BF:22:03:C3:82:91`, self-signed). Checksums are in `SHA256SUMS.txt`.
