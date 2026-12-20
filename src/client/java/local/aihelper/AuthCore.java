package local.aihelper;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Чистое ядро HWID-авторизации (только JDK + Gson, без зависимостей Minecraft).
 * Позволяет прогонять все проверки и парсеры в автономном SelfTest.
 */
public final class AuthCore {
	public static final long OFFLINE_GRACE_MS = 24L * 3600L * 1000L;
	private static final Pattern HWID_PATTERN = Pattern.compile("^[a-f0-9]{64}$");
	private static final Pattern TOKEN_PATTERN = Pattern.compile("^[a-f0-9]{64}$");

	public record CheckResult(boolean ok, boolean approved, boolean owner, String reason, int epoch, boolean passwordSet) {}

	public record UnlockResult(boolean ok, boolean approved, String token, int epoch, String error, int remaining, int retryAfter) {}

	public record AdminStatus(boolean ok, boolean passwordSet, int epoch, String updatedAt, int deviceCount, String error) {}

	public record DeviceEntry(String hwid, String label, String version, String approvedAt, String lastSeen, int epoch, boolean active, boolean banned, boolean isOwner) {}

	public record DevicesResult(boolean ok, int epoch, List<DeviceEntry> devices, String error) {}

	private AuthCore() {}

	/** Вычисляет стабильный 64-символьный SHA-256 HWID. Наружу отправляется только хеш, не исходные ID. */
	public static String computeHwid(String osName, String osArch, String userName, String machineId, String fallbackHost) {
		String id = clean(machineId);
		String base;
		if (!id.isEmpty()) {
			base = "aihelper-hwid-v1|id|" + clean(osName) + "|" + clean(osArch) + "|" + clean(userName) + "|" + id;
		} else {
			base = "aihelper-hwid-v1|host|" + clean(osName) + "|" + clean(osArch) + "|" + clean(userName) + "|" + clean(fallbackHost);
		}
		return sha256Hex(base);
	}

	public static boolean isValidHwid(String raw) {
		return raw != null && HWID_PATTERN.matcher(raw.trim().toLowerCase(Locale.ROOT)).matches();
	}

	public static boolean isValidToken(String raw) {
		return raw != null && TOKEN_PATTERN.matcher(raw.trim().toLowerCase(Locale.ROOT)).matches();
	}

	public static String shortHwid(String hwid) {
		if (hwid == null || hwid.length() < 16) return hwid == null ? "" : hwid;
		return hwid.substring(0, 8) + "…" + hwid.substring(hwid.length() - 6);
	}

	public static String normalizeUrl(String raw) {
		if (raw == null) return "";
		String s = raw.trim();
		while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
		return s;
	}

	public static boolean isAllowedAuthUrl(String raw) {
		if (raw == null) return false;
		String s = normalizeUrl(raw);
		if (s.isEmpty() || s.length() > 256) return false;
		if (s.contains(" ") || s.contains("\"") || s.contains("'") || s.contains("\\") || s.contains("\n") || s.contains("\r")) {
			return false;
		}
		try {
			URI uri = URI.create(s);
			if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
			if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
			String host = uri.getHost();
			return host != null && !host.isBlank() && host.contains(".");
		} catch (Exception e) {
			return false;
		}
	}

	public static String sanitizeLabel(String raw) {
		if (raw == null) return "PC";
		String s = raw.replaceAll("[\\p{Cntrl}]", "").trim();
		if (s.isEmpty()) return "PC";
		return s.length() > 32 ? s.substring(0, 32) : s;
	}

	public static boolean isOfflineGraceValid(long lastVerifiedMs, long nowMs) {
		return lastVerifiedMs > 0L && nowMs >= lastVerifiedMs && (nowMs - lastVerifiedMs) <= OFFLINE_GRACE_MS;
	}

	public static String reasonLabel(String reason) {
		if (reason == null) return "Нет доступа";
		return switch (reason) {
			case "ok" -> "Устройство подтверждено";
			case "unregistered" -> "Новое устройство — введите общий пароль";
			case "revoked" -> "Доступ этого устройства отозван — введите пароль";
			case "epoch_mismatch" -> "Владелец сбросил устройства — введите новый пароль";
			case "banned" -> "Это устройство заблокировано владельцем";
			case "password_not_set" -> "Общий пароль ещё не задан владельцем";
			case "wrong_password" -> "Неверный пароль";
			case "rate_limited" -> "Слишком много попыток — подождите 15 минут";
			case "weak_password" -> "Пароль должен быть от 6 до 128 символов";
			case "forbidden" -> "Доступ запрещён (проверьте ADMIN_TOKEN и OWNER_HWID)";
			case "server_not_configured" -> "Сервер защиты не настроен (AUTH_KV / секреты)";
			default -> reason;
		};
	}

	public static CheckResult parseCheck(String json) {
		try {
			JsonObject o = JsonParser.parseString(json).getAsJsonObject();
			return new CheckResult(
				getBool(o, "ok"),
				getBool(o, "approved"),
				getBool(o, "owner"),
				getStr(o, "reason"),
				getInt(o, "epoch", 1),
				getBool(o, "passwordSet")
			);
		} catch (Exception e) {
			return new CheckResult(false, false, false, "bad_response", 1, false);
		}
	}

	public static UnlockResult parseUnlock(String json) {
		try {
			JsonObject o = JsonParser.parseString(json).getAsJsonObject();
			return new UnlockResult(
				getBool(o, "ok"),
				getBool(o, "approved"),
				getStr(o, "token"),
				getInt(o, "epoch", 1),
				getStr(o, "error"),
				getInt(o, "remaining", -1),
				getInt(o, "retryAfter", 0)
			);
		} catch (Exception e) {
			return new UnlockResult(false, false, "", 1, "bad_response", -1, 0);
		}
	}

	public static AdminStatus parseAdminStatus(String json) {
		try {
			JsonObject o = JsonParser.parseString(json).getAsJsonObject();
			return new AdminStatus(
				getBool(o, "ok"),
				getBool(o, "passwordSet"),
				getInt(o, "epoch", 1),
				getStr(o, "updatedAt"),
				getInt(o, "deviceCount", 0),
				getStr(o, "error")
			);
		} catch (Exception e) {
			return new AdminStatus(false, false, 1, "", 0, "bad_response");
		}
	}

	public static DevicesResult parseDevices(String json) {
		try {
			JsonObject o = JsonParser.parseString(json).getAsJsonObject();
			if (!getBool(o, "ok")) return new DevicesResult(false, 1, List.of(), getStr(o, "error"));
			List<DeviceEntry> list = new ArrayList<>();
			JsonArray arr = o.has("devices") && o.get("devices").isJsonArray() ? o.getAsJsonArray("devices") : new JsonArray();
			for (JsonElement el : arr) {
				if (!el.isJsonObject()) continue;
				JsonObject d = el.getAsJsonObject();
				String hwid = getStr(d, "hwid").toLowerCase(Locale.ROOT);
				if (!isValidHwid(hwid)) continue;
				list.add(new DeviceEntry(
					hwid,
					sanitizeLabel(getStr(d, "label")),
					getStr(d, "version"),
					getStr(d, "approvedAt"),
					getStr(d, "lastSeen"),
					getInt(d, "epoch", 0),
					getBool(d, "active"),
					getBool(d, "banned"),
					getBool(d, "isOwner")
				));
			}
			return new DevicesResult(true, getInt(o, "epoch", 1), list, "");
		} catch (Exception e) {
			return new DevicesResult(false, 1, List.of(), "bad_response");
		}
	}

	public static String sha256Hex(String text) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] bytes = md.digest(text.getBytes(StandardCharsets.UTF_8));
			StringBuilder sb = new StringBuilder(bytes.length * 2);
			for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
			return sb.toString();
		} catch (Exception e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	private static String clean(String raw) {
		return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
	}

	private static String getStr(JsonObject o, String key) {
		return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
	}

	private static boolean getBool(JsonObject o, String key) {
		return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
	}

	private static int getInt(JsonObject o, String key, int def) {
		try {
			return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : def;
		} catch (Exception e) {
			return def;
		}
	}
}
