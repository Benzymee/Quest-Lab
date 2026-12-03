package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.ItemComposition;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.util.grandexchange.Rs2GrandExchange;
import net.runelite.client.plugins.microbot.util.grandexchange.models.ItemMappingData;
import net.runelite.client.plugins.microbot.util.grandexchange.models.WikiPrice;

/** Grand Exchange observation and offer evidence. Offers are read from the client, never inferred from clicks. */
final class QuestLabGe {
	private QuestLabGe() {
	}

	/** One slot as comparable evidence: itemId, total, price, state, done-so-far. Empty slots are absent. */
	static final class Offer {
		final int slot;
		final int itemId;
		final int total;
		final int price;
		final int done;
		final int spent;
		final String state;

		Offer(int slot, int itemId, int total, int price, int done, int spent, String state) {
			this.slot = slot;
			this.itemId = itemId;
			this.total = total;
			this.price = price;
			this.done = done;
			this.spent = spent;
			this.state = state;
		}

		boolean buying() {
			return state.startsWith("BUY") || state.equals("BOUGHT") || state.equals("CANCELLED_BUY");
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("slot", slot);
			m.put("itemId", itemId);
			m.put("state", state);
			m.put("quantity", total);
			m.put("filled", done);
			m.put("unitPrice", price);
			m.put("spent", spent);
			m.put("averagePrice", done > 0 ? spent / done : 0);
			m.put("complete", state.equals("BOUGHT") || state.equals("SOLD"));
			return m;
		}
	}

	/** Client thread. */
	static List<Offer> offers(Client c) {
		List<Offer> out = new ArrayList<>();
		GrandExchangeOffer[] all = c.getGrandExchangeOffers();
		if (all == null) return out;
		for (int i = 0; i < all.length; i++) {
			GrandExchangeOffer o = all[i];
			if (o == null || o.getItemId() <= 0 || o.getState() == GrandExchangeOfferState.EMPTY) continue;
			out.add(new Offer(i, o.getItemId(), clamp(o.getTotalQuantity()), clamp(o.getPrice()), clamp(o.getQuantitySold()),
					clamp(o.getSpent()), o.getState().name()));
		}
		return out;
	}

	private static int clamp(long v) {
		return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v));
	}

	/** A matching offer that was not there before: the offer exists. It says nothing about the purchase completing. */
	static boolean offerCreated(List<Offer> before, List<Offer> after, int itemId, int quantity, int price, boolean buy) {
		for (Offer a : after) {
			if (a.itemId != itemId || a.total != quantity || a.price != price || a.buying() != buy) continue;
			boolean existed = before.stream().anyMatch(b -> b.slot == a.slot && b.itemId == a.itemId && b.total == a.total
					&& b.price == a.price && b.buying() == a.buying());
			if (!existed) return true;
		}
		return false;
	}

	static boolean hasOfferFor(List<Offer> offers, int itemId) {
		return offers.stream().anyMatch(o -> o.itemId == itemId);
	}

	static Map<String, Object> status() {
		Map<String, Object> m = new LinkedHashMap<>();
		List<Map<String, Object>> rows = Microbot.getClientThread().runOnClientThreadOptional(() -> {
			Client c = Microbot.getClient();
			List<Map<String, Object>> r = new ArrayList<>();
			for (Offer o : offers(c)) {
				Map<String, Object> row = o.toMap();
				ItemComposition def = c.getItemDefinition(o.itemId);
				row.put("name", def == null ? "" : def.getName());
				r.add(row);
			}
			return r;
		}).orElse(new ArrayList<>());
		m.put("open", isOpen());
		m.put("offers", rows);
		m.put("freeSlots", Math.max(0, 8 - rows.size()));
		m.put("note", "Offer states come from the client. A BOUGHT/SOLD offer still has to be collected.");
		return m;
	}

	static boolean isOpen() {
		try {
			return Rs2GrandExchange.isOpen();
		} catch (RuntimeException e) {
			return false;
		}
	}

	/** Network lookup of wiki prices and item metadata; values are guidance, not a quote. */
	static Map<String, Object> price(int itemId) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("itemId", itemId);
		try {
			WikiPrice p = Rs2GrandExchange.getRealTimePrices(itemId);
			if (p != null) {
				m.put("instantBuy", p.buyPrice);
				m.put("instantSell", p.sellPrice);
				m.put("volume", p.volume);
			}
		} catch (RuntimeException e) {
			m.put("priceError", e.getClass().getSimpleName());
		}
		try {
			ItemMappingData d = Rs2GrandExchange.getItemMappingData(itemId);
			if (d != null) {
				m.put("name", d.name);
				m.put("members", d.members);
				m.put("buyLimit4h", d.tradeLimitPer4Hours);
				m.put("storeValue", d.value);
			}
		} catch (RuntimeException e) {
			m.put("mappingError", e.getClass().getSimpleName());
		}
		m.put("note", "OSRS Wiki real-time prices; the offer price you set is what the GE uses.");
		return m;
	}
}
