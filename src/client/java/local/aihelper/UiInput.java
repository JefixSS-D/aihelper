package local.aihelper;

import java.util.function.Consumer;

/** Унифицированное поле ввода для единого меню (EditBox в Minecraft / VirtualInput в скрытом оверлее). */
public interface UiInput {
	String getValue();

	void setValue(String v);

	void setX(int x);

	void setY(int y);

	void setWidth(int w);

	void setVisible(boolean v);

	boolean isVisible();

	boolean isFocused();

	void setFocused(boolean f);

	default boolean isVirtual() { return false; }

	default void render(UiCanvas g, boolean masked) {}

	default void onChar(char c) {}

	default boolean onKey(int awtKeyCode, boolean ctrl, boolean shift, UiCanvas clipboard) { return false; }

	default Object nativeHandle() { return null; }

	@FunctionalInterface
	interface Factory {
		UiInput create(String hint, int maxLen, String initial, Consumer<String> onChange);
	}
}
