package local.aihelper;

/** Минимальный холст для единого меню AiMenuView (Minecraft GuiGraphicsExtractor и Java2D BufferedImage). */
public interface UiCanvas {
	void fill(int x1, int y1, int x2, int y2, int argb);

	void text(String s, int x, int y, int argb);

	void enableScissor(int x1, int y1, int x2, int y2);

	void disableScissor();

	default void nextStratum() {}

	int width(String s);

	String plainSubstrByWidth(String s, int maxWidth);

	String getClipboard();

	void setClipboard(String s);

	default void rounded(int x, int y, int w, int h, int argb) {
		fill(x + 2, y, x + w - 2, y + 1, argb);
		fill(x + 1, y + 1, x + w - 1, y + 2, argb);
		fill(x, y + 2, x + w, y + h - 2, argb);
		fill(x + 1, y + h - 2, x + w - 1, y + h - 1, argb);
		fill(x + 2, y + h - 1, x + w - 2, y + h, argb);
	}

	/** Тонкая скруглённая рамка. */
	default void roundedOutline(int x, int y, int w, int h, int argb) {
		fill(x + 2, y, x + w - 2, y + 1, argb);
		fill(x + 2, y + h - 1, x + w - 2, y + h, argb);
		fill(x, y + 2, x + 1, y + h - 2, argb);
		fill(x + w - 1, y + 2, x + w, y + h - 2, argb);
	}

	/** Плавный вертикальный градиент (в оверлее — Java2D GradientPaint). */
	default void fillGradient(int x, int y, int w, int h, int topArgb, int bottomArgb) {
		int mid = Math.max(1, h / 2);
		fill(x, y, x + w, y + mid, topArgb);
		fill(x, y + mid, x + w, y + h, bottomArgb);
	}
}
