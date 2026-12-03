package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabDialogue.Act;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabDialogue.Advice;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabDialogue.Source;
import org.junit.Test;

public class QuestLabDialogueTest {
	private static final List<String> NONE = Collections.emptyList();
	private static final List<String> NONE2 = Collections.emptyList();

	private static Advice advise(boolean open, String text, List<String> options, List<String> qh, List<String> wiki,
			List<String> history, boolean stageChanged) {
		return QuestLabDialogue.advise(open, text, options, qh, wiki, history, stageChanged);
	}

	@Test public void aQuestHelperChoiceIsSelectedIgnoringNumberingAndPunctuation() {
		Advice a = advise(true, "What do you want?", Arrays.asList("[1] Yes.", "No."), Arrays.asList("Yes."), NONE,
				NONE2, false);
		assertEquals(Act.CHOOSE, a.act);
		assertEquals(0, a.index);
		assertEquals("[1] Yes.", a.option);
		assertEquals(Source.QUEST_HELPER, a.source);
	}

	@Test public void questHelperChoicesAreTriedInTheirOwnPreferenceOrder() {
		Advice a = advise(true, "Pick", Arrays.asList("[1] I have the pot.", "[2] I don't."),
				Arrays.asList("I don't.", "I have the pot."), NONE, NONE2, false);
		assertEquals("the first recommended choice that has a matching option wins", 1, a.index);
	}

	@Test public void aUniqueWikiTranscriptOptionIsUsedWhenQuestHelperHasNoChoice() {
		Advice a = advise(true, "Hmm?", Arrays.asList("Never mind.", "What?"), NONE, Arrays.asList("What?"), NONE2, false);
		assertEquals(Act.CHOOSE, a.act);
		assertEquals(Source.WIKI_TRANSCRIPT, a.source);
		assertEquals(1, a.index);
	}

	@Test public void anAmbiguousOrUnknownChoiceIsNeverGuessed() {
		Advice ambiguous = advise(true, "Pick", Arrays.asList("Yes.", "Yes"), NONE, Arrays.asList("Yes"), NONE2, false);
		assertEquals(Act.GIVE_UP, ambiguous.act);
		assertEquals(Source.NONE, ambiguous.source);
		Advice unknown = advise(true, "Pick", Arrays.asList("Something odd"), NONE, NONE, NONE2, false);
		assertEquals(Act.GIVE_UP, unknown.act);
		assertTrue(unknown.options.contains("Something odd"));
	}

	@Test public void anOrdinaryPageIsContinued() {
		Advice a = advise(true, "The cook looks worried.", NONE, NONE, NONE, NONE2, false);
		assertEquals(Act.CONTINUE, a.act);
	}

	@Test public void aPageThatKeepsComingBackIsClosedUnlessThereWasProgress() {
		List<String> history = Arrays.asList(QuestLabDialogue.norm("The cook looks worried."));
		Advice again = advise(true, "The cook looks worried.", NONE, NONE, NONE, history, false);
		assertEquals(Act.CLOSE, again.act);
		assertTrue(again.repeated);
		Advice afterProgress = advise(true, "The cook looks worried.", NONE, NONE, NONE, history, true);
		assertEquals("a stage change means it is not a loop", Act.CONTINUE, afterProgress.act);
	}

	@Test public void aBankerOrShopkeeperConversationIsRecognisedAsUnrelatedAndClosed() {
		Advice banker = advise(true, "Good day. How may I help you?", NONE, NONE, NONE, NONE2, false);
		assertEquals(Act.CLOSE, banker.act);
		assertTrue(banker.reason.contains("does not belong"));
		Advice questShopkeeper = advise(true, "What would you like to buy?", Arrays.asList("I need a bucket."),
				NONE, NONE, NONE2, false);
		assertEquals("a quest that talks to a shopkeeper is not closed", Act.GIVE_UP, questShopkeeper.act);
	}

	@Test public void nothingIsAdvisedWhileNoDialogueIsOpen() {
		assertEquals(Act.WAIT, advise(false, "", NONE, NONE, NONE, NONE2, false).act);
	}

	@Test public void matchingIsCaseAndPunctuationInsensitive() {
		assertTrue(QuestLabDialogue.matches("[3] yes, please!", "Yes please"));
		assertFalse(QuestLabDialogue.matches("No.", "Yes."));
	}
}
