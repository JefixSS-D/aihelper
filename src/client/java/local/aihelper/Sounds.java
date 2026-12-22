package local.aihelper;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Короткие сигналы уведомлений. Собираются в коде, без внешних аудиофайлов; с мягким лимитером и защитой от спама. */
public final class Sounds {
	public enum Kind { QUESTION, READY, PROBLEM, ERROR }

	public static final String[] STYLE_NAMES = {"Мягкий", "Звонкий", "Двойной пинг"};

	private static final ExecutorService POOL = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "aihelper-sound");
		t.setDaemon(true);
		return t;
	});

	private static final Map<Kind, Long> LAST_PLAY = new EnumMap<>(Kind.class);

	private Sounds() {}

	public static void play(Kind kind) {
		Config c = Config.get();
		if (c.safe_mode || c.dnd || !c.sound || c.sound_volume <= 0) return;
		if (kind == Kind.QUESTION && !c.sound_questions) return;
		if (kind == Kind.READY && !c.sound_ready) return;
		if ((kind == Kind.PROBLEM || kind == Kind.ERROR) && !c.sound_problems) return;
		if (!allowPlay(kind)) return;
		dispatch(kind, c.sound_volume, c.sound_style);
	}

	/** Тестовое воспроизведение из настроек (игнорирует DND и анти-спам паузу, но уважает безопасный режим). */
	public static void playPreview(Kind kind) {
		Config c = Config.get();
		if (c.safe_mode) return;
		int vol = c.sound_volume > 0 ? c.sound_volume : 100;
		dispatch(kind, vol, c.sound_style);
	}

	private static synchronized boolean allowPlay(Kind kind) {
		long now = System.currentTimeMillis();
		long cooldown = kind == Kind.ERROR ? 1000L : kind == Kind.PROBLEM ? 1800L : 2500L;
		long last = LAST_PLAY.getOrDefault(kind, 0L);
		if (now - last < cooldown) return false;
		LAST_PLAY.put(kind, now);
		return true;
	}

	private static void dispatch(Kind kind, int volumePercent, int styleRaw) {
		double gain = Math.max(0, Math.min(150, volumePercent)) / 100.0;
		int style = Math.floorMod(styleRaw, STYLE_NAMES.length);
		POOL.execute(() -> {
			int[] seq = switch (kind) {
				case QUESTION -> style == 2 ? new int[] {988, 65, 0, 45, 1319, 95} : new int[] {932, 95, 1245, 130};
				case READY -> style == 2 ? new int[] {1047, 65, 0, 40, 1568, 100} : new int[] {784, 70, 1175, 120};
				case PROBLEM -> style == 2 ? new int[] {440, 90, 0, 45, 392, 130} : new int[] {440, 110, 392, 150};
				case ERROR -> style == 2 ? new int[] {523, 85, 0, 40, 311, 160} : new int[] {523, 100, 330, 190};
			};
			tones(gain, style, seq);
		});
	}

	/** Пары: частота (Гц, 0 = пауза), длительность (мс). */
	private static void tones(double gain, int style, int... pairs) {
		float rate = 22050f;
		try {
			AudioFormat format = new AudioFormat(rate, 16, 1, true, false);
			SourceDataLine line = AudioSystem.getSourceDataLine(format);
			line.open(format);
			line.start();
			double tanhNorm = Math.tanh(1.15);
			for (int p = 0; p + 1 < pairs.length; p += 2) {
				int freq = pairs[p];
				int samples = (int) (rate * pairs[p + 1] / 1000);
				byte[] buf = new byte[samples * 2];
				for (int i = 0; i < samples; i++) {
					double sample = 0.0;
					if (freq > 0) {
						double t = i / rate;
						double angle = 2.0 * Math.PI * freq * t;
						// Плавная атака/затухание без щелчков + более яркий тембр для читаемости поверх игры.
						double attack = Math.min(1.0, i / (rate * 0.005));
						double release = Math.min(1.0, (samples - i) / (rate * 0.012));
						double env = Math.min(attack, release);
						double wave = switch (style) {
							case 0 -> Math.sin(angle) * 0.85 + Math.sin(angle * 2.0) * 0.15;
							case 1 -> Math.sin(angle) * 0.62 + Math.sin(angle * 2.0) * 0.25 + Math.sin(angle * 3.0) * 0.13;
							default -> Math.sin(angle) * 0.58 + Math.sin(angle * 2.0) * 0.30 + Math.sin(angle * 4.0) * 0.12;
						};
						// Мягкий лимитер позволяет поднимать громкость до 150% без хрипа.
						double boosted = wave * gain * env * 1.15;
						sample = Math.tanh(boosted) / tanhNorm;
					}
					short v = (short) Math.max(-32767, Math.min(32767, Math.round(sample * 32767)));
					buf[i * 2] = (byte) v;
					buf[i * 2 + 1] = (byte) (v >> 8);
				}
				line.write(buf, 0, buf.length);
			}
			line.drain();
			line.close();
		} catch (Throwable ignored) {
			// нет звуковой карты или звук занят - не страшно
		}
	}
}
