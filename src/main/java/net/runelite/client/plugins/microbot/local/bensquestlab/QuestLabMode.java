package net.runelite.client.plugins.microbot.local.bensquestlab;

/** What Quest Lab does after it is enabled. Recording runs alongside every mode. */
public enum QuestLabMode {
	RECORD_ONLY("Record only (you play)", false),
	REPLAY("Replay my recordings", true),
	QUEST_HELPER("Quest Helper autopilot", true),
	QH_GUIDED("Quest Helper guided (Quest Lab does each step)", true),
	SMART("Smart: replay, then Quest Helper guided, then autopilot", true);

	private final String label;
	private final boolean automated;

	QuestLabMode(String label, boolean automated) {
		this.label = label;
		this.automated = automated;
	}

	public boolean isAutomated() {
		return automated;
	}

	public String label() {
		return label;
	}

	@Override
	public String toString() {
		return label;
	}
}
