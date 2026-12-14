package turniplabs.distantadventures.lod.storage;

import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.lod.LodChunk;
import turniplabs.distantadventures.lod.LodRegion;

import java.io.*;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * High-performance compressed binary disk cache (format v21) for Distant Adventures 3D multi-span LODs.
 *
 * <p>Stored per world and dimension at:
 * {@code <world_save>/data/distant_adventures/dim_<id>/r.<rx>.<rz>.lod}</p>
 *
 * <p><b>Distant Horizons Inspiration:</b> The concepts of per-region persistent binary LOD storage,
 * string-keyed block palettes for ID-remapping resilience, and real-vs-generated data provenance
 * were inspired by Distant Horizons' data storage model, implemented clean-room here as compact
 * GZIP-compressed ({@code Deflater.BEST_SPEED}) binary region files with atomic temp-file swaps.</p>
 *
 * <h3>Binary Format Layout (v21)</h3>
 * <ul>
 *   <li>Header: {@code MAGIC (0x44484C4F)}, {@code VERSION (21)}, region coords {@code (rx, rz)},
 *       timestamp, 64-bit {@code chunkMask}, and 64-bit {@code realChunkMask} (ensuring real
 *       {@code .mcr} terrain and player builds are never overwritten by procedural synthesis).</li>
 *   <li>Per-region string block-key palette ({@code Blocks.keyToIdMap}) resolving safely across BTA updates.</li>
 *   <li>Per-chunk top-to-bottom 3D RLE spans: palette index, metadata, {@code minY/maxY}, packed
 *       {@code skyLight/blockLight}, span flags, render type, and 24-bit biome-tinted RGB.</li>
 *   <li>Files with older format versions are cleanly discarded so updated terrain/foliage logic regenerates.</li>
 * </ul>
 */
public class LodDiskCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final int MAGIC = 0x44484C4F; // "DHLO"
    private static final int VERSION = 21; // v21: snow-topped leaves keep normal leaf color & texture on sides/bottom with snow on top!

    // Reusable per-thread scratch for zero-boxing blockId -> paletteIdx mapping during saveRegion()
    private static final class SaveScratch {
        final int[] blockIdToPal = new int[16384];
        final int[] usedBlockIds = new int[4096];
        final LodChunk[] snapshot = new LodChunk[64];
    }

    private static final ThreadLocal<SaveScratch> SAVE_SCRATCH = ThreadLocal.withInitial(SaveScratch::new);

    /** Fast GZIP output stream using Deflater.BEST_SPEED (3-4x less CPU than default level 6) and 16 KB buffer. */
    private static final class FastGZIPOutputStream extends GZIPOutputStream {
        FastGZIPOutputStream(OutputStream out) throws IOException {
            super(out, 16384);
            this.def.setLevel(Deflater.BEST_SPEED);
        }
    }

    private final File storageDir;

    public LodDiskCache(File storageDir) {
        this.storageDir = storageDir;
        if (!storageDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            storageDir.mkdirs();
        }
    }

    public File getRegionFile(int rx, int rz) {
        return new File(storageDir, "r." + rx + "." + rz + ".lod");
    }

    public boolean hasRegionFile(int rx, int rz) {
        return getRegionFile(rx, rz).exists();
    }

    public List<File> listAllRegionFiles() {
        List<File> list = new ArrayList<>();
        File[] files = storageDir.listFiles((dir, name) -> name.startsWith("r.") && name.endsWith(".lod"));
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.length() > 0) {
                    list.add(f);
                }
            }
        }
        return list;
    }

    public synchronized void clearAll() {
        List<File> files = listAllRegionFiles();
        for (File f : files) {
            try {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } catch (Throwable ignored) {}
        }
        LOGGER.info("Distant Adventures: Cleared {} region cache files from disk.", files.size());
    }

    private static int resolveBlockIdFromKey(String key) {
        if (key == null || key.isEmpty()) return 0;
        try {
            if (Blocks.keyToIdMap != null && Blocks.keyToIdMap.containsKey(key)) {
                return Blocks.keyToIdMap.getInt(key);
            }
        } catch (Throwable ignored) {}
        // Linear fallback in case key format differs
        for (int i = 1; i < Blocks.blocksList.length; i++) {
            Block<?> b = Blocks.blocksList[i];
            if (b != null && key.equals(b.getKey())) {
                return i;
            }
        }
        return (Blocks.STONE != null) ? Blocks.STONE.id() : 1;
    }

    /**
     * Loads a {@link LodRegion} directly from its compressed binary {@code .lod} file.
     * Returns {@code null} if the file is missing, corrupt, or from an older format version.
     */
    public LodRegion loadRegion(File file) {
        if (!file.exists() || file.length() < 16) return null;

        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new BufferedInputStream(new FileInputStream(file), 32768), 16384), 32768))) {
            int magic = in.readInt();
            if (magic != MAGIC) {
                LOGGER.warn("Corrupt LOD cache magic in {}: 0x{}", file.getName(), Integer.toHexString(magic));
                return null;
            }

            int version = in.readInt();
            if (version != VERSION) {
                // Outdated cache format: cleanly discard so current v21 3D multi-span + real .mcr data regenerates
                return null;
            }

            int rx = in.readInt();
            int rz = in.readInt();
            /* long timestamp = */ in.readLong();
            long chunkMask = in.readLong();
            long realChunkMask = in.readLong();

            // Read string block palette (index 0 is always air = 0)
            int paletteSize = in.readUnsignedShort();
            int[] paletteToBlockId = new int[paletteSize];
            paletteToBlockId[0] = 0;
            for (int p = 1; p < paletteSize; p++) {
                String blockKey = in.readUTF();
                paletteToBlockId[p] = resolveBlockIdFromKey(blockKey);
            }

            LodRegion region = new LodRegion(rx, rz);

            for (int i = 0; i < 64; i++) {
                if ((chunkMask & (1L << i)) == 0L) continue;

                int czOffset = i >> 3;
                int cxOffset = i & 7;
                int chunkX = (rx << 3) + cxOffset;
                int chunkZ = (rz << 3) + czOffset;

                LodChunk chunk = new LodChunk(chunkX, chunkZ);
                chunk.isRealData = (realChunkMask & (1L << i)) != 0L;

                int totalSpans = in.readInt();
                if (totalSpans < 0 || totalSpans > 65536) {
                    LOGGER.warn("Invalid span count {} in {}", totalSpans, file.getName());
                    return null;
                }

                long[] spans = new long[totalSpans];
                int[] spanColors = new int[totalSpans];
                int cursor = 0;
                int minH = 256;
                int maxH = 0;

                for (int col = 0; col < 256; col++) {
                    chunk.colStart[col] = cursor;
                    int count = in.readUnsignedByte();
                    if (cursor + count > totalSpans) {
                        return null;
                    }

                    short surfH = 0;
                    boolean surfWater = false;
                    short surfBid = 0;
                    boolean surfSnow = false;

                    for (int k = 0; k < count; k++) {
                        int palIdx = in.readUnsignedShort();
                        int blockId = (palIdx < paletteToBlockId.length) ? paletteToBlockId[palIdx] : 0;
                        int meta = in.readUnsignedByte();
                        int minY = in.readUnsignedByte();
                        int maxY = in.readUnsignedByte();
                        int lightByte = in.readUnsignedByte();
                        int skyLight = (lightByte >>> 4) & 0xF;
                        int blockLight = lightByte & 0xF;
                        int flagsAndType = in.readUnsignedByte();
                        int flags = flagsAndType & 0x3;
                        int renderType = (flagsAndType >>> 2) & 0x3;
                        int rgb = ((in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte());

                        long encoded = LodChunk.encodeSpan(blockId, meta, minY, maxY, skyLight, blockLight, flags, renderType);
                        spans[cursor] = encoded;
                        spanColors[cursor] = rgb;
                        cursor++;

                        if (surfH == 0 && renderType != LodChunk.RENDER_AIR && renderType != LodChunk.RENDER_CUTOUT) {
                            surfH = (short) maxY;
                            surfWater = (flags & LodChunk.SPAN_FLAG_WATER_SURFACE) != 0;
                            surfBid = (short) blockId;
                            surfSnow = (flags & LodChunk.SPAN_FLAG_SNOW_COVER) != 0;
                        }
                        if (renderType != LodChunk.RENDER_AIR && maxY > maxH) {
                            maxH = maxY;
                        }
                    }

                    if (surfH == 0 && count > 0) {
                        for (int k = 0; k < count; k++) {
                            long spk = spans[chunk.colStart[col] + k];
                            if (LodChunk.getRenderType(spk) != LodChunk.RENDER_AIR) {
                                surfH = (short) LodChunk.getMaxY(spk);
                                surfBid = (short) LodChunk.getBlockId(spk);
                                break;
                            }
                        }
                    }

                    chunk.heights[col] = surfH;
                    chunk.isWater[col] = surfWater;
                    chunk.blockIds[col] = surfBid;
                    chunk.hasSnowCover[col] = surfSnow;

                    if (surfH < minH) minH = surfH;
                    if (surfH > maxH) maxH = surfH;
                }

                chunk.colStart[256] = cursor;
                chunk.spans = spans;
                chunk.spanColors = spanColors;
                chunk.minHeight = minH;
                chunk.maxHeight = maxH;
                region.putChunk(chunk);
            }

            region.clearDirtyForLoad();
            return region;
        } catch (Throwable t) {
            LOGGER.error("Failed to read LOD region cache from " + file.getName(), t);
            return null;
        }
    }

    /**
     * Saves a {@link LodRegion} atomically to disk using the current compressed binary {@code .lod} format
     * (writes to a per-thread temp file and atomically replaces the target file).
     */
    public void saveRegion(LodRegion region) {
        if (region == null) return;

        File targetFile = getRegionFile(region.rx, region.rz);
        File tempFile = new File(storageDir, targetFile.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");

        SaveScratch scratch = SAVE_SCRATCH.get();
        int[] blockIdToPal = scratch.blockIdToPal;
        int[] usedBlockIds = scratch.usedBlockIds;
        int usedCount = 0;

        try {
            long chunkMask = 0L;
            long realChunkMask = 0L;
            LodChunk[] snapshot = scratch.snapshot;

            // Build per-region string palette of all block IDs referenced in this region (zero boxing!)
            List<String> paletteKeys = new ArrayList<>(32);
            paletteKeys.add("");

            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    int idx = (cz << 3) | cx;
                    LodChunk c = region.getChunk(cx, cz);
                    snapshot[idx] = null;
                    if (c != null && c.spans != null) {
                        snapshot[idx] = c;
                        chunkMask |= (1L << idx);
                        if (c.isRealData) {
                            realChunkMask |= (1L << idx);
                        }
                        int total = c.colStart[256];
                        long[] cSpans = c.spans;
                        for (int s = 0; s < total; s++) {
                            int bId = LodChunk.getBlockId(cSpans[s]);
                            if (bId > 0 && bId < blockIdToPal.length && blockIdToPal[bId] == 0) {
                                String key = "";
                                if (bId < Blocks.blocksList.length && Blocks.blocksList[bId] != null && Blocks.blocksList[bId].getKey() != null) {
                                    key = Blocks.blocksList[bId].getKey();
                                }
                                int palIdx = paletteKeys.size();
                                blockIdToPal[bId] = palIdx;
                                if (usedCount < usedBlockIds.length) {
                                    usedBlockIds[usedCount++] = bId;
                                }
                                paletteKeys.add(key);
                            }
                        }
                    }
                }
            }

            if (chunkMask == 0L) {
                return;
            }

            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FastGZIPOutputStream(new BufferedOutputStream(new FileOutputStream(tempFile), 32768)), 32768))) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeInt(region.rx);
                out.writeInt(region.rz);
                out.writeLong(System.currentTimeMillis());
                out.writeLong(chunkMask);
                out.writeLong(realChunkMask);

                // Write string palette
                out.writeShort(paletteKeys.size());
                for (int p = 1; p < paletteKeys.size(); p++) {
                    out.writeUTF(paletteKeys.get(p));
                }

                for (int i = 0; i < 64; i++) {
                    if ((chunkMask & (1L << i)) == 0L) continue;
                    LodChunk c = snapshot[i];
                    long[] spans = c.spans;
                    int[] colors = c.spanColors;
                    int totalSpans = 0;
                    for (int col = 0; col < 256; col++) {
                        totalSpans += Math.min(255, c.colStart[col + 1] - c.colStart[col]);
                    }

                    out.writeInt(totalSpans);
                    for (int col = 0; col < 256; col++) {
                        int start = c.colStart[col];
                        int end = c.colStart[col + 1];
                        int count = Math.min(255, end - start);
                        out.writeByte(count);

                        for (int k = 0; k < count; k++) {
                            long sp = spans[start + k];
                            int rgb = colors[start + k];
                            int bId = LodChunk.getBlockId(sp);
                            int palIdx = (bId > 0 && bId < blockIdToPal.length) ? blockIdToPal[bId] : 0;
                            out.writeShort(palIdx);
                            out.writeByte(LodChunk.getMeta(sp));
                            out.writeByte(LodChunk.getMinY(sp));
                            out.writeByte(LodChunk.getMaxY(sp));
                            int lightByte = ((LodChunk.getSkyLight(sp) & 0xF) << 4) | (LodChunk.getBlockLight(sp) & 0xF);
                            out.writeByte(lightByte);
                            int flagsAndType = (LodChunk.getFlags(sp) & 0x3) | ((LodChunk.getRenderType(sp) & 0x3) << 2);
                            out.writeByte(flagsAndType);
                            out.writeByte((rgb >> 16) & 0xFF);
                            out.writeByte((rgb >> 8) & 0xFF);
                            out.writeByte(rgb & 0xFF);
                        }
                    }
                }
                out.flush();
            }

            try {
                Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            LOGGER.error("Failed to save LOD region " + region.rx + ", " + region.rz, t);
            if (tempFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
            }
        } finally {
            for (int u = 0; u < usedCount; u++) {
                blockIdToPal[usedBlockIds[u]] = 0;
            }
            for (int i = 0; i < 64; i++) {
                scratch.snapshot[i] = null;
            }
        }
    }
}
