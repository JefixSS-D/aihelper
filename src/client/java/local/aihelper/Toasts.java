package local.aihelper;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.ArrayList;
import java.util.List;

/** Уведомления в правом верхнем углу. Всё вызывается из главного потока. */
public final class Toasts {
	private record Toast(String title, String text, int color, long until) {}

	private static final List<Toast> LIST = new ArrayList<>();

	private Toasts() {}

	public enum Kind { QUESTION, PROBLEM, ERROR, LEARNING }

	public static void clear() {
		LIST.clear();
	}

	public static void add(Kind kind, String title, String text, int color) {
		Config cfg = Config.get();
		Tg.forward(kind, title, text);
		boolean hideForCapture = cfg.hide_on_capture && (!cfg.stealth_only_on_share || DiscordGuard.isSharing());
		if (cfg.safe_mode || hideForCapture || cfg.dnd || DiscordGuard.isSharing()) return;
		switch (kind) {
			case QUESTION -> Sounds.play(Sounds.Kind.QUESTION);
			case PROBLEM -> Sounds.play(Sounds.Kind.PROBLEM);
			case ERROR -> Sounds.play(Sounds.Kind.ERROR);
			default -> { }
		}
		if (!cfg.notifications) return;
		boolean on = switch (kind) {
			case QUESTION -> cfg.notify_questions;
			case PROBLEM -> cfg.notify_problems;
			case ERROR -> cfg.notify_errors;
			case LEARNING -> cfg.notify_learning;
		};
		if (!on) return;
		LIST.add(new Toast(title, text == null ? "" : text, color, System.currentTimeMillis() + 7000));
		while (LIST.size() > 4) LIST.remove(0);
	}

	public static void render(GuiGraphicsExtractor g) {
		Config cfg = Config.get();
		boolean hideForCapture = cfg.hide_on_capture && (!cfg.stealth_only_on_share || DiscordGuard.isSharing());
		if (cfg.safe_mode || hideForCapture) {
			LIST.clear();
			return;
		}
		if (LIST.isEmpty()) return;
		long now = System.currentTimeMillis();
		LIST.removeIf(t -> t.until() < now);
		Minecraft mc = Minecraft.getInstance();
		Font font = mc.font;
		int w = 180;
		int corner = Config.get().toast_corner;
		boolean left = corner == 1 || corner == 3;
		boolean bottom = corner >= 2;
		int x = left ? 4 : mc.getWindow().getGuiScaledWidth() - w - 4;
		int y = bottom ? mc.getWindow().getGuiScaledHeight() - 30 : 24;
		for (Toast t : LIST) {
			List<String> lines = new ArrayList<>();
			String rest = t.text();
			while (!rest.isEmpty() && lines.size() < 3) {
				String part = font.plainSubstrByWidth(rest, w - 14);
				if (part.isEmpty()) break;
				lines.add(part);
				rest = rest.substring(part.length()).trim();
			}
			int h = 18 + lines.size() * 10;
			if (bottom) y -= h + 4;
			g.fill(x, y, x + w, y + h, 0xF0141414);
			g.fill(x, y, x + 3, y + h, t.color());
			g.text(font, t.title(), x + 8, y + 5, t.color(), false);
			int ly = y + 16;
			for (String line : lines) {
				g.text(font, line, x + 8, ly, 0xFFCCCCCC, false);
				ly += 10;
			}
			if (!bottom) y += h + 4;
		}
	}
}
