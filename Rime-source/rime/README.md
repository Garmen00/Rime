# Rime

Paper fork with region-based multithreading. Pinned to Paper `894b2e1` (MC 26.3).
Status: **M9** (hotspots, farm throttle, automatic plugin modes, Bedrock). See `docs/M9.md`, `docs/M8.md` and `docs/M7.md`.

## Build (Linux, needs git and JDK 25)

```
./gradlew applyAllPatches
./gradlew :rime-server:createPaperclipJar :rime-plugin:jar
```

- Server: `rime-server/build/libs/rime-paperclip-26.3.local-SNAPSHOT.jar`
- Plugin: `rime-plugin/build/libs/RimeControl-1.1.jar` (goes into `plugins/`)

The build downloads Mojang's server jar and Paper's libraries. Every dependency is checked against
`gradle/verification-metadata.xml` (SHA-256). If the check fails for an artifact your platform needs
and mine didn't, review it and run:
`./gradlew --write-verification-metadata sha256 applyAllPatches :rime-server:createPaperclipJar`

## Run in Pterodactyl

1. Create a **second** server with the Paper egg and the Java 25 image. Copy your world into it.
2. Upload the jar as `server.jar`.
3. Startup command (Aikar's flags, 10 GB):

```
java -Xms10G -Xmx10G -XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200
 -XX:+UnlockExperimentalVMOptions -XX:+DisableExplicitGC -XX:+AlwaysPreTouch
 -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40 -XX:G1HeapRegionSize=8M
 -XX:G1ReservePercent=20 -XX:G1HeapWastePercent=5 -XX:G1MixedGCCountTarget=4
 -XX:InitiatingHeapOccupancyPercent=15 -XX:G1MixedGCLiveThresholdPercent=90
 -XX:G1RSetUpdatingPauseTimePercent=5 -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem
 -XX:MaxTenuringThreshold=1 -Drime.enabled=true -jar server.jar --nogui
```

Set the CPU limit to 0.

## Settings (JVM properties)

| Property | Default | Meaning |
|---|---|---|
| `rime.enabled` | `true` | `false` gives plain Paper behaviour |
| `rime.threads` | cores - 2 (2 to 12) | Region threads |
| `rime.sectionShift` | `3` | Section size: 2^n chunks per side (3 = 128 blocks) |
| `rime.mergeRadius` | `1` | Sections this close are joined into one region |
| `rime.minParallel` | `32` | Work needed outside the largest region before a phase runs in parallel |
| `rime.statsInterval` | `6000` | Ticks between statistics lines in the console (0 = off) |
| `rime.denseGridThreshold` | `500` | Entities in a 16x16x16 section before the fine grid is used (0 = off) |
| `rime.split` | `true` | Split mode: tick one overloaded region's farm animals on several threads |

All of these, plus `split-min-entities`, `split-budget-percent` and `split-types`, can also be set in
`config/rime.yml` or with `/rime set`.

## Plugin modes (`config/rime.yml`, created on first start)

| Mode | While regions tick in parallel | Use for |
|---|---|---|
| `native` | Handlers run with no lock | Plugins that are thread-safe themselves |
| `locked` (default) | One handler at a time; other regions keep ticking | Most plugins |
| `sync-only` | All regions pause while the handler runs | Plugins that touch the whole world from event handlers |

```yaml
default-mode: locked
plugins:
  SomePlugin: sync-only
warn-foreign-reads: false
watchdog-seconds: 10
```

Commands, scheduler tasks and player actions always run on the main thread while no region is ticking,
whatever the mode.

## RimeControl commands (permission `rime.admin`, default op)

| Command | Shows or does |
|---|---|
| `/rime` or `/rime status` | Threads, regions, share of parallel ticks, lock waits, world pauses, cross-region accesses |
| `/rime regions` | The ten slowest regions of the last tick with position, size and time |
| `/rime plugins` | Every plugin with its mode and cross-region counts |
| `/rime mode <plugin> <mode>` | Sets a plugin to `native`, `locked` or `sync-only` and saves it |
| `/rime settings` | All settings |
| `/rime set <setting> <value>` | Changes a setting at runtime and saves it |
| `/rime reload` | Reloads `config/rime.yml` and the plugin's config |
| `/rime autotune <on\|off>` | Auto-move plugins with many cross-region writes to `sync-only` |

## Built-in vanish

`/vanish` hides a player from other players and from plugins. See `docs/VANISH.md`.

## Layout

- `rime-server/src/main/java/dev/ducky/rime/` — new code
- `rime-server/minecraft-patches/sources/` — one patch per changed Minecraft file
- `rime-server/paper-patches/files/` — one patch per changed Paper file
- `rime-api/src/main/java/dev/ducky/rime/api/` — the public API
- `rime-plugin/` — the RimeControl companion plugin
- `dev-tools/test-plugin/` — the plugin I use to test the modes
- `docs/M1.md` to `docs/M6-part2.md` — changelog, findings, risks, what to test

Every changed line is marked `// Rime`.

## Licence

GPLv3, like Paper. See `LICENSE.txt` and `NOTICE.md`.
