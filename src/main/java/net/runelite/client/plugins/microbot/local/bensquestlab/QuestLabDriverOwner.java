package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Single-writer arbitration for everything that can issue game input: Quest Helper's own autopilot, Quest Lab's guided
 * engine, an AI intervention, the human player and the recovery logic. Exactly one owner exists at a time. A hand-over
 * first quiesces the current owner and verifies it stopped; if that cannot be verified the request is refused with
 * {@code DRIVER_BUSY} rather than letting two drivers click at once.
 *
 * <p>Owners hold a lease that they renew while active. A lease that lapses (crashed supervisor, lost connection) is
 * reclaimed on the next acquire, so a stale owner can never become a permanent {@code DRIVER_BUSY}. Emergency stop is
 * absorbing: nothing can acquire until it is explicitly cleared.
 */
final class QuestLabDriverOwner {
	enum Owner {
		IDLE, QUEST_HELPER_AUTOPILOT, GUIDED, AI_INTERVENTION, MANUAL, RECOVERY, EMERGENCY_STOP;

		/** Owners that must be renewed; manual control and idle never expire. */
		boolean leased() {
			return this == QUEST_HELPER_AUTOPILOT || this == GUIDED || this == AI_INTERVENTION || this == RECOVERY;
		}
	}

	/** Implemented by the host: stop the named owner from issuing input and report whether that is verified. */
	interface Quiescer {
		boolean quiesce(Owner owner);
	}

	static final class Transition {
		final long at;
		final Owner from;
		final Owner to;
		final String holder;
		final String reason;
		final boolean ok;

		Transition(long at, Owner from, Owner to, String holder, String reason, boolean ok) {
			this.at = at;
			this.from = from;
			this.to = to;
			this.holder = holder;
			this.reason = reason;
			this.ok = ok;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("at", at);
			m.put("from", from.name());
			m.put("to", to.name());
			m.put("holder", holder);
			m.put("reason", reason);
			m.put("ok", ok);
			return m;
		}
	}

	static final long DEFAULT_LEASE_MS = 300_000L;
	private static final int HISTORY = 60;

	private final Quiescer quiescer;
	private final LongSupplier clock;
	private final long leaseMs;
	private final Deque<Transition> history = new ArrayDeque<>();
	private Owner owner = Owner.IDLE;
	private String holder = "";
	private String reason = "";
	private long since;
	private long renewedAt;
	private String emergencyReason = "";

	QuestLabDriverOwner(Quiescer quiescer, LongSupplier clock, long leaseMs) {
		this.quiescer = quiescer;
		this.clock = clock;
		this.leaseMs = leaseMs;
		this.since = clock.getAsLong();
		this.renewedAt = since;
	}

	QuestLabDriverOwner(Quiescer quiescer) {
		this(quiescer, System::currentTimeMillis, DEFAULT_LEASE_MS);
	}

	synchronized Owner owner() {
		return owner;
	}

	synchronized boolean isEmergency() {
		return owner == Owner.EMERGENCY_STOP;
	}

	synchronized boolean leaseExpired() {
		return owner.leased() && clock.getAsLong() - renewedAt > leaseMs;
	}

	/** Renew the lease; only the current owner may. */
	synchronized boolean touch(Owner who) {
		if (owner != who) {
			return false;
		}
		renewedAt = clock.getAsLong();
		return true;
	}

	/**
	 * Take ownership. Idempotent for the current owner. Otherwise the current owner is quiesced and verified first.
	 */
	synchronized Map<String, Object> acquire(Owner want, String who, String why) {
		long now = clock.getAsLong();
		if (want == Owner.EMERGENCY_STOP) {
			return emergencyStop(why);
		}
		if (owner == Owner.EMERGENCY_STOP) {
			return refuse("EMERGENCY_STOP", "emergency stop is latched: " + emergencyReason + "; clear it before starting a driver");
		}
		if (want == Owner.IDLE) {
			return release(owner, why);
		}
		if (owner == want) {
			renewedAt = now;
			holder = who;
			return ok(false);
		}
		boolean stale = owner.leased() && now - renewedAt > leaseMs;
		if (owner != Owner.IDLE) {
			boolean stopped;
			try {
				stopped = quiescer == null || quiescer.quiesce(owner);
			} catch (RuntimeException e) {
				stopped = false;
			}
			if (!stopped && !stale) {
				record(owner, want, who, "refused: " + owner + " did not verify stopped", false);
				Map<String, Object> m = refuse("DRIVER_BUSY", owner + " is still active and its input could not be verified stopped");
				m.put("heldMs", now - since);
				return m;
			}
		}
		Owner from = owner;
		owner = want;
		holder = who;
		reason = why == null ? "" : why;
		since = now;
		renewedAt = now;
		record(from, want, who, why, true);
		return ok(stale);
	}

	/** Give up ownership. A release by a non-owner is a no-op that reports the real owner. */
	synchronized Map<String, Object> release(Owner who, String why) {
		if (owner == Owner.EMERGENCY_STOP) {
			return refuse("EMERGENCY_STOP", "emergency stop is latched");
		}
		if (owner != who) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("success", true);
			m.put("changed", false);
			m.put("owner", owner.name());
			return m;
		}
		Owner from = owner;
		owner = Owner.IDLE;
		holder = "";
		reason = why == null ? "" : why;
		since = clock.getAsLong();
		renewedAt = since;
		record(from, Owner.IDLE, "", why, true);
		Map<String, Object> m = ok(false);
		m.put("changed", true);
		return m;
	}

	/** Absorbing: quiesces whoever owns input and latches until {@link #clearEmergency()}. */
	synchronized Map<String, Object> emergencyStop(String why) {
		Owner from = owner;
		if (from != Owner.EMERGENCY_STOP && quiescer != null) {
			try {
				quiescer.quiesce(from);
			} catch (RuntimeException ignored) {
				// The latch still applies; the host must not act while it is set.
			}
		}
		emergencyReason = why == null ? "emergency stop" : why;
		owner = Owner.EMERGENCY_STOP;
		holder = "";
		reason = emergencyReason;
		since = clock.getAsLong();
		record(from, Owner.EMERGENCY_STOP, "", emergencyReason, true);
		return ok(false);
	}

	synchronized Map<String, Object> clearEmergency(String why) {
		if (owner != Owner.EMERGENCY_STOP) {
			return ok(false);
		}
		owner = Owner.IDLE;
		holder = "";
		reason = why == null ? "" : why;
		since = clock.getAsLong();
		renewedAt = since;
		emergencyReason = "";
		record(Owner.EMERGENCY_STOP, Owner.IDLE, "", why, true);
		return ok(false);
	}

	synchronized Map<String, Object> snapshot() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("owner", owner.name());
		m.put("holder", holder);
		m.put("reason", reason);
		m.put("sinceMs", clock.getAsLong() - since);
		m.put("leaseExpired", leaseExpired());
		List<Object> h = new ArrayList<>();
		for (Transition t : history) {
			h.add(t.toMap());
		}
		m.put("recentTransitions", h);
		return m;
	}

	private Map<String, Object> ok(boolean reclaimedStale) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("owner", owner.name());
		m.put("reclaimedStale", reclaimedStale);
		return m;
	}

	private Map<String, Object> refuse(String code, String message) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", false);
		m.put("code", code);
		m.put("message", code + ": " + message);
		m.put("owner", owner.name());
		return m;
	}

	private void record(Owner from, Owner to, String who, String why, boolean ok) {
		history.addFirst(new Transition(clock.getAsLong(), from, to, who == null ? "" : who, why == null ? "" : why, ok));
		while (history.size() > HISTORY) {
			history.removeLast();
		}
	}
}
