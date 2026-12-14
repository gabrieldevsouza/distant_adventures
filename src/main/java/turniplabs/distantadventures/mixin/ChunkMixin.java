package turniplabs.distantadventures.mixin;

import net.minecraft.core.world.World;
import net.minecraft.core.world.chunk.Chunk;
import net.minecraft.core.world.pos.ChunkTilePosc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import turniplabs.distantadventures.lod.ChunkDirtyFlag;
import turniplabs.distantadventures.lod.LodManager;

/**
 * Hooks BTA's {@link Chunk} lifecycle and block mutation entry points to keep voxel LODs
 * synchronized with live world edits and player exploration.
 *
 * <p>Implements {@link ChunkDirtyFlag} on every {@code Chunk} instance so bulk block writes
 * during world generation or chunk decoration pay only a single volatile boolean read instead
 * of boxing chunk coordinates and contending on a concurrent set.</p>
 */
@Mixin(value = Chunk.class, remap = false)
public class ChunkMixin implements ChunkDirtyFlag {
    @Shadow
    public World world;

    @Unique
    private volatile boolean distantAdventures$dirtyQueued = false;

    @Override
    public boolean distantAdventures$isDirtyQueued() {
        return this.distantAdventures$dirtyQueued;
    }

    @Override
    public void distantAdventures$setDirtyQueued(boolean queued) {
        this.distantAdventures$dirtyQueued = queued;
    }

    @Inject(method = "onLoad", at = @At("TAIL"))
    private void distantAdventures$onLoad(CallbackInfo ci) {
        if (this.world != null) {
            LodManager.getInstance().onChunkLoaded((Chunk) (Object) this);
        }
    }

    @Inject(method = "onUnload", at = @At("TAIL"))
    private void distantAdventures$onUnload(CallbackInfo ci) {
        this.distantAdventures$dirtyQueued = false;
        if (this.world != null) {
            LodManager.getInstance().onChunkUnloaded((Chunk) (Object) this);
        }
    }

    @Inject(method = "setChunkModified", at = @At("TAIL"))
    private void distantAdventures$onModified(CallbackInfo ci) {
        if (!this.distantAdventures$dirtyQueued && this.world != null) {
            LodManager.getInstance().onChunkModified((Chunk) (Object) this);
        }
    }

    /**
     * CRITICAL: BTA's Chunk.setBlockIdData sets isModified = true directly WITHOUT calling setChunkModified()!
     * Fast boolean guard avoids thousands of Long boxes & ConcurrentHashMap lookups per chunk during decoration!
     */
    @Inject(method = "setBlockIdData(Lnet/minecraft/core/world/pos/ChunkTilePosc;IIZ)Z", at = @At("RETURN"))
    private void distantAdventures$onSetBlockIdData(ChunkTilePosc pos, int id, int data, boolean raw, CallbackInfoReturnable<Boolean> cir) {
        if (!this.distantAdventures$dirtyQueued && cir.getReturnValueZ() && this.world != null) {
            LodManager.getInstance().onChunkModified((Chunk) (Object) this);
        }
    }

    @Inject(method = "setChunkData", at = @At("RETURN"))
    private void distantAdventures$onSetChunkData(byte[] data, int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int flags, CallbackInfoReturnable<Integer> cir) {
        if (!this.distantAdventures$dirtyQueued && this.world != null) {
            LodManager.getInstance().onChunkModified((Chunk) (Object) this);
        }
    }
}
