package spectrum255.rogueengine.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionLevel;

import spectrum255.rogueengine.command.CommandPermissions;
import spectrum255.rogueengine.command.CommandPermissionsStore;
import spectrum255.rogueengine.command.RogueEngineCommands;
import spectrum255.rogueengine.tool.config.PermissionsModel;

/**
 * The permissions paragraph. Two branches that share no code path on purpose: a page that may write the file
 * gets two level menus and a button, and a page that may not gets sentences and nothing to press. The model
 * decides which one this is, so the read only shape cannot grow a disabled control holding a guess.
 *
 * <p>The paragraph is built once and updated in place. Cycling a level must not rebuild it: a rebuilt button
 * is a new widget, and the operator would lose the control they are clicking through.</p>
 */
public final class PermissionsPanel {
	private static final int CHOICE_WIDTH = 200;
	private static final int CONTROL_HEIGHT = 20;
	private static final int ACTION_WIDTH = 120;
	private static final String TITLE_KEY = "rogueengine.config.permissions.title";
	private static final String PATH_KEY = "rogueengine.config.permissions.path";
	private static final String HOW_TO_APPLY_KEY = "rogueengine.config.permissions.how_to_apply";
	private static final String NON_ADMIN_KEY = "rogueengine.config.permissions.non_admin";
	private static final String ADMIN_KEY = "rogueengine.config.permissions.admin";
	private static final String LEVEL_KEY = "rogueengine.config.permissions.level";
	private static final String DOWNGRADE_KEY = "rogueengine.config.permissions.downgrade_warning";
	private static final String APPLY_KEY = "rogueengine.config.permissions.apply";
	private static final String SAVED_KEY = "rogueengine.config.permissions.saved";

	private final Font font;
	private final List<MultiLineTextWidget> wrapped = new ArrayList<>();
	private PermissionsModel model;
	private CycleButton<PermissionLevel> nonAdminButton;
	private CycleButton<PermissionLevel> adminButton;
	private StringWidget warning;
	private Button apply;

	public PermissionsPanel(Font font) {
		this.font = font;
	}

	/**
	 * @param onApplied run after the file was written, so the host can rebuild the paragraph from what the
	 *                  store now holds instead of from what the operator hoped it would hold
	 */
	public void build(LinearLayout target, PermissionsModel model, Consumer<Component> status,
			Consumer<CommandPermissions> onApplied) {
		this.wrapped.clear();
		this.model = model;
		this.nonAdminButton = null;
		this.adminButton = null;
		this.warning = null;
		this.apply = null;

		target.addChild(new StringWidget(Component.translatable(TITLE_KEY), this.font));
		if (!model.pathText().isBlank()) {
			target.addChild(wrap(Component.translatable(PATH_KEY, model.pathText())));
		}
		if (model.reasonKey() != null) {
			target.addChild(wrap(Component.translatable(model.reasonKey(), model.reasonArguments().toArray())));
		}
		if (!model.writable()) {
			// Nothing to press and nothing to read but where the truth lives: this client cannot know what
			// another machine enforces, so it does not get to show a level, not even a disabled one.
			target.addChild(wrap(Component.translatable(HOW_TO_APPLY_KEY)));
			return;
		}

		this.warning = new StringWidget(Component.empty(), this.font);
		this.apply = Button.builder(Component.translatable(APPLY_KEY), button -> {
			CommandPermissions edited = selection();
			CommandPermissionsStore store = CommandPermissionsStore.localOrCreate();
			Optional<CommandPermissionsStore.SaveError> failure = store.save(edited);
			if (failure.isPresent()) {
				status.accept(Component.translatable(failure.get().messageKey(), failure.get().arguments().toArray()));
			} else if (store.outcome() == CommandPermissionsStore.Outcome.DEFAULT_INVALID) {
				// The write landed but the file does not read back, so saying "saved" would be a lie.
				status.accept(Component.translatable(PermissionsModel.REASON_INVALID, store.origin()));
			} else {
				status.accept(Component.translatable(SAVED_KEY, RogueEngineCommands.permissionsReport(store)));
			}
			onApplied.accept(edited);
		}).width(ACTION_WIDTH).build();

		LevelRow nonAdmin = levelRow(NON_ADMIN_KEY, model.nonAdmin(), model.edited().nonAdminLevel());
		LevelRow admin = levelRow(ADMIN_KEY, model.admin(), model.edited().adminLevel());
		this.nonAdminButton = nonAdmin.button();
		this.adminButton = admin.button();
		target.addChild(nonAdmin.title());
		target.addChild(nonAdmin.button());
		target.addChild(admin.title());
		target.addChild(admin.button());
		// Kept in the layout even when it has nothing to say: a row that appears and disappears would move the
		// button under the operator's cursor every time a level changes.
		target.addChild(this.warning);
		target.addChild(this.apply);
		refresh();
	}

	/** Push the viewport width into the sentences, which is all this paragraph has that can grow. */
	public void resize(int contentWidth) {
		for (MultiLineTextWidget widget : this.wrapped) {
			widget.setMaxWidth(contentWidth);
		}
	}

	private MultiLineTextWidget wrap(Component message) {
		MultiLineTextWidget widget = new MultiLineTextWidget(message, this.font);
		this.wrapped.add(widget);
		return widget;
	}

	private LevelRow levelRow(String titleKey, List<PermissionsModel.LevelOption> options, PermissionLevel selected) {
		StringWidget title = new StringWidget(levelTitle(titleKey, selected), this.font);
		List<PermissionLevel> values = options.stream().map(PermissionsModel.LevelOption::level).toList();
		// A level the file holds but the menu does not offer - a hand edited non_admin of admins - is shown as
		// it is rather than silently replaced: the first click moves it onto the menu.
		CycleButton<PermissionLevel> button = CycleButton.builder(PermissionsPanel::levelName, selected)
				.withValues(values)
				.displayOnlyValue()
				.create(0, 0, CHOICE_WIDTH, CONTROL_HEIGHT, Component.translatable(titleKey), (source, value) -> {
					title.setMessage(levelTitle(titleKey, value));
					refresh();
				});
		return new LevelRow(title, button);
	}

	private void refresh() {
		CommandPermissions now = selection();
		// A damaged file can always be rewritten, otherwise repairing it would need a level change first.
		this.apply.active = this.model.reasonKey() != null || !now.equals(this.model.edited());
		this.warning.setMessage(now.adminLevel().equals(PermissionLevel.OWNERS)
				? Component.empty()
				: Component.translatable(DOWNGRADE_KEY));
	}

	private CommandPermissions selection() {
		return new CommandPermissions(CommandPermissions.SCHEMA_VERSION,
				this.nonAdminButton.getValue(), this.adminButton.getValue());
	}

	private static Component levelTitle(String titleKey, PermissionLevel level) {
		return Component.translatable(titleKey, levelLabel(level));
	}

	private static Component levelLabel(PermissionLevel level) {
		return Component.translatable(LEVEL_KEY, level.getSerializedName(), level.id());
	}

	private static Component levelName(PermissionLevel level) {
		// The serialized name is what the file holds and what ops.json is compared against, so the menu shows
		// that token rather than a translation of it.
		return Component.literal(level.getSerializedName());
	}

	private record LevelRow(StringWidget title, CycleButton<PermissionLevel> button) {
	}
}
