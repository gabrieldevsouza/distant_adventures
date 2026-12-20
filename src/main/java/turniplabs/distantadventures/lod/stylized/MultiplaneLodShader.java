package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.block.model.BlockModelStandard;
import net.minecraft.client.render.shader.Shader;
import net.minecraft.client.render.shader.ShaderProvider;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.render.uniform.UniformBlock;
import net.minecraft.client.render.uniform.UniformBlockManager;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.helper.Side;
import org.lwjgl.opengl.GL41;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenGL 4.1 Core Profile shader for Multiplane 2D Cutout Horizon Rings.
 *
 * Features:
 * - 100% Texture-Pack Dependent: samples active TextureRegistry.worldAtlas directly via BlockModelDispatcher
 *   for Grass (grayscale top tinted strictly by pure BTA biome grass color), Snow, Sand, Stone, and
 *   Scorched Earth (Blocks.DIRT_SCORCHED for Outback biomes)!
 * - Pixelated Rugged Per-Texel Material Transitions: interpolates per-column material weights (aMatWeights)
 *   along each cutout silhouette and quantizes them on the native 16x16 texel grid with multi-octave rugged
 *   clump noise so grass/snow/sand/stone/scorched borders break up into crisp native pixels (NO single-texture
 *   per-island flattening and NO blurry alpha gradients!).
 * - Automatically refreshes atlas UV bounds whenever TextureRegistry.reloadGeneration changes.
 * - Uses coherent 3D eye-space fog (0.0 -> 1.0) matching vanilla BTA, Voxel LODs, Low-Poly LODs, and Ocean LODs.
 */
public class MultiplaneLodShader extends Shader {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static MultiplaneLodShader INSTANCE = null;

    private float[] cachedGrassBounds = null;
    private float[] cachedSnowBounds = null;
    private float[] cachedSandBounds = null;
    private float[] cachedStoneBounds = null;
    private float[] cachedScorchedBounds = null;
    private int lastAtlasGen = -1;

    private static final String VSH_SOURCE =
            "#version 410 core\n" +
            "layout (location = 0) in vec3 aPos;\n" +
            "layout (location = 1) in vec4 aColor;\n" +       // rgb: pure BTA biome grass tint color (or border black)
            "layout (location = 2) in vec4 aParams;\n" +      // x: u, y: v, z: radius, w: isBorder (1.0 = border, 0.0 = terrain)
            "layout (location = 3) in vec4 aMatWeights;\n" +  // x: snow, y: sand, z: stone, w: scorched (grass = 1 - sum)
            "\n" +
            "layout (location = 4) in vec2 aReliefLighting;\n" +
            "out vec4 Color;\n" +
            "out float vReliefLight;\n" +
            "out vec2 UV;\n" +
            "out float vDist;\n" +
            "flat out int vIsBorder;\n" +
            "out vec4 vMatWeights;\n" +
            "out vec2 vBlockCoord;\n" +
            "out vec3 vEyePos;\n" +
            "out float vWorldY;\n" +
            "\n" +
            "uniform int uTerrainShading;\n" +
            "uniform int uTerrainAo;\n" +
            "uniform mat4 model;\n" +
            "uniform float uInnerFadeDist;\n" +
            "uniform float uOuterFadeDist;\n" +
            "uniform float uMaxHorizonDist;\n" +
            "uniform int uCarouselEnabled;\n" +
            "uniform float uHeightBoostAmount;\n" +
            "uniform vec2 uPlayerDelta;\n" +
            "uniform float uSeaLevel;\n" +
            "layout (std140) uniform Matrices {\n" +
            "    mat4 projection;\n" +
            "    mat4 projectionInv;\n" +
            "    mat4 view;\n" +
            "    mat4 viewInv;\n" +
            "} matrices;\n" +
            "\n" +
            "void main() {\n" +
            "    vec2 dir = length(aPos.xz) > 0.001 ? normalize(aPos.xz) : vec2(0.0, 1.0);\n" +
            "    float delta = dot(uPlayerDelta, dir);\n" +
            "    float dR = max(64.0 - aParams.z, -delta);\n" +
            "    float dist = max(64.0, aParams.z - delta);\n" +
            "\n" +
            "    // Continuous per-frame distance height exaggeration scaled by uHeightBoostAmount (0.0 = OFF, 1.0 = max):\n" +
            "    // smoothly shrinks from up to ~2.95x (+26m) at max horizon down to exact 1.0x (+0m) at uOuterFadeDist\n" +
            "    // as rings approach -> ZERO height snapping in carousel!\n" +
            "    float effY = aPos.y;\n" +
            "    float rawAbove = max(0.0, aPos.y - uSeaLevel);\n" +
            "    if (uHeightBoostAmount > 0.001 && rawAbove > 0.001) {\n" +
            "        float distNorm = clamp((dist - uOuterFadeDist) / max(1.0, uMaxHorizonDist - uOuterFadeDist), 0.0, 1.0);\n" +
            "        float distHeightScale = 1.0 + (1.95 * uHeightBoostAmount) * pow(distNorm, 1.10);\n" +
            "        float seaTaper = smoothstep(0.0, 1.0, clamp(rawAbove / 14.0, 0.0, 1.0));\n" +
            "        float farHorizonLift = (26.0 * uHeightBoostAmount) * distNorm * distNorm * seaTaper;\n" +
            "        effY = uSeaLevel + rawAbove * distHeightScale + farHorizonLift;\n" +
            "    }\n" +
            "    // Keep top black outline exact constant thickness regardless of vertical height scaling\n" +
            "    float borderDrop = (aParams.w > 1.5) ? (aParams.w - 2.0) : ((aParams.w < -1.5) ? (-aParams.w - 2.0) : 0.0);\n" +
            "    if (borderDrop > 0.0) {\n" +
            "        effY = max(uSeaLevel - 1.9, effY - borderDrop);\n" +
            "    }\n" +
            "\n" +
            "    vec3 pos = vec3(aPos.x + dir.x * dR, effY, aPos.z + dir.y * dR);\n" +
            "    vec4 worldPos = model * vec4(pos, 1.0);\n" +
            "\n" +
            "    float currentY = effY;\n" +
            "    if (uCarouselEnabled != 0) {\n" +
            "        float maxSink = max(14.0, effY - uSeaLevel + 4.0);\n" +
            "        if (dist < uOuterFadeDist) {\n" +
            "            float sinkT = clamp((uOuterFadeDist - dist) / max(1.0, uOuterFadeDist - uInnerFadeDist), 0.0, 1.0);\n" +
            "            sinkT = smoothstep(0.0, 1.0, sinkT);\n" +
            "            worldPos.y -= sinkT * maxSink;\n" +
            "            currentY -= sinkT * maxSink;\n" +
            "        }\n" +
            "        float riseStart = uMaxHorizonDist - 80.0;\n" +
            "        if (dist > riseStart) {\n" +
            "            float riseT = clamp((dist - riseStart) / max(1.0, uMaxHorizonDist - riseStart), 0.0, 1.0);\n" +
            "            riseT = smoothstep(0.0, 1.0, riseT);\n" +
            "            worldPos.y -= riseT * maxSink;\n" +
            "            currentY -= riseT * maxSink;\n" +
            "        }\n" +
            "    }\n" +
            "    gl_Position = matrices.projection * matrices.view * worldPos;\n" +
            "    Color = aColor;\n" +
            "    float shade = (uTerrainShading != 0) ? aReliefLighting.x : 1.0;\n" +
            "    float ao = (uTerrainAo != 0) ? aReliefLighting.y : 1.0;\n" +
            "    vReliefLight = shade * ao;\n" +
            "    UV = aParams.xy;\n" +
            "    vDist = dist;\n" +
            "    vIsBorder = (aParams.w > 0.5) ? 1 : 0;\n" +
            "    vMatWeights = aMatWeights;\n" +
            "    float arcDist = aParams.x * (6.28318530718 * aParams.z);\n" +
            "    vBlockCoord = vec2(arcDist * 0.05, (effY - uSeaLevel) * 0.05);\n" +
            "    vEyePos = worldPos.xyz;\n" +
            "    vWorldY = currentY;\n" +
            "}\n";

    private static final String FSH_SOURCE =
            "#version 410 core\n" +
            "out vec4 FragColor;\n" +
            "\n" +
            "in vec4 Color;\n" +
            "in float vReliefLight;\n" +
            "in vec2 UV;\n" +
            "in float vDist;\n" +
            "flat in int vIsBorder;\n" +
            "in vec4 vMatWeights;\n" +
            "in vec2 vBlockCoord;\n" +
            "in vec3 vEyePos;\n" +
            "in float vWorldY;\n" +
            "\n" +
            "uniform sampler2D uTerrainTexture;\n" +
            "uniform vec4 uGrassTexBounds;\n" +
            "uniform vec4 uSnowTexBounds;\n" +
            "uniform vec4 uSandTexBounds;\n" +
            "uniform vec4 uStoneTexBounds;\n" +
            "uniform vec4 uScorchedTexBounds;\n" +
            "\n" +
            "uniform vec4 uColor;\n" +
            "uniform vec3 uSunDir;\n" +
            "uniform float uInnerFadeDist;\n" +
            "uniform float uOuterFadeDist;\n" +
            "uniform float uMaxHorizonDist;\n" +
            "uniform float uInkOutlineWidth;\n" +
            "uniform float uSeaLevel;\n" +
            "uniform int uDynamicDayNight;\n" +
            "uniform int uRimLighting;\n" +
            "uniform int uCarouselEnabled;\n" +
            "\n" +
            "layout (std140) uniform FogState {\n" +
            "    vec4 color;\n" +
            "    int mode;\n" +
            "    float start;\n" +
            "    float end;\n" +
            "    float density;\n" +
            "} fogState;\n" +
            "\n" +
            "float hash21(vec2 p) {\n" +
            "    vec3 p3 = fract(vec3(p.xyx) * 0.1031);\n" +
            "    p3 += dot(p3, p3.yzx + 33.33);\n" +
            "    return fract((p3.x + p3.y) * p3.z);\n" +
            "}\n" +
            "\n" +
            "float valueNoise2D(vec2 p) {\n" +
            "    vec2 i = floor(p);\n" +
            "    vec2 f = fract(p);\n" +
            "    f = f * f * (3.0 - 2.0 * f);\n" +
            "    float a = hash21(i);\n" +
            "    float b = hash21(i + vec2(1.0, 0.0));\n" +
            "    float c = hash21(i + vec2(0.0, 1.0));\n" +
            "    float d = hash21(i + vec2(1.0, 1.0));\n" +
            "    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    if (vWorldY <= uSeaLevel - 0.2) {\n" +
            "        discard;\n" +
            "    }\n" +
            "\n" +
            "    float alphaFade = 1.0;\n" +
            "    if (uCarouselEnabled != 0) {\n" +
            "        if (vDist <= uInnerFadeDist) {\n" +
            "            discard;\n" +
            "        }\n" +
            "    } else if (vDist < uOuterFadeDist) {\n" +
            "        alphaFade = clamp((vDist - (uInnerFadeDist - 32.0)) / max(1.0, uOuterFadeDist - (uInnerFadeDist - 32.0)), 0.0, 1.0);\n" +
            "        alphaFade = smoothstep(0.0, 1.0, alphaFade);\n" +
            "    }\n" +
            "    alphaFade *= Color.a;\n" +
            "\n" +
            "    vec3 viewDir = normalize(vEyePos);\n" +
            "    float downwardFade = clamp((viewDir.y + 0.70) / 0.20, 0.0, 1.0);\n" +
            "    alphaFade *= downwardFade;\n" +
            "    if (alphaFade <= 0.005) {\n" +
            "        discard;\n" +
            "    }\n" +
            "\n" +
            "    // Coherent 3D eye-space fog matching vanilla BTA terrain, Voxel LODs, Low-Poly LODs, and Ocean LODs (0.0 -> 1.0)\n" +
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
            "    if (vIsBorder != 0) {\n" +
            "        vec3 borderRgb = vec3(0.04, 0.04, 0.05) * min(vec3(1.0), uColor.rgb * 1.2 + vec3(0.02));\n" +
            "        borderRgb = mix(borderRgb, fogState.color.rgb, f);\n" +
            "        FragColor = vec4(borderRgb, alphaFade * uColor.a);\n" +
            "        return;\n" +
            "    }\n" +
            "\n" +
            "    float wSnow     = vMatWeights.x;\n" +
            "    float wSand     = vMatWeights.y;\n" +
            "    float wStone    = vMatWeights.z;\n" +
            "    float wScorched = vMatWeights.w;\n" +
            "    float wGrass    = max(0.0, 1.0 - wSnow - wSand - wStone - wScorched);\n" +
            "    float totalW    = max(0.0001, wGrass + wSnow + wSand + wStone + wScorched);\n" +
            "    float maxW      = max(max(wGrass, wSnow), max(wSand, max(wStone, wScorched)));\n" +
            "\n" +
            "    // Hard binary per-texel material selection: skip 2D rugged transition noise completely on pure single-material pixels!\n" +
            "    int effType;\n" +
            "    if (maxW >= totalW * 0.995) {\n" +
            "        effType = (wGrass >= maxW) ? 0 : ((wSnow >= maxW) ? 1 : ((wSand >= maxW) ? 2 : ((wScorched >= maxW) ? 4 : 3)));\n" +
            "    } else {\n" +
            "        vec2 texelId = floor(vBlockCoord * 16.0);\n" +
            "        float warp2D  = valueNoise2D(texelId * 0.08);\n" +
            "        float macro2D = valueNoise2D(texelId * 0.24);\n" +
            "        float micro2D = hash21(texelId);\n" +
            "        float ruggedThresh = clamp(warp2D * 0.40 + macro2D * 0.36 + micro2D * 0.24, 0.002, 0.998);\n" +
            "        float pick = ruggedThresh * totalW;\n" +
            "        if (pick < wSnow) {\n" +
            "            effType = 1;\n" +
            "        } else if (pick < wSnow + wSand) {\n" +
            "            effType = 2;\n" +
            "        } else if (pick < wSnow + wSand + wScorched) {\n" +
            "            effType = 4;\n" +
            "        } else if (pick < wSnow + wSand + wScorched + wStone) {\n" +
            "            effType = 3;\n" +
            "        } else {\n" +
            "            effType = 0;\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    vec4 bounds = (effType == 1) ? uSnowTexBounds\n" +
            "                : ((effType == 2) ? uSandTexBounds\n" +
            "                : ((effType == 3) ? uStoneTexBounds\n" +
            "                : ((effType == 4) ? uScorchedTexBounds : uGrassTexBounds)));\n" +
            "\n" +
            "    vec3 albedo = (effType == 1) ? vec3(0.937, 0.984, 0.984)\n" +
            "                : ((effType == 4) ? vec3(0.70, 0.44, 0.25) : Color.rgb);\n" +
            "    if (bounds.z > bounds.x) {\n" +
            "        vec2 uvScale = bounds.zw - bounds.xy;\n" +
            "        vec2 localUv = fract(vBlockCoord);\n" +
            "        vec2 atlasUv = bounds.xy + localUv * uvScale;\n" +
            "        vec2 dx = dFdx(vBlockCoord) * uvScale;\n" +
            "        vec2 dy = dFdy(vBlockCoord) * uvScale;\n" +
            "        vec3 texSample = textureGrad(uTerrainTexture, atlasUv, dx, dy).rgb;\n" +
            "        if (effType == 0) {\n" +
            "            // Grayscale grass texture tinted strictly by pure BTA biome grass color!\n" +
            "            albedo = texSample * Color.rgb * 1.744;\n" +
            "        } else {\n" +
            "            albedo = texSample;\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    vec3 rgb = albedo * uColor.rgb * vReliefLight;\n" +
            "\n" +
            "    if (uRimLighting != 0 && uDynamicDayNight != 0 && uSunDir.y > 0.0) {\n" +
            "        float sunDot = max(0.0, dot(-viewDir, normalize(uSunDir)));\n" +
            "        float rimLight = pow(sunDot, 4.0) * smoothstep(0.80, 1.0, UV.y) * 0.40 * uSunDir.y;\n" +
            "        rgb += vec3(1.0, 0.88, 0.60) * rimLight * uColor.rgb;\n" +
            "    }\n" +
            "\n" +
            "    float maxHorizon = max(uOuterFadeDist + 128.0, uMaxHorizonDist);\n" +
            "    float distRatio = clamp((vDist - uOuterFadeDist) / max(1.0, maxHorizon - uOuterFadeDist), 0.0, 1.0);\n" +
            "    float lum = dot(rgb, vec3(0.299, 0.587, 0.114));\n" +
            "    rgb = mix(rgb, vec3(lum), 0.25 * distRatio);\n" +
            "    rgb = mix(rgb, fogState.color.rgb, f);\n" +
            "\n" +
            "    FragColor = vec4(rgb, alphaFade * uColor.a);\n" +
            "}\n";

    public static float[] resolveBlockTopBounds(Block<?> block) {
        if (block == null) return null;
        try {
            BlockModelDispatcher dispatcher = BlockModelDispatcher.getInstance();
            if (dispatcher == null) return null;
            BlockModel<?> model = dispatcher.getDispatch(block);
            IconCoordinate icon = null;
            if (model instanceof BlockModelStandard) {
                icon = ((BlockModelStandard<?>) model).getBlockTextureFromSideAndMetadata(Side.TOP, 0);
            }
            if (icon == null && model != null) {
                icon = model.getParticleTexture(Side.TOP, 0);
            }
            if (icon != null) {
                return new float[]{
                        (float) icon.getIconUMin(),
                        (float) icon.getIconVMin(),
                        (float) icon.getIconUMax(),
                        (float) icon.getIconVMax()
                };
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public void bindAtlasAndTextureBounds() {
        int curGen = TextureRegistry.reloadGeneration;
        if (curGen != lastAtlasGen || cachedGrassBounds == null) {
            lastAtlasGen = curGen;
            cachedGrassBounds = resolveBlockTopBounds(Blocks.GRASS);
            cachedSnowBounds = resolveBlockTopBounds(Blocks.BLOCK_SNOW);
            cachedSandBounds = resolveBlockTopBounds(Blocks.SAND);
            cachedStoneBounds = resolveBlockTopBounds(Blocks.STONE);
            cachedScorchedBounds = resolveBlockTopBounds(Blocks.DIRT_SCORCHED);
        }

        if (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.colorTexture != null) {
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, TextureRegistry.worldAtlas.colorTexture.id());
            uniformInt("uTerrainTexture", 0);
        }

        uploadBounds("uGrassTexBounds", cachedGrassBounds);
        uploadBounds("uSnowTexBounds", cachedSnowBounds);
        uploadBounds("uSandTexBounds", cachedSandBounds);
        uploadBounds("uStoneTexBounds", cachedStoneBounds);
        uploadBounds("uScorchedTexBounds", cachedScorchedBounds);
    }

    private void uploadBounds(String uniformName, float[] b) {
        if (b != null) {
            uniformVec4f(uniformName, b[0], b[1], b[2], b[3]);
        } else {
            uniformVec4f(uniformName, 0.0f, 0.0f, 0.0f, 0.0f);
        }
    }

    public static synchronized MultiplaneLodShader getInstance() {
        if (INSTANCE == null) {
            try {
                MultiplaneLodShader shader = new MultiplaneLodShader();
                ShaderProvider provider = path -> {
                    if (path.endsWith(".vsh")) return VSH_SOURCE;
                    if (path.endsWith(".fsh")) return FSH_SOURCE;
                    return null;
                };
                shader.compile(provider, "stylized_multiplane");
                if (shader.isEnabled()) {
                    for (UniformBlock<?> block : UniformBlockManager.nameToBlockMap.values()) {
                        int blockIdx = shader.getUniformBlock(block.name);
                        if (blockIdx != -1) {
                            GL41.glUniformBlockBinding(shader.id(), blockIdx, block.index);
                        }
                    }
                    INSTANCE = shader;
                    LOGGER.info("Distant Adventures: Compiled texture-pack-dependent MultiplaneLodShader (5-material rugged borders + live worldAtlas UVs).");
                } else {
                    LOGGER.warn("Distant Adventures: Failed to compile MultiplaneLodShader.");
                }
            } catch (Throwable t) {
                LOGGER.error("Distant Adventures: Error creating MultiplaneLodShader", t);
            }
        }
        return INSTANCE;
    }
}
