package local.aihelper;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Нативная интеграция с Windows 10 2004+ / Windows 11 (через JDK 25 FFM, без сторонних JAR):
 * - исключение окна оверлея из захвата экрана (SetWindowDisplayAffinity + WDA_EXCLUDEFROMCAPTURE);
 * - определение активной демонстрации экрана в Discord (и опционально OBS/браузерах) через
 *   Windows Graphics Capture ConsentStore (HKCU + HKLM, advapi32.dll) и резервную проверку
 *   окон Discord (user32.dll + kernel32.dll).
 *
 * Никогда не трогает HWND самого Minecraft — игра остаётся видимой (без чёрного экрана).
 * Никогда не использует WDA_MONITOR (0x01), который рисует чёрный прямоугольник.
 */
public final class WinCapture {
	/** Windows 10 v2004+ / Windows 11: окно полностью пропускается при захвате (прозрачно для демки и OBS). */
	private static final int WDA_EXCLUDEFROMCAPTURE = 0x00000011;
	private static final long HKEY_CURRENT_USER = 0xFFFFFFFF80000001L;
	private static final long HKEY_LOCAL_MACHINE = 0xFFFFFFFF80000002L;
	private static final int KEY_READ_64 = 0x00020019 | 0x0100; // KEY_READ | KEY_WOW64_64KEY
	private static final int ERROR_SUCCESS = 0;
	private static final int ERROR_FILE_NOT_FOUND = 2;
	private static final int ERROR_NO_MORE_ITEMS = 259;
	private static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;

	private static final String[] CAPTURE_STORE_PATHS = {
		"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\graphicsCaptureWithoutBorder\\NonPackaged",
		"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\graphicsCaptureProgrammatic\\NonPackaged",
		"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\graphicsCaptureWithoutBorder",
		"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\graphicsCaptureProgrammatic",
		"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\screenCapture\\NonPackaged",
		"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\screenCapture"
	};

	private static final String[] DISCORD_KEYS = {
		"discord", "vesktop", "equibop", "armcord", "legcord", "betterdiscord", "vencord", "dorion",
		"discord-phoenix", "phoenix", "abaddon", "webcord", "equicord"
	};

	private static final String[] OBS_KEYS = {
		"obs64", "obs32", "obs-studio"
	};

	private static final String[] OTHER_CAPTURE_KEYS = {
		"streamlabs",
		"chrome", "msedge", "brave", "opera", "vivaldi", "firefox", "yandex", "browser",
		"zoom", "teams", "ms-teams", "slack", "telegram", "bandicam", "sharex", "screenrecorder"
	};

	private static final String[] STREAM_TITLE_MARKERS = {
		"screen share",
		"stop streaming",
		"go live",
		"демонстрация экрана",
		"демонстрации экрана",
		"показ экрана",
		"остановить трансляцию",
		"вы ведете трансляцию",
		"вы ведёте трансляцию"
	};

	private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
		.toLowerCase(Locale.ROOT)
		.contains("win");

	private static volatile boolean initialized = false;
	private static volatile boolean available = false;
	private static volatile boolean regReady = false;
	private static volatile boolean enumReady = false;
	private static volatile boolean discordDetectReady = false;
	private static volatile String lastStatus = IS_WINDOWS ? "не проверено" : "доступно только на Windows 10/11";

	private static MethodHandle findWindowW;
	private static MethodHandle getWindowThreadProcessId;
	private static MethodHandle setWindowDisplayAffinity;
	private static MethodHandle getWindowDisplayAffinity;

	// Для определения демки (advapi32 + user32 + kernel32)
	private static MethodHandle regOpenKeyExW;
	private static MethodHandle regEnumKeyExW;
	private static MethodHandle regQueryValueExW;
	private static MethodHandle regCloseKey;
	private static final long FILETIME_UNIX_EPOCH = 116444736000000000L;
	private static final int GWL_EXSTYLE = -20;
	private static final int WS_EX_TOPMOST = 0x00000008;
	private static final int WS_EX_TOOLWINDOW = 0x00000080;

	private static MethodHandle enumWindows;
	private static MethodHandle isWindowVisible;
	private static MethodHandle getWindowTextW;
	private static MethodHandle getClassNameW;
	private static MethodHandle getWindowRect;
	private static MethodHandle getWindowLongW;
	private static MethodHandle openProcess;
	private static MethodHandle queryFullProcessImageNameW;
	private static MethodHandle closeHandle;
	private static MethodHandle getModuleHandleW;
	private static MethodHandle enumCallbackTarget;

	private static final AtomicReference<String> ENUM_MATCH = new AtomicReference<>(null);
	private static final int[] ENUM_DISCORD_COUNT = { 0 };
	private static final List<String> ENUM_DISCORD_META = new ArrayList<>();
	private static volatile boolean enumDiagMode = false;

	private WinCapture() {}

	public static boolean isWindows() {
		return IS_WINDOWS;
	}

	public static String lastStatus() {
		return lastStatus;
	}

	private static volatile String runningClientCache = "";
	private static volatile long runningClientCacheMs = 0L;

	/** Значение без сканирования процессов (обновляется фоновым потоком DiscordGuard) — безопасно для UI-потока. */
	public static String runningClientCached() {
		return runningClientCache;
	}

	/**
	 * Ищет запущенный клиент Discord (обычный, Vesktop, Discord Phoenix на Rust и др.) по имени процесса.
	 * @return имя процесса клиента, либо "" если ничего не найдено.
	 */
	public static String runningClient() {
		long now = System.currentTimeMillis();
		if (now - runningClientCacheMs < 5_000L) return runningClientCache;
		runningClientCacheMs = now;
		String found = "";
		try {
			var it = ProcessHandle.allProcesses().iterator();
			while (it.hasNext()) {
				ProcessHandle ph = it.next();
				String cmd = ph.info().command().orElse("");
				if (cmd.isEmpty()) cmd = ph.info().commandLine().orElse("");
				if (cmd.isEmpty()) continue;
				String lower = cmd.toLowerCase(Locale.ROOT);
				for (String key : DISCORD_KEYS) {
					if (lower.contains(key)) {
						int slash = Math.max(cmd.lastIndexOf('\\'), cmd.lastIndexOf('/'));
						found = slash >= 0 ? cmd.substring(slash + 1) : cmd;
						break;
					}
				}
				if (!found.isEmpty()) break;
			}
		} catch (Throwable ignored) {
		}
		runningClientCache = found;
		return found;
	}

	public static String apiSummary() {
		if (!IS_WINDOWS) return "non-windows";
		if (!initialized) ensureInit();
		return "wda=" + available + ", reg=" + regReady + ", enum=" + enumReady
			+ ", os=" + System.getProperty("os.name") + " " + System.getProperty("os.version");
	}

	/** Вызывать как можно раньше до инициализации AWT/Swing. */
	public static void prepareHeadlessIfWindows() {
		if (!IS_WINDOWS) return;
		try {
			if (System.getProperty("java.awt.headless") == null) {
				System.setProperty("java.awt.headless", "false");
			}
		} catch (SecurityException ignored) {
		}
	}

	private static synchronized boolean ensureInit() {
		if (initialized) return available;
		initialized = true;
		if (!IS_WINDOWS) {
			available = false;
			lastStatus = "доступно только на Windows 10/11";
			return false;
		}
		try {
			Linker linker = Linker.nativeLinker();
			SymbolLookup user32 = SymbolLookup.libraryLookup("user32.dll", Arena.global());

			findWindowW = linker.downcallHandle(
				user32.find("FindWindowW").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
			);
			getWindowThreadProcessId = linker.downcallHandle(
				user32.find("GetWindowThreadProcessId").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
			);
			setWindowDisplayAffinity = linker.downcallHandle(
				user32.find("SetWindowDisplayAffinity").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
			);
			getWindowDisplayAffinity = linker.downcallHandle(
				user32.find("GetWindowDisplayAffinity").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
			);
			available = true;
			lastStatus = "готово";

			initDiscordDetection(linker, user32);
		} catch (Throwable t) {
			available = false;
			lastStatus = "не удалось загрузить user32.dll: " + t.getClass().getSimpleName();
			AiHelperClient.LOG.warn("WinCapture unavailable: {}", t.toString());
		}
		return available;
	}

	private static void initDiscordDetection(Linker linker, SymbolLookup user32) {
		try {
			SymbolLookup advapi32 = SymbolLookup.libraryLookup("advapi32.dll", Arena.global());
			regOpenKeyExW = linker.downcallHandle(
				advapi32.find("RegOpenKeyExW").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
					ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
			);
			regEnumKeyExW = linker.downcallHandle(
				advapi32.find("RegEnumKeyExW").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
			);
			regQueryValueExW = linker.downcallHandle(
				advapi32.find("RegQueryValueExW").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
			);
			regCloseKey = linker.downcallHandle(
				advapi32.find("RegCloseKey").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
			);
			regReady = true;
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("WinCapture Registry API unavailable: {}", t.toString());
		}

		try {
			SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
			enumWindows = linker.downcallHandle(
				user32.find("EnumWindows").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
			);
			isWindowVisible = linker.downcallHandle(
				user32.find("IsWindowVisible").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
			);
			getWindowTextW = linker.downcallHandle(
				user32.find("GetWindowTextW").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
			);
			try {
				getClassNameW = linker.downcallHandle(
					user32.find("GetClassNameW").orElseThrow(),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
				);
				getWindowRect = linker.downcallHandle(
					user32.find("GetWindowRect").orElseThrow(),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
				);
				getWindowLongW = linker.downcallHandle(
					user32.find("GetWindowLongW").orElseThrow(),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
				);
			} catch (Throwable ignored) {
			}
			openProcess = linker.downcallHandle(
				kernel32.find("OpenProcess").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
			);
			queryFullProcessImageNameW = linker.downcallHandle(
				kernel32.find("QueryFullProcessImageNameW").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
			);
			closeHandle = linker.downcallHandle(
				kernel32.find("CloseHandle").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
			);
			try {
				getModuleHandleW = linker.downcallHandle(
					kernel32.find("GetModuleHandleW").orElseThrow(),
					FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
				);
			} catch (Throwable ignored) {
			}
			enumCallbackTarget = MethodHandles.lookup().findStatic(
				WinCapture.class,
				"onEnumWindow",
				MethodType.methodType(int.class, MemorySegment.class, long.class)
			);
			enumReady = true;
		} catch (Throwable t) {
			AiHelperClient.LOG.warn("WinCapture EnumWindows API unavailable: {}", t.toString());
		}

		discordDetectReady = (regReady || enumReady);
	}

	/**
	 * Ищет окно нашего процесса по уникальному заголовку и включает WDA_EXCLUDEFROMCAPTURE.
	 * Возвращает true ТОЛЬКО если Windows подтвердила значение WDA_EXCLUDEFROMCAPTURE через GetWindowDisplayAffinity.
	 */
	public static boolean excludeFromCapture(String uniqueWindowTitle) {
		if (uniqueWindowTitle == null || uniqueWindowTitle.isBlank()) return false;
		if (!ensureInit()) return false;

		int currentPid = (int) ProcessHandle.current().pid();
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment titleSeg = arena.allocateFrom(uniqueWindowTitle, StandardCharsets.UTF_16LE);
			MemorySegment hwnd = (MemorySegment) findWindowW.invokeExact(MemorySegment.NULL, titleSeg);
			if (hwnd == null || hwnd.address() == 0L) {
				lastStatus = "окно оверлея ещё не найдено";
				return false;
			}

			MemorySegment pidOut = arena.allocate(ValueLayout.JAVA_INT);
			int tid = (int) getWindowThreadProcessId.invokeExact(hwnd, pidOut);
			if (tid == 0 || pidOut.get(ValueLayout.JAVA_INT, 0) != currentPid) {
				lastStatus = "найдено чужое окно с таким заголовком";
				return false;
			}

			int ok = (int) setWindowDisplayAffinity.invokeExact(hwnd, WDA_EXCLUDEFROMCAPTURE);
			if (ok == 0) {
				lastStatus = "Windows отклонила WDA_EXCLUDEFROMCAPTURE";
				return false;
			}

			MemorySegment affOut = arena.allocate(ValueLayout.JAVA_INT);
			int got = (int) getWindowDisplayAffinity.invokeExact(hwnd, affOut);
			int actual = affOut.get(ValueLayout.JAVA_INT, 0);
			if (got != 0 && actual == WDA_EXCLUDEFROMCAPTURE) {
				lastStatus = "скрыто от захвата (WDA_EXCLUDEFROMCAPTURE)";
				return true;
			}
			lastStatus = "не подтверждено (affinity=" + actual + ")";
			return false;
		} catch (Throwable t) {
			lastStatus = "ошибка скрытия: " + t.getClass().getSimpleName();
			AiHelperClient.LOG.warn("SetWindowDisplayAffinity failed: {}", t.toString());
			return false;
		}
	}

	/**
	 * Проверяет, идёт ли прямо сейчас демонстрация экрана в Discord (или в OBS/браузере, если includeOther=true).
	 * @return строка-источник (например "WGC:Discord.exe" или "окно Discord"), если активна; иначе null.
	 */
	public static String detectDiscordScreenShare() {
		return detectScreenShare(true, false, false);
	}

	public static String detectScreenShare(boolean includeOther) {
		return detectScreenShare(true, includeOther, includeOther);
	}

	public static String detectScreenShare(boolean includeDiscord, boolean includeObs, boolean includeOther) {
		String fast = detectFastLogCapture(includeDiscord, includeObs);
		if (fast != null) return fast;
		return detectSlowOsCapture(includeDiscord, includeObs, includeOther);
	}

	/** Сверхбыстрая проверка локальных логов OBS и Discord (~0.04 мс, безопасно опрашивать каждые 45 мс). */
	public static String detectFastLogCapture(boolean includeDiscord, boolean includeObs) {
		if (!IS_WINDOWS) return null;
		if (includeObs) {
			String obsHit = ObsLogWatcher.detectActive();
			if (obsHit != null) return obsHit;
		}
		if (includeDiscord) {
			String logHit = DiscordLogWatcher.detectActive();
			if (logHit != null) return logHit;
		}
		return null;
	}

	/** Более тяжёлые проверки Windows ConsentStore и EnumWindows (опрашивать реже, раз в ~450 мс). */
	public static String detectSlowOsCapture(boolean includeDiscord, boolean includeObs, boolean includeOther) {
		if (!IS_WINDOWS) return null;
		if (!initialized) ensureInit();
		if (!discordDetectReady) return null;
		if (regReady) {
			String wgc = detectWgcCapture(includeDiscord, includeObs, includeOther);
			if (wgc != null) return wgc;
		}
		if (includeDiscord && enumReady) {
			String win = detectDiscordStreamWindow(false);
			if (win != null) return win;
		}
		return null;
	}

	private static boolean isDiscordHookLoaded() {
		return isModuleLoaded("DiscordHook64.dll", "DiscordHook.dll");
	}

	private static boolean isObsHookLoaded() {
		return isModuleLoaded("graphics-hook64.dll", "graphics-hook32.dll");
	}

	private static boolean isModuleLoaded(String... dlls) {
		if (!IS_WINDOWS || getModuleHandleW == null) return false;
		try (Arena arena = Arena.ofConfined()) {
			for (String dll : dlls) {
				MemorySegment seg = arena.allocateFrom(dll, StandardCharsets.UTF_16LE);
				MemorySegment h = (MemorySegment) getModuleHandleW.invokeExact(seg);
				if (h != null && h.address() != 0L) return true;
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	private record ConsentEntry(String label, long start, long stop, boolean active) {}

	private static String fmtAgo(long filetime, long nowSec) {
		if (filetime <= 0L) return String.valueOf(filetime);
		long unix = (filetime - FILETIME_UNIX_EPOCH) / 10_000_000L;
		long ago = nowSec - unix;
		if (ago < 0L) return "future";
		if (ago < 120L) return ago + "s";
		if (ago < 7200L) return (ago / 60L) + "m";
		if (ago < 172800L) return (ago / 3600L) + "h";
		return (ago / 86400L) + "d";
	}

	/** Компактный отчёт по реестру ConsentStore (свежие записи + active + s>e) и окнам Discord (без заголовков/путей). */
	public static String dumpCaptureDiagnostics() {
		if (!IS_WINDOWS) return "non-windows";
		if (!initialized) ensureInit();
		long nowSec = System.currentTimeMillis() / 1000L;
		StringBuilder sb = new StringBuilder();
		sb.append(apiSummary())
			.append("; client=").append(runningClient().isEmpty() ? "none" : runningClient())
			.append(", manual=").append(DiscordGuard.isManual())
			.append(", hide_on_capture=").append(Config.get().hide_on_capture)
			.append(", onlyOnShare=").append(Config.get().stealth_only_on_share)
			.append(", obs=").append(Config.get().auto_hide_on_obs)
			.append(", overlayOpen=").append(StealthOverlay.isOpen())
			.append(", win=").append(StealthOverlay.windowSizeSummary())
			.append(", wdaVerified=").append(StealthOverlay.isWdaVerified())
			.append(", wdaStatus=").append(lastStatus);
		if (!regReady) {
			sb.append("; reg=unavailable");
		} else {
			try (Arena arena = Arena.ofConfined()) {
				MemorySegment nameBuf = arena.allocate(1024);
				MemorySegment nameLen = arena.allocate(ValueLayout.JAVA_INT);
				MemorySegment hKeyOut = arena.allocate(ValueLayout.ADDRESS);
				MemorySegment subKeyOut = arena.allocate(ValueLayout.ADDRESS);
				MemorySegment valStartName = arena.allocateFrom("LastUsedTimeStart", StandardCharsets.UTF_16LE);
				MemorySegment valStopName = arena.allocateFrom("LastUsedTimeStop", StandardCharsets.UTF_16LE);
				MemorySegment dataBuf = arena.allocate(ValueLayout.JAVA_LONG);
				MemorySegment dataSize = arena.allocate(ValueLayout.JAVA_INT);

				// Список всех capability-веток, связанных с экраном/захватом.
				List<String> capNames = new ArrayList<>();
				MemorySegment storeRoot = arena.allocateFrom(
					"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore",
					StandardCharsets.UTF_16LE);
				if ((int) regOpenKeyExW.invokeExact(MemorySegment.ofAddress(HKEY_CURRENT_USER), storeRoot, 0, KEY_READ_64, hKeyOut) == ERROR_SUCCESS) {
					MemorySegment rootKey = hKeyOut.get(ValueLayout.ADDRESS, 0);
					try {
						for (int idx = 0; idx < 256; idx++) {
							nameLen.set(ValueLayout.JAVA_INT, 0, 511);
							int er = (int) regEnumKeyExW.invokeExact(
								rootKey, idx, nameBuf, nameLen,
								MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL);
							if (er == ERROR_NO_MORE_ITEMS) break;
							if (er != ERROR_SUCCESS) continue;
							int chars = nameLen.get(ValueLayout.JAVA_INT, 0);
							if (chars <= 0) continue;
							String cap = new String(nameBuf.asSlice(0, chars * 2L).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_16LE);
							String cl = cap.toLowerCase(Locale.ROOT);
							if (cl.contains("captur") || cl.contains("screen") || cl.contains("record")
								|| cl.contains("graphic") || cl.contains("broadcast") || cl.contains("mirror")) {
								capNames.add(cap);
							}
						}
					} finally {
						int ignored = (int) regCloseKey.invokeExact(rootKey);
					}
				}
				if (!capNames.isEmpty()) sb.append("; caps=").append(capNames);

				long[] hives = { HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE };
				String[] hiveNames = { "HKCU", "HKLM" };
				int foundPaths = 0;
				int activeAny = 0;
				List<ConsentEntry> allEntries = new ArrayList<>();

				for (int hi = 0; hi < hives.length; hi++) {
					MemorySegment hive = MemorySegment.ofAddress(hives[hi]);
					for (String path : CAPTURE_STORE_PATHS) {
						MemorySegment pathSeg = arena.allocateFrom(path, StandardCharsets.UTF_16LE);
						int rc = (int) regOpenKeyExW.invokeExact(hive, pathSeg, 0, KEY_READ_64, hKeyOut);
						if (rc != ERROR_SUCCESS) continue;
						foundPaths++;
						MemorySegment hKey = hKeyOut.get(ValueLayout.ADDRESS, 0);
						String shortPath = path.substring(path.indexOf("ConsentStore\\") + "ConsentStore\\".length());
						try {
							for (int idx = 0; idx < 256; idx++) {
								nameLen.set(ValueLayout.JAVA_INT, 0, 511);
								int er = (int) regEnumKeyExW.invokeExact(
									hKey, idx, nameBuf, nameLen,
									MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL);
								if (er == ERROR_NO_MORE_ITEMS) break;
								if (er != ERROR_SUCCESS) continue;
								int chars = nameLen.get(ValueLayout.JAVA_INT, 0);
								if (chars <= 0) continue;
								String subName = new String(nameBuf.asSlice(0, chars * 2L).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_16LE);

								MemorySegment subSeg = arena.allocateFrom(subName, StandardCharsets.UTF_16LE);
								if ((int) regOpenKeyExW.invokeExact(hKey, subSeg, 0, KEY_READ_64, subKeyOut) != ERROR_SUCCESS) continue;
								MemorySegment subKey = subKeyOut.get(ValueLayout.ADDRESS, 0);
								try {
									long start = readRegQword(subKey, valStartName, dataBuf, dataSize);
									long stop = readRegQword(subKey, valStopName, dataBuf, dataSize);
									boolean active = isActiveCapture(start, stop);
									if (active) activeAny++;
									if (start > 0L || active) {
										allEntries.add(new ConsentEntry(hiveNames[hi] + "\\" + shortPath + "/" + safeAppName(subName), start, stop, active));
									}
								} finally {
									int ignored = (int) regCloseKey.invokeExact(subKey);
								}
							}
						} finally {
							int ignored = (int) regCloseKey.invokeExact(hKey);
						}
					}
				}
				allEntries.sort((a, b) -> {
					if (a.active != b.active) return a.active ? -1 : 1;
					return Long.compare(b.start, a.start);
				});
				List<String> top = new ArrayList<>();
				for (int i = 0; i < Math.min(8, allEntries.size()); i++) {
					ConsentEntry ce = allEntries.get(i);
					top.add(ce.label + "[s=" + fmtAgo(ce.start, nowSec)
						+ ",e=" + fmtAgo(ce.stop, nowSec)
						+ (ce.start > ce.stop && ce.stop > 0L ? ",s>e" : "")
						+ (ce.active ? ",ACTIVE" : "") + "]");
				}
				sb.append("; paths=").append(foundPaths).append(", total=").append(allEntries.size())
					.append(", activeAny=").append(activeAny);
				if (!top.isEmpty()) sb.append(", newest=").append(top);
			} catch (Throwable t) {
				sb.append("; regErr=").append(t.toString());
			}
		}
		if (enumReady) {
			String winMatch = detectDiscordStreamWindow(true);
			sb.append("; discordWindows=").append(ENUM_DISCORD_COUNT[0])
				.append(", winMatch=").append(winMatch == null ? "none" : winMatch);
			if (!ENUM_DISCORD_META.isEmpty()) sb.append(", winMeta=").append(ENUM_DISCORD_META);
		}
		sb.append("; hookDll=").append(isDiscordHookLoaded());
		sb.append("; obsHookDll=").append(isObsHookLoaded());
		sb.append("; discordLog=[").append(DiscordLogWatcher.diagnostics()).append(']');
		sb.append("; obsLog=[").append(ObsLogWatcher.diagnostics()).append(']');
		return sb.toString();
	}

	private static boolean isActiveCapture(long start, long stop) {
		return start > 0L && (stop == 0L || start > stop);
	}

	private static String detectWgcCapture(boolean includeDiscord, boolean includeObs, boolean includeOther) {
		if (!includeDiscord && !includeObs && !includeOther) return null;
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment hKeyOut = arena.allocate(ValueLayout.ADDRESS);
			MemorySegment nameBuf = arena.allocate(1024);
			MemorySegment nameLen = arena.allocate(ValueLayout.JAVA_INT);
			MemorySegment subKeyOut = arena.allocate(ValueLayout.ADDRESS);
			MemorySegment valStartName = arena.allocateFrom("LastUsedTimeStart", StandardCharsets.UTF_16LE);
			MemorySegment valStopName = arena.allocateFrom("LastUsedTimeStop", StandardCharsets.UTF_16LE);
			MemorySegment dataBuf = arena.allocate(ValueLayout.JAVA_LONG);
			MemorySegment dataSize = arena.allocate(ValueLayout.JAVA_INT);

			long[] hives = { HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE };
			for (long hiveAddr : hives) {
				MemorySegment hive = MemorySegment.ofAddress(hiveAddr);
				for (String path : CAPTURE_STORE_PATHS) {
					MemorySegment pathSeg = arena.allocateFrom(path, StandardCharsets.UTF_16LE);
					int rc = (int) regOpenKeyExW.invokeExact(hive, pathSeg, 0, KEY_READ_64, hKeyOut);
					if (rc != ERROR_SUCCESS) continue;
					MemorySegment hKey = hKeyOut.get(ValueLayout.ADDRESS, 0);
					try {
						for (int idx = 0; idx < 256; idx++) {
							nameLen.set(ValueLayout.JAVA_INT, 0, 511);
							int er = (int) regEnumKeyExW.invokeExact(
								hKey, idx, nameBuf, nameLen,
								MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL);
							if (er == ERROR_NO_MORE_ITEMS) break;
							if (er != ERROR_SUCCESS) continue;
							int chars = nameLen.get(ValueLayout.JAVA_INT, 0);
							if (chars <= 0) continue;
							String subName = new String(nameBuf.asSlice(0, chars * 2L).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_16LE);
							String lower = subName.toLowerCase(Locale.ROOT);
							boolean isDiscord = includeDiscord && containsAny(lower, DISCORD_KEYS);
							boolean isObs = includeObs && containsAny(lower, OBS_KEYS);
							boolean isOther = includeOther && containsAny(lower, OTHER_CAPTURE_KEYS);
							if (!isDiscord && !isObs && !isOther) continue;

							MemorySegment subSeg = arena.allocateFrom(subName, StandardCharsets.UTF_16LE);
							if ((int) regOpenKeyExW.invokeExact(hKey, subSeg, 0, KEY_READ_64, subKeyOut) != ERROR_SUCCESS) continue;
							MemorySegment subKey = subKeyOut.get(ValueLayout.ADDRESS, 0);
							try {
								long start = readRegQword(subKey, valStartName, dataBuf, dataSize);
								long stop = readRegQword(subKey, valStopName, dataBuf, dataSize);
								if (isActiveCapture(start, stop)) {
									return "WGC:" + safeAppName(subName);
								}
							} finally {
								int ignored = (int) regCloseKey.invokeExact(subKey);
							}
						}
					} finally {
						int ignored = (int) regCloseKey.invokeExact(hKey);
					}
				}
			}
		} catch (Throwable t) {
			AiHelperClient.LOG.debug("detectWgcCapture error: {}", t.toString());
		}
		return null;
	}

	private static boolean containsAny(String lower, String[] keys) {
		for (String k : keys) {
			if (lower.contains(k)) return true;
		}
		return false;
	}

	private static String safeAppName(String regSubName) {
		String s = regSubName.replace('#', '\\');
		int slash = Math.max(s.lastIndexOf('\\'), s.lastIndexOf('/'));
		if (slash >= 0 && slash + 1 < s.length()) return s.substring(slash + 1);
		return regSubName.length() > 36 ? regSubName.substring(0, 36) : regSubName;
	}

	/**
	 * @return значение QWORD; -2 если ключа нет; -1 при иной ошибке.
	 */
	private static long readRegQword(MemorySegment hKey, MemorySegment valName, MemorySegment dataBuf, MemorySegment dataSize) throws Throwable {
		dataSize.set(ValueLayout.JAVA_INT, 0, 8);
		dataBuf.set(ValueLayout.JAVA_LONG, 0, 0L);
		int rc = (int) regQueryValueExW.invokeExact(hKey, valName, MemorySegment.NULL, MemorySegment.NULL, dataBuf, dataSize);
		if (rc == ERROR_FILE_NOT_FOUND) return -2L;
		if (rc != ERROR_SUCCESS) return -1L;
		return dataBuf.get(ValueLayout.JAVA_LONG, 0);
	}

	private static synchronized String detectDiscordStreamWindow(boolean diag) {
		ENUM_MATCH.set(null);
		ENUM_DISCORD_COUNT[0] = 0;
		ENUM_DISCORD_META.clear();
		enumDiagMode = diag;
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment stub = Linker.nativeLinker().upcallStub(
				enumCallbackTarget,
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
				arena
			);
			int ignored = (int) enumWindows.invokeExact(stub, 0L);
		} catch (Throwable ignored) {
		} finally {
			enumDiagMode = false;
		}
		return ENUM_MATCH.get();
	}

	private static int onEnumWindow(MemorySegment hwnd, long lParam) {
		try {
			if ((int) isWindowVisible.invokeExact(hwnd) == 0) return 1;
			try (Arena arena = Arena.ofConfined()) {
				MemorySegment pidOut = arena.allocate(ValueLayout.JAVA_INT);
				int tid = (int) getWindowThreadProcessId.invokeExact(hwnd, pidOut);
				if (tid == 0) return 1;
				int pid = pidOut.get(ValueLayout.JAVA_INT, 0);
				if (pid <= 0 || pid == (int) ProcessHandle.current().pid()) return 1;

				MemorySegment titleBuf = arena.allocate(512);
				int len = (int) getWindowTextW.invokeExact(hwnd, titleBuf, 255);
				String title = len > 0
					? new String(titleBuf.asSlice(0, len * 2L).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_16LE).toLowerCase(Locale.ROOT)
					: "";

				boolean titleHit = false;
				if (!title.isEmpty()) {
					for (String marker : STREAM_TITLE_MARKERS) {
						if (title.contains(marker)) {
							titleHit = true;
							break;
						}
					}
				}
				if (!titleHit && !enumDiagMode) return 1;

				MemorySegment proc = (MemorySegment) openProcess.invokeExact(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
				if (proc == null || proc.address() == 0L) return 1;
				try {
					MemorySegment pathBuf = arena.allocate(1024);
					MemorySegment sizeBuf = arena.allocate(ValueLayout.JAVA_INT);
					sizeBuf.set(ValueLayout.JAVA_INT, 0, 511);
					if ((int) queryFullProcessImageNameW.invokeExact(proc, 0, pathBuf, sizeBuf) != 0) {
						int plen = sizeBuf.get(ValueLayout.JAVA_INT, 0);
						if (plen > 0) {
							String exe = new String(pathBuf.asSlice(0, plen * 2L).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_16LE)
								.toLowerCase(Locale.ROOT);
							if (containsAny(exe, DISCORD_KEYS)) {
								ENUM_DISCORD_COUNT[0]++;
								if (enumDiagMode && ENUM_DISCORD_META.size() < 6) {
									String cls = "?";
									if (getClassNameW != null) {
										MemorySegment clsBuf = arena.allocate(128);
										int clen = (int) getClassNameW.invokeExact(hwnd, clsBuf, 63);
										if (clen > 0) cls = new String(clsBuf.asSlice(0, clen * 2L).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_16LE);
									}
									String sz = "?";
									if (getWindowRect != null) {
										MemorySegment rect = arena.allocate(16);
										if ((int) getWindowRect.invokeExact(hwnd, rect) != 0) {
											int w = rect.get(ValueLayout.JAVA_INT, 8) - rect.get(ValueLayout.JAVA_INT, 0);
											int h = rect.get(ValueLayout.JAVA_INT, 12) - rect.get(ValueLayout.JAVA_INT, 4);
											sz = w + "x" + h;
										}
									}
									String flags = "";
									if (getWindowLongW != null) {
										int ex = (int) getWindowLongW.invokeExact(hwnd, GWL_EXSTYLE);
										if ((ex & WS_EX_TOPMOST) != 0) flags += "T";
										if ((ex & WS_EX_TOOLWINDOW) != 0) flags += "L";
									}
									ENUM_DISCORD_META.add(cls + "(" + sz + (flags.isEmpty() ? "" : "," + flags) + (titleHit ? ",HIT" : "") + ")");
								}
								if (titleHit) {
									ENUM_MATCH.set("окно Discord");
									if (!enumDiagMode) return 0;
								}
							}
						}
					}
				} finally {
					int ignored = (int) closeHandle.invokeExact(proc);
				}
			}
		} catch (Throwable ignored) {
		}
		return 1;
	}
}
