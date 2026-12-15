package spectrum255.rogueengine.instance;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.SelectionRequest;

/**
 * In-memory holding area for box creations that arrived while a prebuilt compile was still running. Nothing
 * is persisted, so every entry carries its own deadline and a restart simply drops the queue. Draining runs
 * on the server thread because creating a dimension does.
 */
public final class CreationQueue {
	public static final int MAX_PENDING = 8;
	private static final long DEADLINE_NANOS = 10L * 60L * 1_000_000_000L;
	private static final long PROBE_INTERVAL_NANOS = 1_000_000_000L;

	private final CompilerProbe probe;
	private final Retry retry;
	private final BooleanSupplier stopping;
	private final Notifier notifier;
	private final LongSupplier clock;
	private final Map<String, Slot> pending = new LinkedHashMap<>();

	public CreationQueue(CompilerProbe probe, Retry retry, BooleanSupplier stopping, Notifier notifier) {
		this(probe, retry, stopping, notifier, System::nanoTime);
	}

	CreationQueue(CompilerProbe probe, Retry retry, BooleanSupplier stopping, Notifier notifier,
			LongSupplier clock) {
		this.probe = probe;
		this.retry = retry;
		this.stopping = stopping;
		this.notifier = notifier;
		this.clock = clock;
	}

	public OfferResult offer(DeferredCreation request) {
		String key = BoxManager.normalizeName(request.name());
		if (pending.containsKey(key)) {
			return new OfferRejected("Box creation already queued: " + request.name());
		}
		if (pending.size() >= MAX_PENDING) {
			return new OfferRejected("Too many queued box creations: " + MAX_PENDING);
		}
		pending.put(key, new Slot(request, clock.getAsLong() + DEADLINE_NANOS));
		return new OfferAccepted(request);
	}

	public int size() {
		return pending.size();
	}

	/** The holding window advertised to players, in seconds. */
	public static long deadlineSeconds() {
		return DEADLINE_NANOS / 1_000_000_000L;
	}

	public int waitingOn(String cacheKey) {
		return (int) pending.values().stream().filter(slot -> slot.request.cacheKey().equals(cacheKey)).count();
	}

	public long earliestRemainingSeconds(String cacheKey) {
		long now = clock.getAsLong();
		return pending.values().stream()
				.filter(slot -> slot.request.cacheKey().equals(cacheKey))
				.mapToLong(slot -> Math.max(0L, (slot.deadlineNanos - now) / 1_000_000_000L))
				.min().orElse(0L);
	}

	public void clear() {
		pending.clear();
	}

	public void tick() {
		if (stopping.getAsBoolean()) {
			for (Slot slot : pending.values()) {
				RogueEngine.LOGGER.info("Dropped queued box creation {} because the server is stopping",
						slot.request.name());
			}
			pending.clear();
			return;
		}
		long now = clock.getAsLong();
		boolean attempted = false;
		for (Slot slot : new ArrayList<>(pending.values())) {
			DeferredCreation request = slot.request;
			String key = BoxManager.normalizeName(request.name());
			if (now >= slot.deadlineNanos) {
				pending.remove(key);
				notifier.send(request.requester(), "Queued box " + request.name() + " timed out after 10 minutes: "
						+ request.sourceId() + " is still compiling. Check /rogueengine map prebuilt status.");
				continue;
			}
			if (probe.isQueued(request.cacheKey())) {
				continue;
			}
			if (now - slot.lastProbeNanos < PROBE_INTERVAL_NANOS) {
				continue;
			}
			slot.lastProbeNanos = now;
			Probe settled = probe.probe(request.cacheKey());
			if (settled.state() == State.COMPILING) {
				continue;
			}
			if (settled.state() != State.READY) {
				pending.remove(key);
				notifier.send(request.requester(),
						"Queued box " + request.name() + " was not created: " + settled.reason());
				continue;
			}
			if (attempted) {
				continue;
			}
			attempted = true;
			Optional<BoxCreationService.CreateResult> outcome = retry.run(request);
			if (outcome.isEmpty()) {
				// The mutation gate is busy with another box operation; this is not a terminal failure.
				continue;
			}
			pending.remove(key);
			BoxCreationService.CreateResult result = outcome.get();
			if (result instanceof BoxCreationService.Created created) {
				notifier.send(request.requester(), readyMessage(created.id(), request.name()));
			} else if (result instanceof BoxCreationService.Pending staging) {
				// A Pending box is only registered, not open: the scene copy, dimension load and ACTIVE commit all
				// still run in the staging callback, and a copy that fails never becomes ready. Saying "Box ready"
				// here would tell the player the opposite of what is true, so the notice says what actually happened
				// - the queue did its job and the create restarted - and points at the command that reports the rest.
				notifier.send(request.requester(), "Box " + staging.id() + " (" + request.name()
						+ ") started building from the finished compile and will open on its own; "
						+ "run /rogueengine box info " + staging.id() + " to confirm it is ready.");
			} else if (result instanceof BoxCreationService.Rejected rejected) {
				notifier.send(request.requester(),
						"Queued box " + request.name() + " was not created: " + rejected.reason());
			}
		}
	}

	private static String readyMessage(UUID id, String name) {
		return "Box ready: " + id + " (" + name + ") — created after the prebuilt compile finished.";
	}

	/**
	 * The completion notice for a creation this queue restarted. The drain's own message can only report that the
	 * build began, because a staged box opens when the copy and the ACTIVE commit finish in the placement callback,
	 * so that callback calls this once the box really is usable. The text is the contract the 2026-12-11 design
	 * table states and `prebuilt-smoke.ps1` asserts.
	 */
	public void announceOpened(UUID requester, UUID boxId, String name) {
		notifier.send(requester, readyMessage(boxId, name));
	}

	public record DeferredCreation(Identifier profileId, String name, SelectionRequest selection, long seed,
			String cacheKey, Identifier sourceId, UUID requester) {
	}

	public interface CompilerProbe {
		boolean isQueued(String cacheKey);

		Probe probe(String cacheKey);
	}

	public enum State {
		READY, COMPILING, FAILED, MISSING
	}

	public record Probe(State state, String reason) {
	}

	/** Empty means the mutation gate was busy and the entry must stay queued. */
	public interface Retry {
		Optional<BoxCreationService.CreateResult> run(DeferredCreation request);
	}

	public interface Notifier {
		void send(UUID requester, String message);
	}

	public sealed interface OfferResult permits OfferAccepted, OfferRejected {
	}

	public record OfferAccepted(DeferredCreation request) implements OfferResult {
	}

	public record OfferRejected(String reason) implements OfferResult {
	}

	private static final class Slot {
		private final DeferredCreation request;
		private final long deadlineNanos;
		private long lastProbeNanos;

		private Slot(DeferredCreation request, long deadlineNanos) {
			this.request = request;
			this.deadlineNanos = deadlineNanos;
		}
	}
}
