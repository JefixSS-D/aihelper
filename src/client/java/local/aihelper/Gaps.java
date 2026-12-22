package local.aihelper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Вопросы, на которые в базе не нашлось ответа, по частоте. Сохраняются в config/aihelper/gaps.json. */
public final class Gaps {
	public static final class Gap {
		public String question = "";
		public int count;
		public long last;
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static Map<String, Gap> map = new LinkedHashMap<>();

	private Gaps() {}

	private static Path file() {
		return Config.dir().resolve("gaps.json");
	}

	public static synchronized void load() {
		try {
			if (!Files.exists(file())) return;
			Map<String, Gap> m = GSON.fromJson(Files.readString(file(), StandardCharsets.UTF_8),
				new TypeToken<LinkedHashMap<String, Gap>>() {}.getType());
			if (m != null) map = m;
			map.values().removeIf(g -> Sanitizer.isAd(g.question) || Sanitizer.isSuspicious(g.question)); // старая реклама
			save();
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось прочитать gaps.json: {}", e.toString());
		}
	}

	private static void save() {
		try {
			Files.writeString(file(), GSON.toJson(map), StandardCharsets.UTF_8);
		} catch (Exception e) {
			AiHelperClient.LOG.warn("Не удалось сохранить gaps.json: {}", e.toString());
		}
	}

	public static synchronized void add(String question) {
		String key = Knowledge.normalize(question);
		if (key.isEmpty() || Sanitizer.isAd(question) || Sanitizer.isSuspicious(question)) return;
		Gap g = map.computeIfAbsent(key, k -> new Gap());
		g.question = question;
		g.count++;
		g.last = System.currentTimeMillis();
		if (map.size() > 300) { // выкидываем самые редкие и старые
			String drop = map.entrySet().stream().min(Comparator.comparingInt((Map.Entry<String, Gap> e) -> e.getValue().count)
				.thenComparingLong(e -> e.getValue().last)).get().getKey();
			map.remove(drop);
		}
		save();
	}

	public static synchronized void remove(String question) {
		if (map.remove(Knowledge.normalize(question)) != null) save();
	}

	public static synchronized void clear() {
		map.clear();
		save();
	}

	public static synchronized List<Gap> top() {
		List<Gap> list = new ArrayList<>(map.values());
		list.sort(Comparator.comparingInt((Gap g) -> g.count).reversed().thenComparing(Comparator.comparingLong((Gap g) -> g.last).reversed()));
		return list;
	}
}
