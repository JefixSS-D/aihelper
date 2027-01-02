package local.aihelper;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Проверка и безопасная подготовка обновлений через GitHub Releases.
 * Не отправляет API-ключи, содержимое конфигурации или чат. Не запускает скачанный JAR.
 */
public final class Updater {
	public enum State {
		IDLE, CHECKING, UP_TO_DATE, UPDATE_AVAILABLE, DOWNLOADING, STAGED, ERROR
	}

	private static final int MAX_REDIRECTS = 5;
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);
	private static final Duration API_TIMEOUT = Duration.ofSeconds(15);
	private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(60);

	private static final HttpClient HTTP = HttpClient.newBuilder()
		.connectTimeout(CONNECT_TIMEOUT)
		.followRedirects(HttpClient.Redirect.NEVER)
		.build();

	private static final AtomicBoolean APPLY_TRIGGERED = new AtomicBoolean(false);
	private static final AtomicBoolean BUSY = new AtomicBoolean(false);
	private static final AtomicReference<Component> PENDING_CHAT = new AtomicReference<>(null);

	private static volatile State state = State.IDLE;
	private static volatile String status = "не проверялось";
	private static volatile String latestVersion = "";
	private static volatile String latestUrl = "";
	private static volatile String latestNotes = "";
	private static volatile String stagedVersion = "";
	private static volatile String stagedFile = "";
	private static volatile UpdateCore.ReleaseInfo lastRelease = null;

	private static volatile String currentVersion = "0.0.0";
	private static volatile Path modsDir = null;
	private static volatile Path activeJar = null;

	private Updater() {}

	public static String currentVersion() { return currentVersion; }
	public static State state() { return state; }
	public static String status() { return status; }
	public static String latestVersion() { return latestVersion; }
	public static String latestUrl() { return latestUrl; }
	public static String latestNotes() { return latestNotes; }
	public static String stagedVersion() { return stagedVersion; }
	public static String stagedFile() { return stagedFile; }
	public static boolean busy() { return BUSY.get(); }
	public static boolean hasUpdate() { return state == State.UPDATE_AVAILABLE || state == State.DOWNLOADING; }
	public static boolean hasStaged() { return state == State.STAGED && !stagedVersion.isEmpty(); }

	public static Path updatesDir() {
		return Config.dir().resolve("updates");
	}

	private static Path pendingFile() {
		return updatesDir().resolve("pending.json");
	}

	private static Path rollbackDir() {
		return updatesDir().resolve("rollback");
	}

	private static Path applyLogFile() {
		return updatesDir().resolve("apply.log");
	}

	public static void start() {
		try {
			FabricLoader loader = FabricLoader.getInstance();
			modsDir = loader.getGameDir().resolve("mods").toAbsolutePath().normalize();
			Optional<ModContainer> self = loader.getModContainer(UpdateCore.MOD_ID);
			if (self.isPresent()) {
				currentVersion = self.get().getMetadata().getVersion().getFriendlyString();
				activeJar = resolveActiveJar(self.get().getOrigin(), modsDir);
			}
			Runtime.getRuntime().addShutdownHook(new Thread(Updater::onStopping, "aihelper-update-apply"));
			cleanupAndInspectPending();
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось инициализировать проверку обновлений: {}", e.toString());
		}

		if (Config.get().update_check && state != State.STAGED) {
			checkNow(Config.get().autoUpdate());
		}
	}

	private static Path resolveActiveJar(ModOrigin origin, Path expectedModsDir) {
		if (origin == null || origin.getKind() != ModOrigin.Kind.PATH || expectedModsDir == null) return null;
		List<Path> paths = origin.getPaths();
		if (paths == null) return null;
		for (Path p : paths) {
			if (p == null) continue;
			Path norm = p.toAbsolutePath().normalize();
			if (norm.getParent() != null
				&& norm.getParent().equals(expectedModsDir)
				&& Files.isRegularFile(norm)
				&& UpdateCore.isSafeJarName(norm.getFileName().toString())) {
				return norm;
			}
		}
		return null;
	}

	private static void cleanupAndInspectPending() {
		Path dir = updatesDir();
		if (!Files.isDirectory(dir)) return;

		// Удаляем старые незавершённые загрузки (.part старше суток).
		long cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L;
		try (var stream = Files.list(dir)) {
			stream.filter(p -> {
				String n = p.getFileName().toString();
				return (n.endsWith(".part") || n.endsWith(".tmp")) && Files.isRegularFile(p);
			}).forEach(p -> {
				try {
					if (Files.getLastModifiedTime(p).toMillis() < cutoff) Files.deleteIfExists(p);
				} catch (IOException ignored) {
				}
			});
		} catch (IOException ignored) {
		}

		inspectApplyLog();

		UpdateCore.PendingUpdate pending = UpdateCore.readPending(pendingFile());
		if (pending == null) {
			try {
				if (Files.exists(pendingFile())) {
					Files.deleteIfExists(pendingFile());
					AiHelperClient.LOG.warn("Удалён повреждённый pending.json обновления");
				}
			} catch (IOException ignored) {
			}
			return;
		}

		if (UpdateCore.compareVersions(currentVersion, pending.version()) >= 0) {
			safeDeletePendingFiles(pending);
			status = "обновлён до " + currentVersion;
			state = State.UP_TO_DATE;
			AiHelperClient.LOG.info("EvoAIChatHelper успешно обновлён до версии {}", currentVersion);
			queueChat(Component.literal(ChatListener.MARK + "Обновление установлено! Текущая версия: " + currentVersion).withColor(0x6EE7A0));
			return;
		}

		Path stagedPath = safeChild(dir, pending.file());
		if (stagedPath == null || !Files.isRegularFile(stagedPath)) {
			safeDeletePendingFiles(pending);
			return;
		}

		String err = UpdateCore.verifyJar(stagedPath, UpdateCore.MOD_ID, pending.version(), pending.sha256());
		if (err != null) {
			AiHelperClient.LOG.warn("Подготовленное обновление не прошло повторную проверку ({}), отменено", err);
			safeDeletePendingFiles(pending);
			return;
		}

		stagedVersion = pending.version();
		stagedFile = pending.file();
		latestVersion = pending.version();
		state = State.STAGED;
		status = "готово к установке v" + stagedVersion + " (полностью закройте Minecraft)";
		AiHelperClient.LOG.info("Обнаружено подготовленное обновление EvoAIChatHelper v{} ({})", stagedVersion, stagedFile);
	}

	private static void inspectApplyLog() {
		Path log = applyLogFile();
		if (!Files.isRegularFile(log)) return;
		try {
			List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
			if (!lines.isEmpty()) {
				String last = lines.get(lines.size() - 1).strip();
				if (!last.isEmpty()) AiHelperClient.LOG.info("Результат применения обновления: {}", last);
			}
			if (Files.size(log) > 32 * 1024) {
				int from = Math.max(0, lines.size() - 40);
				Files.write(log, lines.subList(from, lines.size()), StandardCharsets.UTF_8);
			}
		} catch (IOException ignored) {
		}
	}

	public static void checkNow(boolean allowAutoDownload) {
		if (!BUSY.compareAndSet(false, true)) return;
		state = State.CHECKING;
		status = "проверка GitHub Releases...";
		Thread t = new Thread(() -> {
			try {
				runCheck(allowAutoDownload);
			} catch (Exception e) {
				String msg = friendlyError(e);
				state = State.ERROR;
				status = "не удалось проверить: " + msg;
				AiHelperClient.LOG.warn("Проверка обновлений EvoAIChatHelper завершилась ошибкой: {}", e.toString());
			} finally {
				BUSY.set(false);
			}
		}, "aihelper-updater");
		t.setDaemon(true);
		t.start();
	}

	private static void runCheck(boolean allowAutoDownload) throws Exception {
		String repo = UpdateCore.DEFAULT_REPO;
		if (!UpdateCore.isValidRepo(repo)) throw new IOException("некорректное имя репозитория");
		String apiUrl = "https://api.github.com/repos/" + repo + "/releases/latest";

		HttpResponse<byte[]> resp = getWithSafeRedirects(
			apiUrl,
			API_TIMEOUT,
			1024 * 1024,
			"application/vnd.github+json"
		);

		int code = resp.statusCode();
		if (code == 404) {
			state = State.ERROR;
			status = "релизы недоступны (нет релизов или репозиторий приватный)";
			AiHelperClient.LOG.warn("GitHub Releases вернул HTTP 404 для {}. Если репозиторий приватный, сделайте его публичным или скачивайте релизы вручную.", repo);
			return;
		}
		if (code == 403 || code == 429) {
			state = State.ERROR;
			status = "GitHub временно ограничил запросы (HTTP " + code + ")";
			AiHelperClient.LOG.warn("GitHub Releases вернул HTTP {}", code);
			return;
		}
		if (code / 100 != 2) {
			state = State.ERROR;
			status = "ошибка GitHub API (HTTP " + code + ")";
			return;
		}

		String body = new String(resp.body(), StandardCharsets.UTF_8);
		UpdateCore.ReleaseInfo release = UpdateCore.parseRelease(body, repo);
		if (release == null) {
			state = State.UP_TO_DATE;
			status = "стабильных релизов пока нет";
			return;
		}

		lastRelease = release;
		latestVersion = release.version();
		latestUrl = release.htmlUrl();
		latestNotes = release.body() == null ? "" : release.body();

		if (UpdateCore.compareVersions(release.version(), currentVersion) <= 0) {
			state = State.UP_TO_DATE;
			status = "актуальная версия (" + currentVersion + ")";
			AiHelperClient.LOG.info("EvoAIChatHelper актуален: {} (последний релиз: {})", currentVersion, release.tagName());
			return;
		}

		state = State.UPDATE_AVAILABLE;
		status = "доступна версия " + release.version() + " (текущая " + currentVersion + ")";
		AiHelperClient.LOG.info("Доступно обновление EvoAIChatHelper: {} -> {} ({})", currentVersion, release.version(), release.htmlUrl());

		if (!allowAutoDownload) {
			notifyUpdateAvailable(release);
			return;
		}

		if (release.jarAsset() == null) {
			status = "доступна " + release.version() + ", но JAR не найден в релизе";
			notifyUpdateAvailable(release);
			return;
		}

		stageReleaseInternal(release);
	}

	/** Запускает ручную загрузку и подготовку ранее найденного релиза. */
	public static void downloadStaged() {
		UpdateCore.ReleaseInfo release = lastRelease;
		if (release == null || release.jarAsset() == null) {
			checkNow(true);
			return;
		}
		if (!BUSY.compareAndSet(false, true)) return;
		Thread t = new Thread(() -> {
			try {
				stageReleaseInternal(release);
			} catch (Exception e) {
				state = State.UPDATE_AVAILABLE;
				status = "не удалось скачать: " + friendlyError(e);
				AiHelperClient.LOG.warn("Ошибка загрузки обновления EvoAIChatHelper: {}", e.toString());
				onClientThread(() -> Toasts.add(Toasts.Kind.ERROR, "Ошибка обновления", status, 0xFFF0666A));
			} finally {
				BUSY.set(false);
			}
		}, "aihelper-updater");
		t.setDaemon(true);
		t.start();
	}

	private static void stageReleaseInternal(UpdateCore.ReleaseInfo release) throws Exception {
		if (activeJar == null || modsDir == null) {
			state = State.UPDATE_AVAILABLE;
			status = "доступна " + release.version() + " (автозамена доступна только для установленного JAR в mods/)";
			notifyUpdateAvailable(release);
			return;
		}

		UpdateCore.AssetInfo jar = release.jarAsset();
		if (jar == null) {
			state = State.UPDATE_AVAILABLE;
			status = "доступна " + release.version() + ", JAR-файл отсутствует";
			notifyUpdateAvailable(release);
			return;
		}

		state = State.DOWNLOADING;
		status = "проверка SHA-256 и загрузка " + jar.name() + "...";

		String checksumFileHash = null;
		if (release.checksumAsset() != null) {
			try {
				HttpResponse<byte[]> sumResp = getWithSafeRedirects(
					release.checksumAsset().downloadUrl(),
					API_TIMEOUT,
					UpdateCore.MAX_CHECKSUM_BYTES,
					"text/plain"
				);
				if (sumResp.statusCode() / 100 == 2) {
					checksumFileHash = UpdateCore.parseSha256Text(new String(sumResp.body(), StandardCharsets.UTF_8), jar.name());
				}
			} catch (Exception e) {
				AiHelperClient.LOG.warn("Не удалось загрузить файл контрольной суммы {}: {}", release.checksumAsset().name(), e.toString());
			}
		}

		String expectedSha = UpdateCore.resolveExpectedSha256(jar.sha256Digest(), checksumFileHash);
		if (expectedSha == null) {
			state = State.UPDATE_AVAILABLE;
			status = "доступна " + release.version() + " (нет подтверждённой SHA-256 — откройте релиз вручную)";
			AiHelperClient.LOG.warn("Отказ от автообновления до {}: отсутствует или не совпадает SHA-256", release.version());
			notifyUpdateAvailable(release);
			return;
		}

		Files.createDirectories(updatesDir());
		Path part = safeChild(updatesDir(), jar.name() + ".part");
		Path target = safeChild(updatesDir(), jar.name());
		if (part == null || target == null) throw new IOException("небезопасное имя файла обновления");

		try {
			downloadFileWithSafeRedirects(jar.downloadUrl(), part, DOWNLOAD_TIMEOUT, UpdateCore.MAX_JAR_BYTES);
			String verifyErr = UpdateCore.verifyJar(part, UpdateCore.MOD_ID, release.version(), expectedSha);
			if (verifyErr != null) {
				Files.deleteIfExists(part);
				state = State.ERROR;
				status = "проверка не пройдена: " + verifyErr;
				AiHelperClient.LOG.warn("Обновление {} отклонено: {}", jar.name(), verifyErr);
				onClientThread(() -> Toasts.add(Toasts.Kind.ERROR, "Обновление отклонено", verifyErr, 0xFFF0666A));
				return;
			}
			UpdateCore.moveAtomically(part, target);
			UpdateCore.PendingUpdate pending = new UpdateCore.PendingUpdate(
				release.version(),
				jar.name(),
				expectedSha,
				modsDir.toString(),
				activeJar.getFileName().toString(),
				Instant.now().toString()
			);
			UpdateCore.writePendingAtomic(pendingFile(), pending);
			stagedVersion = release.version();
			stagedFile = jar.name();
			state = State.STAGED;
			status = "готово к установке v" + release.version() + " (SHA-256 OK, перезапустите игру)";
			AiHelperClient.LOG.info("EvoAIChatHelper v{} скачан, проверен (SHA-256 {}) и подготовлен к установке после закрытия игры",
				release.version(), UpdateCore.shortHash(expectedSha));
			notifyStaged(release);
		} catch (Exception e) {
			try {
				Files.deleteIfExists(part);
			} catch (IOException ignored) {
			}
			throw e;
		}
	}

	public static void cancelStaged() {
		UpdateCore.PendingUpdate pending = UpdateCore.readPending(pendingFile());
		safeDeletePendingFiles(pending);
		stagedVersion = "";
		stagedFile = "";
		if (lastRelease != null && UpdateCore.compareVersions(lastRelease.version(), currentVersion) > 0) {
			state = State.UPDATE_AVAILABLE;
			status = "подготовка отменена; доступна " + lastRelease.version();
		} else {
			state = State.IDLE;
			status = "подготовка отменена";
		}
	}

	/** Вызывается при завершении работы Minecraft (из CLIENT_STOPPING и shutdown hook, ровно один раз). */
	public static void onStopping() {
		if (!APPLY_TRIGGERED.compareAndSet(false, true)) return;
		try {
			UpdateCore.PendingUpdate pending = UpdateCore.readPending(pendingFile());
			if (pending == null || modsDir == null || activeJar == null) return;
			if (UpdateCore.compareVersions(pending.version(), currentVersion) <= 0) {
				safeDeletePendingFiles(pending);
				return;
			}
			Path targetDir = Path.of(pending.targetDir()).toAbsolutePath().normalize();
			if (!targetDir.equals(modsDir)) {
				AiHelperClient.LOG.warn("Путь targetDir в pending.json не совпадает с mods/, замена отменена");
				return;
			}
			Path stagedPath = safeChild(updatesDir(), pending.file());
			Path oldPath = safeChild(modsDir, pending.oldJar());
			if (stagedPath == null || oldPath == null || !Files.isRegularFile(stagedPath)) return;

			String err = UpdateCore.verifyJar(stagedPath, UpdateCore.MOD_ID, pending.version(), pending.sha256());
			if (err != null) {
				AiHelperClient.LOG.warn("Отказ от замены JAR при выходе: {}", err);
				safeDeletePendingFiles(pending);
				return;
			}

			Files.createDirectories(rollbackDir());
			boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
			Path script = updatesDir().resolve(windows ? "apply-update.ps1" : "apply-update.sh");
			if (windows) {
				// BOM помогает Windows PowerShell 5.1 корректно читать UTF-8.
				Files.writeString(script, "\uFEFF" + UpdateCore.windowsApplyScript(), StandardCharsets.UTF_8);
			} else {
				Files.writeString(script, UpdateCore.posixApplyScript(), StandardCharsets.UTF_8);
				try {
					Files.setPosixFilePermissions(script, Set.of(
						PosixFilePermission.OWNER_READ,
						PosixFilePermission.OWNER_WRITE,
						PosixFilePermission.OWNER_EXECUTE
					));
				} catch (Exception ignored) {
				}
			}

			long pid = ProcessHandle.current().pid();
			List<String> cmd = windows
				? List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script.toAbsolutePath().toString())
				: List.of("/bin/sh", script.toAbsolutePath().toString());
			ProcessBuilder pb = new ProcessBuilder(cmd);
			Map<String, String> env = pb.environment();
			env.put("AIHELPER_PID", Long.toString(pid));
			env.put("AIHELPER_STAGED_JAR", stagedPath.toAbsolutePath().toString());
			env.put("AIHELPER_MODS_DIR", modsDir.toAbsolutePath().toString());
			env.put("AIHELPER_NEW_NAME", pending.file());
			env.put("AIHELPER_OLD_NAME", pending.oldJar());
			env.put("AIHELPER_EXPECTED_SHA", pending.sha256());
			env.put("AIHELPER_PENDING_FILE", pendingFile().toAbsolutePath().toString());
			env.put("AIHELPER_ROLLBACK_DIR", rollbackDir().toAbsolutePath().toString());
			env.put("AIHELPER_LOG_FILE", applyLogFile().toAbsolutePath().toString());
			pb.redirectInput(ProcessBuilder.Redirect.from(new File(windows ? "NUL" : "/dev/null")));
			pb.redirectOutput(ProcessBuilder.Redirect.appendTo(applyLogFile().toFile()));
			pb.redirectError(ProcessBuilder.Redirect.appendTo(applyLogFile().toFile()));
			pb.start();
			AiHelperClient.LOG.info("Запущен безопасный помощник замены JAR для EvoAIChatHelper v{} после закрытия PID {}", pending.version(), pid);
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось запустить применение обновления после выхода (старый JAR сохранён): {}", e.toString());
		}
	}

	/** Вызывается из END_CLIENT_TICK для показа отложенного уведомления в чате после входа в мир. */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) return;
		Component msg = PENDING_CHAT.getAndSet(null);
		Config cfg = Config.get();
		if (msg != null && !cfg.safe_mode && cfg.chat_messages && !DiscordGuard.isSharing()) {
			PanicMode.recordSent(msg);
			mc.player.sendSystemMessage(msg);
		}
	}

	public static boolean openReleasePage() {
		String url = latestUrl;
		if (!UpdateCore.isAllowedReleaseUrl(url, UpdateCore.DEFAULT_REPO)) return false;
		try {
			String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
			String[] cmd = os.contains("win") ? new String[] {"rundll32", "url.dll,FileProtocolHandler", url}
				: os.contains("mac") ? new String[] {"open", url}
				: new String[] {"xdg-open", url};
			new ProcessBuilder(cmd).start();
			return true;
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось открыть ссылку в браузере: {}", e.toString());
			return false;
		}
	}

	public static boolean copyReleaseUrl() {
		String url = latestUrl;
		if (!UpdateCore.isAllowedReleaseUrl(url, UpdateCore.DEFAULT_REPO)) return false;
		Minecraft.getInstance().keyboardHandler.setClipboard(url);
		return true;
	}

	private static void notifyUpdateAvailable(UpdateCore.ReleaseInfo release) {
		onClientThread(() -> Toasts.add(
			Toasts.Kind.LEARNING,
			"Доступен EvoAI " + release.version(),
			"Откройте Настройки -> Общие для ссылки.",
			0xFF5FB4FF
		));
		MutableComponent msg = Component.literal(
			ChatListener.MARK + "Доступно обновление EvoAIChatHelper " + release.version() + " (у вас " + currentVersion + "). "
		).withColor(0x5FB4FF);
		if (UpdateCore.isAllowedReleaseUrl(release.htmlUrl(), UpdateCore.DEFAULT_REPO)) {
			Style link = Style.EMPTY
				.withClickEvent(new ClickEvent.OpenUrl(URI.create(release.htmlUrl())))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal("Открыть релиз: " + release.htmlUrl())))
				.withColor(0x6EE7A0)
				.withUnderlined(true);
			msg.append(Component.literal("[открыть релиз]").withStyle(link));
		}
		queueChat(msg);
		Tg.updateNotice("Доступно обновление EvoAIChatHelper v" + release.version(),
			"Можно скачать прямо из Telegram кнопкой ниже или открыть релиз.",
			release.jarAsset() != null);
	}

	private static void notifyStaged(UpdateCore.ReleaseInfo release) {
		onClientThread(() -> Toasts.add(
			Toasts.Kind.LEARNING,
			"EvoAI " + release.version() + " готов",
			"SHA-256 OK. Закройте игру для установки.",
			0xFF55D47C
		));
		queueChat(Component.literal(
			ChatListener.MARK + "EvoAIChatHelper " + release.version()
				+ " скачан и проверен (SHA-256 OK). Полностью закройте и снова запустите Minecraft для замены файла."
		).withColor(0x6EE7A0));
		Tg.updateNotice("EvoAIChatHelper v" + release.version() + " готов к установке",
			"SHA-256 проверен. Полностью закройте и снова запустите Minecraft.", false);
	}

	public static void clearPendingChat() {
		PENDING_CHAT.set(null);
	}

	private static void queueChat(Component msg) {
		Config cfg = Config.get();
		if (cfg.safe_mode || !cfg.chat_messages || DiscordGuard.isSharing()) return;
		PENDING_CHAT.set(msg);
	}

	private static void onClientThread(Runnable r) {
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null) mc.execute(r);
		} catch (Exception ignored) {
		}
	}

	private static void safeDeletePendingFiles(UpdateCore.PendingUpdate pending) {
		try {
			Files.deleteIfExists(pendingFile());
			if (pending != null && UpdateCore.isInstallableModJarName(pending.file())) {
				Path staged = safeChild(updatesDir(), pending.file());
				if (staged != null) Files.deleteIfExists(staged);
			}
		} catch (IOException ignored) {
		}
	}

	private static Path safeChild(Path baseDir, String fileName) {
		if (baseDir == null || fileName == null || fileName.isBlank()) return null;
		String checked = fileName.endsWith(".part") ? fileName.substring(0, fileName.length() - 5) : fileName;
		if (!UpdateCore.isSafeJarName(checked)) return null;
		Path normBase = baseDir.toAbsolutePath().normalize();
		Path resolved = normBase.resolve(fileName).normalize();
		return normBase.equals(resolved.getParent()) ? resolved : null;
	}

	private static HttpResponse<byte[]> getWithSafeRedirects(String startUrl, Duration timeout, long maxBytes, String accept) throws Exception {
		String current = startUrl;
		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			if (!UpdateCore.isAllowedDownloadUrl(current)) {
				throw new IOException("запрещённый URL обновления: " + current);
			}
			HttpRequest req = HttpRequest.newBuilder(URI.create(current))
				.timeout(timeout)
				.header("Accept", accept)
				.header("User-Agent", "aihelper-fabric-mod/" + currentVersion)
				.header("X-GitHub-Api-Version", "2022-11-28")
				.GET()
				.build();
			HttpResponse<InputStream> raw = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
			int code = raw.statusCode();
			if (isRedirect(code)) {
				try (InputStream ignored = raw.body()) {
					// discard redirect body
				}
				String loc = raw.headers().firstValue("Location").orElse("");
				if (loc.isBlank()) throw new IOException("пустой Location при перенаправлении");
				current = URI.create(current).resolve(loc).toString();
				continue;
			}
			byte[] body = readCapped(raw.body(), maxBytes);
			return new SimpleBytesResponse(raw, body);
		}
		throw new IOException("слишком много перенаправлений");
	}

	private static void downloadFileWithSafeRedirects(String startUrl, Path dest, Duration timeout, long maxBytes) throws Exception {
		String current = startUrl;
		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			if (!UpdateCore.isAllowedDownloadUrl(current)) {
				throw new IOException("запрещённый URL загрузки: " + current);
			}
			HttpRequest req = HttpRequest.newBuilder(URI.create(current))
				.timeout(timeout)
				.header("Accept", "application/octet-stream")
				.header("User-Agent", "aihelper-fabric-mod/" + currentVersion)
				.GET()
				.build();
			HttpResponse<InputStream> raw = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
			int code = raw.statusCode();
			if (isRedirect(code)) {
				try (InputStream ignored = raw.body()) {
					// discard redirect body
				}
				String loc = raw.headers().firstValue("Location").orElse("");
				if (loc.isBlank()) throw new IOException("пустой Location при перенаправлении");
				current = URI.create(current).resolve(loc).toString();
				continue;
			}
			if (code / 100 != 2) {
				try (InputStream ignored = raw.body()) {
					// close body
				}
				throw new IOException("HTTP " + code + " при скачивании JAR");
			}
			long len = raw.headers().firstValueAsLong("Content-Length").orElse(-1L);
			if (len > maxBytes) {
				try (InputStream ignored = raw.body()) {
					// close body
				}
				throw new IOException("файл превышает лимит " + maxBytes + " байт");
			}
			copyCapped(raw.body(), dest, maxBytes);
			return;
		}
		throw new IOException("слишком много перенаправлений при скачивании JAR");
	}

	private static boolean isRedirect(int code) {
		return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
	}

	private static byte[] readCapped(InputStream in, long maxBytes) throws IOException {
		try (InputStream src = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			byte[] buf = new byte[8192];
			long total = 0;
			int n;
			while ((n = src.read(buf)) >= 0) {
				total += n;
				if (total > maxBytes) throw new IOException("ответ превышает лимит " + maxBytes + " байт");
				out.write(buf, 0, n);
			}
			return out.toByteArray();
		}
	}

	private static void copyCapped(InputStream in, Path dest, long maxBytes) throws IOException {
		try (InputStream src = in; OutputStream out = Files.newOutputStream(dest)) {
			byte[] buf = new byte[16 * 1024];
			long total = 0;
			int n;
			while ((n = src.read(buf)) >= 0) {
				total += n;
				if (total > maxBytes) throw new IOException("файл превышает лимит " + maxBytes + " байт");
				out.write(buf, 0, n);
			}
		}
	}

	private static String friendlyError(Exception e) {
		String msg = e.getMessage();
		if (msg == null || msg.isBlank()) return e.getClass().getSimpleName();
		msg = msg.replaceAll("\\s+", " ").trim();
		return msg.length() > 100 ? msg.substring(0, 100) + "..." : msg;
	}

	private record SimpleBytesResponse(HttpResponse<InputStream> raw, byte[] body) implements HttpResponse<byte[]> {
		@Override public int statusCode() { return raw.statusCode(); }
		@Override public HttpRequest request() { return raw.request(); }
		@Override public Optional<HttpResponse<byte[]>> previousResponse() { return Optional.empty(); }
		@Override public java.net.http.HttpHeaders headers() { return raw.headers(); }
		@Override public Optional<javax.net.ssl.SSLSession> sslSession() { return raw.sslSession(); }
		@Override public URI uri() { return raw.uri(); }
		@Override public HttpClient.Version version() { return raw.version(); }
	}
}
