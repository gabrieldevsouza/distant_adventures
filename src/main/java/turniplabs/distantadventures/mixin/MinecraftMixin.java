package turniplabs.distantadventures.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.player.PlayerLocal;
import net.minecraft.client.render.LoadingScreenRenderer;
import net.minecraft.client.world.WorldClient;
import net.minecraft.core.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import turniplabs.distantadventures.lod.LodManager;

/**
 * Hooks {@link Minecraft#changeWorld} to tear down previous world LOD buffers before
 * level storage closes and bootstrap new world LODs with live {@link LoadingScreenRenderer}
 * progress bars once BTA finishes initializing colorizers, models, and spawn chunks.
 */
@Mixin(value = Minecraft.class, remap = false)
public class MinecraftMixin {
    @Shadow
    public PlayerLocal thePlayer;

    @Shadow
    public LoadingScreenRenderer loadingScreen;

    /**
     * Clear old world LOD state cleanly BEFORE BTA unloads and closes the old world's LevelStorage.
     */
    @Inject(method = "changeWorld(Lnet/minecraft/client/world/WorldClient;Ljava/lang/String;Lnet/minecraft/core/entity/player/Player;)V", at = @At("HEAD"))
    private void distantAdventures$onChangeWorldStart(WorldClient world, String message, Player player, CallbackInfo ci) {
        LodManager.getInstance().clear();
    }

    /**
     * Initialize new world LODs AFTER vanilla's prepareLevel, Colorizers, BlockModelDispatcher,
     * LightmapHelper, and player spawn position are ready — driving LoadingScreenRenderer progress bars!
     */
    @Inject(method = "changeWorld(Lnet/minecraft/client/world/WorldClient;Ljava/lang/String;Lnet/minecraft/core/entity/player/Player;)V", at = @At("TAIL"))
    private void distantAdventures$onChangeWorldEnd(WorldClient world, String message, Player player, CallbackInfo ci) {
        if (world != null) {
            Player targetPlayer = (this.thePlayer != null) ? this.thePlayer : player;
            LodManager.getInstance().onWorldLoad(world, targetPlayer, this.loadingScreen);
        }
    }
}
