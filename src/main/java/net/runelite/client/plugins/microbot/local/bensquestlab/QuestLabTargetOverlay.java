package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Polygon;
import javax.inject.Inject;
import net.runelite.api.Client;
import net.runelite.api.Perspective;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayUtil;

/** Outlines the replay target tile (dark orange) and the Quest Helper step tile (blue). */
public class QuestLabTargetOverlay extends Overlay {
	private static final Color TARGET = new Color(0xCC, 0x55, 0x00, 220);
	private static final Color TARGET_FILL = new Color(0xCC, 0x55, 0x00, 45);
	private static final Color QH = new Color(90, 150, 255, 200);

	private final Client client;
	private final BensQuestLabConfig config;
	private BensQuestLabPlugin plugin;

	@Inject
	QuestLabTargetOverlay(Client client, BensQuestLabConfig config) {
		this.client = client;
		this.config = config;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_SCENE);
	}

	void bind(BensQuestLabPlugin plugin) {
		this.plugin = plugin;
	}

	@Override
	public Dimension render(Graphics2D g) {
		BensQuestLabPlugin p = plugin;
		if (p == null || !config.targetHighlight()) {
			return null;
		}
		QuestLabReplayScript s = p.script();
		WorldPoint qh = p.recorder().qhStepTile();
		if (qh != null) {
			draw(g, qh, QH, null, null);
		}
		WorldPoint target = s.automationActive ? s.targetTile : null;
		if (target != null && !target.equals(qh)) {
			draw(g, target, TARGET, TARGET_FILL, s.targetLabel);
		}
		return null;
	}

	private void draw(Graphics2D g, WorldPoint wp, Color line, Color fill, String label) {
		if (client.getTopLevelWorldView() == null || wp.getPlane() != client.getTopLevelWorldView().getPlane()) {
			return;
		}
		LocalPoint lp = LocalPoint.fromWorld(client.getTopLevelWorldView(), wp);
		if (lp == null) {
			return;
		}
		Polygon poly = Perspective.getCanvasTilePoly(client, lp);
		if (poly == null) {
			return;
		}
		OverlayUtil.renderPolygon(g, poly, line, fill == null ? new Color(0, 0, 0, 0) : fill, new BasicStroke(2f));
		if (label != null && !label.isEmpty()) {
			net.runelite.api.Point text = Perspective.getCanvasTextLocation(client, g, lp, shorten(label), 40);
			if (text != null) {
				OverlayUtil.renderTextLocation(g, text, shorten(label), Color.WHITE);
			}
		}
	}

	private static String shorten(String s) {
		return s.length() > 48 ? s.substring(0, 45) + "…" : s;
	}
}
