# SentinelAE 3.0.1

Previous release: 3.0.0. SentinelAC has no changes and stays at 3.0.0.

## Changes

- **`/sae reload` applies `storage-esp.blocks` at once.** Blocks taken off the list are sent for real right away; before, they stayed hidden until the chunk was sent again.
- **The packet guard starts on reload** when storage ESP and sound hiding were both off at startup.
- **Memory.** Last-seen data is dropped together with its chunk.

## Upgrading

No config change is needed.

## Testing

`mvn clean verify` passes. The signed Paper jars and SentinelAC 3.0.0 were run together on a real Paper 26.3 server (build 205) with protocol bots; the same code also ran on build 16. Paper 1.21.x and Folia were not run for this release.
