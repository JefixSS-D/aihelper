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
				AiHelperClient.LOG.info("DiscordGuard started (auto_hide={}, any_capture={}): {}",
					cfg.auto_hide_on_discord_share, cfg.auto_hide_on_any_capture, diag);
			}
			if (!cfg.auto_hide_on_discord_share) {
				sharing = false;
				source = "";
				return;
			}
			String detected = WinCapture.detectScreenShare(cfg.auto_hide_on_any_capture);
			boolean nowSharing = detected != null;
			if (nowSharing && !sharing) {
				sharing = true;
				source = detected;
				AiHelperClient.LOG.info("Screen share detected ({}) — hiding overlay and purging AI messages", detected);
				PanicMode.hideForStream();
			} else if (!nowSharing && sharing) {
				sharing = false;
				source = "";
				AiHelperClient.LOG.info("Screen share ended");
			} else if (nowSharing) {
				source = detected;
			}
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("DiscordGuard poll error: {}", t.toString());
		}
	}
}
