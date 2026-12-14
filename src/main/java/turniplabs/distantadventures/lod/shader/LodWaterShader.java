package turniplabs.distantadventures.lod.shader;

import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.block.model.BlockModelStandard;
import net.minecraft.client.render.shader.Shader;
import net.minecraft.client.render.shader.ShaderProvider;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.render.uniform.UniformBlock;
import net.minecraft.client.render.uniform.UniformBlockManager;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.helper.Side;
import org.lwjgl.opengl.GL41;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated OpenGL 4.1 Core Profile shader for distant Flat Ocean LODs, Glacier Voronoi snow floes,
 * and the pre-sky opaque vertical Ocean Transition Wall.
 *
 * <h3>Rendering Modes</h3>
 * <ul>
 *   <li><b>Horizontal Ocean Plane ({@code abs(vNormal.y) >= 0.5}):</b> Discards inside
 *       {@code uInnerRadius}, smoothly alpha-ramps across {@code [uInnerRadius .. uOuterRadius]}
 *       to blend over vanilla ocean chunks, and fades softly at {@code uMaxRadius}.</li>
 *   <li><b>Pre-Sky Vertical Transition Wall ({@code abs(vNormal.y) < 0.5}):</b> Renders at 100%
 *       opacity from sea level down to bedrock before {@code RenderGlobal.renderSky} so celestial
 *       bodies and sky voids never bleed beneath the waterline.</li>
 *   <li><b>Glacier Voronoi Ice Floes ({@code evalGlacierSnowFloe}):</b> Evaluates procedural
 *       16-block Voronoi polygons in glacier ocean zones, rendering live texture-pack snow plates
 *       over textured frozen ocean ice all the way to the 256-chunk horizon.</li>
 *   <li><b>Distant Horizons Parity:</b> Inspired by Distant Horizons' calm distant water approach,
 *       samples live texture-pack still water and ice atlas textures within 32 chunks (scaled by
 *       {@code uZoomMagnification}) with no synthetic wave ripples, fading cleanly into calm ocean
 *       with coherent 3D eye-space fog ({@code 0.0 -> 1.0}).</li>
 * </ul>
 */
public class LodWaterShader extends Shader {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static LodWaterShader INSTANCE = null;

    private float[] cachedWaterBounds = null;
    private float[] cachedIceBounds = null;
    private float[] cachedSnowBounds = null;
    private int lastAtlasGen = -1;

    private static final String VSH_SOURCE =
            "#version 410 core\n" +
            "layout (location = 0) in vec3 aPos;\n" +
            "layout (location = 1) in vec4 aColor;\n" +
            "layout (location = 2) in vec4 aNormal;\n" +
            "\n" +
            "out vec4 Color;\n" +
            "out float vDist;\n" +
            "out vec3 vEyePos;\n" +
            "out vec3 vWorldPos;\n" +
            "out vec3 vNormal;\n" +
            "out float vIsIce;\n" +
            "\n" +
            "uniform mat4 model;\n" +
            "uniform vec2 uPlayerPos;\n" +
            "layout (std140) uniform Matrices {\n" +
            "    mat4 projection;\n" +
            "    mat4 projectionInv;\n" +
            "    mat4 view;\n" +
            "    mat4 viewInv;\n" +
            "} matrices;\n" +
            "\n" +
            "void main() {\n" +
            "    vec4 worldPos = model * vec4(aPos, 1.0);\n" +
            "    gl_Position = matrices.projection * matrices.view * worldPos;\n" +
            "    Color = aColor;\n" +
            "    vDist = length(worldPos.xz);\n" +
            "    vEyePos = worldPos.xyz;\n" +
            "    vWorldPos = aPos;\n" +
            "    vNormal = aNormal.xyz;\n" +
            "    vIsIce = aNormal.w;\n" +
            "}\n";

    private static final String FSH_SOURCE =
            "#version 410 core\n" +
            "out vec4 FragColor;\n" +
            "\n" +
            "in vec4 Color;\n" +
            "in float vDist;\n" +
            "in vec3 vEyePos;\n" +
            "in vec3 vWorldPos;\n" +
            "in vec3 vNormal;\n" +
            "in float vIsIce;\n" +
            "\n" +
            "uniform sampler2D uTerrainTexture;\n" +
            "uniform vec4 uWaterTexBounds;\n" +
            "uniform vec4 uIceTexBounds;\n" +
            "uniform vec4 uSnowTexBounds;\n" +
            "\n" +
            "uniform float uInnerRadius;\n" +
            "uniform float uOuterRadius;\n" +
            "uniform float uMaxRadius;\n" +
            "uniform float uSeaLevel;\n" +
            "uniform vec4 uColor;\n" +
            "uniform float uTime;\n" +
            "uniform float uZoomMagnification;\n" +
            "uniform int uBiomeWaterEnabled;\n" +
            "\n" +
            "layout (std140) uniform FogState {\n" +
            "    vec4 color;\n" +
            "    int mode;\n" +
            "    float start;\n" +
            "    float end;\n" +
            "    float density;\n" +
            "} fogState;\n" +
            "\n" +
            "vec2 hash22(vec2 p) {\n" +
            "    p = vec2(dot(p, vec2(127.1, 311.7)), dot(p, vec2(269.5, 183.3)));\n" +
            "    return fract(sin(p) * 43758.5453123);\n" +
            "}\n" +
            "\n" +
            "float hash21(vec2 p) {\n" +
            "    return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453123);\n" +
            "}\n" +
            "\n" +
            "float evalGlacierSnowFloe(vec2 worldXz, float coverage) {\n" +
            "    vec2 g = worldXz * 0.0625;\n" +
            "    vec2 n = floor(g);\n" +
            "    vec2 f = fract(g);\n" +
            "    float d1 = 8.0;\n" +
            "    float d2 = 8.0;\n" +
            "    vec2 bestCell = n;\n" +
            "    for (int j = -1; j <= 1; j++) {\n" +
            "        for (int i = -1; i <= 1; i++) {\n" +
            "            vec2 off = vec2(float(i), float(j));\n" +
            "            vec2 rnd = hash22(n + off);\n" +
            "            vec2 r = off + rnd - f;\n" +
            "            float d = dot(r, r);\n" +
            "            if (d < d1) {\n" +
            "                d2 = d1;\n" +
            "                d1 = d;\n" +
            "                bestCell = n + off;\n" +
            "            } else if (d < d2) {\n" +
            "                d2 = d;\n" +
            "            }\n" +
            "        }\n" +
            "    }\n" +
            "    float cellRnd = hash21(bestCell + vec2(13.7, 29.3));\n" +
            "    if (cellRnd < 0.067) return 0.0;\n" +
            "    float edgeDist = sqrt(d2) - sqrt(d1);\n" +
            "    float crackThresh = mix(0.32, 0.085, coverage);\n" +
            "    return step(crackThresh, edgeDist);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    bool isWall = (abs(vNormal.y) < 0.5);\n" +
            "    if (!isWall && vDist < uInnerRadius) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    if (!isWall && uMaxRadius > 0.0 && vDist > uMaxRadius) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    float alpha = 1.0;\n" +
            "    if (!isWall) {\n" +
            "        alpha = clamp((vDist - uInnerRadius) / max(1.0, uOuterRadius - uInnerRadius), 0.0, 1.0);\n" +
            "        alpha = smoothstep(0.0, 1.0, alpha) * Color.a;\n" +
            "        if (uMaxRadius > 0.0 && vDist > uMaxRadius - 48.0) {\n" +
            "            alpha *= clamp((uMaxRadius - vDist) / 48.0, 0.0, 1.0);\n" +
            "        }\n" +
            "        if (alpha <= 0.005) {\n" +
            "            discard;\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    vec3 baseWater = Color.rgb;\n" +
            "\n" +
            "    // 3D Ocean Prism: Vertical wall at outer transition ring matches deep biome ocean color\n" +
            "    if (isWall) {\n" +
            "        alpha = 1.0;\n" +
            "        float depthT = clamp(vWorldPos.y / max(1.0, uSeaLevel), 0.45, 1.0);\n" +
            "        vec3 deepCol = (uBiomeWaterEnabled != 0) ? (Color.rgb * (0.62 * 0.472)) : (Color.rgb * 0.62);\n" +
            "        baseWater = deepCol * depthT;\n" +
            "    } else {\n" +
            "        // Horizontal water, frozen ice, and Glacier Voronoi snow floes matching Voxel LODs seamlessly\n" +
            "        float zoom = max(1.0, uZoomMagnification);\n" +
            "        float effDist = vDist / zoom;\n" +
            "        bool isGlacier = (vIsIce > 0.72);\n" +
            "        bool isIce = (vIsIce > 0.25);\n" +
            "\n" +
            "        if (isIce) {\n" +
            "            // Exact BTA ice.png alpha (0.624) over dark deep ocean floor (matches frozen ocean & glacier cracks!)\n" +
            "            baseWater = Color.rgb * 0.624;\n" +
            "        } else {\n" +
            "            // Exact BTA water alpha (0.62) * mean luminance (0.472) over dark deep ocean floor\n" +
            "            baseWater = (uBiomeWaterEnabled != 0) ? (Color.rgb * (0.62 * 0.472)) : (Color.rgb * 0.62);\n" +
            "        }\n" +
            "\n" +
            "        // Smooth transition: vanilla texture up to 384 blocks (scaled by zoom), fading cleanly to calm ocean by 512 blocks\n" +
            "        float textureFade = 1.0 - clamp((effDist - 384.0) / 128.0, 0.0, 1.0);\n" +
            "\n" +
            "        if (isGlacier) {\n" +
            "            float glacierCov = clamp((vIsIce - 0.72) / 0.24, 0.0, 1.0);\n" +
            "            float floeMask = evalGlacierSnowFloe(vWorldPos.xz, glacierCov);\n" +
            "            if (floeMask > 0.5) {\n" +
            "                vec3 snowCol = vec3(0.937, 0.984, 0.984);\n" +
            "                if (uSnowTexBounds.z > uSnowTexBounds.x) {\n" +
            "                    vec2 uvSnowScale = uSnowTexBounds.zw - uSnowTexBounds.xy;\n" +
            "                    vec2 snowTile = vWorldPos.xz * 0.25;\n" +
            "                    vec2 atlasSnowUv = uSnowTexBounds.xy + fract(snowTile) * uvSnowScale;\n" +
            "                    vec2 dx = (dFdx(snowTile) * uvSnowScale) / zoom;\n" +
            "                    vec2 dy = (dFdy(snowTile) * uvSnowScale) / zoom;\n" +
            "                    snowCol = textureGrad(uTerrainTexture, atlasSnowUv, dx, dy).rgb;\n" +
            "                }\n" +
            "                baseWater = snowCol;\n" +
            "            } else if (textureFade > 0.0 && uIceTexBounds.z > uIceTexBounds.x) {\n" +
            "                // Active texture-pack Blocks.ICE between glacier snow platforms!\n" +
            "                vec2 uvIceScale = uIceTexBounds.zw - uIceTexBounds.xy;\n" +
            "                vec2 atlasIceUv = uIceTexBounds.xy + fract(vWorldPos.xz) * uvIceScale;\n" +
            "                vec2 dx = (dFdx(vWorldPos.xz) * uvIceScale) / zoom;\n" +
            "                vec2 dy = (dFdy(vWorldPos.xz) * uvIceScale) / zoom;\n" +
            "                vec4 texIce = textureGrad(uTerrainTexture, atlasIceUv, dx, dy);\n" +
            "                baseWater = mix(baseWater, texIce.rgb * texIce.a, textureFade);\n" +
            "            }\n" +
            "        } else if (textureFade > 0.0) {\n" +
            "            if (isIce && uIceTexBounds.z > uIceTexBounds.x) {\n" +
            "                vec2 uvIceScale = uIceTexBounds.zw - uIceTexBounds.xy;\n" +
            "                vec2 atlasIceUv = uIceTexBounds.xy + fract(vWorldPos.xz) * uvIceScale;\n" +
            "                vec2 dx = (dFdx(vWorldPos.xz) * uvIceScale) / zoom;\n" +
            "                vec2 dy = (dFdy(vWorldPos.xz) * uvIceScale) / zoom;\n" +
            "                vec4 texIce = textureGrad(uTerrainTexture, atlasIceUv, dx, dy);\n" +
            "                baseWater = mix(baseWater, texIce.rgb * texIce.a, textureFade);\n" +
            "            } else if (!isIce && uWaterTexBounds.z > uWaterTexBounds.x) {\n" +
            "                vec2 waterUv = vec2(vWorldPos.z, 1.0 - vWorldPos.x);\n" +
            "                vec2 uvWaterScale = uWaterTexBounds.zw - uWaterTexBounds.xy;\n" +
            "                vec2 atlasWaterUv = uWaterTexBounds.xy + fract(waterUv) * uvWaterScale;\n" +
            "                vec2 dx = (dFdx(waterUv) * uvWaterScale) / zoom;\n" +
            "                vec2 dy = (dFdy(waterUv) * uvWaterScale) / zoom;\n" +
            "                vec4 texWater = textureGrad(uTerrainTexture, atlasWaterUv, dx, dy);\n" +
            "                vec3 finalWater = (uBiomeWaterEnabled != 0) ? (texWater.rgb * Color.rgb * texWater.a) : (texWater.rgb * texWater.a);\n" +
            "                baseWater = mix(baseWater, finalWater, textureFade);\n" +
            "            }\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    // Coherent 3D eye-space fog matching vanilla BTA terrain, Voxel LODs, and Multiplane rings (0.0 -> 1.0)\n" +
            "    float fogDist = length(vEyePos);\n" +
            "    float f = 0.0;\n" +
            "    if (fogState.mode == 0) {\n" +
            "        f = 1.0 - clamp(((fogState.end - fogDist) / max(0.001, fogState.end - fogState.start)), 0.0, 1.0);\n" +
            "    } else if (fogState.mode == 1) {\n" +
            "        f = 1.0 - clamp(exp(-fogState.density * fogDist), 0.0, 1.0);\n" +
            "    } else if (fogState.mode == 2) {\n" +
            "        float fd = fogState.density * fogDist;\n" +
            "        f = 1.0 - clamp(exp2(fd * fd * -1.442695), 0.0, 1.0);\n" +
            "    }\n" +
            "\n" +
            "    vec3 finalRgb = mix(baseWater * uColor.rgb, fogState.color.rgb, f);\n" +
            "    FragColor = vec4(finalRgb, alpha * uColor.a);\n" +
            "}\n";

    public void setupTextureBounds() {
        int curGen = TextureRegistry.reloadGeneration;
        if (cachedWaterBounds == null || cachedIceBounds == null || cachedSnowBounds == null || curGen != lastAtlasGen) {
            lastAtlasGen = curGen;
            cachedWaterBounds = null;
            cachedIceBounds = null;
            cachedSnowBounds = null;
            try {
                BlockModelDispatcher modelDispatcher = BlockModelDispatcher.getInstance();
                if (modelDispatcher != null && TextureRegistry.worldAtlas != null) {
                    if (Blocks.FLUID_WATER_STILL != null) {
                        BlockModel<?> waterModel = modelDispatcher.getDispatch(Blocks.FLUID_WATER_STILL);
                        IconCoordinate waterIcon = null;
                        if (waterModel instanceof BlockModelStandard) {
                            waterIcon = ((BlockModelStandard<?>) waterModel).getBlockTextureFromSideAndMetadata(Side.TOP, 0);
                        }
                        if (waterIcon == null && waterModel != null) {
                            waterIcon = waterModel.getParticleTexture(Side.TOP, 0);
                        }
                        if (waterIcon != null) {
                            cachedWaterBounds = new float[]{
                                    (float) waterIcon.getIconUMin(),
                                    (float) waterIcon.getIconVMin(),
                                    (float) waterIcon.getIconUMax(),
                                    (float) waterIcon.getIconVMax()
                            };
                        }
                    }

                    if (Blocks.ICE != null) {
                        BlockModel<?> iceModel = modelDispatcher.getDispatch(Blocks.ICE);
                        IconCoordinate iceIcon = null;
                        if (iceModel instanceof BlockModelStandard) {
                            iceIcon = ((BlockModelStandard<?>) iceModel).getBlockTextureFromSideAndMetadata(Side.TOP, 0);
                        }
                        if (iceIcon == null && iceModel != null) {
                            iceIcon = iceModel.getParticleTexture(Side.TOP, 0);
                        }
                        if (iceIcon != null) {
                            cachedIceBounds = new float[]{
                                    (float) iceIcon.getIconUMin(),
                                    (float) iceIcon.getIconVMin(),
                                    (float) iceIcon.getIconUMax(),
                                    (float) iceIcon.getIconVMax()
                            };
                        }
                    }
                    if (Blocks.BLOCK_SNOW != null) {
                        BlockModel<?> snowModel = modelDispatcher.getDispatch(Blocks.BLOCK_SNOW);
                        IconCoordinate snowIcon = null;
                        if (snowModel instanceof BlockModelStandard) {
                            snowIcon = ((BlockModelStandard<?>) snowModel).getBlockTextureFromSideAndMetadata(Side.TOP, 0);
                        }
                        if (snowIcon == null && snowModel != null) {
                            snowIcon = snowModel.getParticleTexture(Side.TOP, 0);
                        }
                        if (snowIcon != null) {
                            cachedSnowBounds = new float[]{
                                    (float) snowIcon.getIconUMin(),
                                    (float) snowIcon.getIconVMin(),
                                    (float) snowIcon.getIconUMax(),
                                    (float) snowIcon.getIconVMax()
                            };
                        }
                    }
                }
            } catch (Throwable t) {
                LOGGER.debug("Could not resolve water/ice/snow texture bounds: {}", t.getMessage());
            }
        }

        if (cachedWaterBounds != null) {
            uniformVec4f("uWaterTexBounds", cachedWaterBounds[0], cachedWaterBounds[1], cachedWaterBounds[2], cachedWaterBounds[3]);
        } else {
            uniformVec4f("uWaterTexBounds", 0, 0, 0, 0);
        }

        if (cachedIceBounds != null) {
            uniformVec4f("uIceTexBounds", cachedIceBounds[0], cachedIceBounds[1], cachedIceBounds[2], cachedIceBounds[3]);
        } else {
            uniformVec4f("uIceTexBounds", 0, 0, 0, 0);
        }

        if (cachedSnowBounds != null) {
            uniformVec4f("uSnowTexBounds", cachedSnowBounds[0], cachedSnowBounds[1], cachedSnowBounds[2], cachedSnowBounds[3]);
        } else {
            uniformVec4f("uSnowTexBounds", 0, 0, 0, 0);
        }
    }

    public static synchronized LodWaterShader getInstance() {
        if (INSTANCE == null) {
            try {
                LodWaterShader shader = new LodWaterShader();
                ShaderProvider provider = path -> {
                    if (path.endsWith(".vsh")) return VSH_SOURCE;
                    if (path.endsWith(".fsh")) return FSH_SOURCE;
                    return null;
                };
                shader.compile(provider, "lod_water");
                if (shader.isEnabled()) {
                    for (UniformBlock<?> block : UniformBlockManager.nameToBlockMap.values()) {
                        int blockIdx = shader.getUniformBlock(block.name);
                        if (blockIdx != -1) {
                            GL41.glUniformBlockBinding(shader.id(), blockIdx, block.index);
                        }
                    }
                    INSTANCE = shader;
                    LOGGER.info("Distant Adventures: Successfully compiled LodWaterShader with circular overlap radius and vanilla texture support.");
                } else {
                    LOGGER.warn("Distant Adventures: Failed to compile LodWaterShader, falling back to COLOR_WORLD.");
                }
            } catch (Throwable t) {
                LOGGER.error("Distant Adventures: Error creating LodWaterShader", t);
            }
        }
        return INSTANCE;
    }
}
