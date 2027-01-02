package local.aihelper;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

/** Внутриигровой экран EvoAIChatHelper: тонкая обёртка вокруг единого AiMenuView с нативными EditBox. */
public final class AiScreen extends Screen {
	private final Font fnt = Minecraft.getInstance().font;
	private final AiMenuView view;

	public AiScreen() {
		super(Component.literal("EvoAIChatHelper"));
		this.view = new AiMenuView(this::createBox, this::onClose, this::focusInput, false);
	}

	static int[] themeColors() {
		return AiMenuView.themeColors();
	}

	private UiInput createBox(String hint, int max, String value, Consumer<String> onChange) {
		EditBox b = new EditBox(fnt, 0, 0, 100, 10, Component.literal(hint));
		b.setMaxLength(max);
		b.setBordered(false);
		b.setHint(Component.literal(hint));
		b.setValue(value == null ? "" : value);
		b.setResponder(onChange);
		b.visible = false;
		this.addRenderableWidget(b);
		return new McInput(b);
	}

	private void focusInput(UiInput u) {
		if (u == null) {
			this.setFocused(null);
		} else if (u.nativeHandle() instanceof EditBox b) {
			this.setFocused(b);
		}
	}

	@Override
	protected void init() {
		view.init(this.width, this.height);
	}

	@Override
	public void removed() {
		view.removed();
		super.removed();
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
		// Мгновенно гасим пиксели обычного меню на первом же кадре при старте демки/OBS, не дожидаясь mc.execute и очистки чата.
		if (DiscordGuard.isSharing()) return;
		view.render(new McCanvas(g, fnt), mx, my, delta, () -> super.extractRenderState(g, mx, my, delta));
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (view.mouseClicked(event.x(), event.y(), event.button())) return true;
		double my = event.y();
		if (!AuthManager.isLocked() && (my < view.viewY() || my >= view.viewY() + view.viewH())) return false;
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		if (view.mouseDragged(event.y())) return true;
		return super.mouseDragged(event, dx, dy);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		view.mouseReleased();
		return super.mouseReleased(event);
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
		return view.mouseScrolled(vertical);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		boolean matchesOpen = Keys.open != null && Keys.open.matches(event);
		if (view.keyPressed(event.key(), event.isEscape(), matchesOpen)) return true;
		return super.keyPressed(event);
	}

	private static final class McCanvas implements UiCanvas {
		private final GuiGraphicsExtractor g;
		private final Font fnt;

		McCanvas(GuiGraphicsExtractor g, Font fnt) {
			this.g = g;
			this.fnt = fnt;
		}

		@Override
		public void fill(int x1, int y1, int x2, int y2, int argb) {
			g.fill(x1, y1, x2, y2, argb);
		}

		@Override
		public void text(String s, int x, int y, int argb) {
			g.text(fnt, s, x, y, argb, false);
		}

		@Override
		public void enableScissor(int x1, int y1, int x2, int y2) {
			g.enableScissor(x1, y1, x2, y2);
		}

		@Override
		public void disableScissor() {
			g.disableScissor();
		}

		@Override
		public void nextStratum() {
			g.nextStratum();
		}

		@Override
		public int width(String s) {
			return fnt.width(s);
		}

		@Override
		public String plainSubstrByWidth(String s, int maxWidth) {
			return fnt.plainSubstrByWidth(s, maxWidth);
		}

		@Override
		public String getClipboard() {
			return Minecraft.getInstance().keyboardHandler.getClipboard();
		}

		@Override
		public void setClipboard(String s) {
			Minecraft.getInstance().keyboardHandler.setClipboard(s);
		}
	}

	private static final class McInput implements UiInput {
		private final EditBox b;

		McInput(EditBox b) {
			this.b = b;
		}

		@Override public String getValue() { return b.getValue(); }
		@Override public void setValue(String v) { b.setValue(v); }
		@Override public void setX(int x) { b.setX(x); }
		@Override public void setY(int y) { b.setY(y); }
		@Override public void setWidth(int w) { b.setWidth(w); }
		@Override public void setVisible(boolean v) { b.visible = v; }
		@Override public boolean isVisible() { return b.visible; }
		@Override public boolean isFocused() { return b.isFocused(); }
		@Override public void setFocused(boolean f) { b.setFocused(f); }
		@Override public Object nativeHandle() { return b; }
	}
}
