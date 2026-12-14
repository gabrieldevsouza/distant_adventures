package turniplabs.distantadventures.lod.procedural;

import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.world.World;
import net.minecraft.core.world.biome.Biome;
import net.minecraft.core.world.biome.Biomes;
import net.minecraft.core.world.biome.provider.BiomeProvider;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.LodChunk;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.color.LodColorResolver;
import turniplabs.distantadventures.lod.stylized.FastSimplexNoise;

import java.util.Arrays;

/**
 * Authentic BTA 8.0.1 multi-species, multi-variant 3D procedural tree synthesizer for distant voxel LODs.
 *
 * <p>Clean-room BTA-specific procedural vegetation pass operating on synthesized {@link LodChunk}s
 * with zero-allocation per-thread scratch buffers and 4-block cross-chunk halo scanning so tree
 * canopies straddling chunk boundaries never clip.</p>
 *
 * <h3>Placement Accuracy (verified against BTA 8.0.1 Biomes &amp; ChunkDecoratorOverworld)</h3>
 * <ul>
 *   <li>{@code OVERWORLD_BOREAL_FOREST} &amp; {@code OVERWORLD_MEADOW}: Bushy Pine ONLY (Meadow at sparse 0.1/chunk)</li>
 *   <li>{@code OVERWORLD_TAIGA} / {@code LEGACY_TAIGA}: Tall Pine (33%) + Bushy Pine (67%)</li>
 *   <li>{@code OVERWORLD_FOREST} / {@code LEGACY_FOREST}: Oak, Fancy Big Oak, Birch, Mossy Oak</li>
 *   <li>{@code OVERWORLD_BIRCH_FOREST}: Tall-trunk Birch (90%) + Tall Oval Birch (10%)</li>
 *   <li>{@code OVERWORLD_SEASONAL_FOREST}: Cherry &amp; Fancy Cherry (33%, flowering blossoms) + Oak &amp; Fancy Oak (67%)</li>
 *   <li>{@code OVERWORLD_RAINFOREST}: Emergent Giant Rainforest, Fancy Rainforest, Big Palm, Shrub, Cacao, Tall Oak</li>
 *   <li>{@code OVERWORLD_SWAMPLAND} / {@code SWAMPLAND_MUDDY}: Swamp Mossy Oak (dense in Swampland, sparse in Muddy)</li>
 *   <li>{@code OVERWORLD_CAATINGA}: Thorn Tree (67%) + Thorn Shrub (33%), spawning on grass, dirt, and {@code Blocks.MUD_BAKED}</li>
 *   <li>{@code OVERWORLD_SHRUBLAND}: Sparse low Shrubs ({@code noiseOffset - 2})</li>
 *   <li>{@code OVERWORLD_OUTBACK_GRASSY}: Moderate Eucalyptus; {@code OVERWORLD_OUTBACK} &amp; {@code OVERWORLD_PLAINS}: Rare lone Eucalyptus (0.1/chunk)</li>
 *   <li>{@code OVERWORLD_GRASSLANDS} &amp; {@code OVERWORLD_CAATINGA_PLAINS}: Rare lone Oak / Fancy Oak (0.1/chunk)</li>
 *   <li>{@code OVERWORLD_DESERT}: Oasis/Coastal Palms ONLY near water (matching {@code WorldFeatureTreePalm.waterNearby})</li>
 *   <li>{@code OVERWORLD_TUNDRA}, {@code OVERWORLD_GLACIER}, {@code OVERWORLD_HELL}, {@code OVERWORLD_LEGACY_DESERT}: Treeless</li>
 * </ul>
 *
 * <p>Each of the 11 tree species implements 3–4 distinct procedural 3D sub-models (34 total silhouettes)
 * selected deterministically per 6×6 tree cell.</p>
 */
public final class ProceduralTreeSynthesizer {
    private static final int CELL_SIZE = 6;
    private static final int HALO = 4;
    private static final int MAX_DY = 32; // Up to 31 blocks above groundY

    // Tree species archetypes (each dispatches across 3-4 distinct sub-models!)
    private static final int MODEL_STANDARD = 0;
    private static final int MODEL_TALL_BIRCH = 1;
    private static final int MODEL_FANCY = 2;
    private static final int MODEL_TAIGA_TALL = 3;
    private static final int MODEL_TAIGA_BUSHY = 4;
    private static final int MODEL_EUCALYPTUS = 5;
    private static final int MODEL_PALM = 6;
    private static final int MODEL_SWAMP = 7;
    private static final int MODEL_THORN = 8;
    private static final int MODEL_SHRUB = 9;
    private static final int MODEL_GIANT_RAINFOREST = 10;

    private static final byte FLAG_LOG = 1;

    private static final class TreeScratch {
        final short[] baseY = new short[256];
        final boolean[] colTouched = new boolean[256];
        final byte[] colMaxDy = new byte[256];
        final short[] voxBlock = new short[256 * MAX_DY];
        final int[] voxColor = new int[256 * MAX_DY];
        final byte[] voxFlags = new byte[256 * MAX_DY];

        long[] tmpSpans = new long[32768];
        int[] tmpColors = new int[32768];
        final int[] newColStart = new int[257];
        final double[] singleTmp = new double[1];
        final double[] singleHum = new double[1];
        final double[] singleVar = new double[1];
        final Biome[] singleBiome = new Biome[1];

        void reset() {
            for (int i = 0; i < 256; i++) {
                if (colTouched[i]) {
                    int base = i << 5;
                    int maxDy = colMaxDy[i] & 0xFF;
                    Arrays.fill(voxBlock, base, base + maxDy + 1, (short) 0);
                    Arrays.fill(voxFlags, base, base + maxDy + 1, (byte) 0);
                    colTouched[i] = false;
                    colMaxDy[i] = 0;
                }
            }
        }

        void ensureSpanCap(int needed) {
            if (needed > tmpSpans.length) {
                int newCap = Math.max(needed, tmpSpans.length * 2);
                tmpSpans = Arrays.copyOf(tmpSpans, newCap);
                tmpColors = Arrays.copyOf(tmpColors, newCap);
            }
        }

        void setVoxel(int lx, int worldY, int lz, int blockId, int rgb, boolean isLog) {
            if (lx < 0 || lx >= 16 || lz < 0 || lz >= 16 || blockId <= 0 || worldY > 254) return;
            int colIdx = (lz << 4) | lx;
            int dy = worldY - (baseY[colIdx] & 0xFFFF);
            if (dy < 0 || dy >= MAX_DY) return;

            int vIdx = (colIdx << 5) | dy;
            short existing = voxBlock[vIdx];
            if (existing != 0) {
                boolean existingLog = (voxFlags[vIdx] & FLAG_LOG) != 0;
                if (existingLog && !isLog) return;
                if (!existingLog && !isLog) return; // Deterministic canonical world order
            }

            voxBlock[vIdx] = (short) blockId;
            voxColor[vIdx] = rgb;
            voxFlags[vIdx] = isLog ? FLAG_LOG : 0;
            if (!colTouched[colIdx]) {
                colTouched[colIdx] = true;
                colMaxDy[colIdx] = (byte) dy;
            } else if (dy > (colMaxDy[colIdx] & 0xFF)) {
                colMaxDy[colIdx] = (byte) dy;
            }
        }
    }

    private static final ThreadLocal<TreeScratch> SCRATCH = ThreadLocal.withInitial(TreeScratch::new);

    private static final class BlockIds {
        final int logOak, logPine, logBirch, logCherry, logEucalyptus, logOakMossy, logThorn, logPalm;
        final int leavesOak, leavesOakRetro, leavesPine, leavesBirch, leavesCherry, leavesCherryFlowering;
        final int leavesEucalyptus, leavesShrub, leavesCacao, leavesThorn, leavesPalm;
        final int grass, grassRetro, grassScorched, dirt, dirtScorched, dirtScorchedRich, mud, mudBaked, sand;

        BlockIds() {
            logOak = idOf(Blocks.LOG_OAK, 0);
            logPine = idOf(Blocks.LOG_PINE, logOak);
            logBirch = idOf(Blocks.LOG_BIRCH, logOak);
            logCherry = idOf(Blocks.LOG_CHERRY, logOak);
            logEucalyptus = idOf(Blocks.LOG_EUCALYPTUS, logBirch);
            logOakMossy = idOf(Blocks.LOG_OAK_MOSSY, logOak);
            logThorn = idOf(Blocks.LOG_THORN, logOak);
            logPalm = idOf(Blocks.LOG_PALM, logOak);

            leavesOak = idOf(Blocks.LEAVES_OAK, 0);
            leavesOakRetro = idOf(Blocks.LEAVES_OAK_RETRO, leavesOak);
            leavesPine = idOf(Blocks.LEAVES_PINE, leavesOak);
            leavesBirch = idOf(Blocks.LEAVES_BIRCH, leavesOak);
            leavesCherry = idOf(Blocks.LEAVES_CHERRY, leavesOak);
            leavesCherryFlowering = idOf(Blocks.LEAVES_CHERRY_FLOWERING, leavesCherry);
            leavesEucalyptus = idOf(Blocks.LEAVES_EUCALYPTUS, leavesOak);
            leavesShrub = idOf(Blocks.LEAVES_SHRUB, leavesOak);
            leavesCacao = idOf(Blocks.LEAVES_CACAO, leavesOak);
            leavesThorn = idOf(Blocks.LEAVES_THORN, leavesOak);
            leavesPalm = idOf(Blocks.LEAVES_PALM, leavesOak);

            grass = idOf(Blocks.GRASS, -1);
            grassRetro = idOf(Blocks.GRASS_RETRO, -1);
            grassScorched = idOf(Blocks.GRASS_SCORCHED, -1);
            dirt = idOf(Blocks.DIRT, -1);
            dirtScorched = idOf(Blocks.DIRT_SCORCHED, -1);
            dirtScorchedRich = idOf(Blocks.DIRT_SCORCHED_RICH, -1);
            mud = idOf(Blocks.MUD, -1);
            mudBaked = idOf(Blocks.MUD_BAKED, -1);
            sand = idOf(Blocks.SAND, -1);
        }

        boolean isValidSoil(int bid, boolean allowSand) {
            if (bid <= 0) return false;
            if (bid == grass || bid == grassRetro || bid == grassScorched
                    || bid == dirt || bid == dirtScorched || bid == dirtScorchedRich
                    || bid == mud || bid == mudBaked) {
                return true;
            }
            return allowSand && bid == sand;
        }

        private static int idOf(Block<?> b, int fallback) {
            return (b != null) ? b.id() : fallback;
        }
    }

    private static volatile BlockIds cachedIds = null;

    private static BlockIds getIds() {
        BlockIds ids = cachedIds;
        if (ids == null) {
            ids = new BlockIds();
            if (ids.leavesOak > 0 && ids.logOak > 0) {
                cachedIds = ids;
            }
        }
        return ids;
    }

    private ProceduralTreeSynthesizer() {}

    /**
     * Synthesizes authentic BTA multi-species, multi-variant 3D trees into a procedural LodChunk.
     */
    public static void synthesize(LodChunk chunk, World world) {
        if (chunk == null || chunk.isRealData || world == null || world.getBiomeProvider() == null) return;
        DistantAdventuresConfig config = DistantAdventuresConfig.getInstance();
        if (!config.treeLodsEnabled || config.treeLodDensity <= 0.001f) return;

        BlockIds ids = getIds();
        if (ids.leavesOak <= 0 || ids.logOak <= 0) return;

        int seaLevel = (world.getWorldType() != null) ? world.getWorldType().getOceanY() : LodManager.getInstance().seaLevel;
        int worldXBase = chunk.cx << 4;
        int worldZBase = chunk.cz << 4;
        long worldSeed = world.getRandomSeed();
        BiomeProvider bp = world.getBiomeProvider();
        LodColorResolver colorResolver = LodColorResolver.getInstance();
        LodManager manager = LodManager.getInstance();

        float densityScale = Math.max(0.0f, Math.min(2.5f, config.treeLodDensity / 0.40f));

        TreeScratch scratch = SCRATCH.get();
        scratch.reset();

        boolean anyLand = false;
        boolean chunkHasWater = false;
        for (int i = 0; i < 256; i++) {
            int h = chunk.heights[i];
            scratch.baseY[i] = (short) (h + 1);
            if (chunk.isWater[i]) {
                chunkHasWater = true;
            } else if (h >= seaLevel) {
                anyLand = true;
            }
        }
        if (!anyLand) return;

        int minCellX = Math.floorDiv(worldXBase - HALO, CELL_SIZE);
        int maxCellX = Math.floorDiv(worldXBase + 15 + HALO, CELL_SIZE);
        int minCellZ = Math.floorDiv(worldZBase - HALO, CELL_SIZE);
        int maxCellZ = Math.floorDiv(worldZBase + 15 + HALO, CELL_SIZE);

        boolean anyTreePlaced = false;

        for (int cz = minCellZ; cz <= maxCellZ; cz++) {
            for (int cx = minCellX; cx <= maxCellX; cx++) {
                long h1 = hashCell(cx, cz, worldSeed);
                int offX = (int) Math.floorMod(h1, CELL_SIZE);
                int offZ = (int) Math.floorMod(h1 >>> 8, CELL_SIZE);
                int tx = cx * CELL_SIZE + offX;
                int tz = cz * CELL_SIZE + offZ;

                int lx = tx - worldXBase;
                int lz = tz - worldZBase;
                if (lx < -HALO || lx > 15 + HALO || lz < -HALO || lz > 15 + HALO) continue;

                // Resolve ground elevation, soil, and steep-cliff guard at trunk (tx, tz)
                int groundY;
                int soilBid;
                if (lx >= 0 && lx < 16 && lz >= 0 && lz < 16) {
                    int idx = (lz << 4) | lx;
                    if (chunk.isWater[idx]) continue;
                    groundY = chunk.heights[idx];
                    if (groundY < seaLevel || groundY > 234) continue;
                    soilBid = chunk.blockIds[idx] & 0x3FFF;
                } else {
                    int ncx = tx >> 4;
                    int ncz = tz >> 4;
                    long nKey = (((long) ncx) << 32) | (ncz & 0xFFFFFFFFL);
                    LodChunk neighbor = manager.getChunk(nKey);
                    if (neighbor != null) {
                        int nIdx = ((tz & 15) << 4) | (tx & 15);
                        if (neighbor.isWater[nIdx]) continue;
                        groundY = neighbor.heights[nIdx];
                        if (groundY < seaLevel || groundY > 234) continue;
                        soilBid = neighbor.blockIds[nIdx] & 0x3FFF;
                    } else {
                        int ex = Math.max(0, Math.min(15, lx));
                        int ez = Math.max(0, Math.min(15, lz));
                        int eIdx = (ez << 4) | ex;
                        if (chunk.isWater[eIdx]) continue;
                        groundY = chunk.heights[eIdx];
                        if (groundY < seaLevel || groundY > 234) continue;
                        soilBid = chunk.blockIds[eIdx] & 0x3FFF;
                        int ix = (ex == 0) ? 1 : (ex == 15 ? 14 : ex);
                        int iz = (ez == 0) ? 1 : (ez == 15 ? 14 : ez);
                        int iIdx = (iz << 4) | ix;
                        if (!chunk.isWater[iIdx] && Math.abs(groundY - chunk.heights[iIdx]) > 3) {
                            continue;
                        }
                    }
                }

                // Fast early soil check BEFORE expensive BiomeProvider query!
                // Skips 100% of stone cliffs, gravel, ice, clay, snow blocks, and non-soil surfaces.
                if (!ids.isValidSoil(soilBid, true)) continue;

                Biome biome;
                double temp = 0.5, hum = 0.5;
                try {
                    temp = bp.getTemperatures(scratch.singleTmp, tx, tz, 1, 1)[0];
                    hum = bp.getHumidities(scratch.singleHum, tx, tz, 1, 1)[0];
                    bp.getVarieties(scratch.singleVar, tx, tz, 1, 1);
                    biome = bp.getBiomes(scratch.singleBiome, scratch.singleTmp, scratch.singleHum, scratch.singleVar, tx, groundY, tz, 1, 1, 1)[0];
                } catch (Throwable t) {
                    continue;
                }
                if (biome == null) continue;

                float baseProb = getBiomeSpawnProbability(biome);
                if (baseProb <= 0.0f) continue;

                // Desert Palms strictly require nearby oasis/coastline water (matching WorldFeatureTreePalm.waterNearby!)
                if (biome == Biomes.OVERWORLD_DESERT) {
                    if (!chunkHasWater || groundY > seaLevel + 6 || !hasWaterWithinRadius(chunk, lx, lz, 5)) {
                        continue;
                    }
                }

                // Organic glade & thicket density modulation (mirrors ChunkDecoratorOverworld's treeDensityNoise!)
                float groveMod = 1.0f;
                if (baseProb >= 0.12f) {
                    double n = FastSimplexNoise.noise2D(
                            (tx + (worldSeed & 0xFFFFL)) * 0.016,
                            (tz + ((worldSeed >> 16) & 0xFFFFL)) * 0.016
                    );
                    groveMod = (float) Math.max(0.45, Math.min(1.45, 1.0 + n * 0.45));
                }

                float spawnProb = Math.min(0.92f, baseProb * groveMod * densityScale);
                float spawnRoll = ((int) ((h1 >>> 16) & 0xFFFFL)) / 65536.0f;
                if (spawnRoll >= spawnProb) continue;

                long h2 = mix64(h1 ^ 0x9E3779B97F4A7C15L);
                int variantRoll = (int) Math.floorMod(h2, 1000L);

                int model;
                int logBid;
                int leafBid;
                int altLeafBid = 0;
                String leafColorKey;
                String altLeafColorKey = null;
                String logColorKey;
                int minHeightOverride = 0;
                boolean allowSandSoil = false;
                boolean forceBigPalm = false;

                if (biome == Biomes.OVERWORLD_RAINFOREST) {
                    if (variantRoll < 220) {
                        model = MODEL_GIANT_RAINFOREST;
                        boolean mossy = (variantRoll < 75);
                        logBid = mossy ? ids.logOakMossy : ids.logOak;
                        logColorKey = mossy ? "mossy" : "oak";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                    } else if (variantRoll < 320) {
                        model = MODEL_PALM;
                        logBid = ids.logPalm;
                        logColorKey = "palm";
                        leafBid = ids.leavesPalm;
                        leafColorKey = "palm";
                        allowSandSoil = true;
                        forceBigPalm = true; // BiomeRainforest passes big=true to WorldFeatureTreePalm!
                    } else if (variantRoll < 490) {
                        model = MODEL_SHRUB;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesShrub;
                        leafColorKey = "shrub";
                    } else if (variantRoll < 590) {
                        model = MODEL_STANDARD;
                        logBid = ids.logOakMossy;
                        logColorKey = "mossy";
                        leafBid = ids.leavesCacao;
                        leafColorKey = "cacao";
                        minHeightOverride = 4;
                    } else {
                        model = MODEL_STANDARD;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                        minHeightOverride = 6;
                    }
                } else if (biome == Biomes.OVERWORLD_LEGACY_RAINFOREST) {
                    // BiomeRainforestLegacy: 33% Fancy Oak + 67% Standard Oak
                    model = (variantRoll < 333) ? MODEL_FANCY : MODEL_STANDARD;
                    logBid = ids.logOak;
                    logColorKey = "oak";
                    leafBid = ids.leavesOak;
                    leafColorKey = "oak";
                    minHeightOverride = 4;
                } else if (biome == Biomes.OVERWORLD_FOREST || biome == Biomes.OVERWORLD_LEGACY_FOREST) {
                    if (variantRoll < 200) {
                        model = MODEL_STANDARD;
                        logBid = ids.logBirch;
                        logColorKey = "birch";
                        leafBid = ids.leavesBirch;
                        leafColorKey = "birch";
                        minHeightOverride = 5;
                    } else if (variantRoll < 466) {
                        model = MODEL_FANCY;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                    } else if (biome == Biomes.OVERWORLD_FOREST && variantRoll < 506) {
                        model = MODEL_STANDARD;
                        logBid = ids.logOakMossy;
                        logColorKey = "mossy";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                        minHeightOverride = 4;
                    } else {
                        model = MODEL_STANDARD;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                        minHeightOverride = 4;
                    }
                } else if (biome == Biomes.OVERWORLD_BIRCH_FOREST) {
                    logBid = ids.logBirch;
                    logColorKey = "birch";
                    leafBid = ids.leavesBirch;
                    leafColorKey = "birch";
                    if (variantRoll < 120) {
                        model = MODEL_TALL_BIRCH;
                    } else {
                        model = MODEL_STANDARD;
                        minHeightOverride = 7; // BiomeBirchForest uses heightMod = 8
                    }
                } else if (biome == Biomes.OVERWORLD_TAIGA || biome == Biomes.OVERWORLD_LEGACY_TAIGA) {
                    logBid = ids.logPine;
                    logColorKey = "pine";
                    leafBid = ids.leavesPine;
                    leafColorKey = "pine";
                    model = (variantRoll < 333) ? MODEL_TAIGA_TALL : MODEL_TAIGA_BUSHY;
                } else if (biome == Biomes.OVERWORLD_BOREAL_FOREST || biome == Biomes.OVERWORLD_MEADOW) {
                    // EXACT BTA: Biomes.OVERWORLD_MEADOW is instantiated as new BiomeBorealForest(...) -> Bushy Pine ONLY!
                    logBid = ids.logPine;
                    logColorKey = "pine";
                    leafBid = ids.leavesPine;
                    leafColorKey = "pine";
                    model = MODEL_TAIGA_BUSHY;
                } else if (biome == Biomes.OVERWORLD_SEASONAL_FOREST) {
                    if (variantRoll < 333) {
                        model = (variantRoll < 111) ? MODEL_FANCY : MODEL_STANDARD;
                        logBid = ids.logCherry;
                        logColorKey = "cherry";
                        leafBid = ids.leavesCherry;
                        leafColorKey = "cherry";
                        altLeafBid = ids.leavesCherryFlowering;
                        altLeafColorKey = "cherry_flowering";
                        minHeightOverride = 4;
                    } else if (variantRoll < 666) {
                        model = MODEL_FANCY;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                    } else {
                        model = MODEL_STANDARD;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                        minHeightOverride = 4;
                    }
                } else if (biome == Biomes.OVERWORLD_SWAMPLAND || biome == Biomes.OVERWORLD_SWAMPLAND_MUDDY) {
                    model = MODEL_SWAMP;
                    logBid = ids.logOakMossy;
                    logColorKey = "mossy";
                    leafBid = ids.leavesOak;
                    leafColorKey = "oak";
                } else if (biome == Biomes.OVERWORLD_SHRUBLAND) {
                    model = MODEL_SHRUB;
                    logBid = ids.logOak;
                    logColorKey = "oak";
                    leafBid = ids.leavesShrub;
                    leafColorKey = "shrub";
                } else if (biome == Biomes.OVERWORLD_CAATINGA) {
                    // BiomeCaatinga (BTA 8.0.1): Thorn Shrub (LEAVES_THORN + LOG_OAK) & Spooner Thorn Tree (LOG_THORN + LEAVES_THORN) on MUD_BAKED
                    if (variantRoll < 520) {
                        model = MODEL_SHRUB;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesThorn;
                        leafColorKey = "thorn";
                    } else {
                        model = MODEL_THORN;
                        logBid = ids.logThorn;
                        logColorKey = "thorn";
                        leafBid = ids.leavesThorn;
                        leafColorKey = "thorn";
                    }
                } else if (biome == Biomes.OVERWORLD_CAATINGA_PLAINS) {
                    model = MODEL_THORN;
                    logBid = ids.logThorn;
                    logColorKey = "thorn";
                    leafBid = ids.leavesThorn;
                    leafColorKey = "thorn";
                } else if (biome == Biomes.OVERWORLD_OUTBACK
                        || biome == Biomes.OVERWORLD_OUTBACK_GRASSY
                        || biome == Biomes.OVERWORLD_PLAINS) {
                    // EXACT BTA: ONLY Outback, Outback Grassy, and Plains instantiate BiomeOutback/BiomePlains (Eucalyptus)!
                    model = MODEL_EUCALYPTUS;
                    logBid = ids.logEucalyptus;
                    logColorKey = "eucalyptus";
                    leafBid = ids.leavesEucalyptus;
                    leafColorKey = "eucalyptus";
                } else if (biome == Biomes.OVERWORLD_DESERT) {
                    model = MODEL_PALM;
                    logBid = ids.logPalm;
                    logColorKey = "palm";
                    leafBid = ids.leavesPalm;
                    leafColorKey = "palm";
                    allowSandSoil = true;
                    forceBigPalm = (variantRoll < 100); // BiomeDesert: nextInt(10) == 0 -> 10% big palm!
                } else if (biome == Biomes.OVERWORLD_RETRO) {
                    model = (variantRoll < 100) ? MODEL_FANCY : MODEL_STANDARD;
                    logBid = ids.logOak;
                    logColorKey = "oak";
                    leafBid = ids.leavesOakRetro;
                    leafColorKey = "retro";
                    minHeightOverride = 4;
                } else if (biome == Biomes.OVERWORLD_GRASSLANDS
                        || biome == Biomes.OVERWORLD_LEGACY_SEASONAL_FOREST
                        || biome == Biomes.OVERWORLD_LEGACY_SHRUBLAND
                        || biome == Biomes.OVERWORLD_LEGACY_SWAMPLAND
                        || biome == Biomes.OVERWORLD_LEGACY_SAVANNA
                        || biome == Biomes.OVERWORLD_LEGACY_PLAINS) {
                    // EXACT BTA: Base Biome.getTreeFeature() = 10% Fancy Oak + 90% Standard Oak (ZERO Eucalyptus!)
                    model = (variantRoll < 100) ? MODEL_FANCY : MODEL_STANDARD;
                    logBid = ids.logOak;
                    logColorKey = "oak";
                    leafBid = ids.leavesOak;
                    leafColorKey = "oak";
                    minHeightOverride = 4;
                } else {
                    // Custom / modded biome fallback
                    String bn = (biome.translationKey != null) ? biome.translationKey.toLowerCase() : "";
                    if (bn.contains("pine") || bn.contains("taiga") || bn.contains("boreal")) {
                        model = MODEL_TAIGA_BUSHY;
                        logBid = ids.logPine;
                        logColorKey = "pine";
                        leafBid = ids.leavesPine;
                        leafColorKey = "pine";
                    } else if (bn.contains("cherry")) {
                        model = MODEL_STANDARD;
                        logBid = ids.logCherry;
                        logColorKey = "cherry";
                        leafBid = ids.leavesCherry;
                        leafColorKey = "cherry";
                        altLeafBid = ids.leavesCherryFlowering;
                        altLeafColorKey = "cherry_flowering";
                        minHeightOverride = 4;
                    } else if (bn.contains("birch")) {
                        model = MODEL_STANDARD;
                        logBid = ids.logBirch;
                        logColorKey = "birch";
                        leafBid = ids.leavesBirch;
                        leafColorKey = "birch";
                        minHeightOverride = 5;
                    } else {
                        model = (variantRoll < 100) ? MODEL_FANCY : MODEL_STANDARD;
                        logBid = ids.logOak;
                        logColorKey = "oak";
                        leafBid = ids.leavesOak;
                        leafColorKey = "oak";
                        minHeightOverride = 4;
                    }
                }

                if (!ids.isValidSoil(soilBid, allowSandSoil)) continue;

                int leafCol = colorResolver.getTreeFoliageColor(leafColorKey, temp, hum);
                int altLeafCol = (altLeafBid > 0 && altLeafColorKey != null)
                        ? colorResolver.getTreeFoliageColor(altLeafColorKey, temp, hum)
                        : leafCol;
                int logCol = colorResolver.getTreeLogColor(logColorKey);

                long shapeSeed = mix64(h2 ^ 0xD1B54A32D192ED03L);
                switch (model) {
                    case MODEL_STANDARD:
                        stampStandardTree(scratch, lx, groundY + 1, lz, minHeightOverride, logBid, logCol, leafBid, leafCol, altLeafBid, altLeafCol, shapeSeed);
                        break;
                    case MODEL_TALL_BIRCH:
                        stampTallBirchTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_FANCY:
                        stampFancyTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, altLeafBid, altLeafCol, shapeSeed);
                        break;
                    case MODEL_TAIGA_TALL:
                        stampTaigaTallTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_TAIGA_BUSHY:
                        stampTaigaBushyTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_EUCALYPTUS:
                        stampEucalyptusTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_PALM:
                        stampPalmTree(scratch, lx, groundY + 1, lz, forceBigPalm, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_SWAMP:
                        stampSwampTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_THORN:
                        stampThornTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_SHRUB:
                        stampShrub(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    case MODEL_GIANT_RAINFOREST:
                        stampGiantRainforestTree(scratch, lx, groundY + 1, lz, logBid, logCol, leafBid, leafCol, shapeSeed);
                        break;
                    default:
                        break;
                }
                anyTreePlaced = true;
            }
        }

        if (!anyTreePlaced) return;

        // Pack 3D voxel tree columns into LodChunk's top-to-bottom RLE spans with compact 2-tier canopy lighting
        int totalSpans = 0;
        int maxH = chunk.maxHeight;

        for (int colIdx = 0; colIdx < 256; colIdx++) {
            scratch.newColStart[colIdx] = totalSpans;
            int oldStart = chunk.colStart[colIdx];
            int oldEnd = chunk.colStart[colIdx + 1];

            if (!scratch.colTouched[colIdx]) {
                int count = oldEnd - oldStart;
                scratch.ensureSpanCap(totalSpans + count + 4);
                System.arraycopy(chunk.spans, oldStart, scratch.tmpSpans, totalSpans, count);
                System.arraycopy(chunk.spanColors, oldStart, scratch.tmpColors, totalSpans, count);
                totalSpans += count;
                continue;
            }

            int base = colIdx << 5;
            int colBaseY = scratch.baseY[colIdx] & 0xFFFF;
            int maxDy = scratch.colMaxDy[colIdx] & 0xFF;

            int topWorldY = colBaseY + maxDy;
            if (topWorldY > maxH) maxH = topWorldY;

            int curSky = 15;
            boolean hasRun = false;
            int runBlockId = 0;
            int runColor = 0;
            int runRenderType = LodChunk.RENDER_AIR;
            int runSky = 15;
            int runMaxY = 0;
            int runMinY = 0;

            for (int dy = maxDy; dy >= 0; dy--) {
                int vIdx = base | dy;
                int bid = scratch.voxBlock[vIdx] & 0x3FFF;
                int wy = colBaseY + dy;

                int rType;
                int col;
                int voxelSky = curSky;

                if (bid > 0) {
                    boolean isLog = (scratch.voxFlags[vIdx] & FLAG_LOG) != 0;
                    rType = isLog ? LodChunk.RENDER_OPAQUE : LodChunk.RENDER_CUTOUT;
                    col = scratch.voxColor[vIdx];
                    curSky = Math.max(isLog ? 7 : 8, curSky - (isLog ? 2 : 1));
                } else {
                    rType = LodChunk.RENDER_AIR;
                    col = 0;
                }

                // Compact 2-tier canopy shading (15 sunlit crown top, 10 shaded interior/underneath)
                int skyOut = (voxelSky >= 14) ? 15 : 10;

                if (hasRun && runBlockId == bid && runRenderType == rType && runColor == col && runSky == skyOut) {
                    runMinY = wy;
                } else {
                    if (hasRun) {
                        scratch.ensureSpanCap(totalSpans + 2);
                        scratch.tmpSpans[totalSpans] = LodChunk.encodeSpan(runBlockId, 0, runMinY, runMaxY, runSky, 0, 0, runRenderType);
                        scratch.tmpColors[totalSpans] = runColor;
                        totalSpans++;
                    }
                    hasRun = true;
                    runBlockId = bid;
                    runColor = col;
                    runRenderType = rType;
                    runSky = skyOut;
                    runMaxY = wy;
                    runMinY = wy;
                }
            }

            if (hasRun) {
                scratch.ensureSpanCap(totalSpans + 2);
                scratch.tmpSpans[totalSpans] = LodChunk.encodeSpan(runBlockId, 0, runMinY, runMaxY, runSky, 0, 0, runRenderType);
                scratch.tmpColors[totalSpans] = runColor;
                totalSpans++;
            }

            int groundSkyLimit = Math.max(9, Math.min(12, curSky));
            int oldCount = oldEnd - oldStart;
            scratch.ensureSpanCap(totalSpans + oldCount + 2);
            for (int s = oldStart; s < oldEnd; s++) {
                long sp = chunk.spans[s];
                if (s == oldStart) {
                    int oldSky = LodChunk.getSkyLight(sp);
                    if (oldSky > groundSkyLimit) {
                        sp = LodChunk.withSkyLight(sp, groundSkyLimit);
                    }
                }
                scratch.tmpSpans[totalSpans] = sp;
                scratch.tmpColors[totalSpans] = chunk.spanColors[s];
                totalSpans++;
            }
        }

        scratch.newColStart[256] = totalSpans;
        System.arraycopy(scratch.newColStart, 0, chunk.colStart, 0, 257);
        chunk.spans = Arrays.copyOf(scratch.tmpSpans, totalSpans);
        chunk.spanColors = Arrays.copyOf(scratch.tmpColors, totalSpans);
        chunk.maxHeight = maxH;
    }

    private static boolean hasWaterWithinRadius(LodChunk chunk, int lx, int lz, int radius) {
        int x0 = Math.max(0, lx - radius);
        int x1 = Math.min(15, lx + radius);
        int z0 = Math.max(0, lz - radius);
        int z1 = Math.min(15, lz + radius);
        for (int z = z0; z <= z1; z++) {
            int row = z << 4;
            for (int x = x0; x <= x1; x++) {
                if (chunk.isWater[row | x]) return true;
            }
        }
        return false;
    }

    // =========================================================================
    // MULTI-VARIANT 3D VOXEL TREE MODELS (34 SILHOUETTES ACROSS 11 SPECIES)
    // =========================================================================

    private static int pickLeafId(int leafBid, int altLeafBid, int x, int y, int z, long seed) {
        if (altLeafBid <= 0) return leafBid;
        long h = mix64(seed ^ (x * 73856093L) ^ (y * 19349663L) ^ (z * 83492791L));
        return ((h & 3L) == 0L) ? altLeafBid : leafBid; // ~25% flowering cherry blossoms
    }

    private static void placeLeaf(TreeScratch s, int lx, int y, int lz,
                                  int leafBid, int leafCol, int altLeafBid, int altLeafCol, long seed) {
        int bid = pickLeafId(leafBid, altLeafBid, lx, y, lz, seed);
        int col = (bid == altLeafBid && altLeafBid > 0) ? altLeafCol : leafCol;
        s.setVoxel(lx, y, lz, bid, col, false);
    }

    /**
     * 1. Standard Oak / Birch / Cherry / Cacao (3 variants):
     *   - Variant 0: Classic BTA balloon canopy (5x5x2 corner-clipped + 3x3 + '+' cross)
     *   - Variant 1: Tall narrow trunk (+1..2 height) with fuller 3x3 upper dome
     *   - Variant 2: Broad low-crowned spreading canopy with rounded asymmetric top
     */
    private static void stampStandardTree(TreeScratch s, int cx, int y0, int cz, int minH,
                                          int logBid, int logCol, int leafBid, int leafCol,
                                          int altLeafBid, int altLeafCol, long seed) {
        int baseH = (minH > 0) ? minH : 4;
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        int h = baseH + (int) Math.floorMod(seed, 3L) + (sub == 1 ? 1 : 0);
        int topY = y0 + h;

        for (int dy = 0; dy < h; dy++) {
            s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);
        }

        if (sub == 0) {
            // Classic WorldFeatureTree 4-layer crown
            for (int y = topY - 3; y <= topY; y++) {
                int layer = y - topY;
                int rad = (layer <= -2) ? 2 : 1;
                for (int dz = -rad; dz <= rad; dz++) {
                    for (int dx = -rad; dx <= rad; dx++) {
                        if (Math.abs(dx) == rad && Math.abs(dz) == rad) {
                            if (layer == 0) continue;
                            if (bitHash(seed, dx, y, dz) == 0) continue;
                        }
                        placeLeaf(s, cx + dx, y, cz + dz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
                    }
                }
            }
        } else if (sub == 1) {
            // Tall slender dome: 5x5x1 lower skirt + 3x3x2 fuller upper core + cross cap
            for (int dz = -2; dz <= 2; dz++) {
                for (int dx = -2; dx <= 2; dx++) {
                    if (Math.abs(dx) == 2 && Math.abs(dz) == 2) continue;
                    placeLeaf(s, cx + dx, topY - 3, cz + dz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
                }
            }
            for (int y = topY - 2; y <= topY - 1; y++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (y == topY - 1 && Math.abs(dx) == 1 && Math.abs(dz) == 1 && bitHash(seed, dx, y, dz) == 0) continue;
                        placeLeaf(s, cx + dx, y, cz + dz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
                    }
                }
            }
            placeLeaf(s, cx, topY, cz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx + 1, topY, cz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx - 1, topY, cz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx, topY, cz + 1, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx, topY, cz - 1, leafBid, leafCol, altLeafBid, altLeafCol, seed);
        } else {
            // Broad fuller rounded crown (3-layer 5x5 rounded middle + 3x3 cap)
            for (int y = topY - 3; y <= topY - 1; y++) {
                int rad = (y == topY - 1) ? 1 : 2;
                for (int dz = -rad; dz <= rad; dz++) {
                    for (int dx = -rad; dx <= rad; dx++) {
                        if (rad == 2 && Math.abs(dx) == 2 && Math.abs(dz) == 2) {
                            if (y == topY - 3 || bitHash(seed, dx, y, dz) == 0) continue;
                        }
                        placeLeaf(s, cx + dx, y, cz + dz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
                    }
                }
            }
            // Extra cardinal side buds on topY - 2 for organic width
            int ox = ((seed & 4L) != 0L) ? 1 : -1;
            int oz = ((seed & 8L) != 0L) ? 1 : -1;
            placeLeaf(s, cx + ox * 2, topY - 2, cz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx, topY - 2, cz + oz * 2, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx, topY, cz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx + 1, topY, cz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx - 1, topY, cz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx, topY, cz + 1, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            placeLeaf(s, cx, topY, cz - 1, leafBid, leafCol, altLeafBid, altLeafCol, seed);
        }
    }

    /**
     * 2. Tall Birch (WorldFeatureTreeTall — 3 variants):
     *   - Variant 0: Classic elongated 5-layer oval crown (h=10..13)
     *   - Variant 1: Slender double-tuft birch with small lower side collar (h=11..14)
     *   - Variant 2: High-crown forest birch with long bare white trunk + compact broad cap (h=9..12)
     */
    private static void stampTallBirchTree(TreeScratch s, int cx, int y0, int cz,
                                           int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        int h = (sub == 2 ? 9 : 10) + (int) Math.floorMod(seed, 4L);
        int topY = y0 + h;

        for (int dy = 0; dy < h; dy++) {
            s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);
        }

        if (sub == 0) {
            // Elongated 5-layer oval crown
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (Math.abs(dx) == 1 && Math.abs(dz) == 1 && bitHash(seed, dx, topY - 4, dz) == 0) continue;
                    s.setVoxel(cx + dx, topY - 4, cz + dz, leafBid, leafCol, false);
                }
            }
            for (int y = topY - 3; y <= topY - 2; y++) {
                for (int dz = -2; dz <= 2; dz++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        if (Math.abs(dx) == 2 && Math.abs(dz) == 2) continue;
                        s.setVoxel(cx + dx, y, cz + dz, leafBid, leafCol, false);
                    }
                }
            }
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    s.setVoxel(cx + dx, topY - 1, cz + dz, leafBid, leafCol, false);
                }
            }
            stampPlus(s, cx, topY, cz, leafBid, leafCol);
        } else if (sub == 1) {
            // Double-tuft tall slender birch
            stampPlus(s, cx, topY - 6, cz, leafBid, leafCol);
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (Math.abs(dx) == 1 && Math.abs(dz) == 1 && bitHash(seed, dx, topY - 5, dz) == 0) continue;
                    s.setVoxel(cx + dx, topY - 5, cz + dz, leafBid, leafCol, false);
                }
            }
            for (int y = topY - 3; y <= topY - 1; y++) {
                int r = (y == topY - 2) ? 2 : 1;
                for (int dz = -r; dz <= r; dz++) {
                    for (int dx = -r; dx <= r; dx++) {
                        if (r == 2 && Math.abs(dx) + Math.abs(dz) > 3) continue;
                        s.setVoxel(cx + dx, y, cz + dz, leafBid, leafCol, false);
                    }
                }
            }
            stampPlus(s, cx, topY, cz, leafBid, leafCol);
            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
        } else {
            // High-crown compact broad cap
            for (int y = topY - 2; y <= topY - 1; y++) {
                for (int dz = -2; dz <= 2; dz++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        if (Math.abs(dx) == 2 && Math.abs(dz) == 2 && (y == topY - 1 || bitHash(seed, dx, y, dz) == 0)) continue;
                        s.setVoxel(cx + dx, y, cz + dz, leafBid, leafCol, false);
                    }
                }
            }
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (Math.abs(dx) == 1 && Math.abs(dz) == 1) continue;
                    s.setVoxel(cx + dx, topY, cz + dz, leafBid, leafCol, false);
                }
            }
        }
    }

    /**
     * 3. Fancy Big Oak / Big Cherry (WorldFeatureTreeFancy — 3 distinct variants):
     *   - Variant 0: Medium asymmetric branching crown (h=8..10, 3 limbs)
     *   - Variant 1: Grand billowing multi-lobe dome (h=11..14, 5 wide limbs across 2 tiers)
     *   - Variant 2: Tall stately tiered Fancy Oak/Cherry (h=12..15, tall stem + staggered upper/mid clouds)
     */
    private static void stampFancyTree(TreeScratch s, int cx, int y0, int cz,
                                       int logBid, int logCol, int leafBid, int leafCol,
                                       int altLeafBid, int altLeafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        int h = (sub == 0) ? (8 + (int) Math.floorMod(seed, 3L))
                : (sub == 1) ? (11 + (int) Math.floorMod(seed, 4L))
                : (12 + (int) Math.floorMod(seed, 4L));
        int trunkTop = y0 + h - 3;

        for (int y = y0; y <= trunkTop; y++) {
            s.setVoxel(cx, y, cz, logBid, logCol, true);
        }

        int[][] dirs = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {2, 1}, {-2, -1}, {-1, 2}, {1, -2}};
        int dirOffset = (int) Math.floorMod(seed >>> 10, dirs.length);

        if (sub == 0) {
            // Medium asymmetric 3-branch crown
            stampLeafBlob(s, cx, y0 + h - 2, cz, 2.4f, 2, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            for (int b = 0; b < 3; b++) {
                int[] d = dirs[(dirOffset + b * 3) % dirs.length];
                int by = y0 + (h / 2) + (b % 2);
                s.setVoxel(cx + Integer.signum(d[0]), by, cz + Integer.signum(d[1]), logBid, logCol, true);
                s.setVoxel(cx + d[0], by + 1, cz + d[1], logBid, logCol, true);
                stampLeafBlob(s, cx + d[0], by + 2, cz + d[1], 1.85f, 1, leafBid, leafCol, altLeafBid, altLeafCol, seed + b * 31L);
            }
        } else if (sub == 1) {
            // Grand broad billowing Big Oak / Big Cherry (5 wide branches across 2 tiers)
            stampLeafBlob(s, cx, y0 + h - 1, cz, 2.9f, 2, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            for (int b = 0; b < 5; b++) {
                int[] d = dirs[(dirOffset + b * 2) % dirs.length];
                int bx = d[0] + Integer.signum(d[0]); // Reach 2-3 blocks out
                int bz = d[1] + Integer.signum(d[1]);
                int by = y0 + 4 + (b * (h - 6)) / 5;
                s.setVoxel(cx + Integer.signum(bx), by, cz + Integer.signum(bz), logBid, logCol, true);
                s.setVoxel(cx + d[0], by + 1, cz + d[1], logBid, logCol, true);
                stampLeafBlob(s, cx + bx, by + 2, cz + bz, 2.1f, 2, leafBid, leafCol, altLeafBid, altLeafCol, seed + b * 47L);
            }
        } else {
            // Tall stately tiered crown (upper globe + mid swirling branch globes)
            stampLeafBlob(s, cx, y0 + h - 2, cz, 2.5f, 2, leafBid, leafCol, altLeafBid, altLeafCol, seed);
            for (int b = 0; b < 4; b++) {
                int[] d = dirs[(dirOffset + b * 2) % dirs.length];
                int by = y0 + 5 + b * 2;
                if (by > y0 + h - 3) by = y0 + h - 3;
                s.setVoxel(cx + Integer.signum(d[0]), by, cz + Integer.signum(d[1]), logBid, logCol, true);
                s.setVoxel(cx + d[0], by + 1, cz + d[1], logBid, logCol, true);
                stampLeafBlob(s, cx + d[0], by + 1, cz + d[1], 1.95f, 1, leafBid, leafCol, altLeafBid, altLeafCol, seed + b * 61L);
            }
        }
    }

    /**
     * 4. Tall Alpine Pine (WorldFeatureTreeTaigaTall — 3 distinct variants):
     *   - Variant 0: Classic high-crown alpine lollipop pine (long bare trunk + compact 4-layer top)
     *   - Variant 1: Super-tall narrow matchstick spruce (h=10..13, tight spire whorls)
     *   - Variant 2: Stepped mountain spruce with 3 cleanly separated horizontal pine bough tiers
     */
    private static void stampTaigaTallTree(TreeScratch s, int cx, int y0, int cz,
                                           int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        int h = (sub == 1 ? 10 : 8) + (int) Math.floorMod(seed, 4L);
        int topY = y0 + h;

        for (int dy = 0; dy < h; dy++) {
            s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);
        }

        if (sub == 0) {
            // Classic WorldFeatureTreeTaigaTall: long bare trunk (4-6 blocks) + compact alpine crown
            int crownStart = Math.max(y0 + 4, topY - 4);
            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
            stampPlus(s, cx, topY, cz, leafBid, leafCol);
            for (int y = topY - 1; y >= crownStart; y--) {
                int distFromTop = topY - y;
                if (distFromTop == 1) {
                    stampDiamond(s, cx, y, cz, 1, leafBid, leafCol);
                } else if (distFromTop == 2) {
                    stampDiamond(s, cx, y, cz, 2, leafBid, leafCol);
                } else if (distFromTop == 3) {
                    stampPlus(s, cx, y, cz, leafBid, leafCol);
                } else {
                    stampDiamond(s, cx, y, cz, 2, leafBid, leafCol);
                }
            }
        } else if (sub == 1) {
            // Tall narrow matchstick spire spruce
            int trunkClear = 3 + (int) Math.floorMod(seed >>> 4, 2L);
            s.setVoxel(cx, topY + 2, cz, leafBid, leafCol, false);
            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
            stampPlus(s, cx, topY, cz, leafBid, leafCol);
            int step = 0;
            for (int y = topY - 1; y >= y0 + trunkClear; y--) {
                if ((step & 1) == 0) {
                    s.setVoxel(cx, y, cz, leafBid, leafCol, false);
                    if (step >= 2) stampPlus(s, cx, y, cz, leafBid, leafCol);
                } else {
                    int r = (y <= y0 + trunkClear + 2) ? 2 : 1;
                    stampDiamond(s, cx, y, cz, r, leafBid, leafCol);
                }
                step++;
            }
        } else {
            // Stepped 3-tier mountain spruce with visible air gaps between whorls
            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
            stampPlus(s, cx, topY, cz, leafBid, leafCol);
            // Upper tier
            stampPlus(s, cx, topY - 2, cz, leafBid, leafCol);
            stampDiamond(s, cx, topY - 3, cz, 2, leafBid, leafCol);
            // Mid tier (1-block air gap at topY - 4)
            if (topY - 6 >= y0 + 2) {
                stampPlus(s, cx, topY - 5, cz, leafBid, leafCol);
                stampDiamond(s, cx, topY - 6, cz, 2, leafBid, leafCol);
            }
            // Lower wide skirt (1-block air gap at topY - 7)
            if (topY - 8 >= y0 + 2) {
                stampClippedSquare(s, cx, topY - 8, cz, 2, leafBid, leafCol, seed);
            }
        }
    }

    /**
     * 5. Bushy Pine (WorldFeatureTreeTaigaBushy — 4 distinct variants so Boreal/Taiga forests never look cloned!):
     *   - Variant 0: Classic BTA wide 5x5 / 3x3 alternating Christmas-tree cone (h=10..12)
     *   - Variant 1: Broad ancient low-skirt pine reaching 7x7 widest lower tier (h=11..13)
     *   - Variant 2: Tall slender dense northern spruce with crisp 3-block tip (h=11..14)
     *   - Variant 3: Compact stocky young pine starting near ground level (h=7..9)
     */
    private static void stampTaigaBushyTree(TreeScratch s, int cx, int y0, int cz,
                                            int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 4L);

        if (sub == 0) {
            // Classic WorldFeatureTreeTaigaBushy tiered cone (h=10..12)
            int h = 10 + (int) Math.floorMod(seed, 3L);
            int trunkClear = 2 + (int) Math.floorMod(seed >>> 4, 2L);
            int topY = y0 + h;
            for (int dy = 0; dy < h; dy++) s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);

            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
            stampPlus(s, cx, topY, cz, leafBid, leafCol);

            int curRad = 1;
            int step = 0;
            for (int y = topY - 1; y >= y0 + trunkClear; y--) {
                int r = (y == y0 + trunkClear) ? 1 : curRad;
                if (r == 1) {
                    if ((step & 1) == 0) stampPlus(s, cx, y, cz, leafBid, leafCol);
                    else stampSquare(s, cx, y, cz, 1, leafBid, leafCol);
                } else {
                    stampClippedSquare(s, cx, y, cz, 2, leafBid, leafCol, seed);
                }
                step++;
                curRad = (curRad >= 2) ? 1 : curRad + 1;
            }
        } else if (sub == 1) {
            // Broad ancient low-skirt pine (widest tier reaches radius 3 = 7x7!)
            int h = 11 + (int) Math.floorMod(seed, 3L);
            int trunkClear = 1 + (int) Math.floorMod(seed >>> 4, 2L);
            int topY = y0 + h;
            for (int dy = 0; dy < h; dy++) s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);

            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
            stampPlus(s, cx, topY, cz, leafBid, leafCol);

            int totalLayers = (topY - 1) - (y0 + trunkClear);
            for (int y = topY - 1; y >= y0 + trunkClear; y--) {
                int depth = (topY - 1) - y;
                if (y == y0 + trunkClear) {
                    stampClippedSquare(s, cx, y, cz, 2, leafBid, leafCol, seed);
                } else if (depth < totalLayers / 3) {
                    if ((depth & 1) == 0) stampPlus(s, cx, y, cz, leafBid, leafCol);
                    else stampSquare(s, cx, y, cz, 1, leafBid, leafCol);
                } else if (depth < (totalLayers * 2) / 3) {
                    if ((depth % 3) == 0) stampSquare(s, cx, y, cz, 1, leafBid, leafCol);
                    else stampClippedSquare(s, cx, y, cz, 2, leafBid, leafCol, seed);
                } else {
                    if ((depth % 3) == 0) stampClippedSquare(s, cx, y, cz, 2, leafBid, leafCol, seed);
                    else stampDiamond(s, cx, y, cz, 3, leafBid, leafCol);
                }
            }
        } else if (sub == 2) {
            // Tall slender dense northern spruce (h=11..14)
            int h = 11 + (int) Math.floorMod(seed, 4L);
            int trunkClear = 2 + (int) Math.floorMod(seed >>> 4, 2L);
            int topY = y0 + h;
            for (int dy = 0; dy < h; dy++) s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);

            s.setVoxel(cx, topY + 2, cz, leafBid, leafCol, false);
            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
            stampPlus(s, cx, topY, cz, leafBid, leafCol);
            s.setVoxel(cx, topY - 1, cz, leafBid, leafCol, false);

            int step = 0;
            for (int y = topY - 2; y >= y0 + trunkClear; y--) {
                int phase = step % 3;
                if (phase == 0) {
                    stampPlus(s, cx, y, cz, leafBid, leafCol);
                } else if (phase == 1) {
                    stampSquare(s, cx, y, cz, 1, leafBid, leafCol);
                } else {
                    stampDiamond(s, cx, y, cz, 2, leafBid, leafCol);
                }
                step++;
            }
        } else {
            // Compact stocky young pine (h=7..9, bushy right above ground)
            int h = 7 + (int) Math.floorMod(seed, 3L);
            int topY = y0 + h;
            for (int dy = 0; dy < h; dy++) s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);

            s.setVoxel(cx, topY + 1, cz, leafBid, leafCol, false);
            stampPlus(s, cx, topY, cz, leafBid, leafCol);
            for (int y = topY - 1; y >= y0 + 1; y--) {
                int depth = (topY - 1) - y;
                if (y == y0 + 1) {
                    stampSquare(s, cx, y, cz, 1, leafBid, leafCol);
                } else if (depth <= 1) {
                    stampSquare(s, cx, y, cz, 1, leafBid, leafCol);
                } else if ((depth & 1) == 0) {
                    stampClippedSquare(s, cx, y, cz, 2, leafBid, leafCol, seed);
                } else {
                    stampDiamond(s, cx, y, cz, 2, leafBid, leafCol);
                }
            }
        }
    }

    /**
     * 6. Eucalyptus (WorldFeatureTreeEucalyptus — 3 authentic multi-branch BTA variants):
     *   - Variant 0: Medium forked gum tree (h=10..14, 3 spreading upper limbs + rounded leaf globes)
     *   - Variant 1: Tall outback gum tree (h=14..18, 4-5 staggered limbs across upper half)
     *   - Variant 2: Grand majestic Eucalyptus (h=17..22, broad multi-tier branching crown!)
     */
    private static void stampEucalyptusTree(TreeScratch s, int cx, int y0, int cz,
                                            int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        int h = (sub == 0) ? (10 + (int) Math.floorMod(seed, 5L))
                : (sub == 1) ? (14 + (int) Math.floorMod(seed, 5L))
                : (17 + (int) Math.floorMod(seed, 6L));
        int topY = y0 + h;

        // Pale trunk rises ~65-80% of tree height before fanning into limbs
        int mainTrunkEnd = y0 + (int) (h * 0.78f);
        for (int y = y0; y <= mainTrunkEnd; y++) {
            s.setVoxel(cx, y, cz, logBid, logCol, true);
        }

        // Crown top cluster (rounded eucalyptus foliage blob matching WorldFeatureTreeEucalyptus)
        stampLeafBlob(s, cx, topY - 1, cz, sub == 2 ? 2.6f : 2.2f, 2, leafBid, leafCol, 0, leafCol, seed);

        int branchCount = (sub == 0) ? 3 : (sub == 1 ? 4 : 5);
        int[][] offsets = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {2, 2}, {-2, 1}, {1, -2}, {-2, -2}};
        int baseIdx = (int) Math.floorMod(seed >>> 10, offsets.length);
        int branchFloor = y0 + Math.max(4, (int) (h * 0.40f));

        for (int b = 0; b < branchCount; b++) {
            int[] off = offsets[(baseIdx + b * 3) % offsets.length];
            int reach = (sub == 2 && (b & 1) == 0) ? 1 : 0;
            int bx = off[0] + Integer.signum(off[0]) * reach;
            int bz = off[1] + Integer.signum(off[1]) * reach;
            int byStart = branchFloor + (b * Math.max(1, (mainTrunkEnd - branchFloor))) / Math.max(1, branchCount);
            int byEnd = Math.min(topY - 2, byStart + 2 + (b % 2));

            // Connect trunk cleanly along angled pale branch
            s.setVoxel(cx + Integer.signum(bx), byStart, cz + Integer.signum(bz), logBid, logCol, true);
            s.setVoxel(cx + off[0], byEnd - 1, cz + off[1], logBid, logCol, true);
            if (reach > 0) {
                s.setVoxel(cx + bx, byEnd, cz + bz, logBid, logCol, true);
            }

            float blobR = (sub == 2) ? 2.15f : 1.85f;
            stampLeafBlob(s, cx + bx, byEnd + 1, cz + bz, blobR, 1, leafBid, leafCol, 0, leafCol, seed + b * 53L);
        }
    }

    /**
     * 7. Palm Tree (WorldFeatureTreePalm — 4 variants matching BTA big=false/true & curved/straight trunks):
     *   - Variant 0: Classic gently curving palm (h=7..9)
     *   - Variant 1: Tall upright oasis palm (h=9..11)
     *   - Variant 2: Short young leaning coastal palm (h=5..7)
     *   - Variant 3 (or forceBig=true): Giant sweeping Palm with 4-block arched fronds & lush double crown (h=10..14)
     */
    private static void stampPalmTree(TreeScratch s, int cx, int y0, int cz, boolean forceBig,
                                      int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = forceBig ? 3 : (int) Math.floorMod(seed >>> 20, 3L);
        int h = (sub == 0) ? (7 + (int) Math.floorMod(seed, 3L))
                : (sub == 1) ? (9 + (int) Math.floorMod(seed, 3L))
                : (sub == 2) ? (5 + (int) Math.floorMod(seed, 3L))
                : (10 + (int) Math.floorMod(seed, 5L));

        int leanDir = (int) Math.floorMod(seed >>> 4, 4L);
        int leanDx = (sub == 1) ? 0 : ((leanDir == 0) ? 1 : (leanDir == 1 ? -1 : 0));
        int leanDz = (sub == 1) ? 0 : ((leanDir == 2) ? 1 : (leanDir == 3 ? -1 : 0));

        int curX = cx;
        int curZ = cz;
        for (int dy = 0; dy < h; dy++) {
            if (sub == 3) {
                if (dy == 3 || dy == 6 || dy == 9) { curX += leanDx; curZ += leanDz; }
            } else if (sub == 2) {
                if (dy == 2 || dy == 4) { curX += leanDx; curZ += leanDz; }
            } else {
                if (dy == 3 || dy == 6) { curX += leanDx; curZ += leanDz; }
            }
            s.setVoxel(curX, y0 + dy, curZ, logBid, logCol, true);
        }

        int crownY = y0 + h;
        s.setVoxel(curX, crownY, curZ, leafBid, leafCol, false);
        s.setVoxel(curX, crownY + 1, curZ, leafBid, leafCol, false);

        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int[][] diags = {{1, 1}, {-1, 1}, {1, -1}, {-1, -1}};

        if (sub == 3) {
            // Giant sweeping palm (4-block arched cardinal fronds + 3-block diagonal fronds)
            for (int[] c : cardinals) {
                int dx = c[0], dz = c[1];
                s.setVoxel(curX + dx, crownY, curZ + dz, leafBid, leafCol, false);
                s.setVoxel(curX + dx, crownY + 1, curZ + dz, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 2, crownY + 1, curZ + dz * 2, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 2, crownY, curZ + dz * 2, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 3, crownY, curZ + dz * 3, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 4, crownY - 1, curZ + dz * 4, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 4, crownY - 2, curZ + dz * 4, leafBid, leafCol, false);
            }
            for (int[] d : diags) {
                int dx = d[0], dz = d[1];
                s.setVoxel(curX + dx, crownY, curZ + dz, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 2, crownY, curZ + dz * 2, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 3, crownY - 1, curZ + dz * 3, leafBid, leafCol, false);
            }
        } else if (sub == 2) {
            // Short young palm (compact 2-block fronds)
            for (int[] c : cardinals) {
                int dx = c[0], dz = c[1];
                s.setVoxel(curX + dx, crownY, curZ + dz, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 2, crownY - 1, curZ + dz * 2, leafBid, leafCol, false);
            }
            for (int[] d : diags) {
                s.setVoxel(curX + d[0], crownY, curZ + d[1], leafBid, leafCol, false);
            }
        } else {
            // Classic / tall 3-block arched drooping fronds
            for (int[] c : cardinals) {
                int dx = c[0], dz = c[1];
                s.setVoxel(curX + dx, crownY, curZ + dz, leafBid, leafCol, false);
                s.setVoxel(curX + dx, crownY + 1, curZ + dz, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 2, crownY, curZ + dz * 2, leafBid, leafCol, false);
                s.setVoxel(curX + dx * 3, crownY - 1, curZ + dz * 3, leafBid, leafCol, false);
                if (bitHash(seed, dx, crownY, dz) != 0) {
                    s.setVoxel(curX + dx * 3, crownY - 2, curZ + dz * 3, leafBid, leafCol, false);
                }
            }
            for (int[] d : diags) {
                s.setVoxel(curX + d[0], crownY, curZ + d[1], leafBid, leafCol, false);
                s.setVoxel(curX + d[0] * 2, crownY - 1, curZ + d[1] * 2, leafBid, leafCol, false);
            }
        }
    }

    /**
     * 8. Swamp Mossy Oak (WorldFeatureTreeShapeSwamp — 3 distinct variants):
     *   - Variant 0: Classic broad 5x5 weeping swamp oak (h=6..8)
     *   - Variant 1: Broad ancient 7x7 marsh willow with long 2-3 block drapes (h=7..9)
     *   - Variant 2: Low squatting bog oak with dense low hanging canopy (h=4..6)
     */
    private static void stampSwampTree(TreeScratch s, int cx, int y0, int cz,
                                       int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        int h = (sub == 0) ? (6 + (int) Math.floorMod(seed, 3L))
                : (sub == 1) ? (7 + (int) Math.floorMod(seed, 3L))
                : (4 + (int) Math.floorMod(seed, 3L));
        int topY = y0 + h;

        for (int dy = 0; dy < h; dy++) {
            s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);
        }

        int rad = (sub == 1) ? 3 : 2;
        for (int y = topY - 2; y <= topY - 1; y++) {
            for (int dz = -rad; dz <= rad; dz++) {
                for (int dx = -rad; dx <= rad; dx++) {
                    if (rad == 3 && dx * dx + dz * dz > 10) continue;
                    if (Math.abs(dx) == rad && Math.abs(dz) == rad && bitHash(seed, dx, y, dz) == 0) continue;
                    s.setVoxel(cx + dx, y, cz + dz, leafBid, leafCol, false);
                }
            }
        }
        // Flat rounded cap
        int topRad = (sub == 1) ? 2 : 1;
        for (int dz = -topRad; dz <= topRad; dz++) {
            for (int dx = -topRad; dx <= topRad; dx++) {
                if (Math.abs(dx) == topRad && Math.abs(dz) == topRad) continue;
                s.setVoxel(cx + dx, topY, cz + dz, leafBid, leafCol, false);
            }
        }

        // Hanging perimeter swamp drapes
        int maxDrape = (sub == 1) ? 3 : 2;
        for (int dz = -rad; dz <= rad; dz++) {
            for (int dx = -rad; dx <= rad; dx++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != rad) continue;
                if (rad == 3 && dx * dx + dz * dz > 10) continue;
                if (Math.abs(dx) == rad && Math.abs(dz) == rad) continue;
                int drape = (int) Math.floorMod(mix64(seed ^ (dx * 31L) ^ (dz * 131L)), maxDrape + 2);
                for (int d = 1; d <= Math.min(maxDrape, drape); d++) {
                    s.setVoxel(cx + dx, topY - 2 - d, cz + dz, leafBid, leafCol, false);
                }
            }
        }
    }

    /**
     * 9. Caatinga Thorn Tree (WorldFeatureTreeThorn — 3 distinct variants):
     *   - Variant 0: Classic crooked forked trunk + broad 7x7 flat umbrella canopy (h=5..7)
     *   - Variant 1: Twin-tier Y-forked savanna thorn with TWO staggered flat umbrella crowns (h=6..8)
     *   - Variant 2: Low twisted scrub thorn with asymmetric 5x5 flat cap (h=4..5)
     */
    private static void stampThornTree(TreeScratch s, int cx, int y0, int cz,
                                       int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        int bendX = (int) Math.floorMod(seed >>> 4, 3L) - 1;
        int bendZ = (int) Math.floorMod(seed >>> 8, 3L) - 1;

        if (sub == 0) {
            int h = 5 + (int) Math.floorMod(seed, 3L);
            int topY = y0 + h;
            int tx = cx, tz = cz;
            for (int dy = 0; dy <= h - 2; dy++) {
                if (dy == 3) { tx += bendX; tz += bendZ; }
                s.setVoxel(tx, y0 + dy, tz, logBid, logCol, true);
            }
            s.setVoxel(tx + 1, topY - 2, tz, logBid, logCol, true);
            s.setVoxel(tx - 1, topY - 2, tz + (bendZ == 0 ? 1 : -bendZ), logBid, logCol, true);
            s.setVoxel(tx, topY - 2, tz + 1, logBid, logCol, true);
            // Wide flat-topped BTA WorldFeatureTreeThorn umbrella (foliageShape = 4.5, 3.5, 2.0)
            stampUmbrella(s, tx, topY - 1, tz, 4, leafBid, leafCol, seed);
            stampUmbrella(s, tx, topY, tz, 3, leafBid, leafCol, seed + 19L);
            stampUmbrella(s, tx, topY + 1, tz, 2, leafBid, leafCol, seed + 41L);
        } else if (sub == 1) {
            // Twin-tier Y-forked savanna thorn with 2 wide staggered flat canopies!
            int h = 6 + (int) Math.floorMod(seed, 3L);
            for (int dy = 0; dy <= 3; dy++) {
                s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);
            }
            int dirX = (bendX == 0) ? 1 : bendX;
            int dirZ = (bendZ == 0) ? 1 : bendZ;
            // Upper taller limb
            s.setVoxel(cx + dirX, y0 + 4, cz, logBid, logCol, true);
            s.setVoxel(cx + dirX * 2, y0 + 5, cz, logBid, logCol, true);
            if (h >= 7) s.setVoxel(cx + dirX * 2, y0 + 6, cz, logBid, logCol, true);
            stampUmbrella(s, cx + dirX * 2, y0 + h - 1, cz, 3, leafBid, leafCol, seed);
            stampUmbrella(s, cx + dirX * 2, y0 + h, cz, 2, leafBid, leafCol, seed + 11L);
            // Lower offset limb
            s.setVoxel(cx - dirX, y0 + 3, cz + dirZ, logBid, logCol, true);
            s.setVoxel(cx - dirX * 2, y0 + 4, cz + dirZ, logBid, logCol, true);
            stampUmbrella(s, cx - dirX * 2, y0 + 5, cz + dirZ, 3, leafBid, leafCol, seed + 37L);
            stampUmbrella(s, cx - dirX * 2, y0 + 6, cz + dirZ, 2, leafBid, leafCol, seed + 53L);
        } else {
            // Broad low twisted scrub thorn
            int h = 4 + (int) Math.floorMod(seed, 2L);
            int tx = cx, tz = cz;
            for (int dy = 0; dy <= h - 1; dy++) {
                if (dy == 2) { tx += bendX; tz += bendZ; }
                s.setVoxel(tx, y0 + dy, tz, logBid, logCol, true);
            }
            stampUmbrella(s, tx, y0 + h, tz, 3, leafBid, leafCol, seed);
            stampUmbrella(s, tx, y0 + h + 1, tz, 2, leafBid, leafCol, seed + 29L);
        }
    }

    /**
     * 10. Shrub (WorldFeatureTreeShrub — 3 distinct variants):
     *   - Variant 0: Compact 3x3 mound (h=2)
     *   - Variant 1: Wide 5x5 ground-hugging cushion (h=2..3)
     *   - Variant 2: Tall irregular 3x3x3 thicket bush (h=3..4)
     */
    private static void stampShrub(TreeScratch s, int cx, int y0, int cz,
                                   int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);
        s.setVoxel(cx, y0, cz, logBid, logCol, true);

        if (sub == 0) {
            stampSquare(s, cx, y0, cz, 1, leafBid, leafCol);
            s.setVoxel(cx, y0, cz, logBid, logCol, true);
            stampPlus(s, cx, y0 + 1, cz, leafBid, leafCol);
        } else if (sub == 1) {
            stampDiamond(s, cx, y0, cz, 2, leafBid, leafCol);
            s.setVoxel(cx, y0, cz, logBid, logCol, true);
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (Math.abs(dx) == 1 && Math.abs(dz) == 1 && bitHash(seed, dx, y0 + 1, dz) == 0) continue;
                    s.setVoxel(cx + dx, y0 + 1, cz + dz, leafBid, leafCol, false);
                }
            }
            if ((seed & 1L) != 0L) s.setVoxel(cx, y0 + 2, cz, leafBid, leafCol, false);
        } else {
            s.setVoxel(cx, y0 + 1, cz, logBid, logCol, true);
            stampPlus(s, cx, y0, cz, leafBid, leafCol);
            s.setVoxel(cx, y0, cz, logBid, logCol, true);
            stampSquare(s, cx, y0 + 1, cz, 1, leafBid, leafCol);
            s.setVoxel(cx, y0 + 1, cz, logBid, logCol, true);
            stampPlus(s, cx, y0 + 2, cz, leafBid, leafCol);
            if ((seed & 2L) != 0L) s.setVoxel(cx, y0 + 3, cz, leafBid, leafCol, false);
        }
    }

    /**
     * 11. Giant Rainforest Tree (WorldFeatureSpoonerTreeRound & FancyRainforest — 3 distinct variants):
     *   - Variant 0: Towering buttressed Spooner emergent umbrella (h=14..18, 9x9 layered dome)
     *   - Variant 1: Double-canopy rainforest giant (h=13..17, mid sub-canopy whorl + broad emergent crown)
     *   - Variant 2: Multi-branch Fancy Rainforest giant (h=11..15, 5 wide asymmetric branch globes)
     */
    private static void stampGiantRainforestTree(TreeScratch s, int cx, int y0, int cz,
                                                 int logBid, int logCol, int leafBid, int leafCol, long seed) {
        int sub = (int) Math.floorMod(seed >>> 20, 3L);

        if (sub == 2) {
            // WorldFeatureTreeFancyRainforest: mossy/oak trunk + 5 wide branching asymmetric globes
            int h = 11 + (int) Math.floorMod(seed, 5L);
            for (int dy = 0; dy <= h - 3; dy++) s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);
            s.setVoxel(cx + 1, y0, cz, logBid, logCol, true);
            s.setVoxel(cx - 1, y0, cz, logBid, logCol, true);
            stampLeafBlob(s, cx, y0 + h - 1, cz, 3.0f, 2, leafBid, leafCol, 0, leafCol, seed);

            int[][] dirs = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {2, 2}, {-2, -2}, {2, -2}, {-2, 2}};
            int base = (int) Math.floorMod(seed >>> 8, dirs.length);
            for (int b = 0; b < 5; b++) {
                int[] d = dirs[(base + b * 2) % dirs.length];
                int bx = d[0] + Integer.signum(d[0]);
                int bz = d[1] + Integer.signum(d[1]);
                int by = y0 + 5 + (b * Math.max(1, h - 7)) / 5;
                s.setVoxel(cx + Integer.signum(bx), by, cz + Integer.signum(bz), logBid, logCol, true);
                s.setVoxel(cx + d[0], by + 1, cz + d[1], logBid, logCol, true);
                stampLeafBlob(s, cx + bx, by + 2, cz + bz, 2.2f, 2, leafBid, leafCol, 0, leafCol, seed + b * 43L);
            }
            return;
        }

        int h = (sub == 0 ? 14 : 13) + (int) Math.floorMod(seed, 5L);
        int topY = y0 + h;

        for (int dy = 0; dy <= h - 2; dy++) {
            s.setVoxel(cx, y0 + dy, cz, logBid, logCol, true);
        }
        // Buttress roots
        s.setVoxel(cx + 1, y0, cz, logBid, logCol, true);
        s.setVoxel(cx - 1, y0, cz, logBid, logCol, true);
        s.setVoxel(cx, y0, cz + 1, logBid, logCol, true);
        s.setVoxel(cx, y0, cz - 1, logBid, logCol, true);
        if ((seed & 1L) != 0L) {
            s.setVoxel(cx + 1, y0 + 1, cz, logBid, logCol, true);
            s.setVoxel(cx, y0 + 1, cz - 1, logBid, logCol, true);
        }

        // Mid sub-canopy whorl on variant 1
        if (sub == 1 && h >= 13) {
            stampLeafBlob(s, cx, y0 + (h / 2) + 1, cz, 2.3f, 1, leafBid, leafCol, 0, leafCol, seed + 99L);
        }

        // Spreading structural limbs under main emergent dome
        int[][] limbs = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}};
        for (int[] limb : limbs) {
            s.setVoxel(cx + Integer.signum(limb[0]), topY - 4, cz + Integer.signum(limb[1]), logBid, logCol, true);
            s.setVoxel(cx + limb[0], topY - 3, cz + limb[1], logBid, logCol, true);
        }

        float maxRad = (sub == 0) ? (3.7f + ((seed & 2L) != 0L ? 0.5f : 0.0f)) : 3.4f;
        for (int dy = -4; dy <= 1; dy++) {
            float layerR;
            if (dy == -4) layerR = maxRad - 1.2f;
            else if (dy <= -1) layerR = maxRad;
            else if (dy == 0) layerR = maxRad - 0.9f;
            else layerR = maxRad - 2.0f;

            float rSq = layerR * layerR;
            int iRad = (int) Math.ceil(layerR);
            int y = topY + dy;
            for (int dz = -iRad; dz <= iRad; dz++) {
                for (int dx = -iRad; dx <= iRad; dx++) {
                    float d2 = dx * dx + dz * dz;
                    if (d2 <= rSq) {
                        if (d2 > rSq - 1.8f && bitHash(seed, dx, y, dz) == 0) continue;
                        s.setVoxel(cx + dx, y, cz + dz, leafBid, leafCol, false);
                    }
                }
            }
        }
    }

    // =========================================================================
    // GEOMETRY PRIMITIVES
    // =========================================================================

    private static void stampPlus(TreeScratch s, int cx, int y, int cz, int bid, int col) {
        s.setVoxel(cx, y, cz, bid, col, false);
        s.setVoxel(cx + 1, y, cz, bid, col, false);
        s.setVoxel(cx - 1, y, cz, bid, col, false);
        s.setVoxel(cx, y, cz + 1, bid, col, false);
        s.setVoxel(cx, y, cz - 1, bid, col, false);
    }

    private static void stampSquare(TreeScratch s, int cx, int y, int cz, int r, int bid, int col) {
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                s.setVoxel(cx + dx, y, cz + dz, bid, col, false);
            }
        }
    }

    private static void stampDiamond(TreeScratch s, int cx, int y, int cz, int r, int bid, int col) {
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                if (Math.abs(dx) + Math.abs(dz) <= r) {
                    s.setVoxel(cx + dx, y, cz + dz, bid, col, false);
                }
            }
        }
    }

    private static void stampClippedSquare(TreeScratch s, int cx, int y, int cz, int r, int bid, int col, long seed) {
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                if (Math.abs(dx) == r && Math.abs(dz) == r) continue;
                s.setVoxel(cx + dx, y, cz + dz, bid, col, false);
            }
        }
    }

    private static void stampUmbrella(TreeScratch s, int cx, int y, int cz, int rad, int bid, int col, long seed) {
        int maxSq = (rad >= 4) ? 14 : ((rad == 3) ? 9 : (rad == 2 ? 4 : 1));
        for (int dz = -rad; dz <= rad; dz++) {
            for (int dx = -rad; dx <= rad; dx++) {
                int d2 = dx * dx + dz * dz;
                if (d2 <= maxSq) {
                    if (rad >= 3 && d2 >= maxSq - 1 && bitHash(seed, dx, y, dz) == 0) continue;
                    s.setVoxel(cx + dx, y, cz + dz, bid, col, false);
                }
            }
        }
    }

    private static void stampLeafBlob(TreeScratch s, int cx, int cy, int cz, float radius, int halfH,
                                      int leafBid, int leafCol, int altLeafBid, int altLeafCol, long seed) {
        int iRad = (int) Math.ceil(radius);
        for (int dy = -halfH; dy <= halfH; dy++) {
            float layerR = radius - Math.abs(dy) * 0.55f;
            if (layerR < 0.8f) continue;
            float rSq = layerR * layerR;
            int y = cy + dy;
            for (int dz = -iRad; dz <= iRad; dz++) {
                for (int dx = -iRad; dx <= iRad; dx++) {
                    float d2 = dx * dx + dz * dz;
                    if (d2 <= rSq) {
                        if (d2 > rSq - 1.2f && bitHash(seed, dx, y, dz) == 0) continue;
                        placeLeaf(s, cx + dx, y, cz + dz, leafBid, leafCol, altLeafBid, altLeafCol, seed);
                    }
                }
            }
        }
    }

    // =========================================================================
    // SHARED BILLBOARD SAPLING SPECIES & PLACEMENT SOLVER (FOR LOW-POLY & MULTIPLANE)
    // =========================================================================

    public static final int SAPLING_OAK        = 0;
    public static final int SAPLING_PINE       = 1;
    public static final int SAPLING_BIRCH      = 2;
    public static final int SAPLING_CHERRY     = 3;
    public static final int SAPLING_EUCALYPTUS = 4;
    public static final int SAPLING_PALM       = 5;
    public static final int SAPLING_SHRUB      = 6;
    public static final int SAPLING_CACAO      = 7;
    public static final int SAPLING_THORN      = 8;
    public static final int SAPLING_OAK_RETRO  = 9;
    public static final int SAPLING_COUNT      = 10;

    /**
     * Deterministic per-cell billboard tree solver shared by {@code LowPolyTriangleLodRenderer}
     * and {@code MultiplaneLodRenderer}. Mirrors BTA 8.0.1's exact biome species distributions
     * while using a high-contrast two-octave grove/treeline mask so wooded biomes form dense
     * clustered forests and crisp tree lines contrasted against open meadows and clearings.
     *
     * @param biome       BTA biome at candidate position
     * @param mat         surface material from {@code FastTerrainSampler} (MAT_GRASS..MAT_SCORCHED)
     * @param wx          world X of candidate tree
     * @param wz          world Z of candidate tree
     * @param cellSeed    deterministic 64-bit hash for this candidate cell
     * @param worldSeed   world random seed
     * @param nearWater   true if coastline/ocean water is nearby (required for Desert palms)
     * @param densityMul  density multiplier for the caller's candidate grid
     * @param outScale    2-float output array receiving natural base {@code [width, height]} in blocks
     * @return sapling species index {@code [0..9]}, or {@code -1} if no tree spawns here
     */
    public static int pickBillboardTree(Biome biome, byte mat, int wx, int wz,
                                        long cellSeed, long worldSeed, boolean nearWater,
                                        float densityMul, float[] outScale) {
        if (biome == null) return -1;
        // Never sprout trees on bare rock cliffs
        if (mat == turniplabs.distantadventures.lod.stylized.FastTerrainSampler.MAT_STONE) return -1;

        float baseProb = getBiomeSpawnProbability(biome);
        if (baseProb <= 0.0f) return -1;

        // Desert Palms strictly require coastal/oasis water
        if (biome == Biomes.OVERWORLD_DESERT && !nearWater) return -1;

        // High-contrast two-octave grove & treeline mask:
        // Produces lush, tightly packed forest clusters & crisp tree lines contrasted against open clearings!
        double seedX = (worldSeed & 0xFFFFL);
        double seedZ = ((worldSeed >> 16) & 0xFFFFL);
        double gMacro = FastSimplexNoise.noise2D((wx + seedX) * 0.0085, (wz + seedZ) * 0.0085);
        double gDetail = FastSimplexNoise.noise2D((wx - seedZ) * 0.024, (wz + seedX) * 0.024);
        double groveField = gMacro * 0.72 + gDetail * 0.28; // roughly [-1 .. +1]

        float spawnProb;
        if (biome == Biomes.OVERWORLD_DESERT) {
            // Coastal/oasis palms cluster tightly in oasis patches
            if (groveField < -0.10) return -1;
            spawnProb = Math.min(0.85f, baseProb * 2.2f * densityMul);
        } else if (baseProb >= 0.12f) {
            // Wooded biomes: crisp open clearings below -0.16, sharp treeline ramp [-0.16..+0.08],
            // and densely packed canopies inside groves (> +0.08)!
            if (groveField < -0.16) return -1;
            double edgeT = Math.max(0.0, Math.min(1.0, (groveField + 0.16) / 0.24));
            edgeT = edgeT * edgeT * (3.0 - 2.0 * edgeT);
            float groveDensity = (float) (0.18 + 1.85 * edgeT);
            spawnProb = Math.min(0.96f, baseProb * groveDensity * densityMul);
        } else {
            // Sparse/open biomes (Plains, Meadow, Shrubland, Outback): mostly open with occasional copses
            if (groveField < 0.18) return -1;
            float copseBoost = (groveField > 0.42) ? 3.5f : 1.4f;
            spawnProb = Math.min(0.45f, baseProb * copseBoost * densityMul);
        }

        float spawnRoll = ((int) ((cellSeed >>> 16) & 0xFFFFL)) / 65536.0f;
        if (spawnRoll >= spawnProb) return -1;

        long h2 = mix64(cellSeed ^ 0x9E3779B97F4A7C15L);
        int variantRoll = (int) Math.floorMod(h2, 1000L);
        float sizeJitter = 0.84f + (((int) ((h2 >>> 16) & 0xFFL)) / 255.0f) * 0.32f;

        // Compact, natural tree proportions (scaled smaller with distance in BillboardTreeLodShader)
        int sapling;
        float w = 4.4f;
        float h = 5.4f;
        boolean allowSand = false;

        if (biome == Biomes.OVERWORLD_RAINFOREST) {
            if (variantRoll < 220) {
                sapling = SAPLING_OAK; w = 6.8f; h = 8.8f; // Giant emergent rainforest oak
            } else if (variantRoll < 320) {
                sapling = SAPLING_PALM; w = 5.8f; h = 7.6f; allowSand = true;
            } else if (variantRoll < 490) {
                sapling = SAPLING_SHRUB; w = 3.4f; h = 3.8f;
            } else if (variantRoll < 590) {
                sapling = SAPLING_CACAO; w = 4.0f; h = 5.0f;
            } else {
                sapling = SAPLING_OAK; w = 5.0f; h = 6.2f;
            }
        } else if (biome == Biomes.OVERWORLD_LEGACY_RAINFOREST) {
            sapling = SAPLING_OAK;
            w = (variantRoll < 333) ? 5.4f : 4.4f;
            h = (variantRoll < 333) ? 6.6f : 5.4f;
        } else if (biome == Biomes.OVERWORLD_FOREST || biome == Biomes.OVERWORLD_LEGACY_FOREST) {
            if (variantRoll < 200) {
                sapling = SAPLING_BIRCH; w = 4.0f; h = 6.0f;
            } else if (variantRoll < 466) {
                sapling = SAPLING_OAK; w = 5.4f; h = 6.6f;
            } else {
                sapling = SAPLING_OAK; w = 4.4f; h = 5.4f;
            }
        } else if (biome == Biomes.OVERWORLD_BIRCH_FOREST) {
            sapling = SAPLING_BIRCH;
            w = (variantRoll < 120) ? 4.4f : 4.0f;
            h = (variantRoll < 120) ? 7.4f : 6.2f;
        } else if (biome == Biomes.OVERWORLD_TAIGA || biome == Biomes.OVERWORLD_LEGACY_TAIGA) {
            sapling = SAPLING_PINE;
            w = (variantRoll < 333) ? 4.5f : 4.2f;
            h = (variantRoll < 333) ? 7.8f : 6.5f;
        } else if (biome == Biomes.OVERWORLD_BOREAL_FOREST || biome == Biomes.OVERWORLD_MEADOW) {
            sapling = SAPLING_PINE; w = 4.2f; h = 6.5f;
        } else if (biome == Biomes.OVERWORLD_SEASONAL_FOREST) {
            if (variantRoll < 333) {
                sapling = SAPLING_CHERRY; w = 4.8f; h = 5.8f;
            } else {
                sapling = SAPLING_OAK;
                w = (variantRoll < 666) ? 5.4f : 4.4f;
                h = (variantRoll < 666) ? 6.6f : 5.4f;
            }
        } else if (biome == Biomes.OVERWORLD_SWAMPLAND || biome == Biomes.OVERWORLD_SWAMPLAND_MUDDY) {
            sapling = SAPLING_OAK; w = 5.0f; h = 5.8f;
        } else if (biome == Biomes.OVERWORLD_SHRUBLAND) {
            sapling = SAPLING_SHRUB; w = 3.4f; h = 3.8f;
        } else if (biome == Biomes.OVERWORLD_CAATINGA) {
            if (variantRoll < 520) {
                sapling = SAPLING_SHRUB; w = 3.4f; h = 3.8f;
            } else {
                sapling = SAPLING_THORN; w = 5.0f; h = 5.8f;
            }
        } else if (biome == Biomes.OVERWORLD_CAATINGA_PLAINS) {
            sapling = SAPLING_THORN; w = 5.0f; h = 5.8f;
        } else if (biome == Biomes.OVERWORLD_OUTBACK
                || biome == Biomes.OVERWORLD_OUTBACK_GRASSY
                || biome == Biomes.OVERWORLD_PLAINS) {
            sapling = SAPLING_EUCALYPTUS; w = 5.0f; h = 7.2f;
        } else if (biome == Biomes.OVERWORLD_DESERT) {
            sapling = SAPLING_PALM;
            boolean big = (variantRoll < 100);
            w = big ? 6.0f : 5.0f;
            h = big ? 8.2f : 6.8f;
            allowSand = true;
        } else if (biome == Biomes.OVERWORLD_RETRO) {
            sapling = SAPLING_OAK_RETRO; w = 4.4f; h = 5.4f;
        } else if (biome == Biomes.OVERWORLD_GRASSLANDS
                || biome == Biomes.OVERWORLD_LEGACY_SEASONAL_FOREST
                || biome == Biomes.OVERWORLD_LEGACY_SHRUBLAND
                || biome == Biomes.OVERWORLD_LEGACY_SWAMPLAND
                || biome == Biomes.OVERWORLD_LEGACY_SAVANNA
                || biome == Biomes.OVERWORLD_LEGACY_PLAINS) {
            sapling = SAPLING_OAK; w = 4.4f; h = 5.4f;
        } else {
            String bn = (biome.translationKey != null) ? biome.translationKey.toLowerCase() : "";
            if (bn.contains("pine") || bn.contains("taiga") || bn.contains("boreal")) {
                sapling = SAPLING_PINE; w = 4.2f; h = 6.5f;
            } else if (bn.contains("cherry")) {
                sapling = SAPLING_CHERRY; w = 4.8f; h = 5.8f;
            } else if (bn.contains("birch")) {
                sapling = SAPLING_BIRCH; w = 4.0f; h = 6.2f;
            } else if (bn.contains("palm")) {
                sapling = SAPLING_PALM; w = 5.0f; h = 6.8f; allowSand = true;
            } else if (bn.contains("thorn") || bn.contains("caatinga")) {
                sapling = SAPLING_THORN; w = 5.0f; h = 5.8f;
            } else if (bn.contains("eucalyptus") || bn.contains("outback")) {
                sapling = SAPLING_EUCALYPTUS; w = 5.0f; h = 7.2f;
            } else {
                sapling = SAPLING_OAK; w = 4.4f; h = 5.4f;
            }
        }

        // Only Palms grow on coastal/desert sand beaches
        if (mat == turniplabs.distantadventures.lod.stylized.FastTerrainSampler.MAT_SAND && !allowSand) {
            return -1;
        }

        outScale[0] = w * sizeJitter;
        outScale[1] = h * sizeJitter;
        return sapling;
    }

    public static long hashTreeCell(int cx, int cz, long seed) {
        return hashCell(cx, cz, seed);
    }

    // =========================================================================
    // EXACT BTA 8.0.1 BIOME SPAWN DENSITIES (MATCHING ChunkDecoratorOverworld)
    // Note: 16x16 chunk / (6x6 cell) = 7.11 candidate cells per chunk.
    // =========================================================================

    private static float getBiomeSpawnProbability(Biome biome) {
        if (biome == Biomes.OVERWORLD_TUNDRA || biome == Biomes.OVERWORLD_LEGACY_TUNDRA
                || biome == Biomes.OVERWORLD_GLACIER || biome == Biomes.OVERWORLD_HELL
                || biome == Biomes.OVERWORLD_LEGACY_DESERT) {
            return 0.0f;
        }
        // Dense forests (matching ChunkDecoratorOverworld +10, +5, +4, +3, +2)
        if (biome == Biomes.OVERWORLD_RAINFOREST) return 0.80f;                                        // ~5.7/chunk
        if (biome == Biomes.OVERWORLD_LEGACY_RAINFOREST) return 0.70f;
        if (biome == Biomes.OVERWORLD_FOREST || biome == Biomes.OVERWORLD_LEGACY_FOREST) return 0.56f; // ~4.0/chunk
        if (biome == Biomes.OVERWORLD_TAIGA || biome == Biomes.OVERWORLD_LEGACY_TAIGA) return 0.56f;   // ~4.0/chunk
        if (biome == Biomes.OVERWORLD_BIRCH_FOREST) return 0.48f;                                      // ~3.4/chunk
        if (biome == Biomes.OVERWORLD_SWAMPLAND) return 0.46f;                                         // ~3.3/chunk
        if (biome == Biomes.OVERWORLD_CAATINGA) return 0.46f;                                          // ~3.3/chunk
        if (biome == Biomes.OVERWORLD_BOREAL_FOREST) return 0.42f;                                     // ~3.0/chunk
        if (biome == Biomes.OVERWORLD_RETRO) return 0.38f;                                             // ~2.7/chunk
        if (biome == Biomes.OVERWORLD_SEASONAL_FOREST) return 0.36f;                                   // ~2.6/chunk
        // Moderate / sparse wooded biomes
        if (biome == Biomes.OVERWORLD_DESERT) return 0.22f;        // Gated strictly to water-adjacent oases!
        if (biome == Biomes.OVERWORLD_OUTBACK_GRASSY) return 0.18f;// ~1.3 Eucalyptus/chunk (noiseOffset)
        if (biome == Biomes.OVERWORLD_SHRUBLAND) return 0.08f;     // ~0.55 Shrubs/chunk (noiseOffset - 2)
        // Open / treeless-feeling biomes (BTA: only `if (rand.nextInt(10) == 0) treeCount = 1` -> ~0.1 trees/chunk!)
        if (biome == Biomes.OVERWORLD_SWAMPLAND_MUDDY) return 0.020f;
        if (biome == Biomes.OVERWORLD_MEADOW
                || biome == Biomes.OVERWORLD_PLAINS
                || biome == Biomes.OVERWORLD_OUTBACK
                || biome == Biomes.OVERWORLD_GRASSLANDS
                || biome == Biomes.OVERWORLD_CAATINGA_PLAINS
                || biome == Biomes.OVERWORLD_LEGACY_SEASONAL_FOREST
                || biome == Biomes.OVERWORLD_LEGACY_SHRUBLAND
                || biome == Biomes.OVERWORLD_LEGACY_SWAMPLAND
                || biome == Biomes.OVERWORLD_LEGACY_SAVANNA
                || biome == Biomes.OVERWORLD_LEGACY_PLAINS) {
            return 0.015f; // ~0.10 trees/chunk (occasional lone tree per ~10 chunks, matching real BTA!)
        }

        String k = (biome.translationKey != null) ? biome.translationKey.toLowerCase() : "";
        if (k.contains("forest") || k.contains("taiga") || k.contains("woods") || k.contains("jungle")
                || k.contains("swamp") || k.contains("cherry") || k.contains("birch")
                || k.contains("rainforest") || k.contains("boreal") || k.contains("grove")
                || k.contains("caatinga")) {
            return 0.40f;
        }
        return 0.0f;
    }

    private static long hashCell(int cx, int cz, long seed) {
        long h = seed ^ (cx * 341873128712L) ^ (cz * 132897987541L);
        return mix64(h);
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static int bitHash(long seed, int x, int y, int z) {
        long h = seed ^ (x * 73856093L) ^ (y * 19349663L) ^ (z * 83492791L);
        h ^= (h >>> 17);
        return (int) (h & 1L);
    }
}
