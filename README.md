# Voxy NeoForge 1.21.1

> **Unofficial NeoForge port** of the Voxy mod

![Distant voxel LOD terrain rendered smoothly to the horizon](screenshots/withfixcurve.png)

## Special Thanks

**All credit for Voxy goes to [MCRcortex](https://github.com/MCRcortex)**, the original author and creator of this incredible LOD rendering mod.

- **Original Repository:** [MCRcortex/voxy](https://github.com/MCRcortex/voxy)
- **Original Author:** [MCRcortex](https://github.com/MCRcortex)
- **Fog and Iris fixes** ported from [NHblock-Johnsnow/neo-voxy](https://github.com/NHblock-Johnsnow/neo-voxy), a NeoForge Voxy fork built on this one.

This repository is a community port to NeoForge 1.21.1, created because the original author has indicated they will not be backporting to this version. We are deeply grateful for MCRcortex's work on Voxy.

## License Notice

The original Voxy mod is licensed under **All Rights Reserved** by MCRcortex. This port is provided for personal use. Please respect the original author's licensing terms.

---

## About

**Voxy** is a Level-of-Detail (LOD) rendering mod for Minecraft that extends your view distance far beyond vanilla limits by rendering distant terrain at lower detail levels.

## Sable physics structures at LOD distance (optional)

With [Sable](https://modrinth.com/mod/sable) installed, Voxy can bake its physics sub-levels (airships,
contraptions) into the LOD store and draw them far past the vanilla view distance:

- **Far rendering.** While the client still knows a structure it is continuously voxelised in memory (through
  Sable's own render pose, so rotation is kept). Once it is past the client render distance - or Sable stops
  sending it - that capture is written into Voxy's world storage as ordinary LOD data and rendered from there.
- **No popping at the horizon.** Sable deletes a client-side sub-level the moment the player leaves the client
  render distance, so the bake that matters is the one taken *before* it goes: that capture becomes the
  *ghost* and stays in the LOD store, so a ship you just flew past does not vanish behind you.
- **Terrain keeps streaming underneath.** Every terrain section Voxy ingests re-applies the ghost voxels and
  remembers the terrain underneath them, so walking up to a ghost does not punch holes in the world, and
  dropping the ghost puts the real terrain back.
- **No double drawing.** Capturing is free of side effects: nothing is written to the world while the structure
  is still inside the render distance and drawn by Sable (`sableBakeMinChunks`).

Commands:

| Command | Effect |
|:--|:--|
| `/voxy sable` | status: tracked structures, ghost sections, write and terrain-merge counters |
| `/voxy sable on` / `off` | enable/disable the bridge (stored as `sableCompat`) |
| `/voxy sable clear` | delete every ghost and restore the terrain underneath |
| `/voxy sable rebake` | force a re-bake on the next scan |
| `/voxy sable bake` | diagnostic: bake every known structure once, ignoring the distance gate |
| `/voxy sable save` | write the captured ghosts of this world to disk now |
| `/voxy sable debug` | per-structure dump: pose, bounds, plot chunk range, chosen coordinate space, validation error |

Config keys in `config/voxy-config.json`:

| Key | Default | Meaning |
|:--|:--|:--|
| `sableCompat` | `true` | master switch for the bridge |
| `sableBakeMinChunks` | `0` | `0` = automatic (client render distance + 1); closer structures are drawn by Sable |
| `sableBakeMaxChunks` | `0` | `0` = no upper bound; beyond this the previous ghost stands in |
| `sableBakeIntervalTicks` | `20` | how often poses are checked / structures re-baked |
| `sableMaxBakesPerScan` | `2` | bake budget per scan, so a big fleet cannot stall the client |
| `sableMaxBlocksPerShip` | `200000` | structures above this are skipped with a warning |
| `sableServerRangeBlocks` | `0` | integrated server only: raise Sable's `sub_level_tracking_range` to at least this many blocks while a world is open (in memory only, restored on exit) |
| `sableGhostPersist` | `true` | keep captured ghosts across world reloads (`voxysable/ghosts-<world>.nbt`), so a ship Sable unloaded is still drawn after a restart |
| `sableGhostPruneBlocks` | `96` | within this distance an unknown ghost may be pruned (`0` = derive from Sable's tracking range) |
| `sableGhostPruneTicks` | `0` | pruning is opt-in: set e.g. `600` to drop a ghost that has been absent for 30 s while its chunk is loaded, `0` = never prune |
| `sableGhostHull` | `true` | draw the bridge's own flat-coloured hull while Sable reports no visible sections for a structure (fills the band before Voxy takes over); `false` = Voxy-only |
| `sableGhostEntityProxy` | `false` | bake a flat stand-in disc for renderer-drawn block entities (Sable propellers); they have no blocks to bake otherwise |
| `sableGhostProxyBlock` | `minecraft:iron_block` | block used for that disc |
| `sableGhostProxyRadius` | `1` | radius of that disc in blocks (0-4) |

How far a ghost can be baked depends on what the client actually receives: Sable only syncs sub-levels
inside its `sub_level_tracking_range` (server side, `config/sable-common.toml`, default `320` blocks). Raise
that (and, on a dedicated server, keep the client and server configuration in sync) to feed the LOD farther
out - or set `sableServerRangeBlocks` on a singleplayer/LAN world and let Voxy raise it for you while you
play. Note that Sable's costs grow with the range: more structures stay loaded, keep simulating physics and
keep using network bandwidth.

## Screenshots

This port includes rendering fixes on top of the base NeoForge port. Each is toggleable in-game for comparison.

### LOD colour matching (`/voxy colorfix`)

Distant LOD terrain is tuned to match the brightness of the vanilla chunks it borders, instead of reading too dark or too light at the seam.

| Without fix | With fix |
|:---:|:---:|
| ![LOD without the colour fix](screenshots/wihtoutfixcolor.png) | ![LOD with the colour fix](screenshots/withfixcolor.png) |

### Seamless world curvature (`/voxy curvefix`)

Optional planet curvature now begins exactly at the vanilla render-distance edge and continues the flat terrain smoothly — no hard cut into the near chunks, and no snapping as you move.

| Without fix | With fix |
|:---:|:---:|
| ![World curve without the fix, cutting into flat terrain](screenshots/withoutfixcurve.png) | ![World curve with the fix, seamless](screenshots/withfixcurve.png) |

## Why This Port?

You might wonder: "Why not just use the Fabric version with [Sinytra Connector](https://github.com/Sinytra/Connector)?"

| Aspect | Native NeoForge Port (this repo) | Sinytra Connector |
|--------|----------------------------------|-------------------|
| **Performance** | No translation overhead | Runtime translation layer |
| **Mod Integration** | Native NeoForge API calls | Fabric API emulation via FFAPI |
| **Maintenance** | Must track upstream Voxy changes | Just drop in Fabric jar |
| **Stability** | Tested against NeoForge directly | May have edge cases from translation |
| **Dependencies** | Forgified Fabric API | Connector + Forgified Fabric API |

**Bottom line:** For a performance-critical LOD mod like Voxy, eliminating the translation layer overhead is worthwhile. If you prioritize simplicity and don't mind potential overhead, Sinytra Connector is a valid alternative.

## Status

**1.1.0** - Stable. Built and tested against the modern Sodium 0.8 backport for 1.21.1. See [CHANGELOG.md](CHANGELOG.md).

### Working Features
- LOD terrain rendering beyond vanilla render distance
- Smooth transitions between LOD and vanilla chunks (no see-through gap when chunks hand off to LOD)
- LOD colour/brightness matching, tunable live with `/voxy colorfix`
- Optional seamless world curvature, tunable live with `/voxy curvefix`
- Consistent water surface height across LOD levels
- LOD fog that follows the game's real fog (and Better Fog, when installed)
- Background distant generation on singleplayer/LAN worlds (`/voxy distantgen status|pause|resume|reset`)
- Iris shaderpacks that ship Voxy support (`voxy.json`), e.g. Complementary, BSL, Photon
- Block model baking for all render types (solid, cutout, cutout_mipped, translucent)
- Delayed chunk unloading to prevent pop-out effects

### Current Limitations
- Requires Sodium 0.8.12-beta.2 (NeoForge version) — the modern Sodium 0.8 backport for MC 1.21.1
- Some optional integrations not yet ported (Nvidium, Vivecraft)
- The in-game Voxy page inside Sodium's video settings is not available (Sodium 0.8 rewrote that API); configure Voxy via the Mods config menu instead
- Debug screen integration disabled (MC 1.21.1 API changes)

## Requirements

### Required Dependencies

| Dependency | Version | Link |
|------------|---------|------|
| Minecraft | 1.21.1 | - |
| NeoForge | 21.1.219+ | [NeoForge](https://neoforged.net/) |
| Sodium | mc1.21.1-0.8.12-beta.2-neoforge | [Modrinth](https://modrinth.com/mod/sodium/version/mc1.21.1-0.8.12-beta.2-neoforge) |
| Forgified Fabric API | 0.116.7+2.2.0+1.21.1 | [Modrinth](https://modrinth.com/mod/forgified-fabric-api/version/0.116.7+2.2.0+1.21.1) |

### Recommended Dependencies

| Dependency | Purpose | Link |
|------------|---------|------|
| Reese's Sodium Options | Better settings UI for Sodium + Voxy config access | [Modrinth](https://modrinth.com/mod/reeses-sodium-options) |
| Lithium | General performance improvements | [Modrinth](https://modrinth.com/mod/lithium) |

## Installation

> **Note:** Due to Voxy's ARR (All Rights Reserved) license, compiled JARs are not distributed. You must build from source.

1. Install NeoForge for Minecraft 1.21.1
2. Install required dependencies (see above)
3. Build Voxy from source (see below)
4. Place the built JAR in your `mods` folder

## Building from Source

You need **JDK 21** (for example [Temurin 21](https://adoptium.net/temurin/releases/?version=21)) and an internet connection. Nothing else: the Gradle wrapper downloads Gradle itself, and Python is optional (it only runs extra validation scripts, which are skipped without it).

```bash
git clone https://github.com/falling-colud/voxy-forged.git
cd voxy-forged
./gradlew build
```

On Windows, run `.\gradlew.bat build` instead (Command Prompt or PowerShell).

The built JAR is `build/libs/voxy-<version>.jar`. The first build takes a few minutes while NeoForge sets up Minecraft; later builds take seconds.

## Contributing

For development guidelines, see [CLAUDE.md](CLAUDE.md).

### Validation Scripts

The `scripts/` directory contains build validation tools used in CI.

## Links

- **Original Voxy:** [github.com/MCRcortex/voxy](https://github.com/MCRcortex/voxy)
- **This Port:** [github.com/falling-colud/voxy-forged](https://github.com/falling-colud/voxy-forged)
- **NeoForge base port:** [github.com/j-shelfwood/voxy-neoforge](https://github.com/j-shelfwood/voxy-neoforge)
- **Sinytra Connector (alternative):** [github.com/Sinytra/Connector](https://github.com/Sinytra/Connector)
