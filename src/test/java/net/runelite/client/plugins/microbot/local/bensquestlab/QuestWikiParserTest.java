package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Fixtures are real OSRS Wiki pages (CC BY-NC-SA 3.0) saved from the API on 2026-11-22. */
public class QuestWikiParserTest {
	private static String fixture(String name) throws IOException {
		try (InputStream in = QuestWikiParserTest.class.getResourceAsStream("wiki/" + name)) {
			if (in == null) {
				throw new IOException("missing fixture " + name);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static QuestWikiInfo parse(String slug, String quest) throws IOException {
		return QuestWikiParser.parse(quest, quest, fixture(slug + ".page.wiki"), quest + "/Quick guide",
				fixture(slug + ".guide.wiki"), "Transcript:" + quest, fixture(slug + ".transcript.wiki"));
	}

	@Test
	public void questDetails() throws IOException {
		QuestWikiInfo cook = parse("cooks-assistant", "Cook's Assistant");
		assertEquals("Novice", cook.difficulty);
		assertEquals("Very Short", cook.length);
		assertArrayEquals(new int[]{3208, 3214, 0}, cook.startTile);
		assertTrue(cook.start.contains("Lumbridge Castle"));
		assertTrue(cook.items.contains("Bucket of milk"));

		QuestWikiInfo demon = parse("demon-slayer", "Demon Slayer");
		assertTrue(demon.kills.get(0).startsWith("Delrith"));
		assertFalse(demon.requirements.isEmpty());
		assertFalse("Delrith's fight section is a strategy", demon.strategies.isEmpty());
	}

	@Test
	public void quickGuideChatOptionsKeepOrderAndPosition() throws IOException {
		QuestWikiInfo demon = parse("demon-slayer", "Demon Slayer");
		assertEquals("Yes.", demon.chatOptions.get(0));
		assertTrue(demon.chatOptions.contains("Sir Prysin said you would give me the key."));
		QuestWikiInfo.GuideStep rovin = null;
		for (QuestWikiInfo.GuideStep s : demon.guide) {
			if (s.text.contains("Captain Rovin")) {
				rovin = s;
				break;
			}
		}
		assertTrue(rovin != null);
		assertEquals("First key", rovin.section);
		assertEquals(3, rovin.chat.get(0).position);
		assertEquals("Yes I know, but this is important.", rovin.chat.get(0).text);
		assertTrue("floor template rendered", rovin.text.contains("2nd floor"));
		for (QuestWikiInfo.GuideStep s : demon.guide) {
			assertFalse("no raw wikitext left: " + s.text, s.text.contains("{{") || s.text.contains("[["));
		}
	}

	@Test
	public void transcriptOptionsSpeakersAndQuestStart() throws IOException {
		QuestWikiInfo cook = parse("cooks-assistant", "Cook's Assistant");
		assertTrue(cook.transcriptOptions.contains("What's wrong?"));
		assertEquals(List.of("Yes."), cook.questStartOptions);
		assertEquals(List.of("Cook"), cook.speakers);
		boolean sawSelect = false;
		for (QuestWikiInfo.TLine l : cook.transcript) {
			if ("SELECT".equals(l.kind) && l.text.startsWith("Start the Cook's Assistant quest")) {
				sawSelect = true;
			}
		}
		assertTrue(sawSelect);
	}

	@Test
	public void conversationTabsAreNotOptions() throws IOException {
		QuestWikiInfo info = QuestWikiParser.parse("Romeo & Juliet", "", null, "", null, "Transcript:Romeo & Juliet",
				fixture("romeo-juliet.transcript.wiki"));
		for (String o : info.transcriptOptions) {
			assertFalse(o, o.matches("Dialogue \\d+"));
		}
		assertTrue(info.speakers.contains("Juliet"));
	}

	@Test
	public void cleanerHandlesCommonTemplates() {
		assertEquals("32 Quest points", QuestWikiParser.clean("{{SCP|Quest|32}} [[Quest points|Quest points]]"));
		assertEquals("ground floor of the castle", QuestWikiParser.clean("{{FloorNumber|uk=0}} of the [[Lumbridge Castle|castle]]"));
		assertEquals("Buy for coins", QuestWikiParser.clean("Buy for {{Coins|{{GEP|Egg|1}} + {{GEP|Pot of flour|1}}}}"));
		assertEquals("bold text", QuestWikiParser.clean("'''bold''' ''text''[[File:x.png|link=y]]"));
	}

	@Test
	public void guideStepMatchesQuestHelperText() throws IOException {
		QuestWikiInfo demon = parse("demon-slayer", "Demon Slayer");
		int i = QuestWikiStore.matchGuideStep(demon, "Talk to Captain Rovin in the north-west tower of Varrock Palace.");
		assertTrue(i >= 0);
		assertTrue(demon.guide.get(i).text.contains("Captain Rovin"));
	}

	@Test
	public void analyserFlagsDialogueMissingFromTranscript() throws IOException {
		QuestWikiInfo cook = parse("cooks-assistant", "Cook's Assistant");
		QuestPlan plan = new QuestPlan();
		plan.quest = "Cook's Assistant";
		QuestPlan.Step s = new QuestPlan.Step();
		s.dialogue = new ArrayList<>(List.of("What's wrong?", "Yes.", "Tell me a joke."));
		plan.steps.add(s);
		QuestLabAnalyzer.crossCheck(plan, cook);
		assertTrue(plan.wikiChecked);
		assertEquals(List.of("Tell me a joke."), plan.dialogueNotInTranscript);
		assertTrue(plan.wikiTranscript.endsWith("Transcript:Cook's_Assistant"));
		String report = new QuestLabAnalyzer().report(plan);
		assertTrue(report.contains("OSRS Wiki cross-check"));
		assertTrue(report.contains("Tell me a joke."));
	}
}
