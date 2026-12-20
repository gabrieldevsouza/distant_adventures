package turniplabs.distantadventures.mixin;

import net.minecraft.client.gui.options.components.BooleanToggleComponent;
import net.minecraft.client.gui.options.components.FloatSliderComponent;
import net.minecraft.client.gui.options.components.OptionsCategory;
import net.minecraft.client.gui.options.data.OptionsPages;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.gui.ActionButtonComponent;
import turniplabs.distantadventures.gui.LodDistanceGraphComponent;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.stylized.LowPolyTriangleLodRenderer;
import turniplabs.distantadventures.lod.stylized.MultiplaneLodRenderer;

/**
 * Injects the "Distant Adventures (LOD)" category into BTA's native Video Options page.
 *
 * <p>Exposes the master enable toggle, the embedded interactive radial LOD distance graph
 * ({@link LodDistanceGraphComponent}), weather-synced fog toggle, multiplane carousel and
 * height-boost slider controls, voxel rise animation toggle, and the cache recalculation button.</p>
 */
@Mixin(value = OptionsPages.class, remap = false)
public class OptionsPagesMixin {

    @Inject(method = "init", at = @At("TAIL"))
    private static void distantadventures_addOptions(CallbackInfo ci) {
        if (OptionsPages.VIDEO == null) return;

        OptionsCategory category = new OptionsCategory(
                "gui.options.page.video.category.distant_adventures",
                new ItemStack(Blocks.GRASS)
        );

        // 1. Master Enable LODs
        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.enabled",
                true,
                () -> DistantAdventuresConfig.getInstance().enabled,
                val -> {
                    DistantAdventuresConfig.getInstance().enabled = val;
                    DistantAdventuresConfig.getInstance().save();
                    LodManager.getInstance().markAllRegionsDirty();
                }
        ));

        // 2. Embedded Interactive Radial LOD Distance Graph & Presets UI (Issue 14)
        // Replaces all redundant distance, ring count, flat ocean, and ocean blend sliders!
        category.withComponent(new LodDistanceGraphComponent());

        // 3. Weather-Synced Dynamic Fog Toggle (Issue 15: ON = Weather Sync, OFF = Always Slight Fog Max Range)
        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.weather_fog_sync",
                true,
                () -> DistantAdventuresConfig.getInstance().weatherFogSync,
                val -> {
                    DistantAdventuresConfig.getInstance().weatherFogSync = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));

        // 4. Multiplane Carousel Sinking/Rising Animation
        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.carousel_anim",
                true,
                () -> DistantAdventuresConfig.getInstance().multiplaneCarouselAnimation,
                val -> {
                    DistantAdventuresConfig.getInstance().multiplaneCarouselAnimation = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));

        // 5. Multiplane Distance Height Boost slider (0% = OFF / pure 1:1 terrain height, 100% = full distant exaggeration)
        // Applied live via GPU uniform uHeightBoostAmount so dragging the slider updates smoothly with zero stall.
        category.withComponent(new FloatSliderComponent(
                "gui.options.distant_adventures.multiplane_height_boost",
                1.0f,
                0.0f,
                1.0f,
                () -> DistantAdventuresConfig.getInstance().multiplaneHeightBoost,
                val -> {
                    float clamped = Math.max(0.0f, Math.min(1.0f, val));
                    if (clamped < 0.005f) clamped = 0.0f;
                    DistantAdventuresConfig.getInstance().multiplaneHeightBoost = clamped;
                    DistantAdventuresConfig.getInstance().save();
                },
                val -> (val <= 0.005f) ? "OFF" : (Math.round(val * 100.0f) + "%")
        ));

        // 6. Voxel LOD Smooth Rise/Sink Animation
        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.voxel_rise_anim",
                true,
                () -> DistantAdventuresConfig.getInstance().voxelLodRiseAnimation,
                val -> {
                    DistantAdventuresConfig.getInstance().voxelLodRiseAnimation = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));

        // 7. Distant 2D Billboard Sapling Trees (for Multiplane & Low-Poly horizons)
        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.billboard_trees",
                true,
                () -> DistantAdventuresConfig.getInstance().billboardTreeLods,
                val -> {
                    DistantAdventuresConfig.getInstance().billboardTreeLods = val;
                    DistantAdventuresConfig.getInstance().save();
                    if (val) {
                        MultiplaneLodRenderer.getInstance().markDirty();
                        LowPolyTriangleLodRenderer.getInstance().markDirty();
                    }
                }
        ));

        // Multiplane lighting: live shader uniforms, no mesh/cache rebuild required.
        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.multiplane_advanced_lighting",
                true,
                () -> DistantAdventuresConfig.getInstance().multiplaneAdvancedLighting,
                val -> {
                    DistantAdventuresConfig.getInstance().multiplaneAdvancedLighting = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));

        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.multiplane_terrain_shading",
                true,
                () -> DistantAdventuresConfig.getInstance().multiplaneTerrainShading,
                val -> {
                    DistantAdventuresConfig.getInstance().multiplaneTerrainShading = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));

        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.multiplane_ambient_occlusion",
                true,
                () -> DistantAdventuresConfig.getInstance().multiplaneAmbientOcclusion,
                val -> {
                    DistantAdventuresConfig.getInstance().multiplaneAmbientOcclusion = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));

        category.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.multiplane_rim_lighting",
                false,
                () -> DistantAdventuresConfig.getInstance().multiplaneRimLighting,
                val -> {
                    DistantAdventuresConfig.getInstance().multiplaneRimLighting = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));

        // 8. "Apply & Recalculate LODs" Action Button (Nukes cache and recalculates from real world & seed)
        category.withComponent(new ActionButtonComponent(
                "gui.options.distant_adventures.apply_label",
                "gui.options.distant_adventures.apply_button",
                () -> LodManager.getInstance().nukeAndRecalculate()
        ));

        OptionsPages.VIDEO.withComponent(category);
    }
}
