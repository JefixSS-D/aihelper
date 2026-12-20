package local.aihelper;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

/** Клавиша открытия меню. Меняется в меню мода или в «Управление» (по умолчанию J). */
public final class Keys {
	public static KeyMapping open;

	private Keys() {}

	static void register() {
		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("aihelper", "main"));
		open = KeyMappingHelper.registerKeyMapping(
			new KeyMapping("key.aihelper.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, category));
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (open.consumeClick()) {
				if (client.gui.screen() == null) client.gui.setScreen(new AiScreen());
			}
		});
	}
}
