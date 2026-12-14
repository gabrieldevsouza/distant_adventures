package turniplabs.distantadventures.mixin;

import net.minecraft.client.render.RenderGlobal;
import net.minecraft.client.render.terrain.ChunkRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Mixin accessor exposing BTA's toroidal 3D {@link RenderGlobal#chunkRenderers} array and
 * grid dimensions so {@link turniplabs.distantadventures.lod.LodManager} can inspect vanilla
 * solid and translucent section compilation state in O(1) per chunk column.
 */
@Mixin(value = RenderGlobal.class, remap = false)
public interface RenderGlobalAccessor {
    @Accessor("chunkRenderers")
    ChunkRenderer[] getChunkRenderers();

    @Accessor("xChunks")
    int getXChunks();

    @Accessor("yChunks")
    int getYChunks();

    @Accessor("zChunks")
    int getZChunks();
}
