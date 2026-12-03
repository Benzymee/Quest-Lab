package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Decides the next dialogue step from what is on screen, Quest Helper's own recommended choices and the cached wiki
 * transcript. It never guesses: an option that is not an exact (punctuation- and case-insensitive) match, or that is
 * ambiguous between several on-screen options, ends in {@link Act#GIVE_UP} with the evidence. It also recognises
 * conversations that do not belong to the quest (bankers, shopkeepers) and repeated pages that mean the dialogue is
 * looping rather than progressing.
 */
final class QuestLabDialogue {
	private QuestLabDialogue() {
	}

	enum Act {
		/** Press continue: an ordinary page with no choice. */
		CONTINUE,
		/** Select the option at {@link Advice#index} (0-based). */
		CHOOSE,
		/** Close the dialogue: it does not belong to the quest, or it is looping. */
		CLOSE,
		/** Nothing to do yet. */
		WAIT,
		/** No safe answer exists; escalate instead of clicking. */
		GIVE_UP
	}

	enum Source { QUEST_HELPER, WIKI_TRANSCRIPT, NONE }

	static final class Advice {
		Act act = Act.WAIT;
		/** For CHOOSE: the exact on-screen option text. */
		String option = "";
		/** 0-based index of that option on screen. */
		int index = -1;
		Source source = Source.NONE;
		String reason = "";
		String dialogueText = "";
		List<String> options = new ArrayList<>();
		boolean repeated;

		boolean actionable() {
			return act == Act.CHOOSE || act == Act.CONTINUE || act == Act.CLOSE;
		}
	}

	private static final String[] UNRELATED = {"banker", "bank", "shopkeeper", "shop", "trade", "how may i help you",
			"what would you like to buy", "what are you interested in", "grand exchange", "deposit box", "welcome to"};

	static String norm(String s) {
		return s == null ? "" : s.toLowerCase(Locale.ROOT)
				.replaceAll("^\\s*\\[?\\d+\\]?\\s*", "")   // "[1] Yes." -> "yes."
				.replaceAll("[^a-z0-9 ]", " ")
				.replaceAll("\\s+", " ")
				.trim();
	}

	/** True when the option text ends with the recommended choice, the way Quest Helper matches its own choices. */
	static boolean matches(String option, String choice) {
		String o = norm(option);
		String c = norm(choice);
		if (o.isEmpty() || c.isEmpty()) {
			return false;
		}
		return o.equals(c) || o.endsWith(" " + c) || c.endsWith(" " + o);
	}

	/**
	 * @param open              a dialogue (or an option menu) is on screen
	 * @param text              the current dialogue text (may be empty while options are shown)
	 * @param options           on-screen option texts, in menu order (empty when only Continue is shown)
	 * @param questHelperChoices the choices Quest Helper's current step recommends, in preference order
	 * @param transcriptOptions options from the quest's cached wiki transcript
	 * @param history           every dialogue text/choice already seen for this step (for loops and repeats)
	 * @param stageChanged      the quest progress value changed since the last check
	 */
	static Advice advise(boolean open, String text, List<String> options, List<String> questHelperChoices,
			List<String> transcriptOptions, List<String> history, boolean stageChanged) {
		Advice a = new Advice();
		a.dialogueText = text == null ? "" : text;
		a.options = options == null ? new ArrayList<>() : new ArrayList<>(options);
		List<String> opts = a.options;
		List<String> hist = history == null ? new ArrayList<>() : history;
		boolean seen = !a.dialogueText.isEmpty() && hist.contains(norm(a.dialogueText));
		a.repeated = seen;

		if (!open) {
			a.act = Act.WAIT;
			a.reason = "no dialogue is open";
			return a;
		}

		// A choice menu: only an exact Quest Helper or unique transcript answer is acceptable.
		if (!opts.isEmpty()) {
			List<String> qh = questHelperChoices == null ? new ArrayList<>() : questHelperChoices;
			for (String choice : qh) {
				for (int i = 0; i < opts.size(); i++) {
					if (matches(opts.get(i), choice)) {
						a.act = Act.CHOOSE;
						a.index = i;
						a.option = opts.get(i);
						a.source = Source.QUEST_HELPER;
						a.reason = "Quest Helper recommends \"" + choice + "\"";
						return a;
					}
				}
			}
			List<String> wiki = transcriptOptions == null ? new ArrayList<>() : transcriptOptions;
			int bestIndex = -1;
			String bestText = "";
			int matches = 0;
			for (String t : wiki) {
				for (int i = 0; i < opts.size(); i++) {
					if (matches(opts.get(i), t)) {
						if (bestIndex != i) {
							matches++;
						}
						if (bestIndex < 0) {
							bestIndex = i;
							bestText = opts.get(i);
						}
					}
				}
			}
			if (bestIndex >= 0 && matches == 1) {
				a.act = Act.CHOOSE;
				a.index = bestIndex;
				a.option = bestText;
				a.source = Source.WIKI_TRANSCRIPT;
				a.reason = "the wiki transcript uniquely matches this option";
				return a;
			}
			if (matches > 1) {
				a.act = Act.GIVE_UP;
				a.reason = "several options match the wiki transcript; refusing to guess";
				return a;
			}
			a.act = Act.GIVE_UP;
			a.reason = "no exact Quest Helper or wiki answer for these options";
			return a;
		}

		// A page with only Continue.
		if (isUnrelated(a.dialogueText, questHelperChoices)) {
			a.act = Act.CLOSE;
			a.reason = "this conversation does not belong to the quest (banker/shop/other)";
			return a;
		}
		if (seen && !stageChanged) {
			a.act = Act.CLOSE;
			a.reason = "the same dialogue page is repeating with no quest progress";
			return a;
		}
		a.act = Act.CONTINUE;
		a.reason = seen ? "continuing a repeated page after progress" : "ordinary dialogue page";
		return a;
	}

	/**
	 * A banker/shopkeeper conversation has its own filler lines. It is only "unrelated" when Quest Helper wants no
	 * dialogue at all for this step, so a quest that genuinely talks to a shopkeeper is never closed.
	 */
	static boolean isUnrelated(String text, List<String> questHelperChoices) {
		if (questHelperChoices != null && !questHelperChoices.isEmpty()) {
			return false;
		}
		String t = norm(text);
		if (t.isEmpty()) {
			return false;
		}
		for (String u : UNRELATED) {
			if (t.contains(u)) {
				return true;
			}
		}
		return false;
	}
}
