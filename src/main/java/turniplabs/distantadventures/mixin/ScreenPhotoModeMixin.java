package turniplabs.distantadventures.mixin;

import net.minecraft.client.gui.ButtonElement;
import net.minecraft.client.gui.Screen;
import net.minecraft.client.gui.ScreenPhotoMode;
import net.minecraft.client.gui.SliderElement;
import net.minecraft.core.lang.I18n;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import turniplabs.distantadventures.config.DistantAdventuresConfig;

/**
 * Adds a "Show LODs: ON/OFF" toggle button directly into BTA's Isometric Photo Mode sidebar
 * right underneath the Shader Intensity slider, allowing players to preview and capture
 * isometric screenshots with or without Distant Adventures LODs.
 */
@Mixin(value = ScreenPhotoMode.class, remap = false)
public abstract class ScreenPhotoModeMixin extends Screen {
    @Shadow
    private SliderElement sliderIntensity;

    @Unique
    private ButtonElement distantAdventures$buttonShowLods;

    @Inject(method = "init", at = @At("TAIL"))
    private void distantAdventures$addShowLodsButton(CallbackInfo ci) {
        int yPos = (this.sliderIntensity != null) ? (this.sliderIntensity.yPosition + 21) : 168;
        this.distantAdventures$buttonShowLods = new ButtonElement(99, this.width - 120, yPos, 120, 20, "");
        this.buttons.add(this.distantAdventures$buttonShowLods);
        distantAdventures$updateShowLodsButtonText();
    }

    @Inject(method = "updateButtonsText", at = @At("TAIL"))
    private void distantAdventures$syncShowLodsButtonText(CallbackInfo ci) {
        distantAdventures$updateShowLodsButtonText();
    }

    @Inject(method = "buttonClicked", at = @At("HEAD"), cancellable = true)
    private void distantAdventures$onShowLodsClicked(ButtonElement button, CallbackInfo ci) {
        if (button != null && button == this.distantAdventures$buttonShowLods) {
            DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
            if (!cfg.enabled) {
                cfg.enabled = true;
                cfg.photoModeLodsEnabled = true;
            } else {
                cfg.photoModeLodsEnabled = !cfg.photoModeLodsEnabled;
            }
            cfg.save();
            distantAdventures$updateShowLodsButtonText();
            ci.cancel();
        }
    }

    @Unique
    private void distantAdventures$updateShowLodsButtonText() {
        if (this.distantAdventures$buttonShowLods == null) return;
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        boolean active = cfg.enabled && cfg.photoModeLodsEnabled;
        I18n i18n = I18n.getInstance();
        String key = active ? "gui.photo_mode.button.show_lods.on" : "gui.photo_mode.button.show_lods.off";
        String label = i18n.translateKey(key);
        if (label == null || label.equals(key)) {
            label = active ? "Show LODs: ON" : "Show LODs: OFF";
        }
        this.distantAdventures$buttonShowLods.displayString = label;
    }
}
