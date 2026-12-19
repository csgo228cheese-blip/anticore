# AntiCore

Shared terrain, ray tracing and visibility core for the ServerDev anti-freecam stack on **Paper 1.21.11**.

AntiCore is the single place where terrain is cached, per-player visibility is computed and chunks are
resent. AntiFreecam, AntiESP and AntiOre plug into it as small consumers; none of them duplicates the
ray caster, the terrain cache or the resend scheduler.

| Module | Responsibility |
|---|---|
| **AntiCore** (this plugin) | Terrain cache, voxel ray tracing, visibility snapshots, chunk mask pipeline, resend scheduler, services |
| **AntiFreecam** | Terrain policy: which blocks below the surface band are hidden and with what fill |
| **AntiESP** | Entity visibility (packet-level hiding, ray-traced line of sight) |
| **AntiOre** | Ore hiding: replaces unseen ores with surrounding rock |
| [AntiBaritone](https://github.com/csgo228cheese-blip/AntiBaritone) | Baritone and pathfinding-automation detection (standalone; shares only PacketEvents) |
| [AntiHide](https://github.com/csgo228cheese-blip/AntiHide) | Client mod and translation-filter detection (standalone; shares only PacketEvents) |

## How it works

* **Terrain cache** — chunk packets are captured before masking and stored as section occupancy masks
  (`WorldData` / `ChunkData` / `SectionData`). Block changes are applied in place under a per-chunk
  section lock, so visibility workers and mask layers never read a torn palette.
* **Visibility** — per player, a small flood fill keeps the player's own tunnel walkable and a Fibonacci
  ray fan (default 512 directions, radius 40) marks every voxel a line of sight actually reaches. A
  one-voxel dilation near the eye widens thin ray paths to the tunnel cross-section.
* **Mining backfill** — after a ray hits the first visible block, `visibility.backfill-depth` voxels
  behind it along the same ray are kept real too (default 3). In a mine the client therefore sees the
  blocks it can see plus 3 blocks behind every visible wall; digging into a wall reveals real terrain
  instead of the replacer material. Anyone who free-cams sees the tunnel plus that 3-block shell, not
  the cave system behind it.
* **Digging updates** — a real block edit forces a resend of the touched chunk(s), bypassing
  `resend.min-changed-blocks`; a small dig changes too few visibility bits for the normal threshold and
  would otherwise leave stale replacer blocks in front of the player.
* **Look-ahead** — when the player moves, a smaller ray fan is cast from the extrapolated position so
  the tunnel ahead is revealed and chunks are resent before the player arrives.
* **Persistence** — sections a player has already seen stay revealed for a configurable number of update
  cycles, preventing pop-in and resend churn when the player looks away briefly.
* **Async compute** — ray casting runs on a bounded worker pool. The main thread only snapshots
  positions, publishes finished snapshots, diffs masks and sends resends.
* **Mask layers** — consumers register a `ChunkMaskLayer`. Layers run in ascending `order()` for both
  initial chunk sends (Netty threads) and resends (main thread), so one packet is masked once by the
  whole stack.
* **Resends** — when a visibility snapshot changes, affected chunks are queued, sorted by distance and
  resent within a per-tick budget. A resend is only sent after the chunk's initial column has been
  written, so a late initial packet cannot overwrite a fresher masked column.

## Requirements

* Paper 1.21.11 (or a compatible fork)
* Java 21
* PacketEvents 2.15.0 (server plugin)

## Build

```bash
mvn clean package
```

The plugin is written to `target/AntiCore-1.1.0.jar`.

```bash
mvn test
```

## Install

1. Put `packetevents-spigot-2.15.0.jar` in `plugins/`.
2. Put `AntiCore-1.1.0.jar` in `plugins/`.
3. Add the consumer plugins (AntiFreecam, AntiESP, AntiOre) and restart.

Consumers declare `AntiCore` as a required Paper plugin dependency with `join-classpath: true` and
compile against this artifact (`provided` scope, published through JitPack as
`com.github.csgo228cheese-blip:anticore:1.1.0`).

## Configuration

`config.yml` is created on first start.

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Master switch for terrain caching and visibility |
| `visibility.reveal-radius` | `40` | Maximum ray distance in blocks |
| `visibility.near-radius` | `6` | Flood-fill radius around the eye |
| `visibility.dilation-radius` | `16` | Radius in which sampled air is widened by one voxel |
| `visibility.ray-count` | `512` | Spherical ray directions per update |
| `visibility.backfill-depth` | `3` | Real blocks kept behind the first visible block along each ray (0 = exact line of sight) |
| `visibility.update-interval-ticks` | `4` | Minimum interval between recomputations |
| `visibility.movement-threshold` | `2.0` | Movement in blocks needed to trigger a recomputation |
| `visibility.max-millis-per-tick` | `4` | Soft main-thread budget for scheduling/publishing |
| `visibility.worker-threads` | `2` | Async ray-casting workers (0 = main thread, capped at cores / 2) |
| `visibility.persistence-ticks` | `20` | How long seen sections stay revealed (0 = off) |
| `visibility.look-ahead.enabled` | `true` | Pre-reveal the area the player is moving into |
| `visibility.look-ahead.ticks` | `10` | Extrapolation in ticks |
| `visibility.look-ahead.max-blocks` | `16` | Extrapolation distance cap |
| `visibility.look-ahead.ray-count` | `128` | Rays for the look-ahead fan |
| `resend.max-chunks-per-tick` | `8` | Global resend budget |
| `resend.min-changed-blocks` | `24` | Minimum changed blocks before a chunk is resent (direct digs force their chunk regardless) |
| `resend.max-chunks-per-update` | `1024` | Maximum chunks queued from one update |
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
```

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

## Commands

| Command | Description |
|---|---|
| `/anticore status` | Layers, cached chunks, compute timings, chunk mask timings, resends |
| `/anticore reload` | Reload config, clear caches, re-send the player neighbourhood |
| `/anticore debug` | Toggle verbose logging |
| `/anticore check <player> <x> <y> <z>` | Show surface, flags and visibility for one block |

Permission: `anticore.admin`.

## License

MIT


