package local.aihelper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Чистая логика проверки обновлений, валидации URL/имён файлов, SHA-256 и безопасной схемы staged update.
 * Не зависит от классов Minecraft/Fabric, чтобы её можно было тестировать отдельно.
 */
public final class UpdateCore {
	public static final String MOD_ID = "aihelper";
	public static final String DEFAULT_REPO = "JefixSS-D/aihelper-releases";
	public static final long MIN_JAR_BYTES = 1024L;
	public static final long MAX_JAR_BYTES = 50L * 1024L * 1024L;
	public static final long MAX_CHECKSUM_BYTES = 64L * 1024L;
	private static final int MAX_ZIP_ENTRIES = 10_000;
	private static final int MAX_MANIFEST_BYTES = 64 * 1024;

	private static final Pattern REPO_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
	private static final Pattern SAFE_JAR_NAME = Pattern.compile("^[A-Za-z0-9._+-]+\\.jar$");
	private static final Pattern HEX64 = Pattern.compile("^[0-9a-fA-F]{64}$");
	private static final Pattern SHA_LINE = Pattern.compile("^([0-9a-fA-F]{64})(?:\\s+[\\s*]?(.+))?$");
	private static final Pattern DIGITS = Pattern.compile("^\\d+$");

	private static final Set<String> ALLOWED_DOWNLOAD_HOSTS = Set.of(
		"github.com",
		"api.github.com",
		"objects.githubusercontent.com",
		"release-assets.githubusercontent.com",
		"github-releases.githubusercontent.com"
	);

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	public record ReleaseInfo(
		String tagName,
		String version,
		String htmlUrl,
		String body,
		AssetInfo jarAsset,
		AssetInfo checksumAsset
	) {}

	public record AssetInfo(
		String name,
		String downloadUrl,
		long size,
		String sha256Digest
	) {}

	public record PendingUpdate(
		String version,
		String file,
		String sha256,
		String targetDir,
		String oldJar,
		String createdAt
	) {}

	private UpdateCore() {}

	public static boolean isValidRepo(String repo) {
		if (repo == null || !REPO_PATTERN.matcher(repo).matches()) return false;
		return !repo.contains("..");
	}

	public static boolean isSafeJarName(String name) {
		if (name == null || name.isBlank() || name.length() > 160) return false;
		if (name.contains("..") || name.contains("/") || name.contains("\\")) return false;
		return SAFE_JAR_NAME.matcher(name).matches();
	}

	public static boolean isInstallableModJarName(String name) {
		if (!isSafeJarName(name)) return false;
		String lower = name.toLowerCase(Locale.ROOT);
		return !lower.contains("-sources") && !lower.contains("-javadoc") && !lower.contains("-dev");
	}

	public static boolean isAllowedDownloadUrl(String rawUrl) {
		if (rawUrl == null || rawUrl.isBlank()) return false;
		try {
			URI uri = URI.create(rawUrl);
			if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
			if (uri.getRawUserInfo() != null) return false;
			String host = uri.getHost();
			if (host == null) return false;
			return ALLOWED_DOWNLOAD_HOSTS.contains(host.toLowerCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	public static boolean isAllowedReleaseUrl(String rawUrl, String repo) {
		if (!isValidRepo(repo) || rawUrl == null || rawUrl.isBlank()) return false;
		if (rawUrl.chars().anyMatch(c -> c <= 0x20 || c == '"' || c == '\'' || c == '`' || c == '<' || c == '>')) {
			return false;
		}
		try {
			URI uri = URI.create(rawUrl);
			if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
			if (uri.getRawUserInfo() != null) return false;
			if (!"github.com".equalsIgnoreCase(uri.getHost())) return false;
			String path = uri.getPath();
			if (path == null) return false;
			String prefix = "/" + repo + "/releases";
			return path.equals(prefix) || path.startsWith(prefix + "/");
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	/** Убирает ведущую 'v' и build-метаданные '+...'. */
	public static String normalizeVersion(String raw) {
		if (raw == null) return "";
		String s = raw.strip();
		if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1).strip();
		int plus = s.indexOf('+');
		if (plus >= 0) s = s.substring(0, plus).strip();
		return s;
	}

	/**
	 * Сравнивает версии в стиле SemVer: >0 если a новее b, <0 если a старее b, 0 если равны.
	 * Поддерживает префиксы 'v', числовые сегменты разной длины (2.10.0 > 2.9.0) и pre-release (-alpha, -beta.1).
	 */
	public static int compareVersions(String a, String b) {
		String na = normalizeVersion(a);
		String nb = normalizeVersion(b);
		if (na.equals(nb)) return 0;

		String coreA = na;
		String preA = "";
		int dashA = na.indexOf('-');
		if (dashA >= 0) {
			coreA = na.substring(0, dashA);
			preA = na.substring(dashA + 1);
		}

		String coreB = nb;
		String preB = "";
		int dashB = nb.indexOf('-');
		if (dashB >= 0) {
			coreB = nb.substring(0, dashB);
			preB = nb.substring(dashB + 1);
		}

		int[] numsA = parseCoreSegments(coreA);
		int[] numsB = parseCoreSegments(coreB);
		if (numsA == null || numsB == null) return na.compareToIgnoreCase(nb);

		int max = Math.max(numsA.length, numsB.length);
		for (int i = 0; i < max; i++) {
			int va = i < numsA.length ? numsA[i] : 0;
			int vb = i < numsB.length ? numsB[i] : 0;
			if (va != vb) return Integer.compare(va, vb);
		}

		if (preA.isEmpty() && preB.isEmpty()) return 0;
		if (preA.isEmpty()) return 1;  // 2.7.0 > 2.7.0-beta.1
		if (preB.isEmpty()) return -1;
		return comparePreRelease(preA, preB);
	}

	private static int[] parseCoreSegments(String core) {
		if (core == null || core.isBlank()) return null;
		String[] parts = core.split("\\.");
		int[] out = new int[parts.length];
		for (int i = 0; i < parts.length; i++) {
			if (!DIGITS.matcher(parts[i]).matches()) return null;
			try {
				out[i] = Integer.parseInt(parts[i]);
			} catch (NumberFormatException e) {
				return null;
			}
		}
		return out;
	}

	private static int comparePreRelease(String a, String b) {
		String[] pa = a.split("\\.");
		String[] pb = b.split("\\.");
		int n = Math.min(pa.length, pb.length);
		for (int i = 0; i < n; i++) {
			String sa = pa[i];
			String sb = pb[i];
			if (sa.equals(sb)) continue;
			boolean da = DIGITS.matcher(sa).matches();
			boolean db = DIGITS.matcher(sb).matches();
			if (da && db) {
				try {
					return Integer.compare(Integer.parseInt(sa), Integer.parseInt(sb));
				} catch (NumberFormatException ignored) {
				}
			}
			if (da) return -1;
			if (db) return 1;
			return sa.compareToIgnoreCase(sb);
		}
		return Integer.compare(pa.length, pb.length);
	}

	/** Разбирает JSON ответа /repos/{owner}/{repo}/releases/latest. Возвращает null для draft/prerelease. */
	public static ReleaseInfo parseRelease(String json, String repo) {
		if (json == null || json.isBlank()) return null;
		JsonObject root = JsonParser.parseString(json).getAsJsonObject();
		if (getBoolean(root, "draft") || getBoolean(root, "prerelease")) return null;
		String tag = getString(root, "tag_name");
		String version = normalizeVersion(tag);
		if (version.isEmpty()) return null;

		String htmlUrl = getString(root, "html_url");
		if (!isAllowedReleaseUrl(htmlUrl, repo)) {
			htmlUrl = "https://github.com/" + repo + "/releases";
		}

		JsonArray assets = root.has("assets") && root.get("assets").isJsonArray()
			? root.getAsJsonArray("assets") : new JsonArray();
		AssetInfo jar = selectJarAsset(assets, version);
		AssetInfo checksum = jar == null ? null : selectChecksumAsset(assets, jar.name());
		String notes = cleanReleaseNotes(getString(root, "body"), 2500);
		return new ReleaseInfo(tag, version, htmlUrl, notes, jar, checksum);
	}

	/** Упрощает Markdown-описание релиза GitHub для аккуратного отображения в интерфейсе Minecraft. */
	public static String cleanReleaseNotes(String raw, int maxChars) {
		if (raw == null || raw.isBlank()) return "";
		String s = raw.replace("\r\n", "\n").replace('\r', '\n');
		s = s.replaceAll("(?s)<!--.*?-->", "");
		StringBuilder out = new StringBuilder();
		boolean prevBlank = false;
		for (String rawLine : s.split("\n")) {
			String line = rawLine.replaceAll("[\\p{Cntrl}&&[^\\t]]", "").trim();
			line = line.replaceAll("^#{1,6}\\s+", "");
			line = line.replace("**", "").replace("`", "");
			line = line.replaceAll("^>\\s*", "");
			if (line.isEmpty()) {
				if (!prevBlank && !out.isEmpty()) {
					out.append('\n');
					prevBlank = true;
				}
				continue;
			}
			prevBlank = false;
			if (!out.isEmpty()) out.append('\n');
			out.append(line);
			if (out.length() >= maxChars) break;
		}
		String result = out.toString().trim();
		if (result.length() > maxChars) {
			int cut = result.lastIndexOf(' ', maxChars - 3);
			result = result.substring(0, cut > maxChars / 2 ? cut : maxChars - 3).trim() + "...";
		}
		return result;
	}

	public static AssetInfo selectJarAsset(JsonArray assets, String version) {
		String norm = normalizeVersion(version).toLowerCase(Locale.ROOT);
		List<AssetInfo> candidates = new ArrayList<>();
		for (JsonElement el : assets) {
			if (!el.isJsonObject()) continue;
			JsonObject o = el.getAsJsonObject();
			String name = getString(o, "name");
			String url = getString(o, "browser_download_url");
			long size = getLong(o, "size", -1L);
			String digest = parseSha256Digest(getString(o, "digest"));
			if (!isInstallableModJarName(name) || !isAllowedDownloadUrl(url)) continue;
			if (size >= 0 && (size < MIN_JAR_BYTES || size > MAX_JAR_BYTES)) continue;
			candidates.add(new AssetInfo(name, url, size, digest));
		}
		if (candidates.isEmpty()) return null;
		String exact = (MOD_ID + "-" + norm + ".jar").toLowerCase(Locale.ROOT);
		String exactV = (MOD_ID + "-v" + norm + ".jar").toLowerCase(Locale.ROOT);
		for (AssetInfo a : candidates) if (a.name().toLowerCase(Locale.ROOT).equals(exact)) return a;
		for (AssetInfo a : candidates) if (a.name().toLowerCase(Locale.ROOT).equals(exactV)) return a;
		for (AssetInfo a : candidates) if (a.name().toLowerCase(Locale.ROOT).startsWith(MOD_ID + "-")) return a;
		return candidates.size() == 1 ? candidates.get(0) : null;
	}

	public static AssetInfo selectChecksumAsset(JsonArray assets, String jarName) {
		String wanted = (jarName + ".sha256").toLowerCase(Locale.ROOT);
		AssetInfo fallback = null;
		for (JsonElement el : assets) {
			if (!el.isJsonObject()) continue;
			JsonObject o = el.getAsJsonObject();
			String name = getString(o, "name");
			String url = getString(o, "browser_download_url");
			long size = getLong(o, "size", -1L);
			if (!isAllowedDownloadUrl(url) || (size >= 0 && size > MAX_CHECKSUM_BYTES)) continue;
			String lower = name.toLowerCase(Locale.ROOT);
			if (lower.equals(wanted)) return new AssetInfo(name, url, size, null);
			if (lower.equals("sha256sums.txt") || lower.equals("sha256sums")) {
				fallback = new AssetInfo(name, url, size, null);
			}
		}
		return fallback;
	}

	/** Извлекает SHA-256 из поля GitHub Releases API asset.digest ("sha256:<64 hex>"). */
	public static String parseSha256Digest(String digest) {
		if (digest == null || digest.isBlank()) return null;
		String s = digest.strip();
		if (s.regionMatches(true, 0, "sha256:", 0, 7)) {
			s = s.substring(7).strip();
		}
		return HEX64.matcher(s).matches() ? s.toLowerCase(Locale.ROOT) : null;
	}

	/** Разбирает файл .sha256 или SHA256SUMS.txt для конкретного имени JAR. */
	public static String parseSha256Text(String text, String jarName) {
		if (text == null || text.isBlank()) return null;
		String firstBare = null;
		String[] lines = text.split("\\r?\\n");
		int nonEmpty = 0;
		for (String rawLine : lines) {
			String line = rawLine.strip();
			if (line.isEmpty() || line.startsWith("#")) continue;
			nonEmpty++;
			Matcher m = SHA_LINE.matcher(line);
			if (!m.matches()) continue;
			String hash = m.group(1).toLowerCase(Locale.ROOT);
			String file = m.group(2);
			if (file == null || file.isBlank()) {
				if (firstBare == null) firstBare = hash;
			} else {
				String cleanFile = file.strip();
				if (cleanFile.startsWith("*")) cleanFile = cleanFile.substring(1);
				int slash = Math.max(cleanFile.lastIndexOf('/'), cleanFile.lastIndexOf('\\'));
				if (slash >= 0) cleanFile = cleanFile.substring(slash + 1);
				if (jarName != null && cleanFile.equalsIgnoreCase(jarName)) return hash;
			}
		}
		return nonEmpty == 1 ? firstBare : null;
	}

	/** Сверяет digest и companion-файл: если оба заданы, они обязаны совпасть; если нет ни одного - null. */
	public static String resolveExpectedSha256(String digestHash, String checksumFileHash) {
		String d = digestHash == null ? null : digestHash.toLowerCase(Locale.ROOT);
		String f = checksumFileHash == null ? null : checksumFileHash.toLowerCase(Locale.ROOT);
		if (d != null && f != null) return constantTimeEqualsHex(d, f) ? d : null;
		return d != null ? d : f;
	}

	public static boolean constantTimeEqualsHex(String a, String b) {
		if (a == null || b == null || !HEX64.matcher(a).matches() || !HEX64.matcher(b).matches()) return false;
		return MessageDigest.isEqual(
			HexFormat.of().parseHex(a.toLowerCase(Locale.ROOT)),
			HexFormat.of().parseHex(b.toLowerCase(Locale.ROOT))
		);
	}

	public static String sha256Hex(Path file) throws IOException {
		MessageDigest md;
		try {
			md = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
		byte[] buf = new byte[16 * 1024];
		try (InputStream in = Files.newInputStream(file)) {
			int read;
			while ((read = in.read(buf)) >= 0) {
				if (read > 0) md.update(buf, 0, read);
			}
		}
		return HexFormat.of().formatHex(md.digest());
	}

	/**
	 * Проверяет размер, SHA-256, целостность ZIP/JAR, отсутствие path-traversal записей,
	 * наличие классов мода и корректный fabric.mod.json (id + version). Возвращает null при успехе или текст ошибки.
	 */
	public static String verifyJar(Path jarPath, String expectedModId, String expectedVersion, String expectedSha256) {
		if (jarPath == null || !Files.isRegularFile(jarPath)) return "файл JAR не найден";
		if (expectedSha256 == null || !HEX64.matcher(expectedSha256).matches()) {
			return "отсутствует контрольная сумма SHA-256";
		}
		try {
			long size = Files.size(jarPath);
			if (size < MIN_JAR_BYTES || size > MAX_JAR_BYTES) {
				return "недопустимый размер JAR: " + size + " байт";
			}
			String actualSha = sha256Hex(jarPath);
			if (!constantTimeEqualsHex(actualSha, expectedSha256)) {
				return "не совпал SHA-256 (ожидался " + shortHash(expectedSha256) + ", получен " + shortHash(actualSha) + ")";
			}
			boolean hasClasses = false;
			String manifestJson = null;
			try (ZipFile zip = new ZipFile(jarPath.toFile(), StandardCharsets.UTF_8)) {
				Enumeration<? extends ZipEntry> entries = zip.entries();
				int count = 0;
				while (entries.hasMoreElements()) {
					if (++count > MAX_ZIP_ENTRIES) return "слишком много файлов в архиве JAR";
					ZipEntry entry = entries.nextElement();
					String name = entry.getName();
					if (!isSafeZipEntry(name)) return "небезопасный путь внутри JAR: " + name;
					if (name.startsWith("local/" + expectedModId + "/") && name.endsWith(".class")) hasClasses = true;
					if (name.equals("fabric.mod.json")) {
						try (InputStream in = zip.getInputStream(entry)) {
							byte[] data = in.readNBytes(MAX_MANIFEST_BYTES + 1);
							if (data.length > MAX_MANIFEST_BYTES) return "слишком большой fabric.mod.json";
							manifestJson = new String(data, StandardCharsets.UTF_8);
						}
					}
					if (!entry.isDirectory()) {
						// Быстрое чтение конца потока проверяет CRC архива для каждой записи.
						try (InputStream in = zip.getInputStream(entry)) {
							byte[] buf = new byte[8192];
							while (in.read(buf) >= 0) {
								// verify CRC32
							}
						}
					}
				}
			}
			if (manifestJson == null) return "в JAR отсутствует fabric.mod.json";
			if (!hasClasses) return "в JAR отсутствуют классы мода";
			JsonObject mod = JsonParser.parseString(manifestJson).getAsJsonObject();
			String id = getString(mod, "id");
			String ver = getString(mod, "version");
			if (!expectedModId.equals(id)) return "неверный id мода в JAR: " + id;
			if (expectedVersion != null && !expectedVersion.isBlank() && compareVersions(ver, expectedVersion) != 0) {
				return "версия в JAR (" + ver + ") не совпадает с релизом (" + expectedVersion + ")";
			}
			return null;
		} catch (Exception e) {
			return "повреждённый JAR: " + e.getMessage();
		}
	}

	private static boolean isSafeZipEntry(String name) {
		if (name == null || name.isEmpty()) return false;
		if (name.startsWith("/") || name.startsWith("\\") || name.indexOf(':') >= 0) return false;
		String normalized = name.replace('\\', '/');
		for (String part : normalized.split("/")) {
			if ("..".equals(part)) return false;
		}
		return true;
	}

	public static String shortHash(String hash) {
		if (hash == null || hash.length() < 12) return String.valueOf(hash);
		return hash.substring(0, 12);
	}

	public static void moveAtomically(Path source, Path target) throws IOException {
		Files.createDirectories(target.getParent());
		try {
			Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	public static void writePendingAtomic(Path pendingFile, PendingUpdate pending) throws IOException {
		Files.createDirectories(pendingFile.getParent());
		Path tmp = pendingFile.resolveSibling(pendingFile.getFileName().toString() + ".tmp");
		Files.writeString(tmp, GSON.toJson(pending), StandardCharsets.UTF_8);
		moveAtomically(tmp, pendingFile);
	}

	public static PendingUpdate readPending(Path pendingFile) {
		try {
			if (!Files.isRegularFile(pendingFile)) return null;
			PendingUpdate p = GSON.fromJson(Files.readString(pendingFile, StandardCharsets.UTF_8), PendingUpdate.class);
			if (p == null) return null;
			if (!isInstallableModJarName(p.file()) || !isSafeJarName(p.oldJar())) return null;
			if (p.version() == null || normalizeVersion(p.version()).isEmpty()) return null;
			if (p.sha256() == null || !HEX64.matcher(p.sha256()).matches()) return null;
			if (p.targetDir() == null || p.targetDir().isBlank()) return null;
			return p;
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * Доверенный статический POSIX-скрипт: ждёт завершения PID Minecraft, повторно проверяет SHA-256,
	 * копирует новый JAR, убирает старый в rollback/ и при любой ошибке откатывает изменения.
	 * Никакого запуска скачанного JAR не происходит; все пути передаются через переменные окружения.
	 */
	public static String posixApplyScript() {
		return """
			#!/bin/sh
			set -eu

			log() {
			  printf '%s %s\\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || echo '-')" "$1" >> "$AIHELPER_LOG_FILE" 2>/dev/null || true
			}

			calc_sha256() {
			  if command -v sha256sum >/dev/null 2>&1; then
			    sha256sum "$1" | awk '{print tolower($1)}'
			  elif command -v shasum >/dev/null 2>&1; then
			    shasum -a 256 "$1" | awk '{print tolower($1)}'
			  else
			    echo ""
			  fi
			}

			expected="$(printf '%s' "$AIHELPER_EXPECTED_SHA" | tr '[:upper:]' '[:lower:]')"
			target_tmp="$AIHELPER_MODS_DIR/$AIHELPER_NEW_NAME.part"
			target_jar="$AIHELPER_MODS_DIR/$AIHELPER_NEW_NAME"
			old_jar="$AIHELPER_MODS_DIR/$AIHELPER_OLD_NAME"
			rollback_jar=""

			i=0
			while [ "$i" -lt 120 ]; do
			  if ! kill -0 "$AIHELPER_PID" 2>/dev/null; then
			    break
			  fi
			  sleep 1
			  i=$((i + 1))
			done
			if kill -0 "$AIHELPER_PID" 2>/dev/null; then
			  log "FAIL timeout waiting for PID $AIHELPER_PID"
			  exit 1
			fi

			if [ ! -f "$AIHELPER_STAGED_JAR" ]; then
			  log "FAIL staged jar missing"
			  exit 1
			fi

			actual="$(calc_sha256 "$AIHELPER_STAGED_JAR")"
			if [ -z "$actual" ] || [ "$actual" != "$expected" ]; then
			  log "FAIL staged sha256 mismatch"
			  rm -f "$target_tmp"
			  exit 1
			fi

			mkdir -p "$AIHELPER_ROLLBACK_DIR"
			rm -f "$target_tmp"
			if ! cp "$AIHELPER_STAGED_JAR" "$target_tmp"; then
			  log "FAIL copy to temp jar failed"
			  rm -f "$target_tmp"
			  exit 1
			fi

			tmp_sha="$(calc_sha256 "$target_tmp")"
			if [ "$tmp_sha" != "$expected" ]; then
			  log "FAIL copied temp sha256 mismatch"
			  rm -f "$target_tmp"
			  exit 1
			fi

			if [ -f "$old_jar" ]; then
			  stamp="$(date -u '+%Y%m%d%H%M%S' 2>/dev/null || echo 'bak')"
			  rollback_jar="$AIHELPER_ROLLBACK_DIR/$AIHELPER_OLD_NAME"
			  if [ -e "$rollback_jar" ]; then
			    rollback_jar="$AIHELPER_ROLLBACK_DIR/$AIHELPER_OLD_NAME.$stamp.bak"
			  fi
			  if ! mv "$old_jar" "$rollback_jar"; then
			    log "FAIL move old jar to rollback failed"
			    rm -f "$target_tmp"
			    exit 1
			  fi
			fi

			if ! mv -f "$target_tmp" "$target_jar"; then
			  log "FAIL move new jar into mods failed; restoring rollback"
			  rm -f "$target_tmp"
			  if [ -n "$rollback_jar" ] && [ -f "$rollback_jar" ]; then
			    mv -f "$rollback_jar" "$old_jar" || true
			  fi
			  exit 1
			fi

			final_sha="$(calc_sha256 "$target_jar")"
			if [ "$final_sha" != "$expected" ]; then
			  log "FAIL final sha256 mismatch; restoring rollback"
			  rm -f "$target_jar"
			  if [ -n "$rollback_jar" ] && [ -f "$rollback_jar" ]; then
			    mv -f "$rollback_jar" "$old_jar" || true
			  fi
			  exit 1
			fi

			rm -f "$AIHELPER_PENDING_FILE" "$AIHELPER_STAGED_JAR"
			log "OK installed $AIHELPER_NEW_NAME (rollback: ${rollback_jar:-none})"
			""";
	}

	/**
	 * Доверенный статический PowerShell-скрипт для Windows.
	 * Использует только переменные окружения и -LiteralPath; не запускает скачанный JAR.
	 */
	public static String windowsApplyScript() {
		return """
			$ErrorActionPreference = 'Stop'
			$targetPid = [int]$env:AIHELPER_PID
			$stagedJar = $env:AIHELPER_STAGED_JAR
			$modsDir = $env:AIHELPER_MODS_DIR
			$newName = $env:AIHELPER_NEW_NAME
			$oldName = $env:AIHELPER_OLD_NAME
			$expected = $env:AIHELPER_EXPECTED_SHA.ToLowerInvariant()
			$pendingFile = $env:AIHELPER_PENDING_FILE
			$rollbackDir = $env:AIHELPER_ROLLBACK_DIR
			$logFile = $env:AIHELPER_LOG_FILE

			function Write-Log([string]$msg) {
			    $ts = [DateTime]::UtcNow.ToString('o')
			    Add-Content -LiteralPath $logFile -Value "$ts $msg" -Encoding UTF8 -ErrorAction SilentlyContinue
			}

			$targetTmp = Join-Path $modsDir ($newName + '.part')
			$targetJar = Join-Path $modsDir $newName
			$oldJar = Join-Path $modsDir $oldName
			$rollbackJar = $null

			try {
			    $deadline = (Get-Date).AddSeconds(120)
			    while ((Get-Date) -lt $deadline) {
			        if (-not (Get-Process -Id $targetPid -ErrorAction SilentlyContinue)) { break }
			        Start-Sleep -Milliseconds 500
			    }
			    if (Get-Process -Id $targetPid -ErrorAction SilentlyContinue) {
			        Write-Log "FAIL timeout waiting for PID $targetPid"
			        exit 1
			    }
			    if (-not (Test-Path -LiteralPath $stagedJar -PathType Leaf)) {
			        Write-Log "FAIL staged jar missing"
			        exit 1
			    }
			    $actual = (Get-FileHash -LiteralPath $stagedJar -Algorithm SHA256).Hash.ToLowerInvariant()
			    if ($actual -ne $expected) {
			        Write-Log "FAIL staged sha256 mismatch"
			        exit 1
			    }
			    New-Item -ItemType Directory -Force -Path $rollbackDir | Out-Null
			    if (Test-Path -LiteralPath $targetTmp) { Remove-Item -LiteralPath $targetTmp -Force }
			    Copy-Item -LiteralPath $stagedJar -Destination $targetTmp -Force
			    $tmpSha = (Get-FileHash -LiteralPath $targetTmp -Algorithm SHA256).Hash.ToLowerInvariant()
			    if ($tmpSha -ne $expected) {
			        Remove-Item -LiteralPath $targetTmp -Force -ErrorAction SilentlyContinue
			        Write-Log "FAIL copied temp sha256 mismatch"
			        exit 1
			    }
			    if (Test-Path -LiteralPath $oldJar -PathType Leaf) {
			        $rollbackJar = Join-Path $rollbackDir $oldName
			        if (Test-Path -LiteralPath $rollbackJar) {
			            $stamp = [DateTime]::UtcNow.ToString('yyyyMMddHHmmss')
			            $rollbackJar = Join-Path $rollbackDir ($oldName + '.' + $stamp + '.bak')
			        }
			        Move-Item -LiteralPath $oldJar -Destination $rollbackJar -Force
			    }
			    Move-Item -LiteralPath $targetTmp -Destination $targetJar -Force
			    $finalSha = (Get-FileHash -LiteralPath $targetJar -Algorithm SHA256).Hash.ToLowerInvariant()
			    if ($finalSha -ne $expected) {
			        Remove-Item -LiteralPath $targetJar -Force -ErrorAction SilentlyContinue
			        if ($rollbackJar -and (Test-Path -LiteralPath $rollbackJar -PathType Leaf)) {
			            Move-Item -LiteralPath $rollbackJar -Destination $oldJar -Force -ErrorAction SilentlyContinue
			        }
			        Write-Log "FAIL final sha256 mismatch; restored rollback"
			        exit 1
			    }
			    Remove-Item -LiteralPath $pendingFile -Force -ErrorAction SilentlyContinue
			    Remove-Item -LiteralPath $stagedJar -Force -ErrorAction SilentlyContinue
			    Write-Log "OK installed $newName"
			} catch {
			    if (Test-Path -LiteralPath $targetTmp) { Remove-Item -LiteralPath $targetTmp -Force -ErrorAction SilentlyContinue }
			    if ($rollbackJar -and (Test-Path -LiteralPath $rollbackJar -PathType Leaf) -and (-not (Test-Path -LiteralPath $oldJar))) {
			        Move-Item -LiteralPath $rollbackJar -Destination $oldJar -Force -ErrorAction SilentlyContinue
			    }
			    Write-Log ("FAIL " + $_.Exception.Message)
			    exit 1
			}
			""";
	}

	private static String getString(JsonObject o, String key) {
		if (o == null || !o.has(key) || o.get(key).isJsonNull()) return "";
		return o.get(key).getAsString();
	}

	private static boolean getBoolean(JsonObject o, String key) {
		if (o == null || !o.has(key) || o.get(key).isJsonNull()) return false;
		return o.get(key).getAsBoolean();
	}

	private static long getLong(JsonObject o, String key, long def) {
		if (o == null || !o.has(key) || o.get(key).isJsonNull()) return def;
		try {
			return o.get(key).getAsLong();
		} catch (Exception e) {
			return def;
		}
	}
}
