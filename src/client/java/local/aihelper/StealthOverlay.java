package local.aihelper;

import net.minecraft.client.Minecraft;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseMotionAdapter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Отдельное окно поверх Minecraft, скрытое от захвата экрана на Windows 10 2004+ / 11
 * (через WDA_EXCLUDEFROMCAPTURE). Окно самого Minecraft остаётся видимым (без чёрного экрана).
 * На Linux/macOS/headless или при отказе Windows автоматически откатывается на обычное меню в игре.
 */
public final class StealthOverlay {
	private static final Color BG = new Color(0x12, 0x14, 0x1B);
	private static final Color PANEL = new Color(0x18, 0x1B, 0x24);
	private static final Color CARD = new Color(0x1F, 0x23, 0x30);
	private static final Color BORDER = new Color(0x2F, 0x34, 0x45);
	private static final Color ACCENT = new Color(0x5B, 0x8D, 0xEF);
	private static final Color TEXT = new Color(0xEA, 0xEC, 0xF2);
	private static final Color MUTED = new Color(0x9A, 0xA0, 0xB2);
	private static final Color GREEN = new Color(0x55, 0xD4, 0x7C);
	private static final Color YELLOW = new Color(0xE0, 0xC0, 0x40);
	private static final Color RED = new Color(0xF0, 0x66, 0x6A);

	private static final String WINDOW_TITLE = "WinHost-" + ProcessHandle.current().pid() + "-" + Long.toHexString(System.nanoTime());

	private static volatile boolean open = false;
	private static volatile boolean wdaVerified = false;
	private static volatile boolean suppressCursorRemoved = false;
	private static volatile boolean pageUpHeld = false;
	private static volatile boolean pageDownHeld = false;
	private static volatile boolean chordTriggered = false;
	private static volatile long lastOpenMs = 0L;

	// Доступ только с Swing EDT.
	private static JDialog dialog;
	private static CardLayout cards;
	private static JPanel cardHost;
	private static String activeTab = "log";
	private static JPanel logContainer;
	private static JTextField searchField;
	private static JTextArea aiHistory;
	private static JTextField aiInput;
	private static JLabel wdaBadge;
	private static JLabel lockStatus;
	private static JLabel lockIdLabel;
	private static JPasswordField lockPassField;
	private static JLabel settingsStatus;
	private static JCheckBox cbEnabled;
	private static JCheckBox cbHideCapture;
	private static JCheckBox cbChatMsg;
	private static JCheckBox cbDnd;
	private static JLabel restoreKeyHint;
	private static JButton btnTabLog;
	private static JButton btnTabAi;
	private static JButton btnTabSettings;
	private static Timer refreshTimer;
	private static KeyEventDispatcher keyDispatcher;
	private static int lastLogSignature = -1;
	private static int lastAiSize = -1;
	private static Point dragOffset;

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
			return !GraphicsEnvironment.isHeadless();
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

	public static void openOverlay(Minecraft client) {
		if (client == null) return;
		if (System.currentTimeMillis() - lastOpenMs < 150L) return;
		lastOpenMs = System.currentTimeMillis();
		open = true;
		suppressCursorRemoved = false;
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

				applyOpacitySafe(dialog, 0.96f);
				syncStateToUi();
				lastLogSignature = -1;
				lastAiSize = -1;
				refreshContent();
				dialog.toFront();
				dialog.requestFocus();
				if (refreshTimer != null && !refreshTimer.isRunning()) refreshTimer.start();
			} catch (Throwable t) {
				open = false;
				AiHelperClient.LOG.warn("StealthOverlay error: {}", t.toString());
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

	public static void close() {
		closeAndThen(null);
	}

	public static void openInGameMenu() {
		closeAndThen(() -> {
			Minecraft mc = Minecraft.getInstance();
			mc.gui.setScreen(new AiScreen());
		});
	}

	private static void closeAndThen(Runnable onClientThread) {
		open = false;
		pageUpHeld = false;
		pageDownHeld = false;
		chordTriggered = false;
		SwingUtilities.invokeLater(() -> {
			if (refreshTimer != null) refreshTimer.stop();
			if (dialog != null && dialog.isVisible()) dialog.setVisible(false);
		});
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				if (mc.gui.screen() instanceof StealthCursorScreen) {
					suppressCursorRemoved = true;
					mc.gui.setScreen(null);
					suppressCursorRemoved = false;
				}
				if (onClientThread != null) onClientThread.run();
			});
		}
	}

	public static void onCursorScreenRemoved() {
		if (suppressCursorRemoved) return;
		open = false;
		SwingUtilities.invokeLater(() -> {
			if (refreshTimer != null) refreshTimer.stop();
			if (dialog != null && dialog.isVisible()) dialog.setVisible(false);
		});
	}

	public static void shutdown() {
		open = false;
		SwingUtilities.invokeLater(() -> {
			if (refreshTimer != null) {
				refreshTimer.stop();
				refreshTimer = null;
			}
			if (keyDispatcher != null) {
				KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(keyDispatcher);
				keyDispatcher = null;
			}
			if (dialog != null) {
				dialog.dispose();
				dialog = null;
			}
			wdaVerified = false;
		});
	}

	// ------------------------------------------------------------------ Swing UI

	private static void ensureBuilt() {
		if (dialog != null) return;

		dialog = new JDialog((Window) null, WINDOW_TITLE);
		dialog.setType(Window.Type.UTILITY);
		dialog.setUndecorated(true);
		dialog.setAlwaysOnTop(true);
		dialog.setFocusableWindowState(true);
		dialog.setSize(580, 440);
		dialog.setLocationRelativeTo(null);
		dialog.getContentPane().setBackground(BG);

		JPanel root = new JPanel(new BorderLayout());
		root.setBackground(BG);
		root.setBorder(BorderFactory.createLineBorder(BORDER, 1));
		dialog.setContentPane(root);

		root.add(buildHeader(), BorderLayout.NORTH);

		cards = new CardLayout();
		cardHost = new JPanel(cards);
		cardHost.setBackground(BG);
		cardHost.add(buildLockPanel(), "lock");
		cardHost.add(buildLogPanel(), "log");
		cardHost.add(buildAiPanel(), "ai");
		cardHost.add(buildSettingsPanel(), "settings");
		root.add(cardHost, BorderLayout.CENTER);

		keyDispatcher = e -> {
			if (dialog == null || !dialog.isVisible() || !dialog.isActive()) return false;
			int code = e.getKeyCode();
			if (e.getID() == KeyEvent.KEY_PRESSED) {
				if (code == KeyEvent.VK_ESCAPE) {
					close();
					return true;
				}
				if (code == KeyEvent.VK_PAGE_UP) pageUpHeld = true;
				if (code == KeyEvent.VK_PAGE_DOWN) pageDownHeld = true;
				if (pageUpHeld && pageDownHeld && !chordTriggered) {
					chordTriggered = true;
					close();
					return true;
				}
			} else if (e.getID() == KeyEvent.KEY_RELEASED) {
				if (code == KeyEvent.VK_PAGE_UP) pageUpHeld = false;
				if (code == KeyEvent.VK_PAGE_DOWN) pageDownHeld = false;
				if (!pageUpHeld || !pageDownHeld) chordTriggered = false;
			}
			return false;
		};
		KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(keyDispatcher);

		refreshTimer = new Timer(550, ev -> {
			if (open && dialog != null && dialog.isVisible()) refreshContent();
		});
		refreshTimer.setRepeats(true);
	}

	private static JPanel buildHeader() {
		JPanel header = new JPanel(new BorderLayout(8, 0));
		header.setBackground(PANEL);
		header.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createMatteBorder(0, 0, 1, 0, BORDER),
			new EmptyBorder(7, 10, 7, 8)
		));

		JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
		left.setOpaque(false);
		wdaBadge = new JLabel("● Скрыто на демке");
		wdaBadge.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
		wdaBadge.setForeground(GREEN);
		left.add(wdaBadge);
		header.add(left, BorderLayout.WEST);

		JPanel tabs = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 0));
		tabs.setOpaque(false);
		btnTabLog = smallButton("Вопросы", false, () -> switchTab("log"));
		btnTabAi = smallButton("ИИ", false, () -> switchTab("ai"));
		btnTabSettings = smallButton("Настройки", false, () -> switchTab("settings"));
		tabs.add(btnTabLog);
		tabs.add(btnTabAi);
		tabs.add(btnTabSettings);
		header.add(tabs, BorderLayout.CENTER);

		JButton btnClose = smallButton("×", false, StealthOverlay::close);
		btnClose.setPreferredSize(new Dimension(28, 24));
		header.add(btnClose, BorderLayout.EAST);

		// Перетаскивание окна за верхнюю панель.
		header.setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
		header.addMouseListener(new MouseAdapter() {
			@Override
			public void mousePressed(MouseEvent e) {
				dragOffset = e.getPoint();
			}
		});
		header.addMouseMotionListener(new MouseMotionAdapter() {
			@Override
			public void mouseDragged(MouseEvent e) {
				if (dragOffset != null && dialog != null) {
					Point loc = dialog.getLocationOnScreen();
					dialog.setLocation(loc.x + e.getX() - dragOffset.x, loc.y + e.getY() - dragOffset.y);
				}
			}
		});
		return header;
	}

	private static JPanel buildLockPanel() {
		JPanel p = new JPanel();
		p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
		p.setBackground(BG);
		p.setBorder(new EmptyBorder(46, 54, 46, 54));

		JLabel title = new JLabel("Требуется пароль устройства");
		title.setForeground(TEXT);
		title.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
		title.setAlignmentX(Component.CENTER_ALIGNMENT);
		p.add(title);
		p.add(Box.createVerticalStrut(10));

		lockStatus = new JLabel("Проверка доступа...");
		lockStatus.setForeground(YELLOW);
		lockStatus.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
		lockStatus.setAlignmentX(Component.CENTER_ALIGNMENT);
		p.add(lockStatus);
		p.add(Box.createVerticalStrut(16));

		lockPassField = new JPasswordField();
		styleField(lockPassField);
		lockPassField.setMaximumSize(new Dimension(360, 30));
		lockPassField.addActionListener(ev -> submitOverlayUnlock());
		p.add(lockPassField);
		p.add(Box.createVerticalStrut(10));

		JPanel actions = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
		actions.setOpaque(false);
		actions.add(smallButton("Разблокировать", true, StealthOverlay::submitOverlayUnlock));
		actions.add(smallButton("Проверить снова", false, () -> AuthManager.checkNow(msg -> SwingUtilities.invokeLater(() -> {
			if (lockStatus != null) lockStatus.setText(msg);
			refreshContent();
		}))));
		p.add(actions);
		p.add(Box.createVerticalStrut(18));

		JPanel idRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
		idRow.setOpaque(false);
		lockIdLabel = new JLabel("ID: " + AuthManager.shortHwid());
		lockIdLabel.setForeground(MUTED);
		lockIdLabel.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
		idRow.add(lockIdLabel);
		idRow.add(smallButton("Копировать ID", false, () -> {
			copyClipboard(AuthManager.hwid());
			if (lockStatus != null) lockStatus.setText("ID устройства скопирован");
		}));
		p.add(idRow);
		return p;
	}

	private static void submitOverlayUnlock() {
		if (lockPassField == null) return;
		String pw = new String(lockPassField.getPassword());
		if (lockStatus != null) lockStatus.setText("Проверяю...");
		AuthManager.unlock(pw, msg -> SwingUtilities.invokeLater(() -> {
			if (AuthManager.isUnlocked()) {
				lockPassField.setText("");
				lastLogSignature = -1;
			} else if (lockStatus != null) {
				lockStatus.setText(msg);
			}
			refreshContent();
		}));
	}

	private static JPanel buildLogPanel() {
		JPanel p = new JPanel(new BorderLayout(0, 8));
		p.setBackground(BG);
		p.setBorder(new EmptyBorder(10, 10, 10, 10));

		JPanel bar = new JPanel(new BorderLayout(6, 0));
		bar.setOpaque(false);
		searchField = new JTextField();
		styleField(searchField);
		searchField.setToolTipText("Поиск по нику, вопросу или ответу");
		searchField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
			@Override public void insertUpdate(javax.swing.event.DocumentEvent e) { lastLogSignature = -1; refreshLog(); }
			@Override public void removeUpdate(javax.swing.event.DocumentEvent e) { lastLogSignature = -1; refreshLog(); }
			@Override public void changedUpdate(javax.swing.event.DocumentEvent e) { lastLogSignature = -1; refreshLog(); }
		});
		bar.add(searchField, BorderLayout.CENTER);
		bar.add(smallButton("Очистить", false, () -> {
			Minecraft.getInstance().execute(ChatListener::clearLog);
			lastLogSignature = -1;
			refreshLog();
		}), BorderLayout.EAST);
		p.add(bar, BorderLayout.NORTH);

		logContainer = new JPanel();
		logContainer.setLayout(new BoxLayout(logContainer, BoxLayout.Y_AXIS));
		logContainer.setBackground(BG);

		JScrollPane sp = new JScrollPane(logContainer);
		sp.setBorder(BorderFactory.createLineBorder(BORDER, 1));
		sp.getViewport().setBackground(BG);
		sp.getVerticalScrollBar().setUnitIncrement(16);
		p.add(sp, BorderLayout.CENTER);
		return p;
	}

	private static JPanel buildAiPanel() {
		JPanel p = new JPanel(new BorderLayout(0, 8));
		p.setBackground(BG);
		p.setBorder(new EmptyBorder(10, 10, 10, 10));

		aiHistory = new JTextArea();
		aiHistory.setEditable(false);
		aiHistory.setLineWrap(true);
		aiHistory.setWrapStyleWord(true);
		aiHistory.setBackground(PANEL);
		aiHistory.setForeground(TEXT);
		aiHistory.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
		aiHistory.setBorder(new EmptyBorder(8, 8, 8, 8));

		JScrollPane sp = new JScrollPane(aiHistory);
		sp.setBorder(BorderFactory.createLineBorder(BORDER, 1));
		p.add(sp, BorderLayout.CENTER);

		JPanel bottom = new JPanel(new BorderLayout(6, 0));
		bottom.setOpaque(false);
		aiInput = new JTextField();
		styleField(aiInput);
		aiInput.addActionListener(ev -> sendAiPrompt());
		bottom.add(aiInput, BorderLayout.CENTER);

		JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
		btns.setOpaque(false);
		btns.add(smallButton("Спросить", true, StealthOverlay::sendAiPrompt));
		btns.add(smallButton("Копировать ответ", false, () -> {
			List<Assistant.Message> h = Assistant.history(Assistant.Mode.CHAT);
			for (int i = h.size() - 1; i >= 0; i--) {
				if (!h.get(i).mine()) {
					copyClipboard(h.get(i).text());
					break;
				}
			}
		}));
		bottom.add(btns, BorderLayout.EAST);
		p.add(bottom, BorderLayout.SOUTH);
		return p;
	}

	private static void sendAiPrompt() {
		if (aiInput == null) return;
		String txt = aiInput.getText().trim();
		if (txt.isEmpty()) return;
		aiInput.setText("");
		Minecraft.getInstance().execute(() -> Assistant.send(Assistant.Mode.CHAT, txt, r -> SwingUtilities.invokeLater(StealthOverlay::refreshAi)));
		lastAiSize = -1;
		refreshAi();
	}

	private static JPanel buildSettingsPanel() {
		JPanel p = new JPanel();
		p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
		p.setBackground(BG);
		p.setBorder(new EmptyBorder(14, 16, 14, 16));

		cbEnabled = darkCheck("Бот включён", () -> {
			Config.get().enabled = cbEnabled.isSelected();
			Config.save();
		});
		cbHideCapture = darkCheck("Скрывать меню на демке (Windows, без чёрного экрана)", () -> {
			Config.get().hide_on_capture = cbHideCapture.isSelected();
			Config.save();
			updateSettingsStatus();
		});
		cbChatMsg = darkCheck("Сообщения [AI] в чате игры", () -> {
			Config.get().chat_messages = cbChatMsg.isSelected();
			Config.save();
		});
		cbDnd = darkCheck("Режим «Не беспокоить» (DND)", () -> {
			Config.get().dnd = cbDnd.isSelected();
			Config.save();
		});

		p.add(cbEnabled);
		p.add(Box.createVerticalStrut(6));
		p.add(cbHideCapture);
		p.add(Box.createVerticalStrut(6));
		p.add(cbChatMsg);
		p.add(Box.createVerticalStrut(6));
		p.add(cbDnd);
		p.add(Box.createVerticalStrut(12));

		JPanel panicRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
		panicRow.setOpaque(false);
		panicRow.setAlignmentX(Component.LEFT_ALIGNMENT);
		JButton panicBtn = smallButton("Вырубить мод и очистить чат", true, PanicMode::activate);
		panicBtn.setBackground(new Color(0x9E, 0x35, 0x3B));
		panicBtn.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createLineBorder(RED, 1),
			new EmptyBorder(4, 10, 4, 10)
		));
		panicRow.add(panicBtn);
		p.add(panicRow);
		p.add(Box.createVerticalStrut(6));

		restoreKeyHint = new JLabel();
		restoreKeyHint.setForeground(YELLOW);
		restoreKeyHint.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
		restoreKeyHint.setAlignmentX(Component.LEFT_ALIGNMENT);
		p.add(restoreKeyHint);
		p.add(Box.createVerticalStrut(12));

		settingsStatus = new JLabel();
		settingsStatus.setForeground(MUTED);
		settingsStatus.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
		settingsStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
		p.add(settingsStatus);
		p.add(Box.createVerticalStrut(18));

		JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
		row.setOpaque(false);
		row.setAlignmentX(Component.LEFT_ALIGNMENT);
		row.add(smallButton("Открыть полное меню в игре", false, StealthOverlay::openInGameMenu));
		p.add(row);

		JLabel hint = new JLabel("<html><body style='width:500px;color:#8a90a2;'>Закрыть: <b>Esc</b> или кнопка возврата. Перетащить: за верхнюю панель.<br/>Полное меню нужно для настройки клавиши возврата, API-ключей, базы и панели владельца.</body></html>");
		hint.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
		hint.setAlignmentX(Component.LEFT_ALIGNMENT);
		p.add(Box.createVerticalStrut(12));
		p.add(hint);
		p.add(Box.createVerticalGlue());
		return p;
	}

	private static void switchTab(String name) {
		activeTab = name;
		if (!AuthManager.isLocked()) {
			cards.show(cardHost, name);
		}
		styleTabButtons();
		refreshContent();
	}

	private static void styleTabButtons() {
		setTabActive(btnTabLog, "log".equals(activeTab));
		setTabActive(btnTabAi, "ai".equals(activeTab));
		setTabActive(btnTabSettings, "settings".equals(activeTab));
	}

	private static void setTabActive(JButton b, boolean active) {
		if (b == null) return;
		b.setBackground(active ? ACCENT : CARD);
		b.setForeground(active ? Color.WHITE : TEXT);
	}

	private static void syncStateToUi() {
		Config cfg = Config.get();
		if (cbEnabled != null) cbEnabled.setSelected(cfg.enabled);
		if (cbHideCapture != null) cbHideCapture.setSelected(cfg.hide_on_capture);
		if (cbChatMsg != null) cbChatMsg.setSelected(cfg.chat_messages);
		if (cbDnd != null) cbDnd.setSelected(cfg.dnd);
		if (restoreKeyHint != null) restoreKeyHint.setText("Вернуть мод обратно: " + Keys.restoreKeyLabel());
		updateSettingsStatus();
		styleTabButtons();
	}

	private static void updateSettingsStatus() {
		if (wdaBadge != null) {
			wdaBadge.setText(wdaVerified ? "● Скрыто на демке" : "● " + WinCapture.lastStatus());
			wdaBadge.setForeground(wdaVerified ? GREEN : YELLOW);
		}
		if (settingsStatus != null) {
			settingsStatus.setText("Захват экрана: " + WinCapture.lastStatus());
		}
	}

	private static void refreshContent() {
		if (cardHost == null) return;
		boolean locked = AuthManager.isLocked();
		if (locked) {
			cards.show(cardHost, "lock");
			if (lockStatus != null) lockStatus.setText(AuthManager.status());
			if (lockIdLabel != null) lockIdLabel.setText("ID: " + AuthManager.shortHwid());
			if (btnTabLog != null) btnTabLog.setVisible(false);
			if (btnTabAi != null) btnTabAi.setVisible(false);
			if (btnTabSettings != null) btnTabSettings.setVisible(false);
			return;
		}
		if (btnTabLog != null) btnTabLog.setVisible(true);
		if (btnTabAi != null) btnTabAi.setVisible(true);
		if (btnTabSettings != null) btnTabSettings.setVisible(true);
		cards.show(cardHost, activeTab);
		if ("log".equals(activeTab)) refreshLog();
		else if ("ai".equals(activeTab)) refreshAi();
		else syncStateToUi();
	}

	private static void refreshLog() {
		if (logContainer == null) return;
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) return;
		String q = searchField == null ? "" : searchField.getText().trim().toLowerCase(Locale.ROOT);
		mc.execute(() -> {
			List<ChatListener.Entry> snapshot = new ArrayList<>(ChatListener.LOG);
			SwingUtilities.invokeLater(() -> renderLogSnapshot(snapshot, q));
		});
	}

	private static void renderLogSnapshot(List<ChatListener.Entry> snapshot, String q) {
		if (logContainer == null) return;

		int sig = q.hashCode();
		for (ChatListener.Entry e : snapshot) {
			sig = 31 * sig + e.id;
			sig = 31 * sig + e.status.ordinal();
			sig = 31 * sig + e.answer.hashCode();
			sig = 31 * sig + e.error.hashCode();
		}
		if (sig == lastLogSignature) return;
		lastLogSignature = sig;

		logContainer.removeAll();
		int shown = 0;
		for (int i = snapshot.size() - 1; i >= 0 && shown < 50; i--) {
			ChatListener.Entry e = snapshot.get(i);
			if (!q.isEmpty()) {
				String hay = (e.nick + " " + e.question + " " + e.answer + " " + e.error + " " + e.model).toLowerCase(Locale.ROOT);
				if (!hay.contains(q)) continue;
			}
			logContainer.add(buildEntryCard(e));
			logContainer.add(Box.createVerticalStrut(6));
			shown++;
		}
		if (shown == 0) {
			JLabel empty = new JLabel("Пока нет вопросов.");
			empty.setForeground(MUTED);
			empty.setBorder(new EmptyBorder(12, 12, 12, 12));
			logContainer.add(empty);
		}
		logContainer.revalidate();
		logContainer.repaint();
	}

	private static JPanel buildEntryCard(ChatListener.Entry e) {
		JPanel card = new JPanel();
		card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
		card.setBackground(CARD);
		card.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createLineBorder(BORDER, 1),
			new EmptyBorder(7, 9, 7, 9)
		));
		card.setAlignmentX(Component.LEFT_ALIGNMENT);
		card.setMaximumSize(new Dimension(Integer.MAX_VALUE, 180));

		Color stColor = switch (e.status) {
			case READY, SENT -> GREEN;
			case ERROR, BLOCKED -> RED;
			case NO_ANSWER -> YELLOW;
			default -> MUTED;
		};
		String meta = e.status.label
			+ (e.model.isEmpty() ? "" : " · " + e.model)
			+ (e.latencyMs >= 0 ? String.format(Locale.ROOT, " · %.1fs", e.latencyMs / 1000.0) : "");

		JPanel top = new JPanel(new BorderLayout());
		top.setOpaque(false);
		JLabel nick = new JLabel(e.nick);
		nick.setForeground(TEXT);
		nick.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
		JLabel st = new JLabel(meta);
		st.setForeground(stColor);
		st.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
		top.add(nick, BorderLayout.WEST);
		top.add(st, BorderLayout.EAST);
		card.add(top);

		JLabel qLbl = new JLabel("<html><body style='width:500px;color:#d0d4e0;'>" + esc(e.question) + "</body></html>");
		qLbl.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
		card.add(Box.createVerticalStrut(3));
		card.add(qLbl);

		if (!e.answer.isEmpty()) {
			JLabel aLbl = new JLabel("<html><body style='width:500px;color:#8be9a8;'>" + esc(e.answer) + "</body></html>");
			aLbl.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
			card.add(Box.createVerticalStrut(3));
			card.add(aLbl);
		} else if (!e.error.isEmpty()) {
			JLabel eLbl = new JLabel("<html><body style='width:500px;color:#f0666a;'>" + esc(e.error) + "</body></html>");
			eLbl.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
			card.add(Box.createVerticalStrut(3));
			card.add(eLbl);
		}

		JPanel btns = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
		btns.setOpaque(false);
		if (!e.commands().isEmpty() && e.status != ChatListener.Status.ERROR) {
			btns.add(smallButton("Отправить", e.status == ChatListener.Status.READY, () -> {
				Minecraft.getInstance().execute(() -> ChatListener.sendNow(e));
				lastLogSignature = -1;
			}));
			btns.add(smallButton("Копировать", false, () -> {
				String cmd = e.command();
				if (cmd != null) copyClipboard("/" + cmd);
			}));
		}
		if (e.status != ChatListener.Status.THINKING && e.status != ChatListener.Status.QUEUED) {
			btns.add(smallButton("Обновить", false, () -> {
				Minecraft.getInstance().execute(() -> ChatListener.regenerate(e));
				lastLogSignature = -1;
			}));
		}
		card.add(Box.createVerticalStrut(5));
		card.add(btns);
		return card;
	}

	private static void refreshAi() {
		if (aiHistory == null) return;
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) return;
		mc.execute(() -> {
			List<Assistant.Message> snap = new ArrayList<>(Assistant.history(Assistant.Mode.CHAT));
			boolean busy = Assistant.thinking(Assistant.Mode.CHAT);
			SwingUtilities.invokeLater(() -> {
				if (aiHistory == null) return;
				int size = snap.size() * 2 + (busy ? 1 : 0);
				if (size == lastAiSize) return;
				lastAiSize = size;
				StringBuilder sb = new StringBuilder();
				for (Assistant.Message m : snap) {
					sb.append(m.mine() ? "Вы: " : "ИИ: ").append(m.text()).append("\n\n");
				}
				if (busy) sb.append("ИИ думает...");
				aiHistory.setText(sb.toString());
				aiHistory.setCaretPosition(sb.length());
			});
		});
	}

	// ------------------------------------------------------------------ Helpers

	private static JButton smallButton(String label, boolean primary, Runnable action) {
		JButton b = new JButton(label);
		b.setFocusPainted(false);
		b.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
		b.setForeground(primary ? Color.WHITE : TEXT);
		b.setBackground(primary ? ACCENT : CARD);
		b.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createLineBorder(primary ? ACCENT : BORDER, 1),
			new EmptyBorder(3, 8, 3, 8)
		));
		b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		b.addActionListener(ev -> action.run());
		return b;
	}

	private static JCheckBox darkCheck(String label, Runnable onChange) {
		JCheckBox cb = new JCheckBox(label);
		cb.setOpaque(false);
		cb.setForeground(TEXT);
		cb.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
		cb.setFocusPainted(false);
		cb.setAlignmentX(Component.LEFT_ALIGNMENT);
		cb.addActionListener(ev -> onChange.run());
		return cb;
	}

	private static void styleField(JTextField f) {
		f.setBackground(PANEL);
		f.setForeground(TEXT);
		f.setCaretColor(TEXT);
		f.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
		f.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createLineBorder(BORDER, 1),
			new EmptyBorder(4, 7, 4, 7)
		));
	}

	private static void copyClipboard(String text) {
		try {
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
		} catch (Throwable ignored) {
		}
	}

	private static void applyOpacitySafe(JDialog d, float opacity) {
		try {
			d.setOpacity(Math.max(0.0f, Math.min(1.0f, opacity)));
		} catch (Throwable ignored) {
		}
	}

	private static String esc(String s) {
		if (s == null) return "";
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}
}
