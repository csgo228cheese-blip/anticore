# AntiCore

Shared terrain, visibility and occlusion core for the ServerDev anti-freecam stack on **Paper 1.21.0–26.4.0**.

AntiCore is the single place where terrain is cached, per-player visibility is computed and chunks are
resent. AntiFreecam, AntiESP and AntiXray plug into it as small consumers; none of them duplicates the
terrain cache, line-of-sight visibility or resend scheduler.

| Module | Responsibility |
|---|---|
| **AntiCore** (this plugin) | Terrain cache, line-of-sight visibility, visibility snapshots, chunk mask pipeline, resend scheduler, services |
| [AntiFreecam](https://github.com/csgo228cheese-blip/AntiFreecam) | Terrain and block visibility: which blocks below the surface band are hidden and with what fill |
| [AntiESP](https://github.com/csgo228cheese-blip/AntiESP) | Entity visibility: packet-level hiding with ray-traced line of sight |
| [AntiXray](https://github.com/csgo228cheese-blip/AntiXray) | Ray-traced ore hiding: replaces unseen ores with surrounding rock |
| [AntiBaritone](https://github.com/csgo228cheese-blip/AntiBaritone) | Baritone and pathfinding-automation detection (standalone; shares only PacketEvents) |
| [AntiScope](https://github.com/csgo228cheese-blip/AntiScope) | Client mod detection, device ids and persistent player statistics (standalone; shares only PacketEvents) |
| [AntiCheat](https://github.com/csgo228cheese-blip/AntiCheat) | Simulation anticheat with ServerDev detection extensions and external-check API |

## How it works

* **Terrain cache** — chunk packets are captured before masking and stored as section occupancy masks
  (`WorldData` / `ChunkData` / `SectionData`). Block changes are applied in place under a per-chunk
  section lock, so visibility workers and mask layers never read a torn palette.
* **Visibility** - per player, the revealed volume is every cell with a clear straight line to the
  eye. A breadth-first pass tests each neighbouring cell with a voxel DDA, so the space between any
  sampling rays is computed instead of being sampled: the boundary follows the real cave shape with
  no fan-shaped gaps. The eye cell is always seeded, so the block under the player's feet is never
  replaced by fill. Solid rock, walls and caves behind them are never entered. Air above the
  landscape surface stays in the protected surface band; a single-cell skirt is marked around
  visible space so a corner cell never becomes a floating replacer block. Explored sections stay
  revealed for the session, so returning through a known tunnel never pops the fill back in.
  `visibility.ray-count` is only used to seed the pass when the eye is outside the hideable volume
  (above the surface or inside a liquid); for an above-surface eye only downward-ish rays are cast.
  Thin mineshaft columns are handled by a probe that crosses at most seven solid blocks: if it exits
  into air connected to the visible air (the same mine), that local area is revealed; air behind a
  real wall or in a sealed room stays hidden. A pass keeps its eye until it finishes, so moving does
  not discard progress; already visible sections farther than 64 blocks are not re-walked. The pass
  runs to 512 blocks (covering the corners of a 16-chunk view distance) and keeps up to 8192 visible
  sections per player, so exposed cave walls and their ores remain visible out to the loaded edge.
* **Landscape surface and grass anchor** - the surface of a column is its highest solid landscape block; `grass_block` is tracked as a second ground-surface anchor (near the surface) and exposed as `grassSurfaceY`. Grass near-surface bands stay protected and grass below a ray marks a column as open exterior in gap tests, alongside the existing landscape system. Sky-exposed
  water, leaves, logs and other tree parts are skipped, so oceans and tree canopies never hide the
  ground below them.
* **Configurable transparency and player builds** - `landscape.transparent-blocks` adds block
  names that behave like water for rays (no occlusion, visible media, never a landscape surface or
  grass anchor); `landscape.opaque-blocks` forces built-in see-through blocks opaque again. If a
  block is in both lists, transparent wins. With `landscape.player-builds-transparent: true`
  (default `false`), blocks placed by players are tracked from placement/removal events, persisted
  per world under `player-builds/<world-uuid>.bin` and treated as transparent the same way; piston
  moves, explosions, growth and fluid/block transformations clear or move that provenance.
  Changing these keys requires `/anticore reload`.
* **Floating islands, arches and overhangs** - every gap under a raised landscape mass is tested
  for exterior openness at the top, middle and bottom of the gap: horizontal rays must reach at
  least two cardinal directions of open sky/water above the surrounding terrain. A generated
  island, natural arch or mountain overhang above ordinary ground (connected or detached) keeps
  its air and water; an enclosed cave gap, an internal island cavity and a gap under a thin
  one/two-block platform (flooded mineshaft planks/slabs) stay hidden. 1x1 landscape pillars
  rising through an otherwise open gap to a floating island are replaced with the surrounding gap
  medium. Landscape block edits mark the chunk dirty and re-run the test once per tick; unloaded
  chunks are not re-classified synchronously (their neighbours keep valid gaps and reload
  re-classifies around the returning chunk), so mass chunk unloads stay cheap.
* **Liquid visibility** - water and lava are see-through for line-of-sight, but only cells
  actually visible from the eye (plus the normal one-cell skirt) are revealed. There is no
  connected-liquid-body flood and corner prediction never spreads through liquid, so entering a
  flooded mineshaft does not reveal the hidden water tunnel dozens of blocks ahead.
* **Digging updates** - a real block edit forces a resend of the touched chunk(s), bypassing
  `resend.min-changed-blocks`; a small dig changes too few visibility bits for the normal threshold and
  would otherwise leave stale replacer blocks in front of the player. Layers receive old/new state and
  surface in a `ChunkData.BlockUpdate`, so they invalidate only what actually changed.
* **Look-ahead and prediction** - a bounded corner shell expands visible air through open cells
  (default depth 20, eye radius 64, 24576 cells). In addition, the movement look-ahead pass
  extrapolates the eye along sampled velocity (default 15 ticks, capped at 12 blocks), checks the
  path for walls/unloaded chunks, and runs a second line-of-sight pass at that future eye. Its
  cells are merged as media only, so they never seed normal passes or leak through walls.
* **Persistence** - sections stay revealed for the session by default (`persistence-ticks: -1`), so
  returning through a known tunnel never pops the fill back in.
* **Shared visibility cache** - completed snapshots from a fresh single-eye pass are kept in a
  bounded LRU keyed by world + quantized eye cell and invalidated by terrain/block edits. Other
  players joining at the same cell reuse the immutable mask arrays without a private
  `SpaceVisibility.State` (RAM saving) and without repeating the line-of-sight pass; moving
  players get their own state and a full client diff when they leave the cached cell.
* **Hot-path data structures** - the world chunk table is a striped primitive `long -> ChunkData`
  map with mixed hashing and lock-free reads (no `Long` boxing or tree-bin collisions), and
  `isChunkLoaded` reuses the per-thread chunk lookup. `PlayerVisibility` stores primitive mask maps
  and a primitive chunk set, built on the compute worker via `PlayerVisibility.prepare`; resend
  scheduling caches an O(1) view snapshot per visibility epoch, drains pending chunks without
  per-tick map copies or sorting and tracks sent chunks in a primitive `Long2LongMap`.
  `LongHashSet` uses single-pass, tombstone-aware probing.
* **Async compute** - line-of-sight evaluation runs on a bounded worker pool. The main thread only
  snapshots positions, publishes finished snapshots and diffs the sections that actually changed.
* **Mask layers** - consumers register a `ChunkMaskLayer`. Layers run in ascending `order()` for both
  initial chunk sends (Netty threads) and resends (the resend thread), so one packet is masked once by
  the whole stack.
* **Fair per-player scheduling** - visibility scheduling, initial chunk sends and incremental resends
  rotate their starting player every tick, so one busy player cannot consume the whole per-tick
  budget and leave other players' visibility/ore resends queued.
* **Resends** - when a visibility snapshot changes, affected chunks are queued, sorted by distance and
  handed to a dedicated resend thread that masks and encodes them off the server thread. A resend is
  only sent after the chunk's initial column has been written, so a late initial packet cannot
  overwrite a fresher masked column.
* **Player-information hiding and decoys** - `EntityInfoService` owns the packet rewriting used by
  AntiESP. In `STRIPPED` mode equipment is cleared, effects removed, and metadata/attributes/status/
  damage/hurt packets are neutralised. Even for a fully visible player (`SPOOF`), equipment stack
  counts are always 64, enchantments and health/absorption metadata are fake, item damage is shown
  as 0 (full durability), and max-health/armor/toughness/attack-damage attributes are replaced with
  deterministic decoys while the real item type and enchantment glint state are preserved. Durability
  is rewritten only in the outgoing equipment packet: the server-side item still takes damage and
  breaks, so the normal equipment-break event/sound is preserved. Synthetic packets are sent
  through PacketEvents so AntiCheat's outgoing replication sees the same client state.

## Requirements

* Paper 1.21.0–26.4.0 (or a compatible fork)
* Java 21 for 1.21.x, Java 25 for 26.x
* PacketEvents 2.15.1 (server plugin)

26.4.1 is not supported until PacketEvents 2.15.2 is released. 1.20.x is not supported.

## Build

```bash
mvn clean package
```

The plugin is written to `target/AntiCore-1.9.1.jar`.

```bash
mvn test
```

## Install

1. Put `packetevents-spigot-2.15.1.jar` in `plugins/`.
2. Put `AntiCore-1.9.1.jar` in `plugins/`.
3. Add the consumer plugins (AntiFreecam, AntiESP, AntiXray) and restart.

Consumers declare `AntiCore` as a required Paper plugin dependency with `join-classpath: true` and
compile against this artifact (`provided` scope, published through JitPack as
`com.github.csgo228cheese-blip:anticore:1.9.1`).

## Configuration

`config.yml` is created on first start.

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Master switch for terrain caching and visibility |
| `visibility.reveal-radius` | `64` | Legacy radius key; the line-of-sight pass uses the loaded view distance |
| `visibility.ray-count` | `4096` | Seed rays used when the eye is above the surface or in a liquid |
| `visibility.update-interval-ticks` | `2` | Minimum interval between recomputations of a moving player |
| `visibility.movement-threshold` | `0.25` | Movement in blocks that restarts the line-of-sight pass |
| `visibility.max-millis-per-tick` | `4` | Soft main-thread budget for scheduling/publishing |
| `visibility.worker-threads` | `2` | Async visibility workers (0 = main thread, capped at cores / 2) |
| `visibility.persistence-ticks` | `-1` | How long explored sections stay revealed (-1 = whole session) |
| `visibility.max-cached-sections` | `8192` | Per-player explored-section cap; 8192 covers a 16-chunk view |
| `visibility.shared-cache.enabled` | `true` | Share completed visibility snapshots between players at the same eye cell |
| `visibility.shared-cache.max-entries` | `32` | Bounded LRU shared snapshots (0 disables storage) |
| `visibility.shared-cache.cell-size` | `1.0` | Eye cell size in blocks used as the shared-cache key |
| `visibility.prediction.enabled` | `true` | Bounded corner-prediction shell around visible air |
| `visibility.prediction.depth` | `20` | Maximum graph distance through open cells from visible air |
| `visibility.prediction.eye-radius` | `64.0` | Maximum distance of a predicted cell from the eye |
| `visibility.prediction.max-cells` | `24576` | Per-pass cap on predicted cells |
| `visibility.look-ahead.enabled` | `true` | Extra line-of-sight pass at the velocity-extrapolated eye |
| `visibility.look-ahead.ticks` | `15` | Extrapolation in ticks |
| `visibility.look-ahead.max-blocks` | `12.0` | Extrapolation distance cap |
| `visibility.look-ahead.ray-count` | `512` | Seed rays when the extrapolated eye is above the surface or in a liquid |
| `resend.max-chunks-per-tick` | `16` | Global resend budget |
| `resend.min-changed-blocks` | `1` | Minimum changed blocks before a chunk is resent (direct digs force their chunk regardless) |
| `resend.max-chunks-per-update` | `512` | Maximum chunks queued from one update |
| `raycast.strict` | `true` | Test the target's own block cell for partial occluders; only a hit at the exact sample endpoint is ignored |
| `entity-info.spoof-visible` | `true` | Replace visible players' equipment counts/enchantments, health/absorption and spoofable attributes with deterministic decoys |
| `landscape.transparent-blocks` | `[]` | Block names treated as transparent like water: rays pass through, they never define the landscape surface |
| `landscape.opaque-blocks` | `[]` | Block names forced opaque, overriding built-in see-through materials |
| `landscape.player-builds-transparent` | `false` | Treat blocks placed by players as transparent; positions persist under `player-builds/` |

Legacy keys `visibility.near-radius`, `visibility.dilation-radius` and
`visibility.backfill-depth` are still parsed for old configs but do not change the line-of-sight
reveal. A `config-version: 2` file is migrated in memory: old default values are upgraded to the
v3 defaults above while comments and explicit custom values stay untouched. Legacy
`max-cached-sections: 2048` is upgraded to `8192` as well.

| `worlds.<name>` | `true` | Per-world switch |
| `debug` | `false` | Verbose per-chunk/resend logging |

## API

`AntiCoreApi` is registered in Bukkit's `ServicesManager`. A consumer plugin gets it with:

```java
AntiCoreApi core = getServer().getServicesManager().load(AntiCoreApi.class);
```

The main entry points:

```java
WorldData world(World world);
ChunkData chunk(World world, int chunkX, int chunkZ);
int flags(World world, int x, int y, int z);
int surfaceY(World world, int x, int z);
PlayerVisibility visibility(Player player);
long visibilityEpoch(Player player);
boolean isVisible(Player player, int x, int y, int z);
boolean isHidden(Player player, int x, int y, int z, int surfaceLayers);
void markDirty(Player player);
void registerLayer(Plugin owner, ChunkMaskLayer layer);
void unregisterLayers(Plugin owner);
EntityInfoService entityInfo();
boolean strictRaycast();
```

`EntityInfoService` exposes `filter(PacketSendEvent, EntityInfoMode, observerId, entityId)` for the
packet thread and `sendObserved`, `sendEmptyEquipment`, `sendRemoveEffects` plus the metadata/equipment
rewrite helpers for the server thread. `EntityInfoMode` is `PASS`, `SPOOF`, `STRIPPED` or `HIDDEN`.

`RayCaster.trace`/`isClear` default to strict endpoint handling: the start cell and the target sample's
own cell are tested, while only a hit at the exact sample endpoint is ignored. Callers can pass
`includeEndCell = false` to restore the legacy target-cell exclusion; AntiESP reads
`AntiCoreApi.strictRaycast()` (config `raycast.strict`) for entity line-of-sight and F5 camera clipping.

`LineOfSightTester.anySampleClear` tests whether any part of a target box is visible from an eye or
camera point. It tries the centre ray first (one ray for a normally visible target), then samples the
target's projected silhouette with an edge-first stratified grid (`DEFAULT_SAMPLES = 81`; the overload
accepts a sample count up to 1024). Near-plane/overlapping boxes fall back to a dense volume grid.
This catches targets visible only through a narrow passage, doorway or slit; the older fixed 9-point
sample set could hide them.

A mask layer receives the real column, its cached `ChunkData` and the player's current visibility
snapshot, and returns a possibly replaced column/light:

```java
public final class ExampleLayer implements ChunkMaskLayer {
    @Override
    public int order() { return 150; }

    @Override
    public boolean enabled(World world) { return true; }

    @Override
    public MaskedChunk mask(Player player, ChunkData data, Column column, LightData light,
                            PlayerVisibility visibility) {
        // Return new MaskedChunk(newColumn, light) or the inputs unchanged.
    }
}
```

`ChunkMasker.mask(...)`, `ChunkMasker.copySection(...)` and `ChunkMasker.rebuildColumn(...)` are public
helpers for layers that replace blocks. The `VisionService` interface is also registered for external
line-of-sight queries.

The reusable corner-prediction module lives in
`dev.serverdev.vision.core.prediction` (`Prediction`, `PredictionSettings`, `MovementLookAhead`) and
has no dependency on Bukkit or the visibility state. `MovementLookAhead.predict(...)` extrapolates
an eye along a velocity vector with a max-blocks cap and rejects occluded/unloaded paths. Other
plugins can drive the shell with their own `Prediction.Target`:

```java
Prediction.Shell shell = new Prediction.Shell();
shell.reset(PredictionSettings.DEFAULT, minY, maxY, eyeX, eyeY, eyeZ);
shell.track(visibleX, visibleY, visibleZ);          // already visible skirt/origin
shell.seed(target, coreX, coreY, coreZ);             // hidden open neighbours of visible air
shell.expand(target);                                // after the visibility pass completes
```

`Prediction.Target.isCandidate(x, y, z)` decides whether an open, unrevealed cell is eligible and
`reveal(x, y, z)` marks it visible. The shell enforces depth, eye radius and the per-pass cell budget;
prediction never feeds back into core visibility.

## Localization and per-world

`language: en_EN|ru_RU` selects `messages.yml` or `messages_ru_RU.yml`.
`player-locale: true` follows each player's `Player#locale()` (`ru` → Russian, any other
locale → English); console/non-player senders use `language`.
`update-check: true` performs one asynchronous GitHub release check on startup and logs a
warning when a newer version exists; failures are silent at FINE level.
`worlds.<world>: false` disables AntiCore in that world. Consumer plugins add their own
per-world options; world names are the Bukkit names used by vanilla and Multiverse-Core.

## Commands

| Command | Permission | Description |
|---|---|---|
| `/anticore help` | `anticore.command.help` | Command list |
| `/anticore status` | `anticore.command.status` | Layers, cached chunks, timings, resends |
| `/anticore stats` | `anticore.command.stats` | Cache, workers and timing counters |
| `/anticore check <player> <x> <y> <z>` | `anticore.command.check` | Surface, flags and visibility for one block |
| `/anticore reload` | `anticore.command.reload` | Reload config and messages |
| `/anticore debug` | `anticore.command.debug` | Toggle verbose logging |

`anticore.admin` (default `op`) has all command nodes as children, so a LuckPerms
group can either grant `anticore.admin` or individual `anticore.command.*` nodes.
Aliases: `/acore`.

## License

MIT




