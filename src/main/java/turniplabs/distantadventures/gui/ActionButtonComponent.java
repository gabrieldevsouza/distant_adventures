package turniplabs.distantadventures.gui;

import net.minecraft.client.gui.ButtonElement;
import net.minecraft.client.gui.options.components.ButtonComponent;
import net.minecraft.client.render.window.CursorShape;
import net.minecraft.core.lang.I18n;

/**
 * Custom action button component for BTA Options pages.
 * Displays a clickable button that triggers a designated callback.
 */
public class ActionButtonComponent extends ButtonComponent {
    private final ButtonElement button;
    private final Runnable action;

    public ActionButtonComponent(String translationKey, String buttonTextKey, Runnable action) {
        super(translationKey, null);
        this.action = action;
        String translatedText = I18n.getInstance().translateKey(buttonTextKey);
        this.button = new ButtonElement(0, 0, 0, 150, 20, translatedText != null ? translatedText : buttonTextKey);
    }

    @Override
    public void resetValue() {}

    @Override
    public boolean isDefault() {
        return true; // Hides reset icon
    }

    @Override
    protected void buttonClicked(int mouseX, int mouseY, int buttonNum, int buttonX, int buttonY, int width, int height) {
        if (action != null) {
            action.run();
        }
    }

    @Override
    protected void renderButton(int x, int y, int buttonX, int buttonY, int width, int height, int mouseX, int mouseY) {
        super.renderButton(x, y, buttonX, buttonY, width, height, mouseX, mouseY);
        this.button.xPosition = x + buttonX;
        this.button.yPosition = y + buttonY;
        this.button.width = width;
        this.button.height = height;
        this.button.drawButton(mc, x + mouseX, y + mouseY);

        // Hover cursor
        if (mouseX >= buttonX && mouseX < buttonX + width && mouseY >= buttonY && mouseY < buttonY + height) {
            if (mc != null && mc.currentScreen != null) {
                mc.currentScreen.setDesiredCursor(CursorShape.HAND);
            }
        }
    }
}
