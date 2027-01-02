package local.aihelper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Читает локальные логи Discord (%APPDATA%\discord*\logs\renderer_js.log) только на чтение
 * и определяет старт/остановку демонстрации экрана даже на Windows 11 26H2, где ConsentStore
 * не записывает Discord, а также при DXGI Desktop Duplication и захвате через DLL-хук.
 *
 * Приватность: никакие сырые строки, IP, ID каналов или имена пользователей из логов Discord
 * никогда не сохраняются и не отправляются — наружу отдаётся только статус (active/handle/возраст).
 */
public final class DiscordLogWatcher {
	private static final long INITIAL_TAIL_BYTES = 512L * 1024L;
	private static final long MAX_READ_BYTES = 256L * 1024L;

	private static final class TailState {
		final Path file;
		long offset = -1L;
		boolean active = false;
		String handle = "";
		long lastEventMs = 0L;
		String lastEvent = "none";
		int streamLines = 0;

		TailState(Path file) {
			this.file = file;
		}
	}

	private static final List<TailState> STATES = new ArrayList<>();
	/** Последние совпавшие строки (только буквы, цифры заменены на '#') — для диагностики. */
	private static final java.util.ArrayDeque<String> RECENT = new java.util.ArrayDeque<>();
	private static boolean discovered = false;
	private static long lastDiscoverMs = 0L;

	private DiscordLogWatcher() {}

	/** @return "Discord log (screen)" / "Discord log (window)" если демка активна, иначе null. */
	public static synchronized String detectActive() {
		refreshDiscoveryIfNeeded();
		String activeResult = null;
		for (TailState st : STATES) {
			pollFile(st);
			if (st.active) {
				activeResult = st.handle.isEmpty() ? "Discord log" : "Discord log (" + st.handle + ")";
			}
		}
		return activeResult;
	}

	/** Компактная безопасная сводка для /diag (только имена файлов, размер, возраст, статус). */
	public static synchronized String diagnostics() {
		discovered = false;
		refreshDiscoveryIfNeeded();
		if (STATES.isEmpty()) {
			return "logs=none";
		}
		long now = System.currentTimeMillis();
		StringBuilder sb = new StringBuilder();
		for (TailState st : STATES) {
			pollFile(st);
			if (sb.length() > 0) sb.append(", ");
			String folder = st.file.getParent() != null && st.file.getParent().getParent() != null
				? st.file.getParent().getParent().getFileName().toString()
				: "discord";
			long sizeKb = 0L;
			long ageSec = -1L;
			try {
				sizeKb = Files.size(st.file) / 1024L;
				ageSec = Math.max(0L, (now - Files.getLastModifiedTime(st.file).toMillis()) / 1000L);
			} catch (IOException ignored) {
			}
			sb.append(folder).append('/').append(st.file.getFileName())
				.append('(').append(sizeKb).append("KB,age=").append(ageSec).append("s")
				.append(",hits=").append(st.streamLines)
				.append(",last=").append(st.lastEvent)
				.append(st.active ? ",ACTIVE" : "")
				.append(')');
		}
		if (!RECENT.isEmpty()) sb.append("; matched=").append(RECENT);
		return sb.toString();
	}

	private static void refreshDiscoveryIfNeeded() {
		long now = System.currentTimeMillis();
		if (discovered && (now - lastDiscoverMs) < 10_000L) return;
		discovered = true;
		lastDiscoverMs = now;

		List<Path> found = new ArrayList<>();
		String appData = System.getenv("APPDATA");
		String localAppData = System.getenv("LOCALAPPDATA");

		// Electron-клиенты: %APPDATA%\\discord*\\logs
		if (appData != null && !appData.isBlank()) {
			Path root = Path.of(appData);
			String[] clients = { "discord", "discordptb", "discordcanary", "webcord", "abaddon", "vesktop", "armcord", "legcord" };
			String[] names = { "renderer_js.log", "discord-webrtc_0" };
			for (String client : clients) {
				Path logsDir = root.resolve(client).resolve("logs");
				if (!Files.isDirectory(logsDir)) continue;
				for (String n : names) {
					Path p = logsDir.resolve(n);
					if (Files.isRegularFile(p)) found.add(p);
				}
			}
		}

		// Нативные клиенты (Discord Phoenix на Rust и подобные): логи в cache-каталоге, файлы *.log*
		String[][] nativeDirs = {
			{ appData, "discord-phoenix" }, { localAppData, "discord-phoenix" },
			{ appData, "phoenix" }, { localAppData, "phoenix" }
		};
		for (String[] pair : nativeDirs) {
			if (pair[0] == null || pair[0].isBlank()) continue;
			addLogFiles(Path.of(pair[0]).resolve(pair[1]).resolve("logs"), found);
		}

		// Удаляем исчезнувшие файлы, сохраняем уже накопленный offset для существующих.
		STATES.removeIf(st -> !found.contains(st.file));
		for (Path p : found) {
			boolean exists = false;
			for (TailState st : STATES) {
				if (st.file.equals(p)) {
					exists = true;
					break;
				}
			}
			if (!exists) STATES.add(new TailState(p));
		}
	}

	/** Добавляет все файлы логов из каталога (phoenix.log, phoenix.log.1, *.log, ...). */
	private static void addLogFiles(Path dir, List<Path> found) {
		if (dir == null || !Files.isDirectory(dir)) return;
		try (var stream = Files.list(dir)) {
			stream.filter(Files::isRegularFile)
				.filter(f -> {
					String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
					return n.contains(".log") || n.startsWith("renderer") || n.contains("webrtc");
				})
				.limit(12)
				.forEach(f -> {
					if (!found.contains(f)) found.add(f);
				});
		} catch (IOException ignored) {
		}
	}

	private static void pollFile(TailState st) {
		try {
			long size = Files.size(st.file);
			long start;
			boolean initialRead = (st.offset < 0L);
			if (initialRead) {
				// Первое чтение: смотрим хвост файла (до 512 КБ), чтобы поймать уже запущенную демку.
				start = Math.max(0L, size - INITIAL_TAIL_BYTES);
				st.active = false;
				st.handle = "";
				st.streamLines = 0;
				st.lastEvent = "none";
			} else if (size < st.offset) {
				// Файл был ротирован/очищен Discord'ом.
				start = 0L;
				st.active = false;
				st.handle = "";
			} else if (size == st.offset) {
				return;
			} else {
				start = Math.max(st.offset, size - MAX_READ_BYTES);
			}

			int toRead = (int) Math.min(INITIAL_TAIL_BYTES, Math.max(0L, size - start));
			if (toRead <= 0) {
				st.offset = size;
				return;
			}

			byte[] data = new byte[toRead];
			ByteBuffer buf = ByteBuffer.wrap(data);
			int read;
			try (FileChannel ch = FileChannel.open(st.file, StandardOpenOption.READ)) {
				ch.position(start);
				read = ch.read(buf);
			}
			if (read <= 0) return;

			// Байтовые границы '\n': быстрее и 100% точно на многобайтовом UTF-8.
			int begin = 0;
			if (start > 0L && initialRead) {
				int firstNl = -1;
				for (int i = 0; i < read; i++) {
					if (data[i] == '\n') {
						firstNl = i;
						break;
					}
				}
				if (firstNl < 0) return;
				begin = firstNl + 1;
			}
			int lastNl = -1;
			for (int i = read - 1; i >= begin; i--) {
				if (data[i] == '\n') {
					lastNl = i;
					break;
				}
			}
			if (lastNl < begin) return;

			st.offset = start + lastNl + 1L;
			if (st.offset > size) st.offset = size;

			String complete = new String(data, begin, lastNl - begin + 1, StandardCharsets.UTF_8);
			for (String raw : complete.split("\n")) {
				processLine(st, raw);
			}
		} catch (IOException ignored) {
			// Файл мог временно перезаписываться при ротации Discord.
		}
	}

	private static void processLine(TailState st, String line) {
		if (line.isEmpty()) return;
		String lower = line.toLowerCase(Locale.ROOT);

		// Признаки перезапуска клиента Discord (сбрасываем залипшее состояние прошлого сеанса).
		if (lower.contains("[splash]") || lower.contains("starting updater") || lower.contains("app ready")) {
			st.active = false;
			st.handle = "";
			return;
		}

		// Старт демонстрации экрана/окна (именно исходящий захват, НЕ просмотр чужого стрима!).
		if (isStartLine(lower)) {
			st.active = true;
			st.streamLines++;
			if (lower.contains("handle: screen")) st.handle = "screen";
			else if (lower.contains("handle: window")) st.handle = "window";
			else st.handle = "";
			st.lastEventMs = System.currentTimeMillis();
			st.lastEvent = st.handle.isEmpty() ? "start" : "start(" + st.handle + ")";
			remember("start: " + line);
			return;
		}

		if (isStopLine(lower)) {
			st.active = false;
			st.handle = "";
			st.streamLines++;
			st.lastEventMs = System.currentTimeMillis();
			st.lastEvent = "stop";
			remember("stop: " + line);
		}
	}

	/**
	 * Старт исходящей демонстрации. Набор паттернов подобран так, чтобы не ловить просмотр чужого стрима
	 * и обычный голосовой канал, но при этом узнавать старые и новые сборки Discord (WGC, DXGI, хуки).
	 */
	private static boolean isStartLine(String lower) {
		if ((lower.contains("[connection(stream)]") || lower.contains("connection(stream)"))
			&& lower.contains("capturing desktop")) return true;
		if (lower.contains("capturing desktop") && lower.contains("prepicked")) return true;
		if (lower.contains("native screen share")) return true;
		if (lower.contains("screen share started") || lower.contains("screenshare started")) return true;
		if (lower.contains("screen_capture_started") || lower.contains("screencast_started")) return true;
		if (lower.contains("start_capture") || lower.contains("capture_started")) return true;
		if (lower.contains("stream_create") || lower.contains("stream_started") || lower.contains("start_stream")) return true;
		if (lower.contains("getdisplaymedia")) return true;
		if (lower.contains("starting screen capture") || lower.contains("starting screen share")) return true;
		if (lower.contains("desktop_capturer") && (lower.contains("start") || lower.contains("begin"))) return true;
		if ((lower.contains("createcapture") || lower.contains("create_capture")) && lower.contains("stream")) return true;
		return false;
	}

	/**
	 * Остановка демонстрации. Раньше любое «disconnected from rtc server» в стрим-контексте гасило флаг,
	 * из-за чего живая демка могла «считаться» выключенной. Теперь нужен явный разрыв стрим-соединения.
	 */
	private static boolean isStopLine(String lower) {
		if (lower.contains("stream_delete")) return true;
		if (lower.contains("stop_capture") || lower.contains("capture_stopped")) return true;
		if (lower.contains("screen share stopped") || lower.contains("screenshare stopped")) return true;
		if (lower.contains("stop_stream") || lower.contains("stream_stopped")) return true;
		if (lower.contains("stop_screencast") || lower.contains("screencast_stopped")) return true;
		boolean streamCtx = lower.contains("(stream)") || lower.contains("stream)]") || lower.contains("stream,");
		if (streamCtx && (lower.contains("destroy rtcconnection")
			|| lower.contains("reason: force close")
			|| lower.contains("disconnected from rtc server"))) return true;
		return false;
	}

	/** Запоминает последние совпавшие строки в обезличенном виде (без цифр/ID). */
	private static void remember(String line) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < line.length() && sb.length() < 88; i++) {
			char c = line.charAt(i);
			if (Character.isDigit(c)) sb.append('#');
			else if (Character.isLetter(c) || c == ' ' || c == '_' || c == '-' || c == '[' || c == ']' || c == '(' || c == ')' || c == ':' || c == '.') sb.append(c);
			else sb.append('.');
		}
		RECENT.addLast(sb.toString().trim());
		while (RECENT.size() > 3) RECENT.removeFirst();
	}
}
