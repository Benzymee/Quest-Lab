package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;

/**
 * Binds one account label (one RuneLite client) to one character. Bridge/MCP actions run only while the bound character
 * is the one logged in; a different character, a logged-out client or a missing binding refuses every action and cancels
 * queued jobs. Binding happens only when the user explicitly asks for it, never implicitly.
 */
final class QuestLabIdentity {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	static final class Binding {
		String label = "";
		long accountHash = -1;
		String character = "";
		long boundAt;
	}

	private final String label;
	private final Path file;
	private volatile Binding binding;
	private volatile boolean loggedIn;
	private volatile long currentHash = -1;
	private volatile String currentName = "";

	QuestLabIdentity(String label, Path file) {
		this.label = label;
		this.file = file;
		this.binding = load(file);
	}

	static QuestLabIdentity forAccount(String label) {
		return new QuestLabIdentity(label, QuestLabPaths.accountRoot(label).resolve("binding.json"));
	}

	String label() {
		return label;
	}

	/** Client thread, every tick. Returns true when a requested rebind was completed. */
	boolean onTick(Client c, boolean rebindRequested) {
		Player me = c.getLocalPlayer();
		loggedIn = c.getGameState() == GameState.LOGGED_IN && me != null;
		currentHash = loggedIn ? c.getAccountHash() : -1;
		currentName = loggedIn && me.getName() != null ? me.getName() : "";
		if (rebindRequested && loggedIn && currentHash != -1 && !currentName.isEmpty()) {
			bind(currentHash, currentName);
			return true;
		}
		return false;
	}

	synchronized void bind(long accountHash, String character) {
		Binding b = new Binding();
		b.label = label;
		b.accountHash = accountHash;
		b.character = character;
		b.boundAt = System.currentTimeMillis();
		try {
			Files.createDirectories(file.getParent());
			Path tmp = file.resolveSibling("binding.json.tmp");
			Files.writeString(tmp, GSON.toJson(b), StandardCharsets.UTF_8);
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException ignored) {
		}
		binding = b;
	}

	/** Test hook and live update of login state. */
	void observe(boolean loggedIn, long hash, String name) {
		this.loggedIn = loggedIn;
		this.currentHash = loggedIn ? hash : -1;
		this.currentName = name == null ? "" : name;
	}

	/** null when this client may act; otherwise a structured error. */
	String check() {
		Binding b = binding;
		if (b == null || b.accountHash == -1) {
			return "ACCOUNT_NOT_BOUND: account '" + label + "' has no bound character; turn on 'Rebind to next character' "
					+ "in Quest Lab settings and log in to the character it should control";
		}
		if (!loggedIn) return "NOT_LOGGED_IN: account '" + label + "' (" + b.character + ") is not logged in";
		if (currentHash != b.accountHash) {
			return "ACCOUNT_MISMATCH: account '" + label + "' is bound to " + b.character + " but another character is logged in; "
					+ "nothing was done";
		}
		return null;
	}

	Map<String, Object> status() {
		Map<String, Object> m = new LinkedHashMap<>();
		Binding b = binding;
		m.put("account", label);
		m.put("boundCharacter", b == null ? "" : b.character);
		m.put("bound", b != null && b.accountHash != -1);
		m.put("loggedIn", loggedIn);
		m.put("loggedInCharacter", currentName);
		m.put("matchesBinding", b != null && loggedIn && currentHash == b.accountHash);
		String err = check();
		m.put("mayAct", err == null);
		if (err != null) m.put("reason", err);
		return m;
	}

	private static Binding load(Path file) {
		try {
			if (Files.exists(file)) {
				Binding b = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Binding.class);
				if (b != null && b.accountHash != -1) return b;
			}
		} catch (IOException | RuntimeException ignored) {
		}
		return null;
	}
}
