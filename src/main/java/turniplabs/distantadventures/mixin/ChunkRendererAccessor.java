package turniplabs.distantadventures.mixin;

import net.minecraft.client.render.terrain.ChunkRenderer;
import net.minecraft.core.world.pos.TilePos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Mixin accessor exposing BTA's {@link ChunkRenderer} world origin and compilation flag
 * so {@link turniplabs.distantadventures.lod.LodManager} can hand off LOD columns atomically
 * once vanilla terrain geometry has finished compiling.
 */
@Mixin(value = ChunkRenderer.class, remap = false)
public interface ChunkRendererAccessor {
    @Accessor("pos")
    TilePos getPos();

    @Accessor("compiled")
    boolean isCompiled();
}
