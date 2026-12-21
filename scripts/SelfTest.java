import com.google.gson.JsonParser;
import local.aihelper.AuthCore;
import local.aihelper.UpdateCore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Автономный набор проверок (JDK 25 + Gson) для UpdateCore, логики SKIP и парсинга фильтра.
 * Запускается в GitHub Actions после сборки.
 */
public final class SelfTest {
	private static int passed = 0;

	public static void main(String[] args) throws Exception {
		try {
			testVersions();
			testValidation();
			testChecksums();
			testReleaseParsing();
			testJarVerification();
			testSkipAndFilterHelpers();
			testAuthCore();
			System.out.println("ALL " + passed + " CHECKS PASSED");
		} catch (Throwable t) {
			System.err.println("::error::SelfTest failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
			throw t;
		}
	}

	private static void ok(boolean cond, String msg) {
		if (!cond) throw new AssertionError("FAILED: " + msg);
		passed++;
	}

	private static void testVersions() {
		ok(UpdateCore.compareVersions("2.5.1", "2.5.1") == 0, "equal versions");
		ok(UpdateCore.compareVersions("v2.6.0", "2.6.0") == 0, "v prefix equal");
		ok(UpdateCore.compareVersions("2.6.0", "2.5.1") > 0, "minor bump newer");
		ok(UpdateCore.compareVersions("2.10.0", "2.9.9") > 0, "numeric segment compare");
		ok(UpdateCore.compareVersions("2.6.0+26.2", "2.6.0") == 0, "ignore build metadata");
		ok(UpdateCore.compareVersions("2.7.0", "2.7.0-beta.1") > 0, "release > prerelease");
		ok(UpdateCore.compareVersions("2.7.0-beta.2", "2.7.0-beta.1") > 0, "prerelease numeric");
		ok(UpdateCore.compareVersions("2.5.1", "2.6.0") < 0, "older < newer");
		ok(UpdateCore.compareVersions("2.6", "2.6.0") == 0, "missing patch equals 0");
	}

	private static void testValidation() {
		ok("JefixSS-D/aihelper-releases".equals(UpdateCore.DEFAULT_REPO), "default repo points to releases repo");
		ok(UpdateCore.isValidRepo("JefixSS-D/aihelper-releases"), "valid repo");
		ok(!UpdateCore.isValidRepo("../evil"), "invalid repo traversal");
		ok(!UpdateCore.isValidRepo("https://github.com/a/b"), "invalid repo URL");
		ok(UpdateCore.isInstallableModJarName("aihelper-2.6.0.jar"), "valid jar name");
		ok(!UpdateCore.isInstallableModJarName("aihelper-2.6.0-sources.jar"), "reject sources jar");
		ok(!UpdateCore.isInstallableModJarName("aihelper-2.6.0-dev.jar"), "reject dev jar");
		ok(!UpdateCore.isInstallableModJarName("../evil.jar"), "reject traversal jar");
		ok(!UpdateCore.isInstallableModJarName("a/b.jar"), "reject slash jar");
		ok(UpdateCore.isAllowedDownloadUrl("https://api.github.com/repos/JefixSS-D/aihelper-releases/releases/latest"), "allow api.github.com");
		ok(UpdateCore.isAllowedDownloadUrl("https://objects.githubusercontent.com/abc/aihelper-2.6.0.jar"), "allow objects.githubusercontent.com");
		ok(UpdateCore.isAllowedDownloadUrl("https://release-assets.githubusercontent.com/abc/aihelper-2.6.0.jar"), "allow release-assets.githubusercontent.com");
		ok(!UpdateCore.isAllowedDownloadUrl("http://github.com/JefixSS-D/aihelper-releases/releases"), "reject plain http");
		ok(!UpdateCore.isAllowedDownloadUrl("https://evil.example.com/aihelper-2.6.0.jar"), "reject unknown host");
		ok(!UpdateCore.isAllowedDownloadUrl("https://user:pass@github.com/JefixSS-D/aihelper-releases"), "reject userinfo");
		ok(UpdateCore.isAllowedReleaseUrl("https://github.com/JefixSS-D/aihelper-releases/releases/tag/v2.6.0", "JefixSS-D/aihelper-releases"), "allow release page");
		ok(!UpdateCore.isAllowedReleaseUrl("https://github.com/other/repo/releases/tag/v2.6.0", "JefixSS-D/aihelper-releases"), "reject other repo page");
		ok(!UpdateCore.isAllowedReleaseUrl("https://github.com/JefixSS-D/aihelper-releases/releases/tag/v2.6.0\" && evil", "JefixSS-D/aihelper-releases"), "reject quote injection");
	}

	private static void testChecksums() {
		String h = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
		String h2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
		ok(h.equals(UpdateCore.parseSha256Digest("sha256:" + h.toUpperCase())), "parse digest");
		ok(UpdateCore.parseSha256Digest("md5:abc") == null, "reject md5 digest");
		ok(h.equals(UpdateCore.parseSha256Text(h + "  aihelper-2.6.0.jar\n", "aihelper-2.6.0.jar")), "parse sha256sum line");
		ok(h.equals(UpdateCore.parseSha256Text(h + " *aihelper-2.6.0.jar\n", "aihelper-2.6.0.jar")), "parse binary star line");
		ok(h.equals(UpdateCore.parseSha256Text(h + "\n", "aihelper-2.6.0.jar")), "parse bare single hash");
		String sums = h2 + "  other.jar\n" + h + "  aihelper-2.6.0.jar\n";
		ok(h.equals(UpdateCore.parseSha256Text(sums, "aihelper-2.6.0.jar")), "parse multi-line SHA256SUMS");
		ok(UpdateCore.parseSha256Text(sums, "missing.jar") == null, "missing file in SHA256SUMS");
		ok(h.equals(UpdateCore.resolveExpectedSha256(h, h)), "matching digest and file");
		ok(UpdateCore.resolveExpectedSha256(h, h2) == null, "mismatching digest and file rejected");
		ok(h.equals(UpdateCore.resolveExpectedSha256(h, null)), "digest only allowed");
		ok(h.equals(UpdateCore.resolveExpectedSha256(null, h)), "file only allowed");
		ok(UpdateCore.resolveExpectedSha256(null, null) == null, "missing both rejected");
	}

	private static void testReleaseParsing() {
		String h = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
		String json = """
			{
			  "tag_name": "v2.7.0",
			  "draft": false,
			  "prerelease": false,
			  "html_url": "https://github.com/JefixSS-D/aihelper-releases/releases/tag/v2.7.0",
			  "body": "## Что нового\\r\\n<!-- secret comment -->\\r\\n- **Громкий звук** `150%%`\\r\\n> Заметка\\r\\n\\r\\n\\r\\n- Поиск в вопросах",
			  "assets": [
			    {
			      "name": "aihelper-2.7.0-sources.jar",
			      "size": 50000,
			      "browser_download_url": "https://github.com/JefixSS-D/aihelper-releases/releases/download/v2.7.0/aihelper-2.7.0-sources.jar"
			    },
			    {
			      "name": "aihelper-2.7.0.jar",
			      "size": 210000,
			      "digest": "sha256:%s",
			      "browser_download_url": "https://github.com/JefixSS-D/aihelper-releases/releases/download/v2.7.0/aihelper-2.7.0.jar"
			    },
			    {
			      "name": "aihelper-2.7.0.jar.sha256",
			      "size": 90,
			      "browser_download_url": "https://github.com/JefixSS-D/aihelper-releases/releases/download/v2.7.0/aihelper-2.7.0.jar.sha256"
			    }
			  ]
			}
			""".formatted(h);
		UpdateCore.ReleaseInfo info = UpdateCore.parseRelease(json, "JefixSS-D/aihelper-releases");
		ok(info != null, "release parsed");
		ok("2.7.0".equals(info.version()), "release version");
		ok(info.jarAsset() != null && "aihelper-2.7.0.jar".equals(info.jarAsset().name()), "select main jar over sources");
		ok(h.equals(info.jarAsset().sha256Digest()), "digest parsed");
		ok(info.checksumAsset() != null && "aihelper-2.7.0.jar.sha256".equals(info.checksumAsset().name()), "checksum asset selected");
		ok(info.body() != null && info.body().contains("Громкий звук") && !info.body().contains("**") && !info.body().contains("secret comment"), "release notes cleaned");
		ok("".equals(UpdateCore.cleanReleaseNotes(null, 100)), "null release notes");
		ok(UpdateCore.cleanReleaseNotes("word ".repeat(50), 25).length() <= 25, "release notes truncated");

		String draftJson = "{\"tag_name\":\"v9.0.0\",\"draft\":true,\"prerelease\":false,\"assets\":[]}";
		ok(UpdateCore.parseRelease(draftJson, "JefixSS-D/aihelper-releases") == null, "draft ignored");
	}

	private static void testJarVerification() throws Exception {
		Path tmp = Files.createTempDirectory("aihelper-selftest");
		try {
			Path goodJar = tmp.resolve("aihelper-2.6.0.jar");
			writeJar(goodJar, "{\"id\":\"aihelper\",\"version\":\"2.6.0\"}", "local/aihelper/Dummy.class", false);
			String goodSha = UpdateCore.sha256Hex(goodJar);
			ok(UpdateCore.verifyJar(goodJar, "aihelper", "2.6.0", goodSha) == null, "valid jar accepted");
			ok(UpdateCore.verifyJar(goodJar, "aihelper", "2.6.0", "0".repeat(64)) != null, "wrong sha rejected");
			ok(UpdateCore.verifyJar(goodJar, "aihelper", "2.7.0", goodSha) != null, "wrong version rejected");
			ok(UpdateCore.verifyJar(goodJar, "other", "2.6.0", goodSha) != null, "wrong mod id rejected");

			Path slipJar = tmp.resolve("aihelper-slip.jar");
			writeJar(slipJar, "{\"id\":\"aihelper\",\"version\":\"2.6.0\"}", "local/aihelper/Dummy.class", true);
			ok(UpdateCore.verifyJar(slipJar, "aihelper", "2.6.0", UpdateCore.sha256Hex(slipJar)) != null, "zip slip rejected");

			Path pendingFile = tmp.resolve("pending.json");
			UpdateCore.PendingUpdate p = new UpdateCore.PendingUpdate("2.7.0", "aihelper-2.7.0.jar", goodSha, tmp.toString(), "aihelper-2.6.0.jar", "2026-12-20T00:00:00Z");
			UpdateCore.writePendingAtomic(pendingFile, p);
			UpdateCore.PendingUpdate read = UpdateCore.readPending(pendingFile);
			ok(read != null && "2.7.0".equals(read.version()) && goodSha.equals(read.sha256()), "pending json roundtrip");

			// Также проверяем реальный POSIX-скрипт обновления и откат при несовпадении SHA-256.
			Path script = tmp.resolve("apply-update.sh");
			Files.writeString(script, UpdateCore.posixApplyScript(), StandardCharsets.UTF_8);
			Path mods = tmp.resolve("mods");
			Path rollback = tmp.resolve("rollback");
			Path log = tmp.resolve("apply.log");
			Files.createDirectories(mods);
			Path oldJar = mods.resolve("aihelper-2.5.1.jar");
			Files.write(oldJar, new byte[2048]);
			Path staged = tmp.resolve("staged-2.6.0.jar");
			Files.copy(goodJar, staged);

			// Неверный SHA-256 не должен тронуть старый JAR
			int badCode = runScript(script, staged, mods, "aihelper-2.6.0.jar", "aihelper-2.5.1.jar", "f".repeat(64), pendingFile, rollback, log);
			ok(badCode != 0, "apply script fails on bad sha");
			ok(Files.isRegularFile(oldJar), "old jar kept on bad sha");
			ok(!Files.exists(mods.resolve("aihelper-2.6.0.jar")), "new jar absent on bad sha");

			// Верный SHA-256 должен установить новый JAR, убрать старый в rollback и удалить pending.json
			int okCode = runScript(script, staged, mods, "aihelper-2.6.0.jar", "aihelper-2.5.1.jar", goodSha, pendingFile, rollback, log);
			ok(okCode == 0, "apply script succeeds on valid sha");
			ok(Files.isRegularFile(mods.resolve("aihelper-2.6.0.jar")), "new jar placed in mods");
			ok(!Files.exists(oldJar), "old jar moved out of mods");
			ok(Files.isRegularFile(rollback.resolve("aihelper-2.5.1.jar")), "old jar backed up in rollback");
			ok(!Files.exists(pendingFile), "pending.json cleared");
			ok(!Files.exists(staged), "staged jar cleared");
		} finally {
			try (var walk = Files.walk(tmp)) {
				walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
					try { Files.deleteIfExists(path); } catch (IOException ignored) {}
				});
			}
		}
	}

	private static int runScript(Path script, Path staged, Path mods, String newName, String oldName, String sha,
								 Path pending, Path rollback, Path log) throws Exception {
		ProcessBuilder pb = new ProcessBuilder("/bin/sh", script.toString());
		pb.environment().put("AIHELPER_PID", "999999"); // несуществующий PID: скрипт не ждёт
		pb.environment().put("AIHELPER_STAGED_JAR", staged.toString());
		pb.environment().put("AIHELPER_MODS_DIR", mods.toString());
		pb.environment().put("AIHELPER_NEW_NAME", newName);
		pb.environment().put("AIHELPER_OLD_NAME", oldName);
		pb.environment().put("AIHELPER_EXPECTED_SHA", sha);
		pb.environment().put("AIHELPER_PENDING_FILE", pending.toString());
		pb.environment().put("AIHELPER_ROLLBACK_DIR", rollback.toString());
		pb.environment().put("AIHELPER_LOG_FILE", log.toString());
		return pb.start().waitFor();
	}

	private static void writeJar(Path jar, String fabricModJson, String classEntry, boolean addZipSlip) throws IOException {
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar), StandardCharsets.UTF_8)) {
			out.putNextEntry(new ZipEntry("fabric.mod.json"));
			out.write(fabricModJson.getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
			out.putNextEntry(new ZipEntry(classEntry));
			// Случайные байты не сжимаются в <1024 байт, поэтому размер тестового JAR проходит MIN_JAR_BYTES.
			byte[] data = new byte[2048];
			new java.util.Random(42L).nextBytes(data);
			out.write(data);
			out.closeEntry();
			if (addZipSlip) {
				out.putNextEntry(new ZipEntry("../evil.txt"));
				out.write("bad".getBytes(StandardCharsets.UTF_8));
				out.closeEntry();
			}
		}
	}

	private static void testSkipAndFilterHelpers() {
		Pattern skip = Pattern.compile("(?i)\\bSKIP\\b");
		ok(skip.matcher("SKIP").find(), "plain SKIP");
		ok(skip.matcher("skip (нет данных в базе)").find(), "SKIP with explanation");
		ok(!skip.matcher("Чтобы создать клан, напишите /clan create").find(), "normal answer not skipped");

		// Проверяем, что JSON-ответ фильтра с неопределённым значением не отсеивается ложно
		var jsonTrue = JsonParser.parseString("{\"question\": true}").getAsJsonObject();
		var jsonFalse = JsonParser.parseString("{\"question\": false}").getAsJsonObject();
		ok(!"false".equalsIgnoreCase(jsonTrue.get("question").getAsString().trim()), "filter true kept");
		ok("false".equalsIgnoreCase(jsonFalse.get("question").getAsString().trim()), "filter false dropped");
	}

	private static void testAuthCore() {
		String h1 = AuthCore.computeHwid("Linux", "amd64", "user", "abc-123", "host-1");
		String h2 = AuthCore.computeHwid("Linux", "amd64", "user", "abc-123", "host-2");
		String h3 = AuthCore.computeHwid("Linux", "amd64", "user", "xyz-999", "host-1");
		ok(AuthCore.isValidHwid(h1), "hwid format valid");
		ok(h1.equals(h2), "machineId overrides DHCP hostname");
		ok(!h1.equals(h3), "different machineId gives different hwid");
		ok(!AuthCore.isValidHwid("not-a-hwid"), "invalid hwid rejected");
		ok(AuthCore.shortHwid(h1).contains("…"), "shortHwid formatted");

		ok(AuthCore.isAllowedAuthUrl("https://aihelper-auth.example.workers.dev"), "allow https workers.dev");
		ok(AuthCore.isAllowedAuthUrl("https://aihelper-auth.example.workers.dev/"), "allow trailing slash");
		ok(!AuthCore.isAllowedAuthUrl("http://aihelper-auth.example.workers.dev"), "reject http");
		ok(!AuthCore.isAllowedAuthUrl("https://user:pass@example.com"), "reject userinfo");
		ok(!AuthCore.isAllowedAuthUrl("https://example.com/?a=1"), "reject query");
		ok(!AuthCore.isAllowedAuthUrl("https://example.com\" && evil"), "reject quote");
		ok("https://example.com".equals(AuthCore.normalizeUrl("https://example.com///")), "normalize slashes");

		ok(AuthCore.isOfflineGraceValid(1000L, 1000L + 3600_000L), "grace valid within 24h");
		ok(!AuthCore.isOfflineGraceValid(1000L, 1000L + AuthCore.OFFLINE_GRACE_MS + 1L), "grace expired after 24h");
		ok(!AuthCore.isOfflineGraceValid(0L, 1000L), "zero timestamp not valid grace");

		var chk = AuthCore.parseCheck("{\"ok\":true,\"approved\":true,\"owner\":true,\"reason\":\"ok\",\"epoch\":3,\"passwordSet\":true}");
		ok(chk.ok() && chk.approved() && chk.owner() && chk.epoch() == 3, "parseCheck ok");
		var unl = AuthCore.parseUnlock("{\"ok\":false,\"approved\":false,\"error\":\"wrong_password\",\"remaining\":2}");
		ok(!unl.approved() && "wrong_password".equals(unl.error()) && unl.remaining() == 2, "parseUnlock error");
		var devs = AuthCore.parseDevices("{\"ok\":true,\"epoch\":2,\"devices\":[{\"hwid\":\"" + h1 + "\",\"label\":\"Main\",\"version\":\"2.6.3\",\"epoch\":2,\"active\":true,\"banned\":false,\"isOwner\":true},{\"hwid\":\"bad\",\"label\":\"X\"}]}");
		ok(devs.ok() && devs.devices().size() == 1 && devs.devices().get(0).isOwner(), "parseDevices filters invalid hwid");
		ok(AuthCore.reasonLabel("banned").contains("заблокировано"), "reasonLabel ru");
	}
}
