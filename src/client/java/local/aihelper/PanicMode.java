package local.aihelper;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Полное отключение мода по кнопке (безопасный режим):
 * - выключает мод и скрывает UI (кнопку в чате, обычную клавишу, тосты, звуки),
 * - удаляет все прошлые сообщения мода ([AI] ...) из истории игрового чата,
 * - возвращает всё обратно только по заданной в настройках кнопке (по умолчанию PageUp + PageDown).
 */
public final class PanicMode {
	private PanicMode() {}

	/** Вырубает мод, чистит прошлые сообщения мода из чата и сразу закрывает меню. */
	public static void activate() {
		Config cfg = Config.get();
		cfg.enabled = false;
		cfg.safe_mode = true;
		Config.save();

		Toasts.clear();
		Updater.clearPendingChat();

		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				purgeModMessagesFromChat(mc);
				StealthOverlay.close();
				if (mc.gui.screen() instanceof AiScreen) {
					mc.gui.setScreen(null);
				}
			});
		}
	}

	/** Возвращает мод обратно (вызывается по заданной в настройках клавише возврата). */
	public static void restore(Minecraft mc) {
		Config cfg = Config.get();
		cfg.safe_mode = false;
		cfg.enabled = true;
		Config.save();
		if (mc != null) {
			StealthOverlay.openPreferred(mc);
		}
	}

	/**
	 * Удаляет из истории чата Minecraft только сообщения с префиксом мода ([AI] ),
	 * не затрагивая обычные сообщения игроков и сервера.
	 */
	public static int purgeModMessagesFromChat(Minecraft mc) {
		if (mc == null || mc.gui == null) return 0;
		try {
			ChatComponent chat = mc.gui.getChat();
			if (chat == null) return 0;

			int removed = 0;
			boolean touchedFull = false;
			Field[] fields = chat.getClass().getDeclaredFields();

			// Сначала чистим основной список сообщений (GuiMessage).
			for (Field f : fields) {
				if (!List.class.isAssignableFrom(f.getType())) continue;
				f.setAccessible(true);
				Object val = f.get(chat);
				if (!(val instanceof List<?> rawList) || rawList.isEmpty()) continue;

				Object sample = rawList.get(0);
				if (sample == null) continue;
				if (isGuiMessage(sample)) {
					int before = rawList.size();
					rawList.removeIf(PanicMode::isModGuiMessage);
					int diff = before - rawList.size();
					if (diff > 0) {
						removed += diff;
						touchedFull = true;
					}
				}
			}

			// Перестраиваем перенесённые строки (trimmedMessages), чтобы исчезли и 2-3 строки длинных сообщений.
			boolean refreshed = false;
			if (touchedFull) {
				refreshed = invokeRefresh(chat);
			}

			// Запасная чистка видимых строк (GuiMessage.Line), если метод обновления не нашёлся.
			if (!refreshed) {
				for (Field f : fields) {
					if (!List.class.isAssignableFrom(f.getType())) continue;
					f.setAccessible(true);
					Object val = f.get(chat);
					if (!(val instanceof List<?> rawList) || rawList.isEmpty()) continue;
					Object sample = rawList.get(0);
					if (sample == null || isGuiMessage(sample)) continue;
					if (hasFormattedContent(sample)) {
						int before = rawList.size();
						rawList.removeIf(PanicMode::isModLine);
						removed += before - rawList.size();
					}
				}
			}
			return removed;
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("Не удалось очистить сообщения мода из чата: {}", t.toString());
			return 0;
		}
	}

	private static boolean invokeRefresh(ChatComponent chat) {
		for (String name : new String[] {"refreshTrimmedMessages", "rescaleChat"}) {
			try {
				Method m = chat.getClass().getDeclaredMethod(name);
				m.setAccessible(true);
				m.invoke(chat);
				return true;
			} catch (NoSuchMethodException ignored) {
			} catch (Throwable t) {
				AiHelperClient.LOG.warn("Chat refresh {} failed: {}", name, t.toString());
			}
		}
		return false;
	}

	private static boolean isGuiMessage(Object obj) {
		try {
			Method m = obj.getClass().getMethod("content");
			return Component.class.isAssignableFrom(m.getReturnType());
		} catch (NoSuchMethodException e) {
			return false;
		}
	}

	private static boolean hasFormattedContent(Object obj) {
		try {
			Method m = obj.getClass().getMethod("content");
			return FormattedCharSequence.class.isAssignableFrom(m.getReturnType());
		} catch (NoSuchMethodException e) {
			return false;
		}
	}

	private static boolean isModGuiMessage(Object obj) {
		if (obj == null) return false;
		try {
			Method m = obj.getClass().getMethod("content");
			Object c = m.invoke(obj);
			if (c instanceof Component comp) {
				String s = comp.getString();
				return s.startsWith(ChatListener.MARK) || s.stripLeading().startsWith(ChatListener.MARK);
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	private static boolean isModLine(Object obj) {
		if (obj == null) return false;
		try {
			Method m = obj.getClass().getMethod("content");
			Object c = m.invoke(obj);
			if (c instanceof FormattedCharSequence seq) {
				StringBuilder sb = new StringBuilder();
				seq.accept((idx, style, codePoint) -> {
					if (sb.length() < 32) sb.appendCodePoint(codePoint);
					return sb.length() < 32;
				});
				String s = sb.toString();
				return s.startsWith(ChatListener.MARK) || s.stripLeading().startsWith(ChatListener.MARK);
			}
		} catch (Throwable ignored) {
		}
		return false;
	}
}
