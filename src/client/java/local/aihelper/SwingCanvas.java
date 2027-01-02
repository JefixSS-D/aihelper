package local.aihelper;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.Paint;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.Stroke;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.List;

/** Java2D-холст (2× HiDPI) для 1:1 отрисовки AiMenuView в окне оверлея, скрытом от демки. */
public final class SwingCanvas implements UiCanvas {
	public static final int SCALE = 2;
	private static final Font UI_FONT = pickFont();
	private static volatile boolean warmedUp = false;

	/** Тихий фоновый прогрев шрифтов Java2D/DirectWrite, чтобы первое открытие оверлея не лагало. */
	public static void warmup() {
		if (warmedUp) return;
		warmedUp = true;
		try {
			java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
			Graphics2D g2 = img.createGraphics();
			try {
				g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
				g2.setFont(UI_FONT);
				g2.drawString("А✦A", 0, 7);
			} finally {
				g2.dispose();
			}
		} catch (Throwable ignored) {
		}
	}

	private final Graphics2D g;
	private final FontMetrics fm;
	private final List<Shape> clips = new ArrayList<>();

	public SwingCanvas(Graphics2D g) {
		this.g = g;
		this.g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		this.g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		this.g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
		this.g.setFont(UI_FONT);
		this.fm = this.g.getFontMetrics(UI_FONT);
	}

	private static Font pickFont() {
		// Подбираем шрифт с кириллицей, по метрикам близкий к компактному шрифту меню Minecraft.
		String[] prefs = {"Segoe UI", "Inter", "Roboto", "Arial", Font.SANS_SERIF};
		for (String name : prefs) {
			Font f = new Font(name, Font.PLAIN, 15);
			if (f.canDisplay('П') && f.canDisplay('✦')) return f;
		}
		return new Font(Font.SANS_SERIF, Font.PLAIN, 15);
	}

	private static Color color(int argb) {
		return new Color(argb, true);
	}

	@Override
	public void fill(int x1, int y1, int x2, int y2, int argb) {
		int lx = Math.min(x1, x2) * SCALE;
		int ly = Math.min(y1, y2) * SCALE;
		int rw = Math.abs(x2 - x1) * SCALE;
		int rh = Math.abs(y2 - y1) * SCALE;
		if (rw <= 0 || rh <= 0) return;
		g.setColor(color(argb));
		g.fillRect(lx, ly, rw, rh);
	}

	@Override
	public void rounded(int x, int y, int w, int h, int argb) {
		if (w <= 0 || h <= 0) return;
		g.setColor(color(argb));
		int arc = Math.min(Math.min(w, h), h >= 24 ? 10 : 7) * SCALE;
		g.fillRoundRect(x * SCALE, y * SCALE, w * SCALE, h * SCALE, arc, arc);
	}

	@Override
	public void roundedOutline(int x, int y, int w, int h, int argb) {
		if (w <= 1 || h <= 1) return;
		Stroke old = g.getStroke();
		g.setStroke(new BasicStroke(1.25f));
		g.setColor(color(argb));
		int arc = Math.min(Math.min(w, h), h >= 24 ? 10 : 7) * SCALE;
		g.drawRoundRect(x * SCALE, y * SCALE, w * SCALE - 1, h * SCALE - 1, arc, arc);
		g.setStroke(old);
	}

	@Override
	public void fillGradient(int x, int y, int w, int h, int topArgb, int bottomArgb) {
		if (w <= 0 || h <= 0) return;
		Paint old = g.getPaint();
		g.setPaint(new GradientPaint(
			x * SCALE, y * SCALE, color(topArgb),
			x * SCALE, (y + h) * SCALE, color(bottomArgb)));
		g.fillRect(x * SCALE, y * SCALE, w * SCALE, h * SCALE);
		g.setPaint(old);
	}

	@Override
	public void text(String s, int x, int y, int argb) {
		if (s == null || s.isEmpty()) return;
		g.setColor(color(argb));
		// В Minecraft y — верх текста (высота ~8px); смещаем на baseline пропорционально SCALE.
		int baseline = (y + 7) * SCALE;
		g.drawString(s, x * SCALE, baseline);
	}

	@Override
	public void enableScissor(int x1, int y1, int x2, int y2) {
		clips.add(g.getClip());
		int lx = x1 * SCALE;
		int ly = y1 * SCALE;
		int rw = Math.max(0, (x2 - x1) * SCALE);
		int rh = Math.max(0, (y2 - y1) * SCALE);
		g.setClip(new Rectangle(lx, ly, rw, rh));
	}

	@Override
	public void disableScissor() {
		if (!clips.isEmpty()) g.setClip(clips.remove(clips.size() - 1));
		else g.setClip(null);
	}

	@Override
	public int width(String s) {
		if (s == null || s.isEmpty()) return 0;
		return (int) Math.ceil(fm.stringWidth(s) / (double) SCALE);
	}

	@Override
	public String plainSubstrByWidth(String s, int maxWidth) {
		if (s == null || s.isEmpty() || maxWidth <= 0) return "";
		int limitPx = maxWidth * SCALE;
		if (fm.stringWidth(s) <= limitPx) return s;
		int lo = 0, hi = s.length();
		while (lo < hi) {
			int mid = (lo + hi + 1) >>> 1;
			if (fm.stringWidth(s.substring(0, mid)) <= limitPx) lo = mid;
			else hi = mid - 1;
		}
		return s.substring(0, lo);
	}

	@Override
	public String getClipboard() {
		try {
			Object data = Toolkit.getDefaultToolkit().getSystemClipboard().getData(DataFlavor.stringFlavor);
			return data instanceof String s ? s : "";
		} catch (Throwable ignored) {
			return "";
		}
	}

	@Override
	public void setClipboard(String s) {
		try {
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(s == null ? "" : s), null);
		} catch (Throwable ignored) {
		}
	}
}
