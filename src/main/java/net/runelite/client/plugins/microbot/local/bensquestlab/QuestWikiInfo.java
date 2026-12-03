package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.List;

/**
 * Everything Quest Lab knows about a quest from the OSRS Wiki: quest details, quick guide,
 * walkthrough/strategy sections and the dialogue transcript. Parsed from cached wikitext
 * (see {@link QuestWikiParser}); plain fields so Gson can store it as info.json.
 *
 * <p>Content: oldschool.runescape.wiki, CC BY-NC-SA 3.0. Kept locally only.
 */
final class QuestWikiInfo {
	static final String SOURCE = "Old School RuneScape Wiki (oldschool.runescape.wiki), CC BY-NC-SA 3.0";

	int parserVersion;
	String quest = "";
	String page = "";
	String quickGuidePage = "";
	String transcriptPage = "";
	boolean hasPage;
	boolean hasQuickGuide;
	boolean hasTranscript;
	long fetchedAt;

	// Quest details
	String start = "";
	int[] startTile;
	String difficulty = "";
	String length = "";
	String description = "";
	List<String> requirements = new ArrayList<>();
	List<String> items = new ArrayList<>();
	List<String> recommended = new ArrayList<>();
	List<String> kills = new ArrayList<>();

	// Quick guide
	List<GuideStep> guide = new ArrayList<>();
	/** Every quick-guide chat option in walkthrough order, e.g. "What's wrong?". */
	List<String> chatOptions = new ArrayList<>();

	// Main page
	List<Section> walkthrough = new ArrayList<>();
	/** Walkthrough sections about fights/bosses (headings with strategy, boss, fight, defeat, kill...). */
	List<Section> strategies = new ArrayList<>();

	// Transcript
	List<TLine> transcript = new ArrayList<>();
	List<String> transcriptOptions = new ArrayList<>();
	/** The option that accepts the quest ("Yes." under "Start the X quest?"). */
	List<String> questStartOptions = new ArrayList<>();
	List<String> speakers = new ArrayList<>();

	String url() {
		return url(page.isEmpty() ? quest : page);
	}

	static String url(String title) {
		return "https://oldschool.runescape.wiki/w/" + title.replace(' ', '_');
	}

	static final class GuideStep {
		String section = "";
		/** 1 = a checklist step, 2+ = a sub-note of the step above. */
		int depth = 1;
		String text = "";
		List<ChatOption> chat = new ArrayList<>();
	}

	static final class ChatOption {
		/** Menu position from the guide ({{Chat option|1Yes.}} = 1), 0 when not given. */
		int position;
		String text = "";

		ChatOption() {
		}

		ChatOption(int position, String text) {
			this.position = position;
			this.text = text;
		}
	}

	static final class Section {
		String heading = "";
		int level = 2;
		String text = "";

		Section() {
		}

		Section(String heading, int level, String text) {
			this.heading = heading;
			this.level = level;
			this.text = text;
		}
	}

	/** One transcript line: SPEAKER, OPTION, SELECT (menu title), CONDITION, ACTION, BOX or HEADING. */
	static final class TLine {
		int depth;
		String kind = "";
		String speaker = "";
		String text = "";

		TLine() {
		}

		TLine(int depth, String kind, String speaker, String text) {
			this.depth = depth;
			this.kind = kind;
			this.speaker = speaker;
			this.text = text;
		}
	}
}
