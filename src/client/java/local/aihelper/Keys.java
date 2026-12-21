package local.aihelper;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

/** Клавиша открытия меню (по умолчанию J) и безопасная комбинация PageUp + PageDown. */
public final class Keys {
	public static KeyMapping open;
	private static boolean chordHeld = false;

	private Keys() {}

	static void register() {
		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("aihelper", "main"));
		open = KeyMappingHelper.registerKeyMapping(
			new KeyMapping("key.aihelper.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, category));
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			boolean safe = Config.get().safe_mode;
			while (open.consumeClick()) {
				if (!safe && client.gui.screen() == null) {
					client.gui.setScreen(new AiScreen());
				}
			}
			checkSafeChord(client);
		});
	}

	private static void checkSafeChord(Minecraft client) {
		if (client.getWindow() == null) {
			chordHeld = false;
			return;
		}
		boolean both = InputConstants.isKeyDown(client.getWindow(), GLFW.GLFW_KEY_PAGE_UP)
			&& InputConstants.isKeyDown(client.getWindow(), GLFW.GLFW_KEY_PAGE_DOWN);
		if (both && !chordHeld) {
			if (client.gui.screen() == null) {
				client.gui.setScreen(new AiScreen());
			} else if (client.gui.screen() instanceof AiScreen s) {
				s.onClose();
			}
		}
		chordHeld = both;
	}
}
