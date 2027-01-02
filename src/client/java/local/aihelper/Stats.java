package local.aihelper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Статистика за всё время: config/aihelper/stats.json, сохраняется после каждого изменения. */
public final class Stats {
	public enum FilterKind { PHRASE, AI, AD, MANUAL }

	public static final class Ai {
		public long ok, fail, totalMs;
	}

	public static final class QuestionStat {
		public int ok, sent, miss, bad, fast, confident;
	}

	public static final class Data {
		public long questions, answered, sent, noAnswer, errors, learned, ratedGood, ratedBad, filtered;
		public long fast, confident, uncertain, blocked;
		public long filteredPhrase, filteredAi, filteredAd, filteredManual;
		public Map<String, Ai> ais = new LinkedHashMap<>();
		/** Вопросов по часам суток (0-23). */
		public long[] hours = new long[24];
		/** Частота нормализованных вопросов. */
		public Map<String, Integer> top = new LinkedHashMap<>();
		/** Сколько раз сработало каждое добавленное правило фильтра (ключ = ruleKey). */
		public Map<String, Integer> ruleHits = new LinkedHashMap<>();
		/** Подробный прогресс по нормализованным вопросам (уверенные / без ответа / оценки). */
		public Map<String, QuestionStat> qstats = new LinkedHashMap<>();
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static Data data = new Data();

	private Stats() {}

	private static Path file() {
		return Config.dir().resolve("stats.json");
	}

	public static synchronized void load() {
		try {
			if (!Files.exists(file())) return;
			Data d = GSON.fromJson(Files.readString(file(), StandardCharsets.UTF_8), Data.class);
			if (d != null) data = d;
			if (data.ais == null) data.ais = new LinkedHashMap<>();
			if (data.hours == null || data.hours.length != 24) data.hours = new long[24];
			if (data.top == null) data.top = new LinkedHashMap<>();
			if (data.ruleHits == null) data.ruleHits = new LinkedHashMap<>();
			if (data.qstats == null) data.qstats = new LinkedHashMap<>();
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось прочитать stats.json: {}", e.toString());
		}
	}

	private static void save() {
		try {
			Path tmp = Config.dir().resolve("stats.tmp");
			Files.writeString(tmp, GSON.toJson(data), StandardCharsets.UTF_8);
			Files.move(tmp, file(), StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			AiHelperClient.LOG.warn("Не удалось сохранить stats.json: {}", e.toString());
		}
	}

	private static QuestionStat qstat(String question) {
		String key = Knowledge.normalize(question);
		if (key.isEmpty()) return null;
		QuestionStat qs = data.qstats.computeIfAbsent(key, k -> new QuestionStat());
		if (data.qstats.size() > 350) {
			data.qstats.entrySet().removeIf(e -> {
				QuestionStat v = e.getValue();
				return v.ok + v.sent + v.miss + v.bad <= 1;
			});
			if (data.qstats.size() > 350) {
				var it = data.qstats.entrySet().iterator();
				if (it.hasNext()) {
					it.next();
					it.remove();
				}
			}
		}
		return qs;
	}

	public static synchronized Data get() {
		return data;
	}

	public static synchronized Map<String, Ai> ais() {
		return new LinkedHashMap<>(data.ais);
	}

	public static synchronized int ruleHits(String rule) {
		if (rule == null) return 0;
		return data.ruleHits.getOrDefault(Filter.ruleKey(rule), 0);
	}

	public static synchronized void question(String text) {
		data.questions++;
		data.hours[java.time.LocalTime.now().getHour()]++;
		String key = Knowledge.normalize(text);
		if (!key.isEmpty()) {
			data.top.merge(key, 1, Integer::sum);
			if (data.top.size() > 300) {
				data.top.values().removeIf(v -> v <= 1);
				if (data.top.size() > 300) data.top.clear();
			}
		}
		save();
	}

	public static synchronized void answered() {
		data.answered++;
		save();
	}

	public static synchronized void answered(String question, boolean fast, boolean confident) {
		data.answered++;
		if (fast) data.fast++;
		else if (confident) data.confident++;
		else data.uncertain++;
		QuestionStat qs = qstat(question);
		if (qs != null) {
			qs.ok++;
			if (fast) qs.fast++;
			else if (confident) qs.confident++;
		}
		save();
	}

	public static synchronized void sent() {
		data.sent++;
		save();
	}

	public static synchronized void sent(String question) {
		data.sent++;
		QuestionStat qs = qstat(question);
		if (qs != null) qs.sent++;
		save();
	}

	public static synchronized void noAnswer() {
		data.noAnswer++;
		save();
	}

	public static synchronized void noAnswer(String question) {
		data.noAnswer++;
		QuestionStat qs = qstat(question);
		if (qs != null) qs.miss++;
		save();
	}

	public static synchronized void blocked() {
		data.blocked++;
		save();
	}

	public static synchronized void error() {
		data.errors++;
		save();
	}

	public static synchronized void rated(boolean good) {
		if (good) data.ratedGood++;
		else data.ratedBad++;
		save();
	}

	public static synchronized void rated(String question, boolean good) {
		if (good) data.ratedGood++;
		else data.ratedBad++;
		QuestionStat qs = qstat(question);
		if (qs != null) {
			if (good) qs.confident++;
			else qs.bad++;
		}
		save();
	}

	public static synchronized void filtered() {
		data.filtered++;
		save();
	}

	public static synchronized void filtered(FilterKind kind, String rule) {
		data.filtered++;
		if (kind != null) {
			switch (kind) {
				case PHRASE -> data.filteredPhrase++;
				case AI -> data.filteredAi++;
				case AD -> data.filteredAd++;
				case MANUAL -> data.filteredManual++;
			}
		}
		if (rule != null && !rule.isBlank()) {
			String rk = Filter.ruleKey(rule);
			if (!rk.isEmpty()) {
				data.ruleHits.merge(rk, 1, Integer::sum);
				if (data.ruleHits.size() > 400) {
					data.ruleHits.values().removeIf(v -> v <= 0);
				}
			}
		}
		save();
	}

	public static synchronized void learned() {
		data.learned++;
		save();
	}

	public static synchronized void ai(String name, boolean ok, long ms) {
		Ai a = data.ais.computeIfAbsent(name, k -> new Ai());
		if (ok) {
			a.ok++;
			a.totalMs += ms;
		} else {
			a.fail++;
		}
		save();
	}

	public static synchronized List<Map.Entry<String, Integer>> topQuestions(int n) {
		return data.top.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(n)
			.map(e -> Map.entry(e.getKey(), e.getValue())).toList();
	}

	public record QSummary(String question, int ok, int sent, int miss, int fast, int confident, int bad) {}

	/** Вопросы, в которых бот уверен на 100% (из базы или стабильно уверенные ответы без дизлайков и промахов). */
	public static synchronized List<QSummary> sureQuestions(int n) {
		return data.qstats.entrySet().stream()
			.filter(e -> {
				QuestionStat v = e.getValue();
				return v.bad == 0 && (v.fast > 0 || v.confident > 0);
			})
			.sorted(Comparator
				.<Map.Entry<String, QuestionStat>>comparingInt(e -> e.getValue().fast > 0 ? 1 : 0).reversed()
				.thenComparingInt(e -> -(e.getValue().sent * 3 + e.getValue().confident * 2 + e.getValue().ok)))
			.limit(n)
			.map(e -> {
				QuestionStat v = e.getValue();
				return new QSummary(e.getKey(), v.ok, v.sent, v.miss, v.fast, v.confident, v.bad);
			})
			.toList();
	}

	/** Вопросы, на которые чаще всего не было ответа в базе. */
	public static synchronized List<QSummary> missedQuestions(int n) {
		return data.qstats.entrySet().stream()
			.filter(e -> e.getValue().miss > 0)
			.sorted(Comparator.comparingInt(e -> -e.getValue().miss))
			.limit(n)
			.map(e -> {
				QuestionStat v = e.getValue();
				return new QSummary(e.getKey(), v.ok, v.sent, v.miss, v.fast, v.confident, v.bad);
			})
			.toList();
	}

	public static synchronized int sureQuestionsCount() {
		int c = 0;
		for (QuestionStat v : data.qstats.values()) {
			if (v.bad == 0 && (v.fast > 0 || v.confident > 0)) c++;
		}
		return c;
	}

	public static synchronized void reset() {
		data = new Data();
		save();
	}
}
