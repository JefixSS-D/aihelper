package local.aihelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/** База знаний = обычный текстовый файл config/aihelper/knowledge.txt. Так «обучается» ИИ. */
public final class Knowledge {
	private static volatile String text = "";
	private static volatile int entries = 0;

	private static final String DEFAULT =
		"# База знаний EvoAIChatHelper. Строки, начинающиеся с #, игнорируются.\n"
		+ "# Замените пример ниже правилами, командами, ценами и FAQ вашего сервера.\n"
		+ "# Удобнее всего писать парами: «В:» вопрос, «О:» ответ. Можно и просто обычным текстом.\n"
		+ "# После правок нажмите «Перезагрузить базу» (кнопка AI в чате -> Обучение).\n"
		+ "\n"
		+ "В: Как вступить в клан?\n"
		+ "О: Напишите /clan create <название>. Нужно 5000 монет. (ПРИМЕР, замените на свои данные)\n";

	private Knowledge() {}

	public static Path file() {
		return Config.dir().resolve("knowledge.txt");
	}

	public static synchronized void load() {
		try {
			Files.createDirectories(Config.dir());
			if (!Files.exists(file())) Files.writeString(file(), DEFAULT, StandardCharsets.UTF_8);
			StringBuilder sb = new StringBuilder();
			int n = 0;
			for (String line : Files.readAllLines(file(), StandardCharsets.UTF_8)) {
				if (line.startsWith("#")) continue;
				if (line.startsWith("В:") || line.startsWith("Q:")) n++;
				sb.append(line).append('\n');
			}
			text = sb.toString().strip();
			entries = n;
		} catch (IOException e) {
			AiHelperClient.LOG.error("Не удалось прочитать knowledge.txt", e);
		}
	}

	public static String forPrompt() {
		String t = text;
		int max = Config.get().knowledge_max_chars;
		return t.length() > max ? t.substring(0, max) : t;
	}

	/** Для вопроса берём только подходящие пары, а не всю базу: быстрее и без таймаутов. */
	public static String forPrompt(String question) {
		return text.length() <= 6000 ? forPrompt() : relevant(text, question, Config.get().prompt_records);
	}

	public static String relevant(String base, String question, int limit) {
		java.util.List<String> blocks = new java.util.ArrayList<>();
		StringBuilder cur = new StringBuilder();
		for (String line : base.split("\n")) {
			if (line.isBlank() || line.startsWith("В:") || line.startsWith("Q:")) {
				if (!cur.isEmpty()) blocks.add(cur.toString().strip());
				cur.setLength(0);
			}
			if (!line.isBlank()) cur.append(line).append('\n');
		}
		if (!cur.isEmpty()) blocks.add(cur.toString().strip());

		java.util.List<java.util.Set<String>> stems = new java.util.ArrayList<>();
		for (String b : blocks) stems.add(stems(b));
		double[] score = new double[blocks.size()];
		for (String s : stems(question)) {
			int found = 0;
			for (java.util.Set<String> set : stems) if (set.contains(s)) found++;
			if (found == 0) continue;
			double weight = Math.log(1.0 + (double) blocks.size() / found); // редкие слова важнее
			for (int i = 0; i < blocks.size(); i++) {
				if (!stems.get(i).contains(s)) continue;
				boolean inQuestion = stems(blocks.get(i).split("\n")[0]).contains(s);
				score[i] += inQuestion ? weight * 3 : weight;
			}
		}
		java.util.List<Integer> order = new java.util.ArrayList<>();
		for (int i = 0; i < score.length; i++) if (score[i] > 0) order.add(i);
		order.sort((a, b) -> Double.compare(score[b], score[a]));
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < Math.min(limit, order.size()); i++) out.append(blocks.get(order.get(i))).append("\n\n");
		return out.toString().strip();
	}

	private static final java.util.Set<String> STOP = java.util.Set.of(
		"как", "где", "что", "это", "для", "или", "если", "можно", "надо", "нужно", "чтоб", "када", "когд", "скол",
		"знач", "ском", "поче", "заче", "какой", "какие", "какая", "каки", "како", "кака", "такое", "тако", "мне", "тут", "там", "есть", "вопр");

	private static java.util.Set<String> stems(String s) {
		java.util.Set<String> out = new java.util.HashSet<>();
		for (String w : s.toLowerCase(Locale.ROOT).replace('ё', 'е').split("[^\\p{L}\\p{N}]+")) {
			if (w.length() < 2 || (w.length() == 2 && !w.matches("\\d+|кр|зо|ро|лб|лк|тп|[a-z]{2}"))) continue;
			String stem = w.length() > 4 && !w.matches("\\d+") ? w.substring(0, 4) : w;
			if (!STOP.contains(stem) && !STOP.contains(w)) out.add(stem);
		}
		return out;
	}

	/** Все пары вопрос-ответ для просмотра в меню. */
	public static java.util.List<String[]> pairs() {
		java.util.List<String[]> out = new java.util.ArrayList<>();
		String q = null;
		for (String line : text.split("\n")) {
			line = line.strip();
			if (line.startsWith("В:") || line.startsWith("Q:")) q = line.substring(2).strip();
			else if (q != null && (line.startsWith("О:") || line.startsWith("A:"))) {
				out.add(new String[] {q, line.substring(2).strip()});
				q = null;
			}
		}
		return out;
	}

	/** Основы слов фразы (для поиска по смыслу). */
	public static java.util.Set<String> stemSet(String s) {
		return stems(s);
	}

	/** Схожесть двух фраз от 0 до 1 (по основам слов). */
	public static double similarity(String a, String b) {
		java.util.Set<String> x = stems(a);
		java.util.Set<String> y = stems(b);
		if (x.isEmpty() || y.isEmpty()) return 0;
		int shared = 0;
		for (String s : x) if (y.contains(s)) shared++;
		boolean oneWord = x.size() == 1 && x.equals(y);
		if (shared < 2 && !oneWord) return 0;
		return (double) shared / (x.size() + y.size() - shared);
	}

	public record Match(String question, String answer, double score) {}

	/** Самая похожая на вопрос запись базы или null. */
	public static Match bestMatch(String question) {
		Match best = null;
		for (String[] p : pairs()) {
			double s = similarity(question, p[0]);
			if (s > 0 && (best == null || s > best.score())) best = new Match(p[0], p[1], s);
		}
		return best;
	}

	/** Вся база одним текстом (для сверки с вики). */
	public static String pairsText() {
		return text;
	}

	public static int size() {
		return text.length();
	}

	public static int entries() {
		return entries;
	}

	public static boolean truncated() {
		return text.length() > Config.get().knowledge_max_chars;
	}

	public static synchronized void append(String question, String answer) throws IOException {
		String q = question.replaceAll("\\s+", " ").trim();
		String a = answer.replaceAll("\\s+", " ").trim();
		Files.writeString(file(), "\nВ: " + q + "\nО: " + a + "\n", StandardCharsets.UTF_8,
			StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		load();
	}

	public static String normalize(String s) {
		return norm(s);
	}

	private static String norm(String s) {
		return s.toLowerCase(Locale.ROOT).replace('ё', 'е').replaceAll("[^\\p{L}\\p{N}/]+", " ").trim();
	}

	/** Заменяет ответ на вопрос или добавляет новую пару. Перед этим делает копию файла. */
	public static synchronized boolean set(String question, String answer) throws IOException {
		String q = question.replaceAll("\\s+", " ").trim();
		String a = answer.replaceAll("\\s+", " ").trim();
		if (q.isEmpty() || a.isEmpty()) return false;
		for (String[] p : pairs()) { // такая же запись уже есть - ничего не меняем и не считаем «выученным»
			if (norm(p[0]).equals(norm(q)) && norm(p[1]).equals(norm(a))) return false;
		}
		backup();
		remove(q);
		append(q, a);
		Gaps.remove(q);
		return true;
	}

	/** Пакетная запись: одна копия файла на все пары, чтобы «Отменить» вернул базу целиком. */
	public static synchronized int setAll(java.util.List<String[]> pairs) throws IOException {
		if (pairs.isEmpty()) return 0;
		java.util.Map<String, String> current = new java.util.HashMap<>();
		for (String[] p : pairs()) current.put(norm(p[0]), norm(p[1]));
		int changed = 0;
		boolean backedUp = false;
		for (String[] p : pairs) {
			String q = p[0].replaceAll("\\s+", " ").trim();
			String a = p[1].replaceAll("\\s+", " ").trim();
			if (q.isEmpty() || a.isEmpty() || norm(a).equals(current.get(norm(q)))) continue;
			if (!backedUp) {
				backup();
				backedUp = true;
			}
			remove(q);
			append(q, a);
			Gaps.remove(q);
			current.put(norm(q), norm(a));
			changed++;
		}
		load();
		return changed;
	}

	public static synchronized boolean delete(String question) throws IOException {
		backup();
		boolean found = remove(question);
		load();
		return found;
	}

	private static boolean remove(String question) throws IOException {
		java.util.List<String> out = new java.util.ArrayList<>();
		boolean skipping = false;
		boolean found = false;
		for (String line : Files.readAllLines(file(), StandardCharsets.UTF_8)) {
			if (line.startsWith("В:") || line.startsWith("Q:")) {
				skipping = norm(line.substring(2)).equals(norm(question));
				found |= skipping;
			} else if (line.isBlank() || line.startsWith("#")) {
				skipping = false;
			}
			if (!skipping) out.add(line);
		}
		if (found) Files.write(file(), out, StandardCharsets.UTF_8);
		return found;
	}

	private static Path backupFile() {
		return Config.dir().resolve("knowledge.backup.txt");
	}

	private static void backup() throws IOException {
		Files.copy(file(), backupFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
	}

	/** Откатывает последнее изменение базы. */
	public static synchronized boolean undo() throws IOException {
		if (!Files.exists(backupFile())) return false;
		Files.move(backupFile(), file(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		load();
		return true;
	}

	/** Открывает файл базы в программе по умолчанию (блокнот и т.п.). */
	public static void openInEditor() {
		try {
			load();
			String path = file().toAbsolutePath().toString();
			String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
			String[] cmd = os.contains("win") ? new String[] {"explorer.exe", path}
				: os.contains("mac") ? new String[] {"open", path}
				: new String[] {"xdg-open", path};
			new ProcessBuilder(cmd).start();
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось открыть файл базы: {}", e.toString());
		}
	}
}
