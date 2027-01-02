package local.aihelper;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Копия базы, статистики и настроек в один zip. Ключи и токены в копию не попадают. */
public final class Backup {
	private static final Set<String> SECRETS = Set.of("providers", "api_key", "api_key2", "tg_token", "tg_chat");

	private Backup() {}

	private static Path dir() {
		return Config.dir().resolve("backups");
	}

	/** Возвращает путь к созданному файлу. */
	public static Path create() throws IOException {
		Files.createDirectories(dir());
		Config.save();
		Path zip = dir().resolve("backup-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".zip");
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip), StandardCharsets.UTF_8)) {
			put(out, "knowledge.txt", Config.dir().resolve("knowledge.txt"));
			put(out, "stats.json", Config.dir().resolve("stats.json"));
			put(out, "gaps.json", Config.dir().resolve("gaps.json"));
			Path cfg = Config.dir().resolve("config.json");
			if (Files.exists(cfg)) {
				JsonObject json = JsonParser.parseString(Files.readString(cfg, StandardCharsets.UTF_8)).getAsJsonObject();
				for (String key : SECRETS) json.remove(key);
				out.putNextEntry(new ZipEntry("config.json"));
				out.write(json.toString().getBytes(StandardCharsets.UTF_8));
				out.closeEntry();
			}
		}
		return zip;
	}

	private static void put(ZipOutputStream out, String name, Path file) throws IOException {
		if (!Files.exists(file)) return;
		out.putNextEntry(new ZipEntry(name));
		Files.copy(file, out);
		out.closeEntry();
	}

	/** Восстанавливает из последней копии. Ваши ключи и токены остаются на месте. */
	public static String restoreLatest() throws IOException {
		if (!Files.isDirectory(dir())) return null;
		Path latest;
		try (var list = Files.list(dir())) {
			latest = list.filter(p -> p.getFileName().toString().endsWith(".zip")).max(Comparator.comparing(Path::getFileName)).orElse(null);
		}
		if (latest == null) return null;
		Path cfgFile = Config.dir().resolve("config.json");
		JsonObject current = Files.exists(cfgFile) ? JsonParser.parseString(Files.readString(cfgFile, StandardCharsets.UTF_8)).getAsJsonObject() : new JsonObject();
		try (ZipInputStream in = new ZipInputStream(Files.newInputStream(latest), StandardCharsets.UTF_8)) {
			ZipEntry e;
			while ((e = in.getNextEntry()) != null) {
				String name = e.getName();
				byte[] data = readAll(in);
				if (name.equals("config.json")) {
					JsonObject restored = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
					for (String key : SECRETS) if (current.has(key)) restored.add(key, current.get(key));
					Files.writeString(cfgFile, restored.toString(), StandardCharsets.UTF_8);
				} else if (name.equals("knowledge.txt") || name.equals("stats.json") || name.equals("gaps.json")) {
					Files.write(Config.dir().resolve(name), data);
				}
			}
		}
		Config.load();
		Knowledge.load();
		Stats.load();
		Gaps.load();
		return latest.getFileName().toString();
	}

	private static byte[] readAll(InputStream in) throws IOException {
		return in.readAllBytes();
	}
}
