package local.aihelper;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.regex.Pattern;

/**
 * Полное отключение мода по кнопке (безопасный режим):
 * - выключает мод и скрывает UI (кнопку в чате, обычную клавишу, тосты, звуки),
 * - удаляет все прошлые сообщения мода ([AI] ...) из истории игрового чата
 *   (включая сообщения с префиксом времени от EvoChatPlus и длинную историю More Chat History),
 * - возвращает всё обратно только по заданной в настройках кнопке (по умолчанию PageUp + PageDown).
 */
public final class PanicMode {
	/** Удаляет §-коды форматирования (включая hex-цвета Minecraft). */
	private static final Pattern FORMAT_CODES = Pattern.compile("(?i)§[0-9a-fk-orx]");
	/** Удаляет ведущие метки времени вида "15:46:37 ", "[15:46:37] ", "(15:46) ". */
	private static final Pattern LEADING_TIME = Pattern.compile("^(?:\\s*[\\[(]?\\d{1,2}:\\d{2}(?::\\d{2})?[\\])]?\\s+)+");
	/** Невидимые символы, которые моды чата могут добавлять перед префиксом. */
	private static final Pattern INVISIBLE = Pattern.compile("[\\u200B-\\u200F\\uFEFF]");

	private static final int MAX_TRACKED = 512;
	private static final Deque<String> SENT_HISTORY = new ConcurrentLinkedDeque<>();
	private static final Set<String> SENT_SET = ConcurrentHashMap.newKeySet();
	private static final Map<Class<?>, Accessor> ACCESSOR_CACHE = new ConcurrentHashMap<>();

	private record Accessor(Method contentMethod, Field contentField, Method endOfEntryMethod, Field endOfEntryField, int kind) {
		// kind: 0 = none, 1 = Component, 2 = FormattedCharSequence, 3 = String
	}

	private PanicMode() {}

	/** Запоминает текст сообщения мода, отправленного локально в чат (для надёжной очистки при любых обёртках). */
	public static void recordSent(Component c) {
		if (c == null) return;
		String norm = normalize(c.getString());
		if (norm.length() < 8) return;
		if (SENT_SET.add(norm)) {
			SENT_HISTORY.addLast(norm);
			while (SENT_HISTORY.size() > MAX_TRACKED) {
				String old = SENT_HISTORY.pollFirst();
				if (old != null) SENT_SET.remove(old);
			}
		}
	}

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
	 * Удаляет из истории чата Minecraft и совместимых модов чата (More Chat History, EvoChatPlus и т.п.)
	 * только сообщения мода ([AI] ...), в том числе с префиксом времени ("15:46:37 [AI] ...").
	 */
	public static int purgeModMessagesFromChat(Minecraft mc) {
		if (mc == null || mc.gui == null) return 0;
		try {
			Set<Object> visitedObjects = Collections.newSetFromMap(new IdentityHashMap<>());
			Set<Object> visitedCollections = Collections.newSetFromMap(new IdentityHashMap<>());
			List<Object> chatTargets = new ArrayList<>();
			collectChatTargets(mc.gui, chatTargets, visitedObjects, 0);

			int removedFull = 0;
			int removedLines = 0;
			int listsScanned = 0;
			boolean refreshedAny = false;
			List<String> targetNames = new ArrayList<>();

			// 1. Сначала чистим все списки полных сообщений (GuiMessage / Component / String).
			for (Object target : chatTargets) {
				targetNames.add(target.getClass().getSimpleName());
				List<Object> nestedHolders = new ArrayList<>();
				nestedHolders.add(target);
				collectExtraMessageHolders(target, nestedHolders, visitedObjects, 0);

				for (Object holder : nestedHolders) {
					int[] res = cleanCollectionsOn(holder, visitedCollections, true, false);
					removedFull += res[0];
					listsScanned += res[2];
				}
			}

			// 2. Перестраиваем перенесённые строки (trimmedMessages / rescaleChat), чтобы убрать переносы.
			for (Object target : chatTargets) {
				if (invokeRefresh(target)) {
					refreshedAny = true;
				}
			}

			// 3. Также чистим списки готовых визуальных строк (GuiMessage.Line / FormattedCharSequence),
			//    чтобы гарантированно убрать сообщения из отдельных вкладок/панелей модов (например, EvoChatPlus).
			visitedCollections.clear();
			for (Object target : chatTargets) {
				List<Object> nestedHolders = new ArrayList<>();
				nestedHolders.add(target);
				Set<Object> localVisited = Collections.newSetFromMap(new IdentityHashMap<>());
				collectExtraMessageHolders(target, nestedHolders, localVisited, 0);

				for (Object holder : nestedHolders) {
					int[] res = cleanCollectionsOn(holder, visitedCollections, false, true);
					removedLines += res[1];
				}
			}

			AiHelperClient.LOG.info(
				"Chat purge: targets={}, lists={}, removedFull={}, removedLines={}, refreshed={}, classes={}",
				chatTargets.size(), listsScanned, removedFull, removedLines, refreshedAny, targetNames);
			return removedFull + removedLines;
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("Не удалось очистить сообщения мода из чата: {}", t.toString());
			return 0;
		}
	}

	private static void collectChatTargets(Object root, List<Object> out, Set<Object> visited, int depth) {
		if (root == null || depth > 2 || !visited.add(root)) return;

		if (isChatObject(root)) {
			out.add(root);
		}

		// Прямые методы chat() / getChat() по всей иерархии классов.
		for (Class<?> cls = root.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
			for (Method m : cls.getDeclaredMethods()) {
				if (m.getParameterCount() != 0) continue;
				String mn = m.getName().toLowerCase(Locale.ROOT);
				if (mn.equals("chat") || mn.equals("getchat") || mn.equals("getchathud") || mn.equals("chathud")) {
					try {
						m.setAccessible(true);
						Object res = m.invoke(root);
						if (res != null && isChatObject(res) && visited.add(res)) {
							out.add(res);
						}
					} catch (Throwable ignored) {
					}
				}
			}
			// Поля на mc.gui / ChatComponent (включая поля, добавленные миксинами EvoChatPlus / More Chat History).
			for (Field f : cls.getDeclaredFields()) {
				if (f.getType().isPrimitive()) continue;
				String tn = f.getType().getName();
				String fn = f.getName().toLowerCase(Locale.ROOT);
				boolean interesting = fn.contains("chat") || fn.contains("evo") || fn.contains("history")
					|| tn.toLowerCase(Locale.ROOT).contains("chat") || tn.toLowerCase(Locale.ROOT).contains("evo");
				if (shouldSkipType(tn) && !interesting) continue;
				try {
					f.setAccessible(true);
					Object v = Modifier.isStatic(f.getModifiers()) ? f.get(null) : f.get(root);
					if (v == null) continue;
					if (isChatObject(v)) {
						if (visited.add(v)) out.add(v);
					} else if (depth < 2 && (interesting || tn.startsWith("net.minecraft.client.gui"))) {
						if (!isUiLeaf(tn)) {
							collectChatTargets(v, out, visited, depth + 1);
						}
					}
				} catch (Throwable ignored) {
				}
			}
		}
	}

	private static void collectExtraMessageHolders(Object root, List<Object> out, Set<Object> visited, int depth) {
		if (root == null || depth > 2 || !visited.add(root)) return;
		for (Class<?> cls = root.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
			for (Field f : cls.getDeclaredFields()) {
				if (f.getType().isPrimitive()) continue;
				String fn = f.getName().toLowerCase(Locale.ROOT);
				String tn = f.getType().getName();
				String tl = tn.toLowerCase(Locale.ROOT);
				try {
					f.setAccessible(true);
					Object v = Modifier.isStatic(f.getModifiers()) ? f.get(null) : f.get(root);
					if (v == null) continue;

					if (v instanceof Map<?, ?> map) {
						boolean chatMap = fn.contains("chat") || fn.contains("msg") || fn.contains("message")
							|| fn.contains("tab") || fn.contains("line") || fn.contains("history") || fn.contains("panel")
							|| fn.contains("channel") || fn.contains("window") || fn.contains("evo")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("chat")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("evo");
						if (chatMap) {
							for (Object val : map.values()) {
								if (val != null && !(val instanceof Collection<?>)) {
									if (!shouldSkipType(val.getClass().getName()) && !isUiLeaf(val.getClass().getName())) {
										if (visited.add(val)) {
											out.add(val);
											collectExtraMessageHolders(val, out, visited, depth + 1);
										}
									}
								}
							}
						}
						continue;
					}
					if (v instanceof Collection<?> col) {
						// Вдруг это список вкладок (List<ChatTab>), каждая из которых держит свой список сообщений.
						if (depth < 2 && !col.isEmpty()) {
							int checked = 0;
							for (Object elem : col) {
								if (elem == null) continue;
								String el = elem.getClass().getName().toLowerCase(Locale.ROOT);
								if (el.contains("tab") || el.contains("channel") || el.contains("window")
									|| el.contains("panel") || el.contains("evochat") || el.contains("chatholder")) {
									if (visited.add(elem)) {
										out.add(elem);
										collectExtraMessageHolders(elem, out, visited, depth + 1);
									}
								}
								if (++checked >= 12) break;
							}
						}
						continue;
					}
					if (shouldSkipType(tn) || isUiLeaf(tn)) continue;
					if (depth < 2 && (fn.contains("chat") || fn.contains("evo") || fn.contains("tab")
						|| fn.contains("history") || fn.contains("buffer") || fn.contains("store")
						|| tl.contains("evochat") || tl.contains("chatplus") || tl.contains("morechat")
						|| tl.contains("chathistory") || tl.contains("chatcomponent"))) {
						if (visited.add(v)) {
							out.add(v);
							collectExtraMessageHolders(v, out, visited, depth + 1);
						}
					}
				} catch (Throwable ignored) {
				}
			}
		}
	}

	private static boolean shouldSkipType(String tn) {
		return tn.startsWith("java.") || tn.startsWith("javax.") || tn.startsWith("sun.")
			|| tn.startsWith("jdk.") || tn.startsWith("org.slf4j.") || tn.startsWith("org.apache.")
			|| tn.startsWith("com.google.") || tn.startsWith("io.netty.") || tn.startsWith("it.unimi.")
			|| tn.startsWith("org.lwjgl.") || tn.startsWith("local.aihelper.");
	}

	private static boolean isUiLeaf(String tn) {
		return tn.equals("net.minecraft.client.gui.Font")
			|| tn.contains("Texture") || tn.contains("EditBox") || tn.contains("Screen")
			|| tn.contains("PoseStack") || tn.contains("KeyMapping") || tn.contains("Minecraft");
	}

	private static boolean isChatObject(Object obj) {
		String name = obj.getClass().getName().toLowerCase(Locale.ROOT);
		if (name.contains("chatcomponent") || name.contains("chathud") || name.contains("evochat")
			|| name.contains("chatmanager") || name.contains("chathistory") || name.contains("morechat")) {
			return true;
		}
		for (Class<?> cls = obj.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
			for (Field f : cls.getDeclaredFields()) {
				String fn = f.getName();
				if (fn.equals("allMessages") || fn.equals("trimmedMessages")) return true;
			}
		}
		return false;
	}

	/**
	 * @return int[3]: {removedFull, removedLines, listsScanned}
	 */
	private static int[] cleanCollectionsOn(Object owner, Set<Object> visitedCols, boolean cleanFull, boolean cleanLines) {
		int removedFull = 0;
		int removedLines = 0;
		int listsScanned = 0;

		for (Class<?> cls = owner.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
			for (Field f : cls.getDeclaredFields()) {
				if (f.getType().isPrimitive()) continue;
				if (!Collection.class.isAssignableFrom(f.getType()) && !Map.class.isAssignableFrom(f.getType())) continue;
				try {
					f.setAccessible(true);
					Object val = Modifier.isStatic(f.getModifiers()) ? f.get(null) : f.get(owner);
					if (val instanceof Collection<?> col) {
						if (visitedCols.add(col) && !col.isEmpty()) {
							int[] r = cleanSingleCollection(col, cleanFull, cleanLines);
							removedFull += r[0];
							removedLines += r[1];
							listsScanned++;
						}
					} else if (val instanceof Map<?, ?> map) {
						String fn = f.getName().toLowerCase(Locale.ROOT);
						if (fn.contains("chat") || fn.contains("msg") || fn.contains("message")
							|| fn.contains("tab") || fn.contains("line") || fn.contains("history")
							|| fn.contains("panel") || fn.contains("channel") || fn.contains("evo")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("chat")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("evo")) {
							for (Object mv : map.values()) {
								if (mv instanceof Collection<?> col && visitedCols.add(col) && !col.isEmpty()) {
									int[] r = cleanSingleCollection(col, cleanFull, cleanLines);
									removedFull += r[0];
									removedLines += r[1];
									listsScanned++;
								}
							}
						}
					}
				} catch (Throwable ignored) {
				}
			}
		}
		return new int[] {removedFull, removedLines, listsScanned};
	}

	private static int[] cleanSingleCollection(Collection<?> col, boolean cleanFull, boolean cleanLines) {
		Object sample = null;
		for (Object o : col) {
			if (o != null) {
				sample = o;
				break;
			}
		}
		if (sample == null) return new int[] {0, 0};

		Accessor acc = resolveAccessor(sample.getClass());
		if (acc.kind == 0) return new int[] {0, 0};

		boolean isFullType = (acc.kind == 1 || acc.kind == 3);
		boolean isLineType = (acc.kind == 2);
		if (isFullType && !cleanFull) return new int[] {0, 0};
		if (isLineType && !cleanLines) return new int[] {0, 0};

		try {
			int removed = 0;
			if (isLineType && col instanceof List<?> list && (acc.endOfEntryMethod != null || acc.endOfEntryField != null)) {
				// В trimmedMessages новые строки идут в начале списка (индекс 0 — низ экрана).
				// Идём с конца к началу (от старых к новым), чтобы удалять и строки переноса длинного [AI]-сообщения.
				boolean deletingWrapped = false;
				for (int i = list.size() - 1; i >= 0; i--) {
					Object elem = list.get(i);
					boolean endOfEntry = readEndOfEntry(elem, acc);
					boolean match = isModElement(elem, acc);
					if (endOfEntry) {
						deletingWrapped = match;
					}
					if (match || deletingWrapped) {
						list.remove(i);
						removed++;
					}
				}
			} else {
				int before = col.size();
				col.removeIf(elem -> isModElement(elem, resolveAccessor(elem == null ? Object.class : elem.getClass())));
				removed = before - col.size();
			}
			return isFullType ? new int[] {removed, 0} : new int[] {0, removed};
		} catch (UnsupportedOperationException ignored) {
			return new int[] {0, 0};
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("Failed cleaning chat collection {}: {}", col.getClass().getSimpleName(), t.toString());
			return new int[] {0, 0};
		}
	}

	private static boolean invokeRefresh(Object chat) {
		for (Class<?> cls = chat.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
			for (Method m : cls.getDeclaredMethods()) {
				if (m.getParameterCount() != 0 || m.getReturnType() != void.class) continue;
				String name = m.getName();
				if (name.equals("refreshTrimmedMessages")
					|| name.equals("refreshTrimmedMessage")
					|| name.equals("rescaleChat")
					|| name.startsWith("refreshTrimmed")
					|| name.equals("rebuildChat")) {
					try {
						m.setAccessible(true);
						m.invoke(chat);
						return true;
					} catch (Throwable t) {
						AiHelperClient.LOG.warn("Chat refresh {} failed: {}", name, t.toString());
					}
				}
			}
		}
		return false;
	}

	private static Accessor resolveAccessor(Class<?> cls) {
		return ACCESSOR_CACHE.computeIfAbsent(cls, PanicMode::buildAccessor);
	}

	private static Accessor buildAccessor(Class<?> cls) {
		if (Component.class.isAssignableFrom(cls)) return new Accessor(null, null, null, null, 1);
		if (FormattedCharSequence.class.isAssignableFrom(cls)) return new Accessor(null, null, null, null, 2);
		if (cls == String.class) return new Accessor(null, null, null, null, 3);
		if (cls == Object.class || cls.isPrimitive() || cls.getName().startsWith("java.")) {
			return new Accessor(null, null, null, null, 0);
		}

		Method cMethod = null;
		Field cField = null;
		int kind = 0;
		Method eoeMethod = null;
		Field eoeField = null;

		String[] preferred = {"content", "getContent", "message", "getMessage", "text", "getText",
			"component", "getComponent", "original", "getOriginal", "formatted", "getFormatted", "asComponent"};

		// Сначала ищем по знакомым именам методов.
		for (String name : preferred) {
			try {
				Method m = cls.getMethod(name);
				if (m.getParameterCount() != 0) continue;
				int k = classifyType(m.getReturnType());
				if (k > 0) {
					cMethod = m;
					kind = k;
					break;
				}
			} catch (NoSuchMethodException ignored) {
			}
		}

		// Если не нашли метод — ищем поле Component / FormattedCharSequence.
		if (kind == 0) {
			for (Class<?> cur = cls; cur != null && cur != Object.class && kind == 0; cur = cur.getSuperclass()) {
				for (Field f : cur.getDeclaredFields()) {
					if (Modifier.isStatic(f.getModifiers())) continue;
					int k = classifyType(f.getType());
					if (k == 1 || k == 2) {
						f.setAccessible(true);
						cField = f;
						kind = k;
						break;
					}
				}
			}
		}

		if (kind == 2) {
			try {
				eoeMethod = cls.getMethod("endOfEntry");
				if (eoeMethod.getReturnType() != boolean.class) eoeMethod = null;
			} catch (NoSuchMethodException ignored) {
			}
			if (eoeMethod == null) {
				for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
					try {
						Field f = cur.getDeclaredField("endOfEntry");
						if (f.getType() == boolean.class) {
							f.setAccessible(true);
							eoeField = f;
							break;
						}
					} catch (NoSuchFieldException ignored) {
					}
				}
			}
		}

		return new Accessor(cMethod, cField, eoeMethod, eoeField, kind);
	}

	private static int classifyType(Class<?> t) {
		if (Component.class.isAssignableFrom(t)) return 1;
		if (FormattedCharSequence.class.isAssignableFrom(t)) return 2;
		if (t == String.class) return 3;
		return 0;
	}

	private static boolean readEndOfEntry(Object elem, Accessor acc) {
		try {
			if (acc.endOfEntryMethod != null) return (boolean) acc.endOfEntryMethod.invoke(elem);
			if (acc.endOfEntryField != null) return acc.endOfEntryField.getBoolean(elem);
		} catch (Throwable ignored) {
		}
		return false;
	}

	private static boolean isModElement(Object elem, Accessor acc) {
		if (elem == null || acc.kind == 0) return false;
		try {
			Object val;
			if (acc.contentMethod == null && acc.contentField == null) {
				val = elem;
			} else if (acc.contentMethod != null) {
				val = acc.contentMethod.invoke(elem);
			} else {
				val = acc.contentField.get(elem);
			}
			if (val instanceof Component comp) return isModText(comp.getString());
			if (val instanceof FormattedCharSequence seq) return isModSeq(seq);
			if (val instanceof String s) return isModText(s);
		} catch (Throwable ignored) {
		}
		return false;
	}

	private static boolean isModSeq(FormattedCharSequence seq) {
		StringBuilder sb = new StringBuilder();
		seq.accept((idx, style, codePoint) -> {
			if (sb.length() < 180) sb.appendCodePoint(codePoint);
			return sb.length() < 180;
		});
		return isModText(sb.toString());
	}

	static String normalize(String raw) {
		if (raw == null || raw.isEmpty()) return "";
		String s = FORMAT_CODES.matcher(raw).replaceAll("");
		s = INVISIBLE.matcher(s).replaceAll("");
		s = s.replace('\u00A0', ' ').trim();
		s = LEADING_TIME.matcher(s).replaceFirst("").trim();
		return s;
	}

	static boolean isModText(String raw) {
		String s = normalize(raw);
		if (s.isEmpty()) return false;
		if (s.startsWith(ChatListener.MARK)) return true;
		if (s.startsWith("[AI]") && (s.length() == 4 || Character.isWhitespace(s.charAt(4)))) return true;
		// Совпадение с точно отправленными этим модом строками (если мод чата переформатировал префикс).
		if (SENT_SET.contains(s)) return true;
		if (s.length() >= 16) {
			for (String sent : SENT_HISTORY) {
				if (sent.length() >= 16 && (s.startsWith(sent) || s.contains(sent))) return true;
			}
		}
		return false;
	}
}
