package spectrum255.rogueengine.dimension;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.levelgen.feature.EndPlatformFeature;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.Vec3;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.PortalRoutingPolicy.Decision;
import spectrum255.rogueengine.dimension.PortalRoutingPolicy.Family;
import spectrum255.rogueengine.dimension.PortalRoutingPolicy.Origin;
import spectrum255.rogueengine.dimension.PortalRoutingPolicy.Refusal;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.FamilyRole;
import spectrum255.rogueengine.profile.FamilyRoleCatalog;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;
import spectrum255.rogueengine.runtime.ServerRuntime;

/**
 * Answers the doors a box owns, in whichever of its dimensions the player is standing.
 *
 * <p>{@link PortalRoutingPolicy} decides; this turns the decision into a level and a trip. Which dimension a door
 * leads to is the box's business, but what the trip looks like inside it is the door block's, so each door kind
 * hands in the part only it knows - where in the destination a door of that kind aims and how the transition is
 * assembled - and everything around that (reading the family, opening the member, waiting for chunks, refusing) is
 * shared.</p>
 *
 * <p>Vanilla picks the destination out of {@code server.getLevel(key)} and derives everything downstream from the
 * level that call returns, which is why redirecting that one call looked like the smallest possible hook. It
 * cannot work: a redirect sees only the key, and the decision needs the source level, the entity and the block
 * under its feet. So the injection sits at the head of the portal method instead, repeats the short calculation the
 * method would have made, and asks the block for the private step it owns.</p>
 *
 * <p>A destination whose chunks are not loaded is refused for the moment rather than entered anyway, because
 * building an exit portal loads them on the tick that asked - which is how a teleport once held the whole server for
 * eighteen seconds. That trip is finished from the preparation callback instead.</p>
 */
public final class PortalRoutingService {
	private static final double STILL_INSIDE_DISTANCE_SQUARED = 4.0;
	/** Twice a second at most, so a player leaning on a closed door is told without being shouted at. */
	private static final int NOTICE_INTERVAL_TICKS = 100;

	public enum Action {
		/** Nothing claims this door, so the world answers it. */
		VANILLA,
		/** A box owns the door and has nowhere to send the trip yet: answer "no destination" for now. */
		DEFER,
		/** The box answers this door with the transition that was built for it. */
		REROUTE
	}

	public record Routing(Action action, TeleportTransition transition) {
		static Routing vanilla() {
			return new Routing(Action.VANILLA, null);
		}

		static Routing defer() {
			return new Routing(Action.DEFER, null);
		}

		static Routing reroute(TeleportTransition transition) {
			return new Routing(Action.REROUTE, transition);
		}
	}

	/** Builds the exit portal the way the portal block would, because only it may place blocks in the destination. */
	@FunctionalInterface
	public interface ExitPortal {
		TeleportTransition build(ServerLevel destination, BlockPos target, boolean netherLike, WorldBorder border);
	}

	private final ServerRuntime runtime;
	private final Map<String, Integer> notices = new ConcurrentHashMap<>();

	public PortalRoutingService(ServerRuntime runtime) {
		this.runtime = runtime;
	}

	/**
	 * A nether door, in either direction. Standing in shared space with a box's claim on the player is the case
	 * step 1 of this feature was built for, so it is answered here too, by {@link PlayerAffiliationService}.
	 */
	public Routing routeNether(ServerLevel source, ServerPlayer player, BlockPos portalPos, ExitPortal exitPortal) {
		return route(source, player, portalPos, true, new Door() {
			@Override
			public BlockPos target(ServerLevel destination, ServerPlayer traveller, Decision decision) {
				double scale = DimensionType.getTeleportationScale(source.dimensionType(),
						destination.dimensionType());
				return destination.getWorldBorder().clampToBounds(traveller.getX() * scale, traveller.getY(),
						traveller.getZ() * scale);
			}

			@Override
			public TeleportTransition build(ServerLevel destination, BlockPos target, ServerPlayer traveller,
					Decision decision) {
				WorldBorder border = destination.getWorldBorder();
				return exitPortal.build(destination, target, netherLike(destination), border);
			}
		});
	}

	/**
	 * An end door. Going out creates the podium the player returns to, exactly as vanilla does for the real End;
	 * coming back lands on the respawn point the box holds for them rather than on a second platform, because
	 * routing the return to the door itself would mean building an exit structure in the box body.
	 */
	public Routing routeEnd(ServerLevel source, ServerPlayer player, BlockPos portalPos) {
		return route(source, player, portalPos, false, new Door() {
			@Override
			public BlockPos target(ServerLevel destination, ServerPlayer traveller, Decision decision) {
				return decision.action() == PortalRoutingPolicy.Action.BODY
						? BlockPos.containing(endReturn(destination, traveller).position())
						: ServerLevel.END_SPAWN_POINT;
			}

			@Override
			public TeleportTransition build(ServerLevel destination, BlockPos target, ServerPlayer traveller,
					Decision decision) {
				if (decision.action() == PortalRoutingPolicy.Action.BODY) {
					return endReturn(destination, traveller);
				}
				Vec3 podium = Vec3.atBottomCenterOf(ServerLevel.END_SPAWN_POINT);
				EndPlatformFeature.createEndPlatform(destination, BlockPos.containing(podium).below(), true);
				return new TeleportTransition(destination, podium.subtract(0.0, 1.0, 0.0), Vec3.ZERO,
						Direction.WEST.toYRot(), 0.0F, Relative.union(Relative.DELTA, Set.of(Relative.X_ROT)),
						TeleportTransition.PLAY_PORTAL_SOUND.then(TeleportTransition.PLACE_PORTAL_TICKET));
			}
		});
	}

	/** Where a door of this kind leads from here, and whether the trip can be taken yet. */
	private Routing route(ServerLevel source, ServerPlayer player, BlockPos portalPos,
			boolean sharedSpaceMeansAffiliation, Door door) {
		Optional<UUID> box = FamilyKeys.instanceOf(source.dimension());
		if (box.isEmpty()) {
			return sharedSpaceMeansAffiliation
					? affiliated(source, player, portalPos, door)
					: Routing.vanilla();
		}
		BoxDefinition definition = runtime.inventories().definitionFor(source.dimension());
		Optional<BoxProfile> profile = definition == null
				? Optional.empty()
				: definition.tryProfile(runtime.server().registryAccess());
		Optional<FamilyRoleCatalog> catalog = FamilyRoleCatalog
				.optionalFrom(runtime.server().reloadableRegistries().lookup());
		if (profile.isEmpty() || catalog.isEmpty()) {
			// Either half being unreadable is a pack problem, and a pack problem should cost this door its reroute
			// rather than cost the player a trip they can still take the world's way.
			Diagnostics.trace(Channel.TRANSFER, "portal unreadable player={} box={} - left to the world",
					player.getUUID(), box.get());
			return Routing.vanilla();
		}
		BoxProfile.IndependentDimensions dimensions = profile.get().dimensions();
		List<Identifier> declared = dimensions.family();
		Optional<Identifier> doorRole = doorRole(source, portalPos, declared, catalog.get());
		if (doorRole.isEmpty()) {
			return Routing.vanilla();
		}
		Optional<Identifier> originRole = FamilyKeys.roleOf(source.dimension());
		Decision decision = PortalRoutingPolicy.decide(originRole.isPresent() ? Origin.BOX_MEMBER : Origin.BOX_BODY,
				originRole, doorRole, family(source, dimensions, catalog.get()));
		return switch (decision.action()) {
			case VANILLA -> Routing.vanilla();
			case REFUSE -> {
				refuse(player, box.get(), decision);
				yield Routing.defer();
			}
			default -> travel(source, destination(definition, decision), player, portalPos, doorRole.get(), decision,
					door);
		};
	}

	/** The door a shared-space trip belongs to: the box that sent the player out answers it, not the world. */
	private Routing affiliated(ServerLevel source, ServerPlayer player, BlockPos portalPos, Door door) {
		ServerLevel destination = runtime.affiliations().returnLevel(player);
		if (destination == null) {
			return Routing.vanilla();
		}
		Diagnostics.trace(Channel.TRANSFER, "portal claim player={} box={}", player.getUUID(),
				destination.dimension().identifier());
		return travel(source, destination, player, portalPos, null, Decision.body(), door);
	}

	private Routing travel(ServerLevel source, ServerLevel destination, ServerPlayer player, BlockPos portalPos,
			Identifier doorRole, Decision decision, Door door) {
		if (destination == null) {
			refuse(player, FamilyKeys.instanceOf(source.dimension()).orElse(null),
					Decision.refuse(doorRole, Refusal.CANNOT_OPEN));
			return Routing.defer();
		}
		BlockPos target = door.target(destination, player, decision);
		if (!isChunkReady(destination, target)) {
			return prepare(source, destination, target, player, portalPos, decision, door);
		}
		Diagnostics.trace(Channel.TRANSFER, "portal route {} -> {} player={} door={}",
				source.dimension().identifier(), destination.dimension().identifier(), player.getUUID(), doorRole);
		return delivered(destination, target, player, decision, door);
	}

	/**
	 * The trip itself, or the fall back for a door that found nowhere to put its partner. A destination with no
	 * room for an exit portal is the one case where leaving the box beats standing in a door that cannot finish, and
	 * the respawn point is the only other place this mod knows.
	 */
	private Routing delivered(ServerLevel destination, BlockPos target, ServerPlayer player, Decision decision,
			Door door) {
		TeleportTransition transition = door.build(destination, target, player, decision);
		if (transition != null) {
			return Routing.reroute(transition);
		}
		if (player.isSpectator()) {
			// Vanilla leaves a spectator standing in a door it cannot build, and that is the whole of the behaviour.
			return Routing.defer();
		}
		RogueEngine.LOGGER.warn("Box door into {} found nowhere to place its exit portal, returning {} to their"
				+ " respawn point instead", destination.dimension().identifier(), player.getUUID());
		try {
			return Routing.reroute(runtime.respawns().forcedReturnTransition(player));
		} catch (RuntimeException exception) {
			RogueEngine.LOGGER.error("Could not work out where to put {} after a door failed", player.getUUID(),
					exception);
			return Routing.defer();
		}
	}

	private Routing prepare(ServerLevel source, ServerLevel destination, BlockPos target, ServerPlayer player,
			BlockPos portalPos, Decision decision, Door door) {
		if (runtime.preparation().isPending(player.getUUID())) {
			return Routing.defer();
		}
		Diagnostics.trace(Channel.PREPARATION, "portal waits for chunks player={} box={} target={}",
				player.getUUID(), destination.dimension().identifier(), target);
		runtime.preparation().prepare(player, destination, target, runtime.settings().preloadRadius(), false,
				ignored -> finish(source, destination, target, player, portalPos, decision, door));
		return Routing.defer();
	}

	/**
	 * Carries out the trip that was refused while the destination loaded. The player has had seconds to step away,
	 * and a teleport that catches them somewhere else would be the mod moving them without a door, so a trip that no
	 * longer stands in the door is simply dropped.
	 */
	private void finish(ServerLevel source, ServerLevel destination, BlockPos target, ServerPlayer player,
			BlockPos portalPos, Decision decision, Door door) {
		if (!stillInsidePortal(player, source, portalPos)) {
			Diagnostics.trace(Channel.TRANSFER, "portal trip dropped player={} - no longer in the door",
					player.getUUID());
			return;
		}
		try {
			TeleportTransition transition = door.build(destination, target, player, decision);
			if (transition == null) {
				return;
			}
			player.setPortalCooldown();
			if (player.teleport(transition) == null) {
				RogueEngine.LOGGER.warn("Box door teleport for {} was rejected by the server", player.getUUID());
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Could not finish the box door teleport of {}", player.getUUID(), exception);
		}
	}

	/** Why the player cannot get through, said once per door and once per rate limit. */
	private void refuse(ServerPlayer player, UUID box, Decision decision) {
		String role = decision.role().map(Identifier::toString).orElse("outside");
		Diagnostics.trace(Channel.TRANSFER, "portal refused player={} box={} door={} reason={}", player.getUUID(),
				box, role, decision.refusal());
		String key = player.getUUID() + "/" + role;
		int tick = runtime.server().getTickCount();
		Integer last = notices.get(key);
		if (last != null && tick - last < NOTICE_INTERVAL_TICKS) {
			return;
		}
		notices.put(key, tick);
		player.sendSystemMessage(Component.literal(switch (decision.refusal().orElse(Refusal.NOT_DECLARED)) {
			case GATE_CLOSED -> "This box closes the way to " + role + ", so this door leads nowhere.";
			case CANNOT_OPEN -> "This box could not open its " + role + " dimension, so this door leads nowhere.";
			case NOT_DECLARED -> "This box has no " + role + " dimension, so this door leads nowhere.";
		}));
	}

	/**
	 * Which registered role claims the block the player is standing in, declared family first so a box's own role
	 * wins a block two roles name. A door no role claims is the world's own business, which is what keeps a portal
	 * from a pack that never joined this system from becoming a wall. A door some other pack registered and this box
	 * did not declare is the opposite case: the world's answer is a global dimension, and an independent box has to
	 * be the one to say no.
	 */
	private static Optional<Identifier> doorRole(ServerLevel source, BlockPos portalPos, List<Identifier> declared,
			FamilyRoleCatalog catalog) {
		BlockState state = source.getBlockState(portalPos);
		Block block = state.getBlock();
		var holder = state.typeHolder();
		Identifier id = BuiltInRegistries.BLOCK.getKey(block);
		Optional<Identifier> claimed = claimsPortal(declared, catalog, holder, id);
		if (claimed.isPresent()) {
			return claimed;
		}
		List<Identifier> others = catalog.registeredIds().stream().filter(role -> !declared.contains(role)).toList();
		return claimsPortal(others, catalog, holder, id);
	}

	private static Optional<Identifier> claimsPortal(List<Identifier> roles, FamilyRoleCatalog catalog,
			Holder<Block> holder, Identifier blockId) {
		for (Identifier roleId : roles) {
			for (FamilyRole.Portal portal : catalog.get(roleId).map(FamilyRole::portals).orElse(List.of())) {
				if (portal.tag()
						? holder.is(TagKey.create(Registries.BLOCK, portal.id()))
						: portal.id().equals(blockId)) {
					return Optional.of(roleId);
				}
			}
		}
		return Optional.empty();
	}

	private Family family(ServerLevel source, BoxProfile.IndependentDimensions dimensions,
			FamilyRoleCatalog catalog) {
		List<Identifier> declared = dimensions.family();
		if (!dimensions.enabled()) {
			return Family.shared(declared);
		}
		Map<Identifier, Identifier> counterparts = new LinkedHashMap<>();
		Set<Identifier> gateClosed = new LinkedHashSet<>();
		for (Identifier roleId : declared) {
			Optional<FamilyRole> role = catalog.get(roleId);
			if (role.isEmpty()) {
				// The pack that declared it is gone. The role stays in the declaration, so a door claiming it is
				// refused rather than opened onto a dimension nobody can describe.
				continue;
			}
			counterparts.put(roleId, role.get().counterpart());
			// The gate is read where the player stands, because that is the level whose rules the trip is measured
			// against - which is also what vanilla's own check does, and the reason it never fires for a satellite:
			// it compares the destination key against minecraft:the_nether.
			role.get().gate().filter(gate -> !ruleOpen(source, gate)).ifPresent(gate -> gateClosed.add(roleId));
		}
		return new Family(true, declared, counterparts, gateClosed);
	}

	private static boolean ruleOpen(ServerLevel level, Identifier rule) {
		Optional<GameRule<?>> found = PersistedBoxGameRules.findRule(rule.toString());
		if (found.isEmpty()) {
			// A rule no pack registers cannot close anything.
			return true;
		}
		Object value = level.getGameRules().get(found.get());
		return !(value instanceof Boolean gate) || gate;
	}

	private ServerLevel destination(BoxDefinition definition, Decision decision) {
		try {
			return switch (decision.action()) {
				case BODY -> runtime.dimensions().get(FamilyKeys.body(definition.instanceId()));
				case MEMBER -> member(definition, decision.role().orElseThrow());
				default -> null;
			};
		} catch (RuntimeException exception) {
			RogueEngine.LOGGER.warn("Could not open the {} destination of box {}", decision.action(),
					definition.instanceId(), exception);
			return null;
		}
	}

	/** The satellite, built the first time somebody actually walks into it. */
	private ServerLevel member(BoxDefinition definition, Identifier roleId) {
		ResourceKey<Level> key = FamilyKeys.member(definition.instanceId(), roleId);
		ServerLevel loaded = runtime.dimensions().get(key);
		return loaded != null ? loaded : runtime.dimensions().ensureMember(definition, roleId);
	}

	/**
	 * What the real End does on the way out: the player's own respawn point when it belongs to this box, and the
	 * body's spawn that the profile promised otherwise. Never the outside respawn point - a box that isolates its
	 * dimensions has to keep the player inside them when they find their own way back.
	 */
	private TeleportTransition endReturn(ServerLevel body, ServerPlayer player) {
		ServerPlayer.RespawnConfig config = player.getRespawnConfig();
		if (config != null && respawnAnswersFor(player, body, config)) {
			return player.findRespawnPositionAndUseSpawnBlock(false, TeleportTransition.DO_NOTHING);
		}
		LevelData.RespawnData spawn = body.getRespawnData();
		return new TeleportTransition(body, Vec3.atBottomCenterOf(player.adjustSpawnLocation(body, spawn.pos())),
				Vec3.ZERO, spawn.yaw(), spawn.pitch(), TeleportTransition.DO_NOTHING);
	}

	/**
	 * Whether the respawn point the player carries is one this box may land them on: it has to sit in the box they
	 * are leaving, and the dimension holding it has to be open. Vanilla's own lookup answers a missing level with the
	 * world's default spawn, which is precisely the escape out of boxed space that this whole branch exists to close,
	 * so an unloaded satellite does not count as an answer even though the record says the bed is in it.
	 */
	private boolean respawnAnswersFor(ServerPlayer player, ServerLevel body, ServerPlayer.RespawnConfig config) {
		ResourceKey<Level> bed = config.respawnData().dimension();
		return inSameBox(body, bed) && runtime.server().getLevel(bed) != null;
	}

	private static boolean inSameBox(ServerLevel body, ResourceKey<Level> dimension) {
		Optional<UUID> mine = FamilyKeys.instanceOf(body.dimension());
		return mine.isPresent() && mine.equals(FamilyKeys.instanceOf(dimension));
	}

	/**
	 * Whether the destination's portal maths is the nether's, which decides how far vanilla looks for a portal to
	 * reuse. Read off the coordinate scale rather than the dimension key so a box's own copy of the nether behaves
	 * like the original - which is the whole point of cloning it.
	 */
	private static boolean netherLike(ServerLevel level) {
		return level.dimensionType().coordinateScale() != 1.0;
	}

	private static boolean stillInsidePortal(ServerPlayer player, ServerLevel source, BlockPos portalPos) {
		return player.isAlive() && !player.isRemoved() && player.level() == source
				&& player.position().distanceToSqr(Vec3.atCenterOf(portalPos)) <= STILL_INSIDE_DISTANCE_SQUARED;
	}

	private static boolean isChunkReady(ServerLevel level, BlockPos target) {
		return level.getChunkSource().getChunkNow(target.getX() >> 4, target.getZ() >> 4) != null;
	}

	/** The destination-specific half of a trip, which only the kind of door standing there knows. */
	private interface Door {
		BlockPos target(ServerLevel destination, ServerPlayer player, Decision decision);

		TeleportTransition build(ServerLevel destination, BlockPos target, ServerPlayer player, Decision decision);
	}
}
