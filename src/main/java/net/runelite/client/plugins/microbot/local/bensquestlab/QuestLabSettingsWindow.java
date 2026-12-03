package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import net.runelite.client.config.ConfigButton;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.config.Keybind;
import net.runelite.client.config.Range;

/** An approachable editor for the same RuneLite configuration keys; it does not maintain a second settings store. */
final class QuestLabSettingsWindow {
	private final ConfigManager manager;
	private final BensQuestLabConfig config;
	private final Runnable openSessions;
	private final Runnable downloadWiki;
	private JFrame frame;

	QuestLabSettingsWindow(ConfigManager manager, BensQuestLabConfig config, Runnable openSessions, Runnable downloadWiki) {
		this.manager = manager;
		this.config = config;
		this.openSessions = openSessions;
		this.downloadWiki = downloadWiki;
	}

	void open() {
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(this::open);
			return;
		}
		if (frame != null && frame.isDisplayable()) {
			frame.toFront();
			frame.requestFocus();
			return;
		}
		frame = new JFrame("[Bens] Quest Lab  •  Settings");
		frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
		frame.setMinimumSize(new Dimension(600, 470));
		JPanel root = new JPanel(new BorderLayout(0, 12));
		root.setBorder(BorderFactory.createEmptyBorder(18, 20, 18, 20));
		JLabel heading = new JLabel("<html><h2 style='margin:0'>Quest Lab settings</h2>"
				+ "<span style='color:#aaa'>Organised by task · saved to your RuneLite profile</span></html>");
		root.add(heading, BorderLayout.NORTH);
		JTabbedPane tabs = new JTabbedPane();
		Map<String, JPanel> panels = new LinkedHashMap<>();
		Map<Method, JComponent> controls = new LinkedHashMap<>();
		List<Method> methods = new ArrayList<>();
		for (Method method : BensQuestLabConfig.class.getMethods()) {
			if (method.getParameterCount() == 0 && method.isAnnotationPresent(ConfigItem.class)
					&& method.getReturnType() != ConfigButton.class && !"wikiDialogue".equals(method.getName())) {
				methods.add(method);
			}
		}
		methods.sort(Comparator.comparingInt((Method m) -> sectionOrder(m.getAnnotation(ConfigItem.class).section()))
				.thenComparingInt(m -> m.getAnnotation(ConfigItem.class).position()));
		try {
			for (Method method : methods) {
				ConfigItem item = method.getAnnotation(ConfigItem.class);
				String section = item.section();
				JPanel panel = panels.computeIfAbsent(section, s -> {
					JPanel p = new JPanel(new GridBagLayout());
					p.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
					tabs.addTab(sectionTitle(s), new JScrollPane(p));
					return p;
				});
				JComponent control = control(method, method.invoke(config));
				controls.put(method, control);
				int row = controlsForPanel(panel);
				GridBagConstraints c = new GridBagConstraints();
				c.gridx = 0; c.gridy = row; c.weightx = 1; c.anchor = GridBagConstraints.WEST;
				c.fill = GridBagConstraints.HORIZONTAL; c.insets = new Insets(10, 4, 1, 12);
				JLabel label = new JLabel("<html><b>" + escape(item.name()) + "</b></html>");
				panel.add(label, c);
				c.gridx = 1; c.weightx = 0.8; c.insets = new Insets(8, 2, 1, 4);
				panel.add(control, c);
				c.gridx = 0; c.gridy = row + 1; c.gridwidth = 2; c.weightx = 1;
				c.insets = new Insets(0, 4, 8, 4);
				JLabel help = new JLabel("<html><div style='width:510px;color:#aaa'>" + escape(item.description()) + "</div></html>");
				panel.add(help, c);
			}
			for (JPanel panel : panels.values()) {
				GridBagConstraints spacer = new GridBagConstraints();
				spacer.gridx = 0; spacer.gridy = controlsForPanel(panel); spacer.weighty = 1;
				panel.add(new JPanel(), spacer);
			}
		} catch (ReflectiveOperationException | IllegalArgumentException e) {
			JOptionPane.showMessageDialog(frame, "Cannot load settings: " + e.getMessage());
			frame.dispose();
			return;
		}
		root.add(tabs, BorderLayout.CENTER);
		JPanel footer = new JPanel(new BorderLayout());
		JLabel warning = new JLabel("<html><span style='color:#e6af69'>⚠ Automation is supervised. ChatGPT access is off by default.</span></html>");
		footer.add(warning, BorderLayout.NORTH);
		JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 4));
		JButton sessions = new JButton("Open sessions");
		sessions.addActionListener(e -> openSessions.run());
		buttons.add(sessions);
		JButton wiki = new JButton("Download wiki cache");
		wiki.addActionListener(e -> downloadWiki.run());
		buttons.add(wiki);
		JButton save = new JButton("Save settings");
		save.addActionListener(e -> save(controls));
		buttons.add(save);
		footer.add(buttons, BorderLayout.SOUTH);
		root.add(footer, BorderLayout.SOUTH);
		frame.setContentPane(root);
		frame.setSize(760, 680);
		frame.setLocationRelativeTo(null);
		frame.setVisible(true);
	}

	void close() {
		if (frame != null) {
			SwingUtilities.invokeLater(() -> {
				if (frame != null) frame.dispose();
				frame = null;
			});
		}
	}

	private static int controlsForPanel(JPanel panel) {
		return panel.getComponentCount() / 3 * 2;
	}

	private static JComponent control(Method method, Object value) {
		Class<?> type = method.getReturnType();
		if (type == boolean.class) {
			JCheckBox box = new JCheckBox("Enabled");
			box.setSelected(Boolean.TRUE.equals(value));
			return box;
		}
		if (type.isEnum()) {
			JComboBox<Object> box = new JComboBox<>(type.getEnumConstants());
			box.setSelectedItem(value);
			return box;
		}
		if (type == Keybind.class) {
			JTextField field = new JTextField(String.valueOf(value), 18);
			field.setEditable(false);
			field.putClientProperty("keybind", value);
			field.setToolTipText("Click and press the new shortcut");
			field.addKeyListener(new KeyAdapter() {
				@Override public void keyPressed(KeyEvent e) {
					Keybind key = new Keybind(e);
					field.putClientProperty("keybind", key);
					field.setText(key.toString());
					e.consume();
				}
			});
			return field;
		}
		if (type == String.class || type == int.class) {
			return new JTextField(String.valueOf(value), 18);
		}
		throw new IllegalArgumentException("Unsupported setting: " + method.getName());
	}

	private void save(Map<Method, JComponent> controls) {
		Map<Method, Object> values = new LinkedHashMap<>();
		try {
			for (Map.Entry<Method, JComponent> e : controls.entrySet()) {
				Method m = e.getKey();
				JComponent c = e.getValue();
				Object value;
				if (c instanceof JCheckBox) value = ((JCheckBox) c).isSelected();
				else if (c instanceof JComboBox) value = ((JComboBox<?>) c).getSelectedItem();
				else if (m.getReturnType() == Keybind.class) value = c.getClientProperty("keybind");
				else if (m.getReturnType() == int.class) {
					value = Integer.parseInt(((JTextField) c).getText().trim());
					Range range = m.getAnnotation(Range.class);
					if (range != null && ((Integer) value < range.min() || (Integer) value > range.max())) {
						throw new IllegalArgumentException(m.getAnnotation(ConfigItem.class).name() + " must be " + range.min() + "–" + range.max());
					}
				} else value = ((JTextField) c).getText().trim();
				values.put(m, value);
			}
		} catch (RuntimeException ex) {
			JOptionPane.showMessageDialog(frame, "Check your settings: " + ex.getMessage(), "Invalid value", JOptionPane.ERROR_MESSAGE);
			return;
		}
		boolean enableConnector = Boolean.TRUE.equals(values.entrySet().stream()
				.filter(e -> e.getKey().getName().equals("chatGptMcp")).map(Map.Entry::getValue).findFirst().orElse(false));
		boolean enableActions = Boolean.TRUE.equals(values.entrySet().stream()
				.filter(e -> e.getKey().getName().equals("chatGptMayAct")).map(Map.Entry::getValue).findFirst().orElse(false));
		if (enableActions && !config.chatGptMayAct() && JOptionPane.showConfirmDialog(frame,
				"ChatGPT may request in-game actions if Bridge/MCP actions are also enabled.\n"
						+ "Review every tool call and supervise the client. Continue?", "Allow ChatGPT actions?",
				JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) return;
		if (enableConnector && !config.chatGptMcp() && JOptionPane.showConfirmDialog(frame,
				"The private tunnel endpoint exposes quest and game state to software on this PC\n"
						+ "and, when connected, to your ChatGPT plugin. Continue?", "Enable ChatGPT connector?",
				JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) return;
		for (Map.Entry<Method, Object> entry : values.entrySet()) {
			manager.setConfiguration(BensQuestLabConfig.GROUP, entry.getKey().getAnnotation(ConfigItem.class).keyName(), entry.getValue());
		}
		JOptionPane.showMessageDialog(frame, "Settings saved. Mode and some recording settings apply on the next plugin start.");
	}

	private static String sectionTitle(String section) {
		switch (section) {
			case "mode": return "Quest";
			case "record": return "Recording";
			case "replay": return "Replay";
			case "integrations": return "Connections";
			case "wiki": return "OSRS Wiki";
			case "hotkeys": return "Hotkeys";
			case "mouse": return "Mouse";
			default: return section;
		}
	}

	private static int sectionOrder(String section) {
		switch (section) {
			case "mode": return 0;
			case "record": return 1;
			case "replay": return 2;
			case "integrations": return 3;
			case "wiki": return 4;
			case "hotkeys": return 5;
			case "mouse": return 6;
			default: return 7;
		}
	}

	private static String escape(String s) {
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}
}
