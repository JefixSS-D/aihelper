package local.aihelper;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AiHelperClient implements ClientModInitializer {
	public static final Logger LOG = LoggerFactory.getLogger("aihelper");

	@Override
	public void onInitializeClient() {
		Config.load();
		Stats.load();
		net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
			Tg.goodbye();
			Updater.onStopping();
		});
		Gaps.load();
		Tg.start();
		Keys.register();
		Knowledge.load();
		Updater.start();

		// Сообщения сервера (плагины чата) приходят как "game", обычный чат - как "chat".
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) ChatListener.onLine(message);
		});
		ClientReceiveMessageEvents.CHAT.register((message, signed, sender, bound, timestamp) ->
			ChatListener.onLine(message));

		ClientSendMessageEvents.COMMAND.register(Learner::onCommand);
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			Learner.tick();
			Updater.tick();
		});
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("aihelper", "toasts"), (graphics, delta) -> {
			if (Minecraft.getInstance().gui.screen() == null) Toasts.render(graphics);
		});

		// Кнопка «AI» в правом верхнем углу экрана чата открывает меню.
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			ScreenEvents.afterExtract(screen).register((s, graphics, mouseX, mouseY, delta) -> {
				graphics.nextStratum();
				Toasts.render(graphics);
			});
			if (screen instanceof ChatScreen) {
				Screens.getWidgets(screen).add(
					Button.builder(Component.literal("✦ AI"), b -> client.gui.setScreen(new AiScreen()))
						.pos(scaledWidth - 40, 4)
						.size(36, 16)
						.build());
			}
		});
		LOG.info("AI Helper v{} загружен. Конфиг: {}", Updater.currentVersion(), Config.dir());
	}
}
