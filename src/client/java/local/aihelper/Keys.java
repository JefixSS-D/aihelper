package local.aihelper;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

/** Клавиша открытия меню (по умолчанию J) и настраиваемая кнопка возврата из безопасного режима. */
public final class Keys {
	public static KeyMapping open;
	public static KeyMapping demo;
	private static boolean restoreHeld = false;

	private Keys() {}

	public static String restoreKeyLabel() {
		int code = Config.get().restore_key;
		if (code <= 0) return "PageUp + PageDown";
		try {
			return InputConstants.Type.KEYSYM.getOrCreate(code).getDisplayName().getString();
		} catch (Throwable ignored) {
			return "Key " + code;
		}
	}

	static void register() {
		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("aihelper", "main"));
		open = KeyMappingHelper.registerKeyMapping(
			new KeyMapping("key.aihelper.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, category));
		demo = KeyMappingHelper.registerKeyMapping(
			new KeyMapping("key.aihelper.demo", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, category));
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			boolean safe = Config.get().safe_mode;
			while (open.consumeClick()) {
				if (!safe && client.gui.screen() == null) {
					StealthOverlay.openPreferred(client);
				}
			}
			while (demo.consumeClick()) DiscordGuard.toggleManual();
			checkRestoreTrigger(client);
		});
	}

	private static void checkRestoreTrigger(Minecraft client) {
		if (client.getWindow() == null) {
			restoreHeld = false;
			return;
		}
		int code = Config.get().restore_key;
		boolean pressed;
		if (code <= 0) {
			pressed = InputConstants.isKeyDown(client.getWindow(), GLFW.GLFW_KEY_PAGE_UP)
				&& InputConstants.isKeyDown(client.getWindow(), GLFW.GLFW_KEY_PAGE_DOWN);
		} else {
			pressed = InputConstants.isKeyDown(client.getWindow(), code);
		}

		if (pressed && !restoreHeld) {
			if (Config.get().safe_mode) {
				if (client.gui.screen() == null) {
					PanicMode.restore(client);
				}
			} else {
				StealthOverlay.toggle(client);
			}
		}
		restoreHeld = pressed;
	}
}
