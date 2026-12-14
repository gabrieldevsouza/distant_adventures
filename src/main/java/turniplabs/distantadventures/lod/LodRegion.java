package turniplabs.distantadventures.lod;

import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.shader.Shader;
import net.minecraft.core.block.Blocks;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL41;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.shader.LodSolidShader;
import turniplabs.distantadventures.lod.texture.BlockTextureRegistry;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Spatial 8×8 chunk LOD region (128×128 blocks) performing 3D Vertical-Span (RLE) greedy meshing
 * and GPU buffer lifecycle management.
 *
 * <p><b>Distant Horizons Inspiration:</b> Single-pass top-to-bottom neighbor interval subtraction
 * (solving concavity curtains and overhangs cleanly), air/water-immune dominant surface voting when
 * downsampling, and 6-direction greedy meshing were conceptually inspired by Distant Horizons'
 * {@code ColumnBox} and quad-builder architecture. The entire implementation—including lock-free
 * {@code AtomicReferenceArray} chunk grids, dual solid/translucent masks for seamless water handoff,
 * deterministic {@code MemoryUtil} off-heap staging, and BTA 8.0.1 {@code uBlockLut} /
 * {@code FLAG_TINT_NON_TOP} snow-leaf handling—was written clean-room.</p>
 *
 * <h3>Key Architecture Features</h3>
 * <ul>
 *   <li><b>Lock-free chunk storage:</b> Flat 64-slot {@link AtomicReferenceArray} indexed by
 *       {@code (lz << 3) | lx} with zero map/boxing overhead.</li>
 *   <li><b>Full 6-direction greedy meshing:</b> 2D greedy top faces for opaque ground, seabed,
 *       tree canopies, water, and ice; 1D horizontal {@link RunMerger} for secondary top faces,
 *       all underside faces (-Y), and all 4 cardinal walls (N/S/W/E)—cutting vertex counts 50–80%.</li>
 *   <li><b>3-tier LOD steps with hysteresis:</b> Step 1 (128×128), Step 2 (64×64), Step 4 (32×32)
 *       plus cross-region 1-block neighbor halo sampling and {@code meshedNeighborMask} tracking.</li>
 *   <li><b>Dual solid &amp; translucent culling masks:</b> Tracks {@code loadedChunkMask} and
 *       {@code loadedTranslucentMask} independently so opaque terrain and translucent water hand
 *       off to vanilla BTA without border water tint mismatches or double-blended seams.</li>
 * </ul>
 */
public class LodRegion {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    public static final int REGION_CHUNKS = 8;
    public static final int REGION_BLOCKS = REGION_CHUNKS * 16; // 128
    private static final int PADDED_SIZE = REGION_BLOCKS + 2;   // 130 (1-block border halo for cross-region culling & AO)
    private static final int SOLID_STRIDE = 24;                 // pos(12) + color(4) + normAo(4) + lightTex(4)
    private static final int MAX_VERTS_PER_BUF = SharedIndexBuffer.MAX_QUADS * 4;
    private static final int MAX_BYTES_PER_BUF = MAX_VERTS_PER_BUF * SOLID_STRIDE;

    // Neighbor bitmask flags for meshedNeighborMask
    public static final int NEIGHBOR_N = 1 << 0;
    public static final int NEIGHBOR_S = 1 << 1;
    public static final int NEIGHBOR_W = 1 << 2;
    public static final int NEIGHBOR_E = 1 << 3;

    public final int rx;
    public final int rz;
    public final int worldX;
    public final int worldZ;

    // O(1) lock-free chunk storage by (lz << 3) | lx (replaces heavy ConcurrentHashMap<Long, LodChunk>)
    private final AtomicReferenceArray<LodChunk> chunkGrid = new AtomicReferenceArray<>(64);
    private volatile int chunkCount = 0;
    private volatile int realChunkCount = 0;

    private int solidVao = 0;
    private int solidVbo = 0;
    private int solidVertexCount = 0;

    private int translucentVao = 0;
    private int translucentVbo = 0;
    private int translucentVertexCount = 0;

    private long uploadTimestampMs = 0;

    private volatile boolean dirty = false;
    private volatile boolean deferredDirty = false;
    private volatile long deferredDirtySinceMs = 0L;
    private volatile boolean building = false;
    private volatile int activeLodStep = 1;
    private volatile int meshedNeighborMask = 0;
    private volatile long loadedChunkMask = 0L;
    private volatile long loadedTranslucentMask = 0L;
    private volatile boolean hasIcePatchGeometry = false;
    public float lastDistSq = 0.0f;
    public float frameYAnim = 0.0f;

    public int minHeight = 256;
    public int maxHeight = 0;

    // Lean reusable per-mesher direct off-heap scratch buffers (auto-grow only if needed)
    private static final ThreadLocal<ByteBuffer> SOLID_BUFFER = ThreadLocal.withInitial(() ->
            BufferUtils.createByteBuffer(8 * 1024 * 1024)
    );
    private static final ThreadLocal<ByteBuffer> TRANSLUCENT_BUFFER = ThreadLocal.withInitial(() ->
            BufferUtils.createByteBuffer(2 * 1024 * 1024)
    );

    private static ByteBuffer ensureScratchCapacity(ThreadLocal<ByteBuffer> tl, ByteBuffer buf, int extraBytes) {
        if (buf.remaining() >= extraBytes) return buf;
        int needed = buf.position() + extraBytes;
        if (needed > MAX_BYTES_PER_BUF) return buf;
        int newCap = Math.min(MAX_BYTES_PER_BUF, Math.max(needed, buf.capacity() * 2));
        ByteBuffer grown = BufferUtils.createByteBuffer(newCap);
        buf.flip();
        grown.put(buf);
        tl.set(grown);
        return grown;
    }

    /**
     * Compact, zero-GC 1D horizontal run-merger for vertical walls, secondary top faces, and bottom faces.
     * Merges adjacent collinear quads sharing identical vertical span, texture, color, alpha, light, and AO.
     */
    private static final class RunMerger {
        private static final int INIT_CAP = 64;

        // Previous column's active runs
        int prevCount = 0;
        int[] prevStart = new int[INIT_CAP];
        int[] prevEnd = new int[INIT_CAP];
        int[] prevY0 = new int[INIT_CAP];
        int[] prevY1 = new int[INIT_CAP];
        int[] prevTex = new int[INIT_CAP];
        int[] prevRgb = new int[INIT_CAP];
        int[] prevMeta = new int[INIT_CAP]; // packed: alpha(8) | light(8) | aoTop(8) | aoBot(7) | trimWater(1)
        boolean[] prevMatched = new boolean[INIT_CAP];

        // Current column's active runs
        int curCount = 0;
        int[] curStart = new int[INIT_CAP];
        int[] curEnd = new int[INIT_CAP];
        int[] curY0 = new int[INIT_CAP];
        int[] curY1 = new int[INIT_CAP];
        int[] curTex = new int[INIT_CAP];
        int[] curRgb = new int[INIT_CAP];
        int[] curMeta = new int[INIT_CAP];

        void reset() {
            prevCount = 0;
            curCount = 0;
        }

        private void ensureCurCap(int needed) {
            if (needed <= curStart.length) return;
            int cap = curStart.length * 2;
            curStart = Arrays.copyOf(curStart, cap);
            curEnd = Arrays.copyOf(curEnd, cap);
            curY0 = Arrays.copyOf(curY0, cap);
            curY1 = Arrays.copyOf(curY1, cap);
            curTex = Arrays.copyOf(curTex, cap);
            curRgb = Arrays.copyOf(curRgb, cap);
            curMeta = Arrays.copyOf(curMeta, cap);
            prevStart = Arrays.copyOf(prevStart, cap);
            prevEnd = Arrays.copyOf(prevEnd, cap);
            prevY0 = Arrays.copyOf(prevY0, cap);
            prevY1 = Arrays.copyOf(prevY1, cap);
            prevTex = Arrays.copyOf(prevTex, cap);
            prevRgb = Arrays.copyOf(prevRgb, cap);
            prevMeta = Arrays.copyOf(prevMeta, cap);
            prevMatched = Arrays.copyOf(prevMatched, cap);
        }

        static int packMeta(byte alpha, byte light, byte aoTop, byte aoBot, boolean trimWater) {
            return (alpha & 0xFF)
                    | ((light & 0xFF) << 8)
                    | ((aoTop & 0xFF) << 16)
                    | ((aoBot & 0x7F) << 24)
                    | (trimWater ? (1 << 31) : 0);
        }

        void add(int coord, int y0, int y1, int tex, int rgb, int meta) {
            for (int i = 0; i < prevCount; i++) {
                if (!prevMatched[i]
                        && prevEnd[i] == coord
                        && prevY0[i] == y0
                        && prevY1[i] == y1
                        && prevTex[i] == tex
                        && prevRgb[i] == rgb
                        && prevMeta[i] == meta) {
                    prevMatched[i] = true;
                    ensureCurCap(curCount + 1);
                    curStart[curCount] = prevStart[i];
                    curEnd[curCount] = coord + 1;
                    curY0[curCount] = y0;
                    curY1[curCount] = y1;
                    curTex[curCount] = tex;
                    curRgb[curCount] = rgb;
                    curMeta[curCount] = meta;
                    curCount++;
                    return;
                }
            }
            ensureCurCap(curCount + 1);
            curStart[curCount] = coord;
            curEnd[curCount] = coord + 1;
            curY0[curCount] = y0;
            curY1[curCount] = y1;
            curTex[curCount] = tex;
            curRgb[curCount] = rgb;
            curMeta[curCount] = meta;
            curCount++;
        }

        /** Flushes unmatched prev runs and promotes cur -> prev. */
        ByteBuffer finishStep(ThreadLocal<ByteBuffer> tl, ByteBuffer buf, int faceDir, int fixedCoord, int step) {
            for (int i = 0; i < prevCount; i++) {
                if (!prevMatched[i]) {
                    buf = emitRun(tl, buf, faceDir, fixedCoord, step,
                            prevStart[i], prevEnd[i], prevY0[i], prevY1[i], prevTex[i], prevRgb[i], prevMeta[i]);
                }
            }
            // Swap cur into prev
            int[] tmp;
            tmp = prevStart; prevStart = curStart; curStart = tmp;
            tmp = prevEnd;   prevEnd = curEnd;     curEnd = tmp;
            tmp = prevY0;    prevY0 = curY0;       curY0 = tmp;
            tmp = prevY1;    prevY1 = curY1;       curY1 = tmp;
            tmp = prevTex;   prevTex = curTex;     curTex = tmp;
            tmp = prevRgb;   prevRgb = curRgb;     curRgb = tmp;
            tmp = prevMeta;  prevMeta = curMeta;   curMeta = tmp;
            prevCount = curCount;
            Arrays.fill(prevMatched, 0, prevCount, false);
            curCount = 0;
            return buf;
        }

        /** Flushes all remaining prev runs at the end of a row/column. */
        ByteBuffer flushAll(ThreadLocal<ByteBuffer> tl, ByteBuffer buf, int faceDir, int fixedCoord, int step) {
            for (int i = 0; i < prevCount; i++) {
                buf = emitRun(tl, buf, faceDir, fixedCoord, step,
                        prevStart[i], prevEnd[i], prevY0[i], prevY1[i], prevTex[i], prevRgb[i], prevMeta[i]);
            }
            prevCount = 0;
            curCount = 0;
            return buf;
        }

        // faceDir: 0=North(-Z), 1=South(+Z), 2=West(-X), 3=East(+X), 4=Top(+Y), 5=Bottom(-Y)
        private static ByteBuffer emitRun(ThreadLocal<ByteBuffer> tl, ByteBuffer buf, int faceDir, int fixedCoord, int step,
                                          int start, int end, int y0, int y1, int texId, int rgb, int meta) {
            buf = ensureScratchCapacity(tl, buf, SOLID_STRIDE * 4);
            if (buf.remaining() < SOLID_STRIDE * 4) return buf;

            byte alpha = (byte) (meta & 0xFF);
            byte light = (byte) ((meta >>> 8) & 0xFF);
            byte aoTop = (byte) ((meta >>> 16) & 0xFF);
            byte aoBot = (byte) ((meta >>> 24) & 0x7F);
            boolean trimWater = (meta < 0);

            if (faceDir == 0) {
                float fx0 = start * step;
                float fx1 = end * step;
                float fz0 = fixedCoord * step;
                float yBot = (float) y0;
                float yTop = trimWater ? (y1 + 0.875f) : (float) (y1 + 1);
                putLitAoAlphaQuad(buf,
                        fx1, yTop, fz0, aoTop,
                        fx1, yBot, fz0, aoBot,
                        fx0, yBot, fz0, aoBot,
                        fx0, yTop, fz0, aoTop,
                        rgb, alpha, (byte) 0, (byte) 0, (byte) -127, light, texId);
            } else if (faceDir == 1) {
                float fx0 = start * step;
                float fx1 = end * step;
                float fz1 = (fixedCoord + 1) * step;
                float yBot = (float) y0;
                float yTop = trimWater ? (y1 + 0.875f) : (float) (y1 + 1);
                putLitAoAlphaQuad(buf,
                        fx0, yBot, fz1, aoBot,
                        fx1, yBot, fz1, aoBot,
                        fx1, yTop, fz1, aoTop,
                        fx0, yTop, fz1, aoTop,
                        rgb, alpha, (byte) 0, (byte) 0, (byte) 127, light, texId);
            } else if (faceDir == 2) {
                float fx0 = fixedCoord * step;
                float fz0 = start * step;
                float fz1 = end * step;
                float yBot = (float) y0;
                float yTop = trimWater ? (y1 + 0.875f) : (float) (y1 + 1);
                putLitAoAlphaQuad(buf,
                        fx0, yBot, fz0, aoBot,
                        fx0, yBot, fz1, aoBot,
                        fx0, yTop, fz1, aoTop,
                        fx0, yTop, fz0, aoTop,
                        rgb, alpha, (byte) -127, (byte) 0, (byte) 0, light, texId);
            } else if (faceDir == 3) {
                float fx1 = (fixedCoord + 1) * step;
                float fz0 = start * step;
                float fz1 = end * step;
                float yBot = (float) y0;
                float yTop = trimWater ? (y1 + 0.875f) : (float) (y1 + 1);
                putLitAoAlphaQuad(buf,
                        fx1, yTop, fz1, aoTop,
                        fx1, yBot, fz1, aoBot,
                        fx1, yBot, fz0, aoBot,
                        fx1, yTop, fz0, aoTop,
                        rgb, alpha, (byte) 127, (byte) 0, (byte) 0, light, texId);
            } else if (faceDir == 4) {
                // Secondary Top (+Y) merged along X
                float fx0 = start * step;
                float fx1 = end * step;
                float fz0 = fixedCoord * step;
                float fz1 = (fixedCoord + 1) * step;
                float yTop = trimWater ? (y1 + 0.875f) : (float) (y1 + 1);
                putLitAoAlphaQuad(buf,
                        fx0, yTop, fz0, aoTop,
                        fx0, yTop, fz1, aoTop,
                        fx1, yTop, fz1, aoTop,
                        fx1, yTop, fz0, aoTop,
                        rgb, alpha, (byte) 0, (byte) 127, (byte) 0, light, texId);
            } else {
                // Bottom (-Y) merged along X
                float fx0 = start * step;
                float fx1 = end * step;
                float fz0 = fixedCoord * step;
                float fz1 = (fixedCoord + 1) * step;
                float yBot = (float) y0;
                putLitAoAlphaQuad(buf,
                        fx0, yBot, fz0, aoBot,
                        fx1, yBot, fz0, aoBot,
                        fx1, yBot, fz1, aoBot,
                        fx0, yBot, fz1, aoBot,
                        rgb, alpha, (byte) 0, (byte) -127, (byte) 0, light, texId);
            }
            return buf;
        }
    }

    /**
     * Reusable per-worker 3D span grid for zero-GC meshing.
     * Padded to 130x130 (Step 1), 66x66 (Step 2), or 34x34 (Step 4).
     */
    private static class MeshScratch {
        final int[] colStart = new int[PADDED_SIZE * PADDED_SIZE];
        final int[] colEnd = new int[PADDED_SIZE * PADDED_SIZE];
        long[] spans = new long[131072];
        int[] colors = new int[131072];
        int[] texIds = new int[131072]; // Cached LUT texId per span (computed ONCE per span!)
        int spanCount = 0;

        // 2D Top-face greedy meshing scratch for opaque ground, seabed, AND topmost tree canopies
        final boolean[] topGreedyVisited = new boolean[REGION_BLOCKS * REGION_BLOCKS];
        final short[] topGreedyY = new short[REGION_BLOCKS * REGION_BLOCKS];
        final int[] topGreedyTex = new int[REGION_BLOCKS * REGION_BLOCKS];
        final int[] topGreedyColor = new int[REGION_BLOCKS * REGION_BLOCKS];
        final byte[] topGreedyLight = new byte[REGION_BLOCKS * REGION_BLOCKS];
        final byte[] topGreedyAo = new byte[REGION_BLOCKS * REGION_BLOCKS];
        final byte[] topGreedyKind = new byte[REGION_BLOCKS * REGION_BLOCKS]; // 0=none, 1=solid/cutout

        // 2D Top-face greedy meshing scratch for translucent voxel water & ice surfaces
        final boolean[] waterGreedyVisited = new boolean[REGION_BLOCKS * REGION_BLOCKS];
        final short[] waterGreedyY = new short[REGION_BLOCKS * REGION_BLOCKS];
        final int[] waterGreedyTex = new int[REGION_BLOCKS * REGION_BLOCKS];
        final int[] waterGreedyColor = new int[REGION_BLOCKS * REGION_BLOCKS];
        final byte[] waterGreedyLight = new byte[REGION_BLOCKS * REGION_BLOCKS];
        final byte[] waterGreedyAlpha = new byte[REGION_BLOCKS * REGION_BLOCKS];
        final byte[] waterGreedyKind = new byte[REGION_BLOCKS * REGION_BLOCKS]; // 0=none, 1=water, 2=ice, 3=icePatch

        // Compact worklist for cross-chunk procedural overhang sky-light propagation
        int[] airSpanIdx = new int[8192];
        int[] airSpanCell = new int[8192];

        // 1D horizontal run-mergers for secondary top, bottom, N/S, and W/E faces (zero GC!)
        final RunMerger topSolidMerger = new RunMerger();
        final RunMerger topTransMerger = new RunMerger();
        final RunMerger botSolidMerger = new RunMerger();
        final RunMerger botTransMerger = new RunMerger();
        final RunMerger northSolidMerger = new RunMerger();
        final RunMerger southSolidMerger = new RunMerger();
        final RunMerger northTransMerger = new RunMerger();
        final RunMerger southTransMerger = new RunMerger();
        final RunMerger westSolidMerger = new RunMerger();
        final RunMerger eastSolidMerger = new RunMerger();
        final RunMerger westTransMerger = new RunMerger();
        final RunMerger eastTransMerger = new RunMerger();

        void ensureAirListCapacity(int needed) {
            if (needed > airSpanIdx.length) {
                int newCap = Math.max(needed, airSpanIdx.length * 2);
                airSpanIdx = Arrays.copyOf(airSpanIdx, newCap);
                airSpanCell = Arrays.copyOf(airSpanCell, newCap);
            }
        }

        void reset(int paddedW) {
            int cells = paddedW * paddedW;
            Arrays.fill(colStart, 0, cells, 0);
            Arrays.fill(colEnd, 0, cells, 0);
            spanCount = 0;
        }

        void ensureSpanCapacity(int needed) {
            if (needed > spans.length) {
                int newCap = Math.max(needed, spans.length * 2);
                spans = Arrays.copyOf(spans, newCap);
                colors = Arrays.copyOf(colors, newCap);
                texIds = Arrays.copyOf(texIds, newCap);
            }
        }

        void appendSpan(long sp, int rgb) {
            if (spanCount >= spans.length) {
                ensureSpanCapacity(spanCount + 16384);
            }
            spans[spanCount] = sp;
            colors[spanCount] = rgb;
            texIds[spanCount] = -1;
            spanCount++;
        }
    }

    private static final ThreadLocal<MeshScratch> SCRATCH = ThreadLocal.withInitial(MeshScratch::new);

    public static class PreparedMesh {
        public final ByteBuffer solidBuffer;
        public final int solidVertexCount;
        public final ByteBuffer translucentBuffer;
        public final int translucentVertexCount;
        public final int minHeight;
        public final int maxHeight;
        public final int lodStep;
        public final boolean hasIcePatch;
        public final int neighborMask;
        private boolean freed = false;

        public PreparedMesh(ByteBuffer solidBuffer, int solidVertexCount,
                            ByteBuffer translucentBuffer, int translucentVertexCount,
                            int minHeight, int maxHeight, int lodStep, boolean hasIcePatch, int neighborMask) {
            this.solidBuffer = solidBuffer;
            this.solidVertexCount = solidVertexCount;
            this.translucentBuffer = translucentBuffer;
            this.translucentVertexCount = translucentVertexCount;
            this.minHeight = minHeight;
            this.maxHeight = maxHeight;
            this.lodStep = lodStep;
            this.hasIcePatch = hasIcePatch;
            this.neighborMask = neighborMask;
        }

        public synchronized void free() {
            if (freed) return;
            freed = true;
            if (solidBuffer != null) MemoryUtil.memFree(solidBuffer);
            if (translucentBuffer != null) MemoryUtil.memFree(translucentBuffer);
        }
    }

    public LodRegion(int rx, int rz) {
        this.rx = rx;
        this.rz = rz;
        this.worldX = rx * REGION_BLOCKS;
        this.worldZ = rz * REGION_BLOCKS;
    }

    public synchronized void putChunk(LodChunk chunk) {
        if (chunk == null) return;
        int lx = chunk.cx - (this.rx << 3);
        int lz = chunk.cz - (this.rz << 3);
        if (lx < 0 || lx >= 8 || lz < 0 || lz >= 8) return;
        int idx = (lz << 3) | lx;
        LodChunk existing = chunkGrid.get(idx);
        // Never overwrite real world chunk data with procedural synthesis!
        if (existing != null && existing.isRealData && !chunk.isRealData) {
            return;
        }
        chunkGrid.set(idx, chunk);
        if (existing == null) {
            chunkCount++;
            if (chunk.isRealData) realChunkCount++;
        } else if (!existing.isRealData && chunk.isRealData) {
            realChunkCount++;
        }

        // If this chunk is currently rendered by vanilla (100% hidden by uLoadedChunkMask),
        // defer re-meshing to avoid 64x border-region rebuild storms while flying!
        if ((loadedChunkMask & (1L << idx)) != 0L && hasUploadedMesh()) {
            if (!deferredDirty) {
                deferredDirty = true;
                deferredDirtySinceMs = System.currentTimeMillis();
            }
        } else {
            dirty = true;
        }
    }

    public LodChunk getChunk(int cxLocal, int czLocal) {
        if ((cxLocal | czLocal) < 0 || cxLocal >= 8 || czLocal >= 8) return null;
        return chunkGrid.get((czLocal << 3) | cxLocal);
    }

    public boolean hasChunk(int cx, int cz) {
        int lx = cx - (this.rx << 3);
        int lz = cz - (this.rz << 3);
        if ((lx | lz) < 0 || lx >= 8 || lz >= 8) return false;
        return chunkGrid.get((lz << 3) | lx) != null;
    }

    public int getChunkCount() {
        return chunkCount;
    }

    public int getRealChunkCount() {
        return realChunkCount;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void markDirty() {
        this.dirty = true;
        this.deferredDirty = false;
    }

    /**
     * Marks this region dirty ONLY if it has already been meshed without the given neighbor bit present!
     * Eliminates 4-5x redundant full-region re-meshes as neighboring regions stream in.
     */
    public void markDirtyIfMissingNeighbor(int neighborBit) {
        if (hasUploadedMesh() && (this.meshedNeighborMask & neighborBit) == 0) {
            this.dirty = true;
        }
    }

    public void clearDirtyForLoad() {
        this.dirty = false;
        this.deferredDirty = false;
    }

    /** Promotes deferred edits (from chunks modified while covered by vanilla) once they expose or age out. */
    public void promoteDeferredDirtyIfNeeded(long currentMask, long nowMs) {
        if (!deferredDirty) return;
        if (currentMask != -1L && (nowMs - deferredDirtySinceMs >= 1500L)) {
            dirty = true;
            deferredDirty = false;
        }
    }

    public boolean isBuilding() {
        return building;
    }

    public void setBuilding(boolean building) {
        this.building = building;
    }

    public boolean hasUploadedMesh() {
        return solidVertexCount > 0 || translucentVertexCount > 0;
    }

    public long getUploadTimestampMs() {
        return uploadTimestampMs;
    }

    public synchronized void setChunkLoaded(int lx, int lz, boolean loaded) {
        if (lx < 0 || lx >= 8 || lz < 0 || lz >= 8) return;
        int bit = (lz << 3) | lx;
        if (loaded) {
            loadedChunkMask |= (1L << bit);
        } else {
            loadedChunkMask &= ~(1L << bit);
            if (deferredDirty) {
                // Chunk just unloaded from vanilla: promote deferred edits immediately!
                dirty = true;
                deferredDirty = false;
            }
        }
    }

    public long getLoadedChunkMask() {
        return loadedChunkMask;
    }

    public long getLoadedTranslucentMask() {
        return loadedTranslucentMask;
    }

    public boolean hasIcePatchGeometry() {
        return hasIcePatchGeometry;
    }

    public int getActiveLodStep() {
        return activeLodStep;
    }

    public double getClosestDistanceSq(double camX, double camZ) {
        double dx = Math.max(0.0, Math.max(worldX - camX, camX - (worldX + REGION_BLOCKS)));
        double dz = Math.max(0.0, Math.max(worldZ - camZ, camZ - (worldZ + REGION_BLOCKS)));
        return dx * dx + dz * dz;
    }

    public double getClosestDistance(double camX, double camZ) {
        return Math.sqrt(getClosestDistanceSq(camX, camZ));
    }

    public static int calculateLodStep(double distanceBlocks) {
        int fullDist = DistantAdventuresConfig.getInstance().fullDetailDistance;
        if (fullDist > 0 && distanceBlocks <= fullDist) return 1;
        if (distanceBlocks <= fullDist + 256.0) return 2;
        return 4;
    }

    /**
     * Hysteresis-enabled 3-tier LOD step selector (Step 1: 128x128, Step 2: 64x64, Step 4: 32x32).
     * When fullDetailDistance == 0 (Full Detail layer disabled), skips Step 1 completely!
     * Prevents thrashing across tier boundaries when walking back and forth!
     */
    public static int calculateLodStep(double distanceBlocks, int currentStep) {
        int fullDist = DistantAdventuresConfig.getInstance().fullDetailDistance;
        if (fullDist <= 0) {
            if (currentStep <= 2) {
                return (distanceBlocks > 304.0) ? 4 : 2;
            }
            return (distanceBlocks < 224.0) ? 2 : 4;
        }
        if (currentStep <= 1) {
            if (distanceBlocks > fullDist + 304.0) return 4;
            return (distanceBlocks > fullDist + 48.0) ? 2 : 1;
        } else if (currentStep == 2) {
            if (distanceBlocks < fullDist - 16.0) return 1;
            if (distanceBlocks > fullDist + 304.0) return 4;
            return 2;
        } else {
            if (distanceBlocks < fullDist - 16.0) return 1;
            if (distanceBlocks < fullDist + 224.0) return 2;
            return 4;
        }
    }

    private static void copyChunkColumnIntoScratch(MeshScratch scratch, LodChunk chunk, int chunkLocalX, int chunkLocalZ,
                                                   int cellIdx, int[] minMaxOut) {
        if (chunk == null || chunk.spans == null) return;
        int col = ((chunkLocalZ & 15) << 4) | (chunkLocalX & 15);
        int s0 = chunk.colStart[col];
        int s1 = chunk.colStart[col + 1];
        if (s1 <= s0) return;

        scratch.colStart[cellIdx] = scratch.spanCount;
        long[] cSpans = chunk.spans;
        int[] cCols = chunk.spanColors;
        for (int s = s0; s < s1; s++) {
            long sp = cSpans[s];
            scratch.appendSpan(sp, cCols[s]);
            if (LodChunk.getRenderType(sp) != LodChunk.RENDER_AIR) {
                int topY = LodChunk.getMaxY(sp);
                if (topY < minMaxOut[0]) minMaxOut[0] = topY;
                if (topY > minMaxOut[1]) minMaxOut[1] = topY;
            }
        }
        scratch.colEnd[cellIdx] = scratch.spanCount;
    }

    /**
     * Populates a Step-2 / Step-4 downsampled column preferring solid land over water unless water >= 75%
     * (matching DH's Air/Water Immunity Rule) while preserving full 3D vertical spans!
     */
    private static void copyDownsampledColumnIntoScratch(MeshScratch scratch, LodRegion sourceRegion,
                                                         int baseLx, int baseLz, int step,
                                                         int cellIdx, int[] minMaxOut) {
        LodChunk bestSolidChunk = null;
        int bestSolidX = 0, bestSolidZ = 0, bestSolidH = -1;
        LodChunk firstWaterChunk = null;
        int firstWaterX = 0, firstWaterZ = 0;
        int waterCount = 0;
        int totalCount = 0;

        int stride = (step >= 4) ? 2 : 1; // Sample 2x2 sub-grid for both Step 2 and Step 4 (4x faster at Step 4!)
        for (int dz = 0; dz < step; dz += stride) {
            int lz = baseLz + dz;
            if (lz < 0 || lz >= REGION_BLOCKS) continue;
            for (int dx = 0; dx < step; dx += stride) {
                int lx = baseLx + dx;
                if (lx < 0 || lx >= REGION_BLOCKS) continue;
                LodChunk c = sourceRegion.getChunk(lx >> 4, lz >> 4);
                if (c == null || c.spans == null) continue;
                totalCount++;
                int col = ((lz & 15) << 4) | (lx & 15);
                if (c.isWater[col]) {
                    waterCount++;
                    if (firstWaterChunk == null) {
                        firstWaterChunk = c;
                        firstWaterX = lx & 15;
                        firstWaterZ = lz & 15;
                    }
                } else {
                    int h = c.heights[col];
                    if (h > bestSolidH) {
                        bestSolidH = h;
                        bestSolidChunk = c;
                        bestSolidX = lx & 15;
                        bestSolidZ = lz & 15;
                    }
                }
            }
        }

        if (totalCount == 0) return;

        boolean pickWater = (bestSolidChunk == null) || (waterCount > 0 && waterCount * 4 >= totalCount * 3);
        if (pickWater && firstWaterChunk != null) {
            copyChunkColumnIntoScratch(scratch, firstWaterChunk, firstWaterX, firstWaterZ, cellIdx, minMaxOut);
        } else if (bestSolidChunk != null) {
            copyChunkColumnIntoScratch(scratch, bestSolidChunk, bestSolidX, bestSolidZ, cellIdx, minMaxOut);
        }
    }

    private static boolean isAoOccluderAt(MeshScratch scratch, int paddedW, int px, int pz, int y) {
        if (y < 0 || y > 255 || px < 0 || px >= paddedW || pz < 0 || pz >= paddedW) return false;
        int cell = pz * paddedW + px;
        int s0 = scratch.colStart[cell];
        int s1 = scratch.colEnd[cell];
        long[] spans = scratch.spans;
        for (int s = s0; s < s1; s++) {
            long sp = spans[s];
            int maxY = LodChunk.getMaxY(sp);
            if (y > maxY) return false;
            int minY = LodChunk.getMinY(sp);
            if (y >= minY) {
                int rType = LodChunk.getRenderType(sp);
                return rType == LodChunk.RENDER_OPAQUE || rType == LodChunk.RENDER_CUTOUT;
            }
        }
        return false;
    }

    private static void propagateCrossChunkOverhangSkyLight(MeshScratch scratch, int gridSize, int paddedW, int step, int seaLevel) {
        int minOverhangY = Math.max(4, seaLevel - 8);
        int airCount = 0;
        long[] spans = scratch.spans;

        for (int gz = 0; gz < gridSize; gz++) {
            int rowOff = (gz + 1) * paddedW;
            for (int gx = 0; gx < gridSize; gx++) {
                int cell = rowOff + (gx + 1);
                int s0 = scratch.colStart[cell];
                int s1 = scratch.colEnd[cell];
                for (int s = s0; s < s1; s++) {
                    long sp = spans[s];
                    if (LodChunk.getRenderType(sp) == LodChunk.RENDER_AIR
                            && LodChunk.getSkyLight(sp) < 14
                            && LodChunk.getMaxY(sp) >= minOverhangY) {
                        scratch.ensureAirListCapacity(airCount + 1);
                        scratch.airSpanIdx[airCount] = s;
                        scratch.airSpanCell[airCount] = cell;
                        airCount++;
                    }
                }
            }
        }

        if (airCount == 0) return;

        int atten = Math.max(1, step);
        int maxPasses = (step <= 1) ? 14 : 6;
        int nOff0 = -paddedW, nOff1 = paddedW, nOff2 = -1, nOff3 = 1;

        for (int pass = 0; pass < maxPasses; pass++) {
            boolean changed = false;
            for (int i = 0; i < airCount; i++) {
                int sIdx = scratch.airSpanIdx[i];
                long sp = spans[sIdx];
                int curSky = LodChunk.getSkyLight(sp);
                if (curSky >= 15 - atten) continue;

                int yMin = LodChunk.getMinY(sp);
                int yMax = LodChunk.getMaxY(sp);
                int cell = scratch.airSpanCell[i];
                int bestSky = curSky;

                for (int d = 0; d < 4; d++) {
                    int nCell = cell + (d == 0 ? nOff0 : (d == 1 ? nOff1 : (d == 2 ? nOff2 : nOff3)));
                    int nStart = scratch.colStart[nCell];
                    int nEnd = scratch.colEnd[nCell];
                    if (nEnd <= nStart) continue;

                    int nTopMax = LodChunk.getMaxY(spans[nStart]);
                    if (nTopMax < yMax) {
                        int openCandidate = 15 - atten;
                        if (openCandidate > bestSky) bestSky = openCandidate;
                    }

                    for (int ns = nStart; ns < nEnd; ns++) {
                        long nsp = spans[ns];
                        int nMax = LodChunk.getMaxY(nsp);
                        if (nMax < yMin) break;
                        int nMin = LodChunk.getMinY(nsp);
                        if (nMin > yMax) continue;

                        int nType = LodChunk.getRenderType(nsp);
                        if (nType == LodChunk.RENDER_AIR || nType == LodChunk.RENDER_CUTOUT) {
                            int cand = LodChunk.getSkyLight(nsp) - atten;
                            if (cand > bestSky) bestSky = cand;
                        }
                    }
                }

                if (bestSky > curSky) {
                    spans[sIdx] = LodChunk.withSkyLight(sp, bestSky);
                    changed = true;
                }
            }
            if (!changed) break;
        }
    }

    private static byte calcCornerAo(boolean side1, boolean side2, boolean corner) {
        int occ = (side1 && side2) ? 3 : ((side1 ? 1 : 0) + (side2 ? 1 : 0) + (corner ? 1 : 0));
        switch (occ) {
            case 0: return (byte) 127; // 1.00
            case 1: return (byte) 106; // 0.835
            case 2: return (byte) 86;  // 0.677
            default: return (byte) 68; // 0.535
        }
    }

    /**
     * Builds 3D multi-span opaque/cutout and translucent meshes asynchronously off-thread
     * with full 6-direction greedy meshing!
     */
    public PreparedMesh buildMeshOffThread(int targetStep, int seaLevel, double camX, double camZ, double vanillaRadiusBlocks) {
        this.dirty = false;
        this.deferredDirty = false;
        try {
            LodManager manager = LodManager.getInstance();
            int step = (targetStep <= 1) ? 1 : (targetStep <= 2 ? 2 : 4);
            int gridSize = REGION_BLOCKS / step; // 128, 64, or 32
            int paddedW = gridSize + 2;          // 130, 66, or 34

            MeshScratch scratch = SCRATCH.get();
            scratch.reset(paddedW);

            int[] minMax = new int[]{256, 0};

            // 1. Populate interior [1..gridSize] x [1..gridSize]
            boolean hasProceduralChunks = (this.realChunkCount < this.chunkCount);
            if (step == 1) {
                for (int cz = 0; cz < 8; cz++) {
                    for (int cx = 0; cx < 8; cx++) {
                        LodChunk chunk = chunkGrid.get((cz << 3) | cx);
                        if (chunk == null || chunk.spans == null) continue;
                        int baseX = cx << 4;
                        int baseZ = cz << 4;
                        for (int lz = 0; lz < 16; lz++) {
                            int pz = baseZ + lz + 1;
                            int rowOff = pz * paddedW;
                            for (int lx = 0; lx < 16; lx++) {
                                int px = baseX + lx + 1;
                                copyChunkColumnIntoScratch(scratch, chunk, lx, lz, rowOff + px, minMax);
                            }
                        }
                    }
                }
            } else {
                for (int gz = 0; gz < gridSize; gz++) {
                    int rowOff = (gz + 1) * paddedW;
                    for (int gx = 0; gx < gridSize; gx++) {
                        copyDownsampledColumnIntoScratch(scratch, this, gx * step, gz * step, step, rowOff + (gx + 1), minMax);
                    }
                }
            }

            // 2. Populate 1-cell cross-region neighbor halo from adjacent LodRegions
            LodRegion regN = manager.getRegion(rx, rz - 1);
            LodRegion regS = manager.getRegion(rx, rz + 1);
            LodRegion regW = manager.getRegion(rx - 1, rz);
            LodRegion regE = manager.getRegion(rx + 1, rz);

            int nMask = 0;
            int[] dummyMinMax = new int[]{256, 0};
            if (regN != null && regN.getChunkCount() > 0) {
                nMask |= NEIGHBOR_N;
                for (int gx = 0; gx < gridSize; gx++) {
                    int lx = gx * step;
                    if (step == 1) {
                        copyChunkColumnIntoScratch(scratch, regN.getChunk(lx >> 4, 7), lx & 15, 15, gx + 1, dummyMinMax);
                    } else {
                        copyDownsampledColumnIntoScratch(scratch, regN, lx, REGION_BLOCKS - step, step, gx + 1, dummyMinMax);
                    }
                }
            }
            if (regS != null && regS.getChunkCount() > 0) {
                nMask |= NEIGHBOR_S;
                int southRow = (gridSize + 1) * paddedW;
                for (int gx = 0; gx < gridSize; gx++) {
                    int lx = gx * step;
                    if (step == 1) {
                        copyChunkColumnIntoScratch(scratch, regS.getChunk(lx >> 4, 0), lx & 15, 0, southRow + (gx + 1), dummyMinMax);
                    } else {
                        copyDownsampledColumnIntoScratch(scratch, regS, lx, 0, step, southRow + (gx + 1), dummyMinMax);
                    }
                }
            }
            if (regW != null && regW.getChunkCount() > 0) {
                nMask |= NEIGHBOR_W;
                for (int gz = 0; gz < gridSize; gz++) {
                    int lz = gz * step;
                    int cellIdx = (gz + 1) * paddedW;
                    if (step == 1) {
                        copyChunkColumnIntoScratch(scratch, regW.getChunk(7, lz >> 4), 15, lz & 15, cellIdx, dummyMinMax);
                    } else {
                        copyDownsampledColumnIntoScratch(scratch, regW, REGION_BLOCKS - step, lz, step, cellIdx, dummyMinMax);
                    }
                }
            }
            if (regE != null && regE.getChunkCount() > 0) {
                nMask |= NEIGHBOR_E;
                for (int gz = 0; gz < gridSize; gz++) {
                    int lz = gz * step;
                    int cellIdx = (gz + 1) * paddedW + (gridSize + 1);
                    if (step == 1) {
                        copyChunkColumnIntoScratch(scratch, regE.getChunk(0, lz >> 4), 0, lz & 15, cellIdx, dummyMinMax);
                    } else {
                        copyDownsampledColumnIntoScratch(scratch, regE, 0, lz, step, cellIdx, dummyMinMax);
                    }
                }
            }

            // 2B. Cross-chunk sky-light propagation for near/mid procedural chunks (skipped on coarse Step-4 distant regions!)
            if (hasProceduralChunks && step < 4) {
                propagateCrossChunkOverhangSkyLight(scratch, gridSize, paddedW, step, seaLevel);
            }

            ByteBuffer solidBuf = SOLID_BUFFER.get();
            solidBuf.clear();
            ByteBuffer transBuf = TRANSLUCENT_BUFFER.get();
            transBuf.clear();
            boolean hasIcePatch = false;

            BlockTextureRegistry texRegistry = BlockTextureRegistry.getInstance();
            boolean showTrees = DistantAdventuresConfig.getInstance().treeLodsEnabled;
            // Compute expensive 8/10-neighbor Voxel AO only on near Step-1 regions when Smooth Lighting is enabled!
            boolean computeAo = (step <= 1)
                    && (GameSettings.AMBIENT_OCCLUSION != null && Boolean.TRUE.equals(GameSettings.AMBIENT_OCCLUSION.value));

            int gridCells = gridSize * gridSize;
            Arrays.fill(scratch.topGreedyKind, 0, gridCells, (byte) 0);
            Arrays.fill(scratch.topGreedyVisited, 0, gridCells, false);
            Arrays.fill(scratch.waterGreedyKind, 0, gridCells, (byte) 0);
            Arrays.fill(scratch.waterGreedyVisited, 0, gridCells, false);

            long[] spans = scratch.spans;
            int[] colors = scratch.colors;
            int[] texIds = scratch.texIds;

            // =========================================================================
            // PASS 1A: TOP (+Y), BOTTOM (-Y), NORTH (-Z), SOUTH (+Z) FACES (row-major -> merge along X!)
            // =========================================================================
            for (int gz = 0; gz < gridSize; gz++) {
                int pz = gz + 1;
                float fz0 = gz * step;
                float fz1 = (gz + 1) * step;

                scratch.topSolidMerger.reset();
                scratch.topTransMerger.reset();
                scratch.botSolidMerger.reset();
                scratch.botTransMerger.reset();
                scratch.northSolidMerger.reset();
                scratch.southSolidMerger.reset();
                scratch.northTransMerger.reset();
                scratch.southTransMerger.reset();

                for (int gx = 0; gx < gridSize; gx++) {
                    int px = gx + 1;
                    float fx0 = gx * step;
                    float fx1 = (gx + 1) * step;

                    int cellIdx = pz * paddedW + px;
                    int sStart = scratch.colStart[cellIdx];
                    int sEnd = scratch.colEnd[cellIdx];

                    if (sEnd > sStart) {
                        int flatIdx = gz * gridSize + gx;
                        boolean registeredTopGreedy = false;
                        boolean registeredWaterGreedy = false;

                        for (int s = sStart; s < sEnd; s++) {
                            long sp = spans[s];
                            int rType = LodChunk.getRenderType(sp);
                            if (rType == LodChunk.RENDER_AIR) continue;

                            int blockId = LodChunk.getBlockId(sp);
                            int props = BlockTextureRegistry.getBlockProps(blockId);
                            boolean thisIsLeaves = (rType == LodChunk.RENDER_CUTOUT) && (props & BlockTextureRegistry.PROP_LEAVES) != 0;
                            if (!showTrees && thisIsLeaves) continue;

                            int meta = LodChunk.getMeta(sp);
                            int yMin = LodChunk.getMinY(sp);
                            int yMax = LodChunk.getMaxY(sp);
                            boolean snowy = LodChunk.hasSnowCoverFlag(sp);
                            int rgb = colors[s];

                            int texId = texRegistry.getOrRegister(blockId, meta, snowy);
                            texIds[s] = texId;

                            boolean toTranslucent = (rType == LodChunk.RENDER_TRANSLUCENT);
                            boolean thisIsWater = toTranslucent && (props & BlockTextureRegistry.PROP_WATER) != 0;
                            boolean thisIsIce = toTranslucent && (props & BlockTextureRegistry.PROP_ICE) != 0;
                            boolean spanAo = computeAo && (rType == LodChunk.RENDER_OPAQUE);
                            int selfEmissive = (props >>> BlockTextureRegistry.SHIFT_LIGHT_EMISSION) & 0xF;

                            long aboveSp = (s > sStart) ? spans[s - 1] : 0L;
                            boolean hasAbove = (s > sStart) && (LodChunk.getMinY(aboveSp) == yMax + 1);
                            int aboveType = hasAbove ? LodChunk.getRenderType(aboveSp) : LodChunk.RENDER_AIR;
                            int aboveBlockId = hasAbove ? LodChunk.getBlockId(aboveSp) : 0;
                            int aboveProps = (hasAbove && aboveBlockId > 0) ? BlockTextureRegistry.getBlockProps(aboveBlockId) : 0;

                            long belowSp = (s + 1 < sEnd) ? spans[s + 1] : 0L;
                            boolean hasBelow = (s + 1 < sEnd) && (LodChunk.getMaxY(belowSp) == yMin - 1);
                            int belowType = hasBelow ? LodChunk.getRenderType(belowSp) : LodChunk.RENDER_AIR;
                            int belowBlockId = hasBelow ? LodChunk.getBlockId(belowSp) : 0;
                            int belowProps = (hasBelow && belowBlockId > 0) ? BlockTextureRegistry.getBlockProps(belowBlockId) : 0;

                            // ---------------------
                            // TOP FACE (+Y)
                            // ---------------------
                            boolean skipTop = hasAbove && (
                                    aboveType == LodChunk.RENDER_OPAQUE
                                            || (thisIsWater && (aboveProps & (BlockTextureRegistry.PROP_WATER | BlockTextureRegistry.PROP_ICE)) != 0)
                                            || (toTranslucent && aboveType == LodChunk.RENDER_TRANSLUCENT && aboveBlockId == blockId)
                                            || (thisIsLeaves && aboveType == LodChunk.RENDER_CUTOUT)
                                            || (rType == LodChunk.RENDER_CUTOUT && aboveType == LodChunk.RENDER_CUTOUT && aboveBlockId == blockId)
                            );

                            if (!skipTop) {
                                int topSky, topBlk;
                                if (!hasAbove) {
                                    topSky = 15;
                                    topBlk = Math.max(LodChunk.getBlockLight(sp), selfEmissive);
                                } else if (aboveType == LodChunk.RENDER_AIR) {
                                    topSky = LodChunk.getSkyLight(aboveSp);
                                    topBlk = Math.max(LodChunk.getBlockLight(aboveSp), selfEmissive);
                                } else {
                                    topSky = Math.max(LodChunk.getSkyLight(sp), LodChunk.getSkyLight(aboveSp));
                                    topBlk = Math.max(Math.max(LodChunk.getBlockLight(sp), LodChunk.getBlockLight(aboveSp)), selfEmissive);
                                }
                                byte lightByte = (byte) (((topSky & 0xF) << 4) | (topBlk & 0xF));

                                if (thisIsWater) {
                                    byte waterAlpha = (byte) 158;
                                    boolean openToAir = !hasAbove || aboveType == LodChunk.RENDER_AIR;
                                    if (!registeredWaterGreedy && openToAir) {
                                        scratch.waterGreedyKind[flatIdx] = 1;
                                        scratch.waterGreedyY[flatIdx] = (short) (yMax + 1);
                                        scratch.waterGreedyTex[flatIdx] = texId;
                                        scratch.waterGreedyColor[flatIdx] = rgb;
                                        scratch.waterGreedyLight[flatIdx] = lightByte;
                                        scratch.waterGreedyAlpha[flatIdx] = waterAlpha;
                                        registeredWaterGreedy = true;
                                    } else {
                                        scratch.topTransMerger.add(gx, yMax, yMax, texId, rgb,
                                                RunMerger.packMeta(waterAlpha, lightByte, (byte) 127, (byte) 127, openToAir));
                                    }
                                } else if (thisIsIce && !registeredWaterGreedy && (!hasAbove || aboveType == LodChunk.RENDER_AIR)) {
                                    boolean isIcePatch = LodChunk.isIcePatchFlag(sp);
                                    if (isIcePatch) hasIcePatch = true;
                                    scratch.waterGreedyKind[flatIdx] = isIcePatch ? (byte) 3 : (byte) 2;
                                    scratch.waterGreedyY[flatIdx] = (short) (yMax + 1);
                                    scratch.waterGreedyTex[flatIdx] = texId;
                                    scratch.waterGreedyColor[flatIdx] = rgb;
                                    scratch.waterGreedyLight[flatIdx] = lightByte;
                                    scratch.waterGreedyAlpha[flatIdx] = (byte) 255;
                                    registeredWaterGreedy = true;
                                } else {
                                    boolean submergedUnderWater = hasAbove && (aboveProps & BlockTextureRegistry.PROP_WATER) != 0;
                                    byte ao0, ao1, ao2, ao3;
                                    if (spanAo && !submergedUnderWater) {
                                        int ay = yMax + 1;
                                        boolean n  = isAoOccluderAt(scratch, paddedW, px,     pz - 1, ay);
                                        boolean sO = isAoOccluderAt(scratch, paddedW, px,     pz + 1, ay);
                                        boolean w  = isAoOccluderAt(scratch, paddedW, px - 1, pz,     ay);
                                        boolean e  = isAoOccluderAt(scratch, paddedW, px + 1, pz,     ay);
                                        boolean nw = isAoOccluderAt(scratch, paddedW, px - 1, pz - 1, ay);
                                        boolean sw = isAoOccluderAt(scratch, paddedW, px - 1, pz + 1, ay);
                                        boolean se = isAoOccluderAt(scratch, paddedW, px + 1, pz + 1, ay);
                                        boolean ne = isAoOccluderAt(scratch, paddedW, px + 1, pz - 1, ay);

                                        ao0 = calcCornerAo(w, n, nw);
                                        ao1 = calcCornerAo(w, sO, sw);
                                        ao2 = calcCornerAo(e, sO, se);
                                        ao3 = calcCornerAo(e, n, ne);
                                    } else {
                                        ao0 = ao1 = ao2 = ao3 = (byte) 127;
                                    }

                                    boolean uniformAo = (ao0 == ao1 && ao1 == ao2 && ao2 == ao3);
                                    // 2D greedy-mesh primary top surface (NOW INCLUDING topmost tree canopies!)
                                    if (!registeredTopGreedy && !toTranslucent && uniformAo) {
                                        scratch.topGreedyKind[flatIdx] = 1;
                                        scratch.topGreedyY[flatIdx] = (short) (yMax + 1);
                                        scratch.topGreedyTex[flatIdx] = texId;
                                        scratch.topGreedyColor[flatIdx] = rgb;
                                        scratch.topGreedyLight[flatIdx] = lightByte;
                                        scratch.topGreedyAo[flatIdx] = ao0;
                                        registeredTopGreedy = true;
                                    } else if (uniformAo) {
                                        // 1D horizontal run-merge secondary top faces (lower leaf layers, ground under trees, roofs!)
                                        RunMerger m = toTranslucent ? scratch.topTransMerger : scratch.topSolidMerger;
                                        m.add(gx, yMax, yMax, texId, rgb,
                                                RunMerger.packMeta((byte) 255, lightByte, ao0, ao0, false));
                                    } else {
                                        float yTop = yMax + 1.0f;
                                        if (toTranslucent) {
                                            transBuf = ensureScratchCapacity(TRANSLUCENT_BUFFER, transBuf, SOLID_STRIDE * 4);
                                            putLitAoQuad(transBuf, fx0, yTop, fz0, ao0, fx0, yTop, fz1, ao1,
                                                    fx1, yTop, fz1, ao2, fx1, yTop, fz0, ao3,
                                                    rgb, (byte) 0, (byte) 127, (byte) 0, lightByte, texId);
                                        } else {
                                            solidBuf = ensureScratchCapacity(SOLID_BUFFER, solidBuf, SOLID_STRIDE * 4);
                                            putLitAoQuad(solidBuf, fx0, yTop, fz0, ao0, fx0, yTop, fz1, ao1,
                                                    fx1, yTop, fz1, ao2, fx1, yTop, fz0, ao3,
                                                    rgb, (byte) 0, (byte) 127, (byte) 0, lightByte, texId);
                                        }
                                    }
                                }
                            }

                            // ---------------------
                            // BOTTOM FACE (-Y)
                            // ---------------------
                            boolean skipBottom = (yMin <= 1) || thisIsWater || (hasBelow && (
                                    belowType == LodChunk.RENDER_OPAQUE
                                            || (thisIsIce && (belowProps & (BlockTextureRegistry.PROP_WATER | BlockTextureRegistry.PROP_ICE)) != 0)
                                            || (toTranslucent && belowType == LodChunk.RENDER_TRANSLUCENT && belowBlockId == blockId)
                                            || (thisIsLeaves && belowType == LodChunk.RENDER_CUTOUT)
                                            || (rType == LodChunk.RENDER_CUTOUT && belowType == LodChunk.RENDER_CUTOUT && belowBlockId == blockId)
                            ));

                            if (!skipBottom) {
                                int botSky, botBlk;
                                if (hasBelow) {
                                    botSky = LodChunk.getSkyLight(belowSp);
                                    botBlk = Math.max(LodChunk.getBlockLight(belowSp), selfEmissive);
                                } else {
                                    botSky = LodChunk.getSkyLight(sp);
                                    botBlk = Math.max(LodChunk.getBlockLight(sp), selfEmissive);
                                }
                                byte lightByte = (byte) (((botSky & 0xF) << 4) | (botBlk & 0xF));

                                byte ao0, ao1, ao2, ao3;
                                if (spanAo) {
                                    int by = yMin - 1;
                                    boolean n  = isAoOccluderAt(scratch, paddedW, px,     pz - 1, by);
                                    boolean sO = isAoOccluderAt(scratch, paddedW, px,     pz + 1, by);
                                    boolean w  = isAoOccluderAt(scratch, paddedW, px - 1, pz,     by);
                                    boolean e  = isAoOccluderAt(scratch, paddedW, px + 1, pz,     by);
                                    boolean nw = isAoOccluderAt(scratch, paddedW, px - 1, pz - 1, by);
                                    boolean ne = isAoOccluderAt(scratch, paddedW, px + 1, pz - 1, by);
                                    boolean se = isAoOccluderAt(scratch, paddedW, px + 1, pz + 1, by);
                                    boolean sw = isAoOccluderAt(scratch, paddedW, px - 1, pz + 1, by);

                                    ao0 = calcCornerAo(w, n, nw);
                                    ao1 = calcCornerAo(e, n, ne);
                                    ao2 = calcCornerAo(e, sO, se);
                                    ao3 = calcCornerAo(w, sO, sw);
                                } else {
                                    ao0 = ao1 = ao2 = ao3 = (byte) 127;
                                }

                                if (ao0 == ao1 && ao1 == ao2 && ao2 == ao3) {
                                    RunMerger m = toTranslucent ? scratch.botTransMerger : scratch.botSolidMerger;
                                    m.add(gx, yMin, yMin, texId, rgb,
                                            RunMerger.packMeta((byte) 255, lightByte, ao0, ao0, false));
                                } else {
                                    float yBot = (float) yMin;
                                    if (toTranslucent) {
                                        transBuf = ensureScratchCapacity(TRANSLUCENT_BUFFER, transBuf, SOLID_STRIDE * 4);
                                        putLitAoAlphaQuad(transBuf, fx0, yBot, fz0, ao0, fx1, yBot, fz0, ao1,
                                                fx1, yBot, fz1, ao2, fx0, yBot, fz1, ao3,
                                                rgb, (byte) 255, (byte) 0, (byte) -127, (byte) 0, lightByte, texId);
                                    } else {
                                        solidBuf = ensureScratchCapacity(SOLID_BUFFER, solidBuf, SOLID_STRIDE * 4);
                                        putLitAoAlphaQuad(solidBuf, fx0, yBot, fz0, ao0, fx1, yBot, fz0, ao1,
                                                fx1, yBot, fz1, ao2, fx0, yBot, fz1, ao3,
                                                rgb, (byte) 255, (byte) 0, (byte) -127, (byte) 0, lightByte, texId);
                                    }
                                }
                            }

                            // ---------------------
                            // NORTH (-Z, dir=0) & SOUTH (+Z, dir=1) VERTICAL FACES (merged along X!)
                            // ---------------------
                            int selfSky = LodChunk.getSkyLight(sp);
                            byte faceAlpha = thisIsWater ? (byte) 168 : (byte) 255;
                            if (toTranslucent) {
                                transBuf = emitVerticalFaceIntervals(TRANSLUCENT_BUFFER, transBuf, scratch.northTransMerger, scratch, paddedW,
                                        gx, px, pz - 1, 0, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                                transBuf = emitVerticalFaceIntervals(TRANSLUCENT_BUFFER, transBuf, scratch.southTransMerger, scratch, paddedW,
                                        gx, px, pz + 1, 1, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                            } else {
                                solidBuf = emitVerticalFaceIntervals(SOLID_BUFFER, solidBuf, scratch.northSolidMerger, scratch, paddedW,
                                        gx, px, pz - 1, 0, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                                solidBuf = emitVerticalFaceIntervals(SOLID_BUFFER, solidBuf, scratch.southSolidMerger, scratch, paddedW,
                                        gx, px, pz + 1, 1, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                            }
                        }
                    }

                    // Advance horizontal run-mergers for column gx
                    solidBuf = scratch.topSolidMerger.finishStep(SOLID_BUFFER, solidBuf, 4, gz, step);
                    transBuf = scratch.topTransMerger.finishStep(TRANSLUCENT_BUFFER, transBuf, 4, gz, step);
                    solidBuf = scratch.botSolidMerger.finishStep(SOLID_BUFFER, solidBuf, 5, gz, step);
                    transBuf = scratch.botTransMerger.finishStep(TRANSLUCENT_BUFFER, transBuf, 5, gz, step);
                    solidBuf = scratch.northSolidMerger.finishStep(SOLID_BUFFER, solidBuf, 0, gz, step);
                    solidBuf = scratch.southSolidMerger.finishStep(SOLID_BUFFER, solidBuf, 1, gz, step);
                    transBuf = scratch.northTransMerger.finishStep(TRANSLUCENT_BUFFER, transBuf, 0, gz, step);
                    transBuf = scratch.southTransMerger.finishStep(TRANSLUCENT_BUFFER, transBuf, 1, gz, step);
                }

                // Flush trailing runs at end of row gz
                solidBuf = scratch.topSolidMerger.flushAll(SOLID_BUFFER, solidBuf, 4, gz, step);
                transBuf = scratch.topTransMerger.flushAll(TRANSLUCENT_BUFFER, transBuf, 4, gz, step);
                solidBuf = scratch.botSolidMerger.flushAll(SOLID_BUFFER, solidBuf, 5, gz, step);
                transBuf = scratch.botTransMerger.flushAll(TRANSLUCENT_BUFFER, transBuf, 5, gz, step);
                solidBuf = scratch.northSolidMerger.flushAll(SOLID_BUFFER, solidBuf, 0, gz, step);
                solidBuf = scratch.southSolidMerger.flushAll(SOLID_BUFFER, solidBuf, 1, gz, step);
                transBuf = scratch.northTransMerger.flushAll(TRANSLUCENT_BUFFER, transBuf, 0, gz, step);
                transBuf = scratch.southTransMerger.flushAll(TRANSLUCENT_BUFFER, transBuf, 1, gz, step);
            }

            // =========================================================================
            // PASS 1B: WEST (-X, dir=2) & EAST (+X, dir=3) VERTICAL FACES (column-major -> merge along Z!)
            // =========================================================================
            for (int gx = 0; gx < gridSize; gx++) {
                int px = gx + 1;
                float fx0 = gx * step;
                float fx1 = (gx + 1) * step;

                scratch.westSolidMerger.reset();
                scratch.eastSolidMerger.reset();
                scratch.westTransMerger.reset();
                scratch.eastTransMerger.reset();

                for (int gz = 0; gz < gridSize; gz++) {
                    int pz = gz + 1;
                    float fz0 = gz * step;
                    float fz1 = (gz + 1) * step;

                    int cellIdx = pz * paddedW + px;
                    int sStart = scratch.colStart[cellIdx];
                    int sEnd = scratch.colEnd[cellIdx];

                    if (sEnd > sStart) {
                        for (int s = sStart; s < sEnd; s++) {
                            int texId = texIds[s];
                            if (texId < 0) continue; // Skipped air or hidden trees in PASS 1A!

                            long sp = spans[s];
                            int rType = LodChunk.getRenderType(sp);
                            int blockId = LodChunk.getBlockId(sp);
                            int props = BlockTextureRegistry.getBlockProps(blockId);
                            int yMin = LodChunk.getMinY(sp);
                            int yMax = LodChunk.getMaxY(sp);
                            int rgb = colors[s];

                            boolean toTranslucent = (rType == LodChunk.RENDER_TRANSLUCENT);
                            boolean thisIsWater = toTranslucent && (props & BlockTextureRegistry.PROP_WATER) != 0;
                            boolean thisIsIce = toTranslucent && (props & BlockTextureRegistry.PROP_ICE) != 0;
                            boolean thisIsLeaves = (rType == LodChunk.RENDER_CUTOUT) && (props & BlockTextureRegistry.PROP_LEAVES) != 0;
                            boolean spanAo = computeAo && (rType == LodChunk.RENDER_OPAQUE);
                            int selfSky = LodChunk.getSkyLight(sp);
                            int selfEmissive = (props >>> BlockTextureRegistry.SHIFT_LIGHT_EMISSION) & 0xF;
                            byte faceAlpha = thisIsWater ? (byte) 168 : (byte) 255;

                            if (toTranslucent) {
                                transBuf = emitVerticalFaceIntervals(TRANSLUCENT_BUFFER, transBuf, scratch.westTransMerger, scratch, paddedW,
                                        gz, px - 1, pz, 2, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                                transBuf = emitVerticalFaceIntervals(TRANSLUCENT_BUFFER, transBuf, scratch.eastTransMerger, scratch, paddedW,
                                        gz, px + 1, pz, 3, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                            } else {
                                solidBuf = emitVerticalFaceIntervals(SOLID_BUFFER, solidBuf, scratch.westSolidMerger, scratch, paddedW,
                                        gz, px - 1, pz, 2, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                                solidBuf = emitVerticalFaceIntervals(SOLID_BUFFER, solidBuf, scratch.eastSolidMerger, scratch, paddedW,
                                        gz, px + 1, pz, 3, fx0, fx1, fz0, fz1, yMin, yMax,
                                        blockId, rType, thisIsWater, thisIsIce, thisIsLeaves, spanAo, rgb, faceAlpha, selfSky, selfEmissive, texId);
                            }
                        }
                    }

                    solidBuf = scratch.westSolidMerger.finishStep(SOLID_BUFFER, solidBuf, 2, gx, step);
                    solidBuf = scratch.eastSolidMerger.finishStep(SOLID_BUFFER, solidBuf, 3, gx, step);
                    transBuf = scratch.westTransMerger.finishStep(TRANSLUCENT_BUFFER, transBuf, 2, gx, step);
                    transBuf = scratch.eastTransMerger.finishStep(TRANSLUCENT_BUFFER, transBuf, 3, gx, step);
                }

                solidBuf = scratch.westSolidMerger.flushAll(SOLID_BUFFER, solidBuf, 2, gx, step);
                solidBuf = scratch.eastSolidMerger.flushAll(SOLID_BUFFER, solidBuf, 3, gx, step);
                transBuf = scratch.westTransMerger.flushAll(TRANSLUCENT_BUFFER, transBuf, 2, gx, step);
                transBuf = scratch.eastTransMerger.flushAll(TRANSLUCENT_BUFFER, transBuf, 3, gx, step);
            }

            // =========================================================================
            // PASS 2A: 2D GREEDY MESHING FOR PRIMARY TOP SURFACES (Ground, Seabed, & Tree Canopies!)
            // =========================================================================
            for (int gz = 0; gz < gridSize; gz++) {
                int rowStart = gz * gridSize;
                for (int gx = 0; gx < gridSize; gx++) {
                    int idx0 = rowStart + gx;
                    byte kind = scratch.topGreedyKind[idx0];
                    if (kind == 0 || scratch.topGreedyVisited[idx0]) continue;

                    short yVal = scratch.topGreedyY[idx0];
                    int tex = scratch.topGreedyTex[idx0];
                    int col = scratch.topGreedyColor[idx0];
                    byte light = scratch.topGreedyLight[idx0];
                    byte ao = scratch.topGreedyAo[idx0];

                    int w = 1;
                    while (gx + w < gridSize) {
                        int nIdx = rowStart + (gx + w);
                        if (scratch.topGreedyVisited[nIdx]
                                || scratch.topGreedyKind[nIdx] != kind
                                || scratch.topGreedyY[nIdx] != yVal
                                || scratch.topGreedyTex[nIdx] != tex
                                || scratch.topGreedyColor[nIdx] != col
                                || scratch.topGreedyLight[nIdx] != light
                                || scratch.topGreedyAo[nIdx] != ao) {
                            break;
                        }
                        w++;
                    }

                    int l = 1;
                    boolean canExpand = true;
                    while (gz + l < gridSize && canExpand) {
                        int rowBase = (gz + l) * gridSize + gx;
                        for (int dx = 0; dx < w; dx++) {
                            int nIdx = rowBase + dx;
                            if (scratch.topGreedyVisited[nIdx]
                                    || scratch.topGreedyKind[nIdx] != kind
                                    || scratch.topGreedyY[nIdx] != yVal
                                    || scratch.topGreedyTex[nIdx] != tex
                                    || scratch.topGreedyColor[nIdx] != col
                                    || scratch.topGreedyLight[nIdx] != light
                                    || scratch.topGreedyAo[nIdx] != ao) {
                                canExpand = false;
                                break;
                            }
                        }
                        if (canExpand) l++;
                    }

                    for (int dz = 0; dz < l; dz++) {
                        int rowBase = (gz + dz) * gridSize + gx;
                        Arrays.fill(scratch.topGreedyVisited, rowBase, rowBase + w, true);
                    }

                    solidBuf = ensureScratchCapacity(SOLID_BUFFER, solidBuf, SOLID_STRIDE * 4);
                    if (solidBuf.remaining() >= SOLID_STRIDE * 4) {
                        float x0 = gx * step;
                        float x1 = (gx + w) * step;
                        float z0 = gz * step;
                        float z1 = (gz + l) * step;
                        float yTop = (float) yVal;
                        putLitAoQuad(solidBuf,
                                x0, yTop, z0, ao,
                                x0, yTop, z1, ao,
                                x1, yTop, z1, ao,
                                x1, yTop, z0, ao,
                                col, (byte) 0, (byte) 127, (byte) 0, light, tex);
                    }
                }
            }

            // =========================================================================
            // PASS 2B: 2D GREEDY MESHING FOR TRANSLUCENT VOXEL WATER & ICE SURFACES
            // =========================================================================
            for (int gz = 0; gz < gridSize; gz++) {
                int rowStart = gz * gridSize;
                for (int gx = 0; gx < gridSize; gx++) {
                    int idx0 = rowStart + gx;
                    byte kind = scratch.waterGreedyKind[idx0];
                    if (kind == 0 || scratch.waterGreedyVisited[idx0]) continue;

                    short yVal = scratch.waterGreedyY[idx0];
                    int tex = scratch.waterGreedyTex[idx0];
                    int col = scratch.waterGreedyColor[idx0];
                    byte light = scratch.waterGreedyLight[idx0];
                    byte alpha = scratch.waterGreedyAlpha[idx0];

                    int w = 1;
                    while (gx + w < gridSize) {
                        int nIdx = rowStart + (gx + w);
                        if (scratch.waterGreedyVisited[nIdx]
                                || scratch.waterGreedyKind[nIdx] != kind
                                || scratch.waterGreedyY[nIdx] != yVal
                                || scratch.waterGreedyTex[nIdx] != tex
                                || scratch.waterGreedyColor[nIdx] != col
                                || scratch.waterGreedyLight[nIdx] != light
                                || scratch.waterGreedyAlpha[nIdx] != alpha) {
                            break;
                        }
                        w++;
                    }

                    int l = 1;
                    boolean canExpand = true;
                    while (gz + l < gridSize && canExpand) {
                        int rowBase = (gz + l) * gridSize + gx;
                        for (int dx = 0; dx < w; dx++) {
                            int nIdx = rowBase + dx;
                            if (scratch.waterGreedyVisited[nIdx]
                                    || scratch.waterGreedyKind[nIdx] != kind
                                    || scratch.waterGreedyY[nIdx] != yVal
                                    || scratch.waterGreedyTex[nIdx] != tex
                                    || scratch.waterGreedyColor[nIdx] != col
                                    || scratch.waterGreedyLight[nIdx] != light
                                    || scratch.waterGreedyAlpha[nIdx] != alpha) {
                                canExpand = false;
                                break;
                            }
                        }
                        if (canExpand) l++;
                    }

                    for (int dz = 0; dz < l; dz++) {
                        int rowBase = (gz + dz) * gridSize + gx;
                        Arrays.fill(scratch.waterGreedyVisited, rowBase, rowBase + w, true);
                    }

                    transBuf = ensureScratchCapacity(TRANSLUCENT_BUFFER, transBuf, SOLID_STRIDE * 4);
                    if (transBuf.remaining() >= SOLID_STRIDE * 4) {
                        float x0 = gx * step;
                        float x1 = (gx + w) * step;
                        float z0 = gz * step;
                        float z1 = (gz + l) * step;
                        float yTop = (kind == 1) ? ((float) yVal - 0.125f)
                                : ((kind == 3) ? ((float) yVal + 0.02f) : (float) yVal);
                        int lightPacked = (light & 0xFF) | ((kind == 3) ? 0x100 : 0);
                        putLitAoAlphaQuadPacked(transBuf,
                                x0, yTop, z0, (byte) 127,
                                x0, yTop, z1, (byte) 127,
                                x1, yTop, z1, (byte) 127,
                                x1, yTop, z0, (byte) 127,
                                col, alpha, (byte) 0, (byte) 127, (byte) 0, lightPacked, tex);
                    }
                }
            }

            solidBuf.flip();
            transBuf.flip();

            int solidVerts = solidBuf.remaining() / SOLID_STRIDE;
            int transVerts = transBuf.remaining() / SOLID_STRIDE;

            // Deterministic native MemoryUtil allocation (immediately freed in applyMesh -> zero DirectByteBuffer GC!)
            ByteBuffer finalSolid = (solidVerts > 0) ? MemoryUtil.memAlloc(solidBuf.remaining()) : null;
            if (finalSolid != null) {
                finalSolid.put(solidBuf);
                finalSolid.flip();
            }

            ByteBuffer finalTrans = (transVerts > 0) ? MemoryUtil.memAlloc(transBuf.remaining()) : null;
            if (finalTrans != null) {
                finalTrans.put(transBuf);
                finalTrans.flip();
            }

            this.building = false;
            this.activeLodStep = step;
            this.meshedNeighborMask = nMask;

            return new PreparedMesh(finalSolid, solidVerts, finalTrans, transVerts,
                    minMax[0], minMax[1], step, hasIcePatch, nMask);
        } catch (Throwable t) {
            LOGGER.error("Error building 3D span mesh in LodRegion (" + rx + ", " + rz + ")", t);
            this.building = false;
            return new PreparedMesh(null, 0, null, 0, 256, 0, targetStep, false, 0);
        }
    }

    /**
     * Single-pass top-to-bottom interval subtraction against neighbor column (npx, npz) (DH ColumnBox parity!).
     * Offers horizontally mergeable quads to the RunMerger (cutting vertical face counts by 50-80%),
     * while emitting non-uniform AO corner quads immediately for 100% exact Smooth Lighting AO!
     */
    private static ByteBuffer emitVerticalFaceIntervals(ThreadLocal<ByteBuffer> tl, ByteBuffer buf, RunMerger merger,
                                                        MeshScratch scratch, int paddedW,
                                                        int mergeCoord, int npx, int npz, int dir,
                                                        float fx0, float fx1, float fz0, float fz1,
                                                        int yMin, int yMax,
                                                        int thisBlockId, int thisRenderType, boolean thisIsWater, boolean thisIsIce, boolean thisIsLeaves,
                                                        boolean computeAo,
                                                        int rgb, byte alphaByte,
                                                        int selfSkyLight, int selfEmissive, int texId) {
        int nCell = npz * paddedW + npx;
        int nStart = scratch.colStart[nCell];
        int nEnd = scratch.colEnd[nCell];

        // Skip hanging boundary skirts when neighbor region hasn't streamed in yet
        if (nEnd <= nStart) {
            return buf;
        }

        long[] spans = scratch.spans;
        int remTop = yMax;

        for (int ns = nStart; ns < nEnd && remTop >= yMin; ns++) {
            long nsp = spans[ns];
            int nMax = LodChunk.getMaxY(nsp);
            int nMin = LodChunk.getMinY(nsp);

            if (nMin > remTop) continue;

            if (remTop > nMax) {
                int segBot = Math.max(yMin, nMax + 1);
                int segTop = remTop;
                int gapSky = (ns == nStart) ? 15 : Math.max(LodChunk.getSkyLight(nsp), LodChunk.getSkyLight(spans[ns - 1]));
                int gapBlk = (ns == nStart) ? selfEmissive
                        : Math.max(selfEmissive, Math.max(LodChunk.getBlockLight(nsp), LodChunk.getBlockLight(spans[ns - 1])));
                buf = emitOrMergeVerticalSubQuad(tl, buf, merger, scratch, paddedW, mergeCoord, npx, npz, dir,
                        fx0, fx1, fz0, fz1, segBot, segTop, thisIsWater && segTop == yMax,
                        computeAo && !thisIsWater,
                        rgb, alphaByte, (byte) (((gapSky & 0xF) << 4) | (gapBlk & 0xF)), texId);
                remTop = segBot - 1;
                if (remTop < yMin) break;
            }

            if (nMax < yMin) break;

            int ovMax = Math.min(remTop, nMax);
            int ovMin = Math.max(yMin, nMin);

            int nType = LodChunk.getRenderType(nsp);
            int nBlockId = LodChunk.getBlockId(nsp);
            int nProps = (nBlockId > 0) ? BlockTextureRegistry.getBlockProps(nBlockId) : 0;
            boolean nIsWater = (nType == LodChunk.RENDER_TRANSLUCENT) && (nProps & BlockTextureRegistry.PROP_WATER) != 0;
            boolean nIsIce = (nProps & BlockTextureRegistry.PROP_ICE) != 0;
            boolean occluded = (nType == LodChunk.RENDER_OPAQUE)
                    || (thisIsWater && (nIsWater || nIsIce))
                    || (thisIsIce && (nIsIce || nIsWater))
                    || (thisIsLeaves && nType == LodChunk.RENDER_CUTOUT)
                    || (thisRenderType == LodChunk.RENDER_TRANSLUCENT && nType == LodChunk.RENDER_TRANSLUCENT && nBlockId == thisBlockId)
                    || (thisRenderType == LodChunk.RENDER_CUTOUT && nType == LodChunk.RENDER_CUTOUT && nBlockId == thisBlockId);

            if (!occluded && ovMin <= ovMax) {
                int sky = LodChunk.getSkyLight(nsp);
                int blk = Math.max(LodChunk.getBlockLight(nsp), selfEmissive);
                if (nType != LodChunk.RENDER_AIR && !nIsWater) {
                    if (sky == 0) {
                        int aboveNSky = (ns == nStart) ? 15 : LodChunk.getSkyLight(spans[ns - 1]);
                        int fallbackSky = Math.max(selfSkyLight, aboveNSky);
                        if (fallbackSky > 0) {
                            sky = Math.max(0, fallbackSky - 2);
                        }
                    }
                    if (blk == 0 && ns > nStart) {
                        int aboveNBlk = LodChunk.getBlockLight(spans[ns - 1]);
                        if (aboveNBlk > 1) {
                            blk = aboveNBlk - 1;
                        }
                    }
                }
                byte lightByte = (byte) (((sky & 0xF) << 4) | (blk & 0xF));
                buf = emitOrMergeVerticalSubQuad(tl, buf, merger, scratch, paddedW, mergeCoord, npx, npz, dir,
                        fx0, fx1, fz0, fz1, ovMin, ovMax, thisIsWater && ovMax == yMax,
                        computeAo && !thisIsWater && !nIsWater,
                        rgb, alphaByte, lightByte, texId);
            }

            remTop = ovMin - 1;
        }

        if (remTop >= yMin) {
            long lastNsp = spans[nEnd - 1];
            int sky = (LodChunk.getRenderType(lastNsp) == LodChunk.RENDER_AIR)
                    ? LodChunk.getSkyLight(lastNsp)
                    : Math.max(selfSkyLight, LodChunk.getSkyLight(lastNsp));
            int blk = Math.max(LodChunk.getBlockLight(lastNsp), selfEmissive);
            byte lightByte = (byte) (((sky & 0xF) << 4) | (blk & 0xF));
            buf = emitOrMergeVerticalSubQuad(tl, buf, merger, scratch, paddedW, mergeCoord, npx, npz, dir,
                    fx0, fx1, fz0, fz1, yMin, remTop, thisIsWater && remTop == yMax,
                    computeAo && !thisIsWater,
                    rgb, alphaByte, lightByte, texId);
        }

        return buf;
    }

    private static ByteBuffer emitOrMergeVerticalSubQuad(ThreadLocal<ByteBuffer> tl, ByteBuffer buf, RunMerger merger,
                                                         MeshScratch scratch, int paddedW,
                                                         int mergeCoord, int npx, int npz, int dir,
                                                         float fx0, float fx1, float fz0, float fz1,
                                                         int segBot, int segTop, boolean trimWaterTop, boolean evalAo,
                                                         int rgb, byte alphaByte, byte lightByte, int texId) {
        if (!evalAo) {
            merger.add(mergeCoord, segBot, segTop, texId, rgb,
                    RunMerger.packMeta(alphaByte, lightByte, (byte) 127, (byte) 127, trimWaterTop));
            return buf;
        }

        if (dir == 0 || dir == 1) {
            boolean topOcc = isAoOccluderAt(scratch, paddedW, npx, npz, segTop + 1);
            boolean botOcc = isAoOccluderAt(scratch, paddedW, npx, npz, segBot - 1);
            boolean wTop = isAoOccluderAt(scratch, paddedW, npx - 1, npz, segTop);
            boolean eTop = isAoOccluderAt(scratch, paddedW, npx + 1, npz, segTop);
            boolean wBot = isAoOccluderAt(scratch, paddedW, npx - 1, npz, segBot);
            boolean eBot = isAoOccluderAt(scratch, paddedW, npx + 1, npz, segBot);
            boolean nwC = isAoOccluderAt(scratch, paddedW, npx - 1, npz, segTop + 1);
            boolean neC = isAoOccluderAt(scratch, paddedW, npx + 1, npz, segTop + 1);
            boolean bwC = isAoOccluderAt(scratch, paddedW, npx - 1, npz, segBot - 1);
            boolean beC = isAoOccluderAt(scratch, paddedW, npx + 1, npz, segBot - 1);

            byte aoTopW = calcCornerAo(wTop, topOcc, nwC);
            byte aoTopE = calcCornerAo(eTop, topOcc, neC);
            byte aoBotW = calcCornerAo(wBot, botOcc, bwC);
            byte aoBotE = calcCornerAo(eBot, botOcc, beC);

            if (aoTopW == aoTopE && aoBotW == aoBotE) {
                merger.add(mergeCoord, segBot, segTop, texId, rgb,
                        RunMerger.packMeta(alphaByte, lightByte, aoTopW, aoBotW, trimWaterTop));
                return buf;
            }

            buf = ensureScratchCapacity(tl, buf, SOLID_STRIDE * 4);
            float yBot = (float) segBot;
            float yTop = trimWaterTop ? (segTop + 0.875f) : (float) (segTop + 1);
            if (dir == 0) {
                putLitAoAlphaQuad(buf,
                        fx1, yTop, fz0, aoTopE,
                        fx1, yBot, fz0, aoBotE,
                        fx0, yBot, fz0, aoBotW,
                        fx0, yTop, fz0, aoTopW,
                        rgb, alphaByte, (byte) 0, (byte) 0, (byte) -127, lightByte, texId);
            } else {
                putLitAoAlphaQuad(buf,
                        fx0, yBot, fz1, aoBotW,
                        fx1, yBot, fz1, aoBotE,
                        fx1, yTop, fz1, aoTopE,
                        fx0, yTop, fz1, aoTopW,
                        rgb, alphaByte, (byte) 0, (byte) 0, (byte) 127, lightByte, texId);
            }
        } else {
            boolean topOcc = isAoOccluderAt(scratch, paddedW, npx, npz, segTop + 1);
            boolean botOcc = isAoOccluderAt(scratch, paddedW, npx, npz, segBot - 1);
            boolean nTop = isAoOccluderAt(scratch, paddedW, npx, npz - 1, segTop);
            boolean sTop = isAoOccluderAt(scratch, paddedW, npx, npz + 1, segTop);
            boolean nBot = isAoOccluderAt(scratch, paddedW, npx, npz - 1, segBot);
            boolean sBot = isAoOccluderAt(scratch, paddedW, npx, npz + 1, segBot);
            boolean tnC = isAoOccluderAt(scratch, paddedW, npx, npz - 1, segTop + 1);
            boolean tsC = isAoOccluderAt(scratch, paddedW, npx, npz + 1, segTop + 1);
            boolean bnC = isAoOccluderAt(scratch, paddedW, npx, npz - 1, segBot - 1);
            boolean bsC = isAoOccluderAt(scratch, paddedW, npx, npz + 1, segBot - 1);

            byte aoTopN = calcCornerAo(nTop, topOcc, tnC);
            byte aoTopS = calcCornerAo(sTop, topOcc, tsC);
            byte aoBotN = calcCornerAo(nBot, botOcc, bnC);
            byte aoBotS = calcCornerAo(sBot, botOcc, bsC);

            if (aoTopN == aoTopS && aoBotN == aoBotS) {
                merger.add(mergeCoord, segBot, segTop, texId, rgb,
                        RunMerger.packMeta(alphaByte, lightByte, aoTopN, aoBotN, trimWaterTop));
                return buf;
            }

            buf = ensureScratchCapacity(tl, buf, SOLID_STRIDE * 4);
            float yBot = (float) segBot;
            float yTop = trimWaterTop ? (segTop + 0.875f) : (float) (segTop + 1);
            if (dir == 2) {
                putLitAoAlphaQuad(buf,
                        fx0, yBot, fz0, aoBotN,
                        fx0, yBot, fz1, aoBotS,
                        fx0, yTop, fz1, aoTopS,
                        fx0, yTop, fz0, aoTopN,
                        rgb, alphaByte, (byte) -127, (byte) 0, (byte) 0, lightByte, texId);
            } else {
                putLitAoAlphaQuad(buf,
                        fx1, yTop, fz1, aoTopS,
                        fx1, yBot, fz1, aoBotS,
                        fx1, yBot, fz0, aoBotN,
                        fx1, yTop, fz0, aoTopN,
                        rgb, alphaByte, (byte) 127, (byte) 0, (byte) 0, lightByte, texId);
            }
        }
        return buf;
    }

    private static void putLitAoQuad(ByteBuffer buf,
                                     float x0, float y0, float z0, byte ao0,
                                     float x1, float y1, float z1, byte ao1,
                                     float x2, float y2, float z2, byte ao2,
                                     float x3, float y3, float z3, byte ao3,
                                     int rgb, byte nx, byte ny, byte nz, byte lightByte, int texId) {
        putLitAoAlphaQuadPacked(buf,
                x0, y0, z0, ao0,
                x1, y1, z1, ao1,
                x2, y2, z2, ao2,
                x3, y3, z3, ao3,
                rgb, (byte) 255, nx, ny, nz, lightByte & 0xFF, texId);
    }

    private static void putLitAoAlphaQuad(ByteBuffer buf,
                                          float x0, float y0, float z0, byte ao0,
                                          float x1, float y1, float z1, byte ao1,
                                          float x2, float y2, float z2, byte ao2,
                                          float x3, float y3, float z3, byte ao3,
                                          int rgb, byte alphaByte, byte nx, byte ny, byte nz, byte lightByte, int texId) {
        putLitAoAlphaQuadPacked(buf,
                x0, y0, z0, ao0,
                x1, y1, z1, ao1,
                x2, y2, z2, ao2,
                x3, y3, z3, ao3,
                rgb, alphaByte, nx, ny, nz, lightByte & 0xFF, texId);
    }

    private static void putLitAoAlphaQuadPacked(ByteBuffer buf,
                                                float x0, float y0, float z0, byte ao0,
                                                float x1, float y1, float z1, byte ao1,
                                                float x2, float y2, float z2, byte ao2,
                                                float x3, float y3, float z3, byte ao3,
                                                int rgb, byte alphaByte, byte nx, byte ny, byte nz, int lightPacked, int texId) {
        if (buf.remaining() < SOLID_STRIDE * 4) return;
        int packed = lightPacked & 0xFFFF;
        if ((ao0 + ao2) < (ao1 + ao3)) {
            putSolidVertex(buf, x1, y1, z1, rgb, alphaByte, nx, ny, nz, ao1, packed, texId);
            putSolidVertex(buf, x2, y2, z2, rgb, alphaByte, nx, ny, nz, ao2, packed, texId);
            putSolidVertex(buf, x3, y3, z3, rgb, alphaByte, nx, ny, nz, ao3, packed, texId);
            putSolidVertex(buf, x0, y0, z0, rgb, alphaByte, nx, ny, nz, ao0, packed, texId);
        } else {
            putSolidVertex(buf, x0, y0, z0, rgb, alphaByte, nx, ny, nz, ao0, packed, texId);
            putSolidVertex(buf, x1, y1, z1, rgb, alphaByte, nx, ny, nz, ao1, packed, texId);
            putSolidVertex(buf, x2, y2, z2, rgb, alphaByte, nx, ny, nz, ao2, packed, texId);
            putSolidVertex(buf, x3, y3, z3, rgb, alphaByte, nx, ny, nz, ao3, packed, texId);
        }
    }

    private static void putSolidVertex(ByteBuffer buf, float x, float y, float z,
                                       int rgb, byte alphaByte, byte nx, byte ny, byte nz, byte aoByte,
                                       int lightPacked, int texId) {
        buf.putFloat(x);
        buf.putFloat(y);
        buf.putFloat(z);
        buf.put((byte) ((rgb >> 16) & 0xFF));
        buf.put((byte) ((rgb >> 8) & 0xFF));
        buf.put((byte) (rgb & 0xFF));
        buf.put(alphaByte);
        buf.put(nx);
        buf.put(ny);
        buf.put(nz);
        buf.put(aoByte);
        buf.putShort((short) (lightPacked & 0xFFFF));
        buf.putShort((short) (texId & 0xFFFF));
    }

    private static void uploadSolidFormatVao(int vao, int vbo, ByteBuffer data) {
        GL41.glBindVertexArray(vao);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, vbo);
        GL41.glBufferData(GL41.GL_ARRAY_BUFFER, data, GL41.GL_STATIC_DRAW);

        GL41.glEnableVertexAttribArray(0);
        GL41.glVertexAttribPointer(0, 3, GL41.GL_FLOAT, false, SOLID_STRIDE, 0);
        GL41.glEnableVertexAttribArray(1);
        GL41.glVertexAttribPointer(1, 4, GL41.GL_UNSIGNED_BYTE, true, SOLID_STRIDE, 12);
        GL41.glEnableVertexAttribArray(2);
        GL41.glVertexAttribPointer(2, 4, GL41.GL_BYTE, true, SOLID_STRIDE, 16);
        GL41.glEnableVertexAttribArray(3);
        GL41.glVertexAttribIPointer(3, 2, GL41.GL_UNSIGNED_SHORT, SOLID_STRIDE, 20);

        GL41.glBindBuffer(GL41.GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.getEbo());
        GL41.glBindVertexArray(0);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
    }

    public void applyMesh(PreparedMesh mesh) {
        if (mesh == null) return;
        try {
            boolean hadSolid = (this.solidVertexCount > 0);
            this.minHeight = mesh.minHeight;
            this.maxHeight = mesh.maxHeight;
            this.activeLodStep = mesh.lodStep;
            this.hasIcePatchGeometry = mesh.hasIcePatch;
            this.meshedNeighborMask = mesh.neighborMask;
            if (this.uploadTimestampMs == 0 || (!hadSolid && mesh.solidVertexCount > 0)) {
                this.uploadTimestampMs = System.currentTimeMillis();
            }

            if (mesh.solidBuffer != null && mesh.solidVertexCount > 0) {
                if (solidVao == 0) solidVao = GL41.glGenVertexArrays();
                if (solidVbo == 0) solidVbo = GL41.glGenBuffers();
                uploadSolidFormatVao(solidVao, solidVbo, mesh.solidBuffer);
                this.solidVertexCount = mesh.solidVertexCount;
            } else {
                if (solidVbo != 0) { GL41.glDeleteBuffers(solidVbo); solidVbo = 0; }
                if (solidVao != 0) { GL41.glDeleteVertexArrays(solidVao); solidVao = 0; }
                this.solidVertexCount = 0;
            }

            if (mesh.translucentBuffer != null && mesh.translucentVertexCount > 0) {
                if (translucentVao == 0) translucentVao = GL41.glGenVertexArrays();
                if (translucentVbo == 0) translucentVbo = GL41.glGenBuffers();
                uploadSolidFormatVao(translucentVao, translucentVbo, mesh.translucentBuffer);
                this.translucentVertexCount = mesh.translucentVertexCount;
            } else {
                if (translucentVbo != 0) { GL41.glDeleteBuffers(translucentVbo); translucentVbo = 0; }
                if (translucentVao != 0) { GL41.glDeleteVertexArrays(translucentVao); translucentVao = 0; }
                this.translucentVertexCount = 0;
            }
        } finally {
            mesh.free();
        }
    }

    public float computeYAnimOffset(double camX, double camZ, long nowMs, int seaLevel, int convDist, boolean riseAnimEnabled) {
        if (!riseAnimEnabled) {
            return 0.0f;
        }

        // Exact terrain-matched drop height (eliminates huge underwater dead-zone so Voxel LOD rises visibly
        // across the ENTIRE animation at the exact same speed Low-Poly / Multiplane dives!)
        float maxDrop = Math.max(8.0f, (float) (this.maxHeight - seaLevel + 3.0f));

        float timeOffset = 0.0f;
        if (uploadTimestampMs > 0) {
            long elapsed = nowMs - uploadTimestampMs;
            if (elapsed < 900L) {
                float p = Math.max(0.0f, Math.min(1.0f, (float) elapsed / 900.0f));
                float ease = p * p * (3.0f - 2.0f * p);
                timeOffset = (1.0f - ease) * maxDrop;
            }
        }

        float distOffset = 0.0f;
        // Tight simultaneous 48m rise band [convDist - 48 .. convDist] synced 1:1 with Low-Poly / Multiplane dive!
        double startRise = (double) convDist;
        double endRise = (double) convDist - 48.0;
        if (this.lastDistSq > (float) (endRise * endRise)) {
            double dist = Math.sqrt(this.lastDistSq);
            float t = (float) Math.max(0.0, Math.min(1.0, (dist - endRise) / (startRise - endRise)));
            t = t * t * (3.0f - 2.0f * t);
            distOffset = t * maxDrop;
        }

        return Math.max(timeOffset, distOffset);
    }

    /**
     * Computes active loaded chunk column bitmask for this region every frame using squared-distance early-out.
     */
    public long computeLoadedChunkMask(double camX, double camZ, double vanillaRadius, long nowMs) {
        double thresh = vanillaRadius * 1.5 + 32.0;
        if (getClosestDistanceSq(camX, camZ) > thresh * thresh) {
            this.loadedChunkMask = 0L;
            this.loadedTranslucentMask = 0L;
            promoteDeferredDirtyIfNeeded(0L, nowMs);
            return 0L;
        }
        LodManager manager = LodManager.getInstance();
        long mask = 0L;
        long transMask = 0L;
        int baseCx = this.rx << 3;
        int baseCz = this.rz << 3;
        for (int lz = 0; lz < 8; lz++) {
            int row = lz << 3;
            int cz = baseCz + lz;
            for (int lx = 0; lx < 8; lx++) {
                int bitIdx = row | lx;
                int cx = baseCx + lx;
                LodChunk chunk = chunkGrid.get(bitIdx);
                if (manager.isChunkRendered(cx, cz, chunk)) {
                    long bit = 1L << bitIdx;
                    mask |= bit;
                    transMask |= bit;
                } else if (manager.isChunkTranslucentRendered(cx, cz, chunk)) {
                    transMask |= (1L << bitIdx);
                }
            }
        }
        this.loadedChunkMask = mask;
        this.loadedTranslucentMask = transMask;
        promoteDeferredDirtyIfNeeded(mask, nowMs);
        return mask;
    }

    public boolean hasSolidGeometry() {
        return solidVao != 0 && solidVertexCount > 0;
    }

    public boolean hasTranslucentGeometry() {
        return translucentVao != 0 && translucentVertexCount > 0;
    }

    /**
     * Ultra-lean solid draw using pre-bound shader & cached uRegionOffset (no per-region mat4 or globalSetUniforms!).
     */
    public void drawSolidWithLodShader(double camX, double camY, double camZ, LodSolidShader shader,
                                       long mask, float yAnim, boolean isFastOpaqueShader) {
        if (solidVao == 0 || solidVertexCount == 0 || mask == -1L) return;

        shader.setRegionOffset((float) (worldX - camX), (float) (-camY - yAnim), (float) (worldZ - camZ));
        if (!isFastOpaqueShader) {
            shader.setLoadedChunkMask((int) mask, (int) (mask >>> 32));
            shader.setYAnim(yAnim);
        }

        GL41.glBindVertexArray(solidVao);
        GL41.glDrawElements(GL41.GL_TRIANGLES, (solidVertexCount / 4) * 6, GL41.GL_UNSIGNED_INT, 0);
    }

    /** Fallback draw for non-LodSolidShader (Shaders.COLOR_WORLD). */
    public void drawSolidFallback(double camX, double camY, double camZ, Shader activeShader, long mask, float yAnim) {
        if (solidVao == 0 || solidVertexCount == 0 || mask == -1L) return;

        GLRenderer.modelM4f().identity().translate(
                (float) (worldX - camX),
                (float) (-camY - yAnim),
                (float) (worldZ - camZ)
        );
        GLRenderer.globalSetUniforms(activeShader);

        GL41.glBindVertexArray(solidVao);
        GL41.glDrawElements(GL41.GL_TRIANGLES, (solidVertexCount / 4) * 6, GL41.GL_UNSIGNED_INT, 0);
    }

    /**
     * Ultra-lean translucent draw (reuses frameYAnim computed in solid pass, zero mat4/globalSetUniforms per region!).
     */
    public void drawTranslucentWithLodShader(double camX, double camY, double camZ, LodSolidShader shader) {
        if (translucentVao == 0 || translucentVertexCount == 0) return;
        long mask = this.loadedTranslucentMask;
        if (mask == -1L && !hasIcePatchGeometry) return;

        float yAnim = this.frameYAnim;
        shader.setRegionOffset((float) (worldX - camX), (float) (-camY - yAnim), (float) (worldZ - camZ));
        shader.setLoadedChunkMask((int) mask, (int) (mask >>> 32));
        shader.setYAnim(yAnim);

        GL41.glBindVertexArray(translucentVao);
        GL41.glDrawElements(GL41.GL_TRIANGLES, (translucentVertexCount / 4) * 6, GL41.GL_UNSIGNED_INT, 0);
    }

    public void delete() {
        deleteGlResources();
    }

    public void deleteGlResources() {
        if (solidVbo != 0) { GL41.glDeleteBuffers(solidVbo); solidVbo = 0; }
        if (solidVao != 0) { GL41.glDeleteVertexArrays(solidVao); solidVao = 0; }
        solidVertexCount = 0;

        if (translucentVbo != 0) { GL41.glDeleteBuffers(translucentVbo); translucentVbo = 0; }
        if (translucentVao != 0) { GL41.glDeleteVertexArrays(translucentVao); translucentVao = 0; }
        translucentVertexCount = 0;

        uploadTimestampMs = 0;
    }
}
