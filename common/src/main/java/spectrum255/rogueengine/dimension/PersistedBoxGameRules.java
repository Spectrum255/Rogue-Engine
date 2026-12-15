package spectrum255.rogueengine.dimension;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRules;

import spectrum255.rogueengine.RogueEngine;

/**
 * The {@link GameRules} a box actually reads. Vanilla 26.3 keeps one server wide instance, so per box rules
 * have to be an object of their own - and because {@code /gamerule} reaches them through
 * {@code ServerLevel#getGameRules()} and then {@code GameRules#set}, overriding {@link #set} is enough to make
 * the vanilla command write through to the box override file without a second injection point.
 *
 * <p>Only operator drift is persisted. {@link #applySnapshot} records the frozen pack values as the baseline, a
 * later write that returns to that baseline removes the entry, and a rule this copy never received is not
 * written at all - the file must describe what is true, not what somebody attempted.</p>
 *
 * <p>The server wide copy never hears about a write. Vanilla's {@code MinecraftServer} argument is the "everybody
 * on this server" switch: it re-derives per level state in <em>every</em> dimension and broadcasts the client
 * events for the rules the HUD reads, so a box tuning {@code locatorBar} would drop the waypoints players are
 * following outside it, and {@code doImmediateRespawn} would reach clients that never entered the box. A box
 * copy writes its own values only.</p>
 *
 * <p>Suppressing that switch also suppresses the work vanilla does <em>for</em> the level that was written, and
 * two of those jobs have no read-side equivalent, so the box has to redo them itself: the hostile spawning
 * latch {@code ServerChunkCache} caches from {@code spawn_monsters} (vanilla only refills it at level prepare,
 * on {@code /difficulty} and on the notification this class drops), and the three flags vanilla folds into the
 * login packet ({@code reduced_debug_info}, {@code limited_crafting}, {@code immediate_respawn}) are never
 * re-sent on a rule change or a dimension transfer. That is what {@link #afterWrite} exists for: {@link
 * BoxRuleApplier} hands it a level-scoped task at construction, and every write - this mod's command, the
 * vanilla {@code /gamerule}, the client settings screen - goes through it. Load-time replays run before
 * {@link #startTracking()}, so a box reading its own stored state back does not resync anything.</p>
 */
public final class PersistedBoxGameRules extends GameRules {
	private final UUID instanceId;
	private final BoxRuleStore store;
	private final Runnable afterWrite;
	private final Set<Identifier> supported = new LinkedHashSet<>();
	private final Map<String, String> snapshotDefaults = new LinkedHashMap<>();
	private final Map<String, String> persistenceFailures = new LinkedHashMap<>();
	private boolean tracking;

	public PersistedBoxGameRules(GameRules global, UUID instanceId, BoxRuleStore store) {
		this(global, instanceId, store, null);
	}

	public PersistedBoxGameRules(GameRules global, UUID instanceId, BoxRuleStore store, Runnable afterWrite) {
		super(global.availableRules().toList());
		this.instanceId = instanceId;
		this.store = store;
		this.afterWrite = afterWrite == null ? () -> {
		} : afterWrite;
		global.availableRules().forEach(rule -> supported.add(rule.getIdentifier()));
	}

	/** Copies the server wide defaults, so a box only diverges where its rule pack says it must. */
	public void inheritFrom(GameRules global) {
		setAll(global, null);
	}

	/** The frozen pack layer. These values become the line an operator change is measured against. */
	public void applySnapshot(Map<String, String> dimensionRules) {
		for (Map.Entry<String, String> entry : dimensionRules.entrySet()) {
			Optional<String> error = setFromText(entry.getKey(), entry.getValue());
			if (error.isPresent()) {
				RogueEngine.LOGGER.warn("Box {} ignores snapshot rule {}: {}", instanceId, entry.getKey(), error.get());
				continue;
			}
			findRule(entry.getKey()).ifPresent(rule -> snapshotDefaults.put(normalize(entry.getKey()), getAsString(rule)));
		}
	}

	/** Replays what an operator already changed. Must run before {@link #startTracking()}. */
	public void replayOverrides(BoxRuleOverrides overrides) {
		for (Map.Entry<String, String> entry : overrides.dimensionRules().entrySet()) {
			Optional<String> error = setFromText(entry.getKey(), entry.getValue());
			if (error.isPresent()) {
				RogueEngine.LOGGER.warn("Box {} ignores stored rule {}: {}", instanceId, entry.getKey(), error.get());
			}
		}
	}

	public void startTracking() {
		tracking = true;
	}

	/**
	 * Puts a live box back onto the snapshot after {@code rule reset} rewrote the file. Tracking stays off for the
	 * whole rebuild, otherwise restoring a value would immediately be recorded as the drift being forgotten.
	 */
	public void restoreBaseline(GameRules global, Map<String, String> snapshot) {
		tracking = false;
		snapshotDefaults.clear();
		inheritFrom(global);
		applySnapshot(snapshot);
		tracking = true;
	}

	public UUID instanceId() {
		return instanceId;
	}

	@Override
	public <T> void set(GameRule<T> rule, T value, MinecraftServer server) {
		// GameRules#set warns and returns for a rule this copy never received; persisting that would be a lie.
		boolean known = rule.getIdentifier() != null && supported.contains(rule.getIdentifier());
		// The caller's server is dropped on purpose, see the class note: this copy describes one box, and the
		// pipeline it would trigger is scoped to the whole server. A client that needs the new value asks for the
		// level's rules, which answers from this object.
		super.set(rule, value, null);
		if (tracking && known) {
			persist(rule);
			afterWrite.run();
		}
	}

	/**
	 * Sets a rule from the string form the override file and the vanilla command both use. Answers empty on
	 * success, so every caller reports the same reason for the same mistake.
	 */
	public Optional<String> setFromText(String key, String text) {
		Optional<GameRule<?>> found = findRule(key);
		if (found.isEmpty()) {
			return Optional.of("unknown rule " + key);
		}
		return setTyped(found.get(), text);
	}

	public Optional<String> valueOf(String key) {
		return findRule(key).map(this::getAsString);
	}

	/** Every rule with its current text form, which is how {@code rule list} reports what is in force. */
	public Map<String, String> readable() {
		Map<String, String> out = new LinkedHashMap<>();
		availableRules().forEach(rule -> out.put(rule.getIdentifier().toString(), getAsString(rule)));
		return out;
	}

	/** Which of these values came from an operator rather than from the frozen snapshot. */
	public Set<String> overriddenKeys() {
		return Set.copyOf(store.read(instanceId).dimensionRules().keySet());
	}

	/**
	 * Which rules the frozen snapshot actually delivered into this copy. A report needs three states, not two:
	 * the copy starts as a full mirror of the server wide rules, so "not overridden" says only that nobody
	 * touched it since, and a listing that calls every untouched mirror line "(snapshot)" reads as if the packs
	 * had declared sixty rules when they declared four.
	 */
	public Set<String> declaredKeys() {
		return Set.copyOf(snapshotDefaults.keySet());
	}

	private <T> Optional<String> setTyped(GameRule<T> typed, String text) {
		Optional<T> parsed = typed.deserialize(text).result();
		if (parsed.isEmpty()) {
			return Optional.of(text + " is not a valid value for " + typed.getIdentifier());
		}
		set(typed, parsed.orElseThrow(), null);
		return Optional.empty();
	}

	private void persist(GameRule<?> changed) {
		String key = normalize(changed.getIdentifier().toString());
		String text = getAsString(changed);
		try {
			BoxRuleOverrides current = store.read(instanceId);
			BoxRuleOverrides next = text.equals(snapshotDefaults.get(key))
					? current.withoutDimensionRule(key)
					: current.withDimensionRule(key, text);
			store.write(instanceId, next);
			persistenceFailures.remove(key);
		} catch (IOException | RuntimeException failure) {
			// The change is already live; refusing it now would make the command lie about what it did. It says
			// so through persistenceFailure instead, because the value will not be there after a restart.
			persistenceFailures.put(key, String.valueOf(failure.getMessage()));
			RogueEngine.LOGGER.error("Box {} rule {} changed in memory but the override file was not updated",
					instanceId, key, failure);
		}
	}

	/**
	 * Why the last write of this rule did not reach the override file, if it did not. A live change that cannot
	 * be stored is reported by the caller rather than failed, so the operator learns the value is only good until
	 * the box reloads instead of assuming it survived.
	 */
	public Optional<String> persistenceFailure(String key) {
		return Optional.ofNullable(persistenceFailures.get(normalize(key)));
	}

	private static String normalize(String key) {
		return key.toLowerCase(Locale.ROOT);
	}

	public static Optional<GameRule<?>> findRule(String key) {
		Identifier id = Identifier.tryParse(key);
		return id == null ? Optional.empty() : BuiltInRegistries.GAME_RULE.get(id).map(Holder::value);
	}
}
