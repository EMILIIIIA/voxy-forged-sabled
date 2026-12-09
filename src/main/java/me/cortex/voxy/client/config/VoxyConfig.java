package me.cortex.voxy.client.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.cpu.CpuLayout;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.neoforged.fml.loading.FMLPaths;

import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class VoxyConfig {
    // excludeFieldsWithModifiers REPLACES Gson's default exclusions (static, transient) rather than adding
    // to them, so they have to be listed again. With only PRIVATE here, the public constant
    // MAX_CLOUD_DISTANCE was written into the file, and reading a 'static final' field back throws -
    // which reset every setting to its default on each launch after the first save.
    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE, Modifier.STATIC, Modifier.TRANSIENT)
            .create();

    public static VoxyConfig CONFIG = loadOrCreate();

    public boolean enabled = true;
    public boolean enableRendering = true;
    public boolean ingestEnabled = true;
    public int sectionRenderDistance = 16;
    public int serviceThreads = (int) Math.max(CpuLayout.getCoreCount()/1.5, 1);
    public float subDivisionSize = 64;
    public boolean useEnvironmentalFog = true;

    // End distance of sky fog and of the LOD terrain's own distance fog, in chunks. Also the
    // fog end MixinFogRenderer captures for the composite when only plain distance fog is live.
    public int skyFogDistance = 96;
    // Strength of the optional LOD distance fog: 0 = invisible, 1 = full fog colour at the end.
    public float fogIntensity = 1.0f;
    // 0 = the same smoothstep curve Sodium's terrain fog uses; >0 bends the curve exponential
    // (fog stays thin until near the end distance, then thickens).
    public float fogDensity = 0.0f;
    // Where the optional LOD fog ends, as a percentage of the LOD render distance.
    public int fogDistancePercent = 100;
    // Where the optional LOD fog starts, as a percentage of its end distance.
    public int fogStartPercent = 50;

    // Cave fog: pull the fog in close while the camera sits in full darkness underground
    // (zero sky light; dimensions without sky light are exempt). Applies to both the vanilla
    // pass and the LOD composite, and stands down while Better Fog owns the fog.
    public boolean caveFogEnabled = false;
    public int caveFogDistance = 24;

    // Clouds: when adapt is on, Sodium's cloud render distance follows the LOD render distance
    // (never below vanilla); otherwise cloudDistance chunks (0 = leave vanilla alone).
    public static final int MAX_CLOUD_DISTANCE = 128;
    public boolean adaptCloudDistance = true;
    public int cloudDistance = 0;

    public boolean dontUseSodiumBuilderThreads = true;

    // Runtime toggle for the LOD colour/brightness fix, so it can be compared against raw brightness live.
    // Toggled in-game via "/voxy colorfix" (not exposed in the config screen). true = brightness fix applied
    // (no-shader ~0.955, shader ~1.025), false = raw brightness (1.0, no fix). Read live by MDICSectionRenderer
    // and uploaded to the LOD shaders as uColorFix.
    public boolean colorFix = true;

    // Runtime toggle for the world-curvature fix (seamless start at the vanilla edge + camera-relative, smooth
    // tracking). Toggled in-game via "/voxy curvefix". true = fixed curve, false = original curve (measured from
    // the section origin, so it cuts at the boundary and snaps every 32 blocks). Uploaded to the shader as uCurveFix.
    public boolean curveFix = true;

    // Runtime toggle for the coarse-LOD water-surface fix. Toggled in-game via "/voxy waterfix". A mipped
    // voxel that contains fluid is drawn up to its own top, so at every LOD level above 0 the sea surface
    // used to snap to that level's voxel grid - one block above the real surface for the sea-level-63
    // overworld - which is a visible step across the whole ocean at a LOD level handoff. true = snap the
    // sea surface back onto the dimension's sea level (uploaded to the shader as uSeaLevel), false = the
    // old per-level rounding.
    public boolean waterFix = true;

    // LOD boundary buffer: extra INWARD shrink of each vanilla chunk's occlusion box, on top of the
    // 1-block margin outline.vsh already adds to match Sodium's render test. 0 is correct now that the
    // outermost-ring cull (MixinRenderSectionManager) + exact occlusion alignment (ChunkBoundRenderer)
    // handle the vanilla<->LOD boundary; any overlap (>0) only makes flat water z-fight at the seam.
    // Range: 0-4 blocks.
    public int lodBoundaryBuffer = 0;

    // World curvature: simulates standing on a spherical planet
    // 0 = disabled (flat world)
    // 1 = real Earth curvature (6371km radius)
    // Higher values = more extreme curvature (smaller planet effect)
    // Range: 0, or 50-5000 (values 1-49 are invalid and auto-corrected to 50)
    // Inspired by Distant Horizons' earth curvature feature
    public int earthCurveRatio = 0;

    // Central-band LOD culling: width (% of the monitor's pixel width) of a screen-centred, full-height
    // column that keeps rendering vanilla chunks. Everything to the LEFT/RIGHT of that column renders as
    // Voxy LOD instead of vanilla. The column is sized off the MONITOR width, so at 100% the band is at
    // least as wide as the game window and nothing changes (default). Lower values shrink the vanilla
    // column and turn the side "wings" into LOD - handy for ultrawide setups. Range: 30-100 (100 = off).
    public int lodCenterWidthPct = 100;

    // Distant generation: background-generate chunks beyond the vanilla render distance on the
    // integrated server (singleplayer/LAN host) and ingest them into the LOD store. Chunks are
    // generated only to the LIGHT status (blocks+biomes+light, no entities/ticking) in expanding
    // rings around the player, throttled by server MSPT and the ingest backlog.
    public boolean distantGenEnabled = true;
    // Radius in chunks around the player to generate. 96 chunks = 1536 blocks.
    public int distantGenRadius = 96;
    // How many chunks may generate concurrently. Higher = faster but more server load.
    public int distantGenMaxInFlight = 16;
    // Only start new chunks while the server's average tick time is below this (milliseconds).
    public int distantGenMaxMspt = 45;

    // --- Sable (physics sub-level) LOD bridge -------------------------------------------------
    // Bakes loaded Sable structures into Voxy's LOD storage, so airships keep rendering far past
    // the vanilla view distance and stay visible after Sable stops tracking / unloads them.
    // Only active when the Sable mod is installed; see me.cortex.voxy.client.compat.sable.
    public boolean sableCompat = true;
    // Structures closer than this are left to Sable's own renderer (no ghost, no double drawing);
    // farther than this they are baked into Voxy. 0 = automatic: the client render distance, which
    // is also where Sable's own renderer stops drawing sub-levels.
    public int sableBakeMinChunks = 0;
    // 0 = no upper bound (bake everything Sable still tracks). Otherwise the bake stops here and
    // lets the previously baked ghost stand in.
    public int sableBakeMaxChunks = 0;
    // How often structures are re-baked (and their pose re-checked), in ticks.
    public int sableBakeIntervalTicks = 20;
    // Maximum number of structures re-baked per scan, so a large fleet cannot stall the client.
    public int sableMaxBakesPerScan = 2;
    // Safety valve: skip (and warn about) structures bigger than this many blocks.
    public int sableMaxBlocksPerShip = 200000;
    // Integrated-server only: raise Sable's sub_level_tracking_range to at least this many blocks while a
    // world is open, so Sable streams structures out far enough for the LOD bridge to bake them. The
    // config file is untouched and the original value comes back on world exit. 0 = leave Sable alone.
    // Costs are Sable's own: a bigger range means more loaded sub-levels, physics and network traffic.
    public int sableServerRangeBlocks = 0;
    // Keep captured ghost structures across world reloads (gameDir/voxysable/ghosts-<world>.nbt), so a
    // ship that Sable unloaded is still drawn by Voxy the next time the world is opened.
    public boolean sableGhostPersist = true;
    // Drop a ghost when the player stands this close (0 = derive from Sable's tracking range, capped at
    // 256) for this many ticks (0 = never) and Sable still does not know the structure: the structure
    // really is gone, so the floating copy is removed and the terrain underneath restored.
    public int sableGhostPruneBlocks = 96;
    // Renamed from sableGhostProvenGone* so older config files fall back to "off" instead of
    // keeping an aggressive value: pruning must be opted into.
    public int sableGhostPruneTicks = 0;
    // Diagnostic: draw a wireframe box around every captured ghost (red = gone ghost, blue = still
    // tracked). Proves whether a missing ship is missing from the data or only from the LOD render.
    public boolean sableGhostDebugBoxes = true;
    // Draw the ghost hulls directly instead of relying on Voxy's LOD section renderer (which, in
    // testing, kept the captured cells in its store but did not draw some of them).
    // How captured ghosts are displayed: "voxy" = written into the LOD store and drawn by Voxy (native
    // look, but a freshly written ghost only shows up once Voxy rebuilds that part of its node tree),
    // "hull" = drawn by the bridge itself (immediate, flat colour, no textures), "both" = both.
    public String sableGhostRenderMode = "both";
    // Legacy switch, kept for older configs: equivalent to sableGhostRenderMode = "voxy"/"hull".
    public boolean sableGhostHull = true;
    // In "both" mode the bridge's own hull covers the hand-over window and then steps aside:
    // Voxy needs a while to rebuild the render tree before it draws a freshly written ghost, and
    // during that window nothing would be visible otherwise. 0 = keep the hull forever.
    public int sableGhostHullHoldSeconds = 15;

    private static VoxyConfig loadOrCreate() {
        if (VoxyCommon.isAvailable()) {
            var path = getConfigPath();
            if (Files.exists(path)) {
                try (FileReader reader = new FileReader(path.toFile())) {
                    var conf = GSON.fromJson(reader, VoxyConfig.class);
                    if (conf != null) {
                        conf.sanitize();
                        conf.save();
                        return conf;
                    } else {
                        Logger.error("Failed to load voxy config, resetting");
                    }
                } catch (Exception e) {
                    // Nothing may escape here: this runs from the static initialiser, so any throw becomes an
                    // ExceptionInInitializerError, which leaves the class permanently unusable and takes mod
                    // loading down with it. Gson throws unchecked on malformed values (e.g. a fractional number
                    // in an int field), so catch broadly and fall back to defaults.
                    Logger.error("Could not parse config, resetting", e);
                }
                backupUnreadableConfig(path);
            }
            var config = new VoxyConfig();
            config.save();
            return config;
        } else {
            var config = new VoxyConfig();
            config.enabled = false;
            config.enableRendering = false;
            return config;
        }
    }

    // Moves a config we could not read aside instead of letting the reset overwrite it, so the user's
    // settings survive for recovery and the bad file is still there to diagnose.
    private static void backupUnreadableConfig(Path path) {
        try {
            Files.move(path, path.resolveSibling(path.getFileName() + ".broken"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Logger.error("Failed to back up unreadable config", e);
        }
    }

    public void save() {
        try {
            Files.writeString(getConfigPath(), GSON.toJson(this));
        } catch (IOException e) {
            Logger.error("Failed to write config file", e);
        }
    }

    private static Path getConfigPath() {
        return FMLPaths.CONFIGDIR.get()
                .resolve("voxy-config.json");
    }

    public boolean isRenderingEnabled() {
        return VoxyCommon.isAvailable() && this.enabled && this.enableRendering;
    }

    // Clamp hand-edited config values into the ranges the renderer assumes; out-of-range fog or
    // cloud values otherwise reach the shaders/mixins unchecked.
    private void sanitize() {
        this.skyFogDistance = Math.clamp(this.skyFogDistance, 0, 1024);
        this.fogIntensity = Math.clamp(this.fogIntensity, 0.0f, 1.0f);
        this.fogDensity = Math.clamp(this.fogDensity, 0.0f, 1.0f);
        this.fogDistancePercent = Math.clamp(this.fogDistancePercent, 5, 200);
        this.fogStartPercent = Math.clamp(this.fogStartPercent, 0, 95);
        this.caveFogDistance = Math.clamp(this.caveFogDistance, 8, 256);
        this.cloudDistance = Math.clamp(this.cloudDistance, 0, MAX_CLOUD_DISTANCE);
        this.sableBakeMinChunks = Math.clamp(this.sableBakeMinChunks, 0, 512);
        this.sableBakeMaxChunks = Math.clamp(this.sableBakeMaxChunks, 0, 4096);
        this.sableBakeIntervalTicks = Math.clamp(this.sableBakeIntervalTicks, 1, 600);
        this.sableMaxBakesPerScan = Math.clamp(this.sableMaxBakesPerScan, 1, 64);
        this.sableMaxBlocksPerShip = Math.clamp(this.sableMaxBlocksPerShip, 1024, 4_000_000);
        this.sableServerRangeBlocks = Math.clamp(this.sableServerRangeBlocks, 0, 16384);
        this.sableGhostPruneBlocks = Math.clamp(this.sableGhostPruneBlocks, 0, 4096);
        this.sableGhostPruneTicks = Math.clamp(this.sableGhostPruneTicks, 0, 20 * 600);
        if (this.sableGhostRenderMode == null) {
            this.sableGhostRenderMode = "voxy";
        }
        this.sableGhostRenderMode = this.sableGhostRenderMode.toLowerCase(java.util.Locale.ROOT);
        if (!this.sableGhostRenderMode.equals("voxy") && !this.sableGhostRenderMode.equals("hull")
                && !this.sableGhostRenderMode.equals("both")) {
            this.sableGhostRenderMode = "voxy";
        }
        this.sableGhostDebugBoxes = false;
        this.sableGhostHullHoldSeconds = Math.clamp(this.sableGhostHullHoldSeconds, 0, 600);
    }

    public int getLodRenderDistanceBlocks() {
        // sectionRenderDistance is in top-level sections of 32 chunks; *32*16 converts to blocks.
        return Math.clamp(this.sectionRenderDistance * 32 * 16, 64, 32768);
    }
}
