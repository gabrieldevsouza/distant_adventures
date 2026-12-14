package turniplabs.distantadventures.mixin;

import net.minecraft.client.render.block.model.BlockModelFluid;
import net.minecraft.core.block.material.Material;
import net.minecraft.core.block.material.Materials;
import net.minecraft.core.util.helper.Side;
import net.minecraft.core.world.WorldSource;
import net.minecraft.core.world.pos.TilePosc;
import org.joml.primitives.AABBdc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates vanilla BTA's stray vertical flowing-water side walls rendered against
 * adjacent Ice and Perma-Ice blocks (both use Materials.ICE in BTA), while preserving
 * the horizontal TOP water face underneath translucent Ice blocks.
 */
@Mixin(value = BlockModelFluid.class, remap = false)
public abstract class BlockModelFluidMixin {
    @Inject(
            method = "shouldSideBeRendered(Lnet/minecraft/core/world/WorldSource;Lorg/joml/primitives/AABBdc;Lnet/minecraft/core/world/pos/TilePosc;Lnet/minecraft/core/util/helper/Side;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void distantAdventures$cullFluidVerticalWallsAgainstIce(WorldSource blockAccess, AABBdc aabb, TilePosc pos, Side side, CallbackInfoReturnable<Boolean> cir) {
        if (side != Side.TOP && blockAccess != null && pos != null) {
            Material neighborMat = blockAccess.getBlockMaterial(pos);
            if (neighborMat == Materials.ICE) {
                cir.setReturnValue(false);
            }
        }
    }
}
