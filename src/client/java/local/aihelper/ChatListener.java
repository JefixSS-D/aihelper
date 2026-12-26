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
		CLARIFY("жду уточнения"), BLOCKED("ответ заблокирован (ссылка)"), ERROR("ошибка"), DROPPED("пропущено (очередь)");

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
		public String question;
		public String context;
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
		/** Несколько вариантов ответа (первый - основной). «Другой вариант» добавляет новый, «Основной» ставит текущий первым. */
		public final List<String> variants = new ArrayList<>();
		public int variantIdx = 0;
		/** Уточняющий вопрос для игрока (когда смысл вопроса непонятен). */
		public String clarifyText = "";
		/** Сколько частей ответа уже ушло в чат. */
		public int partsSent = 0;
		/** Номер последней отправки: по нему отменяются устаревшие продолжения. */
		public int sendSeq = 0;
		public boolean variantBusy = false;
		/** Игрок не уточнил вопрос: второй раз уточнение не спрашиваем, отвечаем лучшим предположением. */
		public boolean noClarify = false;
		final long created = System.currentTimeMillis();

		Entry(int id, String nick, String question, String context, boolean local) {
			this.local = local;
			this.id = id;
			this.nick = nick;
			this.nicks.add(nick);
			this.question = question;
			this.context = context == null ? "" : context;
		}

		/** Ответ, разбитый на части по лимиту чата. */
		public List<String> parts() {
			return Config.get().splitParts(answer);
		}

		/** Первая часть ответа - она уходит командой (/a). */
		public String partOne() {
			List<String> p = parts();
			return p.isEmpty() ? answer : p.get(0);
		}

		/** Сообщения-продолжения (вторая и следующие части) в виде готовых строк чата. */
		public List<String> followUps() {
			List<String> p = parts();
			List<String> out = new ArrayList<>();
			if (p.size() < 2) return out;
			String template = Config.get().split_continuation;
			for (int i = 1; i < p.size(); i++) {
				String line = template.replace("{answer}", p.get(i)).replace("{nick}", nick).strip();
				if (!line.isEmpty() && !line.equals("!")) out.add(line);
			}
			return out;
		}

		public String command() {
			String first = partOne();
			return first.isEmpty() ? null : Sanitizer.command(nick, first, local);
		}

		/** Для локального чата ответ уходит каждому, кто спросил. */
		public List<String> commands() {
			List<String> out = new ArrayList<>();
			String first = partOne();
			for (String n : local ? nicks : List.of(nick)) {
				String c = first.isEmpty() ? null : Sanitizer.command(n, first, local);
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
	/** Кому отправлено уточнение и до какого времени ждём ответ («в каком смысле?»). */
	private static final Map<String, PendingClarify> CLARIFY = new HashMap<>();

	private record PendingClarify(Entry entry, long until) {}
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
		if (nick != null && text != null && consumeClarify(nick, text.strip())) return;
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

	/**
	 * Ответ игрока на наше уточнение («в каком смысле?»): склеиваем его с исходным вопросом и спрашиваем ИИ заново.
	 * true - сообщение было уточнением и дальше его разбирать не нужно.
	 */
	private static boolean consumeClarify(String nick, String text) {
		Config cfg = Config.get();
		if (!cfg.clarify_enabled) return false;
		String key = nick.toLowerCase(Locale.ROOT);
		PendingClarify p = CLARIFY.get(key);
		if (p == null) return false;
		if (System.currentTimeMillis() > p.until()) {
			CLARIFY.remove(key);
			return false;
		}
		String answer = text == null ? "" : text.strip();
		if (answer.length() < 2 || answer.length() > 160) return false;
		if (Sanitizer.isAd(answer) || Sanitizer.isSuspicious(answer)) return false;
		if (answer.startsWith(MARK) || answer.equalsIgnoreCase(p.entry.question)) return false;
		CLARIFY.remove(key);
		Entry e = p.entry;
		if (!e.question.contains("(уточнение:")) {
			e.question = e.question + " (уточнение: " + answer + ")";
		}
		e.context = buildChatContext();
		e.rating = 0;
		AiHelperClient.LOG.info("Уточнение от {}: '{}' -> новый вопрос '{}'", nick, answer, e.question);
		Toasts.add(Toasts.Kind.QUESTION, "Уточнение от " + nick, answer, 0xFF5FB4FF);
		enqueue(e, true, false);
		return true;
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
		e.partsSent = 0;
		e.variants.clear();
		e.variantIdx = 0;
		e.noClarify = false;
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
		boolean askClarify = false;
		if (body.startsWith("[~]")) {
			askClarify = true;
			e.confident = false;
			body = body.substring(3).strip();
		} else if (body.startsWith("[?]")) {
			e.confident = false;
			body = body.substring(3).strip();
		} else if (body.startsWith("[+]")) {
			body = body.substring(3).strip();
		}
		String answer = Sanitizer.clean(body, cfg.answerLimit());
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
		// метку [~] модель ставит не всегда: короткий встречный вопрос тоже считаем уточнением
		String low = answer.toLowerCase(Locale.ROOT);
		boolean looksClarify = askClarify || (answer.length() <= 120 && answer.contains("?")
			&& (low.contains("в каком смысле") || low.contains("уточни") || low.contains("что именно")));
		if (looksClarify && cfg.clarify_enabled && !e.noClarify && !e.question.contains("(уточнение:")) {
			String line = clarifyLine(e, answer);
			if (!line.isEmpty()) {
				e.clarifyText = line;
				e.answer = line;
				e.variants.clear();
				e.status = Status.CLARIFY;
				CLARIFY.put(e.nick.toLowerCase(Locale.ROOT),
					new PendingClarify(e, System.currentTimeMillis() + cfg.clarify_wait_sec * 1000L));
				Stats.answered(e.question, e.fast, false);
				Tg.entry(e);
				if (allowAuto && cfg.auto()) clarifyNow(e);
				else suggestClarify(e);
				return;
			}
		}
		if (looksClarify) { // уточнять уже спрашивали, а ИИ снова не ответил по делу
			e.status = Status.NO_ANSWER;
			e.error = "ИИ просит уточнить: " + answer;
			Stats.noAnswer(e.question);
			Gaps.add(e.question);
			Tg.entry(e);
			Toasts.add(Toasts.Kind.PROBLEM, "Нужно уточнение", e.nick + ": " + e.question, 0xFFE0C040);
			return;
		}
		e.answer = answer;
		e.variants.clear();
		e.variants.add(answer);
		e.variantIdx = 0;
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

	private static void suggestClarify(Entry e) {
		say(Component.literal(MARK + e.nick + " спрашивает: " + e.question).withColor(0xAAAAAA));
		Style click = Style.EMPTY
			.withClickEvent(new ClickEvent.SuggestCommand(e.clarifyText))
			.withHoverEvent(new HoverEvent.ShowText(Component.literal("Вставить в чат: " + e.clarifyText)))
			.withColor(0x6EE7A0);
		MutableComponent line = Component.literal(MARK + "Уточнить: " + e.clarifyText + " ").withColor(0xFFE0C040);
		line.append(Component.literal("[вставить]").withStyle(click));
		say(line);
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
		if (e.status == Status.CLARIFY) { // вместо ответа уходит уточняющий вопрос
			clarifyNow(e);
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		List<String> cmds = e.commands();
		if (cmds.isEmpty() || mc.getConnection() == null) return;
		boolean counted = false;
		for (String cmd : cmds) {
			final String finalCmd = cmd;
			if (mc.isSameThread()) {
				sendCommand(finalCmd);
			} else {
				mc.execute(() -> sendCommand(finalCmd));
			}
			if (!counted) {
				Stats.sent(e.question);
				counted = true;
			} else {
				Stats.sent();
			}
			say(Component.literal(MARK + "Отправлено: /" + cmd).withColor(0x6EE7A0));
		}
		e.status = Status.SENT;
		e.partsSent = 1;
		e.sendSeq++;
		AUTO_TIMES.addLast(System.currentTimeMillis());
		sendFollowUps(e);
	}

	/** Вторая и следующие части длинного ответа: уходят сообщением («!...») с паузой, чтобы не спамить. */
	private static void sendFollowUps(Entry e) {
		List<String> tails = e.followUps();
		if (tails.isEmpty()) return;
		long gap = Math.max(1, Config.get().split_cooldown_sec) * 1000L;
		final int seq = e.sendSeq;
		for (int i = 0; i < tails.size(); i++) {
			final String line = tails.get(i);
			final int number = i + 2;
			LATER.schedule(() -> Minecraft.getInstance().execute(() -> {
				if (e.sendSeq != seq) return; // ответ уже отправили заново - старые продолжения не нужны
				sendLine(line);
				e.partsSent = number;
				Stats.sent();
			}), gap * (i + 1), java.util.concurrent.TimeUnit.MILLISECONDS);
		}
		say(Component.literal(MARK + "Ответ длинный: частей " + (tails.size() + 1)
			+ ", продолжение через " + Config.get().split_cooldown_sec + " с. Всего частей: " + partCount(e)).withColor(0xFF5FB4FF));
	}

	private static int partCount(Entry e) {
		List<String> p = e.parts();
		return Math.max(1, p.size());
	}

	/** Отправляет готовую строку чата: с «/» - командой, иначе - обычным сообщением. */
	private static void sendCommand(String cmd) {
		if (cmd == null || cmd.isBlank()) return;
		Minecraft mc = Minecraft.getInstance();
		if (mc.getConnection() == null) return;
		Config cfg = Config.get();
		if (cfg.safe_mode || !cfg.enabled) return;
		Learner.SELF.add(cmd);
		mc.getConnection().sendCommand(cmd);
	}

	public static void sendLine(String line) {
		if (line == null) return;
		String s = line.strip();
		if (s.isEmpty() || s.equals("!")) return;
		Minecraft mc = Minecraft.getInstance();
		Runnable task = () -> {
			Minecraft m = Minecraft.getInstance();
			Config cfg = Config.get();
			if (m.getConnection() == null || m.player == null) return;
			if (cfg.safe_mode || !cfg.enabled) return;
			if (s.startsWith("/")) {
				String cmd = s.substring(1).strip();
				if (cmd.isEmpty()) return;
				Learner.SELF.add(cmd);
				m.getConnection().sendCommand(cmd);
			} else {
				Learner.SELF.add(s);
				m.getConnection().sendChat(s);
			}
		};
		if (mc.isSameThread()) task.run();
		else mc.execute(task);
	}

	/** Короткий уточняющий вопрос игроку: текст от ИИ, иначе шаблон из настроек. */
	private static String clarifyLine(Entry e, String aiText) {
		Config cfg = Config.get();
		String template = cfg.clarify_text;
		String prefix = template.startsWith("!") || template.startsWith("/") ? template.substring(0, 1) : "";
		String text = aiText == null ? "" : aiText.strip();
		if (text.length() > 120 || Sanitizer.isSkip(text) || Sanitizer.isMetaSkip(text) || Sanitizer.hasLink(text)) text = "";
		if (text.isEmpty()) {
			text = template.replace("{nick}", e.nick).strip();
		} else {
			if (!text.toLowerCase(Locale.ROOT).contains(e.nick.toLowerCase(Locale.ROOT))) text = e.nick + ", " + text;
			text = prefix + text;
		}
		return Sanitizer.clean(text, 120);
	}

	/** Отправить игроку уточнение и ждать его ответ (потом ИИ ответит уже по уточнённому вопросу). */
	public static void clarifyNow(Entry e) {
		if (!AuthManager.isUnlocked() || e == null) return;
		Config cfg = Config.get();
		if (!cfg.clarify_enabled) return;
		String line = e.clarifyText.isBlank() ? clarifyLine(e, "") : e.clarifyText.strip();
		if (line.isEmpty()) return;
		e.clarifyText = line;
		e.answer = line;
		e.status = Status.CLARIFY;
		long wait = Math.max(15, cfg.clarify_wait_sec) * 1000L;
		CLARIFY.put(e.nick.toLowerCase(Locale.ROOT),
			new PendingClarify(e, System.currentTimeMillis() + wait));
		sendLine(line);
		say(Component.literal(MARK + "Уточняю: " + line).withColor(0xFFE0C040));
		// если игрок так и не уточнил - отвечаем лучшим предположением сами
		LATER.schedule(() -> Minecraft.getInstance().execute(() -> {
			if (e.status != Status.CLARIFY) return;
			CLARIFY.remove(e.nick.toLowerCase(Locale.ROOT));
			clarifyFallback(e);
		}), wait, java.util.concurrent.TimeUnit.MILLISECONDS);
	}

	/** Уточнение не пришло: спрашиваем ИИ ещё раз и просим ответить лучшим предположением. */
	private static void clarifyFallback(Entry e) {
		if (!AuthManager.isUnlocked() || e.status != Status.CLARIFY) return;
		e.noClarify = true;
		e.status = Status.THINKING;
		AiClient.answerBestGuess(e.question, e.context).whenComplete((reply, err) -> Minecraft.getInstance().execute(() -> {
			if (err != null) {
				e.status = Status.NO_ANSWER;
				Throwable t = err.getCause() != null ? err.getCause() : err;
				e.error = "уточнение не пришло, ответ не получен: " + t.getMessage();
				return;
			}
			finish(e, reply.text(), true);
		}));
	}

	/** Свой текст вместо ответа ИИ (из меню или Telegram). */
	public static boolean setAnswer(Entry e, String text) {
		String answer = Sanitizer.clean(text, Config.get().answerLimit());
		if (answer.isBlank() || Sanitizer.isSkip(answer) || Sanitizer.command(e.nick, answer, e.local) == null) return false;
		e.answer = answer;
		e.variants.clear();
		e.variants.add(answer);
		e.variantIdx = 0;
		e.error = "";
		e.status = Status.READY;
		return true;
	}

	// ------------------------------------------------------------------ варианты ответа

	/** Просит у ИИ другой вариант ответа (не заменяя уже полученный). */
	public static void alternative(Entry e) {
		if (!AuthManager.isUnlocked() || e == null) return;
		if (e.status == Status.THINKING || e.status == Status.QUEUED || e.variantBusy) return;
		if (e.answer.isBlank()) return;
		if (e.variants.size() >= 5) {
			Toasts.add(Toasts.Kind.PROBLEM, "Вариантов уже 5", "Выберите нужный и нажмите «Основной».", 0xFFE0C040);
			return;
		}
		if (AiClient.busy()) {
			Toasts.add(Toasts.Kind.PROBLEM, "ИИ занят", "Подождите немного и нажмите «Другой вариант» снова.", 0xFFE0C040);
			return;
		}
		if (e.variants.isEmpty()) {
			e.variants.add(e.answer);
			e.variantIdx = 0;
		}
		final Status prev = e.status;
		final String prevAnswer = e.answer;
		e.variantBusy = true;
		e.status = Status.THINKING;
		AiClient.answerVariant(e.question, e.context, prevAnswer).whenComplete((reply, err) -> Minecraft.getInstance().execute(() -> {
			e.variantBusy = false;
			if (err != null) {
				e.status = prev;
				e.answer = prevAnswer;
				Throwable t = err.getCause() != null ? err.getCause() : err;
				Toasts.add(Toasts.Kind.ERROR, "Другой вариант не получен", String.valueOf(t.getMessage()), 0xFFF0666A);
				return;
			}
			String body = reply.text() == null ? "" : reply.text().strip();
			for (String marker : new String[] {"[~]", "[?]", "[+]"}) {
				if (body.startsWith(marker)) body = body.substring(3).strip();
			}
			String variant = Sanitizer.clean(body, Config.get().answerLimit());
			boolean bad = variant.isBlank() || Sanitizer.isSkip(variant) || Sanitizer.isMetaSkip(variant)
				|| (Config.get().block_links && Sanitizer.hasLink(variant));
			if (!bad) {
				String key = Knowledge.normalize(variant);
				for (String v : e.variants) {
					if (Knowledge.normalize(v).equals(key)) {
						bad = true;
						break;
					}
				}
			}
			if (bad) {
				e.status = prev;
				e.answer = prevAnswer;
				Toasts.add(Toasts.Kind.PROBLEM, "Других вариантов нет", "ИИ не нашёл другого ответа в базе.", 0xFFE0C040);
				return;
			}
			e.model = reply.source();
			e.latencyMs = reply.ms();
			e.variants.add(variant);
			e.variantIdx = e.variants.size() - 1;
			e.answer = variant;
			e.confident = false;
			e.rating = 0;
			e.status = Status.READY;
			Sounds.play(Sounds.Kind.READY);
			Toasts.add(Toasts.Kind.LEARNING, "Другой вариант " + e.variants.size(), variant, 0xFF5FB4FF);
			Tg.entry(e);
		}));
	}

	/** Переключить показываемый вариант ответа (◀ / ▶). */
	public static void cycleVariant(Entry e, int delta) {
		if (e == null || e.variants.size() < 2) return;
		e.variantIdx = Math.floorMod(e.variantIdx + delta, e.variants.size());
		e.answer = e.variants.get(e.variantIdx);
		e.partsSent = 0;
		e.sendSeq++;
	}

	/** Сделать текущий вариант основным ответом (он уйдёт в игру и попадёт в базу при обучении). */
	public static void makePrimary(Entry e) {
		if (e == null || e.variants.size() < 2) return;
		int idx = Math.floorMod(e.variantIdx, e.variants.size());
		String current = e.variants.remove(idx);
		e.variants.add(0, current);
		e.variantIdx = 0;
		e.answer = current;
		e.partsSent = 0;
		e.sendSeq++;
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
		CLARIFY.clear();
	}

	// ------------------------------------------------------------------ активность чата (для «Авточата»)

	/** Значок торгового чата: такие строки в активность не считаем. */
	private static final char TRADE_MARK = '\u24C2';

	/**
	 * Сколько сообщений игроков пришло после момента since.
	 * Не считаются: свои сообщения, строки мода ([AI]), серверные анонсы без ника и торговый чат (Ⓜ).
	 */
	public static int playerMessagesSince(long since) {
		int n = 0;
		String me = "";
		try {
			me = Minecraft.getInstance().getUser().getName();
		} catch (Exception ignored) {
		}
		for (RawLine r : RAW) {
			if (r.time() < since) break; // RAW отсортирован от новых к старым
			if (r.nick() == null || r.message() == null || r.message().isBlank()) continue;
			if (!me.isEmpty() && r.nick().equalsIgnoreCase(me)) continue;
			String line = r.text() == null ? "" : r.text();
			String msg = r.message().strip();
			if (msg.startsWith(MARK) || line.startsWith(MARK)) continue;
			if (line.indexOf(TRADE_MARK) >= 0 || msg.indexOf(TRADE_MARK) >= 0) continue;
			n++;
		}
		return n;
	}

	/** Последние строки чата (от старых к новым, без строк мода) - для проверки ИИ. */
	public static List<String> recentLines(int max) {
		List<String> out = new ArrayList<>();
		if (max <= 0) return out;
		java.util.ArrayDeque<String> tmp = new java.util.ArrayDeque<>();
		for (RawLine r : RAW) {
			if (tmp.size() >= max) break;
			if (r.message() == null || r.message().isBlank()) continue;
			String line = r.text() == null ? "" : r.text();
			if (line.startsWith(MARK)) continue;
			tmp.addFirst(r.nick() == null ? r.message().strip() : r.nick() + ": " + r.message().strip());
		}
		out.addAll(tmp);
		return out;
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
