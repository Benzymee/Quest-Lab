package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import javax.inject.Inject;
import net.runelite.client.ui.overlay.OverlayPanel;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.components.LineComponent;
import net.runelite.client.ui.overlay.components.TitleComponent;

/** Top-left status panel: recording state, quest + stage, run status, Quest Helper step. */
public class QuestLabOverlay extends OverlayPanel {
	private static final Color ORANGE = new Color(0xCC, 0x55, 0x00);
	private static final Color REC = new Color(230, 60, 60);

	private final BensQuestLabConfig config;
	private BensQuestLabPlugin plugin;

	@Inject
	QuestLabOverlay(BensQuestLabConfig config) {
		this.config = config;
		setPosition(OverlayPosition.TOP_LEFT);
	}

	void bind(BensQuestLabPlugin plugin) {
		this.plugin = plugin;
	}

	@Override
	public Dimension render(Graphics2D graphics) {
		BensQuestLabPlugin p = plugin;
		if (p == null || !config.showOverlay()) {
			return null;
		}
		panelComponent.setPreferredSize(new Dimension(230, 0));
		panelComponent.getChildren().add(TitleComponent.builder()
				.text("Quest Lab " + BensQuestLabPlugin.version)
				.color(ORANGE)
				.build());
		QuestLabRecorder rec = p.recorder();
		String recText = !rec.isRecording() ? "off" : rec.isPaused() ? "PAUSED" : "● REC " + p.recordingClock();
		panelComponent.getChildren().add(LineComponent.builder()
				.left("Recording").right(recText)
				.rightColor(rec.isRecording() && !rec.isPaused() ? REC : Color.LIGHT_GRAY)
				.build());
		panelComponent.getChildren().add(LineComponent.builder()
				.left("Quest").right(p.questLabel())
				.build());
		panelComponent.getChildren().add(LineComponent.builder()
				.left("Stage").right(p.stageLabel())
				.build());
		String guide = p.guideLine();
		if (!guide.isEmpty()) {
			panelComponent.getChildren().add(LineComponent.builder()
					.left("Guide: " + (guide.length() > 70 ? guide.substring(0, 67) + "…" : guide))
					.leftColor(new Color(255, 176, 96))
					.build());
		}
		QuestLabReplayScript s = p.script();
		panelComponent.getChildren().add(LineComponent.builder()
				.left("Run").right(s.automationActive ? s.runMode.name() + (s.userPaused ? " (paused)" : "") : "-")
				.build());
		String status = s.automationActive ? s.status : rec.lastSummary();
		if (status != null && !status.isEmpty()) {
			panelComponent.getChildren().add(LineComponent.builder()
					.left(status.length() > 60 ? status.substring(0, 57) + "…" : status)
					.leftColor(Color.WHITE)
					.build());
		}
		return super.render(graphics);
	}
}
