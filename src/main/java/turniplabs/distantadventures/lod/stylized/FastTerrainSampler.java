package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.world.WorldClient;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.world.biome.Biome;
import net.minecraft.core.world.biome.Biomes;
import net.minecraft.core.world.biome.SurfaceProperties;
import net.minecraft.core.world.biome.provider.BiomeProvider;
import net.minecraft.core.world.type.WorldType;
import net.minecraft.core.world.type.tag.WorldTypeTags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.lod.LodChunk;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.color.LodColorResolver;
import turniplabs.distantadventures.lod.procedural.ProceduralLodGenerator;

/**
 * Lightweight thread-safe Horizon Terrain Sampling Pipeline shared by Multiplane & Low-Poly renderers.
 * - Uses existing LodRegion chunks when available, falling back to direct seed sampling with zero extra chunk caches!
 * - Always produces explicit 5-material surface classification and pure BTA biome grass colors.
 */
public class FastTerrainSampler {
    private static final FastTerrainSampler INSTANCE = new FastTerrainSampler();

    public static FastTerrainSampler getInstance() {
        return INSTANCE;
    }

    private volatile WorldClient world = null;

    public static class SurfaceColumnCache {
        public final short[] heights = new short[256];
        public final boolean[] isWater = new boolean[256];
        public final boolean[] isForest = new boolean[256];
        public final short[] blockIds = new short[256];
        public final boolean[] hasSnowCover = new boolean[256];
    }

    private FastTerrainSampler() {}

    public void setWorld(WorldClient world) {
        this.world = world;
    }

    public void clear() {}

    public void evictChunk(long chunkKey) {}

    public static final byte MAT_GRASS    = 0;
    public static final byte MAT_SNOW     = 1;
    public static final byte MAT_SAND     = 2;
    public static final byte MAT_STONE    = 3;
    public static final byte MAT_SCORCHED = 4;

    public static final class HorizonPointSample {
        public float height;
        public int grassRgb;
        public byte material;
        public boolean isWater;
        public Biome biome;
    }

    private static final ThreadLocal<HorizonPointSample> TMP_SAMPLE = ThreadLocal.withInitial(HorizonPointSample::new);
    private static final ThreadLocal<double[]> TMP_TEMP = ThreadLocal.withInitial(() -> new double[1]);
    private static final ThreadLocal<double[]> TMP_HUM  = ThreadLocal.withInitial(() -> new double[1]);
    private static final ThreadLocal<int[]> TMP_GROUND_BID = ThreadLocal.withInitial(() -> new int[1]);

    public static byte classifyBiomeSurfaceMaterial(Biome biome, boolean snowy) {
        if (snowy) return MAT_SNOW;
        if (biome != null) {
            SurfaceProperties sp = biome.getSurfaceProperties();
            if (sp != null && sp.getTopBlock() != null) {
                Block<?> top = sp.getTopBlock();
                if (top == Blocks.BLOCK_SNOW || top == Blocks.LAYER_SNOW) return MAT_SNOW;
                if (top == Blocks.DIRT_SCORCHED || top == Blocks.DIRT_SCORCHED_RICH || top == Blocks.MUD_BAKED) return MAT_SCORCHED;
                if (top == Blocks.SAND || top == Blocks.SANDSTONE || top == Blocks.BRIMSAND) return MAT_SAND;
                if (top == Blocks.STONE || top == Blocks.BASALT || top == Blocks.LIMESTONE
                        || top == Blocks.GRANITE || top == Blocks.SLATE || top == Blocks.GRAVEL
                        || top == Blocks.PERMAFROST) {
                    return MAT_STONE;
                }
            }
            if (biome == Biomes.OVERWORLD_OUTBACK || biome == Biomes.OVERWORLD_HELL
                    || biome == Biomes.OVERWORLD_CAATINGA || biome == Biomes.OVERWORLD_CAATINGA_PLAINS) return MAT_SCORCHED;
            if (biome == Biomes.OVERWORLD_DESERT || biome == Biomes.OVERWORLD_LEGACY_DESERT) return MAT_SAND;
        }
        return MAT_GRASS;
    }

    public static byte classifyBlockMaterial(short blockId, boolean hasSnowCover, Biome biome, boolean endlessSnow) {
        boolean snowy = endlessSnow || hasSnowCover || LodChunk.isSnowyBiome(biome);
        if (snowy) return MAT_SNOW;
        if (blockId > 0 && blockId < Blocks.blocksList.length) {
            Block<?> blk = Blocks.blocksList[blockId];
            if (blk != null) {
                if (blk == Blocks.BLOCK_SNOW || blk == Blocks.LAYER_SNOW) return MAT_SNOW;
                if (blk == Blocks.DIRT_SCORCHED || blk == Blocks.DIRT_SCORCHED_RICH || blk == Blocks.MUD_BAKED) return MAT_SCORCHED;
                if (blk == Blocks.SAND || blk == Blocks.SANDSTONE || blk == Blocks.BRIMSAND) return MAT_SAND;
                if (blk == Blocks.STONE || blk == Blocks.BASALT || blk == Blocks.LIMESTONE
                        || blk == Blocks.GRANITE || blk == Blocks.SLATE || blk == Blocks.GRAVEL
                        || blk == Blocks.COBBLE_STONE || blk == Blocks.PERMAFROST) {
                    return MAT_STONE;
                }
                if (blk == Blocks.GRASS || blk == Blocks.GRASS_RETRO || blk == Blocks.GRASS_SCORCHED) {
                    return MAT_GRASS;
                }
            }
        }
        // Fallback strictly to natural biome surface material (immune to lakes or man-made blocks!)
        return classifyBiomeSurfaceMaterial(biome, false);
    }

    /**
     * Unified single-point horizon terrain sampler for BOTH Low-Poly Triangles and Multiplane Cutout Rings.
     * - Returns explicit BTA surface material (GRASS / SNOW / SAND / STONE / SCORCHED) instead of RGB heuristics.
     * - ALWAYS computes pure BTA biome grass tint via LodColorResolver.getGrassColor(temp, hum), completely
     *   ignoring chunk water/lake or man-made structure colors!
     */
    public void sampleHorizonPoint(int wx, int wz, HorizonPointSample out) {
        if (world == null) {
            out.height = LodManager.getInstance().seaLevel;
            out.grassRgb = LodColorResolver.COLOR_GRASS;
            out.material = MAT_GRASS;
            out.isWater = true;
            out.biome = null;
            return;
        }
        int cx = wx >> 4;
        int cz = wz >> 4;
        long key = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        LodManager manager = LodManager.getInstance();
        int seaLevel = manager.seaLevel;
        LodChunk chunk = manager.getChunk(key);
        if (chunk != null) {
            int idx = ((wz & 15) << 4) | (wx & 15);
            // Always resolve true ground terrain height (skipping tree logs/leaves) so high-density
            // Low-Poly and Multiplane terrain never spikes over forested chunks!
            int[] groundBidArr = TMP_GROUND_BID.get();
            int baseH = chunk.getTerrainGroundY(idx, groundBidArr);
            boolean water = chunk.isWater[idx];
            // Only treat sea-level ocean as water; elevated mountain lakes/ponds stay continuous terrain
            // tinted with pure BTA biome grass so lakes NEVER punch holes or dye hillsides bright blue!
            if (water && baseH <= seaLevel + 0.5f) {
                out.height = baseH;
                out.grassRgb = LodColorResolver.COLOR_GRASS;
                out.material = MAT_GRASS;
                out.isWater = true;
                out.biome = null;
                return;
            }
            WorldType wt = world.getWorldType();
            boolean endlessSnow = wt != null && wt.hasTag(WorldTypeTags.ENDLESS_SNOW);
            Biome biome = null;
            double temp = 0.5;
            double hum = 0.5;
            BiomeProvider bp = world.getBiomeProvider();
            if (bp != null) {
                try {
                    temp = bp.getTemperatures(TMP_TEMP.get(), wx, wz, 1, 1)[0];
                    hum = bp.getHumidities(TMP_HUM.get(), wx, wz, 1, 1)[0];
                    if (Double.isNaN(temp) || Double.isInfinite(temp)) temp = 0.5;
                    if (Double.isNaN(hum) || Double.isInfinite(hum)) hum = 0.5;
                    biome = bp.getBiome(wx, Math.max(seaLevel, baseH), wz);
                } catch (Throwable ignored) {}
            }
            short surfBlockId = water ? 0 : (short) groundBidArr[0];
            out.height = (float) baseH;
            out.isWater = false;
            out.material = classifyBlockMaterial(surfBlockId, chunk.hasSnowCover[idx], biome, endlessSnow);
            out.grassRgb = LodColorResolver.getInstance().getGrassColor(world, wx, Math.max(seaLevel, baseH), wz, temp, hum);
            out.biome = biome;
            return;
        }

        ProceduralLodGenerator proceduralGen = manager.getProceduralGenerator();
        if (proceduralGen != null) {
            proceduralGen.samplePointForHorizon(wx, wz, out);
            return;
        }
        out.height = seaLevel;
        out.grassRgb = LodColorResolver.COLOR_GRASS;
        out.material = MAT_GRASS;
        out.isWater = true;
        out.biome = null;
    }

    public static boolean isForestBiome(Biome biome) {
        if (biome == null) return false;
        return biome == Biomes.OVERWORLD_FOREST
                || biome == Biomes.OVERWORLD_RAINFOREST
                || biome == Biomes.OVERWORLD_SEASONAL_FOREST
                || biome == Biomes.OVERWORLD_TAIGA
                || biome == Biomes.OVERWORLD_BOREAL_FOREST
                || biome == Biomes.OVERWORLD_BIRCH_FOREST
                || biome == Biomes.OVERWORLD_SWAMPLAND
                || biome == Biomes.OVERWORLD_SWAMPLAND_MUDDY
                || biome == Biomes.OVERWORLD_LEGACY_FOREST
                || biome == Biomes.OVERWORLD_LEGACY_TAIGA
                || biome == Biomes.OVERWORLD_LEGACY_RAINFOREST
                || biome == Biomes.OVERWORLD_LEGACY_SEASONAL_FOREST;
    }
}
