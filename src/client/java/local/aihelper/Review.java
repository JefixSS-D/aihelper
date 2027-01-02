package local.aihelper;

import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Окно выбора ответов: у каждого вопроса несколько вариантов (из базы, от разных нейросетей, от ИИ), вы выбираете нужный. */
public final class Review {
	/** base = этот вариант уже лежит в базе. */
	public record Variant(String source, String text, boolean base) {}

	public static final class Item {
		public final String question;
		public final List<Variant> variants = new ArrayList<>();
		/** Индекс выбранного варианта, -1 = пропустить (в базу не писать). */
		public int selected;
		public boolean generating;

		Item(String question) {
			this.question = question;
		}

		public Variant chosen() {
			return selected >= 0 && selected < variants.size() ? variants.get(selected) : null;
		}
	}

	public static final List<Item> ITEMS = new ArrayList<>();
	private static int imports = 0;

	private Review() {}

	public static int nextImportNumber() {
		return imports + 1;
	}

	private static Item find(String question) {
		String key = Knowledge.normalize(question);
		for (Item i : ITEMS) if (Knowledge.normalize(i.question).equals(key)) return i;
		return null;
	}

	private static String currentAnswer(String question) {
		String key = Knowledge.normalize(question);
		for (String[] p : Knowledge.pairs()) if (Knowledge.normalize(p[0]).equals(key)) return p[1];
		return null;
	}

	/** Добавляет ответы из источника. Возвращает число вопросов, по которым теперь есть что выбирать. */
	public static int addPairs(String source, List<String[]> pairs) {
		imports++;
		int touched = 0;
		for (String[] p : pairs) {
			String q = p[0].replaceAll("\\s+", " ").trim();
			String a = p[1].replaceAll("\\s+", " ").trim();
			if (q.isEmpty() || a.isEmpty()) continue;
			Item item = find(q);
			if (item == null) {
				String base = currentAnswer(q);
				if (base != null && Knowledge.normalize(base).equals(Knowledge.normalize(a))) continue; // в базе уже так же
				item = new Item(q);
				if (base != null) item.variants.add(new Variant("В базе сейчас", base, true));
				ITEMS.add(item);
			}
			boolean duplicate = false;
			for (Variant v : item.variants) if (Knowledge.normalize(v.text()).equals(Knowledge.normalize(a))) duplicate = true;
			if (duplicate) continue;
			item.variants.add(new Variant(source, a, false));
			touched++;
		}
		return touched;
	}

	/** Кладёт в окно ВСЮ базу: у каждого вопроса один вариант (текущий ответ), к нему можно докидывать свои. */
	public static int loadBase() {
		int n = 0;
		for (String[] p : Knowledge.pairs()) {
			if (find(p[0]) != null) continue;
			Item item = new Item(p[0]);
			item.variants.add(new Variant("В базе сейчас", p[1], true));
			ITEMS.add(item);
			n++;
		}
		return n;
	}

	/** Ответы, которые ИИ уже дал игрокам в чате и которые отличаются от базы. */
	public static int addAiAnswers() {
		int n = 0;
		for (ChatListener.Entry e : ChatListener.LOG) {
			if (e.answer.isEmpty() || e.status == ChatListener.Status.ERROR || e.status == ChatListener.Status.BLOCKED
				|| e.status == ChatListener.Status.CLARIFY) continue;
			String base = currentAnswer(e.question);
			if (base != null && Knowledge.normalize(base).equals(Knowledge.normalize(e.answer))) continue;
			Item item = find(e.question);
			if (item == null) {
				item = new Item(e.question);
				if (base != null) item.variants.add(new Variant("В базе сейчас", base, true));
				ITEMS.add(item);
			}
			boolean duplicate = false;
			for (Variant v : item.variants) if (Knowledge.normalize(v.text()).equals(Knowledge.normalize(e.answer))) duplicate = true;
			if (duplicate) continue;
			item.variants.add(new Variant("ИИ в чате", e.answer, false));
			n++;
		}
		return n;
	}

	/** Предложения из «Обучения» (вики, ответы игроков) переезжают сюда как варианты. */
	public static int addProposals() {
		int n = 0;
		for (Learner.Proposal p : new ArrayList<>(Learner.PENDING)) {
			if (p.question().isEmpty() || !p.options().isEmpty()) continue;
			Item item = find(p.question());
			if (item == null) {
				item = new Item(p.question());
				String base = currentAnswer(p.question());
				if (base != null) item.variants.add(new Variant("В базе сейчас", base, true));
				ITEMS.add(item);
			}
			boolean duplicate = false;
			for (Variant v : item.variants) if (Knowledge.normalize(v.text()).equals(Knowledge.normalize(p.answer()))) duplicate = true;
			Learner.PENDING.remove(p);
			if (duplicate) continue;
			item.variants.add(new Variant(p.source().startsWith("вики") ? "Вики" : "Игрок", p.answer(), false));
			n++;
		}
		return n;
	}

	public static int selectedCount() {
		int n = 0;
		for (Item i : ITEMS) {
			Variant v = i.chosen();
			if (v != null && !v.base()) n++;
		}
		return n;
	}

	/** Записывает выбранные варианты одним действием. Возвращает число изменённых записей. */
	public static int apply() throws IOException {
		List<String[]> write = new ArrayList<>();
		for (Item i : ITEMS) {
			Variant v = i.chosen();
			if (v != null && !v.base()) write.add(new String[] {i.question, v.text()});
		}
		int changed = Knowledge.setAll(write);
		for (int k = 0; k < changed; k++) Stats.learned();
		ITEMS.removeIf(i -> {
			Variant v = i.chosen();
			return v != null && !v.base();
		});
		return changed;
	}

	public static void clear() {
		ITEMS.clear();
	}

	/** Свой вариант (правка) добавляется и сразу выбирается. */
	public static void addCustom(Item item, String text) {
		String t = text.replaceAll("\\s+", " ").trim();
		if (t.isEmpty()) return;
		item.variants.add(new Variant("Моя правка", t, false));
		item.selected = item.variants.size() - 1;
	}

	/** Просит ИИ написать ещё вариант выбранного ответа: короче, подробнее или другими словами. */
	public static void generate(Item item, String style, Consumer<String> done) {
		Variant base = item.chosen() != null ? item.chosen() : item.variants.get(0);
		int max = Config.get().max_answer_chars;
		String how = switch (style) {
			case "short" -> "Сократи ответ, сохранив все команды, цифры, цены и условия.";
			case "long" -> "Сделай ответ подробнее, но только за счёт фактов из базы ниже, ничего не выдумывай.";
			default -> "Перепиши ответ другими словами, смысл и все факты сохрани.";
		};
		item.generating = true;
		String system = how + " Ответ не длиннее " + max + " символов, по-русски, обычным дефисом, без эмодзи, "
			+ "начинается с повтора темы вопроса. Верни только текст ответа.\n\nБАЗА:\n" + Knowledge.relevant(Knowledge.pairsText(), item.question, 10);
		AiClient.chat(system, "Вопрос: " + item.question + "\nОтвет: " + base.text()).whenComplete((raw, err) ->
			Minecraft.getInstance().execute(() -> {
				item.generating = false;
				if (err != null) {
					done.accept("Ошибка: " + (err.getCause() != null ? err.getCause().getMessage() : err.getMessage()));
					return;
				}
				String text = raw.strip();
				if (text.length() > max) text = text.substring(0, max).strip();
				String label = style.equals("short") ? "ИИ: короче" : style.equals("long") ? "ИИ: подробнее" : "ИИ: иначе";
				item.variants.add(new Variant(label, text, false));
				done.accept("Добавлен вариант: " + label);
			}));
	}
}
