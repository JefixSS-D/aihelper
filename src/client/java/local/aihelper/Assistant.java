package local.aihelper;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Два чата с ИИ: CHAT - просто общение, EDITOR - правки базы знаний и правил. */
public final class Assistant {
	public enum Mode { CHAT, EDITOR }

	public record Message(boolean mine, String text) {}

	private static final Map<Mode, List<Message>> HISTORY = new EnumMap<>(Mode.class);
	private static final Map<Mode, Boolean> BUSY = new EnumMap<>(Mode.class);

	private Assistant() {}

	public static List<Message> history(Mode mode) {
		return HISTORY.computeIfAbsent(mode, m -> new ArrayList<>());
	}

	public static boolean thinking(Mode mode) {
		return BUSY.getOrDefault(mode, false);
	}

	public static void send(Mode mode, String text) {
		send(mode, text, null);
	}

	/** after получает текст ответа (нужно Telegram-боту). */
	public static void send(Mode mode, String text, Consumer<String> after) {
		if (thinking(mode) || text.isBlank()) return;
		List<Message> history = history(mode);
		StringBuilder dialog = new StringBuilder();
		for (int i = Math.max(0, history.size() - 8); i < history.size(); i++) {
			Message m = history.get(i);
			dialog.append(m.mine() ? "Стафф: " : "ИИ: ").append(m.text()).append('\n');
		}
		history.add(new Message(true, text));
		BUSY.put(mode, true);

		String relevant = Knowledge.forPrompt(dialog + text);
		String system = mode == Mode.CHAT
			? "Ты помощник стаффа игрового сервера Minecraft. Просто общаешься со стаффом по-русски: отвечаешь на вопросы про сервер, "
				+ "советуешь, объясняешь. Опирайся на базу знаний ниже, ничего не выдумывай, если не знаешь - скажи об этом. "
				+ "Базу ты здесь не меняешь: для правок есть отдельный редактор.\n\nПОДХОДЯЩИЕ ЗАПИСИ БАЗЫ:\n" + relevant
			: "Ты редактор базы знаний помощника стаффа игрового сервера. Меняй базу только по просьбе стаффа, ничего не выдумывай, "
				+ "делай минимум правок: не больше 3 и без пересказов одного и того же вопроса разными словами. "
				+ "Верни только JSON: {\"reply\": короткий ответ стаффу, \"edits\": [{\"op\": \"set\"|\"delete\"|\"rule\", "
				+ "\"q\": вопрос, \"a\": ответ или текст правила}]}. set - добавить или заменить ответ на вопрос, "
				+ "delete - удалить вопрос, rule - правило поведения. Если менять нечего, edits пустой.\n\n"
				+ "ПРАВИЛА:\n" + Config.get().ai_rules + "\n\nПОДХОДЯЩИЕ ЗАПИСИ БАЗЫ:\n" + relevant;

		AiClient.chat(system, dialog + "Стафф: " + text, mode == Mode.EDITOR ? 2000 : 0)
			.whenComplete((raw, err) -> Minecraft.getInstance().execute(() -> {
				BUSY.put(mode, false);
				String reply;
				if (err != null) {
					Throwable t = err.getCause() != null ? err.getCause() : err;
					reply = "Ошибка: " + t.getMessage();
					Toasts.add(Toasts.Kind.ERROR, "Ошибка API", String.valueOf(t.getMessage()), 0xFFF0666A);
				} else {
					reply = mode == Mode.CHAT ? raw.strip() : apply(raw);
				}
				history.add(new Message(false, reply));
				if (after != null) after.accept(reply);
			}));
	}

	private static String apply(String raw) {
		JsonObject json = Learner.parse(raw);
		if (json == null || !json.has("reply")) {
			return "Не получилось разобрать ответ ИИ (возможно, он оборвался). Ничего не изменено. Повторите запрос короче.";
		}
		StringBuilder out = new StringBuilder(json.get("reply").getAsString());
		JsonArray edits = json.has("edits") && json.get("edits").isJsonArray() ? json.getAsJsonArray("edits") : null;
		for (int i = 0; edits != null && i < Math.min(edits.size(), 5); i++) {
			try {
				JsonObject e = edits.get(i).getAsJsonObject();
				String op = e.get("op").getAsString();
				if (op.equals("rule")) {
					Config cfg = Config.get();
					cfg.ai_rules = (cfg.ai_rules + "\n" + e.get("a").getAsString()).strip();
					Config.save();
					out.append("\n[новое правило] ").append(e.get("a").getAsString());
				} else if (op.equals("delete")) {
					boolean ok = Knowledge.delete(e.get("q").getAsString());
					out.append(ok ? "\n[удалено] " : "\n[не найдено] ").append(e.get("q").getAsString());
				} else if (op.equals("set")) {
					if (Knowledge.set(e.get("q").getAsString(), e.get("a").getAsString())) Stats.learned();
					out.append("\n[записано] ").append(e.get("q").getAsString()).append(" -> ").append(e.get("a").getAsString());
				}
			} catch (Exception ex) {
				out.append("\n[правка не применена: ").append(ex.getMessage()).append(']');
			}
		}
		return out.toString();
	}
}
