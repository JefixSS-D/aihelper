package local.aihelper;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/** Меню мода: вопросы игроков, обучение (база знаний), настройки и отладка разбора чата. */
public final class AiScreen extends Screen {
	private static final int WHITE = 0xFFE6E6E6;
	private static final int GREY = 0xFF9A9A9A;
	private static final int DIM = 0xFF5F5F5F;
	/** {кнопка, при наведении, текст, фон выделения} */
	private static final int[][] THEMES = {
		{0xFF0A82FD, 0xFF2A93FF, 0xFF5FB4FF, 0xFF15293F},
		{0xFF8B5CF6, 0xFFA078F8, 0xFFC0A6FF, 0xFF261C40},
		{0xFF10A968, 0xFF1FC27C, 0xFF5CE0A8, 0xFF10301F},
		{0xFFE2557A, 0xFFEC7092, 0xFFFF9DB5, 0xFF3A1822},
		{0xFFE08A1E, 0xFFEFA040, 0xFFFFC274, 0xFF38260F}};
	private static final String[] THEME_NAMES = {"Синий", "Фиолетовый", "Зелёный", "Розовый", "Оранжевый"};
	private static final int GREEN = 0xFF55D47C;
	private static final int RED = 0xFFF0666A;
	private static final int YELLOW = 0xFFE0C040;
	private static final int PANEL = 0xF5141414;
	private static final int SIDE = 0xFF0E0E0E;
	private static final int CARD = 0xFF1B1B1B;
	private static final int CARD_HOVER = 0xFF232323;
	private static final int BORDER = 0xFF2A2A2A;
	private static final int SIDEBAR = 92;
	private static final int HEADER = 30;

	private enum Tab {
		LOG("Вопросы"), CHAT("Чат"), ASSIST("ИИ-чат"), EDITOR("Редактор"), TEACH("Обучение"), BASE("База"), GAPS("Пробелы"), AIS("Нейросети"), REVIEW("Сравнение"), PROMPTS("Промпты"), STATS("Статистика"), SETTINGS("Настройки");

		final String title;

		Tab(String title) {
			this.title = title;
		}
	}

	private record Hit(int x, int y, int w, int h, Runnable action) {}

	private final Font fnt = Minecraft.getInstance().font;
	private final List<Hit> hits = new ArrayList<>();
	private static Tab tab = Tab.LOG; // запоминаем вкладку между открытиями
	private int px, py, pw, ph;
	/** Прокручиваемая область. */
	private int vx, vy, vw, vh;

	private final float[] scroll = new float[Tab.values().length];
	private final float[] target = new float[Tab.values().length];
	private int contentHeight;
	private boolean stickChat = true;
	private boolean onlyQuestions = false;
	private boolean dragging = false;
	private boolean binding = false;
	private boolean bindingRestore = false;

	private EditBox logSearch, teachQ, teachA, ask, search, aiName, aiKey, aiBase, aiModel, aiEffort, cmdA, cmdM, ignore;
	private EditBox authUrlBox, authPassBox, authAdminBox, authNewPassBox;
	private String logSearchText = "";
	private String searchText = "";
	private boolean showReleaseNotes = false;
	private boolean showLockOwner = false;
	private boolean showAuthSecrets = false;
	private boolean authRevokeAllOnChange = true;
	private boolean confirmAuthRevokeAll = false;
	private final List<MaskRect> maskedBoxes = new ArrayList<>();

	private record MaskRect(int x, int y, int w, String value, boolean focused) {}
	private static Config.Provider editing;
	private Config.Provider confirmDelete;
	private final java.util.Map<String, String> testResults = new java.util.HashMap<>();
	private String editingQuestion;
	private String confirmPair;
	private boolean confirmReset;
	private int section;
	private final java.util.Map<String, Float> anim = new java.util.HashMap<>();
	private float indicator = -1;
	private float frameDelta;
	private String askText = "";
	private boolean stickAssist = true;
	private boolean stickEditor = true;
	private String askEditText = "";
	private EditBox askEdit, entryEdit, tgToken, tgChat;
	private ChatListener.Entry editEntry;
	private EditBox reviewSource, reviewEdit;
	private Review.Item reviewEditing;
	private int reviewFilter;
	private EditBox reviewSearch;
	private String reviewSearchText = "";
	private int reviewLimit = 30;
	private boolean confirmClearReview;
	private EditBox promptName, promptText, filterBox;
	private static Config.Prompt editingPrompt;
	private Config.Prompt confirmDeletePrompt;
	private int logFilter;
	private boolean confirmSendSure;
	private record Menu(int x, int y, ChatListener.RawLine line) {}
	private Menu popup;
	private final List<Hit> rhits = new ArrayList<>();
	private double clickX, clickY;
	private String tgResult = "";
	private final java.util.Map<String, List<String>> wrapCache = new java.util.HashMap<>();
	private String teachQText = "";
	private String teachAText = "";
	private String flash = "";
	private int flashColor = GREEN;
	private long flashUntil = 0;

	public AiScreen() {
		super(Component.literal("AI Helper"));
	}

	// ------------------------------------------------------------------ init

	@Override
	protected void init() {
		pw = Math.min(this.width - 12, 470);
		ph = Math.min(this.height - 12, 290);
		px = (this.width - pw) / 2;
		py = (this.height - ph) / 2;
		vx = px + SIDEBAR + 8;
		vy = py + HEADER + 4;
		vw = pw - SIDEBAR - 20;
		vh = ph - HEADER - 20;
		Config cfg = Config.get();

		wrapCache.clear();
		logSearch = box("поиск по нику, вопросу или ответу", 120, logSearchText, v -> logSearchText = v);
		authUrlBox = box("https://...", 256, AuthManager.serverUrl(), v -> { });
		authPassBox = box("общий пароль", 128, "", v -> { });
		authAdminBox = box("ключ владельца", 200, AuthManager.adminToken(), v -> { });
		authNewPassBox = box("новый общий пароль (от 6 символов)", 128, "", v -> { });
		teachQ = box("вопрос игрока", 1000, teachQText, v -> teachQText = v);
		teachA = box("правильный ответ", 1000, teachAText, v -> teachAText = v);
		ask = box("напишите ИИ и нажмите Enter", 2000, askText, v -> askText = v);
		search = box("поиск по вопросам и ответам", 200, searchText, v -> searchText = v);
		aiName = box("название", 40, "", v -> { if (editing != null) editing.name = v; });
		aiKey = box("API-ключ", 400, "", v -> { if (editing != null) editing.key = v.trim(); });
		aiBase = box("адрес API (без /chat/completions)", 300, "", v -> { if (editing != null) editing.base = v.trim(); });
		aiModel = box("модель", 120, "", v -> { if (editing != null) editing.model = v.trim(); });
		aiEffort = box("пусто, low, medium, high или none", 20, "", v -> { if (editing != null) editing.effort = v.trim(); });
		askEdit = box("что поменять в базе? Enter - отправить", 2000, askEditText, v -> askEditText = v);
		entryEdit = box("ваш ответ", 240, "", v -> { });
		tgToken = box("токен бота от @BotFather", 100, cfg.tg_token, v -> cfg.tg_token = v.trim());
		tgChat = box("ваш ID (бот напишет его на /start)", 30, cfg.tg_chat, v -> cfg.tg_chat = v.trim());
		reviewSource = box("название источника", 30, "", v -> { });
		reviewSearch = box("поиск по вопросам и ответам", 200, reviewSearchText, v -> { reviewSearchText = v; reviewLimit = 30; });
		reviewEdit = box("свой вариант ответа", 400, "", v -> { });
		promptName = box("название набора", 60, "", v -> { if (editingPrompt != null) editingPrompt.name = v; });
		promptText = box("вставьте или напишите инструкцию", 8000, "", v -> { if (editingPrompt != null) editingPrompt.text = v; });
		filterBox = box("инструкция для фильтра", 3000, cfg.filter_prompt, v -> cfg.filter_prompt = v);
		editPrompt(editingPrompt);
		cmdA = box("a {nick} {answer}", 120, cfg.command, v -> { if (!v.isBlank()) cfg.command = v; });
		cmdM = box("m {nick} {answer}", 120, cfg.command_local, v -> cfg.command_local = v);
		ignore = box("Ник1, Ник2", 500, String.join(", ", cfg.ignore_nicks), v -> cfg.ignore_nicks =
			new ArrayList<>(java.util.Arrays.stream(v.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList()));
		edit(editing);
	}

	/** Открывает карточку нейросети для редактирования (null - закрыть). */
	private void edit(Config.Provider p) {
		editing = null; // чтобы setValue не переписал предыдущую
		if (p != null) {
			aiName.setValue(p.name);
			aiKey.setValue(p.key);
			aiBase.setValue(p.base);
			aiModel.setValue(p.model);
			aiEffort.setValue(p.effort);
		}
		editing = p;
	}

	private EditBox box(String hint, int max, String value, Consumer<String> onChange) {
		EditBox b = new EditBox(fnt, 0, 0, 100, 10, Component.literal(hint));
		b.setMaxLength(max);
		b.setBordered(false);
		b.setHint(Component.literal(hint));
		b.setValue(value == null ? "" : value);
		b.setResponder(onChange);
		b.visible = false;
		return this.addRenderableWidget(b);
	}

	private void editPrompt(Config.Prompt pr) {
		editingPrompt = null; // чтобы setValue не переписал прежний набор
		if (pr != null) {
			promptName.setValue(pr.name);
			promptText.setValue(pr.text);
		}
		editingPrompt = pr;
	}

	private void setTab(Tab t) {
		popup = null;
		tab = t;
		binding = false;
		bindingRestore = false;
		this.setFocused(null);
	}

	@Override
	public void removed() {
		Config.save();
		super.removed();
	}

	// ------------------------------------------------------------------ render

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
		hits.clear();
		rhits.clear();
		maskedBoxes.clear();
		Config cfg = Config.get();
		int i = tab.ordinal();

		rounded(g, px - 1, py - 1, pw + 2, ph + 2, BORDER);
		rounded(g, px, py, pw, ph, PANEL);

		if (AuthManager.isLocked()) {
			for (EditBox b : allBoxes()) b.visible = false;
			drawLockScreen(g, mx, my);
			super.extractRenderState(g, mx, my, delta);
			drawMasks(g);
			if (!flash.isEmpty() && System.currentTimeMillis() < flashUntil) {
				text(g, fnt.plainSubstrByWidth(flash, pw - 24), px + 12, py + ph - 12, flashColor);
			}
			return;
		}

		g.fill(px + 1, py + 1, px + SIDEBAR, py + ph - 1, SIDE);
		g.fill(px + SIDEBAR, py + 1, px + SIDEBAR + 1, py + ph - 1, BORDER);

		text(g, "✦ AI Helper", px + 10, py + 11, accentText());
		frameDelta = delta;
		float wanted = py + HEADER + 4 + tab.ordinal() * 17;
		indicator = indicator < 0 ? wanted : indicator + (wanted - indicator) * Math.min(1f, delta * 0.7f);
		rounded(g, px + 6, Math.round(indicator), SIDEBAR - 12, 16, selected());
		g.fill(px + 6, Math.round(indicator) + 3, px + 8, Math.round(indicator) + 13, accent());
		int ty = py + HEADER + 4;
		for (Tab t : Tab.values()) {
			boolean on = t == tab;
			if (!on && over(mx, my, px + 6, ty, SIDEBAR - 12, 16)) rounded(g, px + 6, ty, SIDEBAR - 12, 16, CARD);
			text(g, t.title, px + 14, ty + 4, on ? accentText() : GREY);
			if (t == Tab.TEACH && !Learner.PENDING.isEmpty()) rounded(g, px + SIDEBAR - 15, ty + 5, 6, 6, YELLOW);
			if (t == Tab.REVIEW && !Review.ITEMS.isEmpty()) rounded(g, px + SIDEBAR - 15, ty + 5, 6, 6, GREEN);
			if (t == Tab.SETTINGS && (Updater.hasStaged() || Updater.hasUpdate())) {
				rounded(g, px + SIDEBAR - 15, ty + 5, 6, 6, Updater.hasStaged() ? GREEN : YELLOW);
			}
			hits.add(new Hit(px + 6, ty, SIDEBAR - 12, 16, () -> setTab(t)));
			ty += 17;
		}
		// Быстрое переключение режима «Не беспокоить» (глушит звуки и тосты, не выключая бота).
		boolean dndHover = over(mx, my, px + 6, py + ph - 34, SIDEBAR - 12, 14);
		rounded(g, px + 6, py + ph - 34, SIDEBAR - 12, 14, cfg.dnd ? (dndHover ? 0xFF3E3120 : 0xFF2D251A) : (dndHover ? CARD_HOVER : CARD));
		text(g, cfg.dnd ? "● тихо (DND)" : "● звук вкл", px + 11, py + ph - 31, cfg.dnd ? YELLOW : GREY);
		hits.add(new Hit(px + 6, py + ph - 34, SIDEBAR - 12, 14, () -> {
			cfg.dnd = !cfg.dnd;
			Config.save();
			flash(cfg.dnd ? "Режим «Не беспокоить» включён" : "Звук и уведомления включены", cfg.dnd ? YELLOW : GREEN);
		}));
		text(g, !cfg.enabled ? "● выключен" : cfg.auto() ? "● авто" : "● подсказки",
			px + 10, py + ph - 16, !cfg.enabled ? RED : cfg.auto() ? YELLOW : GREEN);

		text(g, tab.title, vx, py + 11, WHITE);
		String verLabel = "v" + Updater.currentVersion();
		text(g, verLabel, px + pw - 28 - fnt.width(verLabel), py + 11, DIM);
		g.fill(px + SIDEBAR + 1, py + HEADER - 1, px + pw - 1, py + HEADER, BORDER);
		g.fill(px + SIDEBAR + 1, py + HEADER - 1, px + SIDEBAR + 60, py + HEADER, accent());
		button(g, "×", px + pw - 22, py + 7, 15, 15, mx, my, false, this::onClose);

		// плавная прокрутка
		float max = Math.max(0, contentHeight - vh);
		if (tab == Tab.CHAT && stickChat || tab == Tab.ASSIST && stickAssist || tab == Tab.EDITOR && stickEditor) target[i] = max;
		target[i] = Math.max(0, Math.min(max, target[i]));
		scroll[i] += (target[i] - scroll[i]) * Math.min(1f, delta * 0.6f);
		if (Math.abs(target[i] - scroll[i]) < 0.6f) scroll[i] = target[i];

		if (tab != Tab.LOG) editEntry = null;
		for (EditBox b : allBoxes()) b.visible = false;
		g.enableScissor(vx, vy, vx + vw + 8, vy + vh);
		int top = vy - Math.round(scroll[i]);
		int mouseY = my >= vy && my < vy + vh ? my : -1000;
		int bottom = switch (tab) {
			case LOG -> drawLog(g, top, mx, mouseY);
			case CHAT -> drawChat(g, top, mx, mouseY);
			case ASSIST -> drawAssist(g, top, mx, mouseY, Assistant.Mode.CHAT);
			case EDITOR -> drawAssist(g, top, mx, mouseY, Assistant.Mode.EDITOR);
			case GAPS -> drawGaps(g, top, mx, mouseY);
			case TEACH -> drawTeach(g, top, mx, mouseY);
			case BASE -> drawBase(g, top, mx, mouseY);
			case AIS -> drawAis(g, top, mx, mouseY);
			case PROMPTS -> drawPrompts(g, top, mx, mouseY);
			case REVIEW -> drawReview(g, top, mx, mouseY);
			case STATS -> drawStats(g, top, mx, mouseY);
			case SETTINGS -> drawSettings(g, top, mx, mouseY);
		};
		contentHeight = bottom - top;
		super.extractRenderState(g, mx, my, delta); // поля ввода, обрезанные областью прокрутки
		drawMasks(g);
		g.disableScissor();
		drawPopup(g, mx, my);

		if (contentHeight > vh) {
			int sx = px + pw - 8;
			int thumb = Math.max(16, vh * vh / contentHeight);
			int off = Math.round((vh - thumb) * Math.min(1f, scroll[i] / Math.max(1, contentHeight - vh)));
			g.fill(sx, vy, sx + 3, vy + vh, CARD);
			g.fill(sx, vy + off, sx + 3, vy + off + thumb, dragging ? accent() : DIM);
		}

		if (!flash.isEmpty() && System.currentTimeMillis() < flashUntil) {
			text(g, fnt.plainSubstrByWidth(flash, vw), vx, py + ph - 12, flashColor);
		}
	}

	// ---- вкладка «Вопросы»

	private int drawLog(GuiGraphicsExtractor g, int y, int mx, int my) {
		Config cfg = Config.get();
		List<ChatListener.Entry> list = ChatListener.LOG;
		if (list.isEmpty()) {
			y = paragraph(g, "Вопросов пока нет. Когда игрок задаст вопрос в чате, он появится здесь вместе с ответом ИИ. "
				+ "Если вопросы не ловятся, откройте вкладку «Чат».", y, GREY);
			if (cfg.providers.stream().noneMatch(p -> p.on && !p.key.isBlank())) y = paragraph(g, "Нет нейросети с ключом: вкладка «Нейросети».", y + 6, RED);
			else if (Knowledge.size() < 80) y = paragraph(g, "База знаний пуста: вкладка «Обучение».", y + 6, YELLOW);
			return y;
		}
		button(g, "Очистить всё", vx + vw - 80, y, 80, 14, mx, my, false, ChatListener::clearLog);
		String[] chips = {"Все", "Уверен на 100%", "Проверить"};
		int[] chipW = {38, 92, 66};
		int cx = vx;
		for (int c = 0; c < 3; c++) {
			int n = c;
			button(g, chips[c], cx, y, chipW[c], 14, mx, my, logFilter == c, () -> {
				logFilter = n;
				confirmSendSure = false;
			});
			cx += chipW[c] + 3;
		}
		y += 20;
		// Поиск по нику, тексту вопроса, ответу, ошибке и модели.
		boolean hasLogQuery = !logSearchText.isBlank();
		int searchW = hasLogQuery ? vw - 20 : vw;
		rounded(g, vx, y, searchW, 18, logSearch.isFocused() ? accent() : BORDER);
		rounded(g, vx + 1, y + 1, searchW - 2, 16, SIDE);
		logSearch.setX(vx + 6);
		logSearch.setY(y + 5);
		logSearch.setWidth(searchW - 12);
		logSearch.visible = y + 18 > vy && y < vy + vh;
		clickable(vx, y, searchW, 18, () -> this.setFocused(logSearch));
		if (hasLogQuery) {
			button(g, "×", vx + vw - 17, y + 1, 16, 16, mx, my, false, () -> logSearch.setValue(""));
		}
		y += 22;
		if (logFilter == 1) {
			int sure = ChatListener.sureReady().size();
			y = paragraph(g, "Ответы, в которых ИИ уверен: взяты из базы или помечены уверенными. Не отправленных: " + sure, y, GREY) + 2;
			if (sure > 0) {
				button(g, confirmSendSure ? "Точно отправить " + Math.min(10, sure) + "?" : "Отправить все уверенные (" + Math.min(10, sure) + ")",
					vx, y, 190, 15, mx, my, confirmSendSure, () -> {
						if (!confirmSendSure) {
							confirmSendSure = true;
							return;
						}
						confirmSendSure = false;
						flash("Отправляю по одному, с паузой: " + ChatListener.sendSure(10), GREEN);
					});
				y += 20;
			}
		}
		String query = logSearchText.trim().toLowerCase(java.util.Locale.ROOT);
		int shown = 0;
		for (int idx = list.size() - 1; idx >= 0; idx--) {
			ChatListener.Entry e = list.get(idx);
			boolean sure = e.status == ChatListener.Status.READY && (e.fast || e.confident);
			boolean problem = e.status == ChatListener.Status.NO_ANSWER || e.status == ChatListener.Status.ERROR
				|| e.status == ChatListener.Status.BLOCKED || (e.status == ChatListener.Status.READY && !sure);
			if (logFilter == 1 && !sure) continue;
			if (logFilter == 2 && !problem) continue;
			if (!query.isEmpty() && !matchesLog(e, query)) continue;
			y = drawEntry(g, e, y, mx, my) + 5;
			shown++;
		}
		if (shown == 0) {
			y = paragraph(g, query.isEmpty() ? "В этом фильтре пока нет вопросов." : "По запросу ничего не найдено.", y, DIM);
		}
		return y;
	}

	private static boolean matchesLog(ChatListener.Entry e, String query) {
		if (e.nick.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
		for (String n : e.nicks) if (n.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
		if (e.question.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
		if (e.answer.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
		if (e.error.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
		return e.model.toLowerCase(java.util.Locale.ROOT).contains(query);
	}

	private record Btn(String label, int w, boolean hi, Runnable action) {}

	private int drawEntry(GuiGraphicsExtractor g, ChatListener.Entry e, int y, int mx, int my) {
		String body;
		int color;
		switch (e.status) {
			case READY, SENT -> {
				body = e.answer;
				color = e.status == ChatListener.Status.SENT ? GREEN : WHITE;
			}
			case ERROR -> {
				body = "ошибка: " + e.error;
				color = RED;
			}
			case BLOCKED -> {
				body = e.status.label + ": " + (e.answer.isEmpty() ? e.error : e.answer);
				color = YELLOW;
			}
			default -> {
				body = e.status.label;
				color = GREY;
			}
		}
		boolean busy = e.status == ChatListener.Status.THINKING || e.status == ChatListener.Status.QUEUED;
		boolean editMode = e == editEntry;
		int inner = vw - 16;
		List<String> question = wrap(e.question, inner, Integer.MAX_VALUE);
		List<String> answer = editMode ? List.of() : wrap(body, inner, Integer.MAX_VALUE);

		List<Btn> btns = new ArrayList<>();
		if (editMode) {
			btns.add(new Btn("Сохранить", 58, true, () -> saveEntry(e, false)));
			btns.add(new Btn("Сохранить и в базу", 104, false, () -> saveEntry(e, true)));
			btns.add(new Btn("Отмена", 44, false, () -> editEntry = null));
		} else {
			if (!e.commands().isEmpty() && e.status != ChatListener.Status.ERROR) {
				btns.add(new Btn("Отправить", 56, true, () -> {
					ChatListener.sendNow(e);
					flash("Отправлено в игру", GREEN);
				}));
				btns.add(new Btn("Копия", 38, false, () -> {
					ChatListener.copy(e);
					flash("Скопировано в буфер обмена", GREEN);
				}));
			}
			if (!busy) btns.add(new Btn("Изменить", 52, false, () -> startEdit(e)));
			if (e.status == ChatListener.Status.READY || e.status == ChatListener.Status.SENT) {
				btns.add(new Btn(e.rating > 0 ? "Верно!" : "Верно", 42, e.rating > 0, () -> {
					if (e.rating == 0) Stats.rated(true);
					e.rating = 1;
				}));
				btns.add(new Btn(e.rating < 0 ? "Неверно!" : "Неверно", 50, e.rating < 0, () -> {
					if (e.rating == 0) Stats.rated(false);
					e.rating = -1;
					startEdit(e);
					flash("Впишите правильный ответ и сохраните его в базу", YELLOW);
				}));
			}
			btns.add(new Btn("Обучить", 48, false, () -> teachFrom(e.question, e.answer)));
			if (!busy) btns.add(new Btn("Обновить", 50, false, () -> ChatListener.regenerate(e)));
		}
		// раскладка кнопок по строкам
		int rows = 1;
		int rx = 0;
		for (Btn b : btns) {
			if (rx > 0 && rx + b.w() > inner) {
				rows++;
				rx = 0;
			}
			rx += b.w() + 3;
		}
		String modelInfo = "";
		if (!e.model.isEmpty()) {
			modelInfo = e.model;
			if (e.latencyMs > 0) {
				modelInfo += " · " + String.format(java.util.Locale.ROOT, "%.1f с", e.latencyMs / 1000.0);
			}
		}
		int extraMeta = modelInfo.isEmpty() ? 0 : 10;
		int h = 6 + 11 + extraMeta + question.size() * 10 + 3 + answer.size() * 10 + 4 + rows * 17 + 5 + (editMode ? 25 : 0);
		rounded(g, vx, y, vw, h, CARD);
		g.fill(vx, y + 4, vx + 2, y + h - 4, color == WHITE ? accent() : color);

		int ly = y + 6;
		String who = e.nicks.size() > 1 ? e.nick + " и ещё " + (e.nicks.size() - 1) : e.nick;
		String mark = e.status == ChatListener.Status.READY || e.status == ChatListener.Status.SENT
			? (e.fast ? "  · из базы" : e.confident ? "  · уверен" : "  · не уверен") : "";
		text(g, fnt.plainSubstrByWidth(who + (e.local ? "  (/m)" : "  (/a)") + (e.count > 1 ? "  x" + e.count : ""), inner - 70),
			vx + 8, ly, accentText());
		if (!mark.isEmpty()) {
			String m = mark.substring(4);
			text(g, m, vx + vw - 10 - fnt.width(m), ly, e.fast ? accentText() : e.confident ? GREEN : YELLOW);
		}
		ly += 11;
		if (!modelInfo.isEmpty()) {
			text(g, fnt.plainSubstrByWidth(modelInfo, inner), vx + 8, ly, DIM);
			ly += 10;
		}
		for (String line : question) {
			text(g, line, vx + 8, ly, GREY);
			ly += 10;
		}
		ly += 3;
		for (String line : answer) {
			text(g, line, vx + 8, ly, color);
			ly += 10;
		}
		if (editMode) {
			entryEditY = ly;
			rounded(g, vx + 8, ly, inner, 18, entryEdit.isFocused() ? accent() : BORDER);
			rounded(g, vx + 9, ly + 1, inner - 2, 16, SIDE);
			entryEdit.setX(vx + 14);
			entryEdit.setY(ly + 5);
			entryEdit.setWidth(inner - 12);
			entryEdit.visible = ly + 18 > vy && ly < vy + vh;
			clickable(vx + 8, ly, inner, 18, () -> this.setFocused(entryEdit));
			ly += 25;
		}
		ly += 4;

		int bx = vx + 8;
		for (Btn b : btns) {
			if (bx > vx + 8 && bx + b.w() > vx + 8 + inner) {
				bx = vx + 8;
				ly += 17;
			}
			button(g, b.label(), bx, ly, b.w(), 14, mx, my, b.hi(), b.action());
			bx += b.w() + 3;
		}
		return y + h;
	}

	private int entryEditY;

	private void startEdit(ChatListener.Entry e) {
		editEntry = e;
		entryEdit.setValue(e.answer);
	}

	private void saveEntry(ChatListener.Entry e, boolean toBase) {
		String text = entryEdit.getValue().trim();
		if (!ChatListener.setAnswer(e, text)) {
			flash("Пустой ответ или некорректный ник", RED);
			return;
		}
		if (toBase) {
			try {
				if (Knowledge.set(e.question, e.answer)) Stats.learned();
				flash("Сохранено и записано в базу", GREEN);
			} catch (IOException ex) {
				flash("Ответ сохранён, но база не записалась", RED);
			}
		} else {
			flash("Ответ изменён: нажмите «Отправить»", GREEN);
		}
		editEntry = null;
	}

	// ---- вкладка «Чат»

	private int drawChat(GuiGraphicsExtractor g, int y, int mx, int my) {
		button(g, onlyQuestions ? "Только вопросы" : "Все строки", vx, y, 96, 14, mx, my, onlyQuestions,
			() -> onlyQuestions = !onlyQuestions);
		button(g, "Вниз", vx + 100, y, 40, 14, mx, my, stickChat, () -> stickChat = true);
		button(g, "Очистить", vx + vw - 62, y, 62, 14, mx, my, false, ChatListener.RAW::clear);
		y += 20;
		if (ChatListener.RAW.isEmpty()) return paragraph(g, "Пока пусто - напишите что-нибудь в чат.", y, GREY);

		Iterator<ChatListener.RawLine> it = ChatListener.RAW.descendingIterator(); // старые сверху
		while (it.hasNext()) {
			ChatListener.RawLine r = it.next();
			if (onlyQuestions && !r.question()) continue;
			List<String> lines = wrapCache.computeIfAbsent(r.text(), t -> wrap(t, vw - 14, Integer.MAX_VALUE));
			int h = lines.size() * 10 + 4;
			boolean hover = over(mx, my, vx, y, vw, h);
			if (hover) rounded(g, vx, y, vw, h, CARD_HOVER);
			g.fill(vx + 2, y + 2, vx + 4, y + h - 2, r.nick() == null ? DIM : r.question() ? GREEN : YELLOW);
			int ly = y + 3;
			for (String line : lines) {
				text(g, line, vx + 9, ly, r.nick() == null ? GREY : WHITE);
				ly += 10;
			}
			clickable(vx, y, vw, h, () -> teachFrom(r.message(), teachAText));
			rightClickable(vx, y, vw, h, () -> popup = new Menu((int) clickX, (int) clickY, r));
			y += h + 1;
		}
		return y;
	}

	private void rightClickable(int x, int y, int w, int h, Runnable action) {
		int top = Math.max(y, vy);
		int bottom = Math.min(y + h, vy + vh);
		if (bottom > top) rhits.add(new Hit(x, top, w, bottom - top, action));
	}

	/** Контекстное меню строки чата (правая кнопка мыши). */
	private void drawPopup(GuiGraphicsExtractor g, int mx, int my) {
		if (popup == null || tab != Tab.CHAT) return;
		ChatListener.RawLine r = popup.line();
		String[] labels = {"Добавить ответ", "Это вопрос: ответить", "Это не вопрос, пропускать такие", "Игнорировать ник", "Копировать текст"};
		Runnable[] actions = {
			() -> teachFrom(r.message(), ""),
			() -> {
				ChatListener.manualQuestion(r);
				flash("Отправлено ИИ, смотрите вкладку «Вопросы»", GREEN);
			},
			() -> {
				ChatListener.ignorePhrase(r.message());
				flash("Похожие сообщения будут пропускаться", GREEN);
			},
			() -> {
				if (r.nick() != null && !Config.get().ignore_nicks.contains(r.nick())) Config.get().ignore_nicks.add(r.nick());
				ignore.setValue(String.join(", ", Config.get().ignore_nicks));
				flash("Ник в игноре: " + r.nick(), GREEN);
			},
			() -> {
				Minecraft.getInstance().keyboardHandler.setClipboard(r.message());
				flash("Скопировано", GREEN);
			}};
		int n = r.nick() == null ? labels.length - 2 : labels.length; // у служебных строк нет ника
		int w = 176;
		int h = n * 14 + 6;
		int x = Math.min(popup.x(), this.width - w - 4);
		int y = Math.min(popup.y(), this.height - h - 4);
		g.nextStratum();
		rounded(g, x - 1, y - 1, w + 2, h + 2, BORDER);
		rounded(g, x, y, w, h, SIDE);
		for (int i = 0; i < n; i++) {
			int idx = i == 3 && r.nick() == null ? 4 : i;
			int iy = y + 3 + i * 14;
			boolean hover = over(mx, my, x, iy, w, 14);
			if (hover) rounded(g, x + 2, iy, w - 4, 14, selected());
			text(g, labels[idx], x + 8, iy + 3, hover ? accentText() : WHITE);
			Runnable action = actions[idx];
			hits.add(new Hit(x, iy, w, 14, () -> {
				popup = null;
				action.run();
			}));
		}
	}

	private void teachFrom(String question, String answer) {
		editingQuestion = null;
		teachQ.setValue(question);
		teachA.setValue(answer);
		setTab(Tab.TEACH);
		flash("Исправьте ответ и нажмите «Добавить в базу»", YELLOW);
	}

	/** Мод не уверен, на какой вопрос вы ответили: выберите из похожих. */
	private int drawChoice(GuiGraphicsExtractor g, Learner.Proposal p, int y, int mx, int my) {
		List<String> head = new ArrayList<>(wrap(p.source(), vw - 16, Integer.MAX_VALUE));
		head.addAll(wrap("Ваш ответ: " + p.answer(), vw - 16, Integer.MAX_VALUE));
		int h = head.size() * 10 + p.options().size() * 17 + 26;
		rounded(g, vx, y, vw, h, CARD);
		g.fill(vx, y + 4, vx + 2, y + h - 4, YELLOW);
		int ly = y + 6;
		for (String line : head) {
			text(g, line, vx + 8, ly, WHITE);
			ly += 10;
		}
		for (String option : p.options()) {
			button(g, fnt.plainSubstrByWidth(option, vw - 24), vx + 8, ly + 3, vw - 16, 14, mx, my, false, () -> {
				try {
					if (Knowledge.set(option, p.answer())) Stats.learned();
					Learner.PENDING.remove(p);
					flash("Записано для: " + option, GREEN);
				} catch (java.io.IOException e) {
					flash("Ошибка: " + e.getMessage(), RED);
				}
			});
			ly += 17;
		}
		button(g, "Другой вопрос", vx + 8, ly + 3, 90, 14, mx, my, false, () -> {
			teachFrom("", p.answer());
			Learner.PENDING.remove(p);
		});
		button(g, "Отклонить", vx + 102, ly + 3, 66, 14, mx, my, false, () -> Learner.PENDING.remove(p));
		return y + h + 4;
	}

	// ---- вкладка «ИИ-чат»

	private int drawAssist(GuiGraphicsExtractor g, int y, int mx, int my, Assistant.Mode mode) {
		boolean editor = mode == Assistant.Mode.EDITOR;
		if (editor) {
			button(g, "Отменить правку базы", vx, y, 130, 14, mx, my, false, () -> {
				try {
					flash(Knowledge.undo() ? "Последняя правка отменена" : "Отменять нечего", GREEN);
				} catch (java.io.IOException e) {
					flash("Ошибка: " + e.getMessage(), RED);
				}
			});
		}
		button(g, "Очистить чат", vx + vw - 82, y, 82, 14, mx, my, false, Assistant.history(mode)::clear);
		y += 20;
		if (Assistant.history(mode).isEmpty()) {
			y = paragraph(g, editor
				? "Редактор меняет базу и правила. Например: «добавь, что жетоны тратятся на шахтёров» или «ответ про питомцев: слота три». Правки сразу записываются, их можно отменить."
				: "Просто общайтесь: спросите что-нибудь про сервер, попросите совет. База здесь не меняется.", y, GREY) + 4;
		}
		for (Assistant.Message m : Assistant.history(mode)) {
			List<String> lines = new ArrayList<>();
			for (String part : m.text().split("\n")) lines.addAll(wrap(part, vw - 16, Integer.MAX_VALUE));
			int h = lines.size() * 10 + 8;
			rounded(g, vx, y, vw, h, m.mine() ? selected() : CARD);
			int ly = y + 5;
			for (String line : lines) {
				text(g, line, vx + 8, ly, m.mine() ? accentText() : WHITE);
				ly += 10;
			}
			y += h + 4;
		}
		if (Assistant.thinking(mode)) y = paragraph(g, "думаю...", y, GREY);
		y = field(g, "Сообщение", editor ? askEdit : ask, y);
		button(g, "Отправить", vx + vw - 70, y - 4, 70, 14, mx, my, true, () -> sendToAssistant(mode));
		return y + 12;
	}

	private void sendToAssistant(Assistant.Mode mode) {
		boolean editor = mode == Assistant.Mode.EDITOR;
		String text = editor ? askEditText : askText;
		if (Assistant.thinking(mode) || text.isBlank()) return;
		Assistant.send(mode, text.trim());
		(editor ? askEdit : ask).setValue("");
		if (editor) stickEditor = true;
		else stickAssist = true;
	}

	// ---- вкладка «Пробелы»

	/** Выгрузка вопросов для DeepSeek и импорт готовых ответов. */
	private int gapTools(GuiGraphicsExtractor g, int y, int mx, int my) {
		int third = (vw - 8) / 3;
		button(g, "Без ответа", vx, y, third, 15, mx, my, true, () -> exportQuestions(false));
		button(g, "Вся база + вопросы", vx + third + 4, y, third, 15, mx, my, false, () -> exportQuestions(true));
		button(g, "Очистить", vx + 2 * (third + 4), y, third, 15, mx, my, false, () -> {
			Gaps.clear();
			flash("Список пробелов очищен", GREEN);
		});
		y += 19;
		int half = (vw - 4) / 2;
		button(g, "Импорт из буфера", vx, y, half, 15, mx, my, false, () -> importAnswers(true));
		button(g, "Импорт из import.txt", vx + half + 4, y, half, 15, mx, my, false, () -> importAnswers(false));
		y += 19;
		button(g, "Выбрать ответы из буфера (окно сравнения)", vx, y, vw, 15, mx, my, true, () -> {
			int n = QuestionsIO.reviewClipboard("Импорт " + Review.nextImportNumber());
			setTab(Tab.REVIEW);
			flash(n == 0 ? "Нечего сравнивать: нет пар или всё уже так же в базе" : "Открыто окно выбора: вопросов " + n, n == 0 ? YELLOW : GREEN);
		});
		return y + 21;
	}

	private void exportQuestions(boolean full) {
		try {
			int n = QuestionsIO.export(full);
			if (n == 0) {
				flash("Подходящих вопросов нет", YELLOW);
				return;
			}
			QuestionsIO.open(QuestionsIO.exportFile());
			flash("Вопросов в файле: " + n + ". Внизу промпт для DeepSeek.", GREEN);
		} catch (IOException e) {
			flash("Ошибка: " + e.getMessage(), RED);
		}
	}

	private void importAnswers(boolean clipboard) {
		try {
			int n = clipboard ? QuestionsIO.importFromClipboard() : QuestionsIO.importFromFile();
			if (n < 0) flash("Нет файла import.txt в config/aihelper", YELLOW);
			else if (n == 0) flash("Не нашёл пар «В: / О:» с ответом", YELLOW);
			else flash("Добавлено в базу: " + n + ". «Отменить правку» вернёт всё.", GREEN);
		} catch (Exception e) {
			flash("Ошибка: " + e.getMessage(), RED);
		}
	}

	private int drawGaps(GuiGraphicsExtractor g, int y, int mx, int my) {
		List<Gaps.Gap> list = Gaps.top();
		if (list.isEmpty()) {
			y = gapTools(g, y, mx, my);
			return paragraph(g, "Пока всё закрыто: на все вопросы в базе были ответы. Сюда попадают вопросы без ответа, чаще всего "
				+ "задаваемые сверху.", y, GREY);
		}
		y = gapTools(g, y, mx, my);
		y = paragraph(g, "Эти вопросы игроки задавали, а ответа в базе нет. Чем выше, тем чаще.", y, GREY) + 3;
		for (Gaps.Gap gap : list.subList(0, Math.min(40, list.size()))) {
			List<String> lines = wrap(gap.question, vw - 70, Integer.MAX_VALUE);
			int h = lines.size() * 10 + 28;
			rounded(g, vx, y, vw, h, CARD);
			rounded(g, vx + vw - 44, y + 6, 38, 16, selected());
			String n = "x" + gap.count;
			text(g, n, vx + vw - 25 - fnt.width(n) / 2, y + 10, accentText());
			int ly = y + 6;
			for (String line : lines) {
				text(g, line, vx + 8, ly, WHITE);
				ly += 10;
			}
			button(g, "Ответить", vx + 8, ly + 4, 58, 14, mx, my, true, () -> teachFrom(gap.question, ""));
			button(g, "Убрать", vx + 70, ly + 4, 48, 14, mx, my, false, () -> Gaps.remove(gap.question));
			y += h + 4;
		}
		return y;
	}

	// ---- вкладка «Обучение»

	private int drawTeach(GuiGraphicsExtractor g, int y, int mx, int my) {
		y = field(g, "Вопрос игрока", teachQ, y);
		y = field(g, "Правильный ответ", teachA, y);
		int half = (vw - 4) / 2;
		button(g, "Добавить в базу", vx, y, half, 16, mx, my, true, this::addToBase);
		button(g, "Очистить поля", vx + half + 4, y, half, 16, mx, my, false, () -> {
			editingQuestion = null;
			teachQ.setValue("");
			teachA.setValue("");
		});
		y += 20;
		button(g, "Открыть файл базы", vx, y, half, 16, mx, my, false, () -> {
			Knowledge.openInEditor();
			flash("Файл knowledge.txt открывается в блокноте", GREEN);
		});
		button(g, "Перезагрузить базу", vx + half + 4, y, half, 16, mx, my, false, () -> {
			Knowledge.load();
			flash("База перезагружена", GREEN);
		});
		y += 24;
		y = paragraph(g, "В базе: " + Knowledge.entries() + " пар В/О, " + Knowledge.size() + " символов (лимит "
			+ Config.get().knowledge_max_chars + ")", y, GREY);
		y += 6;
		if (!Learner.PENDING.isEmpty()) y = paragraph(g, "Ждут вашего решения: " + Learner.PENDING.size(), y, YELLOW) + 2;
		if (Learner.PENDING.size() > 1) {
			button(g, "Отклонить все (" + Learner.PENDING.size() + ")", vx, y, 130, 14, mx, my, false, () -> {
				Learner.PENDING.clear();
				flash("Все предложения отклонены", GREEN);
			});
			y += 18;
		}
		for (Learner.Proposal p : new ArrayList<>(Learner.PENDING)) {
			if (!p.options().isEmpty()) {
				y = drawChoice(g, p, y, mx, my);
				continue;
			}
			boolean noQuestion = p.question().isEmpty();
			List<String> lines = new ArrayList<>(wrap(noQuestion ? "Вопрос не найден" : "В: " + p.question(), vw - 16, Integer.MAX_VALUE));
			lines.addAll(wrap("О: " + p.answer(), vw - 16, Integer.MAX_VALUE));
			lines.addAll(wrap(p.source(), vw - 16, Integer.MAX_VALUE));
			int h = lines.size() * 10 + 28;
			rounded(g, vx, y, vw, h, CARD);
			int ly = y + 6;
			for (String line : lines) {
				text(g, line, vx + 8, ly, WHITE);
				ly += 10;
			}
			int bx = vx + 8;
			if (!noQuestion) {
				button(g, "Добавить", bx, ly + 3, 60, 14, mx, my, true, () -> {
					try {
						if (Knowledge.set(p.question(), p.answer())) Stats.learned();
						Learner.PENDING.remove(p);
						flash("Добавлено в базу", GREEN);
					} catch (java.io.IOException e) {
						flash("Ошибка: " + e.getMessage(), RED);
					}
				});
				bx += 64;
			}
			button(g, noQuestion ? "Указать вопрос" : "Изменить", bx, ly + 3, 90, 14, mx, my, noQuestion, () -> {
				teachFrom(p.question(), p.answer());
				Learner.PENDING.remove(p);
				flash(noQuestion ? "Впишите вопрос или кликните строку во вкладке «Чат»" : "Поправьте и добавьте", GREEN);
			});
			button(g, "Отклонить", bx + 94, ly + 3, 66, 14, mx, my, false, () -> Learner.PENDING.remove(p));
			y += h + 4;
		}
		return y;
	}

	private void addToBase() {
		String q = teachQText.trim();
		String a = teachAText.trim();
		if (q.isEmpty() || a.isEmpty()) {
			flash("Заполните и вопрос, и ответ", RED);
			return;
		}
		try {
			if (editingQuestion != null && !editingQuestion.equals(q)) Knowledge.delete(editingQuestion);
			if (Knowledge.set(q, a)) Stats.learned();
			editingQuestion = null;
			teachQ.setValue("");
			teachA.setValue("");
			flash("Добавлено в базу знаний", GREEN);
		} catch (IOException ex) {
			flash("Не удалось записать файл базы", RED);
		}
	}

	// ---- вкладка «База»

	private int baseView;
	private List<BaseCheck.Issue> issues;

	private int drawBase(GuiGraphicsExtractor g, int y, int mx, int my) {
		String[] views = {"Записи", "Проверка", "Вики"};
		int w = (vw - 8) / 3;
		for (int i = 0; i < 3; i++) {
			int n = i;
			button(g, views[i], vx + i * (w + 4), y, w, 15, mx, my, baseView == i, () -> baseView = n);
		}
		y += 21;
		if (baseView == 1) return drawCheck(g, y, mx, my);
		if (baseView == 2) return drawWiki(g, y, mx, my);
		return drawRecords(g, y, mx, my);
	}

	private int drawCheck(GuiGraphicsExtractor g, int y, int mx, int my) {
		button(g, "Проверить базу", vx, y, 110, 15, mx, my, true, () -> issues = BaseCheck.run());
		y += 21;
		if (issues == null) {
			return paragraph(g, "Ищет повторы вопросов, противоречащие ответы и ответы длиннее лимита " + Config.get().max_answer_chars + " символов.", y, GREY);
		}
		if (issues.isEmpty()) return paragraph(g, "Проблем не найдено.", y, GREEN);
		y = paragraph(g, "Найдено: " + issues.size(), y, YELLOW) + 2;
		for (BaseCheck.Issue issue : new ArrayList<>(issues)) {
			List<String> q = wrap(issue.q(), vw - 16, Integer.MAX_VALUE);
			List<String> d = wrap(issue.describe(), vw - 16, Integer.MAX_VALUE);
			int h = (q.size() + d.size()) * 10 + 30;
			rounded(g, vx, y, vw, h, CARD);
			int ly = y + 6;
			for (String line : q) {
				text(g, line, vx + 8, ly, accentText());
				ly += 10;
			}
			for (String line : d) {
				text(g, line, vx + 8, ly, GREY);
				ly += 10;
			}
			int bx = vx + 8;
			button(g, "Править", bx, ly + 4, 52, 14, mx, my, false, () -> {
				teachFrom(issue.q(), issue.a());
				editingQuestion = issue.q();
			});
			bx += 56;
			if (issue.type() == BaseCheck.Type.TOO_LONG) {
				button(g, "Сократить ИИ", bx, ly + 4, 76, 14, mx, my, true, () -> {
					BaseCheck.shorten(issue.q(), issue.a());
					flash("Сокращаю, результат придёт в «Обучение»", GREEN);
				});
			} else if (issue.type() == BaseCheck.Type.DUPLICATE) {
				button(g, "Оставить второй", bx, ly + 4, 86, 14, mx, my, true, () -> {
					try {
						Knowledge.set(issue.q(), issue.otherA());
						issues = BaseCheck.run();
						flash("Остался один вариант", GREEN);
					} catch (IOException e) {
						flash("Ошибка: " + e.getMessage(), RED);
					}
				});
			} else {
				button(g, "Править второй", bx, ly + 4, 84, 14, mx, my, false, () -> {
					teachFrom(issue.otherQ(), issue.otherA());
					editingQuestion = issue.otherQ();
				});
			}
			y += h + 4;
		}
		return y;
	}

	private int drawWiki(GuiGraphicsExtractor g, int y, int mx, int my) {
		Config cfg = Config.get();
		y = paragraph(g, "Работа идёт по вашим вопросам, а не по страницам наугад. Всё попадает в «Обучение» на подтверждение.", y, GREY) + 3;
		int half = (vw - 4) / 2;
		if (Wiki.running) {
			button(g, "Остановить", vx, y, vw, 15, mx, my, false, Wiki::cancel);
		} else {
			button(g, "Ответы на вопросы без ответа", vx, y, half, 15, mx, my, true, () -> {
				Config.save();
				Wiki.start(Wiki.Mode.GAPS);
			});
			button(g, "Проверить 60 записей базы", vx + half + 4, y, half, 15, mx, my, false, () -> {
				Config.save();
				Wiki.start(Wiki.Mode.BASE);
			});
		}
		y += 21;
		y = paragraph(g, "Состояние: " + Wiki.status, y, Wiki.running ? YELLOW : GREY) + 4;
		y = paragraph(g, "Слева мод ищет в вики ответы на вопросы игроков, которых нет в базе. Справа сверяет записи базы с вики, "
			+ "следующий запуск продолжит с того же места (сейчас с записи " + cfg.wiki_cursor + ").", y, DIM) + 4;
		return paragraph(g, "Страниц в списке: " + cfg.wiki_urls.size() + ". Список меняется в config.json (wiki_urls).", y, DIM);
	}

	private int drawRecords(GuiGraphicsExtractor g, int y, int mx, int my) {
		y = field(g, "Поиск", search, y);
		List<String[]> all = Knowledge.pairs();
		String needle = searchText.trim().toLowerCase(java.util.Locale.ROOT).replace('ё', 'е');
		List<String[]> found = all.stream().filter(p -> needle.isEmpty()
			|| (p[0] + " " + p[1]).toLowerCase(java.util.Locale.ROOT).replace('ё', 'е').contains(needle)).toList();
		text(g, "Найдено " + found.size() + " из " + all.size(), vx, y + 3, GREY);
		button(g, "Отменить правку", vx + vw - 100, y, 100, 14, mx, my, false, () -> {
			try {
				flash(Knowledge.undo() ? "Последняя правка отменена" : "Отменять нечего", GREEN);
			} catch (IOException e) {
				flash("Ошибка: " + e.getMessage(), RED);
			}
		});
		y += 20;
		for (String[] p : found.subList(0, Math.min(40, found.size()))) {
			List<String> q = wrap(p[0], vw - 16, Integer.MAX_VALUE);
			List<String> a = wrap(p[1], vw - 16, Integer.MAX_VALUE);
			int h = (q.size() + a.size()) * 10 + 30;
			rounded(g, vx, y, vw, h, over(mx, my, vx, y, vw, h) ? CARD_HOVER : CARD);
			int ly = y + 6;
			for (String line : q) {
				text(g, line, vx + 8, ly, accentText());
				ly += 10;
			}
			for (String line : a) {
				text(g, line, vx + 8, ly, WHITE);
				ly += 10;
			}
			button(g, "Изменить", vx + 8, ly + 4, 60, 14, mx, my, false, () -> {
				teachFrom(p[0], p[1]);
				editingQuestion = p[0];
			});
			boolean sure = p[0].equals(confirmPair);
			button(g, sure ? "Точно удалить?" : "Удалить", vx + 72, ly + 4, sure ? 92 : 56, 14, mx, my, sure, () -> {
				if (!sure) {
					confirmPair = p[0];
					return;
				}
				try {
					Knowledge.delete(p[0]);
					flash("Удалено", GREEN);
				} catch (IOException e) {
					flash("Ошибка: " + e.getMessage(), RED);
				}
				confirmPair = null;
			});
			y += h + 4;
		}
		if (found.size() > 40) y = paragraph(g, "Показаны первые 40. Уточните поиск.", y, DIM);
		return y;
	}

	// ---- вкладка «Нейросети»

	private static final String[][] PRESETS = {
		{"Z.AI", "https://api.z.ai/api/paas/v4", "glm-4.7-flash", ""},
		{"Groq", "https://api.groq.com/openai/v1", "openai/gpt-oss-120b", "low"},
		{"Cloudflare", "https://api.cloudflare.com/client/v4/accounts/ID_АККАУНТА/ai/v1", "@cf/mistralai/mistral-small-3.1-24b-instruct", ""},
		{"NVIDIA", "https://integrate.api.nvidia.com/v1", "", ""},
		{"OpenRouter", "https://openrouter.ai/api/v1", "openrouter/free", ""},
		{"Свой", "", "", ""}};

	private int drawAis(GuiGraphicsExtractor g, int y, int mx, int my) {
		Config cfg = Config.get();
		y = paragraph(g, "Добавить:", y, GREY);
		int third = (vw - 8) / 3;
		for (int i = 0; i < PRESETS.length; i++) {
			String[] pr = PRESETS[i];
			button(g, "+ " + pr[0], vx + (i % 3) * (third + 4), y + (i / 3) * 18, third, 15, mx, my, false, () -> {
				Config.Provider p = new Config.Provider(pr[0], "", pr[1], pr[2], pr[3]);
				cfg.providers.add(p);
				edit(p);
				flash("Добавлено. Вставьте ключ и нажмите «Проверить».", GREEN);
			});
		}
		y += 42;
		if (cfg.providers.isEmpty()) return paragraph(g, "Пока нет ни одной нейросети.", y, YELLOW);

		for (int i = 0; i < cfg.providers.size(); i++) {
			Config.Provider p = cfg.providers.get(i);
			int index = i;
			long cooldownSec = AiClient.cooldownRemainingSec(p.id);
			String result = testResults.getOrDefault(p.id, "");
			List<String> lines = result.isEmpty() ? List.of() : wrap(result, vw - 16, Integer.MAX_VALUE);
			int cooldownH = cooldownSec > 0 ? 11 : 0;
			int h = 46 + cooldownH + lines.size() * 10;
			rounded(g, vx, y, vw, h, p == editing ? selected() : CARD);
			g.fill(vx, y + 4, vx + 2, y + h - 4, !p.on ? DIM : cooldownSec > 0 ? YELLOW : p.key.isBlank() ? YELLOW : GREEN);
			text(g, fnt.plainSubstrByWidth((i + 1) + ". " + p.name, vw - 56), vx + 8, y + 6, p.on ? WHITE : GREY);
			text(g, fnt.plainSubstrByWidth((p.key.isBlank() ? "нет ключа" : p.model) + "  ·  " + roleName(p.role), vw - 56), vx + 8, y + 17, GREY);
			switchAt(g, "ai" + p.id, p.on, vx + vw - 30, y + 8);
			clickable(vx + vw - 34, y + 4, 30, 18, () -> p.on = !p.on);
			int ly = y + 29;
			if (cooldownSec > 0) {
				text(g, "Пауза после HTTP 429: ещё " + cooldownSec + " с", vx + 8, ly, YELLOW);
				ly += 11;
			}
			for (String line : lines) {
				text(g, line, vx + 8, ly, result.startsWith("Работает") ? GREEN : result.startsWith("Проверяю") ? GREY : RED);
				ly += 10;
			}
			int by = y + h - 17;
			button(g, p == editing ? "Свернуть" : "Настроить", vx + 8, by, 62, 14, mx, my, p == editing,
				() -> edit(p == editing ? null : p));
			button(g, "Проверить", vx + 73, by, 62, 14, mx, my, false, () -> test(p));
			button(g, "▲", vx + 138, by, 14, 14, mx, my, false, () -> move(index, -1));
			button(g, "▼", vx + 155, by, 14, 14, mx, my, false, () -> move(index, 1));
			boolean sure = p == confirmDelete;
			button(g, sure ? "Точно?" : "Удалить", vx + 172, by, 50, 14, mx, my, sure, () -> {
				if (!sure) {
					confirmDelete = p;
					return;
				}
				if (editing == p) edit(null);
				cfg.providers.remove(p);
				confirmDelete = null;
			});
			y += h + 4;
			if (p == editing) {
				y = field(g, "Название", aiName, y);
				y = field(g, "API-ключ", aiKey, y);
				y = field(g, "Адрес API", aiBase, y);
				y = field(g, "Модель", aiModel, y);
				y = field(g, "reasoning_effort (если не уверены - пусто)", aiEffort, y);
				button(g, "Роль: " + roleName(p.role) + " (нажмите, чтобы сменить)", vx, y - 4, vw, 15, mx, my, p.role != 0,
					() -> p.role = (p.role + 1) % 3);
				y += 18;
			}
		}
		return paragraph(g, "Ключи лежат в config/aihelper/config.json - никому не показывайте.", y + 4, DIM);
	}

	private static String roleName(int role) {
		return role == 1 ? "только фильтр" : role == 2 ? "ответы и фильтр" : "ответы";
	}

	private void move(int index, int delta) {
		List<Config.Provider> list = Config.get().providers;
		int to = index + delta;
		if (to >= 0 && to < list.size()) java.util.Collections.swap(list, index, to);
	}

	private void test(Config.Provider p) {
		if (p.key.isBlank() || !p.on) {
			testResults.put(p.id, !p.on ? "Сначала включите эту нейросеть" : "Сначала вставьте ключ");
			return;
		}
		Config.save();
		testResults.put(p.id, "Проверяю...");
		long start = System.currentTimeMillis();
		AiClient.test(p.id, "Отвечай одним коротким словом.", "Скажи: работает")
			.whenComplete((raw, err) -> Minecraft.getInstance().execute(() -> {
				Throwable t = err != null && err.getCause() != null ? err.getCause() : err;
				testResults.put(p.id, err != null ? "Ошибка: " + t.getMessage()
					: "Работает, ответ за " + (System.currentTimeMillis() - start) / 1000.0 + " с");
			}));
	}

	// ---- вкладка «Сравнение»: выбор ответов

	private int drawReview(GuiGraphicsExtractor g, int y, int mx, int my) {
		Config cfg = Config.get();
		y = paragraph(g, "Выберите, какой ответ оставить. Варианты приходят из базы, из импортов (DeepSeek, GPT и другие) и от ИИ. "
			+ "Ничего не пишется в базу, пока вы не нажмёте «Применить».", y, GREY) + 3;
		y = field(g, "Название источника для следующего импорта (например DeepSeek или GPT)", reviewSource, y);
		int half = (vw - 4) / 2;
		button(g, "+ Из буфера", vx, y - 4, half, 15, mx, my, true, () -> addFromReview(true));
		button(g, "+ Из import.txt", vx + half + 4, y - 4, half, 15, mx, my, false, () -> addFromReview(false));
		y += 18;
		int third = (vw - 8) / 3;
		button(g, "Вся база (" + Knowledge.entries() + ")", vx, y - 4, third, 15, mx, my, false, () -> {
			int n = Review.loadBase();
			flash(n == 0 ? "Вся база уже в окне" : "Загружено вопросов: " + n, n == 0 ? YELLOW : GREEN);
		});
		button(g, "Ответы ИИ из чата", vx + third + 4, y - 4, third, 15, mx, my, false, () -> {
			int n = Review.addAiAnswers();
			flash(n == 0 ? "Новых ответов ИИ нет" : "Добавлено ответов ИИ: " + n, n == 0 ? YELLOW : GREEN);
		});
		button(g, "Предложения (" + Learner.PENDING.size() + ")", vx + 2 * (third + 4), y - 4, third, 15, mx, my, false, () -> {
			int n = Review.addProposals();
			flash(n == 0 ? "Предложений с вопросом нет" : "Перенесено из «Обучения»: " + n, n == 0 ? YELLOW : GREEN);
		});
		y += 18;
		int selected = Review.selectedCount();
		button(g, "Применить выбранные (" + selected + ")", vx, y, half, 15, mx, my, selected > 0, () -> {
			try {
				int n = Review.apply();
				flash(n == 0 ? "В базе уже так же" : "Записано в базу: " + n + ". «Отменить правку» вернёт всё.", n == 0 ? YELLOW : GREEN);
			} catch (IOException e) {
				flash("Ошибка: " + e.getMessage(), RED);
			}
		});
		button(g, confirmClearReview ? "Точно очистить?" : "Очистить окно", vx + half + 4, y, half, 15, mx, my, confirmClearReview, () -> {
			if (confirmClearReview) {
				Review.clear();
				reviewEditing = null;
			}
			confirmClearReview = !confirmClearReview;
		});
		y += 21;
		String[] chips = {"Все", "Есть выбор", "Новые вопросы"};
		int[] chipW = {38, 74, 88};
		int cx = vx;
		for (int c = 0; c < 3; c++) {
			int n = c;
			button(g, chips[c], cx, y, chipW[c], 14, mx, my, reviewFilter == c, () -> {
				reviewFilter = n;
				reviewLimit = 30;
			});
			cx += chipW[c] + 3;
		}
		y += 20;
		y = field(g, "Поиск", reviewSearch, y);
		if (Review.ITEMS.isEmpty()) {
			return paragraph(g, "Окно пустое. «Вся база» кладёт сюда все текущие ответы, чтобы к любому вопросу можно было добавить варианты. "
				+ "Или нажмите «+ Из буфера» с ответами нейросети в формате «В: / О:». Один вопрос можно прислать несколько раз с разными "
				+ "«О:», все ответы станут вариантами.", y, YELLOW);
		}
		String needle = Knowledge.normalize(reviewSearchText);
		List<Review.Item> shown = new ArrayList<>();
		for (Review.Item item : Review.ITEMS) {
			boolean hasBase = item.variants.get(0).base();
			if (reviewFilter == 1 && item.variants.size() < 2) continue;
			if (reviewFilter == 2 && hasBase) continue;
			if (!needle.isEmpty()) {
				StringBuilder all = new StringBuilder(item.question);
				for (Review.Variant v : item.variants) all.append(' ').append(v.text());
				if (!Knowledge.normalize(all.toString()).contains(needle)) continue;
			}
			shown.add(item);
		}
		y = paragraph(g, "Показано " + Math.min(reviewLimit, shown.size()) + " из " + shown.size() + " (всего в окне " + Review.ITEMS.size() + ")", y, GREY) + 2;
		for (Review.Item item : shown.subList(0, Math.min(reviewLimit, shown.size()))) {
			y = drawReviewItem(g, item, y, mx, my, cfg.max_answer_chars) + 5;
		}
		if (shown.size() > reviewLimit) {
			button(g, "Показать ещё 30", vx, y, 110, 15, mx, my, false, () -> reviewLimit += 30);
			y += 20;
		}
		return y;
	}

	private int drawReviewItem(GuiGraphicsExtractor g, Review.Item item, int y, int mx, int my, int max) {
		int inner = vw - 16;
		List<String> qLines = wrap(item.question, inner, Integer.MAX_VALUE);
		List<List<String>> lines = new ArrayList<>();
		int h = 8 + qLines.size() * 10 + 4;
		for (Review.Variant v : item.variants) {
			List<String> l = wrap(v.text(), inner - 18, Integer.MAX_VALUE);
			lines.add(l);
			h += 12 + l.size() * 10 + 6;
		}
		boolean editing = item == reviewEditing;
		h += 20 + (editing ? 25 : 0);
		rounded(g, vx, y, vw, h, CARD);
		int ly = y + 6;
		for (String line : qLines) {
			text(g, line, vx + 8, ly, accentText());
			ly += 10;
		}
		ly += 4;
		for (int k = 0; k < item.variants.size(); k++) {
			Review.Variant v = item.variants.get(k);
			List<String> l = lines.get(k);
			int rowH = 12 + l.size() * 10 + 4;
			boolean on = item.selected == k;
			boolean hover = over(mx, my, vx + 4, ly, vw - 8, rowH);
			rounded(g, vx + 4, ly, vw - 8, rowH, on ? selected() : hover ? CARD_HOVER : SIDE);
			rounded(g, vx + 9, ly + 4, 8, 8, on ? accent() : BORDER);
			if (on) rounded(g, vx + 11, ly + 6, 4, 4, 0xFFFFFFFF);
			String len = v.text().length() + " симв.";
			text(g, fnt.plainSubstrByWidth(v.source(), inner - 70), vx + 22, ly + 4, v.base() ? GREY : accentText());
			text(g, len, vx + vw - 12 - fnt.width(len), ly + 4, v.text().length() > max ? RED : DIM);
			int ty = ly + 14;
			for (String line : l) {
				text(g, line, vx + 22, ty, WHITE);
				ty += 10;
			}
			int idx = k;
			clickable(vx + 4, ly, vw - 8, rowH, () -> item.selected = idx);
			ly += rowH + 2;
		}
		if (editing) {
			rounded(g, vx + 8, ly, inner, 18, reviewEdit.isFocused() ? accent() : BORDER);
			rounded(g, vx + 9, ly + 1, inner - 2, 16, SIDE);
			reviewEdit.setX(vx + 14);
			reviewEdit.setY(ly + 5);
			reviewEdit.setWidth(inner - 12);
			reviewEdit.visible = ly + 18 > vy && ly < vy + vh;
			clickable(vx + 8, ly, inner, 18, () -> this.setFocused(reviewEdit));
			ly += 25;
		}
		int bx = vx + 8;
		if (editing) {
			button(g, "Сохранить вариант", bx, ly + 2, 88, 14, mx, my, true, () -> {
				Review.addCustom(item, reviewEdit.getValue());
				reviewEditing = null;
			});
			button(g, "Отмена", bx + 92, ly + 2, 48, 14, mx, my, false, () -> reviewEditing = null);
		} else {
			button(g, "Изменить", bx, ly + 2, 50, 14, mx, my, false, () -> {
				reviewEditing = item;
				Review.Variant c = item.chosen() != null ? item.chosen() : item.variants.get(0);
				reviewEdit.setValue(c.text());
			});
			bx += 54;
			if (item.generating) {
				text(g, "ИИ пишет...", bx, ly + 5, GREY);
			} else {
				button(g, "Короче", bx, ly + 2, 40, 14, mx, my, false, () -> generateVariant(item, "short"));
				button(g, "Подробнее", bx + 43, ly + 2, 56, 14, mx, my, false, () -> generateVariant(item, "long"));
				button(g, "Иначе", bx + 102, ly + 2, 38, 14, mx, my, false, () -> generateVariant(item, "other"));
				bx += 144;
			}
			boolean skip = item.selected < 0;
			button(g, skip ? "Пропущено" : "Пропустить", bx, ly + 2, 62, 14, mx, my, skip, () -> item.selected = skip ? 0 : -1);
		}
		return y + h;
	}

	private void generateVariant(Review.Item item, String style) {
		Review.generate(item, style, msg -> flash(msg, msg.startsWith("Ошибка") ? RED : GREEN));
	}

	private void addFromReview(boolean clipboard) {
		String name = reviewSource.getValue().isBlank() ? "Импорт " + Review.nextImportNumber() : reviewSource.getValue().trim();
		try {
			int n = clipboard ? QuestionsIO.reviewClipboard(name) : QuestionsIO.reviewFile(name);
			if (n < 0) flash("Нет файла import.txt в config/aihelper", YELLOW);
			else if (n == 0) flash("Новых вариантов нет: нет пар «В: / О:» или в базе уже так же", YELLOW);
			else {
				flash("Добавлено вопросов: " + n + " (источник «" + name + "»)", GREEN);
				reviewSource.setValue("");
			}
		} catch (Exception e) {
			flash("Ошибка: " + e.getMessage(), RED);
		}
	}

	// ---- вкладка «Промпты»

	private int drawPrompts(GuiGraphicsExtractor g, int y, int mx, int my) {
		Config cfg = Config.get();
		y = paragraph(g, "Инструкции для ИИ. Работает выбранный набор, остальные лежат про запас. В тексте {max} заменяется лимитом символов; "
			+ "метку уверенности [+]/[?] мод добавляет сам.", y, GREY) + 3;
		button(g, "+ Новый набор", vx, y, 100, 15, mx, my, true, () -> {
			Config.Prompt np = new Config.Prompt("Новый набор", cfg.activePrompt().text);
			cfg.prompts.add(np);
			editPrompt(np);
		});
		y += 21;
		for (Config.Prompt pr : new ArrayList<>(cfg.prompts)) {
			boolean active = pr.id.equals(cfg.active_prompt);
			rounded(g, vx, y, vw, 34, pr == editingPrompt ? selected() : CARD);
			g.fill(vx, y + 4, vx + 2, y + 30, active ? GREEN : DIM);
			text(g, fnt.plainSubstrByWidth(pr.name.isBlank() ? "(без названия)" : pr.name, vw - 20), vx + 8, y + 5, active ? WHITE : GREY);
			int bx = vx + 8;
			if (!active) {
				button(g, "Выбрать", bx, y + 17, 54, 14, mx, my, true, () -> cfg.active_prompt = pr.id);
				bx += 58;
			} else {
				text(g, "работает", bx, y + 20, GREEN);
				bx += 58;
			}
			button(g, pr == editingPrompt ? "Свернуть" : "Править", bx, y + 17, 56, 14, mx, my, pr == editingPrompt,
				() -> editPrompt(pr == editingPrompt ? null : pr));
			bx += 60;
			button(g, "Копия", bx, y + 17, 40, 14, mx, my, false, () -> {
				Config.Prompt copy = new Config.Prompt(pr.name + " (копия)", pr.text);
				cfg.prompts.add(cfg.prompts.indexOf(pr) + 1, copy);
			});
			bx += 44;
			if (cfg.prompts.size() > 1) {
				boolean sure = pr == confirmDeletePrompt;
				button(g, sure ? "Точно?" : "Удалить", bx, y + 17, 50, 14, mx, my, sure, () -> {
					if (!sure) {
						confirmDeletePrompt = pr;
						return;
					}
					if (editingPrompt == pr) editPrompt(null);
					cfg.prompts.remove(pr);
					if (!cfg.prompts.contains(cfg.activePrompt())) cfg.active_prompt = cfg.prompts.get(0).id;
					confirmDeletePrompt = null;
				});
			}
			y += 38;
		}
		if (editingPrompt != null) {
			y = field(g, "Название", promptName, y);
			y = field(g, "Текст инструкции (вставьте через Ctrl+V)", promptText, y);
			int half = (vw - 4) / 2;
			button(g, "Вставить из буфера", vx, y - 4, half, 15, mx, my, true, () -> {
				promptText.setValue(Minecraft.getInstance().keyboardHandler.getClipboard());
				flash("Вставлено из буфера обмена", GREEN);
			});
			button(g, "Очистить текст", vx + half + 4, y - 4, half, 15, mx, my, false, () -> promptText.setValue(""));
			y += 20;
			y = paragraph(g, "Так ИИ видит инструкцию (" + editingPrompt.text.length() + " симв.):", y, DIM) + 2;
			rounded(g, vx, y, vw, 4, CARD);
			for (String line : wrap(editingPrompt.text, vw - 12, Integer.MAX_VALUE)) {
				text(g, line, vx + 6, y + 4, WHITE);
				y += 10;
			}
			y += 12;
		}
		y += 6;
		g.fill(vx, y, vx + vw, y + 1, BORDER);
		y += 8;
		text(g, "Фильтр сообщений (отдельная нейросеть)", vx, y, accentText());
		y += 14;
		y = toggle(g, "Фильтр включён", cfg.filter_enabled, y, mx, my, () -> cfg.filter_enabled = !cfg.filter_enabled);
		boolean dedicatedFilter = cfg.providers.stream().anyMatch(p -> p.on && !p.key.isBlank() && p.role != 0);
		boolean fallbackFilter = !dedicatedFilter && AiClient.hasFilter();
		y = paragraph(g, dedicatedFilter
			? "Назначена отдельная нейросеть для фильтра: перед ответом она отсеивает болтовню и рекламу."
			: fallbackFilter
				? "Отдельная модель фильтра не назначена — используется доступная модель для ответов."
				: "Нет включённой нейросети с ключом: добавьте её на вкладке «Нейросети», пока фильтр не работает.",
			y, (dedicatedFilter || fallbackFilter) ? GREY : YELLOW) + 3;
		y = field(g, "Инструкция фильтра", filterBox, y);
		button(g, "Сбросить инструкцию", vx, y - 4, 130, 15, mx, my, false, () -> filterBox.setValue(Filter.DEFAULT_PROMPT));
		y += 18;
		for (String line : wrap(cfg.filter_prompt, vw - 12, Integer.MAX_VALUE)) {
			text(g, line, vx + 6, y, GREY);
			y += 10;
		}
		return y + 8;
	}

	// ---- вкладка «Статистика»

	private int drawStats(GuiGraphicsExtractor g, int y, int mx, int my) {
		Stats.Data d = Stats.get();
		String[] names = {"Вопросов", "Ответов", "Отправлено", "Без ответа", "Ошибок", "Выучено"};
		long[] values = {d.questions, d.answered, d.sent, d.noAnswer, d.errors, d.learned};
		int[] colors = {accentText(), GREEN, GREEN, YELLOW, RED, accentText()};
		int third = (vw - 8) / 3;
		for (int i = 0; i < 6; i++) {
			int x = vx + (i % 3) * (third + 4);
			int cy = y + (i / 3) * 34;
			rounded(g, x, cy, third, 30, CARD);
			text(g, Long.toString(values[i]), x + 7, cy + 6, colors[i]);
			text(g, fnt.plainSubstrByWidth(names[i], third - 10), x + 7, cy + 18, GREY);
		}
		y += 72;
		int halfStat = (vw - 4) / 2;
		rounded(g, vx, y, halfStat, 30, CARD);
		text(g, Long.toString(d.filtered), vx + 7, y + 6, accentText());
		text(g, "Отсеял фильтр", vx + 7, y + 18, GREY);
		rounded(g, vx + halfStat + 4, y, halfStat, 30, CARD);
		String ratedGood = Long.toString(d.ratedGood);
		text(g, ratedGood, vx + halfStat + 11, y + 6, GREEN);
		text(g, " / ", vx + halfStat + 11 + fnt.width(ratedGood), y + 6, DIM);
		text(g, Long.toString(d.ratedBad), vx + halfStat + 11 + fnt.width(ratedGood + " / "), y + 6, RED);
		text(g, "Оценки: верно / неверно", vx + halfStat + 11, y + 18, GREY);
		y += 36;
		var ais = Stats.ais();
		if (!ais.isEmpty()) y = paragraph(g, "Нейросети:", y, GREY) + 2;
		long most = ais.values().stream().mapToLong(a -> a.ok + a.fail).max().orElse(1);
		for (var e : ais.entrySet()) {
			Stats.Ai a = e.getValue();
			rounded(g, vx, y, vw, 38, CARD);
			text(g, fnt.plainSubstrByWidth(e.getKey(), vw - 16), vx + 8, y + 5, WHITE);
			String info = "успешно " + a.ok + ", ошибок " + a.fail
				+ (a.ok > 0 ? ", в среднем " + Math.round(a.totalMs / (double) a.ok / 100.0) / 10.0 + " с" : "");
			text(g, fnt.plainSubstrByWidth(info, vw - 16), vx + 8, y + 17, GREY);
			long total = Math.max(1, a.ok + a.fail);
			int bar = (int) ((vw - 16) * total / Math.max(1, most));
			int good = (int) (bar * a.ok / total);
			g.fill(vx + 8, y + 30, vx + 8 + good, y + 33, GREEN);
			g.fill(vx + 8 + good, y + 30, vx + 8 + bar, y + 33, RED);
			y += 42;
		}
		y = paragraph(g, "Вопросов по часам суток:", y, GREY) + 2;
		long maxHour = 1;
		for (long hv : d.hours) maxHour = Math.max(maxHour, hv);
		int bw = Math.max(2, (vw - 4) / 24);
		rounded(g, vx, y, vw, 54, CARD);
		for (int hr = 0; hr < 24; hr++) {
			int bh = (int) (34 * d.hours[hr] / maxHour);
			int bx = vx + 4 + hr * bw;
			g.fill(bx, y + 40 - bh, bx + bw - 1, y + 40, d.hours[hr] == maxHour ? accent() : DIM);
			if (hr % 6 == 0) text(g, Integer.toString(hr), bx, y + 43, GREY);
		}
		y += 60;
		var top = Stats.topQuestions(8);
		if (!top.isEmpty()) y = paragraph(g, "Чаще всего спрашивали:", y, GREY) + 2;
		for (var e : top) {
			List<String> lines = wrap(e.getKey(), vw - 50, Integer.MAX_VALUE);
			int th = lines.size() * 10 + 8;
			rounded(g, vx, y, vw, th, CARD);
			text(g, "x" + e.getValue(), vx + 6, y + 4, accentText());
			int ly = y + 4;
			for (String line : lines) {
				text(g, line, vx + 40, ly, WHITE);
				ly += 10;
			}
			y += th + 3;
		}
		y += 4;
		button(g, confirmReset ? "Точно сбросить?" : "Сбросить статистику", vx, y + 2, 120, 14, mx, my, confirmReset, () -> {
			if (confirmReset) Stats.reset();
			confirmReset = !confirmReset;
		});
		return y + 20;
	}

	// ---- вкладка «Настройки»

	private int drawSettings(GuiGraphicsExtractor g, int y, int mx, int my) {
		Config cfg = Config.get();
		String[] sections = {"Общие", "Ответы", "Увед.", "Вид", "TG", "Защита"};
		int w = (vw - 20) / 6;
		for (int i = 0; i < 6; i++) {
			int n = i;
			button(g, sections[i], vx + i * (w + 4), y, w, 15, mx, my, section == i, () -> section = n);
		}
		y += 21;
		switch (section) {
			case 0 -> {
				y = toggle(g, "Бот включён", cfg.enabled, y, mx, my, () -> cfg.enabled = !cfg.enabled);
				y = toggle(g, "Скрывать меню на демке (Windows)", cfg.hide_on_capture, y, mx, my, () -> {
					cfg.hide_on_capture = !cfg.hide_on_capture;
					if (cfg.hide_on_capture) {
						Toasts.clear();
						flash("Скрытие на демке включено (отдельное окно поверх игры)", GREEN);
					} else {
						flash("Скрытие на демке выключено (обычное меню в игре)", GREY);
					}
					Config.save();
				});
				if (cfg.hide_on_capture) {
					y = paragraph(g, "Статус скрытия: " + WinCapture.lastStatus()
						+ ". Отдельное окно скрывается при захвате экрана без чёрного квадрата вместо игры (Windows 10 2004+ / 11, оконный или безрамочный режим).", y, DIM) + 2;
					if (StealthOverlay.canTryOverlay()) {
						button(g, "Открыть скрытое окно", vx, y, 138, 15, mx, my, true, () -> StealthOverlay.openOverlay(Minecraft.getInstance()));
						y += 19;
					}
				}
				rounded(g, vx, y, vw, 20, CARD);
				text(g, "Кнопка возврата", vx + 8, y + 6, WHITE);
				String rKey = bindingRestore ? "нажмите..." : Keys.restoreKeyLabel();
				button(g, "Сброс", vx + vw - 44, y + 3, 40, 14, mx, my, false, () -> {
					cfg.restore_key = -1;
					bindingRestore = false;
					Config.save();
					flash("Кнопка возврата: PageUp + PageDown", GREEN);
				});
				button(g, rKey, vx + vw - 156, y + 3, 108, 14, mx, my, bindingRestore, () -> {
					binding = false;
					bindingRestore = true;
				});
				y += 23;
				button(g, "Вырубить мод и очистить чат", vx, y, vw, 17, mx, my, true, PanicMode::activate);
				y += 20;
				y = paragraph(g, "Выключает мод, закрывает меню, скрывает кнопку ✦ AI, отключает "
					+ Keys.open.getTranslatedKeyMessage().getString()
					+ " и удаляет прошлые [AI]-сообщения из чата. Вернуть всё обратно: "
					+ Keys.restoreKeyLabel() + ".", y, DIM) + 2;
				y = toggle(g, "Сообщения мода в чате", cfg.chat_messages, y, mx, my, () -> {
					cfg.chat_messages = !cfg.chat_messages;
					Config.save();
				});
				y = toggle(g, "Отвечать только на вопросы", cfg.only_questions, y, mx, my,
					() -> cfg.only_questions = !cfg.only_questions);
				y = toggle(g, "Учиться на моих ответах", cfg.learn_own, y, mx, my, () -> cfg.learn_own = !cfg.learn_own);
				y = toggle(g, "Следить за ответами игроков", cfg.learn_players, y, mx, my,
					() -> cfg.learn_players = !cfg.learn_players);
				y = field(g, "Не отвечать никам (через запятую)", ignore, y);
				rounded(g, vx, y, vw, 20, CARD);
				text(g, "Пропускаемых фраз: " + cfg.ignored_phrases.size(), vx + 8, y + 6, WHITE);
				button(g, "Очистить", vx + vw - 70, y + 3, 66, 14, mx, my, false, () -> {
					cfg.ignored_phrases.clear();
					Config.save();
				});
				y += 23;
				int half = (vw - 4) / 2;
				button(g, "Создать копию", vx, y, half, 16, mx, my, false, () -> {
					try {
						flash("Копия: " + Backup.create().getFileName(), GREEN);
					} catch (IOException e) {
						flash("Ошибка: " + e.getMessage(), RED);
					}
				});
				button(g, "Восстановить", vx + half + 4, y, half, 16, mx, my, false, () -> {
					try {
						String name = Backup.restoreLatest();
						flash(name == null ? "Копий пока нет" : "Восстановлено из " + name + ", ключи сохранены", name == null ? YELLOW : GREEN);
					} catch (Exception e) {
						flash("Ошибка: " + e.getMessage(), RED);
					}
				});
				y += 20;
				y = paragraph(g, "Копия: база, статистика и настройки без ключей. Папка config/aihelper/backups.", y, DIM);
				y += 8;
				g.fill(vx, y, vx + vw, y + 1, BORDER);
				y += 8;
				text(g, "Обновления (GitHub Releases) · v" + Updater.currentVersion(), vx, y, accentText());
				y += 14;
				y = toggle(g, "Проверять обновления при запуске", cfg.update_check, y, mx, my, () -> {
					cfg.update_check = !cfg.update_check;
					Config.save();
				});
				int uhalf = (vw - 4) / 2;
				button(g, "Только уведомлять", vx, y, uhalf, 16, mx, my, !cfg.autoUpdate(), () -> {
					cfg.update_mode = "notify";
					Config.save();
					flash("Режим обновлений: только уведомлять", GREEN);
				});
				button(g, "Автообновление", vx + uhalf + 4, y, uhalf, 16, mx, my, cfg.autoUpdate(), () -> {
					cfg.update_mode = "auto";
					Config.save();
					flash("Автообновление: JAR проверяется по SHA-256 и ставится при перезапуске", YELLOW);
					if (Updater.hasUpdate() && !Updater.hasStaged() && !Updater.busy()) {
						Updater.downloadStaged();
					}
				});
				y += 20;
				int statusColor = switch (Updater.state()) {
					case STAGED, UP_TO_DATE -> GREEN;
					case UPDATE_AVAILABLE, DOWNLOADING -> YELLOW;
					case ERROR -> RED;
					default -> GREY;
				};
				y = paragraph(g, "Статус: " + Updater.status(), y, statusColor) + 3;
				button(g, Updater.busy() ? "Проверяю..." : "Проверить сейчас", vx, y, uhalf, 16, mx, my, false, () -> {
					if (!Updater.busy()) Updater.checkNow(cfg.autoUpdate());
				});
				if (Updater.hasStaged()) {
					button(g, "Отменить подготовку", vx + uhalf + 4, y, uhalf, 16, mx, my, false, () -> {
						Updater.cancelStaged();
						flash("Подготовка обновления отменена", YELLOW);
					});
				} else if (Updater.hasUpdate() && !Updater.busy()) {
					button(g, "Подготовить обновление", vx + uhalf + 4, y, uhalf, 16, mx, my, true, Updater::downloadStaged);
				}
				y += 20;
				if (!Updater.latestUrl().isEmpty()) {
					button(g, "Открыть релиз", vx, y, uhalf, 15, mx, my, true, () -> {
						if (!Updater.openReleasePage()) flash("Не удалось открыть браузер — ссылка скопирована", YELLOW);
						Updater.copyReleaseUrl();
					});
					button(g, "Копировать ссылку", vx + uhalf + 4, y, uhalf, 15, mx, my, false, () -> {
						if (Updater.copyReleaseUrl()) flash("Ссылка на релиз скопирована", GREEN);
					});
					y += 19;
				}
				if (!Updater.latestNotes().isEmpty() && (Updater.hasUpdate() || Updater.hasStaged())) {
					String notesLabel = showReleaseNotes
						? "Скрыть «Что нового» ▲"
						: "Что нового в v" + Updater.latestVersion() + " ▼";
					button(g, notesLabel, vx, y, vw, 15, mx, my, false, () -> showReleaseNotes = !showReleaseNotes);
					y += 19;
					if (showReleaseNotes) {
						List<String> noteLines = new ArrayList<>();
						for (String nl : Updater.latestNotes().split("\n")) {
							if (nl.isEmpty()) noteLines.add("");
							else noteLines.addAll(wrap(nl, vw - 14, Integer.MAX_VALUE));
						}
						int boxH = noteLines.size() * 10 + 10;
						rounded(g, vx, y, vw, boxH, CARD);
						int ny = y + 5;
						for (String line : noteLines) {
							if (!line.isEmpty()) text(g, line, vx + 7, ny, GREY);
							ny += 10;
						}
						y += boxH + 4;
					}
				}
				y = paragraph(g, "Скачанный JAR никогда не запускается автоматически: после проверки SHA-256 замена выполняется безопасно после закрытия Minecraft (с резервной копией в config/aihelper/updates/rollback). На GitHub не отправляются ключи, конфиг и чат.", y, DIM);
			}
			case 1 -> {
				y = toggle(g, "Авто-отправка без проверки", cfg.auto(), y, mx, my, () -> {
					cfg.mode = cfg.auto() ? "suggest" : "auto";
					if (cfg.auto()) flash("Авто: ответы уходят без вашей проверки!", YELLOW);
				});
				y = toggle(g, "Размышления (умнее, но дольше)", cfg.thinking, y, mx, my, () -> cfg.thinking = !cfg.thinking);
				y = toggle(g, "Авто только когда ИИ уверен", cfg.auto_only_confident, y, mx, my, () -> cfg.auto_only_confident = !cfg.auto_only_confident);
				y = toggle(g, "Быстрый ответ из базы без ИИ", cfg.fast_answer, y, mx, my, () -> cfg.fast_answer = !cfg.fast_answer);
				y = stepper(g, "Совпадение для быстрого", cfg.fast_threshold + "%", y, mx, my,
					d -> cfg.fast_threshold = Math.max(60, Math.min(100, cfg.fast_threshold + d * 5)));
				y = toggle(g, "Игнорировать рекламу", cfg.ignore_ads, y, mx, my, () -> cfg.ignore_ads = !cfg.ignore_ads);
				y = toggle(g, "Защита от «админ сказал»", cfg.suspicious_guard, y, mx, my, () -> cfg.suspicious_guard = !cfg.suspicious_guard);
				y = stepper(g, "Длина ответа", cfg.max_answer_chars + " симв.", y, mx, my,
					d -> cfg.max_answer_chars = Math.max(40, Math.min(240, cfg.max_answer_chars + d * 20)));
				y = stepper(g, "Записей базы на вопрос", "" + cfg.prompt_records, y, mx, my,
					d -> cfg.prompt_records = Math.max(5, Math.min(100, cfg.prompt_records + d * 5)));
				y = stepper(g, "Вопросов в запросе", cfg.batch_size == 0 ? "авто" : "" + cfg.batch_size, y, mx, my,
					d -> cfg.batch_size = Math.max(0, Math.min(3, cfg.batch_size + d)));
				y = stepper(g, "Ждать ответа", cfg.timeout_sec + " с", y, mx, my,
					d -> cfg.timeout_sec = Math.max(10, Math.min(300, cfg.timeout_sec + d * 10)));
				y = stepper(g, "Пауза на игрока", cfg.cooldown_per_player_sec + " с", y, mx, my,
					d -> cfg.cooldown_per_player_sec = Math.max(0, Math.min(600, cfg.cooldown_per_player_sec + d * 5)));
				y = stepper(g, "Авто-ответов в минуту", "" + cfg.auto_max_per_minute, y, mx, my,
					d -> cfg.auto_max_per_minute = Math.max(1, Math.min(20, cfg.auto_max_per_minute + d)));
				y = field(g, "Команда для глобального чата", cmdA, y);
				y = field(g, "Команда для локального чата", cmdM, y);
			}
			case 2 -> {
				y = toggle(g, "Режим «Не беспокоить» (DND)", cfg.dnd, y, mx, my, () -> {
					cfg.dnd = !cfg.dnd;
					Config.save();
				});
				y = toggle(g, "Уведомления", cfg.notifications, y, mx, my, () -> cfg.notifications = !cfg.notifications);
				y = toggle(g, "Новый вопрос", cfg.notify_questions, y, mx, my, () -> cfg.notify_questions = !cfg.notify_questions);
				y = toggle(g, "Нет ответа и очередь", cfg.notify_problems, y, mx, my, () -> cfg.notify_problems = !cfg.notify_problems);
				y = toggle(g, "Ошибки API", cfg.notify_errors, y, mx, my, () -> cfg.notify_errors = !cfg.notify_errors);
				y = toggle(g, "Обучение", cfg.notify_learning, y, mx, my, () -> cfg.notify_learning = !cfg.notify_learning);
				y = toggle(g, "Звук", cfg.sound, y, mx, my, () -> cfg.sound = !cfg.sound);
				y = toggle(g, "Звук на новый вопрос", cfg.sound_questions, y, mx, my, () -> cfg.sound_questions = !cfg.sound_questions);
				y = toggle(g, "Звук на готовый ответ", cfg.sound_ready, y, mx, my, () -> cfg.sound_ready = !cfg.sound_ready);
				y = toggle(g, "Звук на проблемы и ошибки", cfg.sound_problems, y, mx, my, () -> cfg.sound_problems = !cfg.sound_problems);
				y = stepper(g, "Стиль звука", Sounds.STYLE_NAMES[Math.floorMod(cfg.sound_style, Sounds.STYLE_NAMES.length)], y, mx, my,
					d -> cfg.sound_style = Math.floorMod(cfg.sound_style + d, Sounds.STYLE_NAMES.length));
				y = stepper(g, "Громкость", cfg.sound_volume + "%", y, mx, my,
					d -> cfg.sound_volume = Math.max(0, Math.min(150, cfg.sound_volume + d * 10)));
				int qW = (vw - 9) / 4;
				button(g, "Вопрос", vx, y, qW, 14, mx, my, false, () -> Sounds.playPreview(Sounds.Kind.QUESTION));
				button(g, "Готов", vx + qW + 3, y, qW, 14, mx, my, false, () -> Sounds.playPreview(Sounds.Kind.READY));
				button(g, "Проблема", vx + 2 * (qW + 3), y, qW, 14, mx, my, false, () -> Sounds.playPreview(Sounds.Kind.PROBLEM));
				button(g, "Ошибка", vx + 3 * (qW + 3), y, qW, 14, mx, my, false, () -> Sounds.playPreview(Sounds.Kind.ERROR));
				y += 18;
				String[] corners = {"справа сверху", "слева сверху", "справа снизу", "слева снизу"};
				y = stepper(g, "Где показывать", corners[Math.floorMod(cfg.toast_corner, 4)], y, mx, my,
					d -> cfg.toast_corner = Math.floorMod(cfg.toast_corner + d, 4));
				button(g, "Показать пример", vx, y, 100, 14, mx, my, false,
					() -> Toasts.add(Toasts.Kind.LEARNING, "Пример", "Так выглядит уведомление.", accentText()));
				y += 18;
			}
			case 4 -> {
				y = toggle(g, "Telegram-бот включён", cfg.tg_enabled, y, mx, my, () -> cfg.tg_enabled = !cfg.tg_enabled);
				y = field(g, "Токен бота", tgToken, y);
				y = field(g, "Ваш ID в Telegram", tgChat, y);
				y = toggle(g, "Вопросы с кнопками", cfg.tg_questions, y, mx, my, () -> cfg.tg_questions = !cfg.tg_questions);
				y = toggle(g, "Проблемы и ошибки", cfg.tg_problems, y, mx, my, () -> cfg.tg_problems = !cfg.tg_problems);
				y = toggle(g, "Предложения в базу", cfg.tg_learning, y, mx, my, () -> cfg.tg_learning = !cfg.tg_learning);
				y = stepper(g, "Отчёт в Telegram", cfg.tg_digest_hour < 0 ? "выкл" : cfg.tg_digest_hour + ":00", y, mx, my,
					d -> cfg.tg_digest_hour = Math.max(-1, Math.min(23, cfg.tg_digest_hour + d)));
				button(g, "Проверить Telegram", vx, y, 120, 16, mx, my, true, () -> {
					Config.save();
					tgResult = "Проверяю...";
					Tg.test().thenAccept(r -> Minecraft.getInstance().execute(() -> tgResult = r));
				});
				y += 20;
				y = paragraph(g, "Состояние: " + Tg.status + (tgResult.isEmpty() ? "" : ". " + tgResult), y, GREY) + 3;
				y = paragraph(g, "Панель управления в Telegram: команда /menu. 1) Напишите @BotFather команду /newbot и скопируйте токен. 2) Вставьте токен, включите бота. "
					+ "3) Напишите своему боту /start: он пришлёт ваш ID, впишите его выше. Пока ID пуст, бот ничего не выполняет.", y, DIM);
			}
			case 5 -> y = drawAuthSettings(g, y, mx, my);
			default -> {
				y = stepper(g, "Цвет", THEME_NAMES[Math.floorMod(cfg.accent, THEMES.length)], y, mx, my,
					d -> cfg.accent = Math.floorMod(cfg.accent + d, THEMES.length));
				rounded(g, vx, y, vw, 20, CARD);
				text(g, "Клавиша меню", vx + 8, y + 6, WHITE);
				String key = binding ? "нажмите..." : Keys.open.getTranslatedKeyMessage().getString();
				button(g, key, vx + vw - 92, y + 3, 88, 14, mx, my, binding, () -> binding = true);
				y += 23;
			}
		}
		return y;
	}

	private List<EditBox> allBoxes() {
		return List.of(
			logSearch, authUrlBox, authPassBox, authAdminBox, authNewPassBox,
			reviewSource, reviewEdit, reviewSearch, promptName, promptText, filterBox,
			askEdit, entryEdit, tgToken, tgChat, teachQ, teachA, ask, search,
			aiName, aiKey, aiBase, aiModel, aiEffort, cmdA, cmdM, ignore
		);
	}

	private void submitUnlock() {
		String pwText = authPassBox.getValue();
		if (AuthManager.busy()) return;
		AuthManager.unlock(pwText, msg -> {
			if (AuthManager.isUnlocked()) {
				authPassBox.setValue("");
				flash(msg, GREEN);
			} else {
				flash(msg, RED);
			}
		});
	}

	private void drawMasks(GuiGraphicsExtractor g) {
		if (showAuthSecrets || maskedBoxes.isEmpty()) return;
		g.nextStratum();
		boolean blink = (System.currentTimeMillis() / 500L) % 2L == 0L;
		for (MaskRect m : maskedBoxes) {
			if (m.value().isEmpty()) continue;
			g.fill(m.x(), m.y() - 1, m.x() + m.w(), m.y() + 10, SIDE);
			String stars = "*".repeat(Math.min(44, m.value().length()));
			String shown = fnt.plainSubstrByWidth(stars, Math.max(8, m.w() - 6));
			text(g, shown, m.x(), m.y(), WHITE);
			if (m.focused() && blink) {
				int cx = m.x() + fnt.width(shown);
				g.fill(cx, m.y(), cx + 1, m.y() + 8, WHITE);
			}
		}
	}

	private int secretField(GuiGraphicsExtractor g, String label, EditBox b, int x, int w, int y, int mx, int my, boolean clipped) {
		text(g, label, x, y, GREY);
		String eye = showAuthSecrets ? "Скрыть" : "Показать";
		int ew = Math.max(46, fnt.width(eye) + 8);
		button(g, eye, x + w - ew, y - 2, ew, 11, mx, my, showAuthSecrets, () -> showAuthSecrets = !showAuthSecrets);
		y += 11;
		rounded(g, x, y, w, 18, b.isFocused() ? accent() : BORDER);
		rounded(g, x + 1, y + 1, w - 2, 16, SIDE);
		b.setX(x + 6);
		b.setY(y + 5);
		b.setWidth(w - 12);
		boolean vis = !clipped || (y + 18 > vy && y < vy + vh);
		b.visible = vis;
		if (vis) maskedBoxes.add(new MaskRect(x + 6, y + 5, w - 12, b.getValue(), b.isFocused()));
		hits.add(new Hit(x, y, w, 18, () -> this.setFocused(b)));
		return y + 23;
	}

	private void drawLockScreen(GuiGraphicsExtractor g, int mx, int my) {
		// Шапка окна блокировки.
		text(g, "✦ AI Helper · v" + Updater.currentVersion(), px + 14, py + 11, accentText());
		g.fill(px + 1, py + HEADER - 1, px + pw - 1, py + HEADER, BORDER);
		g.fill(px + 1, py + HEADER - 1, px + 110, py + HEADER, YELLOW);
		button(g, "×", px + pw - 22, py + 7, 15, 15, mx, my, false, this::onClose);

		int cw = Math.min(310, pw - 40);
		int x = px + (pw - cw) / 2;
		int y = py + HEADER + 14;

		// Иконка замка.
		int iconX = px + pw / 2 - 6;
		g.fill(iconX + 2, y, iconX + 10, y + 2, YELLOW);
		g.fill(iconX + 2, y + 2, iconX + 4, y + 6, YELLOW);
		g.fill(iconX + 8, y + 2, iconX + 10, y + 6, YELLOW);
		rounded(g, iconX, y + 6, 12, 9, YELLOW);
		g.fill(iconX + 5, y + 9, iconX + 7, y + 12, PANEL);
		y += 20;

		String title = "Требуется пароль устройства";
		text(g, title, px + (pw - fnt.width(title)) / 2, y, WHITE);
		y += 13;

		int stColor = AuthManager.busy() ? GREY : "banned".equals(AuthManager.lastReason()) ? RED : YELLOW;
		for (String line : wrap(AuthManager.status(), cw, 2)) {
			text(g, line, px + (pw - fnt.width(line)) / 2, y, stColor);
			y += 10;
		}
		y += 6;

		if (!showLockOwner) {
			y = secretField(g, "Общий пароль", authPassBox, x, cw, y, mx, my, false);
			int half = (cw - 6) / 2;
			button(g, AuthManager.busy() ? "Проверяю..." : "Разблокировать", x, y, half, 17, mx, my, true, this::submitUnlock);
			button(g, "Проверить снова", x + half + 6, y, half, 17, mx, my, false, () -> AuthManager.checkNow(msg -> flash(msg, AuthManager.isUnlocked() ? GREEN : YELLOW)));
			y += 23;
		} else {
			y = secretField(g, "Ключ владельца", authAdminBox, x, cw, y, mx, my, false);
			button(g, AuthManager.busy() ? "Проверяю..." : "Войти как владелец", x, y, cw, 16, mx, my, true, () ->
				AuthManager.verifyOwner(authAdminBox.getValue(), msg -> flash(msg, AuthManager.isOwnerVerified() ? GREEN : RED)));
			y += 21;
			if (AuthManager.isOwnerVerified()) {
				y = secretField(g, "Новый общий пароль для всех устройств", authNewPassBox, x, cw, y, mx, my, false);
				button(g, "Задать общий пароль", x, y, cw, 16, mx, my, true, () ->
					AuthManager.changePassword(authNewPassBox.getValue(), authRevokeAllOnChange, msg -> {
						flash(msg, GREEN);
						authNewPassBox.setValue("");
					}));
				y += 21;
			}
		}

		// Карточка ID этого ПК.
		rounded(g, x, y, cw, 22, CARD);
		text(g, "ID: " + AuthManager.shortHwid(), x + 7, y + 7, GREY);
		button(g, "Копировать ID", x + cw - 96, y + 4, 92, 14, mx, my, false, () -> {
			Minecraft.getInstance().keyboardHandler.setClipboard(AuthManager.hwid());
			flash("ID устройства скопирован в буфер", GREEN);
		});
		y += 28;

		int small = (cw - 6) / 2;
		button(g, showLockOwner ? "← К вводу пароля" : "Я владелец (задать пароль)", x, y, cw - small / 2, 14, mx, my, showLockOwner, () -> showLockOwner = !showLockOwner);
		button(g, "Обновить", x + cw - small / 2 + 4, y, small / 2 - 4, 14, mx, my, false, () -> AuthManager.checkNow(null));
	}

	private int drawAuthSettings(GuiGraphicsExtractor g, int y, int mx, int my) {
		AuthManager.State st = AuthManager.state();
		int stCol = switch (st) {
			case UNLOCKED -> GREEN;
			case OFFLINE_GRACE -> YELLOW;
			case LOCKED -> RED;
			default -> GREY;
		};
		String stName = switch (st) {
			case UNLOCKED -> "Подтверждено";
			case OFFLINE_GRACE -> "Льготный офлайн (до 24 ч)";
			case LOCKED -> "Заблокировано";
			case CHECKING -> "Проверка...";
			case NOT_CONFIGURED -> "Не настроено";
		};
		rounded(g, vx, y, vw, 28, CARD);
		g.fill(vx, y + 4, vx + 2, y + 24, stCol);
		text(g, "Доступ: " + stName, vx + 8, y + 5, stCol);
		text(g, fnt.plainSubstrByWidth(AuthManager.status(), vw - 16), vx + 8, y + 16, GREY);
		y += 33;

		// ID этого ПК.
		rounded(g, vx, y, vw, 20, CARD);
		text(g, "Мой ID: " + AuthManager.shortHwid(), vx + 8, y + 6, WHITE);
		button(g, "Копировать ID", vx + vw - 98, y + 3, 94, 14, mx, my, false, () -> {
			Minecraft.getInstance().keyboardHandler.setClipboard(AuthManager.hwid());
			flash("ID устройства скопирован", GREEN);
		});
		y += 24;

		if (AuthManager.isEnforced()) {
			y = paragraph(g, "Доступ контролируется сервером защиты.", y, DIM) + 3;
		} else {
			y = field(g, "Адрес сервера (HTTPS)", authUrlBox, y);
			int half = (vw - 4) / 2;
			button(g, "Применить URL", vx, y, half, 15, mx, my, false, () -> {
				AuthManager.setCustomServerUrl(authUrlBox.getValue());
				flash(AuthManager.status(), AuthManager.serverUrl().isEmpty() ? GREY : GREEN);
			});
			button(g, "Отключить URL", vx + half + 4, y, half, 15, mx, my, false, () -> {
				authUrlBox.setValue("");
				AuthManager.setCustomServerUrl("");
				flash("Локальный URL очищен", GREY);
			});
			y += 20;
		}

		if (!AuthManager.serverUrl().isEmpty()) {
			int half = (vw - 4) / 2;
			button(g, AuthManager.busy() ? "Проверяю..." : "Проверить доступ", vx, y, half, 15, mx, my, false,
				() -> AuthManager.checkNow(msg -> flash(msg, AuthManager.isUnlocked() ? GREEN : YELLOW)));
			button(g, "Сбросить вход на этом ПК", vx + half + 4, y, half, 15, mx, my, false, () -> {
				AuthManager.forgetDevice();
				flash("Вход сброшен — требуется пароль", YELLOW);
			});
			y += 21;
		}

		g.fill(vx, y, vx + vw, y + 1, BORDER);
		y += 8;
		text(g, "Панель владельца", vx, y, accentText());
		y += 14;
		y = secretField(g, "Ключ владельца (хранится только локально в auth.json)", authAdminBox, vx, vw, y, mx, my, true);
		int half = (vw - 4) / 2;
		button(g, AuthManager.busy() ? "Проверяю..." : "Войти как владелец", vx, y, half, 15, mx, my, true,
			() -> AuthManager.verifyOwner(authAdminBox.getValue(), msg -> flash(msg, AuthManager.isOwnerVerified() ? GREEN : RED)));
		button(g, "Забыть ключ", vx + half + 4, y, half, 15, mx, my, false, () -> {
			authAdminBox.setValue("");
			AuthManager.forgetOwner();
			flash("Админ-ключ удалён с этого ПК", GREY);
		});
		y += 20;
		if (!AuthManager.ownerStatus().isEmpty()) {
			y = paragraph(g, AuthManager.ownerStatus(), y, AuthManager.isOwnerVerified() ? GREEN : YELLOW) + 2;
		}

		if (AuthManager.isOwnerVerified()) {
			y += 4;
			y = paragraph(g, "Пароль задан: " + (AuthManager.passwordSet() ? "да" : "нет"), y, GREY) + 2;
			y = secretField(g, "Новый общий пароль для всех копий мода (от 6 символов)", authNewPassBox, vx, vw, y, mx, my, true);
			y = toggle(g, "Сбросить остальные устройства при смене", authRevokeAllOnChange, y, mx, my,
				() -> authRevokeAllOnChange = !authRevokeAllOnChange);
			button(g, "Сохранить общий пароль", vx, y, half, 16, mx, my, true, () -> {
				String np = authNewPassBox.getValue();
				AuthManager.changePassword(np, authRevokeAllOnChange, msg -> {
					flash(msg, GREEN);
					if (np.length() >= 6) authNewPassBox.setValue("");
				});
			});
			button(g, confirmAuthRevokeAll ? "Точно сбросить все?" : "Сбросить все устройства", vx + half + 4, y, half, 16, mx, my, confirmAuthRevokeAll, () -> {
				if (!confirmAuthRevokeAll) {
					confirmAuthRevokeAll = true;
					return;
				}
				confirmAuthRevokeAll = false;
				AuthManager.revokeAll(msg -> flash(msg, YELLOW));
			});
			y += 22;

			button(g, "Обновить список устройств", vx, y, vw, 15, mx, my, false,
				() -> AuthManager.refreshDevices(msg -> flash(msg, GREY)));
			y += 20;
			List<AuthCore.DeviceEntry> list = AuthManager.devices();
			if (list.isEmpty()) {
				y = paragraph(g, "Список устройств пока пуст.", y, DIM);
			}
			for (AuthCore.DeviceEntry d : list) {
				int dh = d.isOwner() ? 28 : 42;
				rounded(g, vx, y, vw, dh, CARD);
				int col = d.banned() ? RED : d.isOwner() ? accentText() : d.active() ? GREEN : YELLOW;
				g.fill(vx, y + 4, vx + 2, y + dh - 4, col);
				String tag = d.isOwner() ? "владелец" : d.banned() ? "бан" : d.active() ? "активно" : "нужен пароль";
				text(g, fnt.plainSubstrByWidth(d.label() + (d.version().isEmpty() ? "" : " · v" + d.version()), vw - 92), vx + 8, y + 5, WHITE);
				text(g, tag, vx + vw - 8 - fnt.width(tag), y + 5, col);
				text(g, AuthCore.shortHwid(d.hwid()), vx + 8, y + 16, DIM);
				if (!d.isOwner()) {
					int bw = 72;
					button(g, "Отозвать", vx + 8, y + 26, bw, 13, mx, my, false,
						() -> AuthManager.revokeDevice(d.hwid(), msg -> flash(msg, YELLOW)));
					button(g, d.banned() ? "Разбан" : "Бан", vx + 8 + bw + 4, y + 26, 56, 13, mx, my, !d.banned(),
						() -> AuthManager.banDevice(d.hwid(), !d.banned(), msg -> flash(msg, d.banned() ? GREEN : RED)));
				}
				y += dh + 4;
			}
		} else {
			y = paragraph(g, "Для смены пароля и управления доступом войдите с ключом владельца.", y, DIM);
		}
		return y;
	}

	private int stepper(GuiGraphicsExtractor g, String label, String value, int y, int mx, int my,
						java.util.function.IntConsumer change) {
		rounded(g, vx, y, vw, 20, CARD);
		text(g, fnt.plainSubstrByWidth(label, vw - 130), vx + 8, y + 6, WHITE);
		button(g, "-", vx + vw - 116, y + 3, 14, 14, mx, my, false, () -> change.accept(-1));
		String shown = fnt.plainSubstrByWidth(value, 78);
		text(g, shown, vx + vw - 60 - fnt.width(shown) / 2, y + 6, accentText());
		button(g, "+", vx + vw - 18, y + 3, 14, 14, mx, my, false, () -> change.accept(1));
		return y + 23;
	}

	/** Переключатель с плавным движением кружка. */
	private void switchAt(GuiGraphicsExtractor g, String id, boolean on, int x, int y) {
		float goal = on ? 1f : 0f;
		float now = anim.getOrDefault(id, goal);
		now += (goal - now) * Math.min(1f, frameDelta * 0.6f);
		anim.put(id, now);
		rounded(g, x, y, 22, 10, on ? accent() : 0xFF3A3A3A);
		rounded(g, x + 1 + Math.round(now * 12), y + 1, 8, 8, 0xFFFFFFFF);
	}

	static int[] themeColors() {
		return theme();
	}

	private static int[] theme() {
		return THEMES[Math.floorMod(Config.get().accent, THEMES.length)];
	}

	private static int accent() { return theme()[0]; }
	private static int accentHover() { return theme()[1]; }
	private static int accentText() { return theme()[2]; }
	private static int selected() { return theme()[3]; }

	private int field(GuiGraphicsExtractor g, String label, EditBox b, int y) {
		text(g, label, vx, y, GREY);
		y += 11;
		rounded(g, vx, y, vw, 18, b.isFocused() ? accent() : BORDER);
		rounded(g, vx + 1, y + 1, vw - 2, 16, SIDE);
		b.setX(vx + 6);
		b.setY(y + 5);
		b.setWidth(vw - 12);
		b.visible = y + 18 > vy && y < vy + vh;
		clickable(vx, y, vw, 18, () -> this.setFocused(b));
		return y + 24;
	}

	private int toggle(GuiGraphicsExtractor g, String label, boolean on, int y, int mx, int my, Runnable action) {
		rounded(g, vx, y, vw, 20, over(mx, my, vx, y, vw, 20) ? CARD_HOVER : CARD);
		text(g, label, vx + 8, y + 6, WHITE);
		switchAt(g, label, on, vx + vw - 30, y + 5);
		clickable(vx, y, vw, 20, action);
		return y + 23;
	}

	// ------------------------------------------------------------------ helpers

	private void flash(String msg, int color) {
		flash = msg;
		flashColor = color;
		flashUntil = System.currentTimeMillis() + 4000;
	}

	private void text(GuiGraphicsExtractor g, String s, int x, int y, int color) {
		g.text(fnt, s, x, y, color, false);
	}

	private int paragraph(GuiGraphicsExtractor g, String s, int y, int color) {
		for (String line : wrap(s, vw, Integer.MAX_VALUE)) {
			text(g, line, vx, y, color);
			y += 11;
		}
		return y;
	}

	private static boolean over(double mx, double my, int x, int y, int w, int h) {
		return mx >= x && mx < x + w && my >= y && my < y + h;
	}

	/** Прямоугольник со срезанными углами. */
	private static void rounded(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
		g.fill(x + 2, y, x + w - 2, y + 1, color);
		g.fill(x + 1, y + 1, x + w - 1, y + 2, color);
		g.fill(x, y + 2, x + w, y + h - 2, color);
		g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
		g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
	}

	/** Клик по элементу внутри прокрутки: только по видимой части. */
	private void clickable(int x, int y, int w, int h, Runnable action) {
		int top = Math.max(y, vy);
		int bottom = Math.min(y + h, vy + vh);
		if (bottom > top) hits.add(new Hit(x, top, w, bottom - top, action));
	}

	private void button(GuiGraphicsExtractor g, String label, int x, int y, int w, int h, int mx, int my,
						boolean highlighted, Runnable action) {
		boolean hover = over(mx, my, x, y, w, h);
		rounded(g, x, y, w, h, highlighted ? (hover ? accentHover() : accent()) : (hover ? 0xFF333333 : BORDER));
		String shown = fnt.plainSubstrByWidth(label, w - 4);
		text(g, shown, x + (w - fnt.width(shown)) / 2, y + (h - 8) / 2 + 1, 0xFFFFFFFF);
		if (y < py + HEADER || AuthManager.isLocked()) hits.add(new Hit(x, y, w, h, action));
		else clickable(x, y, w, h, action);
	}

	private List<String> wrap(String s, int width, int maxLines) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		for (String word : s.split(" ")) {
			String test = cur.isEmpty() ? word : cur + " " + word;
			if (fnt.width(test) <= width) {
				cur = new StringBuilder(test);
				continue;
			}
			if (!cur.isEmpty()) out.add(cur.toString());
			cur = new StringBuilder(fnt.width(word) <= width ? word : fnt.plainSubstrByWidth(word, width));
		}
		if (!cur.isEmpty()) out.add(cur.toString());
		if (out.size() > maxLines) {
			out = new ArrayList<>(out.subList(0, maxLines));
			String last = out.get(maxLines - 1);
			out.set(maxLines - 1, fnt.plainSubstrByWidth(last, width - fnt.width("...")) + "...");
		}
		return out;
	}

	// ------------------------------------------------------------------ ввод

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		double mx = event.x();
		double my = event.y();
		if (event.button() == 1) {
			clickX = mx;
			clickY = my;
			Menu open = popup;
			popup = null;
			for (int i = rhits.size() - 1; i >= 0; i--) {
				Hit h = rhits.get(i);
				if (over(mx, my, h.x(), h.y(), h.w(), h.h())) {
					h.action().run();
					return true;
				}
			}
			return open != null;
		}
		if (event.button() == 0) {
			Menu open = popup;
			if (contentHeight > vh && over(mx, my, px + pw - 10, vy, 8, vh)) {
				dragging = true;
				dragTo(my);
				return true;
			}
			for (int i = hits.size() - 1; i >= 0; i--) {
				Hit h = hits.get(i);
				if (over(mx, my, h.x(), h.y(), h.w(), h.h())) {
					this.setFocused(null);
					h.action().run();
					if (popup == open) popup = null; // любой другой клик закрывает меню
					return true;
				}
			}
			this.setFocused(null);
			if (open != null) {
				popup = null;
				return true;
			}
		}
		if (my < vy || my >= vy + vh) return false; // не фокусируем поля за пределами области
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		if (dragging) {
			dragTo(event.y());
			return true;
		}
		return super.mouseDragged(event, dx, dy);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		dragging = false;
		return super.mouseReleased(event);
	}

	private void dragTo(double my) {
		int i = tab.ordinal();
		float max = Math.max(0, contentHeight - vh);
		float f = (float) Math.max(0, Math.min(1, (my - vy) / vh));
		target[i] = scroll[i] = f * max;
		if (tab == Tab.CHAT) stickChat = f > 0.97f;
		if (tab == Tab.ASSIST) stickAssist = f > 0.97f;
		if (tab == Tab.EDITOR) stickEditor = f > 0.97f;
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
		popup = null;
		int i = tab.ordinal();
		float max = Math.max(0, contentHeight - vh);
		target[i] = (float) Math.max(0, Math.min(max, target[i] - vertical * 24));
		if (tab == Tab.CHAT) stickChat = target[i] >= max - 1;
		if (tab == Tab.ASSIST) stickAssist = target[i] >= max - 1;
		if (tab == Tab.EDITOR) stickEditor = target[i] >= max - 1;
		return true;
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (bindingRestore) {
			if (!event.isEscape()) {
				Config.get().restore_key = event.key();
				Config.save();
				flash("Кнопка возврата: " + Keys.restoreKeyLabel(), GREEN);
			}
			bindingRestore = false;
			return true;
		}
		if (binding) {
			if (!event.isEscape()) {
				Keys.open.setKey(InputConstants.Type.KEYSYM.getOrCreate(event.key()));
				KeyMapping.resetMapping();
				Minecraft.getInstance().options.save();
				flash("Клавиша сохранена", GREEN);
			}
			binding = false;
			return true;
		}
		boolean enter = event.key() == 257 || event.key() == 335;
		if (enter && this.getFocused() == authPassBox) {
			submitUnlock();
			return true;
		}
		if (enter && this.getFocused() == ask) {
			sendToAssistant(Assistant.Mode.CHAT);
			return true;
		}
		if (enter && this.getFocused() == askEdit) {
			sendToAssistant(Assistant.Mode.EDITOR);
			return true;
		}
		if (enter && this.getFocused() == entryEdit && editEntry != null) {
			saveEntry(editEntry, false);
			return true;
		}
		if (!Config.get().safe_mode && !(this.getFocused() instanceof EditBox) && Keys.open.matches(event)) {
			this.onClose();
			return true;
		}
		return super.keyPressed(event);
	}
}
