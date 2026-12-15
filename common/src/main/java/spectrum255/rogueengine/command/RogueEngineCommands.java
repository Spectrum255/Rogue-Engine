package spectrum255.rogueengine.command;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.Difficulty;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.level.storage.LevelResource;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.BoxAvailability;
import spectrum255.rogueengine.dimension.BoxRestoreOutcome;
import spectrum255.rogueengine.dimension.BoxRuleApplier;
import spectrum255.rogueengine.dimension.BoxRuleOverrides;
import spectrum255.rogueengine.dimension.BoxRuleViews;
import spectrum255.rogueengine.dimension.EntityRuleService;
import spectrum255.rogueengine.dimension.PersistedBoxGameRules;
import spectrum255.rogueengine.dimension.PlayerTransferService;
import spectrum255.rogueengine.instance.BoxCreationService;
import spectrum255.rogueengine.instance.BoxDestroyService;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.instance.BoxLifecycleService;
import spectrum255.rogueengine.instance.BoxManager;
import spectrum255.rogueengine.instance.BoxState;
import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.map.MapSceneCatalog;
import spectrum255.rogueengine.map.prebuilt.PrebuiltManifest;
import spectrum255.rogueengine.map.prebuilt.PrebuiltImportService;
import spectrum255.rogueengine.map.prebuilt.PrebuiltSource;
import spectrum255.rogueengine.map.SceneResetService;
import spectrum255.rogueengine.map.SelectionRequest;
import spectrum255.rogueengine.map.SaveImportService;
import spectrum255.rogueengine.map.SnapshotCaptureService;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;
import spectrum255.rogueengine.mixin.ServerChunkCacheAccessor;
import spectrum255.rogueengine.platform.ConfigLayout;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.ProfileCatalog;
import spectrum255.rogueengine.profile.RulePack;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.ServerRuntime;
import spectrum255.rogueengine.tool.DatapackAuthoringService;

public final class RogueEngineCommands {
	public static final String ROOT = "rogueengine";
	/** How many ids a refused attribute switch names before it says how many more there are. */
	private static final int DECLARED_IDS_LISTED = 8;

	private RogueEngineCommands() {
	}

	public static void register() {
		RogueEngine.platform().onCommandRegistration(RogueEngineCommands::register);
	}

	private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		registerAdmin(dispatcher);
		dispatcher.register(Commands.literal(ROOT)
				.then(Commands.literal("profile")
						.requires(source -> nonAdmin(source))
						.then(Commands.literal("list").executes(RogueEngineCommands::listProfiles)))
				.then(Commands.literal("map")
						.requires(source -> nonAdmin(source))
						.then(Commands.literal("snapshot")
								.then(Commands.literal("capture")
										.then(Commands.argument("id", IdentifierArgument.id())
											.then(Commands.argument("from", BlockPosArgument.blockPos())
												.then(Commands.argument("to", BlockPosArgument.blockPos())
													.executes(RogueEngineCommands::captureSnapshot)))))))
				.then(Commands.literal("instance")
						.then(Commands.literal("create")
								.requires(source -> nonAdmin(source))
								.then(Commands.argument("profile", IdentifierArgument.id())
										.suggests((context, builder) -> {
											ProfileCatalog.from(context.getSource().getServer().reloadableRegistries().lookup()).ids()
													.forEach(id -> builder.suggest(id.toString()));
											return builder.buildFuture();
										})
										.executes(context -> create(context, null))
										.then(Commands.literal("create-map")
												.then(Commands.argument("scenes", StringArgumentType.greedyString())
														.executes(context -> createWithMaps(context,
															StringArgumentType.getString(context, "scenes")))))
										.then(Commands.argument("name", StringArgumentType.greedyString())
													.executes(context -> create(context, StringArgumentType.getString(context, "name"))))))
						.then(Commands.literal("list")
								.requires(source -> nonAdmin(source))
								.executes(RogueEngineCommands::listInstances))
						.then(Commands.literal("info")
								.requires(source -> nonAdmin(source))
								.then(Commands.argument("box", boxArgumentType(false))
										.suggests((context, builder) -> {
											addBoxSuggestions(context, builder);
											return builder.buildFuture();
										})
										.executes(RogueEngineCommands::info)))
						.then(Commands.literal("teleport")
								.requires(source -> nonAdmin(source))
								.then(Commands.argument("box", boxArgumentType(false))
										.suggests((context, builder) -> {
											addBoxSuggestions(context, builder);
											return builder.buildFuture();
										})
										.executes(RogueEngineCommands::teleport)))
						.then(Commands.literal("evacuate")
								.requires(source -> nonAdmin(source))
								.then(Commands.argument("box", boxArgumentType(false))
										.suggests(RogueEngineCommands::suggestBoxes)
										.executes(RogueEngineCommands::evacuate)))
						.then(Commands.literal("archive")
								.requires(source -> nonAdmin(source))
								.then(Commands.argument("box", boxArgumentType(false))
										.suggests(RogueEngineCommands::suggestBoxes)
										.executes(RogueEngineCommands::archive)))
						.then(Commands.literal("restore")
								.requires(source -> nonAdmin(source))
								.then(Commands.argument("box", boxArgumentType(false))
										.suggests(RogueEngineCommands::suggestBoxes)
										.executes(RogueEngineCommands::restore)))
						.then(Commands.literal("reset")
							.requires(source -> nonAdmin(source))
							.then(Commands.argument("box", boxArgumentType(false))
									.suggests(RogueEngineCommands::suggestBoxes)
										.executes(RogueEngineCommands::reset)))));
		registerImportCommand(dispatcher);
		registerPrebuiltCommands(dispatcher);
	}

	/**
	 * The prebuilt cache is instance level rather than per world: importing reads a save from disk, so that one
	 * is restricted to a source without an entity, while checking progress or triggering a background compile is
	 * safe for any moderator source.
	 *
	 * <p>Worth knowing before relying on it: "no entity" is the server command source, which is what a data pack
	 * function and a command block run as too, and both carry permission level 2 like the console does. The gate
	 * keeps players out of it, not installed content. Everything those commands can reach is therefore confined
	 * to the engine's own directories by {@code PrebuiltSource.directory} and the cache key checks, so the widest
	 * thing a function can do here is stage a save it can name into the prebuilt source root. A config opt-in for
	 * disk importing is the way to close that too, and is deliberately not assumed here.</p>
	 */
	private static void registerPrebuiltCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
		// Eight positional arguments would nest unreadably, so the chain is folded from the innermost
		// argument outwards: import <id> <source> <from_x> <from_z> <to_x> <to_z> <anchor_x> <anchor_z>.
		ArgumentBuilder<CommandSourceStack, ?> importChain = Commands.argument("anchor_z",
				IntegerArgumentType.integer()).executes(RogueEngineCommands::importPrebuilt);
		for (String name : List.of("anchor_x", "to_z", "to_x", "from_z", "from_x", "source", "id")) {
			ArgumentType<?> type = switch (name) {
				case "id" -> IdentifierArgument.id();
				case "source" -> StringArgumentType.string();
				default -> IntegerArgumentType.integer();
			};
			importChain = Commands.argument(name, type).then(importChain);
		}
		LiteralArgumentBuilder<CommandSourceStack> importCommand = Commands.literal("import")
				.requires(source -> source.getEntity() == null)
				.then(importChain);
		LiteralArgumentBuilder<CommandSourceStack> prebuilt = Commands.literal("prebuilt")
				.then(importCommand)
				.then(Commands.literal("compile")
						.executes(RogueEngineCommands::compileAllPrebuilt)
						.then(Commands.argument("id", IdentifierArgument.id())
								.executes(RogueEngineCommands::compilePrebuilt)))
				.then(Commands.literal("status")
						.then(Commands.argument("id", IdentifierArgument.id())
								.executes(RogueEngineCommands::prebuiltStatus)))
				.then(Commands.literal("list").executes(RogueEngineCommands::listPrebuilt))
				.then(Commands.literal("prune")
						.requires(source -> source.getEntity() == null)
						.executes(RogueEngineCommands::prunePrebuilt));
		dispatcher.register(Commands.literal(ROOT)
				.then(Commands.literal("map")
						.requires(source -> nonAdmin(source))
						.then(prebuilt)));
	}

	private static int importPrebuilt(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerRuntime runtime = runtime(context);
		Identifier id = IdentifierArgument.getId(context, "id");
		Path importSource;
		try {
			importSource = ImportSources.resolve(context.getSource().getServer(),
					StringArgumentType.getString(context, "source"));
		} catch (IOException exception) {
			return fail(context, exception.getMessage());
		}
		int fromX = IntegerArgumentType.getInteger(context, "from_x");
		int fromZ = IntegerArgumentType.getInteger(context, "from_z");
		int toX = IntegerArgumentType.getInteger(context, "to_x");
		int toZ = IntegerArgumentType.getInteger(context, "to_z");
		int anchorX = IntegerArgumentType.getInteger(context, "anchor_x");
		int anchorZ = IntegerArgumentType.getInteger(context, "anchor_z");
		ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION,
				Identifier.withDefaultNamespace("overworld"));
		try {
			PrebuiltImportService service = new PrebuiltImportService(ConfigLayout.prebuiltSourceRoot(),
					ConfigLayout.importsRoot(), runtime.prebuilt());
			PrebuiltImportService.Imported imported = runtime.mutate(() -> {
				try {
					return service.importArea(id, importSource, dimension, fromX, fromZ, toX, toZ, anchorX, anchorZ);
				} catch (IOException exception) {
					throw new java.io.UncheckedIOException(exception);
				}
			}, () -> null);
			if (imported == null) {
				return fail(context, "Another box operation is in progress");
			}
			context.getSource().sendSuccess(() -> Component.literal("Imported prebuilt source " + id
					+ " files=" + imported.files().size() + " bytes=" + imported.bytes()
					+ " sha256=" + imported.source().sourceHash()
					+ " cache=" + imported.source().cacheKey()
					+ (imported.queued() ? " (compiling in the background)" : " (already compiled)")), false);
			return 1;
		} catch (Exception exception) {
			return fail(context, "Prebuilt import failed: " + exception.getMessage());
		}
	}

	private static int compileAllPrebuilt(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		return compile(context, Optional.empty());
	}

	private static int compilePrebuilt(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		return compile(context, Optional.of(IdentifierArgument.getId(context, "id")));
	}

	private static int compile(CommandContext<CommandSourceStack> context, Optional<Identifier> filter) {
		ServerRuntime runtime = runtime(context);
		try {
			List<PrebuiltSource> targets = prebuiltTargets(runtime.prebuilt().importedSources(), filter);
			int queued = 0;
			for (PrebuiltSource source : targets) {
				if (runtime.prebuilt().queueImportedSource(source)) {
					queued++;
				}
			}
			int queuedCount = queued;
			int skipped = targets.size() - queuedCount;
			context.getSource().sendSuccess(() -> Component.literal(
					"Prebuilt compile: " + queuedCount + " queued, " + skipped + " already ready or running"),
					false);
			return queuedCount;
		} catch (Exception exception) {
			return fail(context, "Prebuilt compile failed: " + exception.getMessage());
		}
	}

	private static int prebuiltStatus(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerRuntime runtime = runtime(context);
		Identifier id = IdentifierArgument.getId(context, "id");
		try {
			PrebuiltSource source = runtime.prebuilt().readSource(id)
					.orElseThrow(() -> new IllegalArgumentException("Unknown prebuilt source: " + id));
			Optional<PrebuiltManifest> manifest = runtime.prebuilt().compiler().manifest(source.cacheKey());
			context.getSource().sendSuccess(() -> Component.literal(prebuiltStatusText(source, manifest)), false);
			int waiting = runtime.creations().waitingOn(source.cacheKey());
			if (waiting > 0) {
				long seconds = runtime.creations().earliestRemainingSeconds(source.cacheKey());
				context.getSource().sendSuccess(() -> Component.literal(queuedCreationsText(waiting, seconds)), false);
			}
			return 1;
		} catch (Exception exception) {
			return fail(context, "Prebuilt status failed: " + exception.getMessage());
		}
	}

	private static int listPrebuilt(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerRuntime runtime = runtime(context);
		try {
			List<PrebuiltSource> sources = runtime.prebuilt().importedSources();
			List<String> lines = new ArrayList<>();
			for (PrebuiltSource source : sources) {
				lines.add(prebuiltStatusText(source, runtime.prebuilt().compiler().manifest(source.cacheKey())));
			}
			if (lines.isEmpty()) {
				return fail(context, "No prebuilt source has been imported");
			}
			for (String line : lines) {
				context.getSource().sendSuccess(() -> Component.literal(line), false);
			}
			return lines.size();
		} catch (Exception exception) {
			return fail(context, "Prebuilt list failed: " + exception.getMessage());
		}
	}

	private static int prunePrebuilt(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerRuntime runtime = runtime(context);
		try {
			Set<String> referenced = new LinkedHashSet<>();
			for (PrebuiltSource source : runtime.prebuilt().importedSources()) {
				referenced.add(source.cacheKey());
			}
			referenced.addAll(runtime.prebuilt()
					.scanDeclaredScenes(MapSceneCatalog.from(
							context.getSource().getServer().reloadableRegistries().lookup()))
					.referencedCacheKeys());
			List<String> removed = runtime.prebuilt().compiler().prune(referenced);
			context.getSource().sendSuccess(() -> Component.literal(
					"Pruned " + removed.size() + " prebuilt cache(s): " + removed), false);
			return removed.size();
		} catch (Exception exception) {
			return fail(context, "Prebuilt prune failed: " + exception.getMessage());
		}
	}

	/** @return the imported sources the filter selects, or all of them when it is empty */
	static List<PrebuiltSource> prebuiltTargets(List<PrebuiltSource> sources, Optional<Identifier> filter)
			throws IllegalArgumentException {
		if (filter.isEmpty()) {
			return List.copyOf(sources);
		}
		List<PrebuiltSource> matched = sources.stream()
				.filter(source -> source.id().equals(filter.get())).toList();
		if (matched.isEmpty()) {
			throw new IllegalArgumentException("Unknown prebuilt source: " + filter.get());
		}
		return matched;
	}

	/** One line describing a compile, used by both {@code status} and {@code list}. */
	static String prebuiltStatusText(PrebuiltSource source, Optional<PrebuiltManifest> manifest) {
		if (manifest.isEmpty()) {
			return "Prebuilt " + source.id() + " has not been compiled; run /rogueengine map prebuilt compile "
					+ source.id();
		}
		PrebuiltManifest state = manifest.get();
		return switch (state.status()) {
			case READY -> "Prebuilt " + source.id() + " is ready: " + state.progress() + " cache=" + state.cacheKey();
			case COMPILING -> "Prebuilt " + source.id() + " is compiling: " + state.progress()
					+ " (" + percent(state) + "%)";
			case FAILED -> "Prebuilt " + source.id() + " failed: " + state.error().orElse("unknown cause");
		};
	}

	private static int percent(PrebuiltManifest manifest) {
		if (manifest.chunkTotal() <= 0) {
			return 0;
		}
		return (int) (manifest.chunkDone() * 100L / manifest.chunkTotal());
	}

	private static void registerImportCommand(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal(ROOT)
				.then(Commands.literal("map")
					.requires(source -> nonAdmin(source))
					.then(Commands.literal("snapshot")
						.then(Commands.literal("import")
							.requires(source -> source.getEntity() == null)
							.then(Commands.argument("id", IdentifierArgument.id())
								.then(Commands.argument("source", StringArgumentType.string())
									.then(Commands.argument("dimension", IdentifierArgument.id())
										.then(Commands.argument("from", BlockPosArgument.blockPos())
											.then(Commands.argument("to", BlockPosArgument.blockPos())
												.then(Commands.argument("entities", StringArgumentType.word())
														.suggests((context, builder) -> builder.suggest("true").suggest("false").buildFuture())
													.then(Commands.argument("block_entities", StringArgumentType.word())
														.suggests((context, builder) -> builder.suggest("true").suggest("false").buildFuture())
														.executes(RogueEngineCommands::importSnapshot))))))))))));
	}

	private static boolean boolArgument(CommandContext<CommandSourceStack> context, String name) throws CommandSyntaxException {
		String value = StringArgumentType.getString(context, name);
		if (!value.equals("true") && !value.equals("false")) {
			throw new CommandSyntaxException(
					new SimpleCommandExceptionType(Component.literal("Expected true or false")),
					Component.literal(value));
		}
		return Boolean.parseBoolean(value);
	}

	private static int importSnapshot(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerRuntime runtime = runtime(context);
		Identifier id = IdentifierArgument.getId(context, "id");
		Path importSource;
		try {
			importSource = ImportSources.resolve(context.getSource().getServer(),
					StringArgumentType.getString(context, "source"));
		} catch (IOException exception) {
			return fail(context, exception.getMessage());
		}
		ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION,
				IdentifierArgument.getId(context, "dimension"));
		var from = BlockPosArgument.getBlockPos(context, "from");
		var to = BlockPosArgument.getBlockPos(context, "to");
		boolean entities = boolArgument(context, "entities");
		boolean blockEntities = boolArgument(context, "block_entities");
		Path worldRoot = ((MinecraftServerAccessor) context.getSource().getServer()).getStorageSource()
				.getLevelPath(LevelResource.ROOT);
		try {
			SaveImportService.Imported imported = runtime.mutate(
					() -> {
						try {
							return new SaveImportService(worldRoot, context.getSource().getServer().registryAccess())
									.importSnapshot(id, importSource, dimension, from, to,
										new SaveImportService.ImportOptions(entities, blockEntities));
						} catch (java.io.IOException exception) {
							throw new java.io.UncheckedIOException(exception);
						}
					},
					() -> null);
			if (imported == null) {
				return fail(context, "Another box operation is in progress");
			}
			context.getSource().sendSuccess(() -> Component.literal(
					"Imported snapshot " + id + " to " + imported.file() + " sha256=" + imported.hash()
							+ " blocks=" + imported.blocks() + " block_entities=" + imported.blockEntities()
							+ " entities=" + imported.entities()), false);
			return 1;
		} catch (Exception exception) {
			return fail(context, "Snapshot import failed: " + exception.getMessage());
		}
	}

	/**
	 * The root path is registered once per group, and Brigadier keeps only the requirement of the node it
	 * already has when a later registration merges onto it. Guards therefore go on literals that appear in
	 * exactly one registration: putting the non-player check on {@code admin} would silently disable it.
	 */
	private static void registerAdmin(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal(ROOT)
				.then(Commands.literal("admin")
						.requires(source -> admin(source))
						.then(Commands.literal("destroy")
								.then(Commands.literal("prepare")
										.then(Commands.argument("box", boxArgumentType(false))
											.suggests(RogueEngineCommands::suggestBoxes)
												.executes(RogueEngineCommands::prepareDestroy)))
								.then(Commands.literal("confirm")
										.then(Commands.argument("box", boxArgumentType(true))
											.suggests(RogueEngineCommands::suggestBoxes)
												.then(Commands.argument("token", StringArgumentType.word())
												.executes(RogueEngineCommands::confirmDestroy))))
								.then(Commands.literal("force")
										.then(Commands.argument("box", boxArgumentType(false))
												.suggests(RogueEngineCommands::suggestBoxes)
													.executes(RogueEngineCommands::forceDestroy)))
								.then(Commands.literal("cancel")
											.then(Commands.argument("box", boxArgumentType(false))
													.suggests(RogueEngineCommands::suggestBoxes)
														.executes(RogueEngineCommands::cancelDestroy))))));
		dispatcher.register(Commands.literal(ROOT)
					.then(Commands.literal("admin")
						.requires(source -> admin(source))
						.then(Commands.literal("datapack")
							.requires(source -> source.getEntity() == null)
							.then(Commands.literal("import")
								.then(Commands.argument("pack_name", StringArgumentType.word())
									.then(Commands.argument("source", StringArgumentType.string())
										.executes(RogueEngineCommands::importDatapack)))))));
		dispatcher.register(Commands.literal(ROOT)
					.then(Commands.literal("admin")
							.requires(source -> admin(source))
							.then(Commands.literal("stats").executes(RogueEngineCommands::stats))
							.then(Commands.literal("recover").executes(RogueEngineCommands::recover))
							.then(Commands.literal("instance")
									.then(Commands.literal("rule")
											.then(Commands.literal("set")
													.then(Commands.argument("box", boxArgumentType(true))
															.suggests(RogueEngineCommands::suggestBoxes)
															.then(Commands.argument("rule", IdentifierArgument.id())
																	.suggests(RogueEngineCommands::suggestRules)
																	.then(Commands.argument("value", StringArgumentType.word())
																			.executes(RogueEngineCommands::setBoxRule)))))
											.then(Commands.literal("get")
													.then(Commands.argument("box", boxArgumentType(true))
															.suggests(RogueEngineCommands::suggestBoxes)
															.then(Commands.argument("rule", IdentifierArgument.id())
																	.suggests(RogueEngineCommands::suggestRules)
																	.executes(RogueEngineCommands::getBoxRule))))
											.then(Commands.literal("list")
													// "all" goes before the reference, not after it. A box reference that
													// ends a command is a greedy string, so a trailing flag would be
													// read into the name and the lookup would fail on "uuid all".
													.then(Commands.literal("all")
															.then(Commands.argument("box", boxArgumentType(false))
																	.suggests(RogueEngineCommands::suggestBoxes)
																	.executes(context -> listBoxRules(context, true))))
													.then(Commands.argument("box", boxArgumentType(false))
															.suggests(RogueEngineCommands::suggestBoxes)
															.executes(RogueEngineCommands::listBoxRules)))
											.then(Commands.literal("reset")
													.then(Commands.argument("box", boxArgumentType(false))
															.suggests(RogueEngineCommands::suggestBoxes)
															.executes(RogueEngineCommands::resetBoxRules))))
									.then(Commands.literal("difficulty")
											.then(Commands.literal("set")
													.then(Commands.argument("box", boxArgumentType(true))
															.suggests(RogueEngineCommands::suggestBoxes)
															.then(Commands.argument("name", StringArgumentType.word())
																	.executes(RogueEngineCommands::setBoxDifficulty))))
											.then(Commands.literal("get")
													.then(Commands.argument("box", boxArgumentType(false))
															.suggests(RogueEngineCommands::suggestBoxes)
															.executes(RogueEngineCommands::getBoxDifficulty))))
									.then(Commands.literal("environment")
											// Read only on purpose: the write seam for these layers is the rule pack,
											// and a runtime editor would need a stored form the override file does
											// not carry yet, so this reports instead of pretending to tune.
											.then(Commands.literal("get")
													.then(Commands.argument("box", boxArgumentType(false))
															.suggests(RogueEngineCommands::suggestBoxes)
															.executes(RogueEngineCommands::getBoxEnvironment))))
									.then(Commands.literal("attribute")
											.then(Commands.literal("disable")
													.then(Commands.argument("box", boxArgumentType(true))
															.suggests(RogueEngineCommands::suggestBoxes)
															.then(Commands.argument("modifier", IdentifierArgument.id())
																	.executes(context -> setBoxAttribute(context, true)))))
											.then(Commands.literal("enable")
													.then(Commands.argument("box", boxArgumentType(true))
															.suggests(RogueEngineCommands::suggestBoxes)
															.then(Commands.argument("modifier", IdentifierArgument.id())
																	.executes(context -> setBoxAttribute(context, false)))))))
							.then(Commands.literal("permissions")
									.then(Commands.literal("reload")
											.executes(RogueEngineCommands::reloadPermissions)))
							.then(Commands.literal("diagnostics")
									.then(Commands.literal("reload")
											.executes(RogueEngineCommands::reloadDiagnostics)))));
	}

	private static int importDatapack(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		String packName = StringArgumentType.getString(context, "pack_name");
		Path importSource;
		try {
			importSource = ImportSources.resolve(context.getSource().getServer(),
					StringArgumentType.getString(context, "source"));
		} catch (IOException exception) {
			return fail(context, exception.getMessage());
		}
		ServerRuntime runtime = runtime(context);
		try {
			Boolean imported = runtime.mutate(() -> {
				try {
					new DatapackAuthoringService(DatapackAuthoringService.configRoot())
							.importZip(importSource, packName);
					return true;
				} catch (java.io.IOException exception) {
					throw new java.io.UncheckedIOException(exception);
				}
			}, () -> false);
			if (!imported) {
				return fail(context, "Another box operation is in progress");
			}
			context.getSource().sendSuccess(() -> Component.literal("Imported local datapack " + packName), false);
			return 1;
		} catch (Exception exception) {
			return fail(context, "Datapack import failed: " + exception.getMessage());
		}
	}

	private static int captureSnapshot(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerPlayer player = context.getSource().getPlayerOrException();
		Identifier id = IdentifierArgument.getId(context, "id");
		var from = BlockPosArgument.getLoadedBlockPos(context, "from");
		var to = BlockPosArgument.getLoadedBlockPos(context, "to");
		var storage = ((MinecraftServerAccessor) context.getSource().getServer()).getStorageSource();
		Path worldRoot = storage.getLevelPath(LevelResource.ROOT);
		try {
			SnapshotCaptureService.Captured captured = new SnapshotCaptureService(worldRoot,
					context.getSource().getServer().registryAccess()).capture(player.level(), from, to, id);
			context.getSource().sendSuccess(() -> Component.literal(
					"Captured snapshot " + id + " to " + captured.file() + " sha256=" + captured.hash()
							+ " blocks=" + captured.blocks() + " block_entities=" + captured.blockEntities()
							+ " entities=" + captured.entities()), false);
			return 1;
		} catch (Exception exception) {
			return fail(context, "Snapshot capture failed: " + exception.getMessage());
		}
	}

	private static int stats(CommandContext<CommandSourceStack> context) {
		context.getSource().sendSuccess(() -> Component.literal(runtime(context).metrics().snapshot()), false);
		return 1;
	}

	private static int recover(CommandContext<CommandSourceStack> context) {
		try {
			ServerLifecycleHooks.recoverNow(context.getSource().getServer());
			context.getSource().sendSuccess(() -> Component.literal("Recovery scan completed"), true);
			return 1;
		} catch (Exception exception) {
			return fail(context, "Recovery failed: " + exception.getMessage());
		}
	}

	private static int prepareDestroy(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		Object owner = destroyOwner(context.getSource().getPlayer(), context.getSource().getServer());
		BoxDestroyService.PrepareResult result = runtime.mutate(
				() -> new BoxDestroyService(runtime).prepare(owner, id),
				() -> new BoxDestroyService.Rejected("Another box operation is in progress"));
		if (result instanceof BoxDestroyService.Prepared prepared) {
			context.getSource().sendSuccess(() -> Component.literal(
					"Destroy token: " + prepared.token() + "\nContent hash: " + prepared.contentHash()), false);
			return 1;
		}
		return fail(context, ((BoxDestroyService.Rejected) result).reason());
	}

	private static int confirmDestroy(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		String token = StringArgumentType.getString(context, "token");
		ServerRuntime runtime = runtime(context);
		Object owner = destroyOwner(context.getSource().getPlayer(), context.getSource().getServer());
		BoxDestroyService.LifecycleResult result = runtime.mutate(
				() -> new BoxDestroyService(runtime).confirm(owner, id, token),
				() -> new BoxDestroyService.Rejected("Another box operation is in progress"));
		if (result instanceof BoxDestroyService.Destroyed) {
			context.getSource().sendSuccess(() -> Component.literal("Destroyed " + id + " (quarantined)"), true);
			return 1;
		}
		return fail(context, ((BoxDestroyService.Rejected) result).reason());
	}

	/**
	 * One step archive plus destroy for unattended packs. Both halves run inside a single mutation gate
	 * because {@code ServerRuntime.mutate} is not reentrant, and the archive keeps its own preconditions,
	 * so a box that still has players inside is refused here exactly as it is by {@code instance archive}.
	 */
	private static int forceDestroy(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		String refusal = runtime.mutate(() -> {
			BoxInstance box = runtime.boxes().get(id).orElse(null);
			if (box == null) {
				return "Unknown box: " + id;
			}
			if (box.state() != BoxState.ARCHIVED) {
				BoxLifecycleService.LifecycleResult archived = new BoxLifecycleService(runtime).archive(id);
				if (archived instanceof BoxLifecycleService.Rejected rejected) {
					return "Could not archive before destroy: " + rejected.reason();
				}
			}
			BoxDestroyService.LifecycleResult destroyed = new BoxDestroyService(runtime).force(id);
			return destroyed instanceof BoxDestroyService.Destroyed ? null
					: ((BoxDestroyService.Rejected) destroyed).reason();
		}, () -> "Another box operation is in progress");
		if (refusal != null) {
			return fail(context, refusal);
		}
		context.getSource().sendSuccess(() -> Component.literal("Destroyed " + id + " (quarantined)"), true);
		return 1;
	}

	private static int cancelDestroy(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		new BoxDestroyService(runtime(context)).cancel(
				destroyOwner(context.getSource().getPlayer(), context.getSource().getServer()), id);
		context.getSource().sendSuccess(() -> Component.literal("Destroy request cancelled"), true);
		return 1;
	}

	private static int listProfiles(CommandContext<CommandSourceStack> context) {
		try {
			ProfileCatalog.from(context.getSource().getServer().reloadableRegistries().lookup()).ids()
					.forEach(id -> context.getSource().sendSuccess(() -> Component.literal(id.toString()), false));
			return 1;
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to list Rogue Engine profiles", exception);
			return fail(context, "Profile catalog failed: " + exception.getClass().getSimpleName() + ": " + exception.getMessage());
		}
	}

	private static int create(CommandContext<CommandSourceStack> context, String defaultName) {
		return create(context, defaultName, SelectionRequest.all());
	}

	private static int createWithMaps(CommandContext<CommandSourceStack> context, String scenes) {
		List<Identifier> sceneIds = Arrays.stream(scenes.split(","))
				.map(String::trim)
				.filter(value -> !value.isEmpty())
				.map(Identifier::parse)
				.toList();
		return create(context, null, new SelectionRequest(sceneIds, List.of()));
	}

	private static int create(CommandContext<CommandSourceStack> context, String defaultName, SelectionRequest selectionRequest) {
		ServerRuntime runtime = runtime(context);
		if (runtime.isReloading() || runtime.isStopping()) {
			return fail(context, "The engine is reloading or stopping");
		}
		Identifier profile = IdentifierArgument.getId(context, "profile");
		String name = defaultName;
		try {
			name = StringArgumentType.getString(context, "name");
		} catch (IllegalArgumentException ignored) {
			// The optional display name was omitted.
		}
		final Identifier selectedProfile = profile;
		final String boxName = name == null ? runtime.boxes().nextDefaultName() : name;
		ServerPlayer requester = context.getSource().getPlayer();
		UUID requesterId = requester == null ? null : requester.getUUID();
		BoxCreationService.CreateResult result = runtime.mutate(
				() -> runtime.creation().create(selectedProfile, boxName, selectionRequest, null, requesterId),
				() -> new BoxCreationService.Rejected("Another box operation is in progress"));
		if (result instanceof BoxCreationService.Created created) {
			context.getSource().sendSuccess(() -> Component.literal("Created box " + created.id()), true);
			return 1;
		}
		if (result instanceof BoxCreationService.Pending pending) {
			context.getSource().sendSuccess(() -> Component.literal("Preparing box " + pending.id()), true);
			return 1;
		}
		if (result instanceof BoxCreationService.Deferred deferred) {
			context.getSource().sendSuccess(() -> Component.literal("Box creation queued: " + deferred.name()
					+ " — waiting for prebuilt compile " + deferred.sourceId() + " (up to "
					+ deferred.deadlineSeconds() / 60 + " minutes)."), true);
			return 1;
		}
		return fail(context, ((BoxCreationService.Rejected) result).reason());
	}

	private static int listInstances(CommandContext<CommandSourceStack> context) {
		for (BoxInstance instance : runtime(context).boxes().all()) {
			context.getSource().sendSuccess(() -> Component.literal(instance.id() + " " + instance.state() + " " + instance.name()
					+ unavailableSuffix(instance.id())), false);
		}
		return 1;
	}

	private static int info(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		BoxInstance instance = runtime(context).boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		var definition = runtime(context).journal().definition(id);
		context.getSource().sendSuccess(() -> Component.literal(
				instance.id() + " state=" + instance.state() + " version=" + instance.stateVersion()
						+ " profile=" + definition.map(value -> value.profileId().toString()).orElse("<missing>")
						+ " seed=" + definition.map(value -> Long.toString(value.seed())).orElse("<missing>")
						+ definition.map(value -> value.sceneSnapshot() == null ? ""
							: " map=" + value.sceneSnapshot().sceneId() + " resets=" + value.sceneSnapshot().resetCount())
							.orElse("") + unavailableSuffix(id)), false);
		return 1;
	}

	private static int teleport(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerRuntime runtime = runtime(context);
		if (runtime.isReloading() || runtime.isStopping()) {
			return fail(context, "The engine is reloading or stopping");
		}
		UUID id = requireBoxId(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ACTIVE) {
			return fail(context, "Box is not active: " + id);
		}
		if (BoxAvailability.isUnavailable(id)) {
			return fail(context, unavailableMessage(instance, id));
		}
		var definition = runtime.journal().definition(id)
				.orElseThrow(() -> new IllegalStateException("Box definition is missing"));
		new PlayerTransferService(runtime).teleport(context.getSource().getPlayerOrException(), definition);
		context.getSource().sendSuccess(() -> Component.literal("Preparing teleport to " + id), true);
		return 1;
	}

	private static int evacuate(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerRuntime runtime = runtime(context);
		UUID id = requireBoxId(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ACTIVE) {
			return fail(context, "Box is not active: " + id);
		}
		if (BoxAvailability.isUnavailable(id)) {
			return fail(context, unavailableMessage(instance, id));
		}
		List<ServerLevel> family = runtime.dimensions().loadedFamily(id);
		if (family.isEmpty()) {
			return fail(context, "Box dimension is not loaded");
		}
		PlayerTransferService transfer = new PlayerTransferService(runtime);
		// One occupant's broken session must not strand the rest of the room. Evacuate runs before a reset an
		// operator believes is safe, so a refusal has to name the players that stayed and the reason per player,
		// and the players behind them still have to be moved on the first attempt rather than on the third retry.
		// The whole family, because a player who walked into the box's own nether is still inside the box, and an
		// evacuation that reported a number read off the body alone would claim a room it had not emptied.
		List<ServerPlayer> occupants = new ArrayList<>();
		for (ServerLevel level : family) {
			occupants.addAll(level.players());
		}
		List<String> refused = new ArrayList<>();
		for (ServerPlayer player : occupants) {
			try {
				transfer.evacuate(player);
			} catch (RuntimeException exception) {
				RogueEngine.LOGGER.error("Evacuate skipped {} in box {}", player.getName().getString(), id,
						exception);
				refused.add(player.getName().getString() + ": " + exception.getMessage());
			}
		}
		if (!refused.isEmpty()) {
			return fail(context, "Evacuated " + (occupants.size() - refused.size()) + " of " + occupants.size()
					+ " from " + id + ", refused - " + String.join("; ", refused));
		}
		context.getSource().sendSuccess(() -> Component.literal("Evacuated " + occupants.size() + " players from " + id),
				true);
		return 1;
	}

	private static int archive(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxLifecycleService.LifecycleResult result = runtime.mutate(
				() -> new BoxLifecycleService(runtime).archive(id),
				() -> new BoxLifecycleService.Rejected("Another box operation is in progress"));
		if (result instanceof BoxLifecycleService.Success) {
			context.getSource().sendSuccess(() -> Component.literal("Archived " + id), true);
			return 1;
		}
		return fail(context, ((BoxLifecycleService.Rejected) result).reason());
	}

	private static int restore(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxLifecycleService.LifecycleResult result = runtime.mutate(
				() -> new BoxLifecycleService(runtime).restore(id),
				() -> new BoxLifecycleService.Rejected("Another box operation is in progress"));
		if (result instanceof BoxLifecycleService.Success) {
			context.getSource().sendSuccess(() -> Component.literal("Restored " + id), true);
			return 1;
		}
		return fail(context, ((BoxLifecycleService.Rejected) result).reason());
	}

	private static int reset(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		SceneResetService.ResetResult result = runtime.mutate(
				() -> runtime.sceneResets().reset(id, MapScene.RefreshTrigger.MANUAL),
				() -> new SceneResetService.Rejected("Another box operation is in progress"));
		if (result instanceof SceneResetService.Started started) {
			context.getSource().sendSuccess(() -> Component.literal("Resetting box " + started.id()), true);
			return 1;
		}
		if (result instanceof SceneResetService.Pending pending) {
			context.getSource().sendSuccess(() -> Component.literal("Reset pending for box " + pending.id()), true);
			return 1;
		}
		return fail(context, ((SceneResetService.Rejected) result).reason());
	}

	/**
	 * Which of the three layers a reported value is standing on. Two states are not enough: a box copy starts as a
	 * full mirror of the server wide rules, so a value nobody touched is not "from the snapshot" - it is the global
	 * default the box inherited, and only the rules a pack actually declared were chosen by anybody.
	 */
	enum RuleSource {
		OVERRIDE("override"), PACK("pack"), GLOBAL("global");

		private final String label;

		RuleSource(String label) {
			this.label = label;
		}

		static RuleSource of(boolean overridden, boolean declared) {
			return overridden ? OVERRIDE : declared ? PACK : GLOBAL;
		}
	}

	/** One report line, shared by {@code rule get} and {@code rule list} so both spell the source the same way. */
	static String ruleReportLine(String key, String value, RuleSource source) {
		return key + " = " + value + " (" + source.label + ")";
	}

	static String ruleListFooter(int total, int overridden, int hidden) {
		String counted = overridden + " of " + total + " rules come from overrides";
		return hidden > 0
				? counted + " (" + hidden + " untouched server wide rules hidden, list all <box> shows them)"
				: counted;
	}

	/** The one rule whose answer vanilla also keeps somewhere else, so a report has to name both halves. */
	private static final String SPAWN_MONITOR_RULE = "minecraft:spawn_monsters";

	/**
	 * The spawn latch vanilla copies out of {@link net.minecraft.world.level.Level#getGameRules} into
	 * {@code ServerChunkCache}, where it decides whether hostile mobs spawn at all. Vanilla refreshes it on level
	 * prepare, on {@code /difficulty} and on the server-wide rule notification this mod suppresses, so
	 * {@link BoxRuleApplier} re-derives it per box through the write seam. The pair is printed because "the rule
	 * says false" is not yet "nothing hostile spawns": a refresh that ever went missing would otherwise read as a
	 * healthy box on every report while creepers kept arriving.
	 */
	static String spawnLatchSuffix(String ruleValue, boolean latch) {
		boolean wants = Boolean.parseBoolean(ruleValue);
		return " [spawn latch=" + latch + (latch == wants ? "" : ", but the rule says " + wants) + "]";
	}

	private static String spawnMonitorSuffix(ServerRuntime runtime, BoxInstance instance, String key, String value) {
		if (!SPAWN_MONITOR_RULE.equals(key)) {
			return "";
		}
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		// An unload removes the level from the table before it unregisters the view, so a box that is closing has a
		// readable rule and no latch left to read. Saying nothing beats claiming a number that no longer exists.
		return level == null ? "" : spawnLatchSuffix(value,
				((ServerChunkCacheAccessor) level.getChunkSource()).rogueEngine$spawnEnemies());
	}

	/**
	 * Names every place the same rule now reads differently, or nothing when the box agrees with itself.
	 *
	 * <p>The case this exists for is a vanilla {@code /gamerule} run while standing in a satellite: that view owns
	 * the same override file, so it records the change, while the body's live view was never told. Reporting the
	 * body's value alone would then print {@code (global)} for a rule the file has an override under, which is the
	 * kind of clean answer that sends the next operator to look somewhere else. Both halves are surfaced - what the
	 * stored file says and what each loaded member plays - because either can be the one that drifted.</p>
	 */
	static List<String> divergenceLines(String key, String bodyValue, Optional<String> stored,
			Map<String, String> members) {
		List<String> lines = new ArrayList<>();
		if (stored.isPresent() && !stored.get().equals(bodyValue)) {
			lines.add("Warning: the stored override for " + key + " is " + stored.orElseThrow()
					+ ", but the box body plays " + bodyValue);
		}
		members.forEach((dimension, value) -> {
			if (!value.equals(bodyValue)) {
				lines.add("Warning: " + dimension + " plays " + key + " = " + value
						+ " while the box body plays " + bodyValue);
			}
		});
		return List.copyOf(lines);
	}

	private static int setBoxRule(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		Identifier rule = IdentifierArgument.getId(context, "rule");
		String value = StringArgumentType.getString(context, "value");
		// Checked before any write, so a box that is not loaded refuses the same mistake a live one would.
		Optional<GameRule<?>> typed = PersistedBoxGameRules.findRule(rule.toString());
		if (typed.isEmpty()) {
			return fail(context, "Unknown rule " + rule);
		}
		if (typed.get().deserialize(value).result().isEmpty()) {
			return fail(context, value + " is not a valid value for " + rule);
		}
		PersistedBoxGameRules view = boxView(runtime, instance);
		// Every rule write is a read-modify-write of one file, and a box whose dimension is being torn down and
		// rebuilt by an in-flight operation would otherwise be written between the two halves of it. The gate is the
		// one the create, archive, restore, destroy and reset paths already hold, so this command queues behind them.
		Optional<String> refusal = runtime.mutate(() -> {
			if (view == null) {
				try {
					runtime.ruleStore().write(id,
							runtime.ruleStore().read(id).withDimensionRule(rule.toString(), value));
				} catch (IOException failure) {
					return Optional.of("Rule override could not be stored: " + failure.getMessage());
				}
				return Optional.empty();
			}
			Optional<String> rejected = view.setFromText(rule.toString(), value);
			if (rejected.isPresent()) {
				return rejected;
			}
			// The body owns the file, but an override is a decision about the whole box: a satellite still playing
			// the old rule would let a player dodge it by walking into a portal the box itself owns, so every other
			// loaded member replays the same value into its own live view, the way difficulty and attributes already
			// reach the family. One store and one frozen baseline behind them, so the replays cannot disagree.
			for (ServerLevel member : runtime.dimensions().loadedFamily(id)) {
				if (BoxRuleViews.viewFor(member.dimension()).orElse(null) instanceof PersistedBoxGameRules satellite
						&& satellite != view) {
					satellite.setFromText(rule.toString(), value);
				}
			}
			return Optional.empty();
		}, () -> Optional.of(mutationRefusal(runtime)));
		if (refusal.isPresent()) {
			return fail(context, refusal.get());
		}
		if (view == null) {
			context.getSource().sendSuccess(() -> Component.literal(
					"Box " + id + " " + rule + " = " + value + " recorded for the next load"), true);
			return 1;
		}
		// A write that fails is not turned into a command failure - the rule really did change, and saying otherwise
		// would be its own lie. What the operator has to know is that it will not survive the next load.
		Optional<String> unsaved = view.persistenceFailure(rule.toString());
		// Which layer the value landed on is read back instead of assumed. Writing the snapshot value is a
		// forget, not a change, and a report that still called it an override after deleting the entry would
		// leave the next operator hunting for an override that is not in the file. A write that could not be
		// stored keeps the override label, because the live value is one, and the suffix says it will not last.
		RuleSource source = unsaved.isPresent()
				? RuleSource.OVERRIDE
				: RuleSource.of(view.overriddenKeys().contains(rule.toString()),
						view.declaredKeys().contains(rule.toString()));
		String latch = spawnMonitorSuffix(runtime, instance, rule.toString(),
				view.valueOf(rule.toString()).orElse(value));
		context.getSource().sendSuccess(() -> Component.literal("Box " + id + " "
				+ ruleReportLine(rule.toString(), value, source) + latch
				+ unsaved.map(reason -> " (not saved: " + reason + ")").orElse("")), true);
		return 1;
	}

	private static int getBoxRule(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		PersistedBoxGameRules view = boxView(runtime, instance);
		if (view == null) {
			return fail(context, "Box dimension is not loaded");
		}
		Identifier rule = IdentifierArgument.getId(context, "rule");
		Optional<String> current = view.valueOf(rule.toString());
		if (current.isEmpty()) {
			return fail(context, "Unknown rule " + rule);
		}
		boolean overridden = view.overriddenKeys().contains(rule.toString());
		// The stored file and every loaded member are asked before anything is sent: the answer is one line, and a
		// box that disagrees with itself says so underneath rather than being quietly reported as consistent.
		// An override the body's own view also lists is not drift even when the two texts differ in formatting: the
		// file keeps what the operator typed, the view renders what the rule parsed. A key the file has and the live
		// view does not is the case where the two genuinely disagree, which is what a vanilla /gamerule run inside a
		// satellite leaves behind - that view owns the same file and never tells the body.
		Optional<String> stored = overridden ? Optional.empty()
				: Optional.ofNullable(runtime.ruleStore().read(id).dimensionRules().get(rule.toString()));
		Map<String, String> members = new LinkedHashMap<>();
		for (ServerLevel member : runtime.dimensions().loadedFamily(id)) {
			if (member.dimension().equals(instance.dimensionKey())) {
				continue;
			}
			if (BoxRuleViews.viewFor(member.dimension()).orElse(null) instanceof PersistedBoxGameRules satellite) {
				satellite.valueOf(rule.toString())
						.ifPresent(value -> members.put(member.dimension().identifier().toString(), value));
			}
		}
		String answer = ruleReportLine(rule.toString(), current.get(),
				RuleSource.of(overridden, view.declaredKeys().contains(rule.toString())))
				+ spawnMonitorSuffix(runtime, instance, rule.toString(), current.get());
		List<String> warnings = divergenceLines(rule.toString(), current.get(), stored, members);
		context.getSource().sendSuccess(() -> Component.literal(answer), false);
		warnings.forEach(line -> context.getSource().sendSystemMessage(Component.literal(line)));
		return 1;
	}

	private static int listBoxRules(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		return listBoxRules(context, false);
	}

	/**
	 * Prints what the box decided, not the sixty rules it inherited. The default listing is the pack layer plus
	 * whatever an operator moved; {@code list all <box>} adds the untouched server wide mirrors, which a pack author
	 * needs when they are checking what a box did <em>not</em> change and nothing else.
	 */
	private static int listBoxRules(CommandContext<CommandSourceStack> context, boolean everything)
			throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		PersistedBoxGameRules view = boxView(runtime, instance);
		if (view == null) {
			return fail(context, "Box dimension is not loaded");
		}
		return reportRules(view, everything, context.getSource());
	}

	private static int reportRules(PersistedBoxGameRules view, boolean everything, CommandSourceStack out) {
		Set<String> overridden = view.overriddenKeys();
		Set<String> declared = view.declaredKeys();
		Map<String, String> readable = view.readable();
		// Built before anything is sent because sendSuccess wants a captured value that never changes again, and
		// the counts are only known once the walk is over.
		List<String> lines = new ArrayList<>();
		int overrides = 0;
		for (Map.Entry<String, String> entry : readable.entrySet()) {
			RuleSource origin = RuleSource.of(overridden.contains(entry.getKey()), declared.contains(entry.getKey()));
			if (origin == RuleSource.GLOBAL && !everything) {
				continue;
			}
			if (origin == RuleSource.OVERRIDE) {
				overrides++;
			}
			lines.add(ruleReportLine(entry.getKey(), entry.getValue(), origin));
		}
		lines.forEach(line -> out.sendSuccess(() -> Component.literal(line), false));
		int shown = lines.size();
		int hidden = readable.size() - shown;
		int overrideCount = overrides;
		out.sendSuccess(() -> Component.literal(ruleListFooter(shown, overrideCount, hidden)), false);
		return shown;
	}

	private static int resetBoxRules(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		BoxProfile profile = level == null ? null : storedProfile(runtime, id, context.getSource().getServer());
		if (level != null && profile == null) {
			return fail(context, "Box definition is missing: " + id);
		}
		// The file and the loaded family move together, inside the gate {@code instance reset} holds. Writing an
		// emptied override file and then failing to replay it would leave a live box on values nothing still
		// declares, and a reset that started between the halves would rebuild the levels this loop is holding.
		Optional<String> refusal = runtime.mutate(() -> {
			try {
				// The switched off modifiers survive: an attribute decision is about the box, not part of the rule
				// drift this command forgets.
				runtime.ruleStore().write(id, new BoxRuleOverrides(Optional.empty(), Map.of(),
						runtime.ruleStore().read(id).entityAttributesDisabled()));
			} catch (IOException failure) {
				return Optional.of("Rule override could not be stored: " + failure.getMessage());
			}
			if (level != null) {
				// Every level the box owns replays the snapshot, or a member keeps the overrides this just forgot.
				for (ServerLevel member : runtime.dimensions().loadedFamily(id)) {
					runtime.dimensions().rules().restoreAfterReset(profile, id, member,
							context.getSource().getServer(), reloadableRegistries(context));
				}
			}
			return Optional.empty();
		}, () -> Optional.of(mutationRefusal(runtime)));
		if (refusal.isPresent()) {
			return fail(context, refusal.get());
		}
		context.getSource().sendSuccess(() -> Component.literal("Reset rule overrides of " + id), true);
		return 1;
	}

	private static int setBoxDifficulty(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		String name = StringArgumentType.getString(context, "name");
		Optional<Difficulty> parsed = RulePack.parseDifficulty(name);
		if (parsed.isEmpty()) {
			return fail(context, "Unknown difficulty: " + name);
		}
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		BoxProfile profile = level == null ? null : storedProfile(runtime, id, context.getSource().getServer());
		if (level != null && profile == null) {
			return fail(context, "Box definition is missing: " + id);
		}
		String stored = parsed.get().getSerializedName();
		// The file write and the live replay of the whole family share one gate span, and the gate is the same one
		// {@code instance reset} holds. Splitting them would let a reset tear the levels down between the write and
		// the loop, leaving the box playing a difficulty that the file, the plan table and the level data disagree on.
		int[] derived = new int[1];
		Optional<String> refusal = runtime.mutate(() -> {
			try {
				runtime.ruleStore().write(id, runtime.ruleStore().read(id).withDifficulty(Optional.of(stored)));
			} catch (IOException failure) {
				return Optional.of("Difficulty override could not be stored: " + failure.getMessage());
			}
			if (level == null) {
				return Optional.empty();
			}
			BoxRuleApplier rules = runtime.dimensions().rules();
			// The whole family: the override is a decision about the box, and a satellite still running the old
			// difficulty would let a player dodge it by walking into a portal the box itself owns. A member that shares
			// the world's level data cannot hold its own - vanilla's own nether works the same way - so the report
			// says how many of them are still following the world instead of implying they were switched too.
			for (ServerLevel member : runtime.dimensions().loadedFamily(id)) {
				ResourceKey<Level> key = member.dimension();
				rules.refresh(profile, id, key, reloadableRegistries(context));
				// The plan table and the level data have to move together, or the next entity spawns under a
				// difficulty that differs from the one the players standing in the box are already playing.
				Optional<BoxRuleApplier.Plan> plan = rules.activePlan(key);
				if (member.getLevelData() instanceof PrimaryLevelData levelData) {
					plan.ifPresent(present -> BoxRuleApplier.applyDifficulty(levelData, present));
				} else {
					derived[0]++;
				}
			}
			return Optional.empty();
		}, () -> Optional.of(mutationRefusal(runtime)));
		if (refusal.isPresent()) {
			return fail(context, refusal.get());
		}
		if (level == null) {
			context.getSource().sendSuccess(() -> Component.literal(
					"Box " + id + " difficulty=" + name + " recorded for the next load"), true);
			return 1;
		}
		int following = derived[0];
		context.getSource().sendSuccess(() -> Component.literal("Box " + id + " difficulty=" + stored
				+ (following > 0 ? " (" + following + " derived member" + (following == 1 ? "" : "s")
						+ " follow the world)" : "")), true);
		return 1;
	}

	/**
	 * Reports the body's live difficulty and which layer put it there. {@code global} is the honest answer for the
	 * box that pinned nothing: {@link BoxRuleApplier#followWorldDifficulty} brings it along with every
	 * {@code /difficulty} the server sees, so the value is the world's and not a frozen one.
	 */
	private static int getBoxDifficulty(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		if (level == null) {
			return fail(context, "Box dimension is not loaded");
		}
		boolean overridden = runtime.ruleStore().read(id).difficulty().isPresent();
		boolean packed = !overridden && runtime.dimensions().rules().activePlan(level.dimension())
				.map(plan -> plan.difficulty().isPresent()).orElse(false);
		RuleSource source = RuleSource.of(overridden, packed);
		String report = "difficulty=" + level.getDifficulty().getSerializedName() + " (" + source.label + ")";
		context.getSource().sendSuccess(() -> Component.literal(report), false);
		return 1;
	}

	/** The compatibility fact the two lists above cannot show on their own. */
	private static final String ENVIRONMENT_LAYER_NOTE = "Note: a box that declares environment attributes replaces this"
			+ " dimension's whole environment system. Vanilla's default layers are re-derived for the level and the pack's"
			+ " map is appended as a constant layer, so a layer another mod had added to this dimension does not survive it.";

	static String environmentHeader(UUID id, int declared, boolean loaded) {
		return "Box " + id + " declares " + declared + " environment attribute" + (declared == 1 ? "" : "s") + " ("
				+ (loaded ? "read from the loaded dimension" : "the box is not loaded, so nothing is in force yet") + ")";
	}

	static String environmentReportLine(String attribute, boolean positional, String declared, String inForce) {
		return "  " + attribute + " -> " + declared + (positional ? " [positional]" : "") + inForce;
	}

	/**
	 * Reads back the one rule layer vanilla gives no surface for: a pack's environment attributes. This command never
	 * writes. The override file has no environment section, so a runtime editor would be a switch that falls off at
	 * the next load, which is worse than no switch.
	 *
	 * <p>Two halves are printed because they answer different questions - what the box <em>declared</em>, read off
	 * the plan it plays by, and what the level now <em>answers</em> for a position-free read, which only exists
	 * while the dimension is loaded. Registry order is not an order, so the attributes are listed by name; an
	 * operator comparing two boxes has to be able to read the two reports side by side.</p>
	 */
	private static int getBoxEnvironment(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		BoxRuleApplier rules = runtime.dimensions().rules();
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		Optional<BoxRuleApplier.Plan> published = rules.activePlan(instance.dimensionKey());
		BoxRuleApplier.Plan plan;
		if (published.isPresent()) {
			plan = published.orElseThrow();
		} else {
			BoxProfile profile = storedProfile(runtime, id, context.getSource().getServer());
			if (profile == null) {
				return fail(context, "Box definition is missing: " + id);
			}
			plan = rules.planFor(profile, id, reloadableRegistries(context));
		}
		if (plan.environment().isEmpty()) {
			CommandSourceStack empty = context.getSource();
			empty.sendSuccess(() -> Component.literal(environmentHeader(id, 0, level != null)
					+ "; the level plays vanilla's own layers"), false);
			return 1;
		}
		EnvironmentAttributeMap map = plan.environment().orElseThrow();
		List<String> lines = new ArrayList<>();
		for (EnvironmentAttribute<?> attribute : map.keySet().stream()
				.sorted(Comparator.comparing(Object::toString)).toList()) {
			String inForce = level == null ? ""
					: " in force: " + (attribute.isPositional()
							? level.environmentAttributes().getValue(attribute, BlockPos.ZERO)
							: level.environmentAttributes().getDimensionValue(attribute));
			lines.add(environmentReportLine(attribute.toString(), attribute.isPositional(),
					String.valueOf(map.get(attribute)), inForce));
		}
		CommandSourceStack out = context.getSource();
		int declared = lines.size();
		boolean loaded = level != null;
		out.sendSuccess(() -> Component.literal(environmentHeader(id, declared, loaded)), false);
		lines.forEach(line -> out.sendSuccess(() -> Component.literal(line), false));
		out.sendSystemMessage(Component.literal(ENVIRONMENT_LAYER_NOTE));
		return declared;
	}

	private static int setBoxAttribute(CommandContext<CommandSourceStack> context, boolean disabled)
			throws CommandSyntaxException {
		UUID id = requireBoxId(context);
		ServerRuntime runtime = runtime(context);
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null) {
			return fail(context, "Unknown box: " + id);
		}
		Identifier modifier = IdentifierArgument.getId(context, "modifier");
		MinecraftServer server = context.getSource().getServer();
		// The declared set is composed the way a load composes it, so an unloaded box is checked against the rules
		// it would replay rather than waved through. Without a definition there is no set at all, and storing a
		// switch nothing can ever apply is the mistake this check exists to catch.
		BoxProfile profile = storedProfile(runtime, id, server);
		if (profile == null) {
			return fail(context, "Box definition is missing: " + id);
		}
		HolderLookup.Provider registries = reloadableRegistries(context);
		BoxRuleApplier rules = runtime.dimensions().rules();
		Set<Identifier> switchable = switchableModifierIds(rules.planFor(profile, id, registries).declaredModifierIds(),
				runtime.ruleStore().read(id).entityAttributesDisabled(), disabled);
		if (!switchable.contains(modifier)) {
			return fail(context, undeclaredModifierMessage(id, modifier, switchable));
		}
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		Optional<String> refusal = runtime.mutate(() -> {
			try {
				runtime.ruleStore().write(id,
						runtime.ruleStore().read(id).withAttributeDisabled(modifier, disabled));
			} catch (IOException failure) {
				return Optional.of("Attribute switch could not be stored: " + failure.getMessage());
			}
			if (level != null) {
				// The switch is about the box, so every level the box owns re-reads it - and the mobs already inside
				// get the entry taken off or put back in the same breath, or the file says one thing and the level
				// keeps playing the other until each of them leaves and returns.
				for (ServerLevel member : runtime.dimensions().loadedFamily(id)) {
					rules.refresh(profile, id, member.dimension(), registries);
					EntityRuleService.resyncModifier(member, rules, modifier);
				}
			}
			return Optional.empty();
		}, () -> Optional.of(mutationRefusal(runtime)));
		if (refusal.isPresent()) {
			return fail(context, refusal.get());
		}
		context.getSource().sendSuccess(() -> Component.literal("Attribute " + modifier + " "
				+ (disabled ? "disabled" : "enabled") + " for box " + id + (level == null ? " from the next load"
						: ", " + (disabled ? "removed from" : "restored on")
								+ " the matching entities already inside it")),
				true);
		return 1;
	}

	/**
	 * Which ids the switch may name: what the box's packs declare, plus - on the way back - what a previous switch
	 * already recorded. A pack that was upgraded or withdrawn leaves a disabled id nobody declares any more, and an
	 * operator has to be able to clear that switch; an id neither declared nor recorded is a typo, and taking it
	 * would store a decision no plan can honour.
	 */
	static Set<Identifier> switchableModifierIds(Set<Identifier> declared, Set<Identifier> recorded, boolean disabling) {
		if (disabling) {
			return Set.copyOf(declared);
		}
		Set<Identifier> both = new LinkedHashSet<>(declared);
		both.addAll(recorded);
		return Set.copyOf(both);
	}

	/** The refusal, with the ids this box does name so the operator can pick one without another lookup. */
	static String undeclaredModifierMessage(UUID id, Identifier modifier, Set<Identifier> switchable) {
		List<String> names = switchable.stream().map(Identifier::toString).sorted().toList();
		if (names.isEmpty()) {
			return "Box " + id + " declares no entity attribute modifiers, so " + modifier + " cannot be switched here";
		}
		String shown = String.join(", ", names.subList(0, Math.min(names.size(), DECLARED_IDS_LISTED)));
		return "Box " + id + " does not declare the modifier " + modifier + ". Switchable: " + shown
				+ (names.size() > DECLARED_IDS_LISTED
						? " (and " + (names.size() - DECLARED_IDS_LISTED) + " more)"
						: "");
	}

	/**
	 * Why {@link ServerRuntime#mutate} refused. The gate collapses three causes into one callback, and an operator
	 * who is locked out by a reload needs to be told which one, because only two of them clear on their own.
	 */
	static String mutationRefusal(ServerRuntime runtime) {
		return mutationRefusal(runtime.isReloading(), runtime.isStopping());
	}

	static String mutationRefusal(boolean reloading, boolean stopping) {
		return reloading ? "A data pack reload is in progress"
				: stopping ? "The server is stopping"
				: "Another box operation is in progress";
	}

	/**
	 * The view a live box reads, or null while its dimension is not loaded. The body stands for the box: the writes
	 * that could change it refresh every level of the family, so a member that disagreed is itself the fault this
	 * report would be masking.
	 */
	private static PersistedBoxGameRules boxView(ServerRuntime runtime, BoxInstance instance) {
		return BoxRuleViews.viewFor(instance.dimensionKey()).orElse(null) instanceof PersistedBoxGameRules view
				? view
				: null;
	}

	/** The profile as the box was created with it, or null when the journal entry is gone or can no longer be read. */
	private static BoxProfile storedProfile(ServerRuntime runtime, UUID id, MinecraftServer server) {
		return runtime.journal().definition(id)
				.map(definition -> definition.tryProfile(server.registryAccess()).orElse(null))
				.orElse(null);
	}

	/** The suffix that tells an operator why a box has no dimension right now, or nothing while it is healthy. */
	private static String unavailableSuffix(UUID id) {
		return BoxAvailability.info(id).map(skip -> " unavailable: " + skip.reason()).orElse("");
	}

	/**
	 * PLACEHOLDER for an unfinished, non-isolation feature. {@code setBoxRule} already calls this to append a warning
	 * when a rule only takes effect after a later spawn-monitor pass, but no such subsystem exists in the tree yet and
	 * the method itself was never defined, which broke compilation. Returning an empty suffix is the neutral reading of
	 * the call site (no latch warning) and lets the real implementation drop in without touching {@code setBoxRule}.
	 */
	private static String spawnMonitorSuffix(ServerRuntime runtime, BoxInstance instance, Identifier rule,
			PersistedBoxGameRules view) {
		return "";
	}

	private static String unavailableMessage(BoxInstance instance, UUID id) {
		return "Box " + instance.name() + " is unavailable: profile data is missing ("
				+ BoxAvailability.info(id).map(BoxRestoreOutcome.Skipped::reason).orElse("unknown") + ")";
	}

	/** Rule packs are data-pack supplied, so the reloadable lookup is the only one that can find them. */
	private static HolderLookup.Provider reloadableRegistries(CommandContext<CommandSourceStack> context) {
		return context.getSource().getServer().reloadableRegistries().lookup();
	}

	private static CompletableFuture<Suggestions> suggestRules(CommandContext<CommandSourceStack> context,
			SuggestionsBuilder builder) {
		BuiltInRegistries.GAME_RULE.keySet().forEach(id -> builder.suggest(id.toString()));
		return builder.buildFuture();
	}

	/**
	 * Box references are greedy so a name with spaces or non-ASCII characters can be typed without quotes.
	 * The one exception is {@code admin destroy confirm <box> <token>}: a greedy argument would swallow the
	 * token, so that site keeps {@code string()} and relies on quoted suggestions.
	 */
	static StringArgumentType boxArgumentType(boolean followedByMoreArguments) {
		return followedByMoreArguments ? StringArgumentType.string() : StringArgumentType.greedyString();
	}

	/** One line describing creations held for this compile, used by {@code map prebuilt status}. */
	static String queuedCreationsText(int count, long secondsRemaining) {
		return "Queued box creations waiting on this compile: " + count + " (earliest deadline in "
				+ secondsRemaining + "s)";
	}

	static UUID requireBoxId(BoxManager boxes, String reference) {
		BoxManager.ResolveResult result = boxes.resolve(reference);
		if (result instanceof BoxManager.Resolved resolved) {
			return resolved.instance().id();
		}
		String message = result instanceof BoxManager.Ambiguous ambiguous
				? "Ambiguous box name '" + ambiguous.name() + "': "
						+ ambiguous.candidates().stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(", "))
				: "Unknown box: " + reference;
		throw new IllegalArgumentException(message);
	}

	private static UUID requireBoxId(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		String reference = StringArgumentType.getString(context, "box");
		try {
			return requireBoxId(runtime(context).boxes(), reference);
		} catch (IllegalArgumentException exception) {
			Component message = Component.literal(exception.getMessage());
			throw new CommandSyntaxException(new SimpleCommandExceptionType(message), message);
		}
	}

	private static CompletableFuture<Suggestions> suggestBoxes(CommandContext<CommandSourceStack> context,
			SuggestionsBuilder builder) {
		addBoxSuggestions(context, builder);
		return builder.buildFuture();
	}

	private static void addBoxSuggestions(CommandContext<CommandSourceStack> context, SuggestionsBuilder builder) {
		try {
			for (BoxInstance instance : runtime(context).boxes().all()) {
				builder.suggest(instance.id().toString());
				if (instance.state() != BoxState.DESTROYED) {
					builder.suggest(StringArgumentType.escapeIfRequired(instance.name()));
				}
			}
		} catch (IllegalStateException runtimeMissing) {
			// The command tree is registered before the server runtime exists, so an early completion
			// request must answer with no suggestions instead of failing the whole parse.
			RogueEngine.LOGGER.debug("Box suggestions unavailable", runtimeMissing);
		}
	}

	private static ServerRuntime runtime(CommandContext<CommandSourceStack> context) {
		return ServerLifecycleHooks.current(context.getSource().getServer());
	}

	/**
	 * The configured level for a role, checked against the source. Kept as a pure three argument gate so
	 * the decision table is testable without a running server: the command tree registers long before
	 * any runtime exists, so this path must never reach for one.
	 */
	static boolean gate(CommandPermissions permissions, PermissionSet source, CommandPermissions.Role role) {
		return permissions.allows(source, role);
	}

	private static boolean allowed(CommandSourceStack source, CommandPermissions.Role role) {
		return gate(CommandPermissionsStore.instance().current(), source.permissions(), role);
	}

	private static boolean nonAdmin(CommandSourceStack source) {
		return allowed(source, CommandPermissions.Role.NON_ADMIN);
	}

	private static boolean admin(CommandSourceStack source) {
		return allowed(source, CommandPermissions.Role.ADMIN);
	}

	/**
	 * The one line an operator reads to confirm what is actually in force, including where it came from.
	 * Public so the configuration screen can print the very same words instead of a second formatter that
	 * would drift from this one.
	 */
	public static String permissionsReport(CommandPermissionsStore store) {
		CommandPermissions permissions = store.current();
		return "Command permissions: non_admin=" + permissions.nonAdminLevel().getSerializedName()
				+ " admin=" + permissions.adminLevel().getSerializedName()
				+ " from " + store.origin() + " (" + store.outcome().name().toLowerCase(Locale.ROOT) + ")";
	}

	private static int reloadPermissions(CommandContext<CommandSourceStack> context) {
		CommandPermissionsStore store = CommandPermissionsStore.instance();
		store.reload();
		context.getSource().sendSuccess(() -> Component.literal(permissionsReport(store)), false);
		return 1;
	}

	/**
	 * Picks the developer switch back up without a restart, and answers with what is now live - the switch is
	 * useless for following a stall that is already happening if the only way to turn it on is to boot again.
	 */
	private static int reloadDiagnostics(CommandContext<CommandSourceStack> context) {
		Diagnostics diagnostics = Diagnostics.instance();
		diagnostics.reload();
		context.getSource().sendSuccess(() -> Component.literal(diagnostics.report()), false);
		return 1;
	}

	/**
	 * The destroy token binds to whatever prepared it, compared by reference. A source without a player -
	 * console, RCON, command block, function - binds to the server instance instead: stable for the whole
	 * run, and never equal to a player object, so a player cannot confirm what a console prepared.
	 */
	static Object destroyOwner(ServerPlayer player, Object nonPlayerFallback) {
		return player != null ? player : nonPlayerFallback;
	}

	/** A Windows drive path or a POSIX absolute path with at least one directory above the leaf. */
	private static final Pattern SERVER_PATH = Pattern.compile("[A-Za-z]:[\\\\/][^\\s\"',;)]*|/[\\w.+-]+(?:/[\\w.+-]+)+");

	private static int fail(CommandContext<CommandSourceStack> context, String message) {
		String shown = hideServerPaths(message);
		if (!shown.equals(message)) {
			// The operator still needs the real location, it just has not earned a place in the echo.
			RogueEngine.LOGGER.warn("Command failure with a server path redacted for the caller: {}", message);
		}
		context.getSource().sendFailure(Component.literal(shown));
		return 0;
	}

	/**
	 * Failure text built from {@link java.nio.file.Path} leaks the host layout to anyone who can run a command, and
	 * a caller who cannot read that disk gets nothing useful out of it either. The echo keeps the file name and the
	 * log keeps the whole line.
	 */
	static String hideServerPaths(String message) {
		Matcher matcher = SERVER_PATH.matcher(message);
		if (!matcher.find()) {
			return message;
		}
		StringBuilder kept = new StringBuilder();
		do {
			String path = matcher.group();
			int cut = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
			matcher.appendReplacement(kept, Matcher.quoteReplacement(cut < 0 || cut + 1 >= path.length()
					? "a server location" : path.substring(cut + 1)));
		} while (matcher.find());
		return matcher.appendTail(kept).toString();
	}
}
