package local.aihelper;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Исключает отдельное окно оверлея из захвата экрана (Windows 10 2004+ / Windows 11)
 * через user32.dll!SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE).
 *
 * Никогда не трогает HWND самого Minecraft — игра остаётся видимой (без чёрного экрана).
 * Никогда не использует WDA_MONITOR (0x01), который рисует чёрный прямоугольник.
 */
public final class WinCapture {
	/** Windows 10 v2004+ / Windows 11: окно полностью пропускается при захвате (прозрачно для демки). */
	private static final int WDA_EXCLUDEFROMCAPTURE = 0x00000011;

	private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
		.toLowerCase(Locale.ROOT)
		.contains("win");

	private static volatile boolean initialized = false;
	private static volatile boolean available = false;
	private static volatile String lastStatus = IS_WINDOWS ? "не проверено" : "доступно только на Windows 10/11";

	private static MethodHandle findWindowW;
	private static MethodHandle getWindowThreadProcessId;
	private static MethodHandle setWindowDisplayAffinity;
	private static MethodHandle getWindowDisplayAffinity;

	private WinCapture() {}

	public static boolean isWindows() {
		return IS_WINDOWS;
	}

	public static String lastStatus() {
		return lastStatus;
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
		} catch (Throwable t) {
			available = false;
			lastStatus = "не удалось загрузить user32.dll: " + t.getClass().getSimpleName();
			AiHelperClient.LOG.warn("WinCapture unavailable: {}", t.toString());
		}
		return available;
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
			int ignoredTid = (int) getWindowThreadProcessId.invokeExact(hwnd, pidOut);
			int ownerPid = pidOut.get(ValueLayout.JAVA_INT, 0);
			if (ignoredTid == 0 || ownerPid != currentPid) {
				lastStatus = "PID окна не совпал";
				return false;
			}

			int setOk = (int) setWindowDisplayAffinity.invokeExact(hwnd, WDA_EXCLUDEFROMCAPTURE);
			if (setOk == 0) {
				lastStatus = "Windows отклонила скрытие (нужна Windows 10 2004+ / 11)";
				return false;
			}

			MemorySegment affOut = arena.allocate(ValueLayout.JAVA_INT);
			int getOk = (int) getWindowDisplayAffinity.invokeExact(hwnd, affOut);
			if (getOk == 0 || affOut.get(ValueLayout.JAVA_INT, 0) != WDA_EXCLUDEFROMCAPTURE) {
				lastStatus = "не удалось подтвердить режим скрытия";
				return false;
			}

			lastStatus = "скрыто на демке (WDA)";
			return true;
		} catch (Throwable t) {
			lastStatus = "ошибка скрытия: " + t.getClass().getSimpleName();
			AiHelperClient.LOG.warn("SetWindowDisplayAffinity failed: {}", t.toString());
			return false;
		}
	}
}
