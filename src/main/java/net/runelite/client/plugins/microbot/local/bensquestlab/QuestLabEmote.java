package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.awt.Rectangle;
import java.util.function.Supplier;
import net.runelite.api.ScriptID;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.questhelper.steps.emote.QuestEmote;
import net.runelite.client.plugins.microbot.util.combat.Rs2Combat;
import net.runelite.client.plugins.microbot.util.dialogues.Rs2Dialogue;
import net.runelite.client.plugins.microbot.util.tabs.Rs2Tab;

/** Exact Quest Helper emote/sprite mapping; no prose guesses and no replay after dispatch. */
final class QuestLabEmote {
	static QuestEmote resolve(String name) {
		for (QuestEmote e : QuestEmote.values()) if (QuestLabUi.norm(e.getName()).equals(QuestLabUi.norm(name))
				|| e.name().equalsIgnoreCase(name == null ? "" : name.replace(' ', '_'))) return e;
		return null;
	}

	static Supplier<QuestLabReplayScript.Result> action(String name) {
		QuestEmote emote = resolve(name);
		return new Supplier<QuestLabReplayScript.Result>() {
			boolean tabRequested;
			boolean dispatched;
			long started;
			String guideBefore = "";
			String questBefore = "";
			public QuestLabReplayScript.Result get() {
				if (emote == null) return QuestLabReplayScript.Result.FAILED;
				if (started == 0) started = System.nanoTime();
				if (System.nanoTime() - started > 8_000_000_000L) return dispatched || tabRequested
						? QuestLabReplayScript.Result.UNCONFIRMED : QuestLabReplayScript.Result.FAILED;
				QuestLabSnapshot s = QuestLabSnapshot.capture(null);
				if (!s.loggedIn || QuestLabGameReads.bankPinVisible() || s.amountPrompt || s.bankOpen || s.geOpen || s.shopOpen || Rs2Combat.inCombat()) {
					return dispatched ? QuestLabReplayScript.Result.UNCONFIRMED : QuestLabReplayScript.Result.FAILED;
				}
				QhStepReader.Guided g = QuestLabApi.onClient(QhStepReader::read);
				if (dispatched) {
					if (s.animation != -1 || g != null && questBefore.equals(g.quest) && !guideBefore.equals(g.signature)) {
						if (!guideBefore.isEmpty() && g != null && guideBefore.equals(g.signature)) return QuestLabReplayScript.Result.UNCONFIRMED;
						return QuestLabReplayScript.Result.DONE;
					}
					return QuestLabReplayScript.Result.WORKING;
				}
				if (s.inDialogue || s.animation != -1) return QuestLabReplayScript.Result.WORKING;
				Rectangle bounds = QuestLabApi.onClient(c -> {
					Widget container = c.getWidget(InterfaceID.Emote.CONTENTS);
					if (container == null || container.isHidden() || container.getDynamicChildren() == null) return null;
					for (Widget w : container.getDynamicChildren()) {
						if (w == null || w.isHidden() || w.getSpriteId() != emote.getSpriteId() || w.getActions() == null
								|| java.util.Arrays.stream(w.getActions()).noneMatch(x -> x != null && !x.isBlank())) continue;
						Rectangle rectangle = w.getBounds();
						if (!container.getBounds().contains(rectangle)) {
							int scroll = Math.max(0, Math.min(container.getScrollHeight(), w.getRelativeY() - container.getHeight() / 2));
							c.runScript(ScriptID.UPDATE_SCROLLBAR, InterfaceID.Emote.SCROLLBAR, InterfaceID.Emote.CONTENTS, scroll);
							return null;
						}
						return new Rectangle(rectangle);
					}
					return null;
				});
				if (bounds == null) {
					if (!tabRequested) { tabRequested = true; Rs2Tab.switchToEmotesTab(); }
					return QuestLabReplayScript.Result.WORKING;
				}
				guideBefore = g == null ? "" : g.signature; questBefore = g == null ? "" : g.quest;
				dispatched = true; // Set before dispatch: exceptions must never permit a second click.
				Microbot.getMouse().click(bounds);
				return QuestLabReplayScript.Result.WORKING;
			}
		};
	}
}
