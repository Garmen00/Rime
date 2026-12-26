# M6 part 1: dense entity piles

## Step 0: where the time went

70,000 mobs in one chunk could not be measured before the change: on my 2-core VM a single tick took
minutes. I measured 10,000 instead (cow, zombie, chicken, villager in equal parts, cramming off, every
mob ticking fully) and sampled the server thread 30 times.

| Share of tick, 10k mix in one chunk | Before |
|---|---|
| Collisions: each mob listing the entities it touches | 60–73% |
| AI sensing and target search | 17–20% |
| Other AI | 7–13% |
| Movement, block collisions, rest | up to 10% |

Every collision sample was inside the entity lookup: Paper scans all entities of the 16x16x16 section
for each mob. With only cows it was 93%. Rime on or off made no difference, as one pile is one region.

## What changed

- **Dense-section grid.** A section with more than 500 entities gets a grid of 1-block cells. A lookup
  visits only the cells an intersecting entity can be in, then applies the same bounding-box test as
  before. The grid follows entities as they move, so it is never stale. Lookups whose box covers most of
  the section (long-range sensing) still scan the list.
- **Early stop for pushes.** Paper pushes at most 8 entities per mob per tick
  (`max-entity-collisions`). With cramming off the lookup now stops after that many.
- **Settings** in `config/rime.yml` and `/rime set`: `dense-grid-threshold` (default 500, 0 = off) and
  `dense-grid-cell` (1, 2 or 4 blocks).
- Both changes work with Rime on or off; they sit in the entity storage, not in the region code.

## Measured (2-core VM, no players, average ms per tick)

| Scenario | Before | After |
|---|---|---|
| 2,000 cows, one chunk | 70.7 | 14.5 |
| 10,000 cows, one chunk | 3,263 | 68 |
| 10,000 mix, one chunk, Rime on | 4,582 | 1,176 |
| 10,000 mix, one chunk, Rime off | 3,898 | 1,165 |
| 10,000 mix over 3x3 chunks | 939 | 647 |
| 70,000 cows, one chunk | not measurable (minutes per tick) | 581–737 |

- **Cost is now linear:** 10k cows 68 ms, 70k cows about 600 ms, roughly 9 µs per cow per tick.
- **70k is still far from 20 TPS** on one thread. What is left is each mob's own tick (movement, AI),
  which part 2 can spread over threads.
- **The mix gains less** because villagers now dominate: every villager lists and sorts all living
  entities within 16 blocks (`NearestLivingEntitySensor`), which the grid cannot shorten.

## Behaviour

| 2,000 cows, spread (std. dev. of X) after | 20 | 100 | 300 | 600 | 1,200 ticks |
|---|---|---|---|---|---|
| Before | 3.91 | 4.33 | 4.73 | 5.14 | 5.49 |
| After | 3.98 | 4.48 | 4.97 | 5.13 | 5.23 |

Both runs: 2,000 cows alive, none outside the pen. The pile spreads the same way but not identically.

- **Why not identical:** in a dense section, lookups return the same entities in a different order, so a
  mob may push a different 8 of its neighbours. Mob AI is also random between runs; I did not measure
  how much two "before" runs differ from each other.
- Sections under the threshold behave exactly as before.

## Tests

| Check | Result |
|---|---|
| 10-minute soak, 70,000 cows in one chunk | 938 ticks, 70,000 alive, none outside, no errors |
| M5 scenario (items, pistons, portals, plugin modes) | Items conserved, piston rate unchanged, 10 of 10 llamas arrived, no errors |
| Vanish test | 50 of 50 checks passed |

Not tested: players near a pile (the entity tracker then sends 70k entities to each client, which costs
server time and will hurt the client), other mob types, cramming on, your server.

## Known risks

- The grid assumes every position change goes through the entity's normal position setter. Anything that
  moves an entity around it would leave it in the wrong cell until its next move.
- With cramming on, the early stop is not used and each mob still lists all its neighbours.

## What to test on your server

1. Spawn your pile again and compare `/mspt`. Try `/rime set dense-grid-threshold 0` to switch the grid
   off and see the difference.
2. Watch that mobs in the pile behave normally: they spread, breed, take damage, die and drop items.

## Fix: piles on a single block (after your crash report)

**Problem.** About 20,000 chickens spawned on one spot stopped the server; Paper's watchdog then shut it
down. With entity cramming on, the push lookup was not limited, and with all mobs on one block the grid
cannot narrow anything down, so every mob listed every other mob each tick. The pre-M6 jar does the
same (20 watchdog warnings in 2 minutes in my test), so this was old Paper behaviour that part 1 did not
yet cover.

**Fix.**
- The push lookup stops after max(cramming limit, `max-entity-collisions`) entities, with cramming on or
  off. That is all the push code ever uses. Only if passengers make the cramming count uncertain does it
  fetch the full list, as before.
- The grid is only used for a collection with 64 or more entities in that section. Small collections
  (hard-colliding entities such as boats and minecarts, rare entity classes) scan their own short list
  again; part 1 had made those lookups slower in dense sections.

| 20,000 chickens on one block (2-core VM) | Before | After |
|---|---|---|
| Cramming on (default 24) | 22 ticks in over 3 minutes, watchdog warnings | 12 ms per tick, no warnings |
| Cramming off | not run | 300 ms per tick, no warnings, all 20,000 alive |

With cramming on, most chickens die from cramming within a second or two, as in vanilla.

Regression checks on the clean build: 10,000 cows in one chunk 75 ms per tick (68 before the fix,
within run-to-run noise); M5 scenario: items conserved, piston rate unchanged, 10 of 10 llamas, plugin
modes clean, no errors; vanish test 50 of 50.
