package local.aihelper;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Ловит строки чата, находит вопросы, спрашивает ИИ и показывает/отправляет ответ. Всё - в главном потоке. */
public final class ChatListener {
	/** Все собственные сообщения мода начинаются с этого префикса и не разбираются повторно. */
	public static final String MARK = "[AI] ";
	private static final int MAX_LOG = 300;
	private static final int MAX_RAW = 1000;

	public enum Status {
		QUEUED("в очереди"), THINKING("думаю..."), READY("ответ готов"), SENT("отправлено"), NO_ANSWER("нет ответа в базе"),
		BLOCKED("ответ заблокирован (ссылка)"), ERROR("ошибка"), DROPPED("пропущено (очередь)");

		public final String label;

		Status(String label) {
			this.label = label;
		}
	}

	private static final Pattern CONTEXT_PRONOUN = Pattern.compile(
		"(?iu)(?<![\\p{L}\\p{N}_])(он|она|оно|они|его|ее|её|их|ему|ей|им|ним|ней|этот|эта|это|эти|этого|этой|этим|этом|тот|та|то|те|того|той|такой|такая|такое|такие|там|туда|оттуда|тут|сюда)(?![\\p{L}\\p{N}_])");

	public static final class Entry {
		public final int id;
		public final String nick;
		public final String question;
		public final String context;
		public final boolean local;
		boolean allowAuto = true;
		public String answer = "";
		public String error = "";
		public Status status = Status.THINKING;
		/** Кто спросил то же самое (первый - автор карточки). */
		public final List<String> nicks = new ArrayList<>();
		public int count = 1;
		public int rating = 0;
		public boolean confident = true;
		public boolean fast = false;
		public String model = "";
		public long latencyMs = -1L;
		final long created = System.currentTimeMillis();

		Entry(int id, String nick, String question, String context, boolean local) {
			this.local = local;
			this.id = id;
			this.nick = nick;
			this.nicks.add(nick);
			this.question = question;
			this.context = context == null ? "" : context;
		}

		public String command() {
			return answer.isEmpty() ? null : Sanitizer.command(nick, answer, local);
		}

		/** Для локального чата ответ уходит каждому, кто спросил. */
		public List<String> commands() {
			List<String> out = new ArrayList<>();
			for (String n : local ? nicks : List.of(nick)) {
				String c = answer.isEmpty() ? null : Sanitizer.command(n, answer, local);
				if (c != null) out.add(c);
			}
			return out;
		}
	}

	/** Строка чата в том виде, как её видит мод (для вкладки «Чат»). */
	public record RawLine(String text, String nick, boolean question, String message, long time) {}

	public static final List<Entry> LOG = new ArrayList<>();
	public static final Deque<RawLine> RAW = new ArrayDeque<>();

	private static final Map<String, Long> LAST_BY_NICK = new HashMap<>();
	private static final Deque<Long> AUTO_TIMES = new ArrayDeque<>();
	private static final Deque<Entry> QUEUE = new ArrayDeque<>();
	private static int inFlight = 0;
	private static int nextId = 1;

	private ChatListener() {}

	// ------------------------------------------------------------------ вход

	public static void onLine(Component message) {
		if (!AuthManager.isUnlocked() || Config.get().safe_mode) return;
		try {
			handle(message.getString());
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Ошибка обработки строки чата: {}", e.toString());
		}
	}

	private static void handle(String line) {
		if (line == null || line.isBlank() || line.startsWith(MARK)) return;
		Config cfg = Config.get();
		if (cfg.safe_mode || !cfg.enabled) return;

		String nick = null;
		String text = null;
		for (Pattern p : cfg.chatPatterns()) {
			Matcher m = p.matcher(line.strip());
			if (m.matches()) {
				try {
					nick = m.group("nick");
					text = m.group("text");
				} catch (IllegalArgumentException e) {
					continue; // в регулярке нет нужных групп
				}
				if (nick != null && text != null) break;
			}
		}
		boolean question = text != null && cfg.looksLikeQuestion(text);
		RAW.addFirst(new RawLine(line, nick, question, text == null ? line : text.strip(), System.currentTimeMillis()));
		while (RAW.size() > MAX_RAW) RAW.removeLast();

		if (cfg.enabled && nick != null && text != null
			&& !nick.equalsIgnoreCase(Minecraft.getInstance().getUser().getName())) Learner.onPlayerLine(nick, text.strip());
		if (!cfg.enabled || nick == null || text == null || !question) return;
		text = text.strip();
		if (text.length() < 3 || text.length() > cfg.max_question_chars) return;
		if (!Sanitizer.validNick(nick)) return;
		boolean isLocalMsg = cfg.isLocal(line.substring(0, Math.max(0, line.lastIndexOf(text))));
		if (cfg.ignore_ads && Sanitizer.isAd(text)) {
			Stats.filtered(Stats.FilterKind.AD, null);
			Filter.recordEvent(nick, text, isLocalMsg, Filter.Source.AD, "реклама");
			return;
		}

		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) return;
		if (nick.equalsIgnoreCase(mc.getUser().getName())) return;
		for (String ignored : cfg.ignore_nicks) {
			if (nick.equalsIgnoreCase(ignored)) return;
		}

		String matchedRule = Filter.matchedIgnoredPhrase(text);
		if (matchedRule != null) { // пользовательский фильтр фраз (без API)
			Stats.filtered(Stats.FilterKind.PHRASE, matchedRule);
			Filter.recordEvent(nick, text, isLocalMsg, Filter.Source.PHRASE, matchedRule);
			return;
		}

		long now = System.currentTimeMillis();
		Long last = LAST_BY_NICK.get(nick.toLowerCase(Locale.ROOT));
		if (last != null && now - last < cfg.cooldown_per_player_sec * 1000L) return;

		String context = buildChatContext();
		boolean ctxSensitive = needsContext(text) && !context.isBlank();
		Knowledge.Match fast = (cfg.fast_answer && !ctxSensitive) ? Knowledge.bestMatch(text) : null;
		boolean clearQuestion = fast != null && fast.score() * 100 >= cfg.fast_threshold;
		if (Filter.available() && !clearQuestion) { // отдельная нейросеть проверяет, что это вообще вопрос (с контекстом чата)
			String fn = nick;
			String ft = text;
			String fc = context;
			boolean fl = isLocalMsg;
			Filter.check(fn, ft, fc, fl, keep -> {
				if (keep) accept(fn, ft, fc, fl);
			});
			return;
		}
		accept(nick, text, context, isLocalMsg);
	}

	/** true, если вопрос короткий или содержит местоимения («он», «она», «это», «там» и т.п.) и требует контекста. */
	public static boolean needsContext(String text) {
		if (text == null || text.isBlank()) return false;
		if (CONTEXT_PRONOUN.matcher(text).find()) return true;
		String norm = Knowledge.normalize(text);
		if (norm.isEmpty()) return false;
		int words = norm.split(" ").length;
		return words <= 3;
	}

	/** Собирает последние chat_context_lines сообщений чата перед текущим вопросом (от старых к новым). */
	private static String buildChatContext() {
		int maxLines = Config.get().chat_context_lines;
		if (maxLines <= 0) return "";
		List<String> lines = new ArrayList<>(maxLines);
		int idx = 0;
		for (RawLine r : RAW) {
			idx++;
			if (idx == 1) continue; // пропускаем сам текущий вопрос (он добавлен первым в RAW)
			if (r.nick() == null || r.message() == null || r.message().isBlank()) continue;
			if (r.text() != null && r.text().startsWith(MARK)) continue;
			String msg = r.message().strip();
			if (msg.isEmpty() || msg.startsWith(MARK)) continue;
			if (Config.get().ignore_ads && Sanitizer.isAd(msg)) continue;
			if (msg.length() > 180) msg = msg.substring(0, 180) + "...";
			String ch = Config.get().isLocal(r.text().substring(0, Math.max(0, r.text().lastIndexOf(r.message())))) ? "[L] " : "[G] ";
			lines.add(ch + r.nick() + ": " + msg);
			if (lines.size() >= maxLines) break;
		}
		if (lines.isEmpty()) return "";
		java.util.Collections.reverse(lines);
		return String.join("\n", lines);
	}

	/** Вопрос прошёл все проверки: создаём карточку и отвечаем. */
	private static void accept(String nick, String text, String context, boolean local) {
		Config cfg = Config.get();
		long now = System.currentTimeMillis();
		// тот же вопрос недавно уже задавали - добавляем игрока в ту же карточку
		String key = Knowledge.normalize(text);
		for (int i = LOG.size() - 1; i >= Math.max(0, LOG.size() - 20); i--) {
			Entry old = LOG.get(i);
			if (now - old.created < 180_000L && Knowledge.normalize(old.question).equals(key)) {
				if (!old.nicks.contains(nick)) old.nicks.add(nick);
				old.count++;
				LAST_BY_NICK.put(nick.toLowerCase(Locale.ROOT), now);
				return;
			}
		}

		Entry e = new Entry(nextId++, nick, text, context, local);
		LOG.add(e);
		while (LOG.size() > MAX_LOG) LOG.remove(0);
		Stats.question(text);
		Toasts.add(Toasts.Kind.QUESTION, "Новый вопрос: " + nick, text, 0xFF5FB4FF);
		Learner.watch(nick, text);
		if (QUEUE.size() >= 30) {
			e.status = Status.DROPPED;
			Toasts.add(Toasts.Kind.PROBLEM, "Очередь переполнена", "Вопрос пропущен, нажмите «Обновить» в меню.", 0xFFE0C040);
			return;
		}
		LAST_BY_NICK.put(nick.toLowerCase(Locale.ROOT), now);

		if (cfg.suspicious_guard && Sanitizer.isSuspicious(text)) {
			e.status = Status.BLOCKED;
			e.error = "подозрительный вопрос (выдаёт себя за админа или ломает инструкции), сам не отвечаю";
			Stats.blocked();
			Toasts.add(Toasts.Kind.PROBLEM, "Подозрительный вопрос", nick + ": " + text, 0xFFF0666A);
			Tg.entry(e);
			return;
		}
		boolean ctxSensitive = needsContext(text) && !e.context.isBlank();
		if (cfg.fast_answer && !ctxSensitive) { // почти точное совпадение с записью - отвечаем из базы, без нейросети
			Knowledge.Match m = Knowledge.bestMatch(text);
			if (m != null && m.score() * 100 >= cfg.fast_threshold) {
				e.fast = true;
				e.model = "База знаний";
				e.latencyMs = 0L;
				finish(e, m.answer(), true);
				return;
			}
		}
		enqueue(e, true, false);
	}

	/** Заново спросить ИИ (вне очереди). Повторный ответ сам не отправляется. */
	public static void regenerate(Entry e) {
		if (!AuthManager.isUnlocked()) return;
		if (e.status == Status.THINKING || e.status == Status.QUEUED) return;
		e.rating = 0;
		enqueue(e, false, true);
	}

	private static void enqueue(Entry e, boolean allowAuto, boolean first) {
		e.status = Status.QUEUED;
		e.answer = "";
		e.error = "";
		e.allowAuto = allowAuto;
		if (first) QUEUE.addFirst(e);
		else QUEUE.addLast(e);
		pump();
	}

	/** Один запрос за раз: в очереди больше 8 - берём 3 вопроса, от 3 до 8 - 2, меньше 3 - 1. */
	private static void pump() {
		if (!AuthManager.isUnlocked()) return;
		if (inFlight >= AiClient.capacity() || QUEUE.isEmpty()) return;
		int waiting = QUEUE.size();
		int fixed = Config.get().batch_size;
		int size = fixed > 0 ? Math.min(fixed, waiting) : waiting > 8 ? 3 : waiting >= 3 ? 2 : 1;
		List<Entry> batch = new ArrayList<>();
		while (batch.size() < size) {
			Entry e = QUEUE.removeFirst();
			e.status = Status.THINKING;
			batch.add(e);
		}
		inFlight++;
		var request = batch.size() == 1 ? AiClient.answerDetailed(batch.get(0).question, batch.get(0).context)
			: AiClient.answerBatchDetailed(batch.stream().map(e -> e.question).toList(), batch.stream().map(e -> e.context).toList());
		request.whenComplete((reply, err) -> Minecraft.getInstance().execute(() -> {
			inFlight--;
			try {
				deliver(batch, reply, err);
			} catch (Exception ex) {
				AiHelperClient.LOG.warn("Не удалось разобрать ответ: {}", ex.toString());
				for (Entry e : batch) if (e.status == Status.THINKING) fail(e, ex);
			}
			pump();
		}));
		pump(); // второй API может взять следующую пачку параллельно
	}

	private static void deliver(List<Entry> batch, AiClient.Reply reply, Throwable err) {
		if (err != null) {
			for (Entry e : batch) fail(e, err);
			return;
		}
		String raw = reply.text();
		for (Entry e : batch) {
			e.model = reply.source();
			e.latencyMs = reply.ms();
		}
		if (batch.size() == 1) {
			finish(batch.get(0), raw, batch.get(0).allowAuto);
		} else {
			var json = Learner.parse(raw);
			var answers = json == null ? null : json.getAsJsonArray("answers");
			if (answers == null || answers.size() != batch.size()) {
				throw new IllegalStateException("ИИ вернул не тот формат, нажмите «Обновить»");
			}
			for (int i = 0; i < batch.size(); i++) finish(batch.get(i), answers.get(i).getAsString(), batch.get(i).allowAuto);
		}
	}

	// ------------------------------------------------------------------ результат

	private static void fail(Entry e, Throwable err) {
		if (e.status == Status.DROPPED) return;
		Throwable t = err.getCause() != null ? err.getCause() : err;
		e.status = Status.ERROR;
		e.error = String.valueOf(t.getMessage());
		Stats.error();
		Toasts.add(Toasts.Kind.ERROR, "Ошибка API", e.error, 0xFFF0666A);
		Tg.entry(e);
		say(Component.literal(MARK + "Ошибка API: " + e.error).withColor(0xFF6B6B));
	}

	private static void finish(Entry e, String raw, boolean allowAuto) {
		if (e.status == Status.DROPPED) return;
		Config cfg = Config.get();
		String body = raw == null ? "" : raw.strip();
		e.confident = true;
		if (body.startsWith("[?]")) {
			e.confident = false;
			body = body.substring(3).strip();
		} else if (body.startsWith("[+]")) {
			body = body.substring(3).strip();
		}
		String answer = Sanitizer.clean(body, cfg.max_answer_chars);
		if (Sanitizer.isMetaSkip(answer)) {
			e.status = Status.NO_ANSWER;
			e.error = "пометка «не отвечать» (проверьте базу и добавьте вопрос в «Фильтр»)";
			AiHelperClient.LOG.info("Skipped meta-answer for '{}': '{}'", e.question, answer);
			Stats.noAnswer(e.question);
			Toasts.add(Toasts.Kind.PROBLEM, "Пропущено: «не отвечать»", e.nick + ": " + e.question, 0xFFE0C040);
			return;
		}
		if (Sanitizer.isSkip(answer)) {
			e.status = Status.NO_ANSWER;
			Stats.noAnswer(e.question);
			Gaps.add(e.question);
			Tg.entry(e);
			Toasts.add(Toasts.Kind.PROBLEM, "Нет ответа", e.nick + ": " + e.question, 0xFFE0C040);
			return;
		}
		e.answer = answer;
		if (cfg.block_links && Sanitizer.hasLink(answer)) {
			e.status = Status.BLOCKED;
			Stats.blocked();
			Tg.entry(e);
			Toasts.add(Toasts.Kind.PROBLEM, "Ответ заблокирован", "В нём ссылка: " + e.answer, 0xFFE0C040);
			return;
		}
		if (e.command() == null) {
			e.status = Status.ERROR;
			e.error = "некорректный ник";
			return;
		}
		e.status = Status.READY;
		if (!e.confident && !e.fast) Toasts.add(Toasts.Kind.PROBLEM, "ИИ не уверен", e.nick + ": " + e.question, 0xFFE0C040);
		else Sounds.play(Sounds.Kind.READY);
		Stats.answered(e.question, e.fast, e.confident);
		Tg.entry(e);
		if (allowAuto && cfg.auto() && autoAllowed() && (e.confident || !cfg.auto_only_confident)) {
			sendNow(e);
		} else {
			suggest(e);
		}
	}

	private static boolean autoAllowed() {
		long now = System.currentTimeMillis();
		while (!AUTO_TIMES.isEmpty() && now - AUTO_TIMES.peekFirst() > 60_000L) AUTO_TIMES.removeFirst();
		return AUTO_TIMES.size() < Math.max(1, Config.get().auto_max_per_minute);
	}

	private static void suggest(Entry e) {
		say(Component.literal(MARK + e.nick + " спрашивает: " + e.question).withColor(0xAAAAAA));
		Style click = Style.EMPTY
			.withClickEvent(new ClickEvent.SuggestCommand("/" + e.command()))
			.withHoverEvent(new HoverEvent.ShowText(Component.literal("Вставить в чат: /" + e.command())))
			.withColor(0x6EE7A0);
		MutableComponent line = Component.literal(MARK + "Ответ: " + e.answer + " ").withColor(0xC27BFF);
		line.append(Component.literal("[вставить]").withStyle(click));
		say(line);
	}

	// ------------------------------------------------------------------ действия из меню

	public static void sendNow(Entry e) {
		if (!AuthManager.isUnlocked()) return;
		Minecraft mc = Minecraft.getInstance();
		List<String> cmds = e.commands();
		if (cmds.isEmpty() || mc.getConnection() == null) return;
		boolean counted = false;
		for (String cmd : cmds) {
			Learner.SELF.add(cmd);
			if (!counted) {
				Stats.sent(e.question);
				counted = true;
			} else {
				Stats.sent();
			}
			final String finalCmd = cmd;
			if (mc.isSameThread()) {
				mc.getConnection().sendCommand(finalCmd);
			} else {
				mc.execute(() -> {
					if (mc.getConnection() != null) mc.getConnection().sendCommand(finalCmd);
				});
			}
			say(Component.literal(MARK + "Отправлено: /" + cmd).withColor(0x6EE7A0));
		}
		e.status = Status.SENT;
		AUTO_TIMES.addLast(System.currentTimeMillis());
	}

	/** Свой текст вместо ответа ИИ (из меню или Telegram). */
	public static boolean setAnswer(Entry e, String text) {
		String answer = Sanitizer.clean(text, Config.get().max_answer_chars);
		if (answer.isBlank() || Sanitizer.isSkip(answer) || Sanitizer.command(e.nick, answer, e.local) == null) return false;
		e.answer = answer;
		e.error = "";
		e.status = Status.READY;
		return true;
	}

	public static Entry find(int id) {
		for (Entry e : LOG) if (e.id == id) return e;
		return null;
	}

	public static void copy(Entry e) {
		String cmd = e.command();
		if (cmd != null) Minecraft.getInstance().keyboardHandler.setClipboard("/" + cmd);
	}

	/** Пометить строку чата как вопрос и ответить на неё, даже если мод её пропустил. */
	public static void manualQuestion(RawLine r) {
		if (r.nick() == null) return;
		String text = r.message();
		boolean local = Config.get().isLocal(r.text().substring(0, Math.max(0, r.text().lastIndexOf(text))));
		accept(r.nick(), text, buildContextBefore(r), local);
	}

	private static String buildContextBefore(RawLine target) {
		int maxLines = Config.get().chat_context_lines;
		if (maxLines <= 0) return "";
		List<String> lines = new ArrayList<>(maxLines);
		boolean seen = false;
		for (RawLine r : RAW) {
			if (!seen) {
				if (r == target) seen = true;
				continue;
			}
			if (r.nick() == null || r.message() == null || r.message().isBlank()) continue;
			if (r.text() != null && r.text().startsWith(MARK)) continue;
			String msg = r.message().strip();
			if (msg.isEmpty() || msg.startsWith(MARK)) continue;
			if (Config.get().ignore_ads && Sanitizer.isAd(msg)) continue;
			if (msg.length() > 180) msg = msg.substring(0, 180) + "...";
			String ch = Config.get().isLocal(r.text().substring(0, Math.max(0, r.text().lastIndexOf(r.message())))) ? "[L] " : "[G] ";
			lines.add(ch + r.nick() + ": " + msg);
			if (lines.size() >= maxLines) break;
		}
		if (lines.isEmpty()) return "";
		java.util.Collections.reverse(lines);
		return String.join("\n", lines);
	}

	/** Пометить сообщение как «не вопрос» или добавить точную фразу в фильтр. Возвращает true, если фраза добавлена. */
	public static boolean ignorePhrase(String text) {
		if (!Filter.isValidRule(text)) return false;
		Config cfg = Config.get();
		String clean = text.strip();
		String key = Filter.ruleKey(clean);
		for (String p : cfg.ignored_phrases) {
			if (Filter.ruleKey(p).equals(key)) return false;
		}
		cfg.ignored_phrases.add(clean);
		while (cfg.ignored_phrases.size() > 300) cfg.ignored_phrases.remove(0);
		Config.save();
		return true;
	}

	/** Помечает вопрос как «не вопрос», добавляет его в точный фильтр и убирает карточку из окна «Вопросы». */
	public static boolean markNotQuestion(Entry e) {
		if (e == null) return false;
		boolean added = ignorePhrase(e.question);
		e.status = Status.DROPPED;
		QUEUE.remove(e);
		LOG.remove(e);
		Stats.filtered(Stats.FilterKind.MANUAL, e.question);
		Filter.recordEvent(e.nick, e.question, e.local, Filter.Source.MANUAL, e.question);
		return added;
	}

	/** Вернуть отсеянное сообщение из вкладки «Фильтр» обратно в обработку. */
	public static void restoreFilteredQuestion(Filter.Event ev) {
		if (ev == null) return;
		Filter.removeEvent(ev);
		String nick = (ev.nick() == null || ev.nick().isBlank()) ? "player" : ev.nick();
		accept(nick, ev.text(), "", ev.local());
	}

	/** Удаляет одну фразу из пользовательского фильтра по индексу. */
	public static boolean removeIgnoredPhrase(int index) {
		Config cfg = Config.get();
		if (index < 0 || index >= cfg.ignored_phrases.size()) return false;
		cfg.ignored_phrases.remove(index);
		Config.save();
		return true;
	}

	/** Готовые ответы, в которых ИИ уверен (из базы или с меткой уверенности) и которые ещё не отправлены. */
	public static List<Entry> sureReady() {
		List<Entry> out = new ArrayList<>();
		for (Entry e : LOG) if (e.status == Status.READY && (e.fast || e.confident) && !e.commands().isEmpty()) out.add(e);
		return out;
	}

	private static final java.util.concurrent.ScheduledExecutorService LATER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "aihelper-send");
		t.setDaemon(true);
		return t;
	});

	/** Отправляет до max уверенных ответов с паузой, чтобы сервер не принял это за спам. */
	public static int sendSure(int max) {
		if (!AuthManager.isUnlocked()) return 0;
		List<Entry> list = sureReady();
		int n = Math.min(max, list.size());
		for (int i = 0; i < n; i++) {
			Entry e = list.get(i);
			LATER.schedule(() -> Minecraft.getInstance().execute(() -> {
				if (e.status == Status.READY) sendNow(e);
			}), 2500L * i, java.util.concurrent.TimeUnit.MILLISECONDS);
		}
		return n;
	}

	public static int readyCount() {
		int count = 0;
		for (Entry e : LOG) if (e.status == Status.READY) count++;
		return count;
	}

	public static int queueSize() {
		return QUEUE.size();
	}

	public static void clearLog() {
		LOG.clear();
		QUEUE.clear();
	}

	private static void say(Component c) {
		Config cfg = Config.get();
		if (cfg.safe_mode || !cfg.chat_messages || DiscordGuard.isSharing()) return;
		PanicMode.recordSent(c);
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) {
			if (mc.isSameThread()) mc.player.sendSystemMessage(c);
			else mc.execute(() -> {
				if (mc.player != null) mc.player.sendSystemMessage(c);
			});
		}
	}
}
