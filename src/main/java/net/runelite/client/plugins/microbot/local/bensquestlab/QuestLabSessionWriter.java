package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Appends timeline events as JSON lines on a single background thread, so the
 * client thread (where every event is captured) never touches the disk.
 */
final class QuestLabSessionWriter {
	private final Path dir;
	private final Gson gson;
	private final ExecutorService io;
	private final AtomicInteger written = new AtomicInteger();
	private final AtomicInteger failures = new AtomicInteger();
	private BufferedWriter out;

	QuestLabSessionWriter(Path dir, Gson gson) throws IOException {
		this.dir = dir;
		this.gson = gson;
		Files.createDirectories(dir);
		this.out = Files.newBufferedWriter(dir.resolve(QuestLabPaths.TIMELINE), StandardCharsets.UTF_8,
				StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		this.io = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "BensQuestLab-Writer");
			t.setDaemon(true);
			return t;
		});
	}

	Path dir() {
		return dir;
	}

	int written() {
		return written.get();
	}

	int failures() {
		return failures.get();
	}

	void write(Map<String, Object> event) {
		final String line;
		try {
			line = gson.toJson(event);
		} catch (RuntimeException e) {
			failures.incrementAndGet();
			return;
		}
		io.execute(() -> {
			try {
				if (out != null) {
					out.write(line);
					out.write('\n');
					out.flush();
					written.incrementAndGet();
				}
			} catch (IOException e) {
				failures.incrementAndGet();
			}
		});
	}

	/** Writes a whole file next to the timeline (meta.json etc.), on the IO thread. */
	void writeFile(String name, String content) {
		io.execute(() -> {
			try {
				Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
			} catch (IOException e) {
				failures.incrementAndGet();
			}
		});
	}

	/** Flushes and closes; waits up to 3 s for queued lines. */
	void close() {
		io.execute(() -> {
			try {
				if (out != null) {
					out.flush();
					out.close();
				}
			} catch (IOException ignored) {
			} finally {
				out = null;
			}
		});
		io.shutdown();
		try {
			io.awaitTermination(3, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
