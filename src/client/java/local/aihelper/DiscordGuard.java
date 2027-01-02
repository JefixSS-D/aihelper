package local.aihelper;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Фоновый наблюдатель за демонстрацией экрана в Discord (и опционально OBS/браузерах, только Windows).
 * Когда запускается демка:
 * - мгновенно скрывает окно оверлея / обычное меню,
 * - очищает прошлые [AI]-сообщения из чата (с сохранением в RAM для кнопки «Вернуть сообщения»),
 * - подавляет вывод новых [AI]-сообщений и тостов на время демки.
 */
public final class DiscordGuard {
	private static final long FAST_POLL_MS = 45L;
	private static final long SLOW_POLL_MS = 1_000L;
	private static final long RESTORE_DEBOUNCE_MS = 1_200L;

	private static volatile ScheduledExecutorService exec;
	private static volatile boolean sharing = false;
	/** Ручной режим: включён клавишей/кнопкой, не зависит от детекта Discord. */
	private static volatile boolean manual = false;
	private static volatile String source = "";
	private static volatile String lastDiag = "";
	private static volatile boolean startupLogged = false;
	private static long quietSinceMs = 0L;
	private static long lastSlowCheckMs = 0L;
	private static String lastSlowHit = null;
	private static boolean prevFastActive = false;

	private DiscordGuard() {}

	public static boolean isSharing() {
		return sharing;
	}

	public static String source() {
		return source;
	}

	public static boolean isManual() {
		return manual;
	}

	/** Включает/выключает ручной режим демки: прячет всё сразу, не полагаясь на детект Discord. */
	public static synchronized void setManual(boolean on) {
		if (manual == on) return;
		manual = on;
		if (on) {
			sharing = true;
			source = "вручную";
			quietSinceMs = 0L;
			AiHelperClient.LOG.info("Manual demo mode ON — hiding instantly");
			PanicMode.hideForStream(Config.get().keep_stealth_overlay_on_share);
			Toasts.add(Toasts.Kind.LEARNING, "Демка (вручную): скрыто", "Та же клавиша вернёт всё обратно", 0xFF5FB4FF);
		} else {
			sharing = false;
			source = "";
			quietSinceMs = 0L;
			lastSlowHit = null;
			AiHelperClient.LOG.info("Manual demo mode OFF — restoring");
			PanicMode.restoreAfterStream();
			Toasts.add(Toasts.Kind.LEARNING, "Демка (вручную): возвращено", "Обычный режим", 0xFF55D47C);
		}
	}

	public static void toggleManual() {
		setManual(!manual);
	}

	public static String lastDiag() {
		return lastDiag;
	}

	/** Немедленно пишет диагностику Windows ConsentStore / окон Discord в latest.log и возвращает строку-сводку. */
	public static String logDiagnosticsNow() {
		if (!WinCapture.isWindows()) return "доступно только на Windows 10/11";
		String diag = WinCapture.dumpCaptureDiagnostics();
		lastDiag = diag;
		AiHelperClient.LOG.info("DiscordGuard diagnostics: {}", diag);
		return diag;
	}

	public static synchronized void start() {
		if (!WinCapture.isWindows() || exec != null) return;
		exec = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "aihelper-discord-guard");
			t.setDaemon(true);
			return t;
		});
		exec.scheduleWithFixedDelay(DiscordGuard::pollSafe, 500L, FAST_POLL_MS, TimeUnit.MILLISECONDS);
		StealthOverlay.preloadAsync();
	}

	public static synchronized void stop() {
		ScheduledExecutorService s = exec;
		exec = null;
		if (s != null) s.shutdownNow();
		sharing = false;
		source = "";
		quietSinceMs = 0L;
		lastSlowHit = null;
		prevFastActive = false;
	}

	private static void pollSafe() {
		try {
			Config cfg = Config.get();
			long now = System.currentTimeMillis();
			if (manual) {
				// Ручной режим главнее детекта: не даём авто-логике вернуть окно/чат.
				sharing = true;
				source = "вручную";
				WinCapture.runningClient();
				return;
			}
			// Раз в ~5 с обновляем кэш «какой клиент Discord запущен» (нужен для подсказок в UI).
			WinCapture.runningClient();
			if (!cfg.auto_hide_on_discord_share && !cfg.auto_hide_on_obs && !cfg.auto_hide_on_any_capture) {
				sharing = false;
				source = "";
				quietSinceMs = 0L;
				lastSlowHit = null;
				prevFastActive = false;
				if (!startupLogged) {
					startupLogged = true;
					String diag = WinCapture.dumpCaptureDiagnostics();
					lastDiag = diag;
					AiHelperClient.LOG.info("DiscordGuard started (all disabled): {}", diag);
				}
				return;
			}

			// Быстрый путь каждые 45 мс: только Files.size() на логах OBS и Discord (~0.04 мс).
			String fastHit = WinCapture.detectFastLogCapture(cfg.auto_hide_on_discord_share, cfg.auto_hide_on_obs);
			boolean fastActive = (fastHit != null);
			if (prevFastActive && !fastActive) {
				// Лог-захват только что остановился — немедленно перепроверяем OS-источники.
				lastSlowCheckMs = 0L;
			}
			prevFastActive = fastActive;

			String detected = fastHit;
			if (detected == null) {
				if ((now - lastSlowCheckMs) >= SLOW_POLL_MS) {
					lastSlowCheckMs = now;
					lastSlowHit = WinCapture.detectSlowOsCapture(
						cfg.auto_hide_on_discord_share,
						cfg.auto_hide_on_obs,
						cfg.auto_hide_on_any_capture);
				}
				detected = lastSlowHit;
			}

			boolean nowSharing = (detected != null);
			if (nowSharing) {
				quietSinceMs = 0L;
				if (!sharing) {
					sharing = true;
					source = detected;
					AiHelperClient.LOG.info("Screen share detected ({}) — hiding instantly & purging AI messages (keepStealth={})",
						detected, cfg.keep_stealth_overlay_on_share);
					PanicMode.hideForStream(cfg.keep_stealth_overlay_on_share);
				} else {
					source = detected;
				}
			} else if (sharing) {
				if (quietSinceMs == 0L) {
					quietSinceMs = now;
				} else if ((now - quietSinceMs) >= RESTORE_DEBOUNCE_MS) {
					// Пауза ~1.2 с, чтобы переключение с окна на весь экран не мигало чатом и окном туда-сюда.
					sharing = false;
					source = "";
					quietSinceMs = 0L;
					if (cfg.auto_restore_after_share) {
						PanicMode.restoreAfterStream();
					} else {
						AiHelperClient.LOG.info("Screen share ended (auto-restore disabled)");
					}
				}
			}

			if (!startupLogged) {
				startupLogged = true;
				String diag = WinCapture.dumpCaptureDiagnostics();
				lastDiag = diag;
				AiHelperClient.LOG.info("DiscordGuard started (discord={}, obs={}, any_capture={}): {}",
					cfg.auto_hide_on_discord_share, cfg.auto_hide_on_obs, cfg.auto_hide_on_any_capture, diag);
			}
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("DiscordGuard poll error: {}", t.toString());
		}
	}
}
