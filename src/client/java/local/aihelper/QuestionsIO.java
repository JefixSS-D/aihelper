package local.aihelper;

import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Выгрузка вопросов игроков в файл (чтобы дать ответы через DeepSeek) и импорт готовых ответов обратно. */
public final class QuestionsIO {
	private QuestionsIO() {}

	public static Path exportFile() {
		return Config.dir().resolve("questions.txt");
	}

	public static Path importFile() {
		return Config.dir().resolve("import.txt");
	}

	/** Все настоящие вопросы игроков без рекламы и повторов. onlyUnanswered - без тех, что уже есть в базе. */
	public static List<String> collect(boolean onlyUnanswered) {
		Map<String, String> all = new LinkedHashMap<>(); // нормализованный -> как написан игроком
		for (Gaps.Gap g : Gaps.top()) all.putIfAbsent(Knowledge.normalize(g.question), g.question);
		for (ChatListener.Entry e : ChatListener.LOG) all.putIfAbsent(Knowledge.normalize(e.question), e.question);
		for (var e : Stats.topQuestions(300)) all.putIfAbsent(e.getKey(), e.getKey());
		List<String> out = new ArrayList<>();
		double threshold = Config.get().fast_threshold / 100.0;
		for (String q : all.values()) {
			String text = q.replaceAll("\\s+", " ").trim();
			if (text.length() < 4 || Sanitizer.isAd(text) || Sanitizer.isSuspicious(text)) continue;
			if (onlyUnanswered) {
				Knowledge.Match m = Knowledge.bestMatch(text);
				if (m != null && m.score() >= threshold) continue;
			}
			out.add(text);
		}
		return out;
	}

	/** Инструкция для DeepSeek: дописывается в самый низ файла. */
	private static String prompt() {
		int max = Config.get().max_answer_chars;
		return "=== ИНСТРУКЦИЯ ДЛЯ ТЕБЯ (всё, что выше, - список вопросов игроков сервера DiamondWorld PrisonEvo) ===\n"
			+ "Ответь на каждый вопрос из списка выше по своей базе знаний о сервере и его вики.\n"
			+ "Формат строго такой, без markdown, без нумерации и без комментариев между парами:\n"
			+ "В: вопрос так, как он написан в списке\n"
			+ "О: ответ\n"
			+ "Правила:\n"
			+ "1. Ответ начинай с повтора темы вопроса. Например: В: как сделать клан? О: Чтобы сделать клан, введи /clan create.\n"
			+ "2. Ответ полный и по делу: 1-2 предложения, не длиннее " + max + " символов. Команды, меню, цены, уровни и этапы сохраняй.\n"
			+ "3. Только обычный дефис вместо длинного тире, без эмодзи.\n"
			+ "4. Ничего не выдумывай. Если точно не знаешь, пиши: О: НЕТ ДАННЫХ\n"
			+ "5. Если вопрос не про сервер (реклама, болтовня), тоже пиши: О: НЕТ ДАННЫХ\n"
			+ "6. Не пропускай вопросы и не меняй их порядок.\n"
			+ "7. Выдавай ответы частями по 40 пар. После каждой части жди от меня слово \"дальше\" и продолжай с того же места.\n"
			+ "=== КОНЕЦ ИНСТРУКЦИИ ===\n";
	}

	/**
	 * Пишет questions.txt в формате "В: вопрос / О:" и внизу инструкцию для DeepSeek.
	 * full = false: вопросы игроков без ответа в базе. full = true: все вопросы игроков и ВСЯ база (её вопросы тоже без ответов).
	 */
	public static int export(boolean full) throws IOException {
		Map<String, String> out = new LinkedHashMap<>();
		for (String q : collect(!full)) out.putIfAbsent(Knowledge.normalize(q), q);
		if (full) for (String[] p : Knowledge.pairs()) out.putIfAbsent(Knowledge.normalize(p[0]), p[0].replaceAll("\\s+", " ").trim());
		StringBuilder sb = new StringBuilder();
		for (String q : out.values()) sb.append("В: ").append(q).append("\nО: \n\n");
		sb.append(prompt());
		Files.writeString(exportFile(), sb.toString(), StandardCharsets.UTF_8);
		return out.size();
	}

	public static void open(Path file) {
		try {
			String path = file.toAbsolutePath().toString();
			String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
			String[] cmd = os.contains("win") ? new String[] {"explorer.exe", path}
				: os.contains("mac") ? new String[] {"open", path} : new String[] {"xdg-open", path};
			new ProcessBuilder(cmd).start();
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось открыть файл: {}", e.toString());
		}
	}

	/** Разбирает текст с парами "В: / О:". Пары без ответа пропускаются. */
	public static List<String[]> parse(String text) {
		List<String[]> out = new ArrayList<>();
		String q = null;
		StringBuilder a = null;
		for (String raw : text.replace("\r", "").split("\n")) {
			String line = raw.strip();
			if (line.startsWith("=== ИНСТРУКЦИЯ")) break; // если вставили файл целиком, инструкцию не читаем
			if (line.startsWith("В:") || line.startsWith("Q:")) {
				flush(out, q, a);
				q = line.substring(2).strip();
				a = null;
			} else if ((line.startsWith("О:") || line.startsWith("A:")) && q != null) {
				a = new StringBuilder(line.substring(2).strip());
			} else if (a != null && !line.isEmpty()) {
				a.append(' ').append(line); // ответ перенесён на следующую строку
			}
		}
		flush(out, q, a);
		return out;
	}

	private static void flush(List<String[]> out, String q, StringBuilder a) {
		if (q == null || q.isEmpty() || a == null || a.length() == 0) return;
		String text = a.toString().strip();
		String up = text.toUpperCase(Locale.ROOT);
		if (up.startsWith("НЕТ ДАННЫХ") || up.equals("SKIP")) return; // DeepSeek не знает ответа
		out.add(new String[] {q, text});
	}

	/** Импорт из import.txt или буфера обмена. Возвращает число добавленных записей. */
	public static int importPairs(String text) throws IOException {
		List<String[]> pairs = parse(text);
		int changed = Knowledge.setAll(pairs);
		for (int i = 0; i < changed; i++) Stats.learned();
		return changed;
	}

	/** Те же пары, но в окно выбора ответов, а не сразу в базу. Возвращает число вопросов с выбором. */
	public static int reviewText(String source, String text) {
		return Review.addPairs(source, parse(text));
	}

	public static int reviewFile(String source) throws IOException {
		if (!Files.exists(importFile())) return -1;
		return reviewText(source, Files.readString(importFile(), StandardCharsets.UTF_8));
	}

	public static int reviewClipboard(String source) {
		return reviewText(source, Minecraft.getInstance().keyboardHandler.getClipboard());
	}

	public static int importFromFile() throws IOException {
		if (!Files.exists(importFile())) return -1;
		return importPairs(Files.readString(importFile(), StandardCharsets.UTF_8));
	}

	public static int importFromClipboard() throws IOException {
		return importPairs(Minecraft.getInstance().keyboardHandler.getClipboard());
	}
}
