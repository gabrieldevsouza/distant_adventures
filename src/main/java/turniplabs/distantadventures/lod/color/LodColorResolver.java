package turniplabs.distantadventures.lod.color;

import net.minecraft.client.Minecraft;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.block.model.BlockModelStandard;
import net.minecraft.client.render.block.model.generic.BlockModelGeneric;
import net.minecraft.client.render.colorizer.Colorizers;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.helper.Side;
import net.minecraft.core.world.World;
import net.minecraft.core.world.biome.Biome;
import net.minecraft.core.world.biome.BiomeTags;
import net.minecraft.core.world.biome.Biomes;
import net.minecraft.core.world.noise.ImprovedPerlinNoise;
import net.minecraft.core.world.type.tag.WorldTypeTags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.useless.dragonfly.models.block.StaticBlockModel;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.texture.BlockTextureRegistry;

import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves accurate, texture-pack-aware, seasonal, and metadata-aware block and biome colors
 * for all Distant Adventures LOD layers.
 *
 * <h3>Responsibilities</h3>
 * <ul>
 *   <li>Samples live average top/side RGB colors directly from {@code TextureRegistry.worldAtlas.colorImage}
 *       for every registered BTA block and lazily caches painted/colored metadata variants, automatically
 *       refreshing whenever {@code TextureRegistry.reloadGeneration} increments on resource pack swaps.</li>
 *   <li>Evaluates exact BTA seasonal &amp; biome colormaps ({@code Colorizers.grass},
 *       {@code Colorizers.foliage}, {@code Colorizers.water}) for grass, leaves, and water—including
 *       pure biome grass lookups immune to lakes or player structures for Layer 3 horizons.</li>
 *   <li>Classifies distant ocean surfaces via {@link #getOceanSurfaceKindAt} into Normal Water,
 *       Frozen Ocean Ice, or Glacier Voronoi Snow-Floe Ocean for {@link turniplabs.distantadventures.lod.stylized.FlatOceanLodRenderer}.</li>
 * </ul>
 */
public class LodColorResolver {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final LodColorResolver INSTANCE = new LodColorResolver();

    public static LodColorResolver getInstance() {
        return INSTANCE;
    }

    private final int[] baseBlockColors = new int[16384];
    private final int[] sideBlockColors = new int[16384];
    // 0 = unknown, 1 = default (no dynamic tint), 2 = custom BlockColor dispatcher
    private final byte[] customColorState = new byte[16384];
    private volatile BlockColor cachedDefaultBlockColor = null;
    // Lazy cache for metadata-specific average colors (e.g. colored wool, painted planks/bricks/glass)
    private final Map<Integer, Integer> metaColorCache = new ConcurrentHashMap<>();
    private volatile boolean initialized = false;
    private int lastReloadGen = -1;

    private static final ThreadLocal<double[]> TMP_SINGLE_DOUBLE = ThreadLocal.withInitial(() -> new double[1]);
    private static volatile World lastRetroCheckWorld = null;
    private static volatile boolean lastRetroCheckResult = false;

    // Curated realistic fallback colors matching Minecraft & BTA
    public static final int COLOR_GRASS = 0x365A22;
    public static final int COLOR_WATER = 0x0E355F;
    public static final int COLOR_DIRT = 0x5D432B;
    public static final int COLOR_DIRT_SIDE = 0x5D432B;
    public static final int COLOR_STONE = 0x626262;
    public static final int COLOR_BASALT = 0x323338;
    public static final int COLOR_LIMESTONE = 0xA69E89;
    public static final int COLOR_GRANITE = 0x986B5E;
    public static final int COLOR_SLATE = 0x434B54;
    public static final int COLOR_MARBLE = 0xD6D6D6;
    public static final int COLOR_SAND = 0xBCAE86;
    public static final int COLOR_WOOD = 0x4E3D25;
    public static final int COLOR_GRAVEL = 0x767372;
    public static final int COLOR_SNOW = 0xEFFBFB;
    public static final int COLOR_ICE = 0x7DACFF; // Exact BTA ice.png average RGB (126, 173, 255)
    public static final int COLOR_CLAY = 0x8A8E98;
    public static final int COLOR_BEDROCK = 0x1E1E1E;

    private static final ImprovedPerlinNoise GRASS_PERLIN = new ImprovedPerlinNoise(new java.util.Random(0L));

    public static final int COLOR_PINE = 0x1E3825;
    public static final int COLOR_PINE_LOG = 0x281D14;
    public static final int COLOR_OAK_LEAVES = 0x27481E;
    public static final int COLOR_BIRCH = 0x384A25;
    public static final int COLOR_BIRCH_LOG = 0xD0D0CE;
    public static final int COLOR_CHERRY = 0xD47E9E;
    public static final int COLOR_CHERRY_FLOWERING = 0xDF8BA9;
    public static final int COLOR_CHERRY_LOG = 0x3A241C;
    public static final int COLOR_PALM = 0x485E1C;
    public static final int COLOR_PALM_LOG = 0x5A4A32;
    public static final int COLOR_EUCALYPTUS = 0x3A4D1E;
    public static final int COLOR_EUCALYPTUS_LOG = 0x8C7F6E;
    public static final int COLOR_CACAO = 0x224E0E;
    public static final int COLOR_THORN = 0x424620;
    public static final int COLOR_THORN_LOG = 0x5B5141;
    public static final int COLOR_MOSSY_LOG = 0x474B2D;
    public static final int COLOR_SHRUB = 0x364823;
    public static final int COLOR_LEAVES = 0x27481E;
    public static final int COLOR_RETRO_LEAVES = 0x2F7E1E;

    public static final float GRASS_TEXTURE_FACTOR = 0.5735f;

    private LodColorResolver() {
        Arrays.fill(baseBlockColors, -1);
        Arrays.fill(sideBlockColors, -1);
    }

    public synchronized void updatePalette() {
        try {
            int curGen = TextureRegistry.reloadGeneration;
            if (initialized && curGen == lastReloadGen) {
                return;
            }
            metaColorCache.clear();
            Arrays.fill(customColorState, (byte) 0);
            cachedDefaultBlockColor = null;

            BufferedImage atlasImg = (TextureRegistry.worldAtlas != null) ? TextureRegistry.worldAtlas.colorImage : null;
            BlockModelDispatcher modelDispatcher = BlockModelDispatcher.getInstance();

            int limit = Math.min(Blocks.blocksList.length, baseBlockColors.length);
            for (int id = 0; id < limit; id++) {
                Block<?> block = Blocks.blocksList[id];
                if (block == null) {
                    baseBlockColors[id] = -1;
                    sideBlockColors[id] = -1;
                    continue;
                }

                int avgTop = -1;
                int avgSide = -1;
                if (atlasImg != null && modelDispatcher != null) {
                    try {
                        IconCoordinate iconTop = resolveBlockIcon(modelDispatcher, block, Side.TOP, 0);
                        IconCoordinate iconSide = resolveBlockIcon(modelDispatcher, block, Side.NORTH, 0);

                        if (iconTop != null && iconTop.parentAtlas == TextureRegistry.worldAtlas) {
                            avgTop = sampleIconAverageColor(atlasImg, iconTop);
                        }
                        if (iconSide != null && iconSide.parentAtlas == TextureRegistry.worldAtlas) {
                            avgSide = sampleIconAverageColor(atlasImg, iconSide);
                        }
                    } catch (Throwable ignored) {}
                }

                if (avgTop <= 0) {
                    avgTop = getFallbackBlockColor(block);
                }
                if (avgSide <= 0) {
                    avgSide = getFallbackSideBlockColor(block, avgTop);
                }

                baseBlockColors[id] = avgTop;
                sideBlockColors[id] = avgSide;
            }

            lastReloadGen = curGen;
            initialized = true;
            LOGGER.info("Distant Adventures: Updated lean LOD block color palette from active atlas (generation {})", curGen);
        } catch (Throwable t) {
            LOGGER.warn("Failed to sample block colors from texture atlas, using fallback palette", t);
        }
    }

    private static IconCoordinate resolveBlockIcon(BlockModelDispatcher dispatcher, Block<?> block, Side side, int meta) {
        if (BlockTextureRegistry.isGrassBlock(block)) {
            String key = (side == Side.TOP) ? "minecraft:block/grass/top" : "minecraft:block/grass/side";
            if (TextureRegistry.hasTexture(key)) {
                return TextureRegistry.getTexture(key);
            }
        }
        BlockModel<?> model = dispatcher.getDispatch(block);
        if (model == null) return null;

        IconCoordinate icon = null;
        if (model instanceof BlockModelStandard) {
            icon = ((BlockModelStandard<?>) model).getBlockTextureFromSideAndMetadata(side, meta);
        } else if (model instanceof BlockModelGeneric) {
            BlockModelGeneric<?> generic = (BlockModelGeneric<?>) model;
            StaticBlockModel sm = null;
            try {
                sm = generic.getModelFromData(meta);
            } catch (Throwable ignored) {}
            if (sm == null) sm = generic.staticModel;
            if (sm != null) {
                icon = sm.getParticle(side);
            }
        }
        if (icon == null) {
            icon = model.getParticleTexture(side, meta);
        }
        return icon;
    }

    private static int sampleIconAverageColor(BufferedImage img, IconCoordinate icon) {
        int u0 = icon.iconX;
        int v0 = icon.iconY;
        int w = icon.width;
        int h = icon.height;
        if (w <= 0 || h <= 0 || u0 < 0 || v0 < 0 || u0 + w > img.getWidth() || v0 + h > img.getHeight()) {
            return -1;
        }

        long sumR = 0, sumG = 0, sumB = 0, count = 0;
        int stepX = Math.max(1, w / 4);
        int stepY = Math.max(1, h / 4);
        for (int py = v0; py < v0 + h; py += stepY) {
            for (int px = u0; px < u0 + w; px += stepX) {
                int argb = img.getRGB(px, py);
                int a = (argb >>> 24) & 0xFF;
                if (a < 32) continue; // Ignore transparent cutouts when averaging
                sumR += (argb >> 16) & 0xFF;
                sumG += (argb >> 8) & 0xFF;
                sumB += argb & 0xFF;
                count++;
            }
        }
        if (count == 0) return -1;
        int r = (int) (sumR / count);
        int g = (int) (sumG / count);
        int b = (int) (sumB / count);
        return (r << 16) | (g << 8) | b;
    }

    public int getMetaAtlasColor(Block<?> block, int meta) {
        if (block == null) return COLOR_STONE;
        int blockId = block.id();
        if (!initialized) updatePalette();
        if (meta == 0 && blockId >= 0 && blockId < baseBlockColors.length && baseBlockColors[blockId] > 0) {
            return baseBlockColors[blockId];
        }
        int cacheKey = ((blockId & 0x3FFF) << 8) | (meta & 0xFF);
        Integer cached = metaColorCache.get(cacheKey);
        if (cached != null) return cached;

        int resolved = -1;
        try {
            BufferedImage atlasImg = (TextureRegistry.worldAtlas != null) ? TextureRegistry.worldAtlas.colorImage : null;
            BlockModelDispatcher dispatcher = BlockModelDispatcher.getInstance();
            if (atlasImg != null && dispatcher != null) {
                IconCoordinate icon = resolveBlockIcon(dispatcher, block, Side.TOP, meta);
                if (icon == null) icon = resolveBlockIcon(dispatcher, block, Side.NORTH, meta);
                if (icon != null && icon.parentAtlas == TextureRegistry.worldAtlas) {
                    resolved = sampleIconAverageColor(atlasImg, icon);
                }
            }
        } catch (Throwable ignored) {}

        if (resolved <= 0) {
            resolved = (blockId >= 0 && blockId < baseBlockColors.length && baseBlockColors[blockId] > 0)
                    ? baseBlockColors[blockId]
                    : getFallbackBlockColor(block);
        }
        metaColorCache.put(cacheKey, resolved);
        return resolved;
    }

    public int getSideBlockColor(short blockId, int topFallback) {
        if (blockId > 0 && blockId < Blocks.blocksList.length) {
            if (!initialized) updatePalette();
            if (blockId < sideBlockColors.length && sideBlockColors[blockId] > 0) {
                return sideBlockColors[blockId];
            }
            Block<?> b = Blocks.blocksList[blockId];
            if (b != null) {
                int props = BlockTextureRegistry.getBlockProps(blockId);
                if ((props & BlockTextureRegistry.PROP_GRASS) != 0) {
                    return COLOR_DIRT;
                }
                if ((props & BlockTextureRegistry.PROP_IS_LOG) != 0) {
                    return getTreeLogColor(b.getKey());
                }
            }
        }
        return topFallback;
    }

    public int getBlockColor(int blockId) {
        if (blockId <= 0 || blockId >= Blocks.blocksList.length) return COLOR_STONE;
        Block<?> b = Blocks.blocksList[blockId];
        if (b == null) return COLOR_STONE;
        if (!initialized || blockId >= baseBlockColors.length || baseBlockColors[blockId] <= 0) {
            updatePalette();
        }
        int col = (blockId < baseBlockColors.length) ? baseBlockColors[blockId] : -1;
        return (col > 0) ? col : getFallbackBlockColor(b);
    }

    public int getBlockColor(Block<?> block, World world, int worldX, int y, int worldZ, int meta) {
        World targetWorld = (world != null) ? world : (Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().currentWorld : null);
        double temp = 0.5;
        double hum = 0.5;
        if (targetWorld != null && targetWorld.getBiomeProvider() != null) {
            try {
                temp = targetWorld.getBiomeProvider().getTemperature(worldX, worldZ);
                hum = targetWorld.getBiomeProvider().getHumidity(worldX, worldZ);
            } catch (Throwable ignored) {}
        }
        return getBlockColor(block, targetWorld, worldX, y, worldZ, meta, temp, hum);
    }

    public int getBlockColor(Block<?> block, World world, int worldX, int y, int worldZ, int meta, double temp, double hum) {
        if (block == null) return COLOR_DIRT;
        int blockId = block.id();

        if (!initialized) {
            updatePalette();
        }

        int props = BlockTextureRegistry.getBlockProps(block);

        if ((props & BlockTextureRegistry.PROP_SNOW) != 0) {
            return (blockId < baseBlockColors.length && baseBlockColors[blockId] > 0) ? baseBlockColors[blockId] : COLOR_SNOW;
        }
        if ((props & BlockTextureRegistry.PROP_ICE) != 0) {
            return (blockId < baseBlockColors.length && baseBlockColors[blockId] > 0) ? baseBlockColors[blockId] : COLOR_ICE;
        }
        if ((props & BlockTextureRegistry.PROP_WATER) != 0) {
            return getWaterTintColor(world, worldX, worldZ);
        }
        if ((props & BlockTextureRegistry.PROP_LEAVES) != 0) {
            // Use already-sampled (temp, hum) and precomputed species ID (zero biome queries, zero String ops!)
            int species = (props >>> BlockTextureRegistry.SHIFT_FOLIAGE_SPECIES) & 0xF;
            return getTreeFoliageColorBySpecies(species, temp, hum);
        }
        if ((props & (BlockTextureRegistry.PROP_GRASS | BlockTextureRegistry.PROP_TALLGRASS_OR_FERN)) != 0) {
            return getGrassColor(world, worldX, y, worldZ, temp, hum);
        }

        // Fast path for plain non-metadata blocks (stone, dirt, sand, gravel, basalt, granite, logs, etc.)
        int atlasCol = (meta == 0 && blockId >= 0 && blockId < baseBlockColors.length && baseBlockColors[blockId] > 0)
                ? baseBlockColors[blockId]
                : getMetaAtlasColor(block, meta);

        // Skip BlockColorDispatcher entirely for blocks using default white tint (99% of solid blocks!)
        if (blockId >= 0 && blockId < customColorState.length) {
            byte state = customColorState[blockId];
            if (state == 1) {
                return atlasCol;
            }
            if (state == 0) {
                try {
                    BlockColorDispatcher dispInstance = BlockColorDispatcher.getInstance();
                    BlockColor def = cachedDefaultBlockColor;
                    if (def == null && dispInstance != null && Blocks.STONE != null) {
                        def = dispInstance.getDispatch(Blocks.STONE);
                        cachedDefaultBlockColor = def;
                    }
                    BlockColor bc = (dispInstance != null) ? dispInstance.getDispatch(block) : null;
                    if (bc == null || bc == def) {
                        customColorState[blockId] = 1;
                        return atlasCol;
                    }
                    customColorState[blockId] = 2;
                } catch (Throwable ignored) {
                    customColorState[blockId] = 1;
                    return atlasCol;
                }
            }
        }

        // Apply BTA BlockColorDispatcher tint only for blocks with a genuine custom BlockColor
        try {
            BlockColor dispatcher = BlockColorDispatcher.getInstance().getDispatch(block);
            if (dispatcher != null) {
                int dispCol = -1;
                World targetWorld = (world != null) ? world : (Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().currentWorld : null);
                if (targetWorld != null) {
                    dispCol = dispatcher.getWorldColor(targetWorld, worldX, y, worldZ, meta);
                }
                if (dispCol == -1 || dispCol == 0 || dispCol == 0xFFFFFF) {
                    dispCol = dispatcher.getFallbackColor(blockId, meta);
                }
                if (dispCol != -1 && dispCol != 0 && dispCol != 0xFFFFFF) {
                    return dispCol;
                }
            }
        } catch (Throwable ignored) {}

        return atlasCol;
    }

    public static int applyGrassTextureFactor(int colormapColor, float factor) {
        int r = (int) (((colormapColor >> 16) & 0xFF) * factor);
        int g = (int) (((colormapColor >> 8) & 0xFF) * factor);
        int b = (int) ((colormapColor & 0xFF) * factor);
        return (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    public int getGrassColor(World world, int worldX, int y, int worldZ, double baseTemp, double baseHum) {
        long l = (long) worldX * 3129871L + (long) worldZ * 6129781L + (long) y;
        l = l * l * 42317861L + l * 11L;
        int xi = (int) ((long) worldX + (l >> 14 & 31L));
        int yi = (int) ((long) y + (l >> 19 & 31L));
        int zi = (int) ((long) worldZ + (l >> 24 & 31L));
        float varTemp = (float) GRASS_PERLIN.getValue((double) xi / 32.0, (double) yi / 32.0, (double) worldZ / 32.0) / 2.5f;
        float varHum = (float) GRASS_PERLIN.getValue((double) worldX / 32.0, (double) yi / 32.0, (double) zi / 32.0) / 2.5f;
        double temp = baseTemp + varTemp;
        double hum = baseHum + varHum;

        if (Colorizers.grass != null && Colorizers.grass.isEnabled()) {
            try {
                int tint = Colorizers.grass.getColor(temp, hum);
                if (tint != -1 && tint != 0 && tint != 0xFFFFFF) {
                    return applyGrassTextureFactor(tint, GRASS_TEXTURE_FACTOR);
                }
            } catch (Throwable ignored) {}
        }
        return COLOR_GRASS;
    }

    private static int applyFoliageTextureFactor(int colormapColor, float factor) {
        int r = (int) (((colormapColor >> 16) & 0xFF) * factor);
        int g = (int) (((colormapColor >> 8) & 0xFF) * factor);
        int b = (int) ((colormapColor & 0xFF) * factor);
        return (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    public int getTreeFoliageColor(String key, World world, int worldX, int worldZ) {
        World targetWorld = (world != null) ? world : (Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().currentWorld : null);
        double temp = 0.5, hum = 0.5;
        if (targetWorld != null && targetWorld.getBiomeProvider() != null) {
            try {
                temp = targetWorld.getBiomeProvider().getTemperature(worldX, worldZ);
                hum = targetWorld.getBiomeProvider().getHumidity(worldX, worldZ);
            } catch (Throwable ignored) {}
        }
        return getTreeFoliageColor(key, temp, hum);
    }

    public int getTreeFoliageColorBySpecies(int species, double temp, double hum) {
        switch (species) {
            case BlockTextureRegistry.FOLIAGE_PINE:
                if (Colorizers.pine != null && Colorizers.pine.isEnabled()) {
                    int c = Colorizers.pine.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.45f);
                }
                return COLOR_PINE;
            case BlockTextureRegistry.FOLIAGE_CHERRY:
                if (Colorizers.cherry != null && Colorizers.cherry.isEnabled()) {
                    int c = Colorizers.cherry.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.55f);
                }
                return COLOR_CHERRY;
            case BlockTextureRegistry.FOLIAGE_CHERRY_FLOWERING:
                if (Colorizers.cherry != null && Colorizers.cherry.isEnabled()) {
                    int c = Colorizers.cherry.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.62f);
                }
                return COLOR_CHERRY_FLOWERING;
            case BlockTextureRegistry.FOLIAGE_BIRCH:
                if (Colorizers.birch != null && Colorizers.birch.isEnabled()) {
                    int c = Colorizers.birch.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.44f);
                }
                return COLOR_BIRCH;
            case BlockTextureRegistry.FOLIAGE_PALM:
                if (Colorizers.palm != null && Colorizers.palm.isEnabled()) {
                    int c = Colorizers.palm.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.45f);
                }
                return COLOR_PALM;
            case BlockTextureRegistry.FOLIAGE_EUCALYPTUS:
                if (Colorizers.eucalyptus != null && Colorizers.eucalyptus.isEnabled()) {
                    int c = Colorizers.eucalyptus.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.42f);
                }
                return COLOR_EUCALYPTUS;
            case BlockTextureRegistry.FOLIAGE_CACAO:
                if (Colorizers.cacao != null && Colorizers.cacao.isEnabled()) {
                    int c = Colorizers.cacao.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.45f);
                }
                return COLOR_CACAO;
            case BlockTextureRegistry.FOLIAGE_THORN:
                if (Colorizers.thorn != null && Colorizers.thorn.isEnabled()) {
                    int c = Colorizers.thorn.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.44f);
                }
                return COLOR_THORN;
            case BlockTextureRegistry.FOLIAGE_SHRUB:
                if (Colorizers.shrub != null && Colorizers.shrub.isEnabled()) {
                    int c = Colorizers.shrub.getColor(temp, hum);
                    if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.44f);
                }
                return COLOR_SHRUB;
            case BlockTextureRegistry.FOLIAGE_RETRO:
                return COLOR_RETRO_LEAVES;
            default:
                if (Colorizers.oak != null && Colorizers.oak.isEnabled()) {
                    try {
                        int tint = Colorizers.oak.getColor(temp, hum);
                        if (tint != -1 && tint != 0xFFFFFF) {
                            return applyFoliageTextureFactor(tint, 0.44f);
                        }
                    } catch (Throwable ignored) {}
                }
                return COLOR_OAK_LEAVES;
        }
    }

    public int getTreeFoliageColor(String key, double temp, double hum) {
        String k = (key != null) ? key.toLowerCase() : "";

        if (k.contains("pine") || k.contains("spruce") || k.contains("taiga") || k.contains("boreal")) {
            if (Colorizers.pine != null && Colorizers.pine.isEnabled()) {
                int c = Colorizers.pine.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.45f);
            }
            return COLOR_PINE;
        }

        if (k.contains("cherry")) {
            float factor = k.contains("flowering") ? 0.62f : 0.55f;
            if (Colorizers.cherry != null && Colorizers.cherry.isEnabled()) {
                int c = Colorizers.cherry.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, factor);
            }
            return k.contains("flowering") ? COLOR_CHERRY_FLOWERING : COLOR_CHERRY;
        } else if (k.contains("birch")) {
            if (Colorizers.birch != null && Colorizers.birch.isEnabled()) {
                int c = Colorizers.birch.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.44f);
            }
            return COLOR_BIRCH;
        } else if (k.contains("palm")) {
            if (Colorizers.palm != null && Colorizers.palm.isEnabled()) {
                int c = Colorizers.palm.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.45f);
            }
            return COLOR_PALM;
        } else if (k.contains("eucalyptus")) {
            if (Colorizers.eucalyptus != null && Colorizers.eucalyptus.isEnabled()) {
                int c = Colorizers.eucalyptus.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.42f);
            }
            return COLOR_EUCALYPTUS;
        } else if (k.contains("cacao")) {
            if (Colorizers.cacao != null && Colorizers.cacao.isEnabled()) {
                int c = Colorizers.cacao.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.45f);
            }
            return COLOR_CACAO;
        } else if (k.contains("thorn")) {
            if (Colorizers.thorn != null && Colorizers.thorn.isEnabled()) {
                int c = Colorizers.thorn.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.44f);
            }
            return COLOR_THORN;
        } else if (k.contains("shrub")) {
            if (Colorizers.shrub != null && Colorizers.shrub.isEnabled()) {
                int c = Colorizers.shrub.getColor(temp, hum);
                if (c != -1 && c != 0xFFFFFF) return applyFoliageTextureFactor(c, 0.44f);
            }
            return COLOR_SHRUB;
        } else if (k.contains("retro")) {
            return COLOR_RETRO_LEAVES;
        }

        if (Colorizers.oak != null && Colorizers.oak.isEnabled()) {
            try {
                int tint = Colorizers.oak.getColor(temp, hum);
                if (tint != -1 && tint != 0xFFFFFF) {
                    return applyFoliageTextureFactor(tint, 0.44f);
                }
            } catch (Throwable ignored) {}
        }
        return COLOR_OAK_LEAVES;
    }

    public int getTreeLogColor(String key) {
        String k = (key != null) ? key.toLowerCase() : "";
        if (k.contains("pine") || k.contains("spruce") || k.contains("taiga") || k.contains("boreal")) {
            return COLOR_PINE_LOG;
        }
        if (k.contains("birch")) return COLOR_BIRCH_LOG;
        if (k.contains("cherry")) return COLOR_CHERRY_LOG;
        if (k.contains("eucalyptus")) return COLOR_EUCALYPTUS_LOG;
        if (k.contains("palm")) return COLOR_PALM_LOG;
        if (k.contains("thorn")) return COLOR_THORN_LOG;
        if (k.contains("mossy")) return COLOR_MOSSY_LOG;
        return COLOR_WOOD;
    }

    /** Classic BTA non-biome-water blue (matches DynamicTextureWaterStill average RGB=(40, 66, 255)). */
    public static final int COLOR_WATER_CLASSIC = 0x2842FF;

    /**
     * Exact BTA check (matching BlockColorWater & DynamicTextureWaterStill):
     * Returns true when GameSettings.BIOME_WATER is enabled and the world is NOT a Retro world type.
     */
    public static boolean isBiomeWaterEnabled(World world) {
        try {
            if (GameSettings.BIOME_WATER != null && !Boolean.TRUE.equals(GameSettings.BIOME_WATER.value)) {
                return false;
            }
            World targetWorld = (world != null) ? world : (Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().currentWorld : null);
            if (targetWorld != null) {
                if (targetWorld == lastRetroCheckWorld) {
                    return !lastRetroCheckResult;
                }
                boolean isRetro = targetWorld.getWorldType() != null
                        && targetWorld.getWorldType().hasTag(WorldTypeTags.RETRO);
                lastRetroCheckWorld = targetWorld;
                lastRetroCheckResult = isRetro;
                return !isRetro;
            }
        } catch (Throwable ignored) {}
        return true;
    }

    public int getWaterTintColor(World world, int worldX, int worldZ) {
        World targetWorld = (world != null) ? world : (Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().currentWorld : null);
        if (!isBiomeWaterEnabled(targetWorld)) {
            return COLOR_WATER_CLASSIC;
        }
        if (targetWorld != null && targetWorld.getBiomeProvider() != null) {
            try {
                double[] tmp = TMP_SINGLE_DOUBLE.get();
                double temp = targetWorld.getBiomeProvider().getTemperatures(tmp, worldX, worldZ, 1, 1)[0];
                double hum = targetWorld.getBiomeProvider().getHumidities(tmp, worldX, worldZ, 1, 1)[0];
                if (Colorizers.water != null && Colorizers.water.isEnabled()) {
                    int tint = Colorizers.water.getColor(temp, hum);
                    if (tint != -1 && tint != 0) {
                        return tint & 0xFFFFFF;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (Colorizers.water != null && Colorizers.water.isEnabled()) {
            try {
                int defTint = Colorizers.water.getDefaultColor(1.0, 0.7);
                if (defTint != -1 && defTint != 0) {
                    return defTint & 0xFFFFFF;
                }
            } catch (Throwable ignored) {}
        }
        return 0x4C8CE6;
    }

    /**
     * Quantized BTA water tint using already-sampled (temp, hum) from the 4x4 chunk biome grid.
     * Rounding channels to multiples of 8 (0xF8 mask) is visually indistinguishable while allowing
     * LodRegion's water greedy-mesher to merge 128x128 oceans into ~20-60 quads instead of 16,384!
     */
    public int getWaterTintColorQuantized(World world, double temp, double hum) {
        World targetWorld = (world != null) ? world : (Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().currentWorld : null);
        if (!isBiomeWaterEnabled(targetWorld)) {
            return COLOR_WATER_CLASSIC;
        }
        int raw = 0x4C8CE6;
        if (Colorizers.water != null && Colorizers.water.isEnabled()) {
            try {
                int tint = Colorizers.water.getColor(temp, hum);
                if (tint != -1 && tint != 0) {
                    raw = tint & 0xFFFFFF;
                }
            } catch (Throwable ignored) {}
        }
        // Round-to-nearest 8-step buckets (zero brightness bias vs vanilla water while merging oceans into giant greedy quads!)
        int r = Math.min(248, (((raw >> 16) & 0xFF) + 4) & 0xF8);
        int g = Math.min(248, (((raw >> 8) & 0xFF) + 4) & 0xF8);
        int b = Math.min(248, ((raw & 0xFF) + 4) & 0xF8);
        return (r << 16) | (g << 8) | b;
    }

    /**
     * Classifies open ocean surface type at (worldX, worldZ) for distant FlatOceanLodRenderer:
     *   0 = open liquid ocean
     *   1 = frozen ice sheet (Taiga/Tundra/Endless Snow)
     *   2 = Glacier Voronoi snow/ice floe ocean (Biomes.OVERWORLD_GLACIER)
     */
    public int getOceanSurfaceKindAt(World world, int worldX, int worldZ) {
        World targetWorld = (world != null) ? world : (Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().currentWorld : null);
        if (targetWorld != null) {
            try {
                if (targetWorld.getBiomeProvider() != null) {
                    Biome b = targetWorld.getBiomeProvider().getBiome(worldX, LodManager.getInstance().seaLevel, worldZ);
                    if (b == Biomes.OVERWORLD_GLACIER) {
                        return 2;
                    }
                    if (b != null && b.hasTag(BiomeTags.HAS_SURFACE_ICE)) {
                        return 1;
                    }
                }
                if (targetWorld.getWorldType() != null && targetWorld.getWorldType().hasTag(WorldTypeTags.ENDLESS_SNOW)) {
                    return 1;
                }
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    /**
     * Checks whether open ocean at (worldX, worldZ) freezes to surface ice (for distant FlatOceanLodRenderer).
     */
    public boolean isFrozenOceanAt(World world, int worldX, int worldZ) {
        return getOceanSurfaceKindAt(world, worldX, worldZ) > 0;
    }

    /**
     * Surface color for distant FlatOceanLodRenderer: returns COLOR_ICE for frozen ocean biomes,
     * otherwise exact BTA water biome color from getWaterTintColor() so distant flat ocean matches
     * translucent voxel LOD oceans seamlessly across every biome and season!
     */
    public int getWaterColor(World world, int worldX, int worldZ) {
        if (isFrozenOceanAt(world, worldX, worldZ)) {
            return COLOR_ICE;
        }
        return getWaterTintColor(world, worldX, worldZ);
    }

    private static int getFallbackBlockColor(Block<?> block) {
        if (block == null) return COLOR_DIRT;
        String key = block.getKey();
        if (key == null) return COLOR_DIRT;
        String k = key.toLowerCase();

        if (k.contains("path")) return 0x9B885A;
        if (k.contains("grass")) return COLOR_GRASS;
        if (k.contains("dirt") || k.contains("mud") || k.contains("farmland")) return COLOR_DIRT;
        if (k.contains("basalt")) return COLOR_BASALT;
        if (k.contains("limestone")) return COLOR_LIMESTONE;
        if (k.contains("granite")) return COLOR_GRANITE;
        if (k.contains("slate")) return COLOR_SLATE;
        if (k.contains("marble")) return COLOR_MARBLE;
        if (k.contains("sandstone")) return 0xD2C59D;
        if (k.contains("stone") || k.contains("cobble")) return COLOR_STONE;
        if (k.contains("sand")) return COLOR_SAND;
        if (k.contains("water") || k.contains("fluid.water")) return COLOR_WATER;
        if (k.contains("ice") || k.contains("permaice")) return COLOR_ICE;
        if (k.contains("snow")) return COLOR_SNOW;
        if (k.contains("gravel")) return COLOR_GRAVEL;
        if (k.contains("clay")) return COLOR_CLAY;
        if (k.contains("cherry")) return COLOR_CHERRY;
        if (k.contains("birch")) return COLOR_BIRCH;
        if (k.contains("pine") || k.contains("spruce")) return COLOR_PINE;
        if (k.contains("palm")) return COLOR_PALM;
        if (k.contains("eucalyptus")) return COLOR_EUCALYPTUS;
        if (k.contains("leaves") || k.contains("leaf")) return COLOR_OAK_LEAVES;
        if (k.contains("log") || k.contains("wood") || k.contains("planks")) return COLOR_WOOD;
        if (k.contains("bedrock")) return COLOR_BEDROCK;

        return COLOR_DIRT;
    }

    private static int getFallbackSideBlockColor(Block<?> block, int topFallback) {
        if (block == null) return COLOR_DIRT_SIDE;
        String key = block.getKey();
        if (key == null) return COLOR_DIRT_SIDE;
        String k = key.toLowerCase();

        if (k.contains("grass")) return COLOR_DIRT_SIDE;
        if (k.contains("path")) return 0x7A5B35;
        if (k.contains("log") || k.contains("wood")) return COLOR_WOOD;
        return topFallback;
    }
}
