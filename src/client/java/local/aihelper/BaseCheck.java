package local.aihelper;

import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Поиск повторов, противоречий и слишком длинных ответов в базе знаний. */
public final class BaseCheck {
	public enum Type { DUPLICATE, CONFLICT, TOO_LONG }

	public record Issue(Type type, String q, String a, String otherQ, String otherA) {
		public String describe() {
			return switch (type) {
				case DUPLICATE -> "Повтор вопроса. Ответ 1: " + a + " Ответ 2: " + otherA;
				case CONFLICT -> "Похожие вопросы с разными ответами. «" + otherQ + "»: " + otherA;
				case TOO_LONG -> "Ответ длиннее лимита (" + a.length() + " из " + Config.get().max_answer_chars + " симв.)";
			};
		}
	}

	private BaseCheck() {}

	public static List<Issue> run() {
		List<String[]> pairs = Knowledge.pairs();
		int max = Config.get().max_answer_chars;
		List<Issue> out = new ArrayList<>();
		Map<String, String[]> seen = new HashMap<>();
		for (String[] p : pairs) {
			String key = Knowledge.normalize(p[0]);
			String[] first = seen.putIfAbsent(key, p);
			if (first != null) out.add(new Issue(Type.DUPLICATE, p[0], p[1], first[0], first[1]));
			if (p[1].length() > max) out.add(new Issue(Type.TOO_LONG, p[0], p[1], "", ""));
		}
		for (int i = 0; i < pairs.size(); i++) {
			for (int j = i + 1; j < pairs.size(); j++) {
				String[] a = pairs.get(i);
				String[] b = pairs.get(j);
				if (Knowledge.normalize(a[0]).equals(Knowledge.normalize(b[0]))) continue;
				if (firstWord(a[0]).equals(firstWord(b[0])) && Knowledge.similarity(a[0], b[0]) >= 0.9 && !Knowledge.normalize(a[1]).equals(Knowledge.normalize(b[1]))) {
					out.add(new Issue(Type.CONFLICT, a[0], a[1], b[0], b[1]));
				}
			}
		}
		return out;
	}

	private static String firstWord(String q) {
		String n = Knowledge.normalize(q);
		int i = n.indexOf(' ');
		return i < 0 ? n : n.substring(0, i);
	}

	/** Просит ИИ сократить ответ и кладёт результат в «Обучение» на подтверждение. */
	public static void shorten(String question, String answer) {
		int max = Config.get().max_answer_chars;
		AiClient.chat("Сократи ответ до " + max + " символов. Сохрани все команды, цифры, цены и условия, ничего не выдумывай. "
				+ "Верни только текст ответа, без пояснений.", answer)
			.whenComplete((raw, err) -> Minecraft.getInstance().execute(() -> {
				if (err != null) {
					Toasts.add(Toasts.Kind.ERROR, "Не удалось сократить", String.valueOf(err.getMessage()), 0xFFF0666A);
					return;
				}
				String text = raw.strip();
				if (text.isEmpty() || text.length() > max) {
					Toasts.add(Toasts.Kind.PROBLEM, "Не удалось сократить", "ИИ не уложился в " + max + " символов.", 0xFFE0C040);
					return;
				}
				Learner.PENDING.add(new Learner.Proposal(question, text, "сокращённый длинный ответ"));
				Toasts.add(Toasts.Kind.LEARNING, "Сокращение готово", "Проверьте его во вкладке «Обучение».", 0xFF55D47C);
			}));
	}
}
