package local.aihelper;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Полное отключение мода по кнопке (безопасный режим):
 * - выключает мод и скрывает UI (кнопку в чате, обычную клавишу, тосты, звуки),
 * - удаляет все прошлые сообщения мода ([AI] ...) из истории чата Minecraft,
 *   из окон EvoPlusChat (evo-plus-chat) и из кэша ChatPatches (chatpatches),
 *   включая строки с метками времени ("15:46:37 [AI] ...") и длинную историю More Chat History,
 * - возвращает всё обратно только по заданной в настройках кнопке (по умолчанию PageUp + PageDown).
 */
public final class PanicMode {
	/** Удаляет §-коды форматирования (включая hex-цвета Minecraft). */
	private static final Pattern FORMAT_CODES = Pattern.compile("(?i)§[0-9a-fk-orx]");
	/** Удаляет ведущие метки времени вида "15:46:37 ", "[15:46:37] ", "(15:46) ". */
	private static final Pattern LEADING_TIME = Pattern.compile("^(?:\\s*[\\[(]?\\d{1,2}:\\d{2}(?::\\d{2})?[\\])]?\\s+)+");
	/** Пустая строка, от которой осталась только метка времени (напр. "22:50:13" или "[22:50:13]"). */
	private static final Pattern TIMESTAMP_ONLY = Pattern.compile("^(?:\\s*[\\[(]?\\d{1,2}:\\d{2}(?::\\d{2})?[\\])]?\\s*)+$");
	/** Невидимые символы, которые моды чата могут добавлять перед префиксом. */
	private static final Pattern INVISIBLE = Pattern.compile("[\\u200B-\\u200F\\uFEFF]");
	/** Имена классов внутри evo-plus-chat / других модов чата, которые могут хранить сообщения/окна. */
	private static final Pattern MOD_CHAT_CLASS = Pattern.compile(
		"(?i)(EvoPlusChat|ChatWindow|ChatRenderer|ChatManager|ChatHistory|ChatHandler|ChatService|ChatStore|ChatCache|ChatState|ChatBuffer|ChatTab|ChatHud|ChatController|ChatLog|MessageStore|MessageManager)");
	private static final Pattern SKIP_MOD_CLASS = Pattern.compile(
		"(?i)(Config|Setting|Option|Screen|Editor|Filter|Command|Mixin|Keybind|Sound|Network|Packet|Shader|Color|Theme|Animation|Layout)");

	private static final int MAX_TRACKED = 512;
	private static final Deque<String> SENT_HISTORY = new ConcurrentLinkedDeque<>();
	private static final Set<String> SENT_SET = ConcurrentHashMap.newKeySet();
	private static final Map<Class<?>, Accessor> ACCESSOR_CACHE = new ConcurrentHashMap<>();
	private static final Map<String, List<String>> MOD_CLASS_CACHE = new ConcurrentHashMap<>();
	private static volatile boolean sentAnySincePurge = false;
	private static volatile boolean chatLogLookedUp = false;
	private static volatile Class<?> cachedChatLogClass = null;

	/** Снимок удалённых сообщений (только в памяти, чтобы вернуть их обратно по кнопке «Вернуть сообщения»). */
	private record SavedItem(int index, Object value) {}
	private record SavedBucket(
		WeakReference<Collection<?>> colRef,
		WeakReference<Object> ownerRef,
		WeakReference<Object> firstAnchorRef,
		List<SavedItem> items,
		boolean refreshVanilla
	) {}
	private static final List<List<SavedBucket>> SAVED_BATCHES = new ArrayList<>();
	private static volatile int savedLogicalCount = 0;

	public static int savedMessageCount() {
		return savedLogicalCount;
	}

	public static boolean hasSavedMessages() {
		return savedLogicalCount > 0;
	}

	private record TextMember(Method method, Field field, Field nestedField, Accessor nestedAcc, int kind) {}
	private record Accessor(
		List<TextMember> members,
		Method endOfEntryMethod,
		Field endOfEntryField,
		int kind // 0 = none, 1 = Component, 2 = FormattedCharSequence, 3 = String, 4 = nested
	) {}

	private PanicMode() {}

	/** Запоминает текст сообщения мода, отправленного локально в чат (для надёжной очистки при любых обёртках). */
	public static void recordSent(Component c) {
		if (c == null) return;
		String norm = normalize(c.getString());
		if (norm.length() < 8) return;
		sentAnySincePurge = true;
		if (SENT_SET.add(norm)) {
			SENT_HISTORY.addLast(norm);
			while (SENT_HISTORY.size() > MAX_TRACKED) {
				String old = SENT_HISTORY.pollFirst();
				if (old != null) SENT_SET.remove(old);
			}
		}
	}

	/** Вырубает мод, чистит прошлые сообщения мода из чата и сразу закрывает меню. */
	private static volatile boolean hiddenMenuByStream = false;
	private static volatile boolean switchedOverlayByStream = false;

	public static void activate() {
		hiddenMenuByStream = false;
		switchedOverlayByStream = false;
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

	/**
	 * Авто-скрытие при запуске демки в Discord / OBS:
	 * - всегда чистит [AI]-сообщения в чате (сохраняя копию в RAM) и глушит тосты;
	 * - если keepStealth=true и включён hide_on_capture: оставляет защищённое окно WDA_EXCLUDEFROMCAPTURE
	 *   (не видно ни на демке всего экрана, ни окна, ни в OBS) и переводит в него обычное игровое меню;
	 * - иначе закрывает окно и запоминает, чтобы автоматически вернуть его после остановки демки.
	 */
	public static void hideForStream(boolean keepStealth) {
		Toasts.clear();
		Updater.clearPendingChat();

		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				// 1) Сначала мгновенно убираем обычное меню / незащищённый оверлей (не блокируя поток Minecraft).
				boolean wasOverlay = StealthOverlay.isOpen();
				boolean wasAiScreen = mc.gui.screen() instanceof AiScreen;
				if (keepStealth && Config.get().hide_on_capture && StealthOverlay.isSupported()) {
					if (wasOverlay && StealthOverlay.isWdaVerified()) {
						hiddenMenuByStream = false;
						switchedOverlayByStream = false;
					} else if (wasAiScreen) {
						mc.gui.setScreen(null);
						hiddenMenuByStream = false;
						switchedOverlayByStream = true;
						// autoFromStream=true: не забираем OS-фокус у Minecraft (чтобы dynamic_fps/fpsreducer не просадили FPS).
						StealthOverlay.openOverlay(mc, true);
					} else if (wasOverlay) {
						StealthOverlay.close();
						hiddenMenuByStream = true;
						switchedOverlayByStream = false;
					} else {
						hiddenMenuByStream = false;
						switchedOverlayByStream = false;
					}
				} else {
					hiddenMenuByStream = wasOverlay || wasAiScreen;
					switchedOverlayByStream = false;
					StealthOverlay.close();
					if (wasAiScreen) mc.gui.setScreen(null);
				}

				// 2) Fast-path: если за сессию не было отправлено ни одного [AI]-сообщения и локальный вывод выключен,
				// не запускаем тяжёлый рефлексивный обход 176 модов / ChatPatches / EvoPlusChat при каждом старте демки.
				if (sentAnySincePurge || Config.get().chat_messages) {
					purgeModMessagesFromChat(mc, false);
				}
			});
		}
	}

	/** Автоматически возвращает [AI]-сообщения и обычное/закрытое окно после остановки демки / OBS. */
	public static void restoreAfterStream() {
		if (Config.get().safe_mode) {
			hiddenMenuByStream = false;
			switchedOverlayByStream = false;
			return;
		}
		boolean reopen = hiddenMenuByStream;
		boolean switchBack = switchedOverlayByStream;
		hiddenMenuByStream = false;
		switchedOverlayByStream = false;
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				Config cfg = Config.get();
				if (cfg.safe_mode) return;
				int restored = restoreSavedMessages();
				if (switchBack && StealthOverlay.isOpen() && cfg.stealth_only_on_share) {
					StealthOverlay.openInGameMenu();
				} else if (reopen && mc.gui.screen() == null && !StealthOverlay.isOpen()) {
					StealthOverlay.openPreferred(mc);
				}
				AiHelperClient.LOG.info("Screen share ended — auto-restored {} chat messages (reopenWindow={}, switchBack={})",
					restored, reopen, switchBack);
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
	 * Удаляет из истории чата Minecraft, окон EvoPlusChat (evo-plus-chat) и кэша ChatPatches
	 * только сообщения мода ([AI] ...), в том числе с префиксом времени ("15:46:37 [AI] ...").
	 */
	public static int purgeModMessagesFromChat(Minecraft mc) {
		return purgeModMessagesFromChat(mc, true);
	}

	public static int purgeModMessagesFromChat(Minecraft mc, boolean includeDiagnostics) {
		if (mc == null || mc.gui == null) return 0;
		sentAnySincePurge = false;
		try {
			Set<Object> visitedObjects = Collections.newSetFromMap(new IdentityHashMap<>());
			Set<Object> visitedCollections = Collections.newSetFromMap(new IdentityHashMap<>());
			List<Object> chatTargets = new ArrayList<>();
			List<SavedBucket> batch = new ArrayList<>();
			collectChatTargets(mc.gui, chatTargets, visitedObjects, 0);

			int removedFull = 0;
			int removedLines = 0;
			int listsScanned = 0;
			boolean refreshedAny = false;
			List<String> targetNames = new ArrayList<>();

			// 1. Ванильный ChatComponent (включая расширенную историю More Chat History).
			for (Object target : chatTargets) {
				targetNames.add(target.getClass().getSimpleName());
				List<Object> nestedHolders = new ArrayList<>();
				nestedHolders.add(target);
				Set<Object> localVisited = Collections.newSetFromMap(new IdentityHashMap<>());
				collectExtraMessageHolders(target, nestedHolders, localVisited, 0, false);

				for (Object holder : nestedHolders) {
					int[] res = cleanCollectionsOn(holder, visitedCollections, true, false, false, batch, true, true);
					removedFull += res[0];
					listsScanned += res[2];
				}
			}

			for (Object target : chatTargets) {
				if (invokeRefresh(target)) refreshedAny = true;
			}

			visitedCollections.clear();
			for (Object target : chatTargets) {
				List<Object> nestedHolders = new ArrayList<>();
				nestedHolders.add(target);
				Set<Object> localVisited = Collections.newSetFromMap(new IdentityHashMap<>());
				collectExtraMessageHolders(target, nestedHolders, localVisited, 0, false);

				for (Object holder : nestedHolders) {
					int[] res = cleanCollectionsOn(holder, visitedCollections, false, true, false, batch, true, true);
					removedLines += res[1];
				}
			}

			AiHelperClient.LOG.info(
				"Chat purge: targets={}, lists={}, removedFull={}, removedLines={}, refreshed={}, classes={}",
				chatTargets.size(), listsScanned, removedFull, removedLines, refreshedAny, targetNames);

			// 2. Сторонние моды чата с собственными окнами/кэшем (evo-plus-chat, chatpatches).
			int evoRemoved = purgeExternalModChat("evo-plus-chat", false, batch, includeDiagnostics);
			int cpRemoved = purgeExternalModChat("chatpatches", true, batch, includeDiagnostics);

			int totalRemoved = removedFull + removedLines + evoRemoved + cpRemoved;
			if (!batch.isEmpty()) {
				SAVED_BATCHES.add(batch);
				int logical = removedFull > 0 ? removedFull
					: (cpRemoved > 0 ? cpRemoved : (removedLines > 0 ? removedLines : evoRemoved));
				savedLogicalCount += logical;
			}
			return totalRemoved;
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("Не удалось очистить сообщения мода из чата: {}", t.toString());
			return 0;
		}
	}

	/** Возвращает ранее скрытые сообщения мода обратно в ChatComponent, EvoPlusChat и ChatPatches. */
	public static int restoreSavedMessages() {
		if (SAVED_BATCHES.isEmpty()) {
			savedLogicalCount = 0;
			return 0;
		}
		List<List<SavedBucket>> batches = new ArrayList<>(SAVED_BATCHES);
		SAVED_BATCHES.clear();
		savedLogicalCount = 0;

		int restored = 0;
		int bucketsTouched = 0;
		int refreshed = 0;
		Set<Object> vanillaToRefresh = Collections.newSetFromMap(new IdentityHashMap<>());
		Set<Object> evoToRefresh = Collections.newSetFromMap(new IdentityHashMap<>());

		// Идём LIFO (с последней очистки к первой), чтобы индексы совпадали со списком.
		for (int bi = batches.size() - 1; bi >= 0; bi--) {
			List<SavedBucket> batch = batches.get(bi);
			for (SavedBucket b : batch) {
				Collection<?> col = b.colRef().get();
				if (col == null || b.items().isEmpty()) continue;
				try {
					int addedHere = 0;
					if (col instanceof List<?> rawList) {
						@SuppressWarnings("unchecked")
						List<Object> list = (List<Object>) rawList;
						int shift = computePrependShift(list, b.firstAnchorRef());
						Set<Object> present = Collections.newSetFromMap(new IdentityHashMap<>());
						present.addAll(list);
						for (SavedItem item : b.items()) {
							if (!present.add(item.value())) continue;
							int pos = Math.max(0, Math.min(item.index() + shift, list.size()));
							list.add(pos, item.value());
							addedHere++;
						}
					} else {
						@SuppressWarnings("unchecked")
						Collection<Object> mut = (Collection<Object>) col;
						Set<Object> present = Collections.newSetFromMap(new IdentityHashMap<>());
						present.addAll(mut);
						for (SavedItem item : b.items()) {
							if (!present.add(item.value())) continue;
							mut.add(item.value());
							addedHere++;
						}
					}
					if (addedHere > 0) {
						restored += addedHere;
						bucketsTouched++;
						Object owner = b.ownerRef() == null ? null : b.ownerRef().get();
						if (owner != null) {
							if (b.refreshVanilla()) vanillaToRefresh.add(owner);
							else evoToRefresh.add(owner);
						}
					}
				} catch (Throwable t) {
					AiHelperClient.LOG.warn("Failed restoring chat bucket {}: {}", col.getClass().getSimpleName(), t.toString());
				}
			}
		}

		for (Object v : vanillaToRefresh) {
			if (invokeRefresh(v)) refreshed++;
		}
		for (Object e : evoToRefresh) {
			if (invokeRefreshOrDirty(e)) refreshed++;
		}
		// На случай если сохранилась только строка/окно — пробуем обновить и основной ChatComponent.
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.gui != null && vanillaToRefresh.isEmpty() && restored > 0) {
			List<Object> targets = new ArrayList<>();
			collectChatTargets(mc.gui, targets, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
			for (Object t : targets) {
				if (invokeRefresh(t)) refreshed++;
			}
		}

		if (restored > 0) sentAnySincePurge = true;
		AiHelperClient.LOG.info("Chat restore: buckets={}, restored={}, refreshed={}", bucketsTouched, restored, refreshed);
		return restored;
	}

	private static int computePrependShift(List<?> list, WeakReference<Object> firstAnchorRef) {
		if (firstAnchorRef == null) return 0;
		Object anchor = firstAnchorRef.get();
		if (anchor == null) return 0;
		for (int i = 0; i < list.size(); i++) {
			if (list.get(i) == anchor) return i;
		}
		return 0;
	}

	/**
	 * Ищет и чистит сообщения мода внутри стороннего мода чата (например, EvoPlusChat или ChatPatches),
	 * используя уже загруженные entrypoints Fabric и статические поля его Chat*-классов.
	 */
	private static int purgeExternalModChat(String modId, boolean onlyKnownChatLog, List<SavedBucket> batch, boolean includeDiagnostics) {
		try {
			FabricLoader loader = FabricLoader.getInstance();
			if (!loader.isModLoaded(modId)) return 0;

			ClassLoader cl = PanicMode.class.getClassLoader();
			Set<Object> visitedObjs = Collections.newSetFromMap(new IdentityHashMap<>());
			Set<Object> visitedCols = Collections.newSetFromMap(new IdentityHashMap<>());
			Set<Class<?>> scannedClasses = new HashSet<>();
			List<Object> holders = new ArrayList<>();
			List<String> classNames = new ArrayList<>();
			int removedTotal = 0;
			int listsTotal = 0;

			// Для ChatPatches кэшируем класс кэша ChatLog (без повторного Class.forName).
			if (onlyKnownChatLog) {
				if (!chatLogLookedUp) {
					chatLogLookedUp = true;
					try {
						cachedChatLogClass = Class.forName("obro1961.chatpatches.ChatLog", false, cl);
					} catch (Throwable ignored) {
					}
				}
				Class<?> chatLogCls = cachedChatLogClass;
				if (chatLogCls != null) {
					try {
						scannedClasses.add(chatLogCls);
						classNames.add(chatLogCls.getSimpleName());
						int[] r = cleanStaticCollections(chatLogCls, visitedCols, visitedObjs, holders, batch);
						removedTotal += r[0] + r[1];
						listsTotal += r[2];
					} catch (Throwable ignored) {
					}
				}
			}

			// Собираем все живые entrypoint-инстансы мода (они уже инициализированы Fabric).
			for (String key : new String[] {"client", "main", "evoplus"}) {
				try {
					for (EntrypointContainer<Object> ec : loader.getEntrypointContainers(key, Object.class)) {
						if (!modId.equals(ec.getProvider().getMetadata().getId())) continue;
						Object inst = ec.getEntrypoint();
						if (inst == null) continue;
						Class<?> cls = inst.getClass();
						if (scannedClasses.add(cls)) classNames.add(cls.getSimpleName());
						if (visitedObjs.add(inst)) {
							holders.add(inst);
							collectExtraMessageHolders(inst, holders, visitedObjs, 0, true);
						}
					}
				} catch (Throwable ignored) {
				}
			}

			// Для evo-plus-chat также обходим загруженные Chat*-классы внутри JAR мода (статические реестры ChatWindow / ChatRenderer).
			if (!onlyKnownChatLog) {
				Optional<ModContainer> mcOpt = loader.getModContainer(modId);
				if (mcOpt.isPresent()) {
					for (String className : listChatClassNames(mcOpt.get())) {
						try {
							Class<?> cls = Class.forName(className, false, cl);
							if (!scannedClasses.add(cls)) continue;
							classNames.add(cls.getSimpleName());
							int[] r = cleanStaticCollections(cls, visitedCols, visitedObjs, holders, batch);
							removedTotal += r[0] + r[1];
							listsTotal += r[2];
						} catch (Throwable ignored) {
						}
					}
				}
			}

			// Чистим все найденные объекты (например, каждый экземпляр ChatWindow).
			int refreshed = 0;
			Set<Object> touchedHolders = Collections.newSetFromMap(new IdentityHashMap<>());
			for (Object h : holders) {
				int[] r = cleanCollectionsOn(h, visitedCols, true, true, true, batch, false, true);
				int diff = r[0] + r[1];
				removedTotal += diff;
				listsTotal += r[2];
				if (diff > 0) touchedHolders.add(h);
			}

			// Если что-то удалили — помечаем dirty / вызываем refresh на окнах И родительском ChatRenderer.
			if (removedTotal > 0) {
				Set<Object> refreshTargets = Collections.newSetFromMap(new IdentityHashMap<>());
				refreshTargets.addAll(touchedHolders);
				for (Object h : holders) {
					String sn = h.getClass().getSimpleName().toLowerCase(Locale.ROOT);
					if (sn.contains("renderer") || sn.contains("window") || sn.contains("chattab") || sn.contains("chatmanager")) {
						refreshTargets.add(h);
					}
				}
				for (Object h : refreshTargets) {
					if (invokeRefreshOrDirty(h)) refreshed++;
				}
			}

			// Собираем короткую диагностику имён полей у ChatWindow/ChatRenderer, только при ручной очистке.
			String sampleFields = "";
			if (includeDiagnostics && removedTotal == 0 && !holders.isEmpty()) {
				StringBuilder sb = new StringBuilder();
				int count = 0;
				for (Object h : holders) {
					String sn = h.getClass().getSimpleName();
					if (!sn.toLowerCase(Locale.ROOT).contains("chat") && !sn.toLowerCase(Locale.ROOT).contains("window")) continue;
					if (sb.length() > 0) sb.append("; ");
					sb.append(sn).append("[");
					boolean first = true;
					for (Field f : h.getClass().getDeclaredFields()) {
						if (!first) sb.append(",");
						sb.append(f.getName()).append(":").append(f.getType().getSimpleName());
						first = false;
					}
					sb.append("]");
					if (++count >= 3) break;
				}
				sampleFields = sb.toString();
			}

			AiHelperClient.LOG.info(
				"Mod chat purge [{}]: classes={}, holders={}, lists={}, removed={}, refreshed={}{}",
				modId, classNames, holders.size(), listsTotal, removedTotal, refreshed,
				sampleFields.isEmpty() ? "" : ", fields=" + sampleFields);
			return removedTotal;
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("Mod chat purge [{}] failed: {}", modId, t.toString());
			return 0;
		}
	}

	private static List<String> listChatClassNames(ModContainer mod) {
		String modId = mod.getMetadata().getId();
		List<String> cached = MOD_CLASS_CACHE.get(modId);
		if (cached != null) return cached;
		List<String> out = new ArrayList<>();
		try {
			for (Path root : mod.getRootPaths()) {
				try (Stream<Path> stream = Files.walk(root, 8)) {
					stream.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
						Path rel = root.relativize(p);
						String s = rel.toString().replace('\\', '/').replace('/', '.');
						if (!s.endsWith(".class")) return;
						String cn = s.substring(0, s.length() - 6);
						if (cn.contains("mixin.") || cn.startsWith("META-INF.")) return;
						int dot = cn.lastIndexOf('.');
						String simple = dot >= 0 ? cn.substring(dot + 1) : cn;
						if (simple.contains("$")) simple = simple.substring(0, simple.indexOf('$'));
						if (MOD_CHAT_CLASS.matcher(simple).find() && !SKIP_MOD_CLASS.matcher(simple).find()) {
							out.add(cn);
						}
					});
				}
				if (out.size() >= 64) break;
			}
		} catch (Throwable ignored) {
		}
		List<String> result = List.copyOf(out);
		MOD_CLASS_CACHE.put(modId, result);
		return result;
	}

	private static int[] cleanStaticCollections(Class<?> cls, Set<Object> visitedCols, Set<Object> visitedObjs,
												 List<Object> holders, List<SavedBucket> batch) {
		int removedFull = 0;
		int removedLines = 0;
		int lists = 0;
		for (Field f : cls.getDeclaredFields()) {
			if (!Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
			try {
				f.setAccessible(true);
				Object v = f.get(null);
				if (v == null) continue;
				if (v instanceof Collection<?> col) {
					if (visitedCols.add(col) && !col.isEmpty()) {
						collectWindowElements(col, holders, visitedObjs, 0);
						int[] r = cleanSingleCollection(col, true, true, true, null, batch, false, true);
						removedFull += r[0];
						removedLines += r[1];
						lists++;
					}
				} else if (v instanceof Map<?, ?> map) {
					for (Object mv : map.values()) {
						if (mv == null) continue;
						if (mv instanceof Collection<?> col) {
							if (visitedCols.add(col) && !col.isEmpty()) {
								collectWindowElements(col, holders, visitedObjs, 0);
								int[] r = cleanSingleCollection(col, true, true, true, null, batch, false, true);
								removedFull += r[0];
								removedLines += r[1];
								lists++;
							}
						} else if (!shouldSkipType(mv.getClass().getName()) && !isUiLeaf(mv.getClass().getName())) {
							if (visitedObjs.add(mv)) {
								holders.add(mv);
								collectExtraMessageHolders(mv, holders, visitedObjs, 0, true);
							}
						}
					}
				} else if (!shouldSkipType(v.getClass().getName()) && !isUiLeaf(v.getClass().getName())) {
					if (visitedObjs.add(v)) {
						holders.add(v);
						collectExtraMessageHolders(v, holders, visitedObjs, 0, true);
					}
				}
			} catch (Throwable ignored) {
			}
		}
		return new int[] {removedFull, removedLines, lists};
	}

	private static void collectWindowElements(Collection<?> col, List<Object> holders, Set<Object> visited, int depth) {
		if (depth > 2) return;
		int count = 0;
		for (Object elem : col) {
			if (elem == null) continue;
			String tn = elem.getClass().getName();
			if (shouldSkipType(tn) || isUiLeaf(tn)) continue;
			String lower = tn.toLowerCase(Locale.ROOT);
			if (lower.contains("window") || lower.contains("renderer") || lower.contains("tab")
				|| lower.contains("panel") || lower.contains("channel") || lower.contains("chat")) {
				if (visited.add(elem)) {
					holders.add(elem);
					collectExtraMessageHolders(elem, holders, visited, depth + 1, true);
				}
			}
			if (++count >= 64) break;
		}
	}

	private static void collectChatTargets(Object root, List<Object> out, Set<Object> visited, int depth) {
		if (root == null || depth > 2 || !visited.add(root)) return;

		if (isChatObject(root)) {
			out.add(root);
		}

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

	private static void collectExtraMessageHolders(Object root, List<Object> out, Set<Object> visited, int depth, boolean aggressive) {
		if (root == null || depth > 3) return;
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
						boolean chatMap = aggressive || fn.contains("chat") || fn.contains("msg") || fn.contains("message")
							|| fn.contains("tab") || fn.contains("line") || fn.contains("history") || fn.contains("panel")
							|| fn.contains("channel") || fn.contains("window") || fn.contains("evo")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("chat")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("evo");
						if (chatMap) {
							for (Object val : map.values()) {
								if (val == null || val instanceof Collection<?> || val instanceof Map<?, ?>) continue;
								String vt = val.getClass().getName();
								if (!shouldSkipType(vt) && !isUiLeaf(vt) && visited.add(val)) {
									out.add(val);
									collectExtraMessageHolders(val, out, visited, depth + 1, aggressive);
								}
							}
						}
						continue;
					}
					if (v instanceof Collection<?> col) {
						if (depth < 3 && !col.isEmpty()) {
							collectWindowElements(col, out, visited, depth + 1);
						}
						continue;
					}
					if (shouldSkipType(tn) || isUiLeaf(tn)) continue;
					boolean match = aggressive
						|| fn.contains("chat") || fn.contains("evo") || fn.contains("tab")
						|| fn.contains("history") || fn.contains("buffer") || fn.contains("store")
						|| tl.contains("evochat") || tl.contains("chatplus") || tl.contains("morechat")
						|| tl.contains("chathistory") || tl.contains("chatcomponent") || tl.contains("window")
						|| tl.contains("renderer");
					if (depth < 3 && match && visited.add(v)) {
						out.add(v);
						collectExtraMessageHolders(v, out, visited, depth + 1, aggressive);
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
			|| tn.startsWith("org.lwjgl.") || tn.startsWith("local.aihelper.") || tn.startsWith("kotlin.");
	}

	private static boolean isUiLeaf(String tn) {
		return tn.equals("net.minecraft.client.gui.Font")
			|| tn.contains("Texture") || tn.contains("EditBox") || tn.contains("Screen")
			|| tn.contains("PoseStack") || tn.contains("KeyMapping") || tn.contains("Minecraft")
			|| tn.contains("Logger") || tn.contains("Gson");
	}

	private static boolean isChatObject(Object obj) {
		String name = obj.getClass().getName().toLowerCase(Locale.ROOT);
		if (name.contains("chatcomponent") || name.contains("chathud") || name.contains("evochat")
			|| name.contains("chatmanager") || name.contains("chathistory") || name.contains("morechat")
			|| name.contains("chatrenderer") || name.contains("chatwindow")) {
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
	private static int[] cleanCollectionsOn(Object owner, Set<Object> visitedCols, boolean cleanFull, boolean cleanLines,
											boolean aggressive, List<SavedBucket> batch, boolean refreshVanilla, boolean removeGhosts) {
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
							int[] r = cleanSingleCollection(col, cleanFull, cleanLines, aggressive, owner, batch, refreshVanilla, removeGhosts);
							removedFull += r[0];
							removedLines += r[1];
							listsScanned++;
						}
					} else if (val instanceof Map<?, ?> map) {
						String fn = f.getName().toLowerCase(Locale.ROOT);
						if (aggressive || fn.contains("chat") || fn.contains("msg") || fn.contains("message")
							|| fn.contains("tab") || fn.contains("line") || fn.contains("history")
							|| fn.contains("panel") || fn.contains("channel") || fn.contains("evo")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("chat")
							|| cls.getName().toLowerCase(Locale.ROOT).contains("evo")) {
							for (Object mv : map.values()) {
								if (mv instanceof Collection<?> col && visitedCols.add(col) && !col.isEmpty()) {
									int[] r = cleanSingleCollection(col, cleanFull, cleanLines, aggressive, owner, batch, refreshVanilla, removeGhosts);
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

	private static int[] cleanSingleCollection(Collection<?> col, boolean cleanFull, boolean cleanLines,
											   boolean aggressive, Object owner, List<SavedBucket> batch,
											   boolean refreshVanilla, boolean removeGhosts) {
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

		boolean isFullType = (acc.kind == 1 || acc.kind == 3 || acc.kind == 4);
		boolean isLineType = (acc.kind == 2);
		if (!aggressive) {
			if (isFullType && !cleanFull) return new int[] {0, 0};
			if (isLineType && !cleanLines) return new int[] {0, 0};
		}

		try {
			List<SavedItem> saved = new ArrayList<>();
			Object firstKept = null;
			int removed = 0;

			if (isLineType && col instanceof List<?> list && (acc.endOfEntryMethod != null || acc.endOfEntryField != null)) {
				// O(N)-пересборка с автоопределением порядка endOfEntry (удаляем всю перенесённую группу целиком).
				int sz = list.size();
				boolean[] drop = new boolean[sz];
				boolean eoeMarksOldest = detectEoeMarksOldest(list, acc);
				int start = 0;
				while (start < sz) {
					int end = start;
					if (eoeMarksOldest) {
						while (end < sz - 1 && !readEndOfEntry(list.get(end), acc)) end++;
					} else {
						while (end < sz - 1 && !readEndOfEntry(list.get(end + 1), acc)) end++;
					}
					boolean groupMatch = false;
					for (int k = start; k <= end; k++) {
						if (shouldDropElement(list.get(k), acc, removeGhosts)) {
							groupMatch = true;
							break;
						}
					}
					if (groupMatch) {
						for (int k = start; k <= end; k++) {
							drop[k] = true;
							removed++;
						}
					}
					start = end + 1;
				}
				if (removed > 0) {
					List<Object> kept = new ArrayList<>(sz - removed);
					for (int i = 0; i < sz; i++) {
						Object elem = list.get(i);
						if (drop[i]) {
							saved.add(new SavedItem(i, elem));
						} else {
							if (firstKept == null) firstKept = elem;
							kept.add(elem);
						}
					}
					@SuppressWarnings("unchecked")
					List<Object> mut = (List<Object>) list;
					mut.clear();
					mut.addAll(kept);
				}
			} else if (col instanceof List<?> list) {
				for (int i = 0; i < list.size(); i++) {
					Object elem = list.get(i);
					Accessor eAcc = elem == null ? null : resolveAccessor(elem.getClass());
					if (eAcc != null && shouldDropElement(elem, eAcc, removeGhosts)) {
						saved.add(new SavedItem(i, elem));
					} else if (firstKept == null && elem != null) {
						firstKept = elem;
					}
				}
				if (!saved.isEmpty()) {
					removed = saved.size();
					List<Object> kept = new ArrayList<>(list.size() - removed);
					int si = 0;
					for (int i = 0; i < list.size(); i++) {
						if (si < saved.size() && saved.get(si).index() == i) {
							si++;
						} else {
							kept.add(list.get(i));
						}
					}
					@SuppressWarnings("unchecked")
					List<Object> mut = (List<Object>) list;
					mut.clear();
					mut.addAll(kept);
				}
			} else {
				int idx = 0;
				var it = col.iterator();
				while (it.hasNext()) {
					Object elem = it.next();
					Accessor eAcc = elem == null ? null : resolveAccessor(elem.getClass());
					if (eAcc != null && shouldDropElement(elem, eAcc, removeGhosts)) {
						saved.add(new SavedItem(idx, elem));
						it.remove();
						removed++;
					}
					idx++;
				}
			}

			if (!saved.isEmpty() && batch != null) {
				batch.add(new SavedBucket(
					new WeakReference<>(col),
					owner == null ? null : new WeakReference<>(owner),
					firstKept == null ? null : new WeakReference<>(firstKept),
					saved,
					refreshVanilla));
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

	private static boolean invokeRefreshOrDirty(Object holder) {
		boolean did = invokeRefresh(holder);
		for (Class<?> cls = holder.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
			for (Field f : cls.getDeclaredFields()) {
				if (f.getType() != boolean.class || Modifier.isStatic(f.getModifiers())) continue;
				String fn = f.getName().toLowerCase(Locale.ROOT);
				if (fn.contains("dirty") || fn.equals("needsrefresh") || fn.equals("needsrebuild") || fn.equals("needsupdate")) {
					try {
						f.setAccessible(true);
						f.setBoolean(holder, true);
						did = true;
					} catch (Throwable ignored) {
					}
				}
			}
			for (Method m : cls.getDeclaredMethods()) {
				if (m.getParameterCount() != 0 || m.getReturnType() != void.class || Modifier.isStatic(m.getModifiers())) continue;
				String mn = m.getName().toLowerCase(Locale.ROOT);
				if (mn.equals("markdirty") || mn.equals("invalidate") || mn.equals("rebuild")
					|| mn.equals("refresh") || mn.equals("recompute") || mn.equals("rewrap") || mn.equals("resetcache")) {
					try {
						m.setAccessible(true);
						m.invoke(holder);
						did = true;
					} catch (Throwable ignored) {
					}
				}
			}
		}
		return did;
	}

	private static Accessor resolveAccessor(Class<?> cls) {
		return ACCESSOR_CACHE.computeIfAbsent(cls, PanicMode::buildAccessor);
	}

	private static Accessor buildAccessor(Class<?> cls) {
		return buildAccessor(cls, 0);
	}

	private static Accessor buildAccessor(Class<?> cls, int depth) {
		if (Component.class.isAssignableFrom(cls)) {
			return new Accessor(List.of(new TextMember(null, null, null, null, 1)), null, null, 1);
		}
		if (FormattedCharSequence.class.isAssignableFrom(cls)) {
			return new Accessor(List.of(new TextMember(null, null, null, null, 2)), null, null, 2);
		}
		if (cls == String.class) {
			return new Accessor(List.of(new TextMember(null, null, null, null, 3)), null, null, 3);
		}
		if (depth > 1 || cls == Object.class || cls.isPrimitive() || cls.getName().startsWith("java.")) {
			return new Accessor(List.of(), null, null, 0);
		}

		List<TextMember> members = new ArrayList<>();
		Set<String> seenMethods = new HashSet<>();
		int kind = 0;
		Method eoeMethod = null;
		Field eoeField = null;

		String[] preferred = {"content", "getContent", "message", "getMessage", "text", "getText",
			"component", "getComponent", "original", "getOriginal", "formatted", "getFormatted",
			"display", "getDisplay", "raw", "getRaw", "asComponent", "component1", "component2"};

		for (String name : preferred) {
			try {
				Method m = cls.getMethod(name);
				if (m.getParameterCount() != 0) continue;
				int k = classifyType(m.getReturnType());
				if (k > 0 && seenMethods.add(m.getName())) {
					members.add(new TextMember(m, null, null, null, k));
					if (kind == 0) kind = k;
				}
			} catch (NoSuchMethodException ignored) {
			}
		}

		for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
			for (Field f : cur.getDeclaredFields()) {
				if (Modifier.isStatic(f.getModifiers())) continue;
				int k = classifyType(f.getType());
				if (k == 1 || k == 2) {
					f.setAccessible(true);
					members.add(new TextMember(null, f, null, null, k));
					if (kind == 0) kind = k;
				} else if (k == 3) {
					String fn = f.getName().toLowerCase(Locale.ROOT);
					if (fn.contains("text") || fn.contains("msg") || fn.contains("message")
						|| fn.contains("content") || fn.contains("raw") || fn.contains("plain") || fn.contains("line")) {
						f.setAccessible(true);
						members.add(new TextMember(null, f, null, null, 3));
						if (kind == 0) kind = 3;
					}
				}
			}
		}

		// 1 уровень вложенности (например, ChatEntry -> GuiMessage -> Component).
		if (members.isEmpty() && depth == 0) {
			for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
				for (Field f : cur.getDeclaredFields()) {
					if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
					String tn = f.getType().getName();
					if (shouldSkipType(tn)) continue;
					Accessor inner = buildAccessor(f.getType(), 1);
					if (inner.kind == 1 || inner.kind == 2) {
						f.setAccessible(true);
						members.add(new TextMember(null, null, f, inner, 4));
						if (kind == 0) kind = 4;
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

		return new Accessor(members, eoeMethod, eoeField, kind);
	}

	private static int classifyType(Class<?> t) {
		if (Component.class.isAssignableFrom(t)) return 1;
		if (FormattedCharSequence.class.isAssignableFrom(t)) return 2;
		if (t == String.class) return 3;
		return 0;
	}

	private static boolean detectEoeMarksOldest(List<?> list, Accessor acc) {
		int sz = list.size();
		if (sz <= 1) return false;
		if (readEndOfEntry(list.get(sz - 1), acc) && !readEndOfEntry(list.get(0), acc)) return true;
		if (readEndOfEntry(list.get(0), acc) && !readEndOfEntry(list.get(sz - 1), acc)) return false;
		// Если оба края однострочные, проверяем первую перенесённую пару по ведущей метке времени.
		for (int i = 0; i < sz - 1; i++) {
			boolean a = readEndOfEntry(list.get(i), acc);
			boolean b = readEndOfEntry(list.get(i + 1), acc);
			if (a == b) continue;
			String ta = firstLineText(list.get(i), acc);
			String tb = firstLineText(list.get(i + 1), acc);
			boolean timeA = ta != null && LEADING_TIME.matcher(stripFormatting(ta)).find();
			boolean timeB = tb != null && LEADING_TIME.matcher(stripFormatting(tb)).find();
			if (timeB && !timeA) return !a && b;
			if (timeA && !timeB) return a && !b;
		}
		return false;
	}

	private static String firstLineText(Object elem, Accessor acc) {
		for (TextMember m : acc.members) {
			try {
				if (m.kind == 4) continue;
				Object val = (m.method == null && m.field == null) ? elem
					: (m.method != null ? m.method.invoke(elem) : m.field.get(elem));
				String raw = extractText(val);
				if (raw != null && !raw.isEmpty()) return raw;
			} catch (Throwable ignored) {
			}
		}
		return null;
	}

	private static boolean readEndOfEntry(Object elem, Accessor acc) {
		try {
			if (acc.endOfEntryMethod != null) return (boolean) acc.endOfEntryMethod.invoke(elem);
			if (acc.endOfEntryField != null) return acc.endOfEntryField.getBoolean(elem);
		} catch (Throwable ignored) {
		}
		return false;
	}

	private static boolean shouldDropElement(Object elem, Accessor acc, boolean removeGhosts) {
		if (elem == null || acc.kind == 0) return false;
		boolean hasTextMember = false;
		boolean sawAnyText = false;
		boolean onlyTimestamps = true;
		for (TextMember m : acc.members) {
			try {
				if (m.kind == 4 && m.nestedField != null && m.nestedAcc != null) {
					if (shouldDropElement(m.nestedField.get(elem), m.nestedAcc, removeGhosts)) return true;
					continue;
				}
				Object val;
				if (m.method == null && m.field == null) val = elem;
				else if (m.method != null) val = m.method.invoke(elem);
				else val = m.field.get(elem);
				String raw = extractText(val);
				if (raw == null) continue;
				hasTextMember = true;
				if (isModText(raw)) return true;
				String stripped = stripFormatting(raw);
				if (!stripped.isEmpty()) {
					sawAnyText = true;
					if (!TIMESTAMP_ONLY.matcher(stripped).matches()) onlyTimestamps = false;
				}
			} catch (Throwable ignored) {
			}
		}
		// Если от удалённого сообщения осталась голая метка времени ("22:50:13") без текста — тоже убираем.
		return removeGhosts && hasTextMember && sawAnyText && onlyTimestamps;
	}

	private static String extractText(Object val) {
		if (val instanceof Component comp) return comp.getString();
		if (val instanceof FormattedCharSequence seq) {
			StringBuilder sb = new StringBuilder();
			seq.accept((idx, style, codePoint) -> {
				if (sb.length() < 180) sb.appendCodePoint(codePoint);
				return sb.length() < 180;
			});
			return sb.toString();
		}
		if (val instanceof String s) return s;
		return null;
	}

	private static String stripFormatting(String raw) {
		if (raw == null || raw.isEmpty()) return "";
		String s = FORMAT_CODES.matcher(raw).replaceAll("");
		s = INVISIBLE.matcher(s).replaceAll("");
		return s.replace('\u00A0', ' ').trim();
	}

	static String normalize(String raw) {
		String s = stripFormatting(raw);
		if (s.isEmpty()) return "";
		s = LEADING_TIME.matcher(s).replaceFirst("").trim();
		return s;
	}

	static boolean isTimestampOnly(String raw) {
		String s = stripFormatting(raw);
		return !s.isEmpty() && TIMESTAMP_ONLY.matcher(s).matches();
	}

	static boolean isModText(String raw) {
		String s = normalize(raw);
		if (s.isEmpty()) return false;
		if (s.startsWith(ChatListener.MARK)) return true;
		if (s.startsWith("[AI]") && (s.length() == 4 || Character.isWhitespace(s.charAt(4)))) return true;
		if (SENT_SET.contains(s)) return true;
		if (s.length() >= 16) {
			for (String sent : SENT_HISTORY) {
				if (sent.length() >= 16 && (s.startsWith(sent) || s.contains(sent))) return true;
			}
		}
		return false;
	}
}
