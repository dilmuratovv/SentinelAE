SentinelAE 2.1.4: no chunk loads from the storage scan.

- **The line-of-sight check could load a chunk on the main thread.** When a hidden chest sat on a chunk border next
  to a chunk that was not loaded, the check for "is this face behind another chest" read the block in that chunk,
  and the server loaded the chunk synchronously to answer. A neighbour in an unloaded chunk is now not read and
  counts as an open face, as the rest of the check already treated it.

Nothing else changed from 2.1.3; config and data stay the same.

Tests: 33 unit tests.

The attached JAR is signed with the Sentinel suite certificate (`CN=Sentinel Suite`, SHA-256 `64:10:FE:2E:43:F2:23:F6:BD:55:94:BA:20:26:F2:54:0B:36:D7:26:F1:2D:69:4E:4C:B5:BF:22:03:C3:82:91`, self-signed). Checksums are in `SHA256SUMS.txt`.
