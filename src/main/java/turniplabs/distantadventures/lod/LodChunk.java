package turniplabs.distantadventures.lod;

import net.minecraft.core.block.Block;
import net.minecraft.core.block.BlockLogic;
import net.minecraft.core.block.BlockLogicSlab;
import net.minecraft.core.block.BlockLogicStairs;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.block.IPainted;
import net.minecraft.core.util.helper.DyeColor;
import net.minecraft.core.util.helper.LightIndexHelper;
import net.minecraft.core.world.World;
import net.minecraft.core.world.biome.Biome;
import net.minecraft.core.world.biome.BiomeTags;
import net.minecraft.core.world.biome.Biomes;
import net.minecraft.core.world.chunk.Chunk;
import net.minecraft.core.world.chunk.ChunkSection;
import net.minecraft.core.world.chunk.reader.ChunkReader;
import net.minecraft.core.world.data.ChunkNibbleArray;
import net.minecraft.core.world.data.ChunkUnsignedByteArray;
import net.minecraft.core.world.generate.chunk.ChunkGeneratorResult;
import net.minecraft.core.world.type.tag.WorldTypeTags;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.color.LodColorResolver;
import turniplabs.distantadventures.lod.procedural.ProceduralTreeSynthesizer;
import turniplabs.distantadventures.lod.texture.BlockTextureRegistry;

import java.util.Arrays;

/**
 * Compact 3D Multi-Span (Vertical RLE Column) LOD Chunk container (16×16 block columns).
 *
 * <p><b>Distant Horizons Inspiration:</b> The vertical run-length-encoded (RLE) column span model
 * and subterranean cave-culling heuristics were conceptually inspired by Distant Horizons'
 * {@code FullDataPointUtil}, {@code ColumnRenderSource}, and {@code FullDataToRenderDataTransformer}.
 * The 64-bit bit-layout, BTA 8.0.1 {@code ChunkSection} / {@code ChunkReader} extraction paths,
 * snow-topped leaf/grass flag preservation, and 2-pass procedural sky-light solver were written
 * clean-room for BTA 8.0.1.</p>
 *
 * <h3>Data Representation</h3>
 * <ul>
 *   <li>Each {@code (x, z)} column stores a top-to-bottom sequence of packed 64-bit vertical spans:
 *       {@code [blockId:14 | meta:8 | minY:8 | maxY:8 | skyLight:4 | blockLight:4 | flags:2 | renderType:2 | transient:1]}
 *       paired with a 24-bit biome-tinted RGB array ({@link #spanColors}).</li>
 *   <li>Preserves multi-story man-made builds, overhangs, arches, bridges, glass windows, leaves,
 *       logs, exact block metadata, real sky/block light, and real-vs-procedural data provenance
 *       ({@link #isRealData}).</li>
 *   <li>Maintains lightweight O(1) 2D surface summaries ({@link #heights}, {@link #isWater},
 *       {@link #blockIds}, {@link #hasSnowCover}) for Layer 3 horizon sampling and fast bounds checks.</li>
 * </ul>
 */
public class LodChunk {
    public final int cx;
    public final int cz;

    /** True when extracted from a real loaded Chunk or saved .mcr file; false when procedurally synthesized. */
    public boolean isRealData = false;

    // Render classification (2 bits, stored at bit 48)
    public static final int RENDER_AIR = 0;
    public static final int RENDER_OPAQUE = 1;
    public static final int RENDER_CUTOUT = 2;
    public static final int RENDER_TRANSLUCENT = 3;

    // Span flags (2 bits, stored at bit 46)
    public static final int SPAN_FLAG_SNOW_COVER = 1 << 0;
    public static final int SPAN_FLAG_WATER_SURFACE = 1 << 1;

    // Bit-packing offsets
    private static final int SHIFT_BLOCK_ID = 0;      // 14 bits (0..16383)
    private static final int SHIFT_META = 14;         // 8 bits  (0..255)
    private static final int SHIFT_MIN_Y = 22;        // 8 bits  (0..255)
    private static final int SHIFT_MAX_Y = 30;        // 8 bits  (0..255)
    private static final int SHIFT_SKY_LIGHT = 38;    // 4 bits  (0..15)
    private static final int SHIFT_BLOCK_LIGHT = 42;  // 4 bits  (0..15)
    private static final int SHIFT_FLAGS = 46;        // 2 bits  (0..3)
    private static final int SHIFT_RENDER_TYPE = 48;  // 2 bits  (0..3)
    private static final long BIT_ICE_PATCH = 1L << 50; // Transient live-chunk undecorated border ice patch flag

    public static long encodeSpan(int blockId, int meta, int minY, int maxY,
                                  int skyLight, int blockLight, int flags, int renderType) {
        return ((long) (blockId & 0x3FFF) << SHIFT_BLOCK_ID)
                | ((long) (meta & 0xFF) << SHIFT_META)
                | ((long) (minY & 0xFF) << SHIFT_MIN_Y)
                | ((long) (maxY & 0xFF) << SHIFT_MAX_Y)
                | ((long) (skyLight & 0xF) << SHIFT_SKY_LIGHT)
                | ((long) (blockLight & 0xF) << SHIFT_BLOCK_LIGHT)
                | ((long) (flags & 0x3) << SHIFT_FLAGS)
                | ((long) (renderType & 0x3) << SHIFT_RENDER_TYPE);
    }

    public static int getBlockId(long span) { return (int) ((span >>> SHIFT_BLOCK_ID) & 0x3FFFL); }
    public static int getMeta(long span) { return (int) ((span >>> SHIFT_META) & 0xFFL); }
    public static int getMinY(long span) { return (int) ((span >>> SHIFT_MIN_Y) & 0xFFL); }
    public static int getMaxY(long span) { return (int) ((span >>> SHIFT_MAX_Y) & 0xFFL); }
    public static int getSkyLight(long span) { return (int) ((span >>> SHIFT_SKY_LIGHT) & 0xFL); }
    public static int getBlockLight(long span) { return (int) ((span >>> SHIFT_BLOCK_LIGHT) & 0xFL); }
    public static int getFlags(long span) { return (int) ((span >>> SHIFT_FLAGS) & 0x3L); }
    public static int getRenderType(long span) { return (int) ((span >>> SHIFT_RENDER_TYPE) & 0x3L); }
    public static boolean isIcePatchFlag(long span) { return (span & BIT_ICE_PATCH) != 0L; }
    public static long withIcePatchFlag(long span) { return span | BIT_ICE_PATCH; }

    public static long withSkyLight(long span, int skyLight) {
        return (span & ~(0xFL << SHIFT_SKY_LIGHT)) | ((long) (skyLight & 0xF) << SHIFT_SKY_LIGHT);
    }

    public static boolean hasSnowCoverFlag(long span) { return (getFlags(span) & SPAN_FLAG_SNOW_COVER) != 0; }
    public static boolean isWaterSurfaceFlag(long span) { return (getFlags(span) & SPAN_FLAG_WATER_SURFACE) != 0; }

    // Packed 3D RLE span storage (colStart[idx] .. colStart[idx+1]-1 for column idx = (z<<4)|x, sorted top-to-bottom)
    public final int[] colStart = new int[257];
    public long[] spans = new long[0];
    public int[] spanColors = new int[0];

    // Fast O(1) 2D surface summary arrays (used by FastTerrainSampler, MultiplaneLodRenderer, bounds)
    public final short[] heights = new short[256];
    public final boolean[] isWater = new boolean[256];
    public final short[] blockIds = new short[256];
    public final boolean[] hasSnowCover = new boolean[256];

    public int minHeight = 256;
    public int maxHeight = 0;
    private volatile int cachedMinSolidY = -1;

    /**
     * Returns the lowest exposed opaque solid surface Y across all 256 columns (including deep ocean seabeds
     * below seaLevel - 32!). Computed lazily once from spans so disk-cached chunks work automatically.
     */
    public int getMinSolidSurfaceY() {
        int cached = this.cachedMinSolidY;
        if (cached >= 0) return cached;
        int minY = this.minHeight;
        long[] sp = this.spans;
        if (sp != null && sp.length > 0) {
            int[] cs = this.colStart;
            for (int col = 0; col < 256; col++) {
                int s0 = cs[col];
                int s1 = cs[col + 1];
                for (int s = s0; s < s1; s++) {
                    if (getRenderType(sp[s]) == RENDER_OPAQUE) {
                        int topY = getMaxY(sp[s]);
                        if (topY < minY) minY = topY;
                        break;
                    }
                }
            }
        }
        int result = Math.max(0, Math.min(255, minY));
        this.cachedMinSolidY = result;
        return result;
    }

    /**
     * Resolves the true ground terrain elevation at column {@code idx = (lz << 4) | lx}, skipping
     * tree leaves ({@link #RENDER_CUTOUT}) and tree trunks ({@link BlockTextureRegistry#PROP_IS_LOG})
     * so Low-Poly and Multiplane horizon meshes never form artificial spikes over forested chunks.
     *
     * @param idx            column index in {@code [0..255]}
     * @param outGroundBlock optional 1-element array receiving the underlying ground block ID (may be null)
     * @return ground surface Y coordinate
     */
    public int getTerrainGroundY(int idx, int[] outGroundBlock) {
        int topBid = this.blockIds[idx] & 0x3FFF;
        int topProps = (topBid > 0) ? BlockTextureRegistry.getBlockProps(topBid) : 0;
        if ((topProps & (BlockTextureRegistry.PROP_IS_LOG | BlockTextureRegistry.PROP_LEAVES)) == 0) {
            if (outGroundBlock != null) outGroundBlock[0] = topBid;
            return this.heights[idx];
        }
        long[] sp = this.spans;
        if (sp != null && sp.length > 0) {
            int s0 = this.colStart[idx];
            int s1 = this.colStart[idx + 1];
            for (int s = s0; s < s1; s++) {
                long span = sp[s];
                int rt = getRenderType(span);
                if (rt == RENDER_AIR || rt == RENDER_CUTOUT) continue;
                int bid = getBlockId(span);
                int props = (bid > 0) ? BlockTextureRegistry.getBlockProps(bid) : 0;
                if ((props & (BlockTextureRegistry.PROP_IS_LOG | BlockTextureRegistry.PROP_LEAVES)) != 0) continue;
                if (outGroundBlock != null) outGroundBlock[0] = bid;
                return getMaxY(span);
            }
        }
        if (outGroundBlock != null) outGroundBlock[0] = topBid;
        return this.heights[idx];
    }

    // Reusable per-thread scratch buffers to keep extraction zero-GC.
    // Sized to 65536 (16 * 16 * 256) — the mathematical maximum possible number of spans in a 16x16x256 chunk,
    // preventing ArrayIndexOutOfBoundsException in dense multi-story torchlit structures!
    private static class ExtractScratch {
        final short[] blockIds = new short[16 * 16 * 256];
        final byte[] metas = new byte[16 * 16 * 256];
        final byte[] skyLight = new byte[16 * 16 * 256];
        final byte[] blockLight = new byte[16 * 16 * 256];
        final long[] tmpSpans = new long[16 * 16 * 256];
        final int[] tmpColors = new int[16 * 16 * 256];
        final int[] bfsQueue = new int[131072]; // Circular ring buffer (power of 2) for O(N) 3D light BFS

        // Reusable per-chunk extraction scratch arrays (eliminates 15+ heap allocations per chunk!)
        final int[] fullBlockOut = new int[2];
        final double[] singleTmp = new double[1];
        final double[] gridTemp = new double[16];
        final double[] gridHum = new double[16];
        final boolean[] gridSnowy = new boolean[16];
        final boolean[] gridFrozenOcean = new boolean[16];
        final int[] quadIceCount = new int[4];
        final int[] quadColdWaterCount = new int[4];
        final int[] quadSnowCount = new int[4];
        final int[] quadBareSnowyGrassCount = new int[4];
        final int[] colTopBlockY = new int[256];
        final int[] colTopLitAirY = new int[256];
        final boolean[] colSnowyAtTop = new boolean[256];
        final boolean[] quadDecoratorMissing = new boolean[4];
        final boolean[] repairIce = new boolean[4];
        final boolean[] repairSnow = new boolean[4];
        final boolean[] patchLoadedIce = new boolean[4];
        final boolean[] secHadLight = new boolean[16];
        final short[][] readerSecBlocks = new short[16][];
        final ChunkUnsignedByteArray[] readerSecData = new ChunkUnsignedByteArray[16];
        final ChunkNibbleArray[] readerSecSky = new ChunkNibbleArray[16];
        final ChunkNibbleArray[] readerSecBlk = new ChunkNibbleArray[16];
    }

    private static final ThreadLocal<ExtractScratch> EXTRACT_SCRATCH = ThreadLocal.withInitial(ExtractScratch::new);

    public LodChunk(int cx, int cz) {
        this.cx = cx;
        this.cz = cz;
    }

    public int getSpanCount(int lx, int lz) {
        int idx = ((lz & 15) << 4) | (lx & 15);
        return colStart[idx + 1] - colStart[idx];
    }

    public int getColStart(int lx, int lz) {
        return colStart[((lz & 15) << 4) | (lx & 15)];
    }

    public int getColEnd(int lx, int lz) {
        return colStart[(((lz & 15) << 4) | (lx & 15)) + 1];
    }

    public static boolean isIgnoredSmallPlant(Block<?> block) {
        return block == null || (BlockTextureRegistry.getBlockProps(block) & BlockTextureRegistry.PROP_IGNORED_SMALL_PLANT) != 0;
    }

    public static boolean isStairsOrSlab(Block<?> b) {
        return b != null && (BlockTextureRegistry.getBlockProps(b) & BlockTextureRegistry.PROP_STAIRS_OR_SLAB) != 0;
    }

    /**
     * Maps BTA stairs & slab blocks (including painted variants) to their full-block modelBlock + metadata
     * so roofs, staircases, walkways, and trim render solidly in LODs with authentic textures and colors.
     */
    public static Block<?> resolveFullBlockVariant(Block<?> block, int rawMeta, int[] outIdMeta) {
        if (block == null) {
            outIdMeta[0] = 0;
            outIdMeta[1] = 0;
            return null;
        }
        BlockLogic logic = block.getLogic();
        if (logic instanceof BlockLogicStairs) {
            Block<?> full = ((BlockLogicStairs) logic).modelBlock;
            if (full != null) {
                int meta = 0;
                if (logic instanceof IPainted && full.getLogic() instanceof IPainted) {
                    try {
                        DyeColor col = ((IPainted) logic).fromMetadata(rawMeta);
                        if (col != null) meta = ((IPainted) full.getLogic()).toMetadata(col);
                    } catch (Throwable ignored) {}
                }
                outIdMeta[0] = full.id();
                outIdMeta[1] = meta & 0xFF;
                return full;
            }
        } else if (logic instanceof BlockLogicSlab) {
            BlockLogicSlab slab = (BlockLogicSlab) logic;
            Block<?> full = slab.modelBlock;
            if (full != null) {
                int meta = slab.modelBlockMetadata;
                if (logic instanceof IPainted && full.getLogic() instanceof IPainted) {
                    try {
                        DyeColor col = ((IPainted) logic).fromMetadata(rawMeta);
                        if (col != null) meta = ((IPainted) full.getLogic()).toMetadata(col);
                    } catch (Throwable ignored) {}
                }
                outIdMeta[0] = full.id();
                outIdMeta[1] = meta & 0xFF;
                return full;
            }
        }
        outIdMeta[0] = block.id();
        outIdMeta[1] = rawMeta & 0xFF;
        return block;
    }

    public static boolean isPathOrFarmland(Block<?> b) {
        return b != null && (BlockTextureRegistry.getBlockProps(b) & BlockTextureRegistry.PROP_PATH_OR_FARMLAND) != 0;
    }

    public static int classifyRenderType(Block<?> b) {
        return (b != null) ? (BlockTextureRegistry.getBlockProps(b) & BlockTextureRegistry.PROP_RENDER_TYPE_MASK) : RENDER_AIR;
    }

    public static boolean isRockBlock(int blockId) {
        return (BlockTextureRegistry.getBlockProps(blockId) & BlockTextureRegistry.PROP_ROCK) != 0;
    }

    public static boolean isSnowyBiome(Biome biome) {
        if (biome == null) return false;
        if (biome.hasTag(BiomeTags.HAS_SURFACE_SNOW)
                || biome == Biomes.OVERWORLD_TUNDRA
                || biome == Biomes.OVERWORLD_TAIGA
                || biome == Biomes.OVERWORLD_GLACIER) {
            return true;
        }
        String tk = biome.translationKey;
        if (tk != null) {
            String ltk = tk.toLowerCase();
            return ltk.contains("tundra") || ltk.contains("taiga") || ltk.contains("glacier");
        }
        return false;
    }

    private static boolean isNeighborChunkPopulated(World world, int ncx, int ncz) {
        try {
            if (!world.isChunkLoaded(ncx, ncz)) return false;
            Chunk nc = world.getChunkFromChunkCoords(ncx, ncz);
            return nc != null && nc.isTerrainPopulated;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Extracts 3D vertical spans from an in-memory BTA Chunk (live client chunk or procedural generator chunk).
     */
    public void extractFrom(Chunk chunk) {
        extractFrom(chunk, true, true);
    }

    public void extractFrom(Chunk chunk, boolean markAsReal) {
        extractFrom(chunk, markAsReal, markAsReal);
    }

    public void extractFrom(Chunk chunk, boolean markAsReal, boolean isLiveLoadedChunk) {
        if (chunk == null) return;
        this.isRealData = markAsReal;
        boolean readRealLight = markAsReal || isLiveLoadedChunk;

        ExtractScratch scratch = EXTRACT_SCRATCH.get();
        ChunkSection[] sections = chunk.getSectionsDirect();
        int maxSec = (sections != null) ? Math.min(15, sections.length - 1) : -1;

        int highestNonEmptySec = -1;
        for (int s = maxSec; s >= 0; s--) {
            if (sections[s] != null && !sections[s].isEmpty() && sections[s].blocks != null) {
                highestNonEmptySec = s;
                break;
            }
        }

        int highestLightSec = Math.min(maxSec, highestNonEmptySec + 1);
        int maxY = Math.min(255, Math.max(LodManager.getInstance().seaLevel + 8, (highestLightSec + 1) * 16 - 1));
        int arrLen = 256 * (maxY + 1);
        Arrays.fill(scratch.blockIds, 0, arrLen, (short) 0);
        Arrays.fill(scratch.metas, 0, arrLen, (byte) 0);
        Arrays.fill(scratch.skyLight, 0, arrLen, (byte) 0);
        Arrays.fill(scratch.blockLight, 0, arrLen, (byte) 0);

        boolean hasAnyRealLight = false;
        boolean[] secHadLight = scratch.secHadLight;
        Arrays.fill(secHadLight, false);

        if (sections != null) {
            for (int s = 0; s <= highestLightSec; s++) {
                ChunkSection sec = sections[s];
                if (sec == null) continue;
                short[] secBlocks = (!sec.isEmpty()) ? sec.blocks : null;
                byte[] secMeta = (secBlocks != null && sec.data != null) ? sec.data.data : null;
                // Procedural ChunkGenerator.generate() output never has valid chunk lighting; ignore raw lightData!
                byte[] secLight = readRealLight ? sec.lightData : null;
                if (secBlocks == null && secLight == null) continue;
                if (secLight != null) secHadLight[s] = true;
                int yBase = s << 4;

                for (int ly = 0; ly < 16; ly++) {
                    int wy = yBase + ly;
                    if (wy > maxY) break;
                    int secRowOff = ly << 8;
                    int dstRowOff = wy << 8;
                    if (secBlocks != null && secRowOff + 256 <= secBlocks.length) {
                        System.arraycopy(secBlocks, secRowOff, scratch.blockIds, dstRowOff, 256);
                    } else if (secBlocks != null) {
                        int n = Math.min(256, secBlocks.length - secRowOff);
                        if (n > 0) System.arraycopy(secBlocks, secRowOff, scratch.blockIds, dstRowOff, n);
                    }
                    if (secMeta != null && secRowOff + 256 <= secMeta.length) {
                        System.arraycopy(secMeta, secRowOff, scratch.metas, dstRowOff, 256);
                    } else if (secMeta != null) {
                        int n = Math.min(256, secMeta.length - secRowOff);
                        if (n > 0) System.arraycopy(secMeta, secRowOff, scratch.metas, dstRowOff, n);
                    }
                    if (secLight != null) {
                        int lim = Math.min(256, secLight.length - secRowOff);
                        for (int xz = 0; xz < lim; xz++) {
                            byte lIdx = secLight[secRowOff | xz];
                            int sl = LightIndexHelper.skyLightFromIndex(lIdx);
                            int bl = LightIndexHelper.blockLightFromIndex(lIdx);
                            int dstIdx = dstRowOff | xz;
                            scratch.skyLight[dstIdx] = (byte) sl;
                            scratch.blockLight[dstIdx] = (byte) bl;
                            if (sl > 0 || bl > 0) hasAnyRealLight = true;
                        }
                    }
                }
            }
            // CRITICAL: Only empty air sections STRICTLY ABOVE highestNonEmptySec get skyLight = 15!
            // BTA omits light arrays on completely dark underground / deep-ocean sections (s <= highestNonEmptySec);
            // filling those with skyLight=15 previously lit up the entire ocean floor below Y = (seaSec * 16)!
            if (hasAnyRealLight) {
                for (int s = highestNonEmptySec + 1; s <= (maxY >> 4); s++) {
                    if (!secHadLight[s]) {
                        int yBase = s << 4;
                        for (int ly = 0; ly < 16; ly++) {
                            int wy = yBase + ly;
                            if (wy > maxY) break;
                            Arrays.fill(scratch.skyLight, wy << 8, (wy + 1) << 8, (byte) 15);
                        }
                    }
                }
            }
        }

        buildSpansFromVolume(scratch, maxY, hasAnyRealLight, chunk.world, isLiveLoadedChunk, null, null);
    }

    /**
     * Ultra-fast direct extraction from a procedural ChunkGeneratorResult (skips ChunkSection allocation,
     * recalcHeightmapAndLightmap, and reuses the already-computed chunk temperature/humidity arrays!).
     */
    public void extractFromGeneratorResult(ChunkGeneratorResult result, World world, double[] chunkTemp, double[] chunkHum) {
        if (result == null) return;
        this.isRealData = false;

        ExtractScratch scratch = EXTRACT_SCRATCH.get();
        int highestNonEmptySec = -1;
        for (int s = 15; s >= 0; s--) {
            short[] blocks = result.getSectionBlocks(s);
            if (blocks != null && blocks.length > 0) {
                highestNonEmptySec = s;
                break;
            }
        }

        int seaLevel = (world != null && world.getWorldType() != null)
                ? world.getWorldType().getOceanY()
                : LodManager.getInstance().seaLevel;
        int maxY = Math.min(255, Math.max(seaLevel + 8, (highestNonEmptySec + 2) * 16 - 1));
        int arrLen = 256 * (maxY + 1);
        Arrays.fill(scratch.blockIds, 0, arrLen, (short) 0);
        Arrays.fill(scratch.metas, 0, arrLen, (byte) 0);
        Arrays.fill(scratch.skyLight, 0, arrLen, (byte) 0);
        Arrays.fill(scratch.blockLight, 0, arrLen, (byte) 0);

        for (int s = 0; s <= highestNonEmptySec; s++) {
            short[] secBlocks = result.getSectionBlocks(s);
            if (secBlocks == null || secBlocks.length == 0) continue;
            int yBase = s << 4;
            int copyLen = Math.min(secBlocks.length, Math.min(4096, arrLen - (yBase << 8)));
            if (copyLen > 0) {
                System.arraycopy(secBlocks, 0, scratch.blockIds, yBase << 8, copyLen);
            }
        }

        buildSpansFromVolume(scratch, maxY, false, world, false, chunkTemp, chunkHum);
    }

    /**
     * Extracts 3D vertical spans from an offline .mcr ChunkReader (Version 1, 2, 3, or Legacy).
     * Reads authentic blocks, block metadata, sky light, and block light directly from disk!
     */
    public boolean extractFromReader(ChunkReader reader, World world) {
        if (reader == null) return false;

        ExtractScratch scratch = EXTRACT_SCRATCH.get();
        short[][] secBlocksArray = scratch.readerSecBlocks;
        ChunkUnsignedByteArray[] secDataArray = scratch.readerSecData;
        ChunkNibbleArray[] secSkyArray = scratch.readerSecSky;
        ChunkNibbleArray[] secBlockLightArray = scratch.readerSecBlk;
        Arrays.fill(secBlocksArray, null);
        Arrays.fill(secDataArray, null);
        Arrays.fill(secSkyArray, null);
        Arrays.fill(secBlockLightArray, null);

        int highestNonEmptySec = -1;
        boolean foundAnyBlocks = false;
        for (int s = 15; s >= 0; s--) {
            short[] blocks = reader.getBlocks(s);
            if (blocks != null && blocks.length > 0) {
                secBlocksArray[s] = blocks;
                secDataArray[s] = reader.getData(s);
                secSkyArray[s] = reader.getSkyLight(s);
                secBlockLightArray[s] = reader.getBlockLight(s);
                if (highestNonEmptySec < 0) highestNonEmptySec = s;
                foundAnyBlocks = true;
            }
        }

        if (!foundAnyBlocks) {
            return false;
        }

        // Also read light arrays in the air section directly above highestNonEmptySec (preserves rooftop/cliff torchlight!)
        int highestLightSec = Math.min(15, highestNonEmptySec + 1);
        for (int s = 0; s <= highestLightSec; s++) {
            if (secBlocksArray[s] == null) {
                secSkyArray[s] = reader.getSkyLight(s);
                secBlockLightArray[s] = reader.getBlockLight(s);
            }
        }

        this.isRealData = true;
        int seaLevel = (world != null && world.getWorldType() != null)
                ? world.getWorldType().getOceanY()
                : LodManager.getInstance().seaLevel;
        int maxY = Math.min(255, Math.max(seaLevel + 8, (highestLightSec + 1) * 16 - 1));
        int arrLen = 256 * (maxY + 1);
        Arrays.fill(scratch.blockIds, 0, arrLen, (short) 0);
        Arrays.fill(scratch.metas, 0, arrLen, (byte) 0);
        Arrays.fill(scratch.skyLight, 0, arrLen, (byte) 0);
        Arrays.fill(scratch.blockLight, 0, arrLen, (byte) 0);

        boolean hasAnyRealLight = false;
        boolean[] secHadSky = scratch.secHadLight;
        Arrays.fill(secHadSky, false);

        for (int s = 0; s <= highestLightSec; s++) {
            short[] secBlocks = secBlocksArray[s];
            ChunkUnsignedByteArray secData = secDataArray[s];
            ChunkNibbleArray secSky = secSkyArray[s];
            ChunkNibbleArray secBlk = secBlockLightArray[s];
            boolean validData = (secBlocks != null && secData != null && secData.isValid());
            boolean validSky = (secSky != null && secSky.isValid());
            boolean validBlk = (secBlk != null && secBlk.isValid());
            if (secBlocks == null && !validSky && !validBlk) continue;
            if (validSky) secHadSky[s] = true;
            int yBase = s << 4;

            for (int ly = 0; ly < 16; ly++) {
                int wy = yBase + ly;
                if (wy > maxY) break;
                int secRowOff = ly << 8;
                int dstRowOff = wy << 8;
                for (int lz = 0; lz < 16; lz++) {
                    int zOff = lz << 4;
                    for (int lx = 0; lx < 16; lx++) {
                        int xz = zOff | lx;
                        int bIdx = secRowOff | xz;
                        int dstIdx = dstRowOff | xz;
                        if (secBlocks != null && bIdx < secBlocks.length) {
                            scratch.blockIds[dstIdx] = (short) (secBlocks[bIdx] & 0x3FFF);
                        }
                        if (validData) {
                            scratch.metas[dstIdx] = (byte) secData.get(lx, ly, lz);
                        }
                        if (validSky) {
                            int sl = secSky.get(lx, ly, lz);
                            scratch.skyLight[dstIdx] = (byte) sl;
                            if (sl > 0) hasAnyRealLight = true;
                        }
                        if (validBlk) {
                            int bl = secBlk.get(lx, ly, lz);
                            scratch.blockLight[dstIdx] = (byte) bl;
                            if (bl > 0) hasAnyRealLight = true;
                        }
                    }
                }
            }
        }

        // CRITICAL: Only empty air sections STRICTLY ABOVE highestNonEmptySec get skyLight = 15!
        // Dark underground / deep-ocean sections (s <= highestNonEmptySec) with omitted SkyLight stay skyLight = 0!
        if (hasAnyRealLight) {
            for (int s = highestNonEmptySec + 1; s <= (maxY >> 4); s++) {
                if (!secHadSky[s]) {
                    int yBase = s << 4;
                    for (int ly = 0; ly < 16; ly++) {
                        int wy = yBase + ly;
                        if (wy > maxY) break;
                        Arrays.fill(scratch.skyLight, wy << 8, (wy + 1) << 8, (byte) 15);
                    }
                }
            }
        }

        buildSpansFromVolume(scratch, maxY, hasAnyRealLight, world, false, null, null);
        return true;
    }

    /**
     * Synthesizes a realistic procedural 3D sky-light & block-light field when chunk lighting hasn't been calculated yet.
     * Uses O(1) BlockTextureRegistry property bitmasks + smart non-opaque BFS seeding (skips 99% of flat terrain/ocean!).
     */
    private static void computeSyntheticLighting(ExtractScratch scratch, int maxY) {
        boolean anyEmissive = false;
        short[] bIds = scratch.blockIds;
        byte[] skyArr = scratch.skyLight;
        byte[] blkArr = scratch.blockLight;

        // 1. Vertical sky-light propagation + emissive block light seeding
        for (int xz = 0; xz < 256; xz++) {
            int sky = 15;
            for (int y = maxY; y >= 0; y--) {
                int idx = (y << 8) | xz;
                int bId = bIds[idx] & 0x3FFF;
                if (bId == 0) {
                    skyArr[idx] = (byte) sky;
                    continue;
                }
                int props = BlockTextureRegistry.getBlockProps(bId);
                int emit = (props >>> BlockTextureRegistry.SHIFT_LIGHT_EMISSION) & 0xF;
                if (emit > 0) {
                    blkArr[idx] = (byte) emit;
                    anyEmissive = true;
                }
                if ((props & BlockTextureRegistry.PROP_IGNORED_SMALL_PLANT) != 0) {
                    skyArr[idx] = (byte) sky;
                } else {
                    int rType = props & BlockTextureRegistry.PROP_RENDER_TYPE_MASK;
                    if (rType == RENDER_OPAQUE && (props & BlockTextureRegistry.PROP_LEAVES) == 0) {
                        skyArr[idx] = 0;
                        sky = 0;
                    } else {
                        // Match BTA's exact light attenuation: water = 3, leaves/ice/glass = 1
                        int atten = ((props & BlockTextureRegistry.PROP_WATER) != 0) ? 3 : 1;
                        sky = Math.max(0, sky - atten);
                        skyArr[idx] = (byte) sky;
                    }
                }
            }
        }

        // 2. O(N) 3D BFS sky-light flood-fill (propagates smoothly 15 -> 14 -> ... -> 1 under overhangs & canopies!)
        int[] queue = scratch.bfsQueue;
        int qMask = queue.length - 1;
        int qHead = 0;
        int qTail = 0;

        for (int y = maxY - 1; y >= 1; y--) {
            int row = y << 8;
            for (int z = 0; z < 16; z++) {
                int zOff = z << 4;
                for (int x = 0; x < 16; x++) {
                    int idx = row | zOff | x;
                    int cur = skyArr[idx] & 0xF;
                    if (cur <= 1) continue;
                    // Only seed voxels bordering a NON-OPAQUE strictly dimmer voxel (eliminates seeding every flat ground air block!)
                    int thresh = cur - 1;
                    boolean hasDimmer = (x > 0 && (skyArr[idx - 1] & 0xF) < thresh && isSkyPassable(bIds[idx - 1] & 0x3FFF))
                            || (x < 15 && (skyArr[idx + 1] & 0xF) < thresh && isSkyPassable(bIds[idx + 1] & 0x3FFF))
                            || (z > 0 && (skyArr[idx - 16] & 0xF) < thresh && isSkyPassable(bIds[idx - 16] & 0x3FFF))
                            || (z < 15 && (skyArr[idx + 16] & 0xF) < thresh && isSkyPassable(bIds[idx + 16] & 0x3FFF))
                            || ((skyArr[idx - 256] & 0xF) < thresh && isSkyPassable(bIds[idx - 256] & 0x3FFF))
                            || ((skyArr[idx + 256] & 0xF) < thresh && isSkyPassable(bIds[idx + 256] & 0x3FFF));
                    if (hasDimmer && (qTail - qHead) < qMask) {
                        queue[qTail++ & qMask] = idx;
                    }
                }
            }
        }

        while (qHead < qTail) {
            int idx = queue[qHead++ & qMask];
            int cur = skyArr[idx] & 0xF;
            if (cur <= 1) continue;
            int y = idx >>> 8;
            int z = (idx >>> 4) & 15;
            int x = idx & 15;

            if (x > 0) qTail = relaxSkyNeighbor(bIds, skyArr, queue, qMask, qHead, qTail, idx - 1, cur);
            if (x < 15) qTail = relaxSkyNeighbor(bIds, skyArr, queue, qMask, qHead, qTail, idx + 1, cur);
            if (z > 0) qTail = relaxSkyNeighbor(bIds, skyArr, queue, qMask, qHead, qTail, idx - 16, cur);
            if (z < 15) qTail = relaxSkyNeighbor(bIds, skyArr, queue, qMask, qHead, qTail, idx + 16, cur);
            if (y > 1) qTail = relaxSkyNeighbor(bIds, skyArr, queue, qMask, qHead, qTail, idx - 256, cur);
            if (y < maxY - 1) qTail = relaxSkyNeighbor(bIds, skyArr, queue, qMask, qHead, qTail, idx + 256, cur);
        }

        // 3. O(N) 3D BFS block-light flood-fill if chunk contains surface lava / emissive blocks
        if (anyEmissive) {
            qHead = 0;
            qTail = 0;
            for (int y = maxY - 1; y >= 1; y--) {
                int row = y << 8;
                for (int xz = 0; xz < 256; xz++) {
                    int idx = row | xz;
                    if ((blkArr[idx] & 0xF) > 1 && (qTail - qHead) < qMask) {
                        queue[qTail++ & qMask] = idx;
                    }
                }
            }
            while (qHead < qTail) {
                int idx = queue[qHead++ & qMask];
                int cur = blkArr[idx] & 0xF;
                if (cur <= 1) continue;
                int y = idx >>> 8;
                int z = (idx >>> 4) & 15;
                int x = idx & 15;
                int nextBlk = cur - 1;
                if (x > 0) qTail = relaxBlkNeighbor(bIds, blkArr, queue, qMask, qHead, qTail, idx - 1, nextBlk);
                if (x < 15) qTail = relaxBlkNeighbor(bIds, blkArr, queue, qMask, qHead, qTail, idx + 1, nextBlk);
                if (z > 0) qTail = relaxBlkNeighbor(bIds, blkArr, queue, qMask, qHead, qTail, idx - 16, nextBlk);
                if (z < 15) qTail = relaxBlkNeighbor(bIds, blkArr, queue, qMask, qHead, qTail, idx + 16, nextBlk);
                if (y > 1) qTail = relaxBlkNeighbor(bIds, blkArr, queue, qMask, qHead, qTail, idx - 256, nextBlk);
                if (y < maxY - 1) qTail = relaxBlkNeighbor(bIds, blkArr, queue, qMask, qHead, qTail, idx + 256, nextBlk);
            }
        }
    }

    private static boolean isSkyPassable(int bId) {
        return bId == 0 || (BlockTextureRegistry.getBlockProps(bId) & BlockTextureRegistry.PROP_RENDER_TYPE_MASK) != RENDER_OPAQUE;
    }

    private static int relaxSkyNeighbor(short[] bIds, byte[] skyArr, int[] queue, int qMask, int qHead, int qTail, int nIdx, int srcSky) {
        int bId = bIds[nIdx] & 0x3FFF;
        int atten = 1;
        if (bId != 0) {
            int props = BlockTextureRegistry.getBlockProps(bId);
            if ((props & BlockTextureRegistry.PROP_RENDER_TYPE_MASK) == RENDER_OPAQUE) return qTail;
            if ((props & BlockTextureRegistry.PROP_WATER) != 0) atten = 3;
        }
        int nextSky = srcSky - atten;
        if (nextSky > (skyArr[nIdx] & 0xF)) {
            skyArr[nIdx] = (byte) nextSky;
            if (nextSky > 1 && (qTail - qHead) < qMask) {
                queue[qTail++ & qMask] = nIdx;
            }
        }
        return qTail;
    }

    private static int relaxBlkNeighbor(short[] bIds, byte[] blkArr, int[] queue, int qMask, int qHead, int qTail, int nIdx, int nextBlk) {
        int bId = bIds[nIdx] & 0x3FFF;
        if (bId != 0 && (BlockTextureRegistry.getBlockProps(bId) & BlockTextureRegistry.PROP_RENDER_TYPE_MASK) == RENDER_OPAQUE) {
            return qTail;
        }
        if (nextBlk > (blkArr[nIdx] & 0xF)) {
            blkArr[nIdx] = (byte) nextBlk;
            if (nextBlk > 1 && (qTail - qHead) < qMask) {
                queue[qTail++ & qMask] = nIdx;
            }
        }
        return qTail;
    }

    /**
     * Converts the 16x16x(maxY+1) voxel volume in scratch into compact top-to-bottom 3D RLE spans.
     */
    private void buildSpansFromVolume(ExtractScratch scratch, int maxY, boolean hasRealLight, World world,
                                      boolean isLiveLoadedChunk, double[] precomputedTemp, double[] precomputedHum) {
        if (!hasRealLight) {
            computeSyntheticLighting(scratch, maxY);
        }

        int seaLevel = (world != null && world.getWorldType() != null)
                ? world.getWorldType().getOceanY()
                : LodManager.getInstance().seaLevel;
        int seaTopY = Math.max(1, seaLevel - 1);
        int caveCullY = Math.max(4, seaLevel - 6);
        int worldXBase = cx << 4;
        int worldZBase = cz << 4;
        LodColorResolver colorResolver = LodColorResolver.getInstance();

        int stoneId = (Blocks.STONE != null) ? Blocks.STONE.id() : 1;
        int waterId = (Blocks.FLUID_WATER_STILL != null) ? Blocks.FLUID_WATER_STILL.id() : 9;
        int iceId = (Blocks.ICE != null) ? Blocks.ICE.id() : 79;
        int layerSnowId = (Blocks.LAYER_SNOW != null) ? Blocks.LAYER_SNOW.id() : -1;

        int totalSpans = 0;
        int minH = 256;
        int maxH = 0;

        int[] fullBlockOut = scratch.fullBlockOut;

        // Fast 4x4 biome/temp/humidity cache (reuses precomputed arrays when available, zero heap allocation!)
        double[] gridTemp = scratch.gridTemp;
        double[] gridHum = scratch.gridHum;
        boolean[] gridSnowy = scratch.gridSnowy;
        boolean[] gridFrozenOcean = scratch.gridFrozenOcean;
        Arrays.fill(gridTemp, 0.5);
        Arrays.fill(gridHum, 0.5);
        Arrays.fill(gridSnowy, false);
        Arrays.fill(gridFrozenOcean, false);
        boolean endlessSnowWorld = world != null && world.getWorldType() != null
                && world.getWorldType().hasTag(WorldTypeTags.ENDLESS_SNOW);
        if (endlessSnowWorld) {
            Arrays.fill(gridSnowy, true);
            Arrays.fill(gridFrozenOcean, true);
        }
        if (world != null && world.getBiomeProvider() != null) {
            double[] singleTmp = scratch.singleTmp;
            net.minecraft.core.world.biome.provider.BiomeProvider bp = world.getBiomeProvider();
            for (int bz = 0; bz < 4; bz++) {
                int lz = (bz << 2) + 2;
                int swz = worldZBase + lz;
                for (int bx = 0; bx < 4; bx++) {
                    int lx = (bx << 2) + 2;
                    int swx = worldXBase + lx;
                    int gIdx = (bz << 2) | bx;
                    try {
                        double t, h;
                        int thIdx = (lx << 4) | lz;
                        if (precomputedTemp != null && thIdx < precomputedTemp.length) {
                            t = precomputedTemp[thIdx];
                        } else {
                            t = bp.getTemperatures(singleTmp, swx, swz, 1, 1)[0];
                        }
                        if (precomputedHum != null && thIdx < precomputedHum.length) {
                            h = precomputedHum[thIdx];
                        } else {
                            h = bp.getHumidities(singleTmp, swx, swz, 1, 1)[0];
                        }
                        Biome b = bp.getBiome(swx, seaLevel, swz);
                        gridTemp[gIdx] = t;
                        gridHum[gIdx] = h;
                        gridSnowy[gIdx] = endlessSnowWorld || isSnowyBiome(b);
                        gridFrozenOcean[gIdx] = endlessSnowWorld
                                || (b != null && (b.hasTag(BiomeTags.HAS_SURFACE_ICE) || b == Biomes.OVERWORLD_GLACIER));
                    } catch (Throwable ignored) {}
                }
            }
        }

        // Pre-pass: inspect the 4 exact BTA ChunkDecorator (x+8, z+8) 8x8 quadrants to detect any quadrant
        // left undecorated at the border of loaded chunks (eliminates 8-block water gaps & alternating 8-block stripes!).
        int[] quadIceCount = scratch.quadIceCount;
        int[] quadColdWaterCount = scratch.quadColdWaterCount;
        int[] quadSnowCount = scratch.quadSnowCount;
        int[] quadBareSnowyGrassCount = scratch.quadBareSnowyGrassCount;
        Arrays.fill(quadIceCount, 0);
        Arrays.fill(quadColdWaterCount, 0);
        Arrays.fill(quadSnowCount, 0);
        Arrays.fill(quadBareSnowyGrassCount, 0);
        int[] colTopBlockY = scratch.colTopBlockY;
        int[] colTopLitAirY = scratch.colTopLitAirY;
        boolean[] colSnowyAtTop = scratch.colSnowyAtTop;

        boolean isProcedural = !isRealData && !isLiveLoadedChunk;
        short[] bIds = scratch.blockIds;
        byte[] skyArr = scratch.skyLight;
        byte[] blkArr = scratch.blockLight;
        int dirtId = (Blocks.DIRT != null) ? Blocks.DIRT.id() : -1;

        for (int z = 0; z < 16; z++) {
            int bz = z >> 2;
            int qz = (z >> 3) << 1;
            for (int x = 0; x < 16; x++) {
                int colIdx = (z << 4) | x;
                int gIdx = (bz << 2) | (x >> 2);
                int q = qz | (x >> 3);

                int topBlockY = -1;
                int topLitAirY = -1;
                int topBlockId = 0;
                int topProps = 0;
                for (int y = maxY; y >= 1; y--) {
                    int volIdx = (y << 8) | colIdx;
                    int bId = bIds[volIdx] & 0x3FFF;
                    if (bId > 0) {
                        int props = BlockTextureRegistry.getBlockProps(bId);
                        if (bId == layerSnowId || (props & BlockTextureRegistry.PROP_RENDER_TYPE_MASK) != RENDER_AIR) {
                            topBlockY = y;
                            topBlockId = bId;
                            topProps = props;
                            break;
                        }
                    }
                    if (topLitAirY < 0 && (blkArr[volIdx] & 0xF) > 0) {
                        topLitAirY = y;
                    }
                }
                colTopBlockY[colIdx] = topBlockY;
                colTopLitAirY[colIdx] = topLitAirY;

                boolean snowyAtTop = gridSnowy[gIdx];
                if (!snowyAtTop && topBlockY > seaLevel + 10 && world != null && world.getBiomeProvider() != null) {
                    try {
                        Biome highB = world.getBiomeProvider().getBiome(worldXBase + x, topBlockY, worldZBase + z);
                        snowyAtTop = isSnowyBiome(highB);
                    } catch (Throwable ignored) {}
                }
                colSnowyAtTop[colIdx] = snowyAtTop;

                if (topBlockId == 0 || topBlockY < 1) continue;

                // Protect torch-lit / player-melted areas (blockLight > 0 at surface or directly above)
                int surfBl = blkArr[(topBlockY << 8) | colIdx] & 0xF;
                int aboveBl = (topBlockY < maxY) ? (blkArr[((topBlockY + 1) << 8) | colIdx] & 0xF) : 0;
                boolean unlitSurface = (surfBl == 0 && aboveBl == 0);

                if (topBlockId == layerSnowId || (topProps & BlockTextureRegistry.PROP_SNOW) != 0) {
                    quadSnowCount[q]++;
                } else if ((topProps & BlockTextureRegistry.PROP_ICE) != 0) {
                    quadIceCount[q]++;
                } else if (unlitSurface && topBlockY >= seaTopY - 1 && topBlockY <= seaTopY + 1
                        && (topProps & BlockTextureRegistry.PROP_WATER) != 0 && gridFrozenOcean[gIdx]) {
                    quadColdWaterCount[q]++;
                } else if (unlitSurface && topBlockY >= seaTopY && snowyAtTop
                        && ((topProps & BlockTextureRegistry.PROP_GRASS) != 0 || topBlockId == dirtId)) {
                    quadBareSnowyGrassCount[q]++;
                }
            }
        }

        // Exact BTA decorator ownership per 8x8 quadrant for live loaded chunks (main thread only!):
        boolean[] quadDecoratorMissing = scratch.quadDecoratorMissing;
        if (isLiveLoadedChunk && world != null) {
            quadDecoratorMissing[0] = !isNeighborChunkPopulated(world, cx - 1, cz - 1);
            quadDecoratorMissing[1] = !isNeighborChunkPopulated(world, cx,     cz - 1);
            quadDecoratorMissing[2] = !isNeighborChunkPopulated(world, cx - 1, cz);
            quadDecoratorMissing[3] = !isRealData;
        } else {
            Arrays.fill(quadDecoratorMissing, false);
        }

        boolean[] repairIce = scratch.repairIce;
        boolean[] repairSnow = scratch.repairSnow;
        boolean[] patchLoadedIce = scratch.patchLoadedIce;
        for (int q = 0; q < 4; q++) {
            boolean quadHasAnyDeco = (quadIceCount[q] > 0) || (quadSnowCount[q] > 0);
            boolean undecoratedIceQuad = (quadIceCount[q] == 0) && (quadColdWaterCount[q] >= 1);
            boolean undecoratedSnowQuad = (quadSnowCount[q] == 0)
                    && (quadBareSnowyGrassCount[q] >= 4 || (!quadHasAnyDeco && quadBareSnowyGrassCount[q] >= 1));
            repairIce[q] = isProcedural || undecoratedIceQuad;
            repairSnow[q] = isProcedural || undecoratedSnowQuad;
            patchLoadedIce[q] = isLiveLoadedChunk && quadDecoratorMissing[q] && undecoratedIceQuad;
        }

        for (int z = 0; z < 16; z++) {
            int bz = z >> 2;
            int qz = (z >> 3) << 1;
            for (int x = 0; x < 16; x++) {
                int colIdx = (z << 4) | x;
                int wx = worldXBase + x;
                int wz = worldZBase + z;
                colStart[colIdx] = totalSpans;

                int gIdx = (bz << 2) | (x >> 2);
                int q = qz | (x >> 3);
                double temp = gridTemp[gIdx];
                double hum = gridHum[gIdx];
                boolean biomeIsSnowy = colSnowyAtTop[colIdx];
                boolean biomeIsFrozenOcean = gridFrozenOcean[gIdx];
                boolean shouldRepairIce = repairIce[q];
                boolean shouldRepairSnow = repairSnow[q];
                boolean shouldPatchIce = patchLoadedIce[q];

                int topBlockY = colTopBlockY[colIdx];
                int topLitAirY = colTopLitAirY[colIdx];

                // If column is completely empty (open ocean fallback)
                if (topBlockY < 1) {
                    int wCol = colorResolver.getWaterTintColor(world, wx, wz);
                    boolean frozen = biomeIsFrozenOcean;
                    int bId = frozen ? iceId : waterId;
                    int colVal = frozen ? LodColorResolver.COLOR_ICE : wCol;
                    long span = encodeSpan(bId, 0, Math.max(1, seaTopY - 4), seaTopY, 15, 0,
                            SPAN_FLAG_WATER_SURFACE, RENDER_TRANSLUCENT);
                    scratch.tmpSpans[totalSpans] = span;
                    scratch.tmpColors[totalSpans] = colVal;
                    totalSpans++;

                    heights[colIdx] = (short) seaTopY;
                    isWater[colIdx] = true;
                    blockIds[colIdx] = (short) bId;
                    hasSnowCover[colIdx] = false;
                    if (seaTopY < minH) minH = seaTopY;
                    if (seaTopY > maxH) maxH = seaTopY;
                    continue;
                }

                boolean seenOpaqueGround = false;
                boolean pendingSnow = false;
                int surfaceY = 0;
                int surfaceBid = 0;
                boolean surfaceIsWater = false;
                boolean surfaceSnow = false;

                // Current RLE run being built (top-to-bottom)
                boolean hasCur = false;
                int curBlockId = 0;
                int curMeta = 0;
                int curMaxY = 0;
                int curMinY = 0;
                int curSky = 15;
                int curBlk = 0;
                int curFlags = 0;
                int curRenderType = RENDER_AIR;
                int curColor = 0;
                boolean curIcePatch = false;

                int scanBottomY = 1;
                int scanTopY = Math.max(topBlockY, topLitAirY);
                int colSpanStart = totalSpans;
                // Per-column single-entry color cache avoids redundant getBlockColor() across vertical runs of identical blocks
                int cachedColorBid = -1;
                int cachedColorMeta = -1;
                int cachedColorFlags = -1;
                int cachedColorVal = 0;

                for (int y = scanTopY; y >= scanBottomY; y--) {
                    int volIdx = (y << 8) | colIdx;
                    int rawId = bIds[volIdx] & 0x3FFF;
                    int rawMeta = scratch.metas[volIdx] & 0xFF;
                    int sl = skyArr[volIdx] & 0xF;
                    int bl = blkArr[volIdx] & 0xF;

                    // Thin snow layer: tag the solid block directly beneath with snow cover
                    if (rawId == layerSnowId && layerSnowId > 0) {
                        pendingSnow = true;
                        continue;
                    }

                    int rawProps = (rawId > 0) ? BlockTextureRegistry.getBlockProps(rawId) : 0;
                    int rType = rawProps & BlockTextureRegistry.PROP_RENDER_TYPE_MASK;

                    // Cave culling (DH FullDataToRenderDataTransformer parity):
                    // Pitch-black sealed underground cavities beneath opaque surface get merged into rock above.
                    // For real chunks with full cross-chunk vanilla lighting, also cull deep sealed mountain caves (y < surfaceY - 16).
                    if (rType == RENDER_AIR) {
                        int effCaveCullY = (hasRealLight && surfaceY > 0) ? Math.max(caveCullY, surfaceY - 16) : caveCullY;
                        if (seenOpaqueGround && y < effCaveCullY && sl == 0 && bl == 0) {
                            if (hasCur && curRenderType == RENDER_OPAQUE) {
                                curMinY = y;
                            }
                            continue;
                        }
                        // Above topBlockY: open sky always has skyLight = 15; only emit air spans if blockLight > 0
                        // (or if we've already started a lit air column above ground, keep continuity down to topBlockY!)
                        int airSky = (y > topBlockY) ? 15 : sl;
                        if (y > topBlockY && bl == 0 && !hasCur) {
                            continue;
                        }
                        int aId = 0;
                        int aMeta = 0;
                        int aFlags = 0;
                        int aCol = 0;
                        if (hasCur && curRenderType == RENDER_AIR && curSky == airSky && curBlk == bl && curMinY == y + 1) {
                            curMinY = y;
                        } else {
                            if (hasCur) {
                                long enc = encodeSpan(curBlockId, curMeta, curMinY, curMaxY, curSky, curBlk, curFlags, curRenderType);
                                scratch.tmpSpans[totalSpans] = curIcePatch ? withIcePatchFlag(enc) : enc;
                                scratch.tmpColors[totalSpans] = curColor;
                                totalSpans++;
                            }
                            hasCur = true;
                            curBlockId = aId;
                            curMeta = aMeta;
                            curMaxY = y;
                            curMinY = y;
                            curSky = airSky;
                            curBlk = bl;
                            curFlags = aFlags;
                            curRenderType = RENDER_AIR;
                            curColor = aCol;
                            curIcePatch = false;
                        }
                        continue;
                    }

                    // Non-air block! Replace stairs & slabs with their full-block modelBlock + color metadata!
                    int effectiveId = rawId;
                    int effectiveMeta = rawMeta;
                    int props = rawProps;
                    Block<?> block = (rawId < Blocks.blocksList.length) ? Blocks.blocksList[rawId] : null;
                    if (block == null) continue;
                    if ((rawProps & BlockTextureRegistry.PROP_STAIRS_OR_SLAB) != 0) {
                        block = resolveFullBlockVariant(block, rawMeta, fullBlockOut);
                        if (block == null) continue;
                        effectiveId = fullBlockOut[0];
                        effectiveMeta = fullBlockOut[1];
                        props = BlockTextureRegistry.getBlockProps(effectiveId);
                    }
                    int flags = 0;

                    boolean isWaterBlk = (props & BlockTextureRegistry.PROP_WATER) != 0;
                    boolean isIceBlk = (props & BlockTextureRegistry.PROP_ICE) != 0;
                    boolean isLeafBlk = (props & BlockTextureRegistry.PROP_LEAVES) != 0;
                    boolean isGrassBlk = (props & BlockTextureRegistry.PROP_GRASS) != 0;

                    int aboveBlkLight = (y < maxY) ? (blkArr[((y + 1) << 8) | colIdx] & 0xF) : 0;
                    boolean unlitAtSurface = (bl == 0 && aboveBlkLight == 0);

                    if (pendingSnow && !isWaterBlk) {
                        flags |= SPAN_FLAG_SNOW_COVER;
                        pendingSnow = false;
                    } else if (!seenOpaqueGround && shouldRepairSnow && biomeIsSnowy && isGrassBlk && y >= seaTopY && unlitAtSurface && y == topBlockY) {
                        // Procedural or undecorated 8x8 border quadrant in snowy biome: apply snow cover cleanly
                        flags |= SPAN_FLAG_SNOW_COVER;
                    } else {
                        pendingSnow = false;
                    }

                    // Sea-level ocean water / frozen ocean ice marker (for horizon transition blending & surface summary)
                    boolean exposedToAirAbove = !hasCur || curRenderType == RENDER_AIR;
                    boolean isSeaWaterSurface = (y >= seaTopY - 1 && y <= seaTopY + 1)
                            && (isWaterBlk || (!seenOpaqueGround && isIceBlk))
                            && exposedToAirAbove;
                    boolean markSpanAsIcePatch = false;
                    if (isSeaWaterSurface) {
                        flags |= SPAN_FLAG_WATER_SURFACE;
                        // Procedural chunks OR undecorated 8x8 border quadrants (BTA's (x+8, z+8) decorator offset):
                        // freeze open-sky, unlit sea-level water into translucent Blocks.ICE in frozen biomes!
                        if (shouldRepairIce && isWaterBlk && biomeIsFrozenOcean && unlitAtSurface && y == topBlockY && Blocks.ICE != null) {
                            block = Blocks.ICE;
                            effectiveId = iceId;
                            effectiveMeta = 0;
                            props = BlockTextureRegistry.getBlockProps(iceId);
                            isWaterBlk = false;
                            isIceBlk = true;
                            markSpanAsIcePatch = shouldPatchIce;
                        }
                    }

                    // Resolve albedo / biome tint color for this block (with vertical run cache!)
                    int blkColor;
                    if (!isGrassBlk && effectiveId == cachedColorBid && effectiveMeta == cachedColorMeta && flags == cachedColorFlags) {
                        blkColor = cachedColorVal;
                    } else {
                        if ((flags & SPAN_FLAG_SNOW_COVER) != 0 && !isLeafBlk) {
                            blkColor = LodColorResolver.COLOR_SNOW;
                        } else if (block == Blocks.ICE) {
                            blkColor = LodColorResolver.COLOR_ICE;
                        } else if (isWaterBlk) {
                            // Quantize water tint gently (8-step RGB) so flat oceans greedy-mesh into huge low-poly quads!
                            blkColor = colorResolver.getWaterTintColorQuantized(world, temp, hum);
                        } else {
                            blkColor = colorResolver.getBlockColor(block, world, wx, y, wz, effectiveMeta, temp, hum);
                            if (isGrassBlk) {
                                // Gentle 5-bit quantization on grass keeps Perlin variation while boosting top-face greedy merging!
                                blkColor &= 0xF8F8F8;
                            }
                        }
                        if (!isGrassBlk) {
                            cachedColorBid = effectiveId;
                            cachedColorMeta = effectiveMeta;
                            cachedColorFlags = flags;
                            cachedColorVal = blkColor;
                        }
                    }

                    // Light value for this block:
                    // Inside opaque/cutout/translucent blocks in MC, lightData[y] can be 0 or attenuated;
                    // inherit surface light from the non-opaque voxel directly above (y+1) and block emission!
                    int spanSky = sl;
                    int spanBlk = bl;
                    if (y < maxY) {
                        int aboveIdx = ((y + 1) << 8) | colIdx;
                        int aboveId = bIds[aboveIdx] & 0x3FFF;
                        if (aboveId == 0 || (BlockTextureRegistry.getBlockProps(aboveId) & BlockTextureRegistry.PROP_RENDER_TYPE_MASK) != RENDER_OPAQUE) {
                            int aboveSky = skyArr[aboveIdx] & 0xF;
                            int aboveBlk = blkArr[aboveIdx] & 0xF;
                            if (!isWaterBlk && hasCur && curMinY == y + 1 && curRenderType != RENDER_OPAQUE) {
                                aboveSky = Math.max(aboveSky, curSky);
                                aboveBlk = Math.max(aboveBlk, curBlk);
                            }
                            if (rType == RENDER_OPAQUE) {
                                spanSky = Math.max(spanSky, aboveSky);
                                spanBlk = Math.max(spanBlk, aboveBlk);
                            } else if (!isWaterBlk && spanSky == 0 && aboveSky > 0) {
                                spanSky = Math.max(0, aboveSky - 1);
                            }
                        }
                    } else {
                        spanSky = 15;
                    }
                    int emit = (props >>> BlockTextureRegistry.SHIFT_LIGHT_EMISSION) & 0xF;
                    if (emit > spanBlk) {
                        spanBlk = emit;
                    }

                    // Record surface summary (first non-leaf ground or sea-level water encountered)
                    if (surfaceY == 0 && !isLeafBlk) {
                        surfaceY = y;
                        surfaceBid = effectiveId;
                        surfaceIsWater = isSeaWaterSurface;
                        surfaceSnow = (flags & SPAN_FLAG_SNOW_COVER) != 0 || (props & BlockTextureRegistry.PROP_SNOW) != 0;
                    }
                    if (rType == RENDER_OPAQUE && !isLeafBlk) {
                        seenOpaqueGround = true;
                    }

                    // Merge vertically if identical properties (RLE!)
                    // Collapse deep submerged water columns (flags == 0) across skyLight attenuation steps into 1 span
                    // keeping the bottom voxel's exact skyLight for the seabed beneath (cuts ocean span count by ~4x!)
                    boolean canMergeSubmergedWater = isWaterBlk && flags == 0
                            && hasCur && curMinY == y + 1
                            && curRenderType == RENDER_TRANSLUCENT
                            && curBlockId == effectiveId
                            && curMeta == effectiveMeta
                            && curFlags == 0
                            && curColor == blkColor
                            && curBlk == spanBlk
                            && curIcePatch == markSpanAsIcePatch;
                    boolean canMerge = canMergeSubmergedWater || (hasCur
                            && curMinY == y + 1
                            && curRenderType == rType
                            && curBlockId == effectiveId
                            && curMeta == effectiveMeta
                            && curFlags == flags
                            && curColor == blkColor
                            && curSky == spanSky
                            && curBlk == spanBlk
                            && curIcePatch == markSpanAsIcePatch);

                    if (canMerge) {
                        curMinY = y;
                        if (canMergeSubmergedWater) {
                            curSky = spanSky; // Preserve exact bottom-most water skyLight directly above seabed
                        }
                    } else {
                        if (hasCur) {
                            long enc = encodeSpan(curBlockId, curMeta, curMinY, curMaxY, curSky, curBlk, curFlags, curRenderType);
                            scratch.tmpSpans[totalSpans] = curIcePatch ? withIcePatchFlag(enc) : enc;
                            scratch.tmpColors[totalSpans] = curColor;
                            totalSpans++;
                        }
                        hasCur = true;
                        curBlockId = effectiveId;
                        curMeta = effectiveMeta;
                        curMaxY = y;
                        curMinY = y;
                        curSky = spanSky;
                        curBlk = spanBlk;
                        curFlags = flags;
                        curRenderType = rType;
                        curColor = blkColor;
                        curIcePatch = markSpanAsIcePatch;
                    }

                    // Early stop: once we are solidly below caveCullY with zero light and opaque rock,
                    // extend this span to y=1 and break — saves tons of memory & CPU!
                    if (seenOpaqueGround && rType == RENDER_OPAQUE && y <= caveCullY && sl == 0 && bl == 0) {
                        // Make sure the next 2 blocks down are also opaque (avoid cutting off a lit underground hall at caveCullY)
                        boolean solidBelow = true;
                        for (int cy = y - 1; cy >= Math.max(1, y - 3); cy--) {
                            int cIdx = (cy << 8) | colIdx;
                            int cId = bIds[cIdx] & 0x3FFF;
                            if (cId == 0 || (BlockTextureRegistry.getBlockProps(cId) & BlockTextureRegistry.PROP_RENDER_TYPE_MASK) != RENDER_OPAQUE) {
                                if ((skyArr[cIdx] & 0xF) > 0 || (blkArr[cIdx] & 0xF) > 0) {
                                    solidBelow = false;
                                    break;
                                }
                            }
                        }
                        if (solidBelow) {
                            curMinY = 1;
                            break;
                        }
                    }
                }

                if (hasCur) {
                    long enc = encodeSpan(curBlockId, curMeta, curMinY, curMaxY, curSky, curBlk, curFlags, curRenderType);
                    scratch.tmpSpans[totalSpans] = curIcePatch ? withIcePatchFlag(enc) : enc;
                    scratch.tmpColors[totalSpans] = curColor;
                    totalSpans++;
                }

                // Ensure at least 1 span exists in every column
                if (totalSpans == colSpanStart) {
                    int wCol = colorResolver.getWaterTintColor(world, wx, wz);
                    scratch.tmpSpans[totalSpans] = encodeSpan(waterId, 0, Math.max(1, seaTopY - 4), seaTopY, 15, 0,
                            SPAN_FLAG_WATER_SURFACE, RENDER_TRANSLUCENT);
                    scratch.tmpColors[totalSpans] = wCol;
                    totalSpans++;
                    surfaceY = seaTopY;
                    surfaceIsWater = true;
                    surfaceBid = waterId;
                }

                if (surfaceY <= 0) {
                    surfaceY = topBlockY;
                    for (int s = colSpanStart; s < totalSpans; s++) {
                        if (getRenderType(scratch.tmpSpans[s]) != RENDER_AIR) {
                            surfaceBid = getBlockId(scratch.tmpSpans[s]);
                            break;
                        }
                    }
                }

                heights[colIdx] = (short) surfaceY;
                isWater[colIdx] = surfaceIsWater;
                blockIds[colIdx] = (short) surfaceBid;
                hasSnowCover[colIdx] = surfaceSnow;

                if (surfaceY < minH) minH = surfaceY;
                if (surfaceY > maxH) maxH = surfaceY;
            }
        }

        colStart[256] = totalSpans;
        this.spans = Arrays.copyOf(scratch.tmpSpans, totalSpans);
        this.spanColors = Arrays.copyOf(scratch.tmpColors, totalSpans);
        this.minHeight = minH;
        this.maxHeight = maxH;
        this.cachedMinSolidY = -1;
    }

    /**
     * Synthesizes authentic BTA multi-species 3D tree spans directly into the chunk's
     * vertical span representation for procedural chunks via ProceduralTreeSynthesizer.
     */
    public void synthesizeProceduralTrees(World world) {
        ProceduralTreeSynthesizer.synthesize(this, world);
    }
}
