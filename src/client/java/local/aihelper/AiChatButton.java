package local.aihelper;

import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Красивая кнопка открытия EvoAIChatHelper в правом верхнем углу чата: тема, счётчик готовых ответов, DND и статус обновлений. */
public final class AiChatButton {
	private static final int H = 18;
	private static final int TOP = 4;
	private static final int MARGIN = 6;

	private AiChatButton() {}

	public static void attach(Minecraft client, Screen screen, int scaledWidth) {
		if (Config.get().safe_mode) return;
		int initW = measureWidth(client.font, ChatListener.readyCount());
		int initX = scaledWidth - initW - MARGIN;
		// Нативный Button обеспечивает клик и фокус; его прямоугольник целиком перекрыт кастомной пилюлей ниже.
		Button hitbox = Button.builder(Component.empty(), b -> {
				if (!Config.get().safe_mode) StealthOverlay.openPreferred(client);
			})
			.pos(initX + 1, TOP + 1)
			.size(Math.max(20, initW - 2), H - 2)
			.build();
		Screens.getWidgets(screen).add(hitbox);

		ScreenEvents.afterExtract(screen).register((s, g, mx, my, delta) -> {
			if (Config.get().safe_mode) {
				hitbox.visible = false;
				hitbox.active = false;
				return;
			}
			hitbox.visible = true;
			hitbox.active = true;
			g.nextStratum();
			render(g, client.font, hitbox, mx, my, s.width);
		});
	}

	private static int measureWidth(Font font, int ready) {
		int labelW = font.width("✦ ") + font.width("AI");
		if (ready > 0) {
			String badge = ready > 99 ? "99+" : Integer.toString(ready);
			return 7 + labelW + 5 + Math.max(11, font.width(badge) + 6) + 5;
		}
		return 7 + labelW + 5 + 5 + 6;
	}

	private static void render(GuiGraphicsExtractor g, Font font, Button hitbox, int mx, int my, int screenWidth) {
		Config cfg = Config.get();
		int[] theme = AiScreen.themeColors();
		int accent = theme[0];
		int accentText = theme[2];
		int selectedBg = theme[3];

		boolean locked = AuthManager.isLocked();
		int ready = locked ? 0 : ChatListener.readyCount();
		int w = measureWidth(font, ready);
		int x = screenWidth - w - MARGIN;
		int y = TOP;
		hitbox.setX(x + 1);
		hitbox.setY(y + 1);
		hitbox.setWidth(Math.max(20, w - 2));

		boolean hover = mx >= x && mx < x + w && my >= y && my < y + H;
		boolean updateReady = Updater.hasUpdate() || Updater.hasStaged();

		int border = locked ? 0xFFE09F3E
			: !cfg.enabled ? 0xFFB84C52
			: hover ? accent
			: ready > 0 ? mixAlpha(accent, 0xCC)
			: cfg.dnd ? 0xFF3E414C
			: 0xFF2D3140;
		int topFill = hover ? mixAlpha(selectedBg, 0xF8) : 0xF21D202A;
		int botFill = hover ? mixAlpha(selectedBg, 0xFA) : 0xF412141B;

		// Лёгкая тень + скруглённая рамка + двухтоновая подложка + блик сверху.
		rounded(g, x, y + 1, w, H, 0x66000000);
		rounded(g, x, y, w, H, border);
		g.fill(x + 2, y + 1, x + w - 2, y + H / 2, topFill);
		g.fill(x + 1, y + 2, x + w - 1, y + H / 2, topFill);
		g.fill(x + 1, y + H / 2, x + w - 1, y + H - 2, botFill);
		g.fill(x + 2, y + H - 2, x + w - 2, y + H - 1, botFill);
		g.fill(x + 3, y + 1, x + w - 3, y + 2, hover ? 0x45FFFFFF : 0x22FFFFFF);

		// Иконка и надпись.
		int tx = x + 7;
		int ty = y + (H - 8) / 2 + 1;
		int starColor = locked ? 0xFFE0C040 : !cfg.enabled ? 0xFFF0666A : cfg.dnd ? 0xFF7D8291 : accentText;
		g.text(font, "✦", tx, ty, starColor, false);
		g.text(font, "AI", tx + font.width("✦ "), ty, hover ? 0xFFFFFFFF : (cfg.dnd ? 0xFFB0B4BE : 0xFFEAECEF), false);

		// Справа: счётчик готовых ответов либо компактный индикатор состояния.
		// Справа: замок (если заблокирован), счётчик готовых ответов либо индикатор состояния.
		if (locked) {
			int lx = x + w - 10;
			int ly = y + 6;
			g.fill(lx + 1, ly, lx + 4, ly + 1, 0xFFE0C040);
			g.fill(lx + 1, ly + 1, lx + 2, ly + 3, 0xFFE0C040);
			g.fill(lx + 3, ly + 1, lx + 4, ly + 3, 0xFFE0C040);
			g.fill(lx, ly + 3, lx + 5, ly + 7, 0xFFE0C040);
		} else if (ready > 0) {
			String badge = ready > 99 ? "99+" : Integer.toString(ready);
			int bw = Math.max(11, font.width(badge) + 6);
			int bx = x + w - bw - 4;
			int by = y + 3;
			int bh = H - 6;
			rounded(g, bx, by, bw, bh, hover ? theme[1] : accent);
			g.text(font, badge, bx + (bw - font.width(badge)) / 2, by + (bh - 8) / 2 + 1, 0xFFFFFFFF, false);
		} else {
			int dot = !cfg.enabled ? 0xFFF0666A
				: cfg.dnd ? 0xFF7D8291
				: cfg.auto() ? 0xFFE0C040
				: 0xFF55D47C;
			int dx = x + w - 10;
			int dy = y + 7;
			g.fill(dx, dy, dx + 4, dy + 4, dot);
			g.fill(dx + 1, dy - 1, dx + 3, dy + 5, dot);
			g.fill(dx - 1, dy + 1, dx + 5, dy + 3, dot);
		}

		// Маленькая точка в правом верхнем углу кнопки, если доступно или подготовлено обновление.
		if (updateReady) {
			int uColor = Updater.hasStaged() ? 0xFF55D47C : 0xFFE0C040;
			int ux = x + w - 3;
			int uy = y - 1;
			g.fill(ux - 1, uy - 1, ux + 3, uy + 3, 0xFF0E0F14);
			g.fill(ux, uy, ux + 2, uy + 2, uColor);
		}

		if (hover) {
			String tip = locked ? "EvoAIChatHelper · нужен пароль устройства"
				: !cfg.enabled ? "EvoAIChatHelper · выключен"
				: ready > 0 ? "EvoAIChatHelper · готово: " + ready
				: cfg.dnd ? "EvoAIChatHelper · тихо (DND)"
				: cfg.auto() ? "EvoAIChatHelper · авто"
				: "EvoAIChatHelper · подсказки";
			if (Updater.hasStaged()) tip += " · обнова готова";
			else if (Updater.hasUpdate()) tip += " · есть v" + Updater.latestVersion();
			int tw = font.width(tip) + 10;
			int tipX = Math.max(4, Math.min(screenWidth - tw - 4, x + w - tw));
			int tipY = y + H + 3;
			rounded(g, tipX, tipY, tw, 14, 0xF0111319);
			g.fill(tipX + 2, tipY, tipX + tw - 2, tipY + 1, border);
			g.text(font, tip, tipX + 5, tipY + 3, 0xFFDCE0EA, false);
		}
	}

	private static int mixAlpha(int rgb, int alphaByte) {
		return (rgb & 0x00FFFFFF) | ((alphaByte & 0xFF) << 24);
	}

	private static void rounded(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
		g.fill(x + 2, y, x + w - 2, y + 1, color);
		g.fill(x + 1, y + 1, x + w - 1, y + 2, color);
		g.fill(x, y + 2, x + w, y + h - 2, color);
		g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
		g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
	}
}
