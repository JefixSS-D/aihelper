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

		Config.AutoMessage picked = pickNext(active, cfg.autosend_random);
		if (picked != null) {
			dispatch(mc, picked, now);
			nextGlobalAtMs = now + base * 1000L;
		}
	}

	private static List<Config.AutoMessage> activeList(Config cfg) {
		List<Config.AutoMessage> out = new ArrayList<>();
		for (Config.AutoMessage m : cfg.autosend_messages) {
			if (isRunnable(m)) out.add(m);
		}
		return out;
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
