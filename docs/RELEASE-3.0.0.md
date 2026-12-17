# SentinelAE 3.0.0

Previous release: 2.2.1. Part of the Sentinel Suite 3.0.0 release (all five plugins are 3.0.0).

## Changes

- **One Sentinel Suite layout.** All five plugins are 3.0.0 with the same main-command shape (`help`, `version`, `reload`), the same `/… version` reply (name, version, author, server, live numbers), the same prefix/colours/messages and `sentinel.<plugin>.<action>` permissions. Old permission names stay as parents of the new ones, so existing LuckPerms grants keep working.
- **Folia.** `folia-supported: true`; every task runs on the matching global, region, entity or async scheduler (the same code runs on Paper).
- **Compatibility.** Paper 1.21 – 26.4.1, Leaf, Folia; Java 21 bytecode (runs on Java 25).
- **Config.** `config.yml` gets `config-version: 3`, `debug` and a `messages:` section (`prefix`, `no-permission`, `reloaded`, …). An older file is migrated automatically on start: values you changed are kept, untouched old defaults take the new defaults, and the previous file is saved once as `config.old.yml`.
- **Performance.** Line-of-sight results are cached per pair until either side moves or a block changes (at most 20 ticks); `/sae status` shows `cached=`. Default budgets are lower: `max-micros-per-tick` 2500 → 1500 and `storage-esp.max-micros-per-tick` 1500 → 800 (only applied when you never changed the old value).
- **Folia.** `tracker-mode` is always `api` on Folia; each viewer is checked on its own entity scheduler with a share of the budget.

## Commands: old → new

| Old | New |
|---|---|
| — | `/sae version`, `/sae help` |
| `/sae status`, `check`, `reload` | unchanged |

## Permissions: old → new

Old names keep working: each is a parent of its new name.

| Old | New |
|---|---|
| `sentinelae.admin` | `sentinel.ae.admin` (children: `sentinel.ae.status`, `.check`, `.reload`, `.version`, `.help`) |
| `sentinelae.bypass` | `sentinel.ae.bypass` |

## Testing

`mvn clean verify` passes (unit tests, plugin.yml/config layout test, config migration tests in SentinelCommon). Folia and Paper 26.4.x were not run on a real server for this release; on Folia please watch the console after the first start and report any `IllegalStateException` about threads.
