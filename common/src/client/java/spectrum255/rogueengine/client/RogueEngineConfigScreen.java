package spectrum255.rogueengine.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

import com.google.gson.JsonParser;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.CommonLayouts;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.client.screen.AbstractConfigScreen;
import spectrum255.rogueengine.client.screen.MapPreviewScreen;
import spectrum255.rogueengine.client.screen.tree.ConfigTreeRenderer;
import spectrum255.rogueengine.command.CommandPermissionsStore;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.BoxProfileCodec;
import spectrum255.rogueengine.profile.WorldGenTemplate;
import spectrum255.rogueengine.profile.WorldGenTemplateCodec;
import spectrum255.rogueengine.tool.ConfigDraft;
import spectrum255.rogueengine.tool.DatapackAuthoringService;
import spectrum255.rogueengine.tool.config.ConfigPath;
import spectrum255.rogueengine.tool.config.DraftEdits;
import spectrum255.rogueengine.tool.config.FieldText;
import spectrum255.rogueengine.tool.config.LayoutAudit;
import spectrum255.rogueengine.tool.config.PermissionsModel;

/**
 * The one configuration screen. Everything the model has a field for is drawn by
 * {@link ConfigTreeRenderer} from the descriptor, so this class holds only what the descriptor cannot name:
 * the scroll viewport, the library and transfer actions, and where focus goes when a leaf refuses its text.
 *
 * <p>It overrides {@link #repositionElements()} rather than {@code rebuildWidgets()} on purpose. Vanilla
 * {@code Screen.resize()} reaches the same place either way, and rebuilding would throw away every
 * {@link EditBox} caret and unapplied keystroke on a window drag (spec §3.3).
 */
public final class RogueEngineConfigScreen extends AbstractConfigScreen {
	private static final List<String> BUILT_INS = List.of(
			"noise_chaos", "full_chaos", "preset_chaos", "bounded_noise",
			"central_island", "central_island_layers");
	private static final int HEADER_HEIGHT = 33;
	/** Tall enough for the status line above a row of buttons, which {@code FrameLayout} stacks in one rect. */
	private static final int FOOTER_HEIGHT = 33;
	private static final int SECTION_SPACING = 12;
	private static final int ROW_SPACING = 4;
	private static final int CONTROL_HEIGHT = 20;
	private static final int CHOICE_WIDTH = 200;
	private static final int ACTION_WIDTH = 120;
	private static final String DEFAULT_ZIP = "rogue-engine-export.zip";

	private HeaderAndFooterLayout frame;
	private LinearLayout librarySection;
	private LinearLayout transferSection;
	private LinearLayout permissionsSection;
	private ScrollableLayout scrollArea;
	private ConfigTreeRenderer renderer;
	private PermissionsPanel permissionsPanel;
	private EditBox zipPath;
	private MultiLineTextWidget dedicatedHint;
	private boolean tooSmallShown;

	public RogueEngineConfigScreen(Screen parent, DraftState state) {
		super(Component.translatable("rogueengine.config.title"), parent, state);
	}

	@Override
	protected void init() {
		this.frame = new HeaderAndFooterLayout(this, HEADER_HEIGHT, FOOTER_HEIGHT);
		LinearLayout content = LinearLayout.vertical().spacing(SECTION_SPACING);
		this.librarySection = content.addChild(LinearLayout.vertical().spacing(ROW_SPACING));
		LinearLayout tree = content.addChild(LinearLayout.vertical().spacing(ROW_SPACING));
		this.transferSection = content.addChild(LinearLayout.vertical().spacing(ROW_SPACING));
		this.permissionsSection = content.addChild(LinearLayout.vertical().spacing(ROW_SPACING));
		this.scrollArea = this.frame.addToContents(
				new ScrollableLayout(this.minecraft, content, this.frame.getContentHeight()));
		this.renderer = new ConfigTreeRenderer(this.state, this::refreshStatus);
		if (!this.renderer.tryBuild(tree, this.state.draft())) {
			// The stored draft is undrawable, and it would be just as undrawable on every later open. Start from
			// the built-in draft instead so the operator has a working tree to load a preset into; nothing was
			// written to the pack, and the log carries the schema failure.
			this.state.draft(ConfigDraft.defaultDraft());
			this.renderer.tryBuild(tree, this.state.draft());
			setStatusMessage(Component.translatable("rogueengine.config.error.tree_reset"));
		}
		bindHeaderAndFooter(this.frame);
		addLibrarySection();
		addTransferSection();
		this.permissionsPanel = new PermissionsPanel(this.font);
		addPermissionsSection();
		addFooterActions();
		this.frame.visitWidgets(widget -> {
			widget.setTabOrderGroup(1);
			this.addRenderableWidget(widget);
		});
		// After registration: the renderer finds the scroll container among the screen's children.
		this.renderer.attach(this, this.frame, this.scrollArea);
		repositionElements();
	}

	@Override
	protected void repositionElements() {
		if (this.renderer == null) {
			return;
		}
		resizeSections();
		this.renderer.reposition();
		refreshStatus();
	}

	/**
	 * The two host controls long enough to need the viewport's width. The rest are fixed on purpose: a button
	 * that grows with the window only moves the text the operator is looking for.
	 */
	private void resizeSections() {
		int width = this.renderer.contentWidth();
		if (this.zipPath != null) {
			this.zipPath.setWidth(width);
		}
		if (this.dedicatedHint != null) {
			this.dedicatedHint.setMaxWidth(width);
		}
		if (this.permissionsPanel != null) {
			this.permissionsPanel.resize(width);
		}
	}

	// ---- sections the descriptor cannot name (spec §5.1) ----

	private void addLibrarySection() {
		this.librarySection.addChild(sectionTitle("rogueengine.config.library"));
		addChoiceRow(this.librarySection, Component.translatable("rogueengine.config.built_in"), BUILT_INS,
				name -> Component.translatable("rogueengine.config.load_" + name),
				Component.translatable("rogueengine.config.load_built_in"), this::loadBuiltIn, true);
		List<String> locals = localTemplateNames();
		addChoiceRow(this.librarySection, Component.translatable("rogueengine.config.local_template"), locals,
				Component::literal, Component.translatable("rogueengine.config.load_local"), this::loadLocal,
				!locals.isEmpty());
		this.librarySection.addChild(Button
				.builder(Component.translatable("rogueengine.config.refresh"), button -> {
						refreshLibrary();
						setStatus("rogueengine.config.refreshed");
					})
				.width(ACTION_WIDTH).build());
	}

	/** A selector with its name above it and its action beside it, so the row reads as one decision. */
	private void addChoiceRow(LinearLayout target, Component label, List<String> values,
			Function<String, Component> valueLabel, Component actionLabel, Consumer<String> action,
			boolean enabled) {
		// CycleButton throws on an empty value list, so an empty library gets one blank choice and no action.
		List<String> choices = values.isEmpty() ? List.of("") : values;
		CycleButton<String> choice = CycleButton.builder(valueLabel, choices.get(0))
				.withValues(choices)
				.displayOnlyValue()
				.create(0, 0, CHOICE_WIDTH, CONTROL_HEIGHT, label, (source, value) -> {
				});
		choice.active = enabled;
		LinearLayout row = target.addChild(LinearLayout.horizontal().spacing(ROW_SPACING));
		row.addChild(CommonLayouts.labeledElement(this.font, choice, label));
		row.addChild(Button.builder(actionLabel, button -> action.accept(choice.getValue())).width(ACTION_WIDTH)
				.build(), settings -> settings.alignVerticallyBottom());
	}

	private void addTransferSection() {
		this.transferSection.addChild(sectionTitle("rogueengine.config.transfer"));
		this.zipPath = new EditBox(this.font, 0, 0, this.renderer.contentWidth(), CONTROL_HEIGHT,
				Component.translatable("rogueengine.config.zip_path"));
		this.zipPath.setValue(DEFAULT_ZIP);
		this.zipPath.setMaxLength(512);
		this.transferSection.addChild(CommonLayouts.labeledElement(this.font, this.zipPath,
				Component.translatable("rogueengine.config.zip_path")));
		LinearLayout row = this.transferSection.addChild(LinearLayout.horizontal().spacing(ROW_SPACING));
		row.addChild(Button.builder(Component.translatable("rogueengine.config.import_zip"),
				button -> importZip()).width(ACTION_WIDTH).build());
		row.addChild(Button.builder(Component.translatable("rogueengine.config.export_zip"),
				button -> exportZip()).width(ACTION_WIDTH).build());
		// The hint is security semantics rather than layout residue: a dedicated server never reads these files.
		this.dedicatedHint = new MultiLineTextWidget(Component.translatable("rogueengine.config.dedicated_hint"),
				this.font);
		this.transferSection.addChild(this.dedicatedHint);
	}

	private StringWidget sectionTitle(String key) {
		return new StringWidget(Component.translatable(key), this.font);
	}

	/**
	 * The permissions paragraph (spec §8). It is not a descriptor node: the file it writes is the server's
	 * local one, not a datapack field, so nothing here goes through {@code applyAll} or {@code DraftEdits}.
	 * Only a single player client may write it; every other shape is three sentences and no control.
	 */
	private void addPermissionsSection() {
		this.permissionsSection.removeChildren();
		CommandPermissionsStore store = CommandPermissionsStore.instance();
		PermissionsModel model = PermissionsModel.forRequest(store.current(), store.current(), store.outcome(),
				this.minecraft.hasSingleplayerServer(), store.file());
		this.permissionsPanel.build(this.permissionsSection, model, this::setStatusMessage, edited -> {
			// Rebuilt from the store, never from the selection: a refused write has to leave the page showing
			// what the disk holds.
			addPermissionsSection();
			repositionElements();
		});
	}

	private void addFooterActions() {
		LinearLayout footer = this.frame.addToFooter(LinearLayout.horizontal().spacing(ROW_SPACING),
				settings -> settings.alignVerticallyBottom());
		footer.addChild(Button.builder(Component.translatable("rogueengine.config.save"), button -> save())
				.width(ACTION_WIDTH).build());
		footer.addChild(Button.builder(Component.translatable("rogueengine.config.preview"), button -> preview())
				.width(ACTION_WIDTH).build());
		footer.addChild(Button.builder(Component.translatable("gui.done"), button -> onClose())
				.width(ACTION_WIDTH).build());
	}

	// ---- library actions ----

	private List<String> localTemplateNames() {
		return this.state.service().templates().keySet().stream().sorted().map(Identifier::toString).toList();
	}

	/** Rebuild only the library paragraph: a new datapack changes the choices, nothing else on screen. */
	private void refreshLibrary() {
		this.librarySection.removeChildren();
		addLibrarySection();
		repositionElements();
	}

	private void loadBuiltIn(String name) {
		try {
			WorldGenTemplate template = read("/data/rogueengine/rogueengine/worldgen_template/" + name + ".json",
					WorldGenTemplateCodec.CODEC);
			BoxProfile profile = read("/data/rogueengine/rogueengine/profile/" + name + ".json",
					BoxProfileCodec.CODEC);
			ConfigDraft current = this.state.draft();
			// A built-in supplies world generation, not the operator's names, so the identifiers stay put and
			// only the generator link inside the loaded profile is moved back onto them.
			applyDraft(DraftEdits.withTemplateId(new ConfigDraft(current.packName(), current.namespace(),
					current.templateId(), current.profileId(), template, profile), current.templateId()),
					"rogueengine.config.loaded", name);
		} catch (IOException | RuntimeException exception) {
			reportError(exception);
		}
	}

	private void loadLocal(String id) {
		try {
			Identifier templateId = Identifier.parse(id);
			WorldGenTemplate template = this.state.service().templates().get(templateId);
			if (template == null) {
				throw new IllegalArgumentException("Unknown local template: " + templateId);
			}
			Map<Identifier, BoxProfile> profiles = this.state.service().profiles();
			Identifier profileId = DatapackAuthoringService.profileIdFor(profiles, templateId).orElse(templateId);
			BoxProfile profile = profiles.getOrDefault(profileId, ConfigDraft.defaultDraft().profile());
			applyDraft(DraftEdits.withTemplateId(new ConfigDraft(this.state.draft().packName(),
					templateId.getNamespace(), templateId, profileId, template, profile), templateId),
					"rogueengine.config.loaded", templateId.toString());
		} catch (RuntimeException exception) {
			reportError(exception);
		}
	}

	/**
	 * The single way a new draft reaches the screen. Spec §9.4 lists the reload paths one by one because every
	 * one of them used to hand copy the values back into four separate fields, where forgetting a line was a
	 * silent bug; there is now nothing to remember.
	 */
	private void applyDraft(ConfigDraft draft, String statusKey, Object argument) {
		if (!this.renderer.rebuildFromDraft(draft)) {
			// A draft the tree cannot draw never reaches the state, or the next open crashes the same way. The
			// rejected load cleared the layout, so the draft that was on screen is drawn again.
			this.renderer.rebuildFromDraft(this.state.draft());
			setStatusMessage(Component.translatable("rogueengine.config.error.tree_unreadable"));
			return;
		}
		this.state.draft(draft);
		setStatus(statusKey, argument);
	}

	// ---- transfer actions ----

	private void importZip() {
		if (commitTree().isPresent()) {
			return;
		}
		try {
			String packName = this.state.draft().packName();
			this.state.service().importZip(resolvePath(), packName);
			refreshLibrary();
			setStatus("rogueengine.config.imported", packName);
		} catch (IOException | RuntimeException exception) {
			reportError(exception);
		}
	}

	private void exportZip() {
		if (commitTree().isPresent()) {
			return;
		}
		try {
			Path target = this.state.service().exportZip(this.state.draft().packName(), resolvePath());
			setStatus("rogueengine.config.exported", target.toString());
		} catch (IOException | RuntimeException exception) {
			reportError(exception);
		}
	}

	private Path resolvePath() {
		Path path = Path.of(this.zipPath.getValue().trim());
		return path.isAbsolute() ? path : this.minecraft.gameDirectory.toPath().resolve(path);
	}

	// ---- commit, save, report ----

	private void preview() {
		if (commitTree().isEmpty()) {
			this.minecraft.setScreenAndShow(new MapPreviewScreen(this, this.state));
		}
	}

	private void save() {
		if (commitTree().isPresent()) {
			return;
		}
		ConfigDraft draft = this.state.draft();
		DataResult<ConfigDraft> validated = draft.validate();
		if (validated.isError()) {
			// A draft level complaint names no single leaf, so it can only be said; the tree stays where it is.
			setStatusMessage(Component.translatable("rogueengine.config.error.invalid_draft",
					validated.error().map(DataResult.Error::message).orElse("")));
			return;
		}
		try {
			this.state.service().save(draft);
			refreshLibrary();
			setStatus("rogueengine.config.saved", draft.packName());
		} catch (IOException | RuntimeException exception) {
			reportError(exception);
		}
	}

	/** Write every drawn leaf into the draft, and on the first refusal make that leaf visible and focused. */
	private Optional<ConfigTreeRenderer.Failure> commitTree() {
		Optional<ConfigTreeRenderer.Failure> rejected = this.renderer.applyAll(this.state.draft());
		rejected.ifPresent(this::reportFailure);
		return rejected;
	}

	private void reportFailure(ConfigTreeRenderer.Failure failure) {
		// Reopen the folded ancestors first, but rebuild only when something was actually hidden: the rebuild
		// reads its text back from the draft, so an unnecessary one would wipe the very keystrokes to fix.
		List<ConfigPath> ancestors = failure.path().ancestors();
		boolean wasHidden = !Collections.disjoint(this.state.collapsedPaths(), ancestors);
		this.state.collapsedPaths().removeAll(ancestors);
		if (wasHidden) {
			this.renderer.rebuildFromDraft(this.state.draft());
		}
		AbstractWidget target = this.renderer.focusTarget(failure.path());
		if (target != null) {
			setInitialFocus(target);
		}
		setStatusMessage(failure.message());
	}

	private void reportError(Exception exception) {
		setStatusMessage(Component.translatable("rogueengine.config.error.failed", FieldText.describe(exception)));
	}

	private void refreshStatus() {
		if (this.frame == null) {
			return;
		}
		boolean tooSmall = LayoutAudit.tooSmall(this.frame.getContentHeight());
		if (tooSmall == this.tooSmallShown) {
			return;
		}
		this.tooSmallShown = tooSmall;
		// Only the transition speaks, so an error line from an earlier attempt survives an unrelated toggle.
		setStatusMessage(tooSmall ? Component.translatable("rogueengine.config.too_small") : Component.empty());
	}

	// ---- audit seams (verification/screen-audit.ps1) ----

	/** The height the frame can give its content, which is what {@code LayoutAudit} judges the screen against. */
	public int contentHeight() {
		return this.frame == null ? 0 : this.frame.getContentHeight();
	}

	/** The width one row may use, which is what the audit measures drawn text against. */
	public int contentWidth() {
		return this.renderer == null ? 0 : this.renderer.contentWidth();
	}

	/** The permissions paragraph's own widgets, so the audit can count the controls that paragraph offers. */
	public List<AbstractWidget> permissionsWidgets() {
		List<AbstractWidget> out = new ArrayList<>();
		if (this.permissionsSection != null) {
			this.permissionsSection.visitWidgets(out::add);
		}
		return out;
	}

	private static <T> T read(String path, com.mojang.serialization.Codec<T> codec) throws IOException {
		try (InputStream input = RogueEngineConfigScreen.class.getResourceAsStream(path)) {
			if (input == null) {
				throw new IOException("Missing built-in resource: " + path);
			}
			return codec.parse(JsonOps.INSTANCE, JsonParser.parseReader(
					new InputStreamReader(input, StandardCharsets.UTF_8))).getOrThrow();
		}
	}
}
