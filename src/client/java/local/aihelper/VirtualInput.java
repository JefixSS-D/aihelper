package local.aihelper;

import java.awt.event.KeyEvent;
import java.util.function.Consumer;

/** Программное поле ввода для Java2D-оверлея: кириллица, курсор, выделение всего, Ctrl+A/C/V/X, прокрутка и маска пароля. */
public final class VirtualInput implements UiInput {
	private final String hint;
	private final int maxLen;
	private final Consumer<String> onChange;
	private String value;
	private int x, y, w;
	private boolean visible;
	private boolean focused;
	private int cursor;
	private boolean selectAll;
	private boolean lastMasked;

	public VirtualInput(String hint, int maxLen, String initial, Consumer<String> onChange) {
		this.hint = hint == null ? "" : hint;
		this.maxLen = Math.max(1, maxLen);
		this.onChange = onChange;
		this.value = initial == null ? "" : initial;
		if (this.value.length() > this.maxLen) this.value = this.value.substring(0, this.maxLen);
		this.cursor = this.value.length();
	}

	@Override public String getValue() { return value; }

	@Override
	public void setValue(String v) {
		String next = v == null ? "" : v;
		if (next.length() > maxLen) next = next.substring(0, maxLen);
		this.value = next;
		this.cursor = Math.min(cursor, next.length());
		this.selectAll = false;
		if (onChange != null) onChange.accept(this.value);
	}

	@Override public void setX(int x) { this.x = x; }
	@Override public void setY(int y) { this.y = y; }
	@Override public void setWidth(int w) { this.w = w; }
	@Override public void setVisible(boolean v) { this.visible = v; }
	@Override public boolean isVisible() { return visible; }
	@Override public boolean isFocused() { return focused; }

	@Override
	public void setFocused(boolean f) {
		this.focused = f;
		if (!f) this.selectAll = false;
		else this.cursor = Math.min(this.cursor, this.value.length());
	}

	@Override public boolean isVirtual() { return true; }

	@Override
	public void render(UiCanvas g, boolean masked) {
		this.lastMasked = masked;
		if (!visible) return;
		int maxW = Math.max(8, w);
		if (value.isEmpty()) {
			String shownHint = g.plainSubstrByWidth(hint, maxW);
			g.text(shownHint, x, y, 0xFF666B7A);
			if (focused && blink()) g.fill(x, y - 1, x + 1, y + 9, 0xFFE6E6E6);
			return;
		}
		String full = masked ? "*".repeat(value.length()) : value;
		// Выбираем видимое окно вокруг курсора.
		int start = 0;
		int c = Math.max(0, Math.min(cursor, full.length()));
		while (start < c && g.width(full.substring(start, c)) > maxW - 6) start++;
		String shown = g.plainSubstrByWidth(full.substring(start), maxW);
		if (selectAll && focused) {
			int sw = Math.min(maxW, g.width(shown));
			g.fill(x, y - 1, x + sw, y + 9, 0xFF284B7A);
		}
		g.text(shown, x, y, 0xFFE6E6E6);
		if (focused && !selectAll && blink()) {
			int rel = Math.max(0, Math.min(shown.length(), c - start));
			int cx = x + g.width(shown.substring(0, rel));
			g.fill(cx, y - 1, cx + 1, y + 9, 0xFFFFFFFF);
		}
	}

	@Override
	public void onChar(char ch) {
		if (!focused) return;
		if (ch < 32 || ch == 127) return;
		insert(String.valueOf(ch));
	}

	@Override
	public boolean onKey(int code, boolean ctrl, boolean shift, UiCanvas clipboard) {
		if (!focused) return false;
		if (ctrl) {
			if (code == KeyEvent.VK_A) {
				selectAll = !value.isEmpty();
				cursor = value.length();
				return true;
			}
			if (code == KeyEvent.VK_C) {
				if (!lastMasked && clipboard != null && !value.isEmpty()) clipboard.setClipboard(value);
				return true;
			}
			if (code == KeyEvent.VK_X) {
				if (!lastMasked && clipboard != null && !value.isEmpty()) clipboard.setClipboard(value);
				if (selectAll || !value.isEmpty()) {
					value = "";
					cursor = 0;
					selectAll = false;
					if (onChange != null) onChange.accept(value);
				}
				return true;
			}
			if (code == KeyEvent.VK_V) {
				if (clipboard != null) {
					String clip = clipboard.getClipboard();
					if (clip != null && !clip.isEmpty()) {
						clip = clip.replace("\r", "").replace("\n", " ");
						insert(clip);
					}
				}
				return true;
			}
		}
		switch (code) {
			case KeyEvent.VK_BACK_SPACE -> {
				if (selectAll) {
					value = "";
					cursor = 0;
					selectAll = false;
					if (onChange != null) onChange.accept(value);
				} else if (cursor > 0) {
					value = value.substring(0, cursor - 1) + value.substring(cursor);
					cursor--;
					if (onChange != null) onChange.accept(value);
				}
				return true;
			}
			case KeyEvent.VK_DELETE -> {
				if (selectAll) {
					value = "";
					cursor = 0;
					selectAll = false;
					if (onChange != null) onChange.accept(value);
				} else if (cursor < value.length()) {
					value = value.substring(0, cursor) + value.substring(cursor + 1);
					if (onChange != null) onChange.accept(value);
				}
				return true;
			}
			case KeyEvent.VK_LEFT -> {
				selectAll = false;
				if (cursor > 0) cursor--;
				return true;
			}
			case KeyEvent.VK_RIGHT -> {
				selectAll = false;
				if (cursor < value.length()) cursor++;
				return true;
			}
			case KeyEvent.VK_HOME -> {
				selectAll = false;
				cursor = 0;
				return true;
			}
			case KeyEvent.VK_END -> {
				selectAll = false;
				cursor = value.length();
				return true;
			}
			default -> {
				return false;
			}
		}
	}

	private void insert(String txt) {
		if (selectAll) {
			value = "";
			cursor = 0;
			selectAll = false;
		}
		int room = maxLen - value.length();
		if (room <= 0) return;
		if (txt.length() > room) txt = txt.substring(0, room);
		value = value.substring(0, cursor) + txt + value.substring(cursor);
		cursor += txt.length();
		if (onChange != null) onChange.accept(value);
	}

	private static boolean blink() {
		return (System.currentTimeMillis() / 500L) % 2L == 0L;
	}
}
