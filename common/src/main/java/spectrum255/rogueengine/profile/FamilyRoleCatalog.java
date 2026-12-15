package spectrum255.rogueengine.profile;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.tool.DatapackAuthoringService;

/**
 * Where family roles come from: the data-pack registry {@code rogueengine:family_role}, with the local authoring
 * folder behind it so a hand-written role is visible before a reload registers it.
 */
public final class FamilyRoleCatalog {
	public static final ResourceKey<Registry<FamilyRole>> REGISTRY_KEY =
			ResourceKey.createRegistryKey(RogueEngine.id("family_role"));
	/**
	 * What a box gets when it declares independence without naming a family: the two outside dimensions a player
	 * can build a way into, which is the whole reason the switch exists.
	 */
	public static final List<Identifier> DEFAULT_FAMILY = List.of(RogueEngine.id("nether"), RogueEngine.id("end"));

	private final HolderLookup.RegistryLookup<FamilyRole> registry;
	private final DatapackAuthoringService local;

	public FamilyRoleCatalog(HolderLookup.RegistryLookup<FamilyRole> registry) {
		this(registry, null);
	}

	FamilyRoleCatalog(HolderLookup.RegistryLookup<FamilyRole> registry, DatapackAuthoringService local) {
		this.registry = registry;
		this.local = local;
	}

	public static void register() {
		RogueEngine.platform().registerReloadableDatapackRegistry(REGISTRY_KEY, FamilyRoleCodec.REGISTRY_CODEC);
	}

	public static FamilyRoleCatalog from(HolderLookup.Provider registries) {
		return optionalFrom(registries).orElseThrow(() -> new IllegalStateException("Missing registry: " + REGISTRY_KEY));
	}

	/**
	 * The non-throwing sibling. A box without an independent family needs no roles at all, so a world whose packs
	 * have not published this registry yet must keep loading the boxes it always loaded.
	 */
	public static Optional<FamilyRoleCatalog> optionalFrom(HolderLookup.Provider registries) {
		return registries.lookup(REGISTRY_KEY).map(registry -> new FamilyRoleCatalog(registry,
				new DatapackAuthoringService(DatapackAuthoringService.configRoot())));
	}

	/**
	 * {@code rogueengine:home} answers empty on purpose. It names the box body rather than a declared role, and an
	 * entry filed under it by some pack must not become a dimension a family clones.
	 */
	public Optional<FamilyRole> get(Identifier id) {
		if (FamilyRole.isHome(id)) {
			return Optional.empty();
		}
		Optional<FamilyRole> registered = registry.get(ResourceKey.create(REGISTRY_KEY, id)).map(Holder::value);
		if (registered.isPresent() || local == null) {
			return registered;
		}
		return Optional.ofNullable(local.familyRoles().get(id));
	}

	public Set<Identifier> ids() {
		Set<Identifier> ids = new LinkedHashSet<>();
		registry.listElementIds().forEach(key -> ids.add(key.identifier()));
		if (local != null) {
			ids.addAll(local.familyRoles().keySet());
		}
		return Set.copyOf(ids);
	}

	/**
	 * What the running data packs publish, without the authoring folder behind it. A lookup that asks on every tick a
	 * player stands in a door takes this instead of {@link #ids}: the authoring folder is a disk read, and a role that
	 * was written but never reloaded has no satellite the trip could reach anyway.
	 */
	public List<Identifier> registeredIds() {
		return registry.listElementIds().map(ResourceKey::identifier).toList();
	}

	public boolean resolves(Identifier id) {
		return FamilyRole.isHome(id) || get(id).isPresent();
	}

	/**
	 * The first reason a profile's declared family cannot be honoured, or empty when every member exists and every
	 * member knows its way home. Authoring refuses on this; a stored profile degrades instead, because a name that
	 * stopped resolving between two boots must cost a family its satellite, not a box its existence.
	 */
	public Optional<String> checkFamily(Collection<Identifier> family) {
		for (Identifier id : family) {
			if (!resolves(id)) {
				return Optional.of("no such family role: " + id);
			}
			Optional<FamilyRole> role = get(id);
			if (role.isPresent() && !resolves(role.get().counterpart())) {
				return Optional.of("family role " + id + " returns to " + role.get().counterpart()
						+ ", which no data pack declares");
			}
		}
		return Optional.empty();
	}
}
