package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.awt.Component;
import java.awt.Container;
import java.awt.Window;
import java.awt.event.ActionListener;
import java.util.IdentityHashMap;
import java.util.Map;
import javax.swing.JButton;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import net.runelite.client.plugins.config.SearchablePlugin;

/** Routes just Quest Lab's Microbot plugin-list cog to the custom editor while the plugin is enabled. */
final class QuestLabSettingsLauncher {
	private final Runnable open;
	private final Map<JButton, ActionListener[]> replaced = new IdentityHashMap<>();
	private Timer watcher;

	private final java.util.function.BooleanSupplier alive;

	QuestLabSettingsLauncher(Runnable open, java.util.function.BooleanSupplier alive) {
		this.open = open;
		this.alive = alive;
	}

	void start() {
		SwingUtilities.invokeLater(() -> {
			if (watcher != null) return;
			watcher = new Timer(800, e -> scan());
			watcher.start();
			scan();
		});
	}

	void stop() {
		SwingUtilities.invokeLater(() -> {
			if (watcher != null) watcher.stop();
			watcher = null;
			for (Map.Entry<JButton, ActionListener[]> entry : replaced.entrySet()) {
				JButton button = entry.getKey();
				for (ActionListener listener : button.getActionListeners()) button.removeActionListener(listener);
				for (ActionListener listener : entry.getValue()) button.addActionListener(listener);
				button.setToolTipText("Edit plugin configuration");
			}
			replaced.clear();
		});
	}

	private boolean seenAlive;
	private int misses;

	private void scan() {
		// Injection runs before Microbot registers the plugin, so "not loaded yet" is normal for the first scans.
		if (alive.getAsBoolean()) {
			seenAlive = true;
			misses = 0;
		} else if (seenAlive || ++misses > 75) {
			stop();
			return;
		}
		for (Window window : Window.getWindows()) {
			if (window.isDisplayable()) visit(window);
		}
	}

	private void visit(Component component) {
		if (component.getClass().getName().equals("net.runelite.client.plugins.microbot.ui.MicrobotPluginListItem")
				&& component instanceof SearchablePlugin && ((SearchablePlugin) component).getSearchableName().replaceAll("<[^>]*>", "").contains("Quest Lab")) {
			findCog(component);
			return;
		}
		if (component instanceof Container) {
			for (Component child : ((Container) component).getComponents()) visit(child);
		}
	}

	private void findCog(Component component) {
		if (component instanceof JButton) {
			JButton button = (JButton) component;
			if ("Edit plugin configuration".equals(button.getToolTipText()) && !replaced.containsKey(button)) {
				ActionListener[] original = button.getActionListeners();
				replaced.put(button, original);
				for (ActionListener listener : original) button.removeActionListener(listener);
				button.addActionListener(e -> open.run());
				button.setToolTipText("Open Quest Lab settings window");
				org.slf4j.LoggerFactory.getLogger(QuestLabSettingsLauncher.class)
						.info("Quest Lab settings cog hooked ({} original listener(s))", original.length);
			}
		}
		if (component instanceof Container) {
			for (Component child : ((Container) component).getComponents()) findCog(child);
		}
	}
}
