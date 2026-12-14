package turniplabs.distantadventures.mixin;

import net.minecraft.client.gui.hud.HudIngame;
import net.minecraft.core.net.command.TextFormatting;
import org.lwjgl.input.Keyboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import turniplabs.distantadventures.lod.LodManager;

/**
 * Hooks BTA's in-game HUD render pass to listen for the {@code F6} toggle hotkey
 * (enabling or disabling Distant Adventures LOD rendering on the fly with a chat confirmation).
 */
@Mixin(value = HudIngame.class, remap = false)
public abstract class HudIngameMixin {
    @Shadow
    public abstract void addChatMessage(CharSequence message);

    @Unique
    private boolean distantAdventures$f6Down = false;

    @Inject(method = "renderGameOverlay", at = @At("TAIL"))
    private void distantAdventures$onRenderOverlay(float partialTicks, boolean hasScreen, int mouseX, int mouseY, CallbackInfo ci) {
        // F6 = Toggle LODs ON/OFF
        try {
            if (!hasScreen && Keyboard.isKeyDown(Keyboard.KEY_F6)) {
                if (!distantAdventures$f6Down) {
                    LodManager.getInstance().toggle();
                    distantAdventures$f6Down = true;
                    this.addChatMessage(TextFormatting.LIME + "[Distant Adventures] LODs: "
                            + (LodManager.getInstance().isEnabled() ? "ON" : "OFF"));
                }
            } else {
                distantAdventures$f6Down = false;
            }
        } catch (Throwable ignored) {}
    }
}
