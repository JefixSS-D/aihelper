package local.aihelper;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;

import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.util.ConcurrentModificationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Отдельное окно-оверлей с полным меню EvoAIChatHelper 1:1 (2× HiDPI Java2D),
 * скрытое от захвата экрана Windows через WDA_EXCLUDEFROMCAPTURE.
 *
 * Поддерживает свободное изменение размера за любой край или угол (с сохранением размера
 * и позиции в config.json) и рисуется на собственном 60 FPS потоке (aihelper-overlay)
 * с TYPE_INT_RGB + BILINEAR и opacity=1.0f — не лагает даже при Dynamic FPS / FPS Reducer.
 */
public final class StealthOverlay {
	public static final String WINDOW_TITLE = "AIHelper-StealthOverlay-v1";
	private static final int MIN_LOGICAL_W = 450;
	private static final int MIN_LOGICAL_H = 290;
	private static final int MAX_LOGICAL_W = 1280;
	private static final int MAX_LOGICAL_H = 820;
	private static final int MIN_WIN_W = 450;
	private static final int MIN_WIN_H = 290;
	private static final int RESIZE_MARGIN = 7;
	private static final int CORNER_GRIP = 14;
	private static final int EDGE_N = 1;
	private static final int EDGE_S = 2;
	private static final int EDGE_W = 4;
	private static final int EDGE_E = 8;
	private static final Object VIEW_LOCK = new Object();

	private static volatile boolean open = false;
	private static volatile boolean wdaVerified = false;
	private static volatile boolean suppressCursorRemoved = false;
	private static volatile long lastOpenMs = 0L;
	private static volatile BufferedImage latestFrame = null;
	private static volatile boolean viewReady = false;
	private static volatile int mouseX = -100;
	private static volatile int mouseY = -100;
	private static volatile boolean dirty = true;
	private static volatile long activeUntilMs = 0L;
	private static volatile long lastRenderMs = 0L;
	private static volatile double baseScale = 1.5;
	private static volatile int logicalW = AiMenuView.LOGICAL_W;
	private static volatile int logicalH = AiMenuView.LOGICAL_H;
	private static volatile int winW = AiMenuView.LOGICAL_W;
	private static volatile int winH = AiMenuView.LOGICAL_H;
	private static int renderedLogW = 0;
	private static int renderedLogH = 0;
	private static boolean metricsInitialized = false;

	private static BufferedImage frontBuffer = null;
	private static BufferedImage backBuffer = null;
	private static AiMenuView view = null;
	private static final ConcurrentLinkedQueue<Runnable> inputQueue = new ConcurrentLinkedQueue<>();
	private static volatile ScheduledExecutorService renderExec = null;

	private static JDialog dialog;
	private static JPanel canvasPanel;
	private static Point dragOffset;
	private static boolean draggingWindow = false;
	private static int resizeEdge = 0;
	private static Point resizeStartScreen;
	private static Rectangle resizeStartBounds;
	private static boolean pageUpDown = false;
	private static boolean pageDownDown = false;

	private StealthOverlay() {}

	public static boolean isOpen() {
		return open;
	}

	public static boolean isWdaVerified() {
		return wdaVerified;
	}

	public static String windowSizeSummary() {
		return winW + "x" + winH;
	}

	/** Поддерживается ли отдельное скрытое окно на этой ОС/JVM (без учёта настроек). */
	public static boolean isSupported() {
		if (!WinCapture.isWindows()) return false;
		try {
			return !GraphicsEnvironmentSafe.isHeadless();
		} catch (Throwable ignored) {
			return false;
		}
	}

	/** Нужно ли сейчас открывать скрытое окно вместо обычного меню в игре. */
	public static boolean canTryOverlay() {
		Config cfg = Config.get();
		if (!cfg.hide_on_capture) return false;
		if (cfg.stealth_only_on_share && !DiscordGuard.isSharing()) return false;
		return isSupported();
	}

	private static volatile boolean preloadStarted = false;

	/** Тихий фоновый прогрев AWT/шрифтов, чтобы первое открытие окна при старте демки не вызывало лаг. */
	public static void preloadAsync() {
		if (preloadStarted || !isSupported()) return;
		preloadStarted = true;
		Thread t = new Thread(() -> {
			try {
				SwingCanvas.warmup();
				ensureInitialMetrics();
			} catch (Throwable ignored) {
			}
		}, "aihelper-overlay-warmup");
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY);
		t.start();
	}

	private static void markActive() {
		dirty = true;
		activeUntilMs = System.currentTimeMillis() + 700L;
	}

	private static int computeLogicalW(int physicalW) {
		return Math.max(MIN_LOGICAL_W, Math.min(MAX_LOGICAL_W, (int) Math.round(physicalW / baseScale)));
	}

	private static int computeLogicalH(int physicalH) {
		return Math.max(MIN_LOGICAL_H, Math.min(MAX_LOGICAL_H, (int) Math.round(physicalH / baseScale)));
	}

	private static Rectangle virtualBounds() {
		try {
			GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
			Rectangle total = new Rectangle();
			for (GraphicsDevice gd : ge.getScreenDevices()) {
				Rectangle b = gd.getDefaultConfiguration().getBounds();
				if (total.isEmpty()) total.setBounds(b);
				else total = total.union(b);
			}
			if (!total.isEmpty()) return total;
		} catch (Throwable ignored) {
		}
		Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
		return new Rectangle(0, 0, scr.width, scr.height);
	}

	private static Rectangle primaryBounds() {
		try {
			Rectangle b = GraphicsEnvironment.getLocalGraphicsEnvironment()
				.getDefaultScreenDevice().getDefaultConfiguration().getBounds();
			if (!b.isEmpty()) return b;
		} catch (Throwable ignored) {
		}
		Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
		return new Rectangle(0, 0, scr.width, scr.height);
	}

	private static synchronized Rectangle resolveInitialBounds() {
		Rectangle primary = primaryBounds();
		Rectangle vbounds = virtualBounds();
		baseScale = Math.max(1.25, Math.min(1.65, (primary.height * 0.56) / AiMenuView.LOGICAL_H));

		int defW = (int) Math.round(AiMenuView.LOGICAL_W * baseScale);
		int defH = (int) Math.round(AiMenuView.LOGICAL_H * baseScale);
		int maxW = Math.max(MIN_WIN_W, vbounds.width - 16);
		int maxH = Math.max(MIN_WIN_H, vbounds.height - 16);

		Config cfg = Config.get();
		int w = cfg.overlay_w >= MIN_WIN_W ? Math.min(cfg.overlay_w, maxW) : Math.min(defW, Math.max(MIN_WIN_W, primary.width - 24));
		int h = cfg.overlay_h >= MIN_WIN_H ? Math.min(cfg.overlay_h, maxH) : Math.min(defH, Math.max(MIN_WIN_H, primary.height - 48));
		int x = cfg.overlay_x;
		int y = cfg.overlay_y;

		boolean validPos = (x != -1 || y != -1);
		if (validPos) {
			Rectangle inter = vbounds.intersection(new Rectangle(x, y, w, h));
			if (inter.width < 100 || inter.height < 60) validPos = false;
		}
		if (!validPos) {
			x = primary.x + (primary.width - w) / 2;
			y = primary.y + Math.max(24, (primary.height - h) / 2);
		}
		return new Rectangle(x, y, w, h);
	}

	private static synchronized void ensureInitialMetrics() {
		if (metricsInitialized) return;
		Rectangle b = resolveInitialBounds();
		winW = b.width;
		winH = b.height;
		logicalW = computeLogicalW(winW);
		logicalH = computeLogicalH(winH);
		metricsInitialized = true;
	}

	private static void saveWindowBounds() {
		JDialog d = dialog;
		if (d == null) return;
		Rectangle b = d.getBounds();
		Config cfg = Config.get();
		cfg.overlay_x = b.x;
		cfg.overlay_y = b.y;
		cfg.overlay_w = b.width;
		cfg.overlay_h = b.height;
		Config.save();
	}

	private static synchronized void ensureRenderLoop() {
		if (renderExec != null) return;
		renderExec = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "aihelper-overlay");
			t.setDaemon(true);
			return t;
		});
		renderExec.scheduleAtFixedRate(StealthOverlay::pumpFrameSafe, 8L, 16L, TimeUnit.MILLISECONDS);
	}

	private static void pumpFrameSafe() {
		if (!open) return;
		long now = System.currentTimeMillis();
		boolean active = dirty || !inputQueue.isEmpty() || now < activeUntilMs;
		if (!active && (now - lastRenderMs) < 140L) return;

		float delta = lastRenderMs == 0L ? 1.0f : Math.max(0.25f, Math.min(3.0f, (now - lastRenderMs) / 16.666f));
		lastRenderMs = now;
		dirty = false;
		renderFrameNow(delta);
	}

	/** Открывает скрытое окно на Windows (во время демки или в режиме «всегда скрытое»), иначе — обычное меню в игре. */
	public static void openPreferred(Minecraft client) {
		if (client == null) return;
		if (!canTryOverlay()) {
			client.gui.setScreen(new AiScreen());
			return;
		}
		openOverlay(client);
	}

	/** Переключает из скрытого оверлея в обычное меню внутри окна игры. */
	public static void openInGameMenu() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) return;
		mc.execute(() -> {
			suppressCursorRemoved = true;
			open = false;
			draggingWindow = false;
			resizeEdge = 0;
			hideDialogLater();
			mc.gui.setScreen(new AiScreen());
			suppressCursorRemoved = false;
		});
	}

	public static void toggle(Minecraft client) {
		if (client == null) return;
		if (open || client.gui.screen() instanceof StealthCursorScreen) {
			close();
		} else if (client.gui.screen() instanceof AiScreen s) {
			s.onClose();
		} else if (client.gui.screen() == null) {
			openPreferred(client);
		}
	}

	private static void ensureView() {
		int targetW = logicalW;
		int targetH = logicalH;
		if (view == null) {
			view = new AiMenuView(VirtualInput::new, StealthOverlay::close, null, true);
			view.init(targetW, targetH);
			viewReady = true;
			renderedLogW = targetW;
			renderedLogH = targetH;
		} else if (!viewReady) {
			view.init(targetW, targetH);
			viewReady = true;
			renderedLogW = targetW;
			renderedLogH = targetH;
		} else if (targetW != renderedLogW || targetH != renderedLogH) {
			view.resize(targetW, targetH);
			renderedLogW = targetW;
			renderedLogH = targetH;
		}
		int needW = Math.max(1, renderedLogW * SwingCanvas.SCALE);
		int needH = Math.max(1, renderedLogH * SwingCanvas.SCALE);
		if (backBuffer == null || backBuffer.getWidth() != needW || backBuffer.getHeight() != needH) {
			backBuffer = new BufferedImage(needW, needH, BufferedImage.TYPE_INT_RGB);
		}
		if (frontBuffer == null || frontBuffer.getWidth() != needW || frontBuffer.getHeight() != needH) {
			frontBuffer = new BufferedImage(needW, needH, BufferedImage.TYPE_INT_RGB);
		}
	}

	public static void openOverlay(Minecraft client) {
		openOverlay(client, false);
	}

	/**
	 * Открывает защищённое окно WDA_EXCLUDEFROMCAPTURE.
	 * @param autoFromStream true при авто-переключении во время старта демки/OBS: не перехватывает
	 *                       OS-фокус у окна Minecraft, чтобы моды вроде Dynamic FPS / FPS Reducer не просаживали FPS.
	 */
	public static void openOverlay(Minecraft client, boolean autoFromStream) {
		if (client == null) return;
		if (System.currentTimeMillis() - lastOpenMs < 150L) return;
		lastOpenMs = System.currentTimeMillis();
		ensureInitialMetrics();
		open = true;
		suppressCursorRemoved = false;
		draggingWindow = false;
		resizeEdge = 0;
		inputQueue.clear();
		mouseX = -100;
		mouseY = -100;
		lastRenderMs = 0L;

		// Первый кадр рисуется уже в фоновом потоке aihelper-overlay — 0 мс блокировки потока Minecraft!
		markActive();
		ensureRenderLoop();
		client.gui.setScreen(new StealthCursorScreen());

		SwingUtilities.invokeLater(() -> {
			try {
				ensureBuilt();
				if (!dialog.isVisible()) {
					applyOpacitySafe(dialog, 0.0f);
					dialog.setVisible(true);
				}
				if (wdaVerified) {
					finishShowOverlay(autoFromStream);
					return;
				}
				tryEnableWdaAsync(0, autoFromStream);
			} catch (Throwable t) {
				fallbackToAiScreen(t);
			}
		});
	}

	/** Неблокирующий повтор проверки WDA_EXCLUDEFROMCAPTURE через Swing Timer (без Thread.sleep на EDT). */
	private static void tryEnableWdaAsync(int attempt, boolean autoFromStream) {
		if (!open || dialog == null) return;
		boolean ok = false;
		try {
			ok = WinCapture.excludeFromCapture(WINDOW_TITLE);
		} catch (Throwable t) {
			fallbackToAiScreen(t);
			return;
		}
		if (ok) {
			wdaVerified = true;
			finishShowOverlay(autoFromStream);
			return;
		}
		if (attempt >= 5) {
			dialog.setVisible(false);
			open = false;
			AiHelperClient.LOG.warn("StealthOverlay WDA unavailable ({}), fallback to AiScreen", WinCapture.lastStatus());
			Minecraft mc = Minecraft.getInstance();
			if (mc != null) {
				mc.execute(() -> {
					if (mc.gui.screen() instanceof StealthCursorScreen) {
						suppressCursorRemoved = true;
						mc.gui.setScreen(new AiScreen());
						suppressCursorRemoved = false;
					}
				});
			}
			return;
		}
		javax.swing.Timer timer = new javax.swing.Timer(16, ev -> tryEnableWdaAsync(attempt + 1, autoFromStream));
		timer.setRepeats(false);
		timer.start();
	}

	private static void finishShowOverlay(boolean autoFromStream) {
		if (!open || dialog == null) return;
		// Полная непрозрачность (1.0f) отключает медленное программное смешивание WS_EX_LAYERED в Windows DWM.
		applyOpacitySafe(dialog, 1.0f);
		AiHelperClient.LOG.info("StealthOverlay opened {}x{} (logical {}x{}, auto={}) with WDA_EXCLUDEFROMCAPTURE ({})",
			winW, winH, logicalW, logicalH, autoFromStream, WinCapture.lastStatus());
		dialog.toFront();
		if (!autoFromStream) {
			dialog.requestFocus();
			if (canvasPanel != null) canvasPanel.requestFocusInWindow();
		}
		if (canvasPanel != null) canvasPanel.repaint();
	}

	private static void fallbackToAiScreen(Throwable t) {
		open = false;
		wdaVerified = false;
		AiHelperClient.LOG.warn("StealthOverlay failed to open: {}", t.toString());
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				if (mc.gui.screen() instanceof StealthCursorScreen) {
					suppressCursorRemoved = true;
					mc.gui.setScreen(new AiScreen());
					suppressCursorRemoved = false;
				}
			});
		}
	}

	/** Оставлено для совместимости; фактическая отрисовка идёт на независимом 60 FPS потоке. */
	public static void renderFrameFromMcThread(float delta) {
		// no-op
	}

	private static void renderFrameNow(float delta) {
		if (!open) return;
		boolean rendered = false;
		synchronized (VIEW_LOCK) {
			if (!open) return;
			try {
				ensureView();
			} catch (Throwable t) {
				open = false;
				hideDialogLater();
				AiHelperClient.LOG.warn("StealthOverlay ensureView failed: {}", t.toString());
				return;
			}

			Runnable r;
			while ((r = inputQueue.poll()) != null) {
				try {
					r.run();
				} catch (ConcurrentModificationException ignored) {
					dirty = true;
				} catch (Throwable t) {
					AiHelperClient.LOG.warn("StealthOverlay input error: {}", t.toString());
				}
				if (!open) return;
			}

			BufferedImage img = backBuffer;
			Graphics2D g2 = img.createGraphics();
			try {
				g2.setColor(new Color(0x0E, 0x11, 0x17));
				g2.fillRect(0, 0, img.getWidth(), img.getHeight());
				SwingCanvas canvas = new SwingCanvas(g2);
				float safeDelta = Float.isFinite(delta) ? Math.max(0.2f, Math.min(3.0f, delta)) : 1.0f;
				view.render(canvas, mouseX, mouseY, safeDelta);
				rendered = true;
			} catch (ConcurrentModificationException ignored) {
				dirty = true;
			} catch (Throwable t) {
				open = false;
				inputQueue.clear();
				hideDialogLater();
				AiHelperClient.LOG.warn("StealthOverlay render failed, fallback to AiScreen", t);
				Minecraft mc = Minecraft.getInstance();
				if (mc != null) {
					mc.execute(() -> {
						if (mc.gui.screen() instanceof StealthCursorScreen) {
							suppressCursorRemoved = true;
							mc.gui.setScreen(new AiScreen());
							suppressCursorRemoved = false;
						}
					});
				}
				return;
			} finally {
				g2.dispose();
			}
			if (rendered) {
				BufferedImage prevFront = frontBuffer;
				frontBuffer = img;
				backBuffer = prevFront;
				latestFrame = img;
			}
		}

		if (rendered) {
			JPanel p = canvasPanel;
			if (p != null && dialog != null && dialog.isVisible()) {
				p.repaint();
			}
		}
	}

	public static void close() {
		if (!open && (dialog == null || !dialog.isVisible())) return;
		open = false;
		draggingWindow = false;
		resizeEdge = 0;
		pageUpDown = false;
		pageDownDown = false;
		inputQueue.clear();
		synchronized (VIEW_LOCK) {
			if (view != null) {
				try {
					view.removed();
				} catch (Throwable ignored) {
				}
			}
		}
		hideDialogLater();
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				if (mc.gui.screen() instanceof StealthCursorScreen) {
					suppressCursorRemoved = true;
					mc.gui.setScreen(null);
					suppressCursorRemoved = false;
				}
			});
		}
	}

	private static void hideDialogLater() {
		SwingUtilities.invokeLater(() -> {
			if (canvasPanel != null) canvasPanel.setCursor(Cursor.getDefaultCursor());
			if (dialog != null) dialog.setVisible(false);
		});
	}

	static void onCursorScreenRemoved() {
		if (suppressCursorRemoved) return;
		if (open) {
			open = false;
			draggingWindow = false;
			resizeEdge = 0;
			inputQueue.clear();
			hideDialogLater();
		}
	}

	public static synchronized void shutdown() {
		open = false;
		draggingWindow = false;
		resizeEdge = 0;
		inputQueue.clear();
		ScheduledExecutorService ex = renderExec;
		renderExec = null;
		if (ex != null) ex.shutdownNow();
		SwingUtilities.invokeLater(() -> {
			if (dialog != null) {
				dialog.dispose();
				dialog = null;
				canvasPanel = null;
				wdaVerified = false;
			}
		});
	}

	private static void applyOpacitySafe(JDialog d, float alpha) {
		try {
			d.setOpacity(alpha);
		} catch (Throwable ignored) {
		}
	}

	private static int toLogicalX(int sx) {
		int pw = canvasPanel != null ? Math.max(1, canvasPanel.getWidth()) : Math.max(1, winW);
		return (int) Math.round(sx * (double) logicalW / pw);
	}

	private static int toLogicalY(int sy) {
		int ph = canvasPanel != null ? Math.max(1, canvasPanel.getHeight()) : Math.max(1, winH);
		return (int) Math.round(sy * (double) logicalH / ph);
	}

	private static int hitTestResizeEdge(int x, int y, int w, int h) {
		if (w <= 0 || h <= 0) return 0;
		if (x >= w - CORNER_GRIP && y >= h - CORNER_GRIP) return EDGE_S | EDGE_E;
		int edge = 0;
		if (y < RESIZE_MARGIN) edge |= EDGE_N;
		else if (y >= h - RESIZE_MARGIN) edge |= EDGE_S;
		if (x < RESIZE_MARGIN) edge |= EDGE_W;
		else if (x >= w - RESIZE_MARGIN) edge |= EDGE_E;
		return edge;
	}

	private static Cursor cursorForEdge(int edge) {
		return switch (edge) {
			case EDGE_N | EDGE_W -> Cursor.getPredefinedCursor(Cursor.NW_RESIZE_CURSOR);
			case EDGE_N | EDGE_E -> Cursor.getPredefinedCursor(Cursor.NE_RESIZE_CURSOR);
			case EDGE_S | EDGE_W -> Cursor.getPredefinedCursor(Cursor.SW_RESIZE_CURSOR);
			case EDGE_S | EDGE_E -> Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR);
			case EDGE_N -> Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR);
			case EDGE_S -> Cursor.getPredefinedCursor(Cursor.S_RESIZE_CURSOR);
			case EDGE_W -> Cursor.getPredefinedCursor(Cursor.W_RESIZE_CURSOR);
			case EDGE_E -> Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR);
			default -> Cursor.getDefaultCursor();
		};
	}

	private static void ensureBuilt() {
		if (dialog != null) return;

		Rectangle b = resolveInitialBounds();
		winW = b.width;
		winH = b.height;
		logicalW = computeLogicalW(winW);
		logicalH = computeLogicalH(winH);
		metricsInitialized = true;

		dialog = new JDialog();
		dialog.setTitle(WINDOW_TITLE);
		dialog.setUndecorated(true);
		dialog.setAlwaysOnTop(true);
		dialog.setFocusableWindowState(true);
		dialog.setBackground(new Color(0x0E, 0x11, 0x17));
		dialog.setBounds(b);

		dialog.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosing(WindowEvent e) {
				close();
			}
		});

		canvasPanel = new JPanel(true) {
			@Override
			protected void paintComponent(Graphics g) {
				BufferedImage frame = latestFrame;
				Graphics2D g2 = (Graphics2D) g;
				if (frame != null) {
					g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
					g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_SPEED);
					g2.drawImage(frame, 0, 0, getWidth(), getHeight(), null);
				} else {
					g2.setColor(new Color(0x0E, 0x11, 0x17));
					g2.fillRect(0, 0, getWidth(), getHeight());
				}
			}
		};
		canvasPanel.setBackground(new Color(0x0E, 0x11, 0x17));
		canvasPanel.setOpaque(true);
		canvasPanel.setFocusable(true);
		canvasPanel.setFocusTraversalKeysEnabled(false);

		MouseAdapter mouse = new MouseAdapter() {
			@Override
			public void mouseMoved(MouseEvent e) {
				int edge = hitTestResizeEdge(e.getX(), e.getY(), canvasPanel.getWidth(), canvasPanel.getHeight());
				canvasPanel.setCursor(cursorForEdge(edge));
				mouseX = toLogicalX(e.getX());
				mouseY = toLogicalY(e.getY());
				markActive();
			}

			@Override
			public void mouseExited(MouseEvent e) {
				if (!draggingWindow && resizeEdge == 0) {
					canvasPanel.setCursor(Cursor.getDefaultCursor());
					mouseX = -100;
					mouseY = -100;
					markActive();
				}
			}

			@Override
			public void mousePressed(MouseEvent e) {
				canvasPanel.requestFocusInWindow();
				int btn = e.getButton() == MouseEvent.BUTTON3 ? 1 : (e.getButton() == MouseEvent.BUTTON1 ? 0 : -1);
				if (btn == 0) {
					int edge = hitTestResizeEdge(e.getX(), e.getY(), canvasPanel.getWidth(), canvasPanel.getHeight());
					if (edge != 0) {
						resizeEdge = edge;
						resizeStartScreen = e.getLocationOnScreen();
						resizeStartBounds = dialog.getBounds();
						canvasPanel.setCursor(cursorForEdge(edge));
						return;
					}
				}
				int lx = toLogicalX(e.getX());
				int ly = toLogicalY(e.getY());
				mouseX = lx;
				mouseY = ly;
				markActive();
				if (btn == 0 && view != null && view.isHeaderDragArea(lx, ly)) {
					draggingWindow = true;
					dragOffset = e.getPoint();
					return;
				}
				if (btn >= 0) {
					inputQueue.offer(() -> {
						view.mouseClicked(lx, ly, btn);
						markActive();
					});
				}
			}

			@Override
			public void mouseDragged(MouseEvent e) {
				if (resizeEdge != 0 && resizeStartBounds != null && resizeStartScreen != null) {
					Point loc = e.getLocationOnScreen();
					int dx = loc.x - resizeStartScreen.x;
					int dy = loc.y - resizeStartScreen.y;
					Rectangle vbounds = virtualBounds();
					int maxW = Math.max(MIN_WIN_W, vbounds.width - 16);
					int maxH = Math.max(MIN_WIN_H, vbounds.height - 16);

					int nx = resizeStartBounds.x;
					int ny = resizeStartBounds.y;
					int nw = resizeStartBounds.width;
					int nh = resizeStartBounds.height;

					if ((resizeEdge & EDGE_E) != 0) {
						nw = Math.max(MIN_WIN_W, Math.min(maxW, resizeStartBounds.width + dx));
					} else if ((resizeEdge & EDGE_W) != 0) {
						int right = resizeStartBounds.x + resizeStartBounds.width;
						nw = Math.max(MIN_WIN_W, Math.min(maxW, resizeStartBounds.width - dx));
						nx = right - nw;
					}
					if ((resizeEdge & EDGE_S) != 0) {
						nh = Math.max(MIN_WIN_H, Math.min(maxH, resizeStartBounds.height + dy));
					} else if ((resizeEdge & EDGE_N) != 0) {
						int bottom = resizeStartBounds.y + resizeStartBounds.height;
						nh = Math.max(MIN_WIN_H, Math.min(maxH, resizeStartBounds.height - dy));
						ny = bottom - nh;
					}

					dialog.setBounds(nx, ny, nw, nh);
					winW = nw;
					winH = nh;
					logicalW = computeLogicalW(nw);
					logicalH = computeLogicalH(nh);
					markActive();
					return;
				}
				if (draggingWindow && dragOffset != null) {
					Point loc = e.getLocationOnScreen();
					dialog.setLocation(loc.x - dragOffset.x, loc.y - dragOffset.y);
					return;
				}
				int lx = toLogicalX(e.getX());
				int ly = toLogicalY(e.getY());
				mouseX = lx;
				mouseY = ly;
				markActive();
				inputQueue.offer(() -> view.mouseDragged(ly));
			}

			@Override
			public void mouseReleased(MouseEvent e) {
				if (resizeEdge != 0 || draggingWindow) {
					resizeEdge = 0;
					draggingWindow = false;
					resizeStartScreen = null;
					resizeStartBounds = null;
					saveWindowBounds();
					int edge = hitTestResizeEdge(e.getX(), e.getY(), canvasPanel.getWidth(), canvasPanel.getHeight());
					canvasPanel.setCursor(cursorForEdge(edge));
					markActive();
					return;
				}
				markActive();
				inputQueue.offer(() -> view.mouseReleased());
			}

			@Override
			public void mouseWheelMoved(MouseWheelEvent e) {
				double vertical = -e.getPreciseWheelRotation();
				markActive();
				inputQueue.offer(() -> {
					view.mouseScrolled(vertical);
					markActive();
				});
			}
		};
		canvasPanel.addMouseListener(mouse);
		canvasPanel.addMouseMotionListener(mouse);
		canvasPanel.addMouseWheelListener(mouse);

		canvasPanel.addKeyListener(new KeyAdapter() {
			@Override
			public void keyPressed(KeyEvent e) {
				int code = e.getKeyCode();
				if (code == KeyEvent.VK_PAGE_UP) pageUpDown = true;
				if (code == KeyEvent.VK_PAGE_DOWN) pageDownDown = true;
				boolean ctrl = e.isControlDown();
				boolean shift = e.isShiftDown();
				int glfw = awtToGlfw(code, e.getKeyLocation());
				boolean isEsc = code == KeyEvent.VK_ESCAPE;
				boolean comboRestore = matchesRestoreKey(glfw);
				markActive();

				inputQueue.offer(() -> {
					if (view.isBinding()) {
						view.keyPressed(glfw, isEsc, false);
						markActive();
						return;
					}
					if (isEsc) {
						if (view.focusedInput() != null) view.clearFocus();
						else close();
						markActive();
						return;
					}
					if (view.focusedInput() == null && glfw > 0 && matchesOpenKey(glfw)) {
						close();
						return;
					}
					if (view.focusedInput() == null && comboRestore) {
						close();
						return;
					}
					if (view.focusedInput() != null) {
						if (code == KeyEvent.VK_ENTER) {
							view.keyPressed(257, false, false);
							markActive();
							return;
						}
						view.onAwtKey(code, ctrl, shift);
						markActive();
					}
				});
			}

			@Override
			public void keyReleased(KeyEvent e) {
				int code = e.getKeyCode();
				if (code == KeyEvent.VK_PAGE_UP) pageUpDown = false;
				if (code == KeyEvent.VK_PAGE_DOWN) pageDownDown = false;
			}

			@Override
			public void keyTyped(KeyEvent e) {
				if (e.isControlDown() || e.isAltDown()) return;
				char ch = e.getKeyChar();
				if (ch == KeyEvent.CHAR_UNDEFINED || ch < 32 || ch == 127) return;
				markActive();
				inputQueue.offer(() -> {
					view.charTyped(ch);
					markActive();
				});
			}
		});

		dialog.setContentPane(canvasPanel);
	}

	private static boolean matchesOpenKey(int glfw) {
		try {
			if (Keys.open == null) return false;
			InputConstants.Key k = InputConstants.getKey(Keys.open.saveString());
			return k.getType() == InputConstants.Type.KEYSYM && k.getValue() == glfw;
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static boolean matchesRestoreKey(int glfw) {
		int rk = Config.get().restore_key;
		if (rk <= 0) return pageUpDown && pageDownDown;
		return glfw > 0 && glfw == rk;
	}

	private static int awtToGlfw(int code, int loc) {
		if (code >= KeyEvent.VK_A && code <= KeyEvent.VK_Z) return code;
		if (code >= KeyEvent.VK_0 && code <= KeyEvent.VK_9) return code;
		if (code >= KeyEvent.VK_F1 && code <= KeyEvent.VK_F12) return 290 + (code - KeyEvent.VK_F1);
		return switch (code) {
			case KeyEvent.VK_SPACE -> 32;
			case KeyEvent.VK_ESCAPE -> 256;
			case KeyEvent.VK_ENTER -> loc == KeyEvent.KEY_LOCATION_NUMPAD ? 335 : 257;
			case KeyEvent.VK_TAB -> 258;
			case KeyEvent.VK_BACK_SPACE -> 259;
			case KeyEvent.VK_INSERT -> 260;
			case KeyEvent.VK_DELETE -> 261;
			case KeyEvent.VK_RIGHT -> 262;
			case KeyEvent.VK_LEFT -> 263;
			case KeyEvent.VK_DOWN -> 264;
			case KeyEvent.VK_UP -> 265;
			case KeyEvent.VK_PAGE_UP -> 266;
			case KeyEvent.VK_PAGE_DOWN -> 267;
			case KeyEvent.VK_HOME -> 268;
			case KeyEvent.VK_END -> 269;
			case KeyEvent.VK_CAPS_LOCK -> 280;
			case KeyEvent.VK_SCROLL_LOCK -> 281;
			case KeyEvent.VK_NUM_LOCK -> 282;
			case KeyEvent.VK_PAUSE -> 284;
			case KeyEvent.VK_SHIFT -> loc == KeyEvent.KEY_LOCATION_RIGHT ? 344 : 340;
			case KeyEvent.VK_CONTROL -> loc == KeyEvent.KEY_LOCATION_RIGHT ? 345 : 341;
			case KeyEvent.VK_ALT -> loc == KeyEvent.KEY_LOCATION_RIGHT ? 346 : 342;
			case KeyEvent.VK_MINUS -> 45;
			case KeyEvent.VK_EQUALS -> 61;
			case KeyEvent.VK_OPEN_BRACKET -> 91;
			case KeyEvent.VK_BACK_SLASH -> 92;
			case KeyEvent.VK_CLOSE_BRACKET -> 93;
			case KeyEvent.VK_SEMICOLON -> 59;
			case KeyEvent.VK_QUOTE -> 39;
			case KeyEvent.VK_COMMA -> 44;
			case KeyEvent.VK_PERIOD -> 46;
			case KeyEvent.VK_SLASH -> 47;
			case KeyEvent.VK_BACK_QUOTE -> 96;
			default -> -1;
		};
	}

	private static final class GraphicsEnvironmentSafe {
		static boolean isHeadless() {
			return java.awt.GraphicsEnvironment.isHeadless();
		}
	}
}
