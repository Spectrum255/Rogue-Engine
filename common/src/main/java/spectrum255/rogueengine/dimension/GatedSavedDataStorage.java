package spectrum255.rogueengine.dimension;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;

import spectrum255.rogueengine.RogueEngine;

/**
 * A {@link SavedDataStorage} that lets a box decide, per {@code SavedData} type, whether a third party's data
 * lands on disk next to the box or lives only for this session. It wraps the real storage the {@code ServerLevel}
 * built and forwards every call to it, except for the types the {@link BoxPersistencePolicy} marks
 * {@link BoxPersistencePolicy.Mode#VOLATILE}: those are served from a private map and never handed to the delegate,
 * so the vanilla dirty-table sweep has nothing to write and the box folder stays clean without any reflection.
 *
 * <p>VOLATILE means "in memory, not on disk": the object still exists and behaves identically for the session
 * (same instance for the same type, thanks to {@code computeIfAbsent}), it just is not saved. There is deliberately
 * no DENY mode - returning {@code null} to a mod that expects its own data back would throw an NPE inside that
 * mod, which is worse than the data we were trying to drop.</p>
 *
 * <p>Fail-open is the rule. An id the policy cannot classify stays KEEP; a VOLATILE type whose constructor throws
 * falls back to delegating KEEP with a warning rather than disappearing. The one hot short-circuit is
 * {@link WorldBorder#TYPE}: it is touched every tick through {@code getWorldBorder()}, and comparing the reference
 * first keeps that call from paying a policy lookup and a set add.</p>
 */
public final class GatedSavedDataStorage extends SavedDataStorage {
	private final SavedDataStorage delegate;
	private final BoxPersistencePolicy policy;
	private final Map<SavedDataType<?>, SavedData> volatileEntries = new ConcurrentHashMap<>();
	private final Set<Identifier> openedIds = ConcurrentHashMap.newKeySet();
	private final Set<Identifier> volatileIds = ConcurrentHashMap.newKeySet();

	/**
	 * The {@code super} arguments exist only to satisfy the parent's own state; nothing this class does reads it,
	 * because every storage operation is forwarded to {@code delegate} or served from {@link #volatileEntries}.
	 */
	GatedSavedDataStorage(SavedDataStorage delegate, BoxPersistencePolicy policy) {
		super(null, null, null);
		this.delegate = delegate;
		this.policy = policy;
	}

	SavedDataStorage delegate() {
		return delegate;
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T extends SavedData> T computeIfAbsent(SavedDataType<T> type) {
		if (type == WorldBorder.TYPE) {
			return delegate.computeIfAbsent(type);
		}
		Identifier id = type.id();
		openedIds.add(id);
		if (policy.mode(id) == BoxPersistencePolicy.Mode.VOLATILE) {
			try {
				SavedData created = volatileEntries.computeIfAbsent(type, key -> key.constructor().get());
				volatileIds.add(id);
				return (T) created;
			} catch (RuntimeException failure) {
				RogueEngine.LOGGER.warn("Volatile SavedData {} could not be instantiated in a box, keeping it on disk"
						+ " instead", id, failure);
				return delegate.computeIfAbsent(type);
			}
		}
		return delegate.computeIfAbsent(type);
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T extends SavedData> T get(SavedDataType<T> type) {
		Identifier id = type.id();
		if (policy.mode(id) == BoxPersistencePolicy.Mode.VOLATILE) {
			return (T) volatileEntries.get(type);
		}
		return delegate.get(type);
	}

	@Override
	public <T extends SavedData> void set(SavedDataType<T> type, T data) {
		Identifier id = type.id();
		openedIds.add(id);
		if (policy.mode(id) == BoxPersistencePolicy.Mode.VOLATILE) {
			volatileEntries.put(type, data);
			volatileIds.add(id);
			return;
		}
		delegate.set(type, data);
	}

	@Override
	public CompoundTag readTagFromDisk(Path path, DataFixTypes fixType, int version) throws IOException {
		return delegate.readTagFromDisk(path, fixType, version);
	}

	@Override
	public CompletableFuture<?> scheduleSave() {
		return delegate.scheduleSave();
	}

	@Override
	public void saveAndJoin() {
		delegate.saveAndJoin();
	}

	@Override
	public void close() {
		delegate.close();
	}

	/** The VOLATILE ids that were opened during this session, for the one INFO line the author gets on unload. */
	List<Identifier> droppedVolatileIds() {
		return new ArrayList<>(volatileIds);
	}

	Set<Identifier> openedIds() {
		return Set.copyOf(openedIds);
	}
}
