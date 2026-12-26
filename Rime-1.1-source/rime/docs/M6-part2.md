# M6 part 2: split mode

One overloaded region ticks its farm animals on several threads at once.

## How it works

- **Trigger:** a region has at least `split-min-entities` (1000) entities and the world's entity tick took
  more than `split-budget-percent` (60%) of the 50 ms tick. Split mode then stays on for 200 ticks. After
  that one normal tick measures again, so expect one slower tick every 10 seconds while a farm is busy.
- **Lanes:** the region's mobs of the types in `split-types` (chicken, cow, mooshroom, pig, rabbit, sheep)
  are dealt round-robin into slices and ticked in parallel by the region threads. Mobs riding or being
  ridden are never split.
- **Then the rest:** everything else in that region (items, XP orbs, other mobs, block entities) ticks
  afterwards on one thread, as before. Other regions run in parallel as before. Players stay on the main
  thread.

## What keeps it safe

| Shared change from a parallel slice | Handling |
|---|---|
| Block change (sheep eating grass, rabbits eating carrots, plugin writes) | All other slices pause until this mob's tick ends (as in M3) |
| Hurting another mob | Pause |
| Picking up an item | Pause, then check the item is still there |
| Breeding | Pause, then check both parents are still in love, so a pair breeds once |
| Mounting, XP orbs merging | Pause |
| Spawning (eggs, drops), dying, moving to another chunk section | Global lock on the entity storage |
| Dense grid updates | Lock per grid |
| Game events (steps, flaps) | Their own lock |
| Path type cache | Made safe for parallel use (one immutable entry per slot) |
| Plugin event handlers | `locked` as before. `native` plugins count as `locked` inside slices |

## Gameplay differences

- The farm animals of a split region tick before the region's other entities.
- Two animals on different threads pushing the same third animal at once can lose one push.

## Measured (2-core VM, 2 region threads, no players)

| 20,000 chickens in a 4x4 vine pen | Avg ms per tick |
|---|---|
| Split mode off | 142–150 |
| Split mode on | 103–106 |

Only 2 threads were available here. On your Xeon with 11–12 region threads the parallel part can split
much further, but the tracker, chunk ticking and the rest of the region stay single-threaded. My
estimate for 71k active chickens is roughly 3–4× faster than without split mode. That is unmeasured.

## Tests

| Test | Result |
|---|---|
| 8k chickens + 3k sheep on grass + breeding waves, on vs off | Same outcome: sheep die to cramming in both, babies 1,049 vs 1,134, never more than one per pair; grass + dirt always 256 |
| 10-minute soak, 20k chickens, breeding waves, 3 plugin modes | 2,932 ticks in split mode, no errors, no stalls; 200 in love gave exactly 100 babies |
| All 20k chickens lay an egg within 200 ticks, 3 plugin modes listening | Exactly 20,000 eggs, total stable; 20,000 events per plugin from parallel slices, no overlapping handlers, `sync-only` never saw another slice running; 400 far writes all correct; 300 chunk loads from handlers, none stuck |
| M5 scenario | Items conserved, piston rate unchanged, 10 of 10 llamas, plugin modes clean |
| Vanish test | 50 of 50 |

Found and fixed during testing: slices were first cut in list order, so mobs that are expensive together
(for example all those in love) landed on one thread. They are now dealt round-robin.

## Known limits

- **Only the listed types run in parallel.** Others can be added with `/rime set split-types ...`, but I
  only tested farm animals. Mobs with inventories, villagers and hostile mobs are untested.
- **Far writes from slices are not reported as violations,** because every block write from a slice already
  pauses the others.
- **Very dense breeding is slow anyway:** every animal in love searches all animals within 8 blocks for a
  partner. 3,000 chickens in love in one small pen take seconds per tick, with or without Rime.
- **Rare edge:** while one slice waits for a chunk to load and the main thread loads it, another slice
  that has paused the world can change entity storage at the same time. That needs a synchronous chunk
  load from a mob tick, which farm animals do not do.

## Settings (`config/rime.yml` or `/rime set`)

| Setting | Default | Meaning |
|---|---|---|
| `split-mode` | `true` | Off: regions tick on one thread each, as in part 1 |
| `split-min-entities` | `1000` | Entities a region needs before split mode is considered |
| `split-budget-percent` | `60` | Start when a world's entity tick takes more than this share of 50 ms |
| `split-types` | `chicken,cow,mooshroom,pig,rabbit,sheep` | Mob types ticked in parallel |

`/rime status` (RimeControl 1.1) now shows split mode and dense grid counters.

## What to test on your server

1. Replace `server.jar` and `RimeControl`, start, build your chicken pen, stand where you usually stand.
2. Compare `/mspt` with `/rime set split-mode false` and `true` (takes effect immediately).
3. `/rime status`: the "Split mode" line should show ticks counting up while the farm is busy.
4. Breed animals in the farm, kill some, let them lay eggs; check counts look normal.
