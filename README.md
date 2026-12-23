# Rime

**A Paper fork for Minecraft 26.3 that runs one world on several CPU threads and is built to stay compatible with normal plugins.**

[Download the latest release](https://github.com/Garmen00/Rime/releases/latest) · [Report a problem](https://github.com/Garmen00/Rime/issues)

> Rime is an early version. Back up your world and try it on a copy first.

> Currently the portals do not fully work and can be quite buggy.
> There will soon be a 1.1 patch
## Features

**Multithreading**
- **Regions:** areas that are far enough apart tick at the same time on separate threads: mobs, hoppers, furnaces, crops and more.
- **Split mode:** when one area is overloaded, its farm animals are spread across several threads.
- **Mob spawning and mob updates to players** are worked out in parallel. Rime measures whether that is faster on your server and otherwise uses one thread.
- **Huge mob piles:** tightly packed mobs only check their closest neighbors.

**Lag tools**
- **`/rime hotspots`:** shows which chunks and plugins cost the most time. Click an entry to teleport there.
- **Farm throttle:** while the server is overloaded, mobs and hoppers in the most expensive chunks run slower. Nothing is removed, and redstone keeps its timing.

**Plugins**
- **Three modes per plugin** decide how its event handlers run while regions tick in parallel.
- **Automatic fallback:** a plugin that has trouble with threads is moved to a safer mode.

**Extras**
- **Nether portals:** almost instant travel, and you can see the other side without a client mod.
- **`/vanish`:** hides you from players, the tab list, name suggestions and other plugins.

## Install

### Pterodactyl
1. Download `egg-rime.json` from the [latest release](https://github.com/Garmen00/Rime/releases/latest).
2. In the panel, go to **Admin → Nests → Import Egg** and choose the file.
3. Create a server with the Rime egg. It downloads Rime and checks every file by itself.

To update, back up your server and click **Reinstall**. Worlds, other plugins and settings are kept.

### By hand
You need Java 25.

1. Back up your world and stop the server.
2. Download the `rime-paperclip` jar and use it as your server jar.
3. Put the `RimeControl` jar into `plugins/`.
4. Start the server: `java -Xms4G -Xmx4G -jar server.jar --nogui`

The first start takes longer because Rime downloads the Minecraft server from Mojang.

## Commands

`/rime` needs the permission `rime.admin`, `/vanish` needs `rime.vanish`.

| Command | What it does |
|---|---|
| `/rime status` | Timings and statistics |
| `/rime hotspots` | The most expensive chunks and plugins |
| `/rime regions` | The slowest regions |
| `/rime plugins` | The mode of every plugin, and why it has it |
| `/rime mode <plugin> <mode>` | Sets a plugin's mode |
| `/rime settings` | All settings |
| `/rime set <setting> <value>` | Changes a setting while the server runs |
| `/rime reload` | Reloads `config/rime.yml` |
| `/vanish` | Turns vanish on or off |

## Plugin modes

| Mode | While regions tick in parallel | For |
|---|---|---|
| `locked` (default) | One plugin handler at a time, other regions keep ticking | Most plugins |
| `sync-only` | All regions pause while the handler runs | Plugins that touch the whole world |
| `native` | No protection | Plugins that are thread-safe themselves |

Commands, player actions and normal scheduler tasks run on the main thread, whatever the mode.

## Important settings

All settings are in `config/rime.yml`, with a short explanation each.

| Setting | Default | Meaning |
|---|---|---|
| `threads` | depends on your CPU | Threads for regions |
| `split-mode` | `true` | Spread the farm animals of one overloaded area |
| `throttle-farms` | `true` | Slow down the most expensive chunks when overloaded |
| `throttle-start-mspt` | `45` | Overloaded means an average tick takes this many ms |
| `auto-mode` | `true` | Move plugins to a safer mode when needed |
| `instant-portals` | `true` | No waiting time in nether portals |
| `portal-view` | `true` | See through nether portals |
| `portal-view-depth` | `32` | How many blocks deep, 4 to 128 |
| `portal-view-detailed` | `false` | At least 96 blocks deep, needs more upload and a faster client |

To run Rime like normal Paper, add `-Drime.enabled=false` before `-jar`.

## Known limits

- If all players are in one place, regions help little.
- Plugins that depend heavily on server internals may not work.
- Through portals you see blocks and sky, but no mobs, players, sun, moon or clouds. From the Nether you see about 40 blocks.
- A throttled farm produces less while it is slowed down.
- Bedrock support through Geyser has not been tested with a real Bedrock client yet.

## Report a problem

Please open an [issue](https://github.com/Garmen00/Rime/issues) with:
- the Rime version and your plugin list
- the part of `logs/latest.log` with the error, including the lines that start with `at`
- what you were doing when it happened

Please report plugin problems on Rime here first, not to the plugin's author or to Paper.

## Build it yourself

You need Linux, git and JDK 25.

```
sh gradlew applyAllPatches
sh gradlew :rime-server:createPaperclipJar :rime-plugin:jar
```

The jars are then in `rime-server/build/libs/` and `rime-plugin/build/libs/`. Every dependency is checked against `gradle/verification-metadata.xml`.

- `rime-server/src/main/java/dev/ducky/rime/`: new code
- `rime-server/minecraft-patches/` and `rime-server/paper-patches/`: changes to existing files, marked with `// Rime`
- `rime-api/` and `rime-plugin/`: the API and the RimeControl plugin
- `docs/`: technical notes

## Licence

Rime is licensed under the [GPLv3](LICENSE.txt), like the [Paper](https://github.com/PaperMC/Paper) project it is based on. See [NOTICE.md](NOTICE.md).

Not affiliated with PaperMC, Mojang or Microsoft.
