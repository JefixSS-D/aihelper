package local.aihelper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** Статистика за всё время: config/aihelper/stats.json, сохраняется после каждого изменения. */
public final class Stats {
	public static final class Ai {
		public long ok, fail, totalMs;
	}

	public static final class Data {
		public long questions, answered, sent, noAnswer, errors, learned, ratedGood, ratedBad, filtered;
		public Map<String, Ai> ais = new LinkedHashMap<>();
		/** Вопросов по часам суток (0-23). */
		public long[] hours = new long[24];
		/** Частота нормализованных вопросов. */
		public Map<String, Integer> top = new LinkedHashMap<>();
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

	public static synchronized Data get() {
		return data;
	}

	public static synchronized Map<String, Ai> ais() {
		return new LinkedHashMap<>(data.ais);
	}

	public static synchronized void question(String text) {
		data.questions++;
		data.hours[java.time.LocalTime.now().getHour()]++;
		String key = Knowledge.normalize(text);
		if (!key.isEmpty()) {
			data.top.merge(key, 1, Integer::sum);
			if (data.top.size() > 300) { // выкидываем одиночные вопросы
				data.top.values().removeIf(v -> v <= 1);
				if (data.top.size() > 300) data.top.clear();
			}
		}
		save();
	}
	public static synchronized void answered() { data.answered++; save(); }
	public static synchronized void sent() { data.sent++; save(); }
	public static synchronized void noAnswer() { data.noAnswer++; save(); }
	public static synchronized void error() { data.errors++; save(); }
	public static synchronized void rated(boolean good) {
		if (good) data.ratedGood++;
		else data.ratedBad++;
		save();
	}
	public static synchronized void filtered() { data.filtered++; save(); }
	public static synchronized void learned() { data.learned++; save(); }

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

	public static synchronized java.util.List<Map.Entry<String, Integer>> topQuestions(int n) {
		return data.top.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(n)
			.map(e -> Map.entry(e.getKey(), e.getValue())).toList();
	}

	public static synchronized void reset() {
		data = new Data();
		save();
	}
}
