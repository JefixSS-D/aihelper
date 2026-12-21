package local.aihelper;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/**
 * Полностью прозрачный пустой экран внутри Minecraft:
 * освобождает курсор мыши для скрытого оверлея и не рисует НИ ОДНОГО пикселя
 * (без затемнения, размытия и рамок на демке).
 */
public final class StealthCursorScreen extends Screen {
	public StealthCursorScreen() {
		super(Component.empty());
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
		// Ничего не рисуем: игра на демке остаётся полностью чистой.
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
		// Никакого UI внутри окна Minecraft.
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (event.isEscape()) {
			StealthOverlay.close();
			return true;
		}
		if (!Config.get().safe_mode && Keys.open != null && Keys.open.matches(event)) {
			StealthOverlay.close();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void removed() {
		StealthOverlay.onCursorScreenRemoved();
		super.removed();
	}
}
