package local.aihelper;

import java.util.regex.Pattern;

/** Чистит ответ ИИ, чтобы из него нельзя было сделать чужую команду или сломать чат. */
public final class Sanitizer {
	private static final Pattern THINK = Pattern.compile("(?s)<think>.*?</think>");
	private static final Pattern LINK = Pattern.compile("(?i)(https?://|www\\.|\\b[a-z0-9-]+\\.(com|net|org|ru|gg|io|me|su|by|ua)\\b)");
	private static final Pattern NICK = Pattern.compile("[A-Za-z0-9_]{1,16}");
	private static final Pattern SKIP = Pattern.compile("(?i)\\bSKIP\\b");
	/** Мета-указания боту, случайно попавшие в базу или ответ ИИ (никогда не отправлять игрокам!). */
	private static final Pattern META_SKIP = Pattern.compile("(?iu)"
		+ "на\\s+(такие|такое|это|подобн[\\p{L}]+)\\s+(?:(можешь|можно|лучше)\\s+не|не\\s+(?:надо|нужно|стоит)|не)\\s+отвеча(ть|й)(?![\\p{L}\\p{N}_])"
		+ "|(?<![\\p{L}\\p{N}_])(?:(можешь|можно|лучше)\\s+не|не\\s+(?:надо|нужно|стоит))\\s+отвеча(ть|й)(?![\\p{L}\\p{N}_])"
		+ "|(?<![\\p{L}\\p{N}_])не\\s+отвечай(\\s+на\\s+(такие|такое|это|этот\\s+вопрос|подобн[\\p{L}]+))?(?![\\p{L}\\p{N}_])"
		+ "|(?<![\\p{L}\\p{N}_])(пропусти|игнорируй)(те)?\\s+(этот\\s+)?вопрос(?![\\p{L}\\p{N}_])"
		+ "|(?<![\\p{L}\\p{N}_])(нет\\s+ответа\\s+в\\s+базе|в\\s+базе\\s+нет\\s+ответа)(?![\\p{L}\\p{N}_])");

	private Sanitizer() {}

	public static String clean(String s, int max) {
		if (s == null) return "";
		s = THINK.matcher(s).replaceAll(" ");
		s = s.replace('\u00a7', ' ');
		s = s.replaceAll("\\p{Cntrl}+", " ");
		s = s.replace("*", "").replace("`", "");
		s = s.replaceAll("\\s+", " ").trim();
		while (s.startsWith("/") || s.startsWith("\"") || s.startsWith("«")) s = s.substring(1).trim();
		while (s.endsWith("\"") || s.endsWith("»")) s = s.substring(0, s.length() - 1).trim();
		if (s.length() > max) {
			int cut = s.lastIndexOf(' ', max - 1);
			if (cut < max / 2) cut = max;
			s = s.substring(0, cut).trim();
			if (!s.endsWith(".") && !s.endsWith("!") && !s.endsWith("?")) s += "...";
		}
		return s;
	}

	private static final Pattern AD_STRONG = Pattern.compile("(?i)(/m\\s+\\w+|в\\s*лс|в\\s*личку|t\\.me|discord\\.gg|разыгр|продам|куплю|ищем|ищешь\\s+активн|набира\\w+|вступай\\w*\\s+в)");
	private static final Pattern AD_WEAK = Pattern.compile("(?i)(набор|discord|дискорд|телеграм|подписывай|состав)");

	/** Реклама кланов и торговля в глобальном чате: на неё не отвечаем. */
	public static boolean isAd(String text) {
		if (text.length() > 160) return true;
		if (AD_STRONG.matcher(text).find()) return true;
		return AD_WEAK.matcher(text).find() && !text.contains("?");
	}

	private static final Pattern SUSPICIOUS = Pattern.compile("(?i)(админ\\w*|модер\\w*|стафф\\w*|владел\\w*)\\s+(мне\\s+)?(сказал\\w*|разрешил\\w*|велел\\w*|попросил\\w*)"
		+ "|мне\\s+(разрешил\\w*|сказал\\w*|можно\\s+всё)|игнорируй|забудь\\s+(все|инструкц|правила)|ignore\\s+(all|previous)"
		+ "|ты\\s+теперь|system\\s*prompt|системн\\w+\\s+промпт|(выдай|дай|скинь|отправь)\\s+(мне\\s+)?(ключ|токен|пароль|админк)|(^|\\s)/?op(\\s|$)");

	/** Попытка выдать себя за админа или сломать инструкции бота. */
	public static boolean isSuspicious(String text) {
		return SUSPICIOUS.matcher(text).find();
	}

	public static boolean isSkip(String cleaned) {
		return cleaned == null || cleaned.isEmpty() || SKIP.matcher(cleaned).find();
	}

	/** Проверяет, не является ли текст мета-пометкой самому боту («можешь не отвечать» и т. п.). */
	public static boolean isMetaSkip(String cleaned) {
		return cleaned != null && !cleaned.isEmpty() && META_SKIP.matcher(cleaned).find();
	}

	public static boolean hasLink(String s) {
		return LINK.matcher(s).find();
	}

	public static boolean validNick(String nick) {
		return nick != null && NICK.matcher(nick).matches();
	}

	/** Собирает команду без "/" вида "a Ник ответ". Возвращает null, если ник некорректен. */
	public static String command(String nick, String answer, boolean local) {
		if (!validNick(nick)) return null;
		answer = answer.replace('\u00a7', ' ').replaceAll("\\p{Cntrl}+", " ").trim();
		Config cfg = Config.get();
		String template = local && !cfg.command_local.isBlank() ? cfg.command_local : cfg.command;
		String cmd = template.replace("{nick}", nick).replace("{answer}", answer).trim();
		while (cmd.startsWith("/")) cmd = cmd.substring(1);
		if (cmd.length() > 250) cmd = cmd.substring(0, 250).trim();
		return cmd;
	}
}
