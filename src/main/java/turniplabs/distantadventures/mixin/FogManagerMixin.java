package turniplabs.distantadventures.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScreenPhotoMode;
import net.minecraft.client.render.FogManager;
import net.minecraft.client.world.WorldClient;
import net.minecraft.core.world.weather.Weather;
import net.minecraft.core.world.weather.WeatherManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.LodManager;

/**
 * Coherent Cross-Layer Fog, Weather-Synced Dynamic Fog, and Isometric Photo Mode Fog hook.
 *
 * <p>Intercepts {@link FogManager#setupFog} for linear atmospheric terrain fog ({@code mode == 0})
 * while leaving underwater, lava, acid, and disabled fog modes untouched:</p>
 * <ul>
 *   <li><b>Least foggy endpoint ("Slight Fog / Max Range"):</b> Scales proportionally to the
 *       farthest active LOD layer (up to 256 chunks / 4,096m) so distant horizons stay clear
 *       with gentle atmospheric perspective.</li>
 *   <li><b>Most foggy endpoint:</b> Matches exact real vanilla render distance ({@code farPlaneDistance}).</li>
 *   <li><b>Weather-Synced Fog:</b> When {@code weatherFogSync} is enabled, tracks BTA's live
 *       {@link Weather#getFogDistanceMultiplier()}, {@code intensity}, and {@code power} across
 *       Clear, Rain, Snow, Storm, and Fog weather, geometrically interpolating with smooth
 *       frame-rate-independent temporal damping so Vanilla, Voxel LODs, Ocean LODs, Transition Wall,
 *       Multiplane Rings, and Low-Poly Horizons all fade identically.</li>
 *   <li><b>Isometric Photo Mode:</b> When {@link ScreenPhotoMode} is open with Photo Mode LODs ON,
 *       scales the Photo Mode Fog slider across the active LOD horizon rather than clipping at
 *       vanilla render distance.</li>
 * </ul>
 */
@Mixin(value = FogManager.class, remap = false)
public class FogManagerMixin {
    @Shadow
    public Minecraft mc;

    @Unique
    private float distantAdventures$smoothedSeverity = 0.0f;

    @Unique
    private long distantAdventures$lastUpdateMs = 0L;

    @Inject(method = "setupFog", at = @At("RETURN"), cancellable = true)
    private void distantAdventures$extendFog(int mode, float farPlaneDistance, float partialTicks, FogManager.FogState state, CallbackInfoReturnable<FogManager.FogState> cir) {
        if (mode == 0 && LodManager.getInstance().isActiveForRendering() && LodManager.getInstance().getUndergroundVisibility() > 0.05f && state != null) {
            // Only adjust normal atmospheric linear terrain fog (never disabled fog, underwater, lava, or acid)
            if (state.fogEnd > 1.0f && state.fogMode == FogManager.FogState.Mode.LINEAR) {
                // In Isometric Photo Mode (when Photo Mode LODs are ON), scale the Photo Mode Fog slider cleanly
                // across the active LOD horizon instead of clipping LODs at vanilla farPlaneDistance!
                if (this.mc != null && this.mc.currentScreen instanceof ScreenPhotoMode) {
                    float photoFog = Math.max(0.001f, ((ScreenPhotoMode) this.mc.currentScreen).getFog(partialTicks));
                    float vanillaRenderDist = Math.max(32.0f, farPlaneDistance);
                    float lodDist = Math.max(vanillaRenderDist, (float) LodManager.getInstance().getLodRenderDistanceBlocks());
                    float baseEnd = Math.max(vanillaRenderDist * 1.15f, lodDist * 1.45f);
                    float baseStart = Math.max(vanillaRenderDist * 0.50f, lodDist * 0.40f);
                    state.fogEnd = baseEnd * photoFog;
                    state.fogStart = Math.min(state.fogEnd - 1.0f, baseStart * photoFog);
                    cir.setReturnValue(state);
                    return;
                }

                DistantAdventuresConfig config = DistantAdventuresConfig.getInstance();
                float vanillaRenderDist = Math.max(32.0f, farPlaneDistance);
                float lodDist = Math.max(vanillaRenderDist, (float) LodManager.getInstance().getLodRenderDistanceBlocks());

                // Least foggy endpoint ("Slight Fog / Max Range"):
                // Strictly proportional to the farthest active LOD layer so even at 256 chunks (4,096m),
                // terrain and horizon silhouettes remain clearly visible all the way to the outer limit
                // with gentle atmospheric perspective (~57% haze at 100% max LOD range, never whiteout).
                float slightStart = Math.max(vanillaRenderDist * 0.50f, lodDist * 0.40f);
                float slightEnd = Math.max(vanillaRenderDist * 1.15f, lodDist * 1.45f);

                // Most foggy endpoint: Real vanilla render distance
                float denseEnd = vanillaRenderDist;
                float denseStart = denseEnd * 0.20f;

                float targetSeverity = 0.0f;
                String weatherLabel = "Clear";

                if (config.weatherFogSync && this.mc != null && this.mc.currentWorld != null) {
                    WorldClient world = this.mc.currentWorld;
                    Weather weather = world.getCurrentWeather();
                    WeatherManager wm = world.getWeatherManager();
                    float baseMult = (weather != null) ? weather.getFogDistanceMultiplier() : 1.0f;
                    float intensity = (wm != null) ? wm.getWeatherIntensity() : 0.0f;
                    float power = (wm != null) ? wm.getWeatherPower() : 1.0f;

                    // Exact BTA Weather fog distance multiplier: 1.0 (Clear) -> 0.5 (Rain/Snow) -> 0.4 (Storm) -> 0.125 (Fog)
                    float weatherFogMult = 1.0f - (1.0f - baseMult) * intensity * power;
                    targetSeverity = Math.max(0.0f, Math.min(1.0f, (1.0f - weatherFogMult) / 0.875f));

                    if (weather != null && weather.getLanguageKey() != null) {
                        String key = weather.getLanguageKey();
                        int dot = key.lastIndexOf('.');
                        String raw = (dot >= 0 && dot + 1 < key.length()) ? key.substring(dot + 1) : key;
                        weatherLabel = raw.isEmpty() ? "Clear" : (Character.toUpperCase(raw.charAt(0)) + raw.substring(1));
                    }
                }

                // Frame-rate-independent temporal smoothing (prevents abrupt snaps on toggle or /weather changes)
                long nowMs = System.currentTimeMillis();
                if (distantAdventures$lastUpdateMs == 0L) {
                    distantAdventures$smoothedSeverity = targetSeverity;
                    distantAdventures$lastUpdateMs = nowMs;
                } else {
                    long elapsedMs = nowMs - distantAdventures$lastUpdateMs;
                    if (elapsedMs > 0L) {
                        float dt = Math.min(0.25f, elapsedMs / 1000.0f);
                        float step = Math.min(1.0f, dt * 1.8f);
                        distantAdventures$smoothedSeverity += (targetSeverity - distantAdventures$smoothedSeverity) * step;
                        distantAdventures$lastUpdateMs = nowMs;
                    }
                }

                float sev = Math.max(0.0f, Math.min(1.0f, distantAdventures$smoothedSeverity));

                // Geometrically interpolate fog distances for perceptually uniform weather progression:
                // Clear (0.0) -> Slight Fog max range; Rain/Snow (~0.57) -> misty; Storm (~0.69) -> dense; Fog (1.0) -> vanillaRenderDist
                float fogEnd = (float) (slightEnd * Math.pow(denseEnd / Math.max(1.0f, slightEnd), sev));
                float fogStart = (float) (slightStart * Math.pow(denseStart / Math.max(1.0f, slightStart), sev));
                if (fogStart > fogEnd - 1.0f) {
                    fogStart = Math.max(0.0f, fogEnd - 1.0f);
                }

                state.fogStart = fogStart;
                state.fogEnd = fogEnd;

                LodManager.getInstance().setActiveFogDebugInfo(weatherLabel, fogEnd, sev);
                cir.setReturnValue(state);
            }
        }
    }
}
