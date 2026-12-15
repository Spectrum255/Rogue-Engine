package spectrum255.rogueengine.dimension;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.profile.RulePack;

/**
 * Puts a box's entity attribute entries onto the entities inside it. Everything applied here is a transient
 * modifier: vanilla never writes those to entity NBT, so a mob carried out of a box loses the entry on its own
 * when the destination dimension rebuilds the instance. A player is the one entity that survives a dimension
 * change as the same object, which is why the entry point cleans the other boxes' ids off them before adding the
 * destination's.
 */
public final class EntityRuleService {
	private EntityRuleService() {
	}

	/**
	 * The modifiers this entity type should be <em>given</em>, in declaration order, with the entries the operator
	 * disabled left out. Detaching uses {@link #selectDetachable} instead. Pure on purpose: tag membership is handed
	 * in so the matching can be reasoned about without a registry, and the order is load bearing because two
	 * {@code ADD_MULTIPLIED_TOTAL} entries compose differently when they are swapped.
	 *
	 * <p>{@code inTag} is a two argument seam rather than a {@code Predicate}: one plan can name several tags, and
	 * the entry's tag id has to reach the lookup along with the entity type.</p>
	 */
	public static List<RulePack.ModifierSpec> select(BoxRuleApplier.Plan plan, Identifier typeId, boolean isPlayer,
			BiPredicate<Identifier, Identifier> inTag) {
		return selectFrom(plan.effectiveEntityAttributes(), typeId, isPlayer, inTag);
	}

	/**
	 * What to take <em>off</em> an entity: every id the plan declares, including the ones the operator switched off.
	 * The disable switch lands on a live box whose occupants were filled from the plan as it stood before the write,
	 * so a detach keyed on the effective list would carry the gap forward and the removed modifier would stay on the
	 * player after they left the box. Over-reaching is free here - removal by an absent id is a silent no-op.
	 */
	public static List<RulePack.ModifierSpec> selectDetachable(BoxRuleApplier.Plan plan, Identifier typeId,
			boolean isPlayer, BiPredicate<Identifier, Identifier> inTag) {
		return selectFrom(plan.entityAttributes(), typeId, isPlayer, inTag);
	}

	private static List<RulePack.ModifierSpec> selectFrom(List<RulePack.EntityAttribute> entries, Identifier typeId,
			boolean isPlayer, BiPredicate<Identifier, Identifier> inTag) {
		List<RulePack.ModifierSpec> out = new ArrayList<>();
		for (RulePack.EntityAttribute entry : entries) {
			if (isPlayer && !entry.applyToPlayer()) {
				continue;
			}
			if (matches(entry.target(), typeId, inTag)) {
				out.addAll(entry.attributes());
			}
		}
		return List.copyOf(out);
	}

	/**
	 * A malformed entry is skipped rather than thrown on. An author who forgets an id would otherwise take down
	 * every entity addition in the box, and a data error is not a crash reason - the same rule the rest of the
	 * applier follows for unknown rules and unknown difficulties.
	 */
	private static boolean matches(RulePack.Target target, Identifier typeId, BiPredicate<Identifier, Identifier> inTag) {
		return switch (target.kind()) {
			case ALL -> true;
			case ENTITY_TYPE -> target.id().filter(typeId::equals).isPresent();
			case ENTITY_TAG -> target.id().map(tagId -> inTag.test(tagId, typeId)).orElse(false);
		};
	}

	/**
	 * Adds the plan's entries to an entity that has just become part of a box. Idempotent by necessity: a player
	 * who re-enters, respawns in place, or is re-added after a reload would otherwise stack the same modifier,
	 * and {@code addTransientModifier} answers that with an exception.
	 */
	public static void apply(LivingEntity entity, List<RulePack.ModifierSpec> specs) {
		for (RulePack.ModifierSpec spec : specs) {
			attributeHolder(spec.attribute()).ifPresentOrElse(holder -> {
				if (entity.getAttributes().hasAttribute(holder)) {
					entity.getAttributes().getInstance(holder)
							.addOrUpdateTransientModifier(new AttributeModifier(spec.id(), spec.amount(), spec.operation()));
				} else {
					// Expected whenever a pack targets "all" - not every mob carries every attribute.
					RogueEngine.LOGGER.trace("Entity {} carries no {}, rule modifier {} skipped",
							entity.getName().getString(), spec.attribute(), spec.id());
				}
			}, () -> RogueEngine.LOGGER.warn("Rule modifier {} names unknown attribute {}", spec.id(), spec.attribute()));
		}
	}

	/**
	 * Removes the same ids. Every step here is a silent skip on purpose: rollback runs on entities that may never
	 * have received the entry, on levels that are closing, and on a player who left through a path that already
	 * cleaned them, and none of those are worth an exception.
	 */
	public static void detach(LivingEntity entity, List<RulePack.ModifierSpec> specs) {
		for (RulePack.ModifierSpec spec : specs) {
			attributeHolder(spec.attribute()).filter(holder -> entity.getAttributes().hasAttribute(holder))
					.ifPresent(holder -> entity.getAttributes().getInstance(holder).removeModifier(spec.id()));
		}
	}

	/**
	 * The single entry point, hooked onto {@code ServerLevel.addFreshEntity}, {@code addDuringTeleport},
	 * {@code tryAddFreshEntityWithPassengers}, {@code addNewPlayer} and {@code addRespawnedPlayer}, which together
	 * cover natural spawning, commands such as {@code /summon}, a player teleporting into a box, and the two ways a
	 * player arrives without one: joining and dying in place.
	 *
	 * <p>The last two are not optional coverage. {@code PlayerList} hands both to {@code ServerLevel.addPlayer},
	 * which registers the entity directly and never passes an {@code Entity} through a hooked method, so a player
	 * who respawned inside their box came back with no modifiers at all - the entries are transient, so nothing
	 * re-derives them from the disk.
	 *
	 * <p>The order is definitional: the other boxes' ids come off before this box's go on, or a direct
	 * box&nbsp;A&nbsp;&rarr;&nbsp;box&nbsp;B move would strip what B has just added.</p>
	 */
	public static void onEntityEnter(ServerLevel level, Entity entity, BoxRuleApplier applier) {
		if (!(entity instanceof LivingEntity living)) {
			return;
		}
		boolean isPlayer = entity instanceof ServerPlayer;
		Optional<BoxRuleApplier.Plan> destination = applier.activePlan(level.dimension());
		if (destination.isEmpty() && !isPlayer) {
			return;
		}
		Identifier typeId = EntityType.getKey(living.getType());
		if (typeId == null) {
			return;
		}
		BiPredicate<Identifier, Identifier> inTag = cachingTagMembership();
		if (isPlayer) {
			for (BoxRuleApplier.Plan other : applier.otherPlans(level.dimension())) {
				detach(living, selectDetachable(other, typeId, true, inTag));
			}
		}
		destination.ifPresent(plan -> apply(living, select(plan, typeId, isPlayer, inTag)));
	}

	/**
	 * Takes everything this box had put on its own entities back off, before the level is closed and the plan is
	 * forgotten. Re-selecting per entity rather than tracking what was applied keeps apply and detach honest about
	 * <em>which entity</em> was supposed to carry what; the detached set is the declared one rather than the
	 * effective one, because an operator can disable an entry after the entities were filled from it.
	 */
	public static void detachAll(ServerLevel level, BoxRuleApplier applier) {
		Optional<BoxRuleApplier.Plan> plan = applier.activePlan(level.dimension());
		if (plan.isEmpty()) {
			return;
		}
		BoxRuleApplier.Plan rules = plan.orElseThrow();
		BiPredicate<Identifier, Identifier> inTag = cachingTagMembership();
		for (Entity entity : level.getAllEntities()) {
			if (entity instanceof LivingEntity living) {
				Identifier typeId = EntityType.getKey(living.getType());
				if (typeId != null) {
					detach(living, selectDetachable(rules, typeId, entity instanceof ServerPlayer, inTag));
				}
			}
		}
	}

	/**
	 * Lands one operator switch on the entities that already stand in the box. {@link #onEntityEnter} runs for an
	 * arrival, so without this sweep a disable would keep its modifier on every mob in the box until it left and
	 * came back, and an enable would reach nobody until the next spawn. Detach goes first so an enable that finds a
	 * leftover instance of the id replaces it through the same seam the entry point uses, and both sides stay
	 * silent-skipping: an entity that never carried the id, or that has since walked out, is not a fault.
	 *
	 * <p>Takes one id rather than the whole plan because that is the only moment this is correct to call - the
	 * plan is refreshed by the same command, and re-deriving every entry would also fight whatever another box
	 * has since put on a player who passed through it.</p>
	 */
	public static void resyncModifier(ServerLevel level, BoxRuleApplier applier, Identifier modifier) {
		Optional<BoxRuleApplier.Plan> plan = applier.activePlan(level.dimension());
		if (plan.isEmpty()) {
			return;
		}
		BoxRuleApplier.Plan rules = plan.orElseThrow();
		BiPredicate<Identifier, Identifier> inTag = cachingTagMembership();
		for (Entity entity : level.getAllEntities()) {
			if (!(entity instanceof LivingEntity living)) {
				continue;
			}
			Identifier typeId = EntityType.getKey(living.getType());
			if (typeId == null) {
				continue;
			}
			boolean isPlayer = entity instanceof ServerPlayer;
			detach(living, named(selectDetachable(rules, typeId, isPlayer, inTag), modifier));
			apply(living, named(select(rules, typeId, isPlayer, inTag), modifier));
		}
	}

	private static List<RulePack.ModifierSpec> named(List<RulePack.ModifierSpec> specs, Identifier modifier) {
		return specs.stream().filter(spec -> spec.id().equals(modifier)).toList();
	}

	/** Reads each tag at most once per entity instead of once per entry that names it. */
	private static BiPredicate<Identifier, Identifier> cachingTagMembership() {
		Map<Identifier, Predicate<Identifier>> resolved = new HashMap<>();
		return (tagId, typeId) -> resolved.computeIfAbsent(tagId, EntityRuleService::tagMembership).test(typeId);
	}

	private static Predicate<Identifier> tagMembership(Identifier tagId) {
		TagKey<EntityType<?>> key = TagKey.create(Registries.ENTITY_TYPE, tagId);
		Set<Identifier> members = new HashSet<>();
		for (Holder<EntityType<?>> holder : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(key)) {
			holder.unwrapKey().ifPresent(resourceKey -> members.add(resourceKey.identifier()));
		}
		return members::contains;
	}

	private static Optional<Holder<Attribute>> attributeHolder(Identifier attributeId) {
		if (!BuiltInRegistries.ATTRIBUTE.containsKey(attributeId)) {
			return Optional.empty();
		}
		return Optional.of(BuiltInRegistries.ATTRIBUTE.wrapAsHolder(BuiltInRegistries.ATTRIBUTE.getValue(attributeId)));
	}
}
