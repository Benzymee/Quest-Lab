package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.runelite.api.Skill;
import net.runelite.client.plugins.microbot.util.magic.Rs2Spells;
import net.runelite.client.plugins.microbot.util.prayer.Rs2PrayerEnum;
import org.junit.Test;

public class QuestLabControlsTest {
	@Test public void policyProtectsItemsAndCapsSessionSpending() {
		QuestLabPolicy policy = new QuestLabPolicy(new BensQuestLabConfig() {
			@Override public String protectedItems() { return "4151, 11840 ;abc"; }
			@Override public int sessionSpendLimit() { return 1000; }
		});
		assertTrue(policy.isProtected(4151));
		assertTrue(policy.isProtected(11840));
		assertFalse(policy.isProtected(995));
		assertTrue(policy.reserve(600));
		assertFalse("over budget", policy.reserve(500));
		policy.record(400);
		assertEquals(0, policy.remainingBudget());
		assertFalse(policy.reserve(1));
	}

	@Test public void zeroBudgetMeansNoPurchases() {
		QuestLabPolicy policy = new QuestLabPolicy(new BensQuestLabConfig() {
			@Override public int sessionSpendLimit() { return 0; }
		});
		assertEquals(0, policy.remainingBudget());
		assertFalse(policy.reserve(1));
	}

	@Test public void storeKeepsVerifiedFlagsCheckpointsPresetsAndFlagsOldRevisions() throws Exception {
		Path dir = Files.createTempDirectory("questlab-store");
		QuestLabStore store = new QuestLabStore(dir);
		QuestLabStore.Memory m = store.remember("construction", "Build via the hotspot menu", true, 230);
		store.remember("route", "guess: shortcut", false, 231);
		List<Map<String, Object>> hits = store.recall("hotspot", 231, 10);
		assertEquals(1, hits.size());
		assertEquals(Boolean.TRUE, hits.get(0).get("verified"));
		assertEquals(Boolean.TRUE, hits.get(0).get("possiblyOutdated"));
		assertTrue(store.forget(m.id));
		assertTrue(store.recall("hotspot", 231, 10).isEmpty());

		store.checkpoint("Daddy's Home", "finish quest", "buy cloth", List.of("withdraw coins"), "");
		QuestLabStore.Checkpoint c = store.checkpoint("Daddy's Home", "", "build", List.of("buy cloth", "withdraw coins"), "");
		assertEquals(List.of("withdraw coins", "buy cloth"), c.completed);
		assertEquals("build", new QuestLabStore(dir).task("daddys home").step);

		QuestLabStore.Preset p = new QuestLabStore.Preset();
		p.name = "Construction";
		p.items.put(960, 10);
		store.savePreset(p);
		assertEquals(Integer.valueOf(10), new QuestLabStore(dir).preset("construction").items.get(960));
		store.logTransaction(Map.of("kind", "shop_buy"));
		assertEquals(1, store.transactions(10).size());
	}

	@Test public void namesResolveForPrayersSpellsAndSkills() {
		assertEquals(Rs2PrayerEnum.THICK_SKIN, QuestLabControls.prayer("thick skin"));
		assertEquals(Rs2PrayerEnum.THICK_SKIN, QuestLabControls.prayer("THICK_SKIN"));
		assertNull(QuestLabControls.prayer("no such prayer"));
		assertEquals(Rs2Spells.CONFUSE, QuestLabControls.spell("confuse"));
		assertNull(QuestLabControls.spell("fireball of doom"));
		assertEquals(Skill.WOODCUTTING, QuestLabControls.skill("Woodcutting"));
	}

	@Test public void tradeExpectationsAreExactAndTextIsPlain() {
		assertEquals(Map.of(995, 5000), QuestLabControls.expectedOffer(Map.of("995", 5000.0)));
		assertTrue(QuestLabControls.expectedOffer(Map.of()).isEmpty());
		assertNull(QuestLabControls.expectedOffer("not a map"));
		assertNull(QuestLabControls.expectedOffer(Map.of("x", 1)));
		assertTrue(QuestLabControls.SAFE_TEXT.matcher("Bolt of cloth").matches());
		assertFalse(QuestLabControls.SAFE_TEXT.matcher("<col=ff0000>hi").matches());
		assertFalse(QuestLabControls.SAFE_TEXT.matcher("line\nbreak").matches());
		assertFalse(QuestLabControls.SAFE_TEXT.matcher("").matches());
	}

	@Test public void cameraYawWrapsAround() {
		assertEquals(10, QuestLabControls.angleDiff(2043, 5));
		assertEquals(1024, QuestLabControls.angleDiff(0, 1024));
	}

	@Test public void selfVerifiedJobsNeedDone() {
		QuestLabSnapshot s = new QuestLabSnapshot();
		s.loggedIn = true;
		QuestLabEvidence.Changes c = QuestLabEvidence.compare(s, s);
		assertTrue(QuestLabEvidence.verdict(new QuestLabEvidence.Expect("prayer_set"), "DONE", c, s).verified);
		assertFalse(QuestLabEvidence.verdict(new QuestLabEvidence.Expect("prayer_set"), "UNCONFIRMED", c, s).verified);
		assertFalse("chat is never self-verified", QuestLabEvidence.verdict(new QuestLabEvidence.Expect("chat_send"), "DONE", c, s).verified);
	}

	@Test public void newActionsNeedTheirSwitches() {
		BensQuestLabConfig actOnly = new BensQuestLabConfig() {
			@Override public boolean allowBridgeAutomation() { return true; }
		};
		QuestLabApi api = new QuestLabApi(actOnly, null, null, null, null, () -> "");
		for (String path : new String[]{"/questlab/combat/attack", "/questlab/combat/fight", "/questlab/world/hop",
				"/questlab/trade/request", "/questlab/chat/send"}) {
			Map<?, ?> r = (Map<?, ?>) api.handle("POST", path, Map.of(), Map.of());
			assertEquals(path, Boolean.FALSE, r.get("success"));
			assertTrue(path + ": " + r.get("message"), String.valueOf(r.get("message")).startsWith("PERMISSION_DENIED")
					|| String.valueOf(r.get("message")).startsWith("DANGEROUS_ACTION_BLOCKED"));
		}
		QuestLabApi none = new QuestLabApi(new BensQuestLabConfig() { }, null, null, null, null, () -> "");
		for (String path : new String[]{"/questlab/prayer/set", "/questlab/magic/cast", "/questlab/skill/gather", "/questlab/consume",
				"/questlab/camera/set", "/questlab/bank/tab", "/questlab/preset/load", "/questlab/ui/input-text"}) {
			Map<?, ?> r = (Map<?, ?>) none.handle("POST", path, Map.of(), Map.of());
			assertEquals(path, Boolean.FALSE, r.get("success"));
		}
	}
}
