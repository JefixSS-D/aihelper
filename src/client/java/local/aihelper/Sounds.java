package local.aihelper;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Короткие сигналы уведомлений. Звук собирается в коде, файлы не нужны; если звука нет, мод молча продолжает работать. */
public final class Sounds {
	public enum Kind { QUESTION, PROBLEM, ERROR }

	private static final ExecutorService POOL = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "aihelper-sound");
		t.setDaemon(true);
		return t;
	});

	private Sounds() {}

	public static void play(Kind kind) {
		Config c = Config.get();
		if (!c.sound || c.sound_volume <= 0) return;
		if (kind == Kind.QUESTION && !c.sound_questions) return;
		if (kind != Kind.QUESTION && !c.sound_problems) return;
		double volume = Math.min(100, c.sound_volume) / 100.0 * 0.6;
		POOL.execute(() -> {
			switch (kind) {
				case QUESTION -> tones(volume, 880, 90, 1175, 110);
				case PROBLEM -> tones(volume, 392, 160);
				case ERROR -> tones(volume, 523, 100, 330, 200);
			}
		});
	}

	/** Пары: частота (Гц), длительность (мс). */
	private static void tones(double volume, int... pairs) {
		float rate = 22050f;
		try {
			AudioFormat format = new AudioFormat(rate, 16, 1, true, false);
			SourceDataLine line = AudioSystem.getSourceDataLine(format);
			line.open(format);
			line.start();
			for (int p = 0; p + 1 < pairs.length; p += 2) {
				int samples = (int) (rate * pairs[p + 1] / 1000);
				byte[] buf = new byte[samples * 2];
				for (int i = 0; i < samples; i++) {
					double fade = Math.min(1.0, Math.min(i, samples - i) / (rate * 0.008)); // без щелчков
					short v = (short) (Math.sin(2 * Math.PI * pairs[p] * i / rate) * volume * fade * 32767);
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
