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
	private static volatile ScheduledExecutorService exec;
	private static volatile boolean sharing = false;
	private static volatile String source = "";
	private static volatile String lastDiag = "";
	private static volatile boolean startupLogged = false;
	private static int quietPolls = 0;

	private DiscordGuard() {}

	public static boolean isSharing() {
		return sharing;
	}

	public static String source() {
		return source;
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
		exec.scheduleWithFixedDelay(DiscordGuard::pollSafe, 1500L, 700L, TimeUnit.MILLISECONDS);
	}

	public static synchronized void stop() {
		ScheduledExecutorService s = exec;
		exec = null;
		if (s != null) s.shutdownNow();
		sharing = false;
		source = "";
	}

	private static void pollSafe() {
		try {
			Config cfg = Config.get();
			if (!startupLogged) {
				startupLogged = true;
				String diag = WinCapture.dumpCaptureDiagnostics();
				lastDiag = diag;
				AiHelperClient.LOG.info("DiscordGuard started (discord={}, obs={}, any_capture={}): {}",
					cfg.auto_hide_on_discord_share, cfg.auto_hide_on_obs, cfg.auto_hide_on_any_capture, diag);
			}
			if (!cfg.auto_hide_on_discord_share && !cfg.auto_hide_on_obs && !cfg.auto_hide_on_any_capture) {
				sharing = false;
				source = "";
				quietPolls = 0;
				return;
			}
			String detected = WinCapture.detectScreenShare(
				cfg.auto_hide_on_discord_share,
				cfg.auto_hide_on_obs,
				cfg.auto_hide_on_any_capture);
			boolean nowSharing = detected != null;
			if (nowSharing) {
				quietPolls = 0;
				if (!sharing) {
					sharing = true;
					source = detected;
					AiHelperClient.LOG.info("Screen share detected ({}) — purging AI messages (keepStealth={})",
						detected, cfg.keep_stealth_overlay_on_share);
					PanicMode.hideForStream(cfg.keep_stealth_overlay_on_share);
				} else {
					source = detected;
				}
			} else if (sharing) {
				quietPolls++;
				// Небольшая пауза (~1.4 с), чтобы переключение с окна на экран не мигало чатом туда-сюда.
				if (quietPolls >= 2) {
					sharing = false;
					source = "";
					quietPolls = 0;
					if (cfg.auto_restore_after_share) {
						PanicMode.restoreAfterStream();
					} else {
						AiHelperClient.LOG.info("Screen share ended (auto-restore disabled)");
					}
				}
			}
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("DiscordGuard poll error: {}", t.toString());
		}
	}
}
