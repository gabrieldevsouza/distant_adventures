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
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL41;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.lod.procedural.ProceduralTreeSynthesizer;

import java.nio.FloatBuffer;

/**
 * Shared OpenGL 4.1 Core Profile instanced shader for distant 2D Billboard Sapling Tree LODs.
 *
 * <p>Clean-room stylized distant vegetation renderer supporting BOTH Layer 3 horizon modes:</p>
 * <ul>
 *   <li><b>Mode 0 ({@code LowPolyTriangleLodRenderer}):</b> World-anchored CDLOD tree instances that
 *       geomorph vertically in 1:1 lockstep with their parent terrain triangle ({@code mix(yFine, yCoarse, morph)})
 *       and dive smoothly into the ocean via {@code uVoxelReadyTex} as matching 3D Voxel LOD regions rise.</li>
 *   <li><b>Mode 1 ({@code MultiplaneLodRenderer}):</b> Ring-anchored tree instances that slide radially
 *       with {@code uPlayerDelta}, follow {@code uHeightBoostAmount} (0%–100%) continuously, and dive/rise
 *       in lockstep with Multiplane carousel transitions.</li>
 * </ul>
 *
 * <h3>Visual &amp; Performance Highlights</h3>
 * <ul>
 *   <li><b>100% Texture-Pack Dependent:</b> Resolves all 10 BTA sapling textures ({@code oak}, {@code pine},
 *       {@code birch}, {@code cherry}, {@code eucalyptus}, {@code palm}, {@code shrub}, {@code cacao},
 *       {@code thorn}, {@code oak_retro}) directly from {@code TextureRegistry.worldAtlas} via
 *       {@code BlockModelDispatcher}, auto-refreshing on resource pack reloads.</li>
 *   <li><b>Camera-Facing Cylindrical Billboards:</b> Upright vertical planes always facing the player
 *       (with automatic orthographic alignment in Isometric Photo Mode).</li>
 *   <li><b>Mip-Clamped Pixel-Art Alpha Cutout:</b> Clamps mip LOD to {@code <= 1.2} so distant 16×16
 *       sapling silhouettes never thin out or vanish at 2–4 km while staying crisp and sorting-free.</li>
 *   <li><b>Hardware Instancing:</b> 28 bytes per tree instance over a single shared static 6-vertex quad VBO.</li>
 * </ul>
 */
public class BillboardTreeLodShader extends Shader {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static BillboardTreeLodShader INSTANCE = null;

    /** Instance buffer stride in bytes: vec4 iPosParam (16) + vec2 iSize (8) + ubyte4 iMeta (4). */
    public static final int INSTANCE_STRIDE = 28;

    private static final int SAPLING_COUNT = ProceduralTreeSynthesizer.SAPLING_COUNT;
    private final float[] cachedBounds = new float[SAPLING_COUNT * 4];
    private int lastAtlasGen = -1;

    // Shared static 6-vertex unit quad VBO (location 0, divisor 0)
    private static int sharedQuadVbo = 0;

    // Cached GL uniform locations for zero-overhead per-patch CDLOD draws
    private int locMorphStart = -1;
    private int locMorphEnd = -1;
    private int locEdgeCoarseMask = -1;
    private int locSaplingBounds = -1;

    private static final String VSH_SOURCE =
            "#version 410 core\n" +
            "layout (location = 0) in vec2 aCorner;\n" +      // (-0.5..0.5, 0.0..1.0) unit upright billboard quad
            "layout (location = 1) in vec4 iPosParam;\n" +    // Mode 0: (wx, yFine, wz, yCoarse) | Mode 1: (rx, yTop, rz, ringRadius)
            "layout (location = 2) in vec2 iSize;\n" +        // (width, height) in blocks
            "layout (location = 3) in vec4 iMeta;\n" +        // x: saplingIdx (0..9), y: flipX (0/1), z: shade (0..255), w: edgeFlags (0..15)
            "\n" +
            "out vec2 vLocalUv;\n" +
            "out vec3 vEyePos;\n" +
            "out float vWorldY;\n" +
            "out float vDist;\n" +
            "out float vShade;\n" +
            "flat out int vSaplingIdx;\n" +
            "\n" +
            "uniform mat4 model;\n" +
            "uniform int uMode;\n" +                          // 0 = Low-Poly CDLOD, 1 = Multiplane Rings
            "uniform float uSeaLevel;\n" +
            "uniform float uMaxHorizonDist;\n" +
            "uniform int uDiveRiseEnabled;\n" +
            "\n" +
            "// Mode 0 (Low-Poly CDLOD) uniforms\n" +
            "uniform sampler2D uVoxelReadyTex;\n" +
            "uniform vec2 uReadyOrigin;\n" +
            "uniform int uHasVoxelReadyTex;\n" +
            "uniform float uVanillaCutRadius;\n" +
            "uniform float uMorphStart;\n" +
            "uniform float uMorphEnd;\n" +
            "uniform int uEdgeCoarseMask;\n" +
            "\n" +
            "// Mode 1 (Multiplane Rings) uniforms\n" +
            "uniform vec2 uPlayerDelta;\n" +
            "uniform float uInnerFadeDist;\n" +
            "uniform float uOuterFadeDist;\n" +
            "uniform float uHeightBoostAmount;\n" +
            "\n" +
            "layout (std140) uniform Matrices {\n" +
            "    mat4 projection;\n" +
            "    mat4 projectionInv;\n" +
            "    mat4 view;\n" +
            "    mat4 viewInv;\n" +
            "} matrices;\n" +
            "\n" +
            "void main() {\n" +
            "    vec3 anchorEye;\n" +
            "    float finalBaseY;\n" +
            "    float vertDist;\n" +
            "    vec2 effSize;\n" +
            "\n" +
            "    if (uMode == 0) {\n" +
            "        // Mode 0: World-anchored CDLOD Low-Poly tree\n" +
            "        vec4 baseEye = model * vec4(iPosParam.xyz, 1.0);\n" +
            "        vertDist = length(baseEye.xz);\n" +
            "        if (vertDist < uVanillaCutRadius || (uMaxHorizonDist > 0.0 && vertDist > uMaxHorizonDist)) {\n" +
            "            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);\n" +
            "            return;\n" +
            "        }\n" +
            "        // Size depends strictly on distance to the player (closer = bigger, farther = smaller)\n" +
            "        float distScale = mix(1.12, 0.62, smoothstep(128.0, 2400.0, vertDist));\n" +
            "        effSize = iSize * distScale;\n" +
            "\n" +
            "        float morph = 0.0;\n" +
            "        if (uMorphEnd > uMorphStart) {\n" +
            "            morph = clamp((vertDist - uMorphStart) / (uMorphEnd - uMorphStart), 0.0, 1.0);\n" +
            "        }\n" +
            "        int edgeBits = int(iMeta.w + 0.5);\n" +
            "        if ((edgeBits & uEdgeCoarseMask) != 0) {\n" +
            "            morph = 1.0;\n" +
            "        }\n" +
            "        float morphedY = mix(iPosParam.y, iPosParam.w, morph);\n" +
            "        if (morphedY <= uSeaLevel + 0.5) {\n" +
            "            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);\n" +
            "            return;\n" +
            "        }\n" +
            "        finalBaseY = morphedY - 0.50;\n" +
            "        float maxDive = max(12.0, finalBaseY + effSize.y - uSeaLevel + 3.0);\n" +
            "        float diveT = 0.0;\n" +
            "        if (uHasVoxelReadyTex != 0) {\n" +
            "            vec2 gridCoord = (iPosParam.xz * (1.0 / 128.0)) - uReadyOrigin;\n" +
            "            if (gridCoord.x >= 0.0 && gridCoord.x < 32.0 && gridCoord.y >= 0.0 && gridCoord.y < 32.0) {\n" +
            "                float centerReady = texelFetch(uVoxelReadyTex, ivec2(floor(gridCoord)), 0).r;\n" +
            "                if (centerReady > 0.005) {\n" +
            "                    float smoothReady = texture(uVoxelReadyTex, gridCoord * (1.0 / 32.0)).r;\n" +
            "                    diveT = min(centerReady, smoothReady);\n" +
            "                }\n" +
            "            }\n" +
            "        } else if (uDiveRiseEnabled != 0) {\n" +
            "            float vanOuter = uVanillaCutRadius + 36.0;\n" +
            "            if (vertDist < vanOuter) {\n" +
            "                float t = clamp((vanOuter - vertDist) / 36.0, 0.0, 1.0);\n" +
            "                diveT = smoothstep(0.0, 1.0, t);\n" +
            "            }\n" +
            "        }\n" +
            "        if (uDiveRiseEnabled == 0) {\n" +
            "            diveT = (diveT > 0.5) ? 1.0 : 0.0;\n" +
            "        }\n" +
            "        finalBaseY -= diveT * maxDive;\n" +
            "        if (uDiveRiseEnabled != 0) {\n" +
            "            float riseStart = uMaxHorizonDist - 80.0;\n" +
            "            if (uMaxHorizonDist > 128.0 && vertDist > riseStart) {\n" +
            "                float riseT = clamp((vertDist - riseStart) / 80.0, 0.0, 1.0);\n" +
            "                riseT = smoothstep(0.0, 1.0, riseT);\n" +
            "                finalBaseY -= riseT * maxDive;\n" +
            "            }\n" +
            "        }\n" +
            "        if (finalBaseY + effSize.y <= uSeaLevel - 0.3) {\n" +
            "            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);\n" +
            "            return;\n" +
            "        }\n" +
            "        anchorEye = (model * vec4(iPosParam.x, finalBaseY, iPosParam.z, 1.0)).xyz;\n" +
            "    } else {\n" +
            "        // Mode 1: Multiplane ring-anchored tree (on BOTH mountain ridge crests AND interior slopes!)\n" +
            "        // iMeta.w encodes heightFrac [0..255] -> [0.0..1.0] (1.0 = crest, <1.0 = hillside inside the plane)\n" +
            "        vec2 dir = length(iPosParam.xz) > 0.001 ? normalize(iPosParam.xz) : vec2(0.0, 1.0);\n" +
            "        float delta = dot(uPlayerDelta, dir);\n" +
            "        float ringRadius = iPosParam.w;\n" +
            "        float dR = max(64.0 - ringRadius, -delta);\n" +
            "        vertDist = max(64.0, ringRadius - delta);\n" +
            "        if ((uDiveRiseEnabled != 0 && vertDist <= uInnerFadeDist) || (uDiveRiseEnabled == 0 && vertDist < uInnerFadeDist - 16.0)) {\n" +
            "            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);\n" +
            "            return;\n" +
            "        }\n" +
            "        // Size depends strictly on distance to the player (closer = bigger, farther = smaller)\n" +
            "        float distScale = mix(1.12, 0.62, smoothstep(128.0, 2400.0, vertDist));\n" +
            "        effSize = iSize * distScale;\n" +
            "\n" +
            "        float effYTop = iPosParam.y;\n" +
            "        float rawAbove = max(0.0, iPosParam.y - uSeaLevel);\n" +
            "        if (uHeightBoostAmount > 0.001 && rawAbove > 0.001) {\n" +
            "            float distNorm = clamp((vertDist - uOuterFadeDist) / max(1.0, uMaxHorizonDist - uOuterFadeDist), 0.0, 1.0);\n" +
            "            float distHeightScale = 1.0 + (1.95 * uHeightBoostAmount) * pow(distNorm, 1.10);\n" +
            "            float seaTaper = smoothstep(0.0, 1.0, clamp(rawAbove / 14.0, 0.0, 1.0));\n" +
            "            float farHorizonLift = (26.0 * uHeightBoostAmount) * distNorm * distNorm * seaTaper;\n" +
            "            effYTop = uSeaLevel + rawAbove * distHeightScale + farHorizonLift;\n" +
            "        }\n" +
            "        float heightFrac = clamp(iMeta.w / 255.0, 0.05, 1.0);\n" +
            "        float effY = uSeaLevel + (effYTop - uSeaLevel) * heightFrac;\n" +
            "        if (effY <= uSeaLevel + 1.5) {\n" +
            "            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);\n" +
            "            return;\n" +
            "        }\n" +
            "        finalBaseY = effY - 0.50;\n" +
            "        if (uDiveRiseEnabled != 0) {\n" +
            "            // Match Multiplane mountain sink rate so interior hillside trees stay rigidly pinned to the mountain face!\n" +
            "            float maxSink = max(14.0, max(effYTop, finalBaseY + effSize.y) - uSeaLevel + 4.0);\n" +
            "            if (vertDist < uOuterFadeDist) {\n" +
            "                float sinkT = clamp((uOuterFadeDist - vertDist) / max(1.0, uOuterFadeDist - uInnerFadeDist), 0.0, 1.0);\n" +
            "                sinkT = smoothstep(0.0, 1.0, sinkT);\n" +
            "                finalBaseY -= sinkT * maxSink;\n" +
            "            }\n" +
            "            float riseStart = uMaxHorizonDist - 80.0;\n" +
            "            if (vertDist > riseStart) {\n" +
            "                float riseT = clamp((vertDist - riseStart) / max(1.0, uMaxHorizonDist - riseStart), 0.0, 1.0);\n" +
            "                riseT = smoothstep(0.0, 1.0, riseT);\n" +
            "                finalBaseY -= riseT * maxSink;\n" +
            "            }\n" +
            "        }\n" +
            "        if (finalBaseY + effSize.y <= uSeaLevel - 0.3) {\n" +
            "            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);\n" +
            "            return;\n" +
            "        }\n" +
            "        // Tight radial layering in front of the plane face (zero z-fight without protruding offshore!)\n" +
            "        float radialNudge = 1.2 + (1.0 - heightFrac) * 0.8;\n" +
            "        vec3 anchorPos = vec3(iPosParam.x + dir.x * (dR - radialNudge), finalBaseY, iPosParam.z + dir.y * (dR - radialNudge));\n" +
            "        anchorEye = (model * vec4(anchorPos, 1.0)).xyz;\n" +
            "    }\n" +
            "\n" +
            "    // Upright cylindrical camera-facing right vector (perspective: radial to player; ortho Photo Mode: view right)\n" +
            "    vec3 rightVec;\n" +
            "    if (matrices.projection[3][3] > 0.5) {\n" +
            "        vec2 vr = vec2(matrices.view[0][0], matrices.view[2][0]);\n" +
            "        float vrLen = length(vr);\n" +
            "        rightVec = (vrLen > 0.001) ? vec3(vr.x / vrLen, 0.0, vr.y / vrLen) : vec3(1.0, 0.0, 0.0);\n" +
            "    } else {\n" +
            "        float hLen = length(anchorEye.xz);\n" +
            "        rightVec = (hLen > 0.001) ? vec3(-anchorEye.z / hLen, 0.0, anchorEye.x / hLen) : vec3(1.0, 0.0, 0.0);\n" +
            "    }\n" +
            "\n" +
            "    vec3 vertEye = anchorEye + rightVec * (aCorner.x * effSize.x) + vec3(0.0, aCorner.y * effSize.y, 0.0);\n" +
            "    gl_Position = matrices.projection * matrices.view * vec4(vertEye, 1.0);\n" +
            "\n" +
            "    float uLocal = (iMeta.y > 0.5) ? (0.5 - aCorner.x) : (aCorner.x + 0.5);\n" +
            "    float vLocal = 1.0 - aCorner.y;\n" +
            "    vLocalUv = vec2(uLocal, vLocal);\n" +
            "    vEyePos = vertEye;\n" +
            "    vWorldY = finalBaseY + aCorner.y * effSize.y;\n" +
            "    vDist = vertDist;\n" +
            "    vShade = mix(0.84, 1.04, clamp(iMeta.z / 255.0, 0.0, 1.0));\n" +
            "    vSaplingIdx = clamp(int(iMeta.x + 0.5), 0, 9);\n" +
            "}\n";

    private static final String FSH_SOURCE =
            "#version 410 core\n" +
            "out vec4 FragColor;\n" +
            "\n" +
            "in vec2 vLocalUv;\n" +
            "in vec3 vEyePos;\n" +
            "in float vWorldY;\n" +
            "in float vDist;\n" +
            "in float vShade;\n" +
            "flat in int vSaplingIdx;\n" +
            "\n" +
            "uniform sampler2D uTerrainTexture;\n" +
            "uniform vec4 uSaplingBounds[10];\n" +
            "uniform vec4 uColor;\n" +
            "uniform float uSeaLevel;\n" +
            "uniform int uMode;\n" +
            "uniform float uOuterFadeDist;\n" +
            "uniform float uMaxHorizonDist;\n" +
            "\n" +
            "layout (std140) uniform FogState {\n" +
            "    vec4 color;\n" +
            "    int mode;\n" +
            "    float start;\n" +
            "    float end;\n" +
            "    float density;\n" +
            "} fogState;\n" +
            "\n" +
            "void main() {\n" +
            "    if (uColor.a <= 0.05 || vWorldY <= uSeaLevel - 0.2) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    vec4 bounds = uSaplingBounds[vSaplingIdx];\n" +
            "    if (bounds.z <= bounds.x) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    vec2 uvScale = bounds.zw - bounds.xy;\n" +
            "    vec2 clampedLocal = clamp(vLocalUv, vec2(0.015), vec2(0.985));\n" +
            "    vec2 atlasUv = bounds.xy + clampedLocal * uvScale;\n" +
            "\n" +
            "    // Mip-clamped sampling prevents 16x16 sapling alpha from thinning out at 1-4 km while keeping pixel art crisp\n" +
            "    vec2 texelDx = dFdx(vLocalUv) * 16.0;\n" +
            "    vec2 texelDy = dFdy(vLocalUv) * 16.0;\n" +
            "    float rho = max(dot(texelDx, texelDx), dot(texelDy, texelDy));\n" +
            "    float mip = clamp(0.5 * log2(max(rho, 1e-6)), 0.0, 1.2);\n" +
            "    vec4 texSample = textureLod(uTerrainTexture, atlasUv, mip);\n" +
            "    float alphaThresh = mix(0.50, 0.28, clamp(mip, 0.0, 1.0));\n" +
            "    if (texSample.a < alphaThresh) {\n" +
            "        discard;\n" +
            "    }\n" +
            "\n" +
            "    // Subtle vertical crown-to-root shading + per-tree tonal variation + live BTA day/night light\n" +
            "    float vertGrad = mix(0.84, 1.06, 1.0 - vLocalUv.y);\n" +
            "    vec3 rgb = texSample.rgb * vShade * vertGrad * uColor.rgb;\n" +
            "\n" +
            "    // Gentle aerial perspective desaturation matching Multiplane & Low-Poly horizons\n" +
            "    if (uMode == 1) {\n" +
            "        float maxHorizon = max(uOuterFadeDist + 128.0, uMaxHorizonDist);\n" +
            "        float distRatio = clamp((vDist - uOuterFadeDist) / max(1.0, maxHorizon - uOuterFadeDist), 0.0, 1.0);\n" +
            "        float lum = dot(rgb, vec3(0.299, 0.587, 0.114));\n" +
            "        rgb = mix(rgb, vec3(lum), 0.25 * distRatio);\n" +
            "    }\n" +
            "\n" +
            "    // Coherent 3D eye-space fog (0.0 -> 1.0) matching vanilla BTA, Voxel LODs, Ocean, Low-Poly, and Multiplanes\n" +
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
            "    rgb = mix(rgb, fogState.color.rgb, f);\n" +
            "    FragColor = vec4(rgb, 1.0);\n" +
            "}\n";

    /**
     * Returns the shared static 6-vertex unit billboard quad VBO (created lazily on the GL thread).
     */
    public static int getSharedQuadVbo() {
        if (sharedQuadVbo == 0) {
            sharedQuadVbo = GL41.glGenBuffers();
            float[] quad = {
                    -0.5f, 0.0f,
                     0.5f, 0.0f,
                     0.5f, 1.0f,
                    -0.5f, 0.0f,
                     0.5f, 1.0f,
                    -0.5f, 1.0f
            };
            FloatBuffer fb = BufferUtils.createFloatBuffer(quad.length);
            fb.put(quad).flip();
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, sharedQuadVbo);
            GL41.glBufferData(GL41.GL_ARRAY_BUFFER, fb, GL41.GL_STATIC_DRAW);
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
        }
        return sharedQuadVbo;
    }

    /**
     * Configures a VAO for instanced billboard tree rendering using {@link #getSharedQuadVbo()} (loc 0)
     * and the caller's instance VBO (locs 1..3, divisor 1).
     */
    public static void setupInstancedVao(int vao, int instanceVbo) {
        int quadVbo = getSharedQuadVbo();
        GL41.glBindVertexArray(vao);

        // Location 0: static per-vertex quad corner (vec2, divisor 0)
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, quadVbo);
        GL41.glEnableVertexAttribArray(0);
        GL41.glVertexAttribPointer(0, 2, GL41.GL_FLOAT, false, 8, 0);
        GL41.glVertexAttribDivisor(0, 0);

        // Locations 1..3: per-instance tree data (stride 28 bytes, divisor 1)
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, instanceVbo);
        GL41.glEnableVertexAttribArray(1);
        GL41.glVertexAttribPointer(1, 4, GL41.GL_FLOAT, false, INSTANCE_STRIDE, 0);
        GL41.glVertexAttribDivisor(1, 1);

        GL41.glEnableVertexAttribArray(2);
        GL41.glVertexAttribPointer(2, 2, GL41.GL_FLOAT, false, INSTANCE_STRIDE, 16);
        GL41.glVertexAttribDivisor(2, 1);

        GL41.glEnableVertexAttribArray(3);
        GL41.glVertexAttribPointer(3, 4, GL41.GL_UNSIGNED_BYTE, false, INSTANCE_STRIDE, 24);
        GL41.glVertexAttribDivisor(3, 1);

        GL41.glBindVertexArray(0);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
    }

    private static void resolveSaplingUv(int slot, Block<?> block, String textureKey, float[] out) {
        IconCoordinate icon = null;
        try {
            BlockModelDispatcher dispatcher = BlockModelDispatcher.getInstance();
            if (dispatcher != null && block != null) {
                BlockModel<?> model = dispatcher.getDispatch(block);
                if (model != null) {
                    icon = model.getParticleTexture(Side.NORTH, 0);
                    if (icon == null && model instanceof BlockModelStandard) {
                        icon = ((BlockModelStandard<?>) model).getBlockTextureFromSideAndMetadata(Side.NORTH, 0);
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (icon == null && textureKey != null) {
            try {
                icon = TextureRegistry.getTexture(textureKey);
            } catch (Throwable ignored) {}
        }
        int base = slot * 4;
        if (icon != null) {
            out[base]     = (float) icon.getIconUMin();
            out[base + 1] = (float) icon.getIconVMin();
            out[base + 2] = (float) icon.getIconUMax();
            out[base + 3] = (float) icon.getIconVMax();
        } else {
            out[base] = out[base + 1] = out[base + 2] = out[base + 3] = 0.0f;
        }
    }

    public void bindAtlasAndSaplingBounds() {
        int curGen = TextureRegistry.reloadGeneration;
        if (curGen != lastAtlasGen) {
            lastAtlasGen = curGen;
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_OAK,        Blocks.SAPLING_OAK,        "minecraft:block/sapling/oak",        cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_PINE,       Blocks.SAPLING_PINE,       "minecraft:block/sapling/pine",       cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_BIRCH,      Blocks.SAPLING_BIRCH,      "minecraft:block/sapling/birch",      cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_CHERRY,     Blocks.SAPLING_CHERRY,     "minecraft:block/sapling/cherry",     cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_EUCALYPTUS, Blocks.SAPLING_EUCALYPTUS, "minecraft:block/sapling/eucalyptus", cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_PALM,       Blocks.SAPLING_PALM,       "minecraft:block/sapling/palm",       cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_SHRUB,      Blocks.SAPLING_SHRUB,      "minecraft:block/sapling/shrub",      cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_CACAO,      Blocks.SAPLING_CACAO,      "minecraft:block/sapling/cacao",      cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_THORN,      Blocks.SAPLING_THORN,      "minecraft:block/sapling/thorn",      cachedBounds);
            resolveSaplingUv(ProceduralTreeSynthesizer.SAPLING_OAK_RETRO,  Blocks.SAPLING_OAK_RETRO,  "minecraft:block/sapling/oak_retro",  cachedBounds);
        }

        if (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.colorTexture != null) {
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, TextureRegistry.worldAtlas.colorTexture.id());
            uniformInt("uTerrainTexture", 0);
        }

        if (locSaplingBounds != -1) {
            GL41.glUniform4fv(locSaplingBounds, cachedBounds);
        }
    }

    public void setMorphRange(float morphStart, float morphEnd) {
        if (locMorphStart != -1) GL41.glUniform1f(locMorphStart, morphStart);
        if (locMorphEnd != -1) GL41.glUniform1f(locMorphEnd, morphEnd);
    }

    public void setEdgeCoarseMask(int mask) {
        if (locEdgeCoarseMask != -1) GL41.glUniform1i(locEdgeCoarseMask, mask);
    }

    public static synchronized BillboardTreeLodShader getInstance() {
        if (INSTANCE == null) {
            try {
                BillboardTreeLodShader shader = new BillboardTreeLodShader();
                ShaderProvider provider = path -> {
                    if (path.endsWith(".vsh")) return VSH_SOURCE;
                    if (path.endsWith(".fsh")) return FSH_SOURCE;
                    return null;
                };
                shader.compile(provider, "billboard_tree_lod");
                if (shader.isEnabled()) {
                    for (UniformBlock<?> block : UniformBlockManager.nameToBlockMap.values()) {
                        int blockIdx = shader.getUniformBlock(block.name);
                        if (blockIdx != -1) {
                            GL41.glUniformBlockBinding(shader.id(), blockIdx, block.index);
                        }
                    }
                    shader.locMorphStart = GL41.glGetUniformLocation(shader.id(), "uMorphStart");
                    shader.locMorphEnd = GL41.glGetUniformLocation(shader.id(), "uMorphEnd");
                    shader.locEdgeCoarseMask = GL41.glGetUniformLocation(shader.id(), "uEdgeCoarseMask");
                    shader.locSaplingBounds = GL41.glGetUniformLocation(shader.id(), "uSaplingBounds");
                    INSTANCE = shader;
                    LOGGER.info("Distant Adventures: Compiled instanced BillboardTreeLodShader (10 BTA sapling textures from live worldAtlas).");
                } else {
                    LOGGER.warn("Distant Adventures: Failed to compile BillboardTreeLodShader.");
                }
            } catch (Throwable t) {
                LOGGER.error("Distant Adventures: Error creating BillboardTreeLodShader", t);
            }
        }
        return INSTANCE;
    }
}
