package local.aihelper;

import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Периодическая автоотправка выбранных пользователем сообщений/команд в игровой чат. */
public final class AutoSender {
	private static final long MIN_GAP_MS = 2_500L;
	private static final Random RNG = new Random();

	private static boolean wasRunning = false;
	private static long nextGlobalAtMs = 0L;
	private static long lastAnySendAtMs = 0L;
	private static int roundIndex = 0;
	private static String lastSentId = "";
	private static String lastSentText = "";
	private static int sentCount = 0;
	private static final Map<String, Long> NEXT_BY_ID = new HashMap<>();

	// ---- «Не засорять пустой чат»: ждём активности игроков перед автоотправкой ----
	private static long gateBaseMs = 0L;
	private static long gateHoldUntilMs = 0L;
	private static boolean gateBlocked = false;
	private static String gateReason = "";
	private static boolean aiGateRequested = false;
	private static boolean aiGateApproved = false;
	private static long aiGateHoldMs = 0L;
	private static String aiGateNote = "";
	private static long chatCacheMs = 0L;
	private static int chatCacheCount = 0;

	private AutoSender() {}

	public static int sentCount() {
		return sentCount;
	}

	public static String lastSentText() {
		return lastSentText;
	}

	public static int activeCount() {
		int n = 0;
		for (Config.AutoMessage m : Config.get().autosend_messages) {
			if (isRunnable(m)) n++;
		}
		return n;
	}

	private static boolean isRunnable(Config.AutoMessage m) {
		return m != null && m.on && m.text != null && !clean(m.text).isEmpty();
	}

	public static String clean(String raw) {
		if (raw == null) return "";
		String s = raw.replace('\u00a7', ' ').replaceAll("\\p{Cntrl}+", " ").trim();
		if (s.length() > 250) s = s.substring(0, 250).trim();
		return s;
	}

	public static int effectiveCooldownSec(Config.AutoMessage m) {
		int base = Math.max(5, Math.min(86_400, Config.get().autosend_interval_sec));
		if (m != null && m.cooldown_sec >= 5) return Math.min(86_400, m.cooldown_sec);
		return base;
	}

	/** Сбрасывает таймеры (при включении, смене КД или режима). Первая отправка — после полного интервала. */
	public static void resetTimers() {
		long now = System.currentTimeMillis();
		gateBaseMs = now;
		gateHoldUntilMs = 0L;
		gateBlocked = false;
		gateReason = "";
		aiGateRequested = false;
		aiGateApproved = false;
		aiGateHoldMs = 0L;
		aiGateNote = "";
		Config cfg = Config.get();
		int base = Math.max(5, Math.min(86_400, cfg.autosend_interval_sec));
		nextGlobalAtMs = now + base * 1000L;
		NEXT_BY_ID.clear();
		for (Config.AutoMessage m : cfg.autosend_messages) {
			if (isRunnable(m)) {
				NEXT_BY_ID.put(m.id, now + effectiveCooldownSec(m) * 1000L);
			}
		}
	}

	/** Вызывается каждый тик клиента (END_CLIENT_TICK). */
	public static void tick() {
		Config cfg = Config.get();
		boolean allowed = cfg.autosend_enabled
			&& !cfg.safe_mode
			&& AuthManager.isUnlocked()
			&& (!cfg.autosend_require_bot || cfg.enabled);
		Minecraft mc = Minecraft.getInstance();
		boolean inWorld = mc != null && mc.getConnection() != null && mc.player != null;

		if (!allowed || !inWorld) {
			wasRunning = false;
			return;
		}

		List<Config.AutoMessage> active = activeList(cfg);
		if (active.isEmpty()) {
			wasRunning = false;
			return;
		}

		long now = System.currentTimeMillis();
		if (!wasRunning) {
			wasRunning = true;
			resetTimers();
			return;
		}

		if (now - lastAnySendAtMs < MIN_GAP_MS) return;

		if (cfg.autosend_per_message) {
			// Чистим устаревшие id и ставим таймер новым включённым сообщениям.
			NEXT_BY_ID.keySet().removeIf(id -> active.stream().noneMatch(m -> m.id.equals(id)));
			for (Config.AutoMessage m : active) {
				long due = NEXT_BY_ID.computeIfAbsent(m.id, k -> now + effectiveCooldownSec(m) * 1000L);
				if (now >= due) {
					if (!gate(mc, now, m)) return;
					dispatch(mc, m, now);
					NEXT_BY_ID.put(m.id, now + effectiveCooldownSec(m) * 1000L);
					return;
				}
			}
			return;
		}

		int base = Math.max(5, Math.min(86_400, cfg.autosend_interval_sec));
		if (nextGlobalAtMs <= 0L) {
			nextGlobalAtMs = now + base * 1000L;
			return;
		}
		if (now < nextGlobalAtMs) return;

		Config.AutoMessage picked = peekNext(active, cfg.autosend_random);
		if (picked == null) return;
		if (!gate(mc, now, picked)) return; // чат тихий или ИИ против - ждём
		advanceRound(active);
		dispatch(mc, picked, now);
		nextGlobalAtMs = now + base * 1000L;
	}

	// ------------------------------------------------------------------ гейт активности чата

	/** Сколько сообщений игроков пришло после последней автоотправки (с кэшем на 1 с). */
	private static int chatCount() {
		long now = System.currentTimeMillis();
		if (now - chatCacheMs < 1_000L) return chatCacheCount;
		long base = Math.max(gateBaseMs, lastAnySendAtMs);
		chatCacheCount = ChatListener.playerMessagesSince(base);
		chatCacheMs = now;
		return chatCacheCount;
	}

	public static int minChat() {
		return Math.max(1, Math.min(50, Config.get().autosend_min_chat));
	}

	/** Строка о том, сколько сообщений игроков набралось с прошлой отправки. */
	public static String chatGateInfo() {
		return "сообщений игроков после отправки: " + chatCount() + " из " + minChat();
	}

	/** true - можно отправлять; false - отправка отложена (сообщение-повод пишем в gateReason). */
	private static boolean gate(Minecraft mc, long now, Config.AutoMessage m) {
		Config cfg = Config.get();
		if (!cfg.autosend_chat_gate && !cfg.autosend_ai_gate) {
			storeGate(false, "");
			return true;
		}
		if (now < gateHoldUntilMs || now < aiGateHoldMs) return false; // пауза ещё идёт
		int min = minChat();
		if (cfg.autosend_chat_gate) {
			int count = chatCount();
			if (count < min) {
				storeGate(true, "ждёт активности в чате (" + count + "/" + min + ")");
				postpone(m);
				return false;
			}
		}
		if (cfg.autosend_ai_gate) {
			if (aiGateApproved) {
				aiGateApproved = false;
				storeGate(false, "");
				return true;
			}
			if (!aiGateRequested) {
				storeGate(true, "спрашиваю ИИ, уместно ли отправить сейчас");
				askAi(m);
			}
			return false;
		}
		storeGate(false, "");
		return true;
	}

	private static void storeGate(boolean blocked, String reason) {
		gateBlocked = blocked;
		gateReason = reason == null ? "" : reason;
	}

	/** Вариант А ("probe") - просто перепроверяем позже, таймер не двигаем. Вариант Б ("delay") - сдвигаем таймер. */
	private static void postpone(Config.AutoMessage m) {
		Config cfg = Config.get();
		long retry = Math.max(5, Math.min(600, cfg.autosend_gate_retry_sec)) * 1000L;
		long now = System.currentTimeMillis();
		gateHoldUntilMs = now + retry;
		if (!"delay".equalsIgnoreCase(cfg.autosend_gate_mode)) return;
		if (m != null && cfg.autosend_per_message) {
			Long due = NEXT_BY_ID.get(m.id);
			NEXT_BY_ID.put(m.id, (due == null ? now : Math.max(due, now)) + retry);
			return;
		}
		nextGlobalAtMs = Math.max(nextGlobalAtMs, now) + retry;
	}

	/** Спрашиваем ИИ, уместно ли отправить заготовленное сообщение прямо сейчас. */
	private static void askAi(Config.AutoMessage m) {
		aiGateRequested = true;
		String msg = m == null ? "" : clean(m.text);
		List<String> lines = ChatListener.recentLines(20);
		StringBuilder chat = new StringBuilder();
		for (String l : lines) chat.append(l).append('\n');
		String me = "";
		try {
			me = Minecraft.getInstance().getUser().getName();
		} catch (Exception ignored) {
		}
		String system = "Ты решаешь, уместно ли боту-помощнику отправить заготовленное сообщение в игровой чат сервера прямо сейчас. "
			+ "Ответь ровно одним словом: ДА или НЕТ. Без пояснений.";
		String user = "Заготовленное сообщение бота:\n<<<\n" + msg + "\n>>>\n\n"
			+ "Последние сообщения чата (от старых к новым; строки от ника " + (me.isEmpty() ? "бота" : me)
			+ " - это прошлые сообщения самого бота):\n<<<\n" + chat.toString().strip() + "\n>>>\n\n"
			+ "Отвечай НЕТ, если чат мёртвый/пустой, идёт спор или флуд, игроки обсуждают другое и вставка будет мешать, "
			+ "или бот только что уже писал и его сообщений в чате больше, чем сообщений игроков. "
			+ "Отвечай ДА, если игроки общаются и сообщение будет уместно.";
		AiClient.chat(system, user, 120).whenComplete((reply, err) -> Minecraft.getInstance().execute(() -> {
			aiGateRequested = false;
			if (err != null) { // ИИ недоступен - не блокируем отправку
				aiGateApproved = true;
				aiGateNote = "ИИ недоступен";
				return;
			}
			String raw = reply == null ? "" : reply.strip().toUpperCase(java.util.Locale.ROOT);
			boolean no = raw.contains("НЕТ") || raw.contains("NO") || raw.contains("НЕ СТОИТ");
			boolean yes = !no && (raw.contains("ДА") || raw.contains("YES"));
			aiGateNote = raw.length() > 60 ? raw.substring(0, 60) : raw;
			if (yes) {
				aiGateApproved = true;
				storeGate(false, "");
				return;
			}
			storeGate(true, "ИИ: сейчас неуместно" + (aiGateNote.isEmpty() ? "" : " (" + aiGateNote + ")"));
			aiGateHoldMs = System.currentTimeMillis()
				+ Math.max(60_000L, Math.max(5, Math.min(600, Config.get().autosend_gate_retry_sec)) * 1000L);
			Config.AutoMessage cur = null;
			for (Config.AutoMessage am : Config.get().autosend_messages) {
				if (am.on && clean(am.text).equals(clean(m == null ? "" : m.text))) {
					cur = am;
					break;
				}
			}
			postpone(cur);
		}));
	}

	private static List<Config.AutoMessage> activeList(Config cfg) {
		List<Config.AutoMessage> out = new ArrayList<>();
		for (Config.AutoMessage m : cfg.autosend_messages) {
			if (isRunnable(m)) out.add(m);
		}
		return out;
	}

	/** Кого отправили бы следующим, не сдвигая порядок (чтобы отложенная отправка не «съедала» очередь). */
	private static Config.AutoMessage peekNext(List<Config.AutoMessage> active, boolean randomOrder) {
		if (active.isEmpty()) return null;
		if (active.size() == 1) return active.get(0);
		if (randomOrder) return pickNext(active, true);
		return active.get(Math.floorMod(roundIndex, active.size()));
	}

	/** Сдвигает очередь «по очереди» после реальной отправки. */
	private static void advanceRound(List<Config.AutoMessage> active) {
		if (active.isEmpty()) return;
		roundIndex = (Math.floorMod(roundIndex, active.size()) + 1) % active.size();
	}

	private static Config.AutoMessage pickNext(List<Config.AutoMessage> active, boolean randomOrder) {
		if (active.isEmpty()) return null;
		if (active.size() == 1) return active.get(0);
		if (randomOrder) {
			List<Config.AutoMessage> candidates = new ArrayList<>(active.size());
			for (Config.AutoMessage m : active) {
				if (!m.id.equals(lastSentId)) candidates.add(m);
			}
			if (candidates.isEmpty()) candidates = active;
			return candidates.get(RNG.nextInt(candidates.size()));
		}
		if (roundIndex >= active.size()) roundIndex = 0;
		Config.AutoMessage m = active.get(roundIndex);
		roundIndex = (roundIndex + 1) % active.size();
		return m;
	}

	private static boolean dispatch(Minecraft mc, Config.AutoMessage m, long now) {
		if (mc == null || mc.getConnection() == null) return false;
		String msg = clean(m.text);
		if (msg.isEmpty()) return false;

		Runnable sendTask = () -> {
			if (mc.getConnection() == null) return;
			if (msg.startsWith("/")) {
				String cmd = msg.substring(1).trim();
				if (cmd.isEmpty()) return;
				Learner.SELF.add(cmd);
				mc.getConnection().sendCommand(cmd);
			} else {
				mc.getConnection().sendChat(msg);
			}
		};
		if (mc.isSameThread()) sendTask.run();
		else mc.execute(sendTask);

		lastAnySendAtMs = now;
		lastSentId = m.id;
		lastSentText = msg;
		sentCount++;
		return true;
	}

	/** Ручная отправка конкретного сообщения (не требует включённого таймера). */
	public static boolean sendNow(Config.AutoMessage m) {
		if (!AuthManager.isUnlocked() || m == null) return false;
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.getConnection() == null) return false;
		long now = System.currentTimeMillis();
		if (!dispatch(mc, m, now)) return false;
		if (Config.get().autosend_per_message) {
			NEXT_BY_ID.put(m.id, now + effectiveCooldownSec(m) * 1000L);
		} else {
			int base = Math.max(5, Math.min(86_400, Config.get().autosend_interval_sec));
			nextGlobalAtMs = now + base * 1000L;
		}
		return true;
	}

	/** Ручная отправка следующего активного сообщения. */
	public static boolean sendNextNow() {
		Config cfg = Config.get();
		List<Config.AutoMessage> active = activeList(cfg);
		if (active.isEmpty()) return false;
		Config.AutoMessage next = pickNext(active, cfg.autosend_random);
		return sendNow(next);
	}

	public static long nextInSec(Config.AutoMessage m) {
		Config cfg = Config.get();
		if (!cfg.autosend_enabled || !wasRunning || !isRunnable(m)) return -1L;
		if (!cfg.autosend_per_message) return -1L;
		Long due = NEXT_BY_ID.get(m.id);
		if (due == null) return -1L;
		return Math.max(0L, (due - System.currentTimeMillis() + 999L) / 1000L);
	}

	public static long nextGlobalInSec() {
		Config cfg = Config.get();
		if (!cfg.autosend_enabled || !wasRunning || activeCount() == 0) return -1L;
		long now = System.currentTimeMillis();
		if (cfg.autosend_per_message) {
			long best = Long.MAX_VALUE;
			for (Config.AutoMessage m : cfg.autosend_messages) {
				if (!isRunnable(m)) continue;
				Long due = NEXT_BY_ID.get(m.id);
				if (due != null) best = Math.min(best, due);
			}
			if (best == Long.MAX_VALUE) return -1L;
			return Math.max(0L, (best - now + 999L) / 1000L);
		}
		if (nextGlobalAtMs <= 0L) return -1L;
		return Math.max(0L, (nextGlobalAtMs - now + 999L) / 1000L);
	}

	public static String statusLine() {
		Config cfg = Config.get();
		if (!cfg.autosend_enabled) return "выключено";
		if (cfg.safe_mode) return "пауза (безопасный режим)";
		if (cfg.autosend_require_bot && !cfg.enabled) return "пауза (бот выключен)";
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.getConnection() == null || mc.player == null) return "ждёт входа на сервер";
		if (activeCount() == 0) return "нет включённых сообщений";
		if (gateBlocked && !gateReason.isEmpty()) {
			long wait = Math.max(0L, (gateHoldUntilMs - System.currentTimeMillis() + 999L) / 1000L);
			return gateReason + (wait > 0L ? ", проверка через " + formatDuration(wait) : "");
		}
		long sec = nextGlobalInSec();
		if (sec < 0L) return "запускается...";
		return "следующее через " + formatDuration(sec);
	}

	public static String formatDuration(long sec) {
		if (sec < 60L) return sec + " с";
		if (sec < 3600L) {
			long m = sec / 60L;
			long s = sec % 60L;
			return s == 0 ? m + " мин" : m + " мин " + s + " с";
		}
		long h = sec / 3600L;
		long m = (sec % 3600L) / 60L;
		return m == 0 ? h + " ч" : h + " ч " + m + " мин";
	}
}
