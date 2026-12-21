package local.aihelper;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Фоновый наблюдатель за демонстрацией экрана в Discord (только Windows).
 * Когда пользователь запускает демку в Discord:
 * - мгновенно скрывает окно оверлея / обычное меню,
 * - очищает прошлые [AI]-сообщения из чата (с сохранением в RAM для кнопки «Вернуть сообщения»),
 * - подавляет вывод новых [AI]-сообщений и тостов на время демки.
 */
public final class DiscordGuard {
	private static volatile ScheduledExecutorService exec;
	private static volatile boolean sharing = false;
	private static volatile String source = "";

	private DiscordGuard() {}

	public static boolean isSharing() {
		return sharing;
	}

	public static String source() {
		return source;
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
			if (!Config.get().auto_hide_on_discord_share) {
				sharing = false;
				source = "";
				return;
			}
			String detected = WinCapture.detectDiscordScreenShare();
			boolean nowSharing = detected != null;
			if (nowSharing && !sharing) {
				sharing = true;
				source = detected;
				AiHelperClient.LOG.info("Discord screen share detected ({}) — hiding overlay and purging AI messages", detected);
				PanicMode.hideForStream();
			} else if (!nowSharing && sharing) {
				sharing = false;
				source = "";
				AiHelperClient.LOG.info("Discord screen share ended");
			} else if (nowSharing) {
				source = detected;
			}
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("DiscordGuard poll error: {}", t.toString());
		}
	}
}
