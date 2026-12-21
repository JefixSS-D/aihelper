package local.aihelper;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;

import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Отдельное окно-оверлей с полным меню AI Helper 1:1 (2× HiDPI Java2D),
 * скрытое от захвата экрана Windows через WDA_EXCLUDEFROMCAPTURE.
 *
 * Вся логика и отрисовка AiMenuView выполняются на клиентском потоке Minecraft
 * (через StealthCursorScreen.extractRenderState), а Swing только показывает готовый кадр
 * и отправляет события мыши/клавиатуры в очередь — ноль ConcurrentModificationException.
 */
public final class StealthOverlay {
	public static final String WINDOW_TITLE = "AIHelper-StealthOverlay-v1";
	private static final int BUF_W = AiMenuView.LOGICAL_W * SwingCanvas.SCALE;
	private static final int BUF_H = AiMenuView.LOGICAL_H * SwingCanvas.SCALE;

	private static volatile boolean open = false;
	private static volatile boolean wdaVerified = false;
	private static volatile boolean suppressCursorRemoved = false;
	private static volatile long lastOpenMs = 0L;
	private static volatile BufferedImage latestFrame = null;
	private static volatile boolean viewReady = false;
	private static volatile int mouseX = -100;
	private static volatile int mouseY = -100;

	private static BufferedImage frontBuffer = null;
	private static BufferedImage backBuffer = null;
	private static AiMenuView view = null;
	private static final ConcurrentLinkedQueue<Runnable> inputQueue = new ConcurrentLinkedQueue<>();

	private static JDialog dialog;
	private static JPanel canvasPanel;
	private static int winW = AiMenuView.LOGICAL_W;
	private static int winH = AiMenuView.LOGICAL_H;
	private static Point dragOffset;
	private static boolean draggingWindow = false;
	private static boolean pageUpDown = false;
	private static boolean pageDownDown = false;

	private StealthOverlay() {}

	public static boolean isOpen() {
		return open;
	}

	public static boolean isWdaVerified() {
		return wdaVerified;
	}

	public static boolean canTryOverlay() {
		if (!Config.get().hide_on_capture) return false;
		if (!WinCapture.isWindows()) return false;
		try {
			return !GraphicsEnvironmentSafe.isHeadless();
		} catch (Throwable ignored) {
			return false;
		}
	}

	/** Открывает скрытое окно на Windows (если включено и поддерживается), иначе — обычное меню в игре. */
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

	private static void ensureViewOnMcThread() {
		if (view == null) {
			view = new AiMenuView(VirtualInput::new, StealthOverlay::close, null, true);
		}
		if (!viewReady) {
			view.init(AiMenuView.LOGICAL_W, AiMenuView.LOGICAL_H);
			viewReady = true;
		}
		if (backBuffer == null) {
			backBuffer = new BufferedImage(BUF_W, BUF_H, BufferedImage.TYPE_INT_ARGB);
		}
		if (frontBuffer == null) {
			frontBuffer = new BufferedImage(BUF_W, BUF_H, BufferedImage.TYPE_INT_ARGB);
		}
	}

	public static void openOverlay(Minecraft client) {
		if (client == null) return;
		if (System.currentTimeMillis() - lastOpenMs < 150L) return;
		lastOpenMs = System.currentTimeMillis();
		open = true;
		suppressCursorRemoved = false;
		inputQueue.clear();
		mouseX = -100;
		mouseY = -100;
		viewReady = false;
		try {
			ensureViewOnMcThread();
			renderFrameFromMcThread(1.0f);
		} catch (Throwable t) {
			open = false;
			AiHelperClient.LOG.warn("StealthOverlay initial render failed, fallback to AiScreen", t);
			client.gui.setScreen(new AiScreen());
			return;
		}
		if (!open) {
			client.gui.setScreen(new AiScreen());
			return;
		}
		client.gui.setScreen(new StealthCursorScreen());

		SwingUtilities.invokeLater(() -> {
			try {
				ensureBuilt();
				if (!dialog.isVisible()) {
					applyOpacitySafe(dialog, 0.0f);
					dialog.setVisible(true);
				}

				boolean ok = wdaVerified;
				if (!ok) {
					for (int attempt = 0; attempt < 4 && !ok; attempt++) {
						ok = WinCapture.excludeFromCapture(WINDOW_TITLE);
						if (!ok) {
							try {
								Thread.sleep(18L);
							} catch (InterruptedException ignored) {
								Thread.currentThread().interrupt();
								break;
							}
						}
					}
					wdaVerified = ok;
				}

				if (!ok) {
					// Никогда не показываем незащищённое окно на демке — откатываемся на обычное меню.
					dialog.setVisible(false);
					open = false;
					AiHelperClient.LOG.warn("StealthOverlay WDA unavailable ({}), fallback to AiScreen", WinCapture.lastStatus());
					Minecraft.getInstance().execute(() -> {
						Minecraft mc = Minecraft.getInstance();
						if (mc.gui.screen() instanceof StealthCursorScreen) {
							suppressCursorRemoved = true;
							mc.gui.setScreen(new AiScreen());
							suppressCursorRemoved = false;
						}
					});
					return;
				}

				applyOpacitySafe(dialog, 0.98f);
				dialog.toFront();
				dialog.requestFocus();
				if (canvasPanel != null) {
					canvasPanel.requestFocusInWindow();
					canvasPanel.repaint();
				}
			} catch (Throwable t) {
				open = false;
				wdaVerified = false;
				AiHelperClient.LOG.warn("StealthOverlay failed to open: {}", t.toString());
				Minecraft.getInstance().execute(() -> {
					Minecraft mc = Minecraft.getInstance();
					if (mc.gui.screen() instanceof StealthCursorScreen) {
						suppressCursorRemoved = true;
						mc.gui.setScreen(new AiScreen());
						suppressCursorRemoved = false;
					}
				});
			}
		});
	}

	/** Вызывается каждый кадр из StealthCursorScreen.extractRenderState на клиентском потоке Minecraft. */
	public static void renderFrameFromMcThread(float delta) {
		if (!open) return;
		ensureViewOnMcThread();

		Runnable r;
		while ((r = inputQueue.poll()) != null) {
			try {
				r.run();
			} catch (Throwable t) {
				AiHelperClient.LOG.warn("StealthOverlay input error: {}", t.toString());
			}
			if (!open) return;
		}

		BufferedImage img = backBuffer;
		Graphics2D g2 = img.createGraphics();
		try {
			g2.setColor(new Color(0x0E, 0x11, 0x17, 0xFF));
			g2.fillRect(0, 0, BUF_W, BUF_H);
			SwingCanvas canvas = new SwingCanvas(g2);
			float safeDelta = Float.isFinite(delta) ? Math.max(0.05f, Math.min(3.0f, delta)) : 1.0f;
			view.render(canvas, mouseX, mouseY, safeDelta);
		} catch (Throwable t) {
			open = false;
			inputQueue.clear();
			hideDialogLater();
			AiHelperClient.LOG.warn("StealthOverlay render failed, fallback to AiScreen", t);
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.gui.screen() instanceof StealthCursorScreen) {
				suppressCursorRemoved = true;
				mc.gui.setScreen(new AiScreen());
				suppressCursorRemoved = false;
			}
			return;
		} finally {
			g2.dispose();
		}
		BufferedImage prevFront = frontBuffer;
		frontBuffer = img;
		backBuffer = prevFront;
		latestFrame = img;

		JPanel p = canvasPanel;
		if (p != null && dialog != null && dialog.isVisible()) {
			p.repaint();
		}
	}

	public static void close() {
		if (!open && (dialog == null || !dialog.isVisible())) return;
		open = false;
		draggingWindow = false;
		pageUpDown = false;
		pageDownDown = false;
		inputQueue.clear();
		if (view != null) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null) {
				mc.execute(() -> {
					if (view != null) view.removed();
				});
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
			if (dialog != null) dialog.setVisible(false);
		});
	}

	static void onCursorScreenRemoved() {
		if (suppressCursorRemoved) return;
		if (open) {
			open = false;
			inputQueue.clear();
			hideDialogLater();
		}
	}

	public static void shutdown() {
		open = false;
		inputQueue.clear();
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
		int pw = canvasPanel != null ? Math.max(1, canvasPanel.getWidth()) : winW;
		return (int) Math.round(sx * (double) AiMenuView.LOGICAL_W / pw);
	}

	private static int toLogicalY(int sy) {
		int ph = canvasPanel != null ? Math.max(1, canvasPanel.getHeight()) : winH;
		return (int) Math.round(sy * (double) AiMenuView.LOGICAL_H / ph);
	}

	private static void ensureBuilt() {
		if (dialog != null) return;

		Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
		double scale = Math.max(1.25, Math.min(1.65, (scr.height * 0.56) / AiMenuView.LOGICAL_H));
		winW = (int) Math.round(AiMenuView.LOGICAL_W * scale);
		winH = (int) Math.round(AiMenuView.LOGICAL_H * scale);

		dialog = new JDialog();
		dialog.setTitle(WINDOW_TITLE);
		dialog.setUndecorated(true);
		dialog.setAlwaysOnTop(true);
		dialog.setFocusableWindowState(true);
		dialog.setBackground(new Color(0x0E, 0x11, 0x17));
		dialog.setSize(winW, winH);
		dialog.setLocation((scr.width - winW) / 2, Math.max(24, (scr.height - winH) / 2));

		dialog.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosing(WindowEvent e) {
				close();
			}
		});

		canvasPanel = new JPanel() {
			@Override
			protected void paintComponent(Graphics g) {
				super.paintComponent(g);
				Graphics2D g2 = (Graphics2D) g;
				g2.setColor(new Color(0x0E, 0x11, 0x17));
				g2.fillRect(0, 0, getWidth(), getHeight());
				BufferedImage frame = latestFrame;
				if (frame != null) {
					g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
					g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
					g2.drawImage(frame, 0, 0, getWidth(), getHeight(), null);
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
				mouseX = toLogicalX(e.getX());
				mouseY = toLogicalY(e.getY());
			}

			@Override
			public void mouseExited(MouseEvent e) {
				if (!draggingWindow) {
					mouseX = -100;
					mouseY = -100;
				}
			}

			@Override
			public void mousePressed(MouseEvent e) {
				canvasPanel.requestFocusInWindow();
				int lx = toLogicalX(e.getX());
				int ly = toLogicalY(e.getY());
				mouseX = lx;
				mouseY = ly;
				int btn = e.getButton() == MouseEvent.BUTTON3 ? 1 : (e.getButton() == MouseEvent.BUTTON1 ? 0 : -1);
				if (btn == 0 && view != null && view.isHeaderDragArea(lx, ly)) {
					draggingWindow = true;
					dragOffset = e.getPoint();
					return;
				}
				if (btn >= 0) {
					inputQueue.offer(() -> view.mouseClicked(lx, ly, btn));
				}
			}

			@Override
			public void mouseDragged(MouseEvent e) {
				if (draggingWindow && dragOffset != null) {
					Point loc = e.getLocationOnScreen();
					dialog.setLocation(loc.x - dragOffset.x, loc.y - dragOffset.y);
					return;
				}
				int lx = toLogicalX(e.getX());
				int ly = toLogicalY(e.getY());
				mouseX = lx;
				mouseY = ly;
				inputQueue.offer(() -> view.mouseDragged(ly));
			}

			@Override
			public void mouseReleased(MouseEvent e) {
				if (draggingWindow) {
					draggingWindow = false;
					return;
				}
				inputQueue.offer(() -> view.mouseReleased());
			}

			@Override
			public void mouseWheelMoved(java.awt.event.MouseWheelEvent e) {
				double vertical = -e.getPreciseWheelRotation();
				inputQueue.offer(() -> view.mouseScrolled(vertical));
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

				inputQueue.offer(() -> {
					if (view.isBinding()) {
						view.keyPressed(glfw, isEsc, false);
						return;
					}
					if (isEsc) {
						if (view.focusedInput() != null) view.clearFocus();
						else close();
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
							return;
						}
						view.onAwtKey(code, ctrl, shift);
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
				inputQueue.offer(() -> view.charTyped(ch));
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
		if (code >= KeyEvent.VK_A && code <= KeyEvent.VK_Z) return code; // 65..90 совпадает с GLFW
		if (code >= KeyEvent.VK_0 && code <= KeyEvent.VK_9) return code; // 48..57 совпадает с GLFW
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
