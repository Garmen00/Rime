# Built-in vanish

`/vanish` toggles yourself, `/vanish <player>` someone else, `/vanish list` shows who is vanished.
Permission `rime.vanish`, default op. The state is saved in `config/rime-vanished.txt` and survives
relogs and restarts.

## What a vanished player is hidden from

| Hidden from | How |
|---|---|
| Other players' game | No entity, no tab-list entry, normal "left the game" message on vanish |
| Server list | Not counted and not in the player sample |
| Chat | Join, quit, death and advancement messages are suppressed |
| Player commands | `@a`, `@p` and names in `/msg`, `/tp` and so on do not find the player. `/list` omits them |
| Plugins: lookups | `getOnlinePlayers`, `getPlayer`, `getPlayerExact`, `getEntity`, `World.getPlayers`, `getEntities`, `getNearbyEntities`, `OfflinePlayer.isOnline` |
| Plugins: events | Any event whose player, entity, clicker, damager, target, attacker or killer is the vanished player is not delivered. Plugins get a normal quit event when you vanish |
| Mobs | No targeting; no effect on mob spawning, sleeping or collisions |

The console and command blocks still find vanished players, so you can always undo it with
`vanish <name>` from the console.

## What changes for the vanished player

- **Chat is off**, because a chat message would reveal you.
- **Plugin commands are off**, because the plugin would receive you as the sender. Vanilla commands work.
- **Vanilla commands a plugin has taken over still work.** With EssentialsX, `/tp` and `/gamemode` belong
  to the plugin; while vanished they run the vanilla command instead. Plugin-only shortcuts such as
  `/gmc` or `/home` have no vanilla version and stay off.
- **`/vanish` always works for you**, so you can come back without rejoining.
- **Plugins dropped you.** They saw you quit, so LuckPerms groups, Essentials data, voice chat and
  similar are gone until you return.
- **Your permissions are the server's own.** Permission plugins answer the quit by denying you
  everything; the server undoes that. An op keeps all op commands. A non-op has only default
  permissions until they rejoin.
- **Nothing you do is logged by plugins.** CoreProtect records no block you place or break, and
  protection plugins do not stop you.
- On `/vanish` again, plugins get a join event and players see the join message. A plugin that needs
  the full login sequence (LuckPerms) may need you to rejoin.

## What vanish cannot hide

- **Network-level plugins** (Geyser, ViaVersion, Simple Voice Chat) see the connection itself.
- **Logging in while vanished:** plugins see the connection attempt before the join, though never a join.
- **A plugin that kept a reference to you** from before, or reads server internals directly.
- **Sounds and effects** the server sends to everyone nearby: chest lids, doors, block breaking, eating,
  item pickups, pressure plates.
- **The server console and log**, which name the vanished player.

## Tests

Two fake players created inside the server, one test plugin, one real server-list ping. 50 of 50 checks
passed: every lookup above while visible, vanished and visible again; the quit and join events; no
damage or move event while vanished; a plugin command blocked; a zombie 2 blocks away not targeting;
server-list count 2, then 1, then 2, with the sample matching.

The test plugin also imitates a permission plugin (it denies the player everything on quit) and owns
`/tp` like EssentialsX. With that: permissions came back, `/gamemode` worked, the vanished player's `/tp`
ran the vanilla command, another player's `/tp <name>` and `@a[name=...]` did not find the vanished
player, the name was not suggested to them, and `/vanish` brought the player back.

Not tested: a real client, LuckPerms and EssentialsX themselves. So what other players' screens show, chat blocking, tab completion, Bedrock
clients and behaviour with your plugins are unverified.
