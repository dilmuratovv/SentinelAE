SentinelAE 2.2.0: old configs update themselves.

- **Old config files update themselves.** A plugin update never added new sections to an existing `config.yml`, so a new option was silently missing (this is how banned-mod blocking in SentinelGuard stayed off). On start the plugin now copies every section and key the default config has and yours lacks into `config.yml`, with its comments, at the end of its section. Nothing you wrote is changed or removed, the old file is kept once as `config.yml.bak-<version>`, and the log lists what was added.
