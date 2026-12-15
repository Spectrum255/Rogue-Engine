package spectrum255.rogueengine.client.screen.tree;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractContainerWidget;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.PlainTextButton;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.client.DraftState;
import spectrum255.rogueengine.tool.ConfigDraft;
import spectrum255.rogueengine.tool.config.ConfigNode;
import spectrum255.rogueengine.tool.config.ConfigPath;
import spectrum255.rogueengine.tool.config.ConfigSchema;
import spectrum255.rogueengine.tool.config.FieldText;
import spectrum255.rogueengine.tool.config.JsonText;
import spectrum255.rogueengine.tool.config.ValueType;

/**
 * The node tree laid out as widgets. The host screen keeps nothing about the tree beyond the calls below, so
 * the descriptor stays free of client classes and the screen stays free of per-field code.
 *
 * <p>Two facts measured in the Task 11 probe shape this class. Rebuilding is {@code content.removeChildren()}
 * plus laying the new nodes down: {@code ScrollableLayout.arrangeElements()} refreshes the container out of
 * {@code content.visitWidgets} by itself, and registering the layout on the screen a second time would
 * duplicate every widget. And the scroll offset only survives a rebuild if it is written back after the
 * container has been positioned, because {@code setY} recomputes the content offset from whatever scroll
 * amount is currently set.
 *
 * <p>Structural actions - folding, an optional group's toggle, a variant switch, appending or removing a list
 * element - rebuild the tree, and a rebuild takes its values from the draft. Text that has not been applied
 * yet is therefore lost, which is spec §6.4's stated price for not migrating values across shapes. Typing and
 * window resizing never rebuild, so ordinary editing does not.
 */
public final class ConfigTreeRenderer {
	/** Screen edge to scroll viewport, generous enough that the viewport never touches the window border. */
	private static final int SIDE_MARGIN = 16;
	/** {@code ScrollableLayout} reserves {@code scrollbarSpacing + scrollbarWidth} on both of its sides. */
	private static final int SCROLLBAR_RESERVE = 28;
	private static final int MIN_CONTENT_WIDTH = 200;
	private static final int MIN_LABEL_WIDTH = 60;
	private static final int MIN_EDITOR_WIDTH = 72;
	private static final int COLUMN_SPACING = 8;
	private static final int ROW_SPACING = 4;
	private static final int GROUP_SPACING = 8;
	private static final int ACTION_WIDTH = 28;
	private static final int ACTION_SPACING = 4;
	private static final int TITLE_HEIGHT = 20;
	private static final String FOLDED = "▸ ";
	private static final String EXPANDED = "▾ ";
	private static final String ADDED = "+ ";
	private static final String REMOVED = "×";

	/** How a control's width follows the tree, recomputed on every reposition instead of on a rebuild. */
	private enum Slot {
		/** Spans the whole tree. */
		FULL,
		/** The control column of a label/control pair. */
		EDITOR,
		/** A list element header, which shares its row with the remove button. */
		BESIDE_ACTION,
		/** The remove button itself. */
		ACTION;
	}

	private final DraftState state;
	private final Runnable onChanged;
	private final Minecraft minecraft;
	private final Font font;
	private final List<Sized> sized = new ArrayList<>();
	private final List<Row> rows = new ArrayList<>();
	private LinearLayout content;
	private ScrollableLayout scrollArea;
	private HeaderAndFooterLayout frame;
	private AbstractContainerWidget container;
	private int widestLabel = MIN_LABEL_WIDTH;
	private int labelWidth = MIN_LABEL_WIDTH;

	public ConfigTreeRenderer(DraftState state, Runnable onChanged) {
		this.state = state;
		this.onChanged = onChanged;
		this.minecraft = Minecraft.getInstance();
		this.font = this.minecraft.font;
	}

	/** The first failure that stopped {@link #applyAll(ConfigDraft)}, or nothing when the tree is legal. */
	public record Failure(ConfigPath path, Component message) {
	}

	/**
	 * Hand the renderer the scroll machinery so a rebuild can put the viewport back where the operator left
	 * it. The container is the one {@code AbstractContainerWidget} the screen registered for the tree, and it
	 * is the only object that can set the scroll amount (Task 11 {@code container_setter_reachable}).
	 */
	public void attach(Screen screen, HeaderAndFooterLayout frame, ScrollableLayout scrollArea) {
		this.frame = frame;
		this.scrollArea = scrollArea;
		this.container = null;
		for (GuiEventListener child : screen.children()) {
			if (child instanceof AbstractContainerWidget widget) {
				this.container = widget;
				break;
			}
		}
	}

	/** Rebuild the whole content layout from the draft. Structural switches land here. */
	public void build(LinearLayout target, ConfigDraft draft) {
		this.content = target;
		this.rows.clear();
		this.sized.clear();
		target.removeChildren();
		List<ConfigNode> roots = ConfigSchema.ROOT.children();
		this.widestLabel = measure(roots, ConfigPath.root(), draft);
		resize();
		draw(roots, ConfigPath.root(), target, draft);
	}

	/**
	 * {@link #build} without the crash: false when the draft cannot be drawn at all, with the schema failure in
	 * the log. Every caller sits inside the client tick, where an exception is a crashed game rather than a
	 * refused button, and an undrawable draft stays undrawable on the next open too.
	 */
	public boolean tryBuild(LinearLayout target, ConfigDraft draft) {
		try {
			build(target, draft);
			return true;
		} catch (RuntimeException failure) {
			RogueEngine.LOGGER.error("The config tree cannot draw the draft of pack {}", draft.packName(), failure);
			return false;
		}
	}

	/**
	 * Spec §9.4: after a load every value comes from the draft again. Text alone cannot be re-pushed, because
	 * another built-in changes the generator kind and with it which rows exist at all, so this rebuilds.
	 *
	 * <p>A rejected rebuild leaves the layout it cleared behind: the caller puts a draft it knows draws back
	 * into the state and calls this again, which is what {@code RogueEngineConfigScreen.applyDraft} does.
	 */
	public boolean rebuildFromDraft(ConfigDraft draft) {
		if (this.content == null) {
			return true;
		}
		if (!tryBuild(this.content, draft)) {
			return false;
		}
		reposition();
		return true;
	}

	/**
	 * Walk the drawn leaves in tree order and write them into the draft (spec §9). The first rejection wins and
	 * the state keeps the draft it already had, so a half applied form can never be saved. When everything
	 * passes the editors are re-read from the new draft, which is what keeps the advanced JSON editors honest
	 * about the tree edits that were just committed.
	 */
	public Optional<Failure> applyAll(ConfigDraft draft) {
		ConfigDraft next = draft;
		for (Row row : this.rows) {
			Applied applied = row.apply(next);
			if (applied.failure() != null) {
				return Optional.of(applied.failure());
			}
			next = applied.draft();
		}
		this.state.draft(next);
		for (Row row : this.rows) {
			row.reseed(next);
		}
		return Optional.empty();
	}

	/** The widget to focus after a failure, null when the path is not currently drawn. */
	public AbstractWidget focusTarget(ConfigPath path) {
		for (Row row : this.rows) {
			if (row.path().equals(path)) {
				return row.widget();
			}
		}
		return null;
	}

	/**
	 * The five vanilla steps of {@code WorldOptionsScreen.repositionElements()}, then the scroll restore. The
	 * host calls this from its own {@code repositionElements()} so a window change never rebuilds a widget.
	 */
	public void reposition() {
		if (this.scrollArea == null || this.frame == null) {
			return;
		}
		resize();
		this.scrollArea.setMinWidth(contentWidth());
		this.scrollArea.arrangeElements();
		this.scrollArea.setMaxHeight(this.frame.getContentHeight());
		this.scrollArea.setMinHeight(this.frame.getContentHeight());
		this.frame.arrangeElements();
		this.scrollArea.setPosition(windowWidth() / 2 - this.scrollArea.getWidth() / 2,
				this.frame.getHeaderHeight());
		if (this.container == null) {
			return;
		}
		// After setPosition, which is where the content offset gets derived from the scroll amount. Storing the
		// clamped value back keeps a folded subtree from carrying an offset the new content height cannot show.
		this.container.setScrollAmount(Math.min(this.state.scrollTop(), this.container.maxScrollAmount()));
		this.state.scrollTop((int) this.container.scrollAmount());
	}

	// ---- the rules for each node kind (spec §6.5) ----

	private void draw(List<ConfigNode> nodes, ConfigPath parent, LinearLayout target, ConfigDraft draft) {
		GridLayout.RowHelper batch = null;
		for (ConfigNode node : nodes) {
			ConfigPath path = parent.child(node.key());
			if (!visible(node, draft)) {
				continue;
			}
			if (node instanceof ConfigNode.Leaf leaf && leaf.type() != ValueType.RAW_JSON) {
				if (batch == null) {
					batch = pairGrid(target);
				}
				pairRow(batch, leaf, path, draft, () -> {
				});
				continue;
			}
			// Anything that needs the full width ends the batch. The grid is already attached to the layout, so
			// closing a batch is only forgetting the helper - and an empty grid is never created.
			batch = null;
			switch (node) {
				case ConfigNode.Leaf leaf -> wideLeaf(target, leaf, path, draft);
				case ConfigNode.Group group -> drawGroup(target, group, path, draft);
				case ConfigNode.Choice choice -> drawChoice(target, choice, path, draft);
				case ConfigNode.ElementList list -> drawList(target, list, path, draft);
				case ConfigNode.KeyMap map -> drawKeyMap(target, map, path, draft);
			}
		}
	}

	private void drawGroup(LinearLayout target, ConfigNode.Group group, ConfigPath path, ConfigDraft draft) {
		LinearLayout body = target.addChild(LinearLayout.vertical().spacing(GROUP_SPACING));
		// addHeader already adds the header to the layout it is handed; adding the returned widget again would
		// register it twice, which the real-client audit caught as 14 duplicated children and 14 empty rows.
		addHeader(body, group.headingKey(path), path);
		if (collapsed(path)) {
			return;
		}
		if (group.isOptional(draft)) {
			enableRow(body, group, path, draft);
			if (!group.present().test(draft)) {
				return;
			}
		}
		draw(group.children(), path, body, draft);
	}

	/** The toggle an optional codec object gets, and nothing else: a disabled block has no fields to show. */
	private void enableRow(LinearLayout body, ConfigNode.Group group, ConfigPath path, ConfigDraft draft) {
		GridLayout.RowHelper helper = pairGrid(body);
		Component heading = Component.translatable(group.headingKey(path));
		Label label = new Label(heading, this.font, this.labelWidth);
		CycleButton<Boolean> toggle = CycleButton.onOffBuilder(group.present().test(draft))
				.displayOnlyValue()
				.create(0, 0, editorWidth(), TITLE_HEIGHT, heading, (source, value) -> {
					ConfigDraft draft2 = this.state.draft();
					this.state.draft(value ? group.onEnable().apply(draft2) : group.onDisable().apply(draft2));
					rebuild();
					this.onChanged.run();
				});
		helper.addChild(label);
		helper.addChild(toggle);
		this.sized.add(new Sized(toggle, Slot.EDITOR, label));
	}

	private void drawChoice(LinearLayout target, ConfigNode.Choice choice, ConfigPath path, ConfigDraft draft) {
		LinearLayout body = target.addChild(LinearLayout.vertical().spacing(GROUP_SPACING));
		ConfigPath discriminatorPath = path.child(choice.discriminatorKey());
		// The container's own heading key labels the discriminator: the sealed union is one decision, and the
		// language lock already names the container.
		ConfigNode.Leaf discriminator = ConfigNode.Leaf.enumerated(choice.discriminatorKey(),
				choice.headingKey(path), choice.variantKeys(),
				src -> choice.discriminator().apply(src),
				(src, value) -> choice.select().apply(src, value));
		pairRow(pairGrid(body), discriminator, discriminatorPath, draft, () -> {
			commitRow(discriminatorPath);
			rebuild();
			this.onChanged.run();
		});
		draw(choice.nodesFor(choice.discriminator().apply(draft)), path, body, draft);
	}

	private void drawList(LinearLayout target, ConfigNode.ElementList list, ConfigPath path, ConfigDraft draft) {
		LinearLayout body = target.addChild(LinearLayout.vertical().spacing(GROUP_SPACING));
		addHeader(body, list.headingKey(path), path);
		if (collapsed(path)) {
			return;
		}
		ConfigPath elementPath = path.listElement();
		int size = list.size().apply(draft).intValue();
		for (int index = 0; index < size; index++) {
			LinearLayout element = body.addChild(LinearLayout.vertical().spacing(ROW_SPACING));
			elementHeader(element, list, path, index);
			// Every element shares one fold keyed on the canonical list path: an apply failure can only name
			// that path (spec §9.2), so a per index key could never be reopened to show the offending row.
			if (collapsed(elementPath)) {
				continue;
			}
			draw(list.element().apply(index), elementPath, element, draft);
		}
		PlainTextButton append = new PlainTextButton(0, 0, contentWidth(), TITLE_HEIGHT,
				Component.literal(ADDED).append(Component.translatable(list.headingKey(path))), press -> {
					this.state.draft(list.append().apply(this.state.draft()));
					rebuild();
					this.onChanged.run();
				}, this.font);
		body.addChild(append);
		this.sized.add(new Sized(append, Slot.FULL, null));
	}

	private void elementHeader(LinearLayout element, ConfigNode.ElementList list, ConfigPath path, int index) {
		ConfigPath elementPath = path.listElement();
		LinearLayout row = element.addChild(LinearLayout.horizontal().spacing(ACTION_SPACING));
		PlainTextButton header = new PlainTextButton(0, 0, contentWidth() - ACTION_WIDTH - ACTION_SPACING,
				TITLE_HEIGHT,
				Component.literal(collapsed(elementPath) ? FOLDED : EXPANDED)
						.append(Component.translatable(list.headingKey(path)))
						.append(Component.literal(" " + (index + 1))),
				press -> toggle(elementPath), this.font);
		row.addChild(header);
		this.sized.add(new Sized(header, Slot.BESIDE_ACTION, null));
		PlainTextButton remove = new PlainTextButton(0, 0, ACTION_WIDTH, TITLE_HEIGHT,
				Component.literal(REMOVED), press -> {
					this.state.draft(list.removeAt().apply(this.state.draft(), index));
					rebuild();
					this.onChanged.run();
				}, this.font);
		row.addChild(remove);
		this.sized.add(new Sized(remove, Slot.ACTION, null));
	}

	/**
	 * A string to double map is edited as one JSON table, so it borrows the raw JSON editor and the raw JSON
	 * layout instead of inventing a third control. Its path stays the container's, which is what
	 * {@link ConfigNode#walkPaths()} names and the drift comparison compares.
	 */
	private void drawKeyMap(LinearLayout target, ConfigNode.KeyMap map, ConfigPath path, ConfigDraft draft) {
		ConfigNode.Leaf table = ConfigNode.Leaf.of(map.key(), ValueType.RAW_JSON, map.headingKey(path),
				src -> JsonText.writeNumbers(map.read().apply(src)),
				(src, text) -> map.write().apply(src, JsonText.readNumbers(text)));
		wideLeaf(target, table, path, draft);
	}

	private void wideLeaf(LinearLayout target, ConfigNode.Leaf leaf, ConfigPath path, ConfigDraft draft) {
		GridLayout.RowHelper helper = singleGrid(target);
		Label label = new Label(Component.translatable(leaf.langKey()), this.font, contentWidth());
		LeafEditors.Editor editor = LeafEditors.create(leaf, draft, this.font, contentWidth());
		helper.addChild(label);
		helper.addChild(editor.element());
		this.sized.add(new Sized(editor.widget(), Slot.FULL, label));
		this.rows.add(new Row(path, leaf, editor));
	}

	/**
	 * One label and one control in the batched two column grid. Only the discriminator of a {@code Choice} gets
	 * a non-empty {@code onImmediateChange}: it is the one edit that changes which leaves exist at all, so
	 * waiting for the apply pass would keep drawing the old variant's rows.
	 */
	private void pairRow(GridLayout.RowHelper helper, ConfigNode.Leaf leaf, ConfigPath path, ConfigDraft draft,
			Runnable onImmediateChange) {
		LeafEditors.Editor editor = LeafEditors.create(leaf, draft, this.font, editorWidth(), onImmediateChange);
		Label label = new Label(Component.translatable(leaf.langKey()), this.font, this.labelWidth);
		helper.addChild(label);
		helper.addChild(editor.element());
		this.sized.add(new Sized(editor.widget(), Slot.EDITOR, label));
		this.rows.add(new Row(path, leaf, editor));
	}

	// ---- geometry ----

	private GridLayout.RowHelper pairGrid(LinearLayout target) {
		GridLayout grid = new GridLayout();
		GridLayout.RowHelper helper = grid.columnSpacing(COLUMN_SPACING)
				.rowSpacing(ROW_SPACING)
				.createRowHelper(2);
		helper.defaultCellSetting().alignVerticallyMiddle();
		target.addChild(grid);
		return helper;
	}

	private GridLayout.RowHelper singleGrid(LinearLayout target) {
		GridLayout grid = new GridLayout();
		GridLayout.RowHelper helper = grid.columnSpacing(COLUMN_SPACING).rowSpacing(ROW_SPACING).createRowHelper(1);
		helper.defaultCellSetting().alignHorizontallyLeft().alignVerticallyTop();
		target.addChild(grid);
		return helper;
	}

	/** A fold header, added to {@code target} and registered for resizing in the same breath. */
	private PlainTextButton addHeader(LinearLayout target, String key, ConfigPath path) {
		PlainTextButton header = new PlainTextButton(0, 0, contentWidth(), TITLE_HEIGHT,
				Component.literal(collapsed(path) ? FOLDED : EXPANDED)
						.append(Component.translatable(key)),
				press -> toggle(path), this.font);
		target.addChild(header);
		this.sized.add(new Sized(header, Slot.FULL, null));
		return header;
	}

	private void toggle(ConfigPath path) {
		if (!this.state.collapsedPaths().remove(path)) {
			this.state.collapsedPaths().add(path);
		}
		rebuild();
		this.onChanged.run();
	}

	private void commitRow(ConfigPath path) {
		for (Row row : List.copyOf(this.rows)) {
			if (!row.path().equals(path)) {
				continue;
			}
			Applied applied = row.apply(this.state.draft());
			if (applied.failure() == null) {
				this.state.draft(applied.draft());
			}
		}
	}

	private boolean collapsed(ConfigPath path) {
		return this.state.collapsedPaths().contains(path);
	}

	private void rebuild() {
		if (this.content != null) {
			build(this.content, this.state.draft());
			reposition();
		}
	}

	private static boolean visible(ConfigNode node, ConfigDraft draft) {
		return switch (node) {
			case ConfigNode.Group group -> group.visibleWhen().test(draft);
			case ConfigNode.Choice choice -> true;
			case ConfigNode.ElementList list -> list.visibleWhen().test(draft);
			case ConfigNode.KeyMap map -> true;
			case ConfigNode.Leaf leaf -> leaf.visibleWhen().test(draft);
		};
	}

	/**
	 * The widest label the tree would like, measured before anything is drawn so every group shares one column
	 * instead of aligning to whatever its own longest key happens to be. Folded groups are measured too:
	 * closing a subtree must not move the column out from under the operator.
	 */
	private int measure(List<ConfigNode> nodes, ConfigPath parent, ConfigDraft draft) {
		int widest = MIN_LABEL_WIDTH;
		for (ConfigNode node : nodes) {
			ConfigPath path = parent.child(node.key());
			if (!visible(node, draft)) {
				continue;
			}
			widest = Math.max(widest, switch (node) {
				case ConfigNode.Leaf leaf -> leaf.type() == ValueType.RAW_JSON
						? MIN_LABEL_WIDTH
						: this.font.width(Component.translatable(leaf.langKey()));
				case ConfigNode.Group group -> Math.max(group.isOptional(draft)
						? this.font.width(Component.translatable(group.headingKey(path)))
						: MIN_LABEL_WIDTH, measure(group.children(), path, draft));
				case ConfigNode.Choice choice -> Math.max(
						this.font.width(Component.translatable(choice.headingKey(path))),
						measure(choice.nodesFor(choice.discriminator().apply(draft)), path, draft));
				case ConfigNode.ElementList list -> Math.max(
						this.font.width(Component.translatable(list.headingKey(path))),
						measure(list.element().apply(0), path.listElement(), draft));
				case ConfigNode.KeyMap map -> MIN_LABEL_WIDTH;
			});
		}
		return widest;
	}

	/**
	 * Push the current window width into every control. No widget is rebuilt, so no caret is lost (spec §3.3),
	 * and a smaller window cannot leave a row sticking out of the viewport.
	 */
	private void resize() {
		int content = contentWidth();
		this.labelWidth = Math.max(MIN_LABEL_WIDTH, Math.min(this.widestLabel, maxLabelWidth(content)));
		int editor = editorWidth();
		for (Sized sized : this.sized) {
			if (sized.label() != null) {
				sized.label().setColumn(sized.slot() == Slot.FULL ? content : this.labelWidth);
			}
			sized.widget().setWidth(switch (sized.slot()) {
				case FULL -> content;
				case EDITOR -> editor;
				case BESIDE_ACTION -> content - ACTION_WIDTH - ACTION_SPACING;
				case ACTION -> ACTION_WIDTH;
			});
		}
	}

	private int maxLabelWidth(int content) {
		return Math.max(MIN_LABEL_WIDTH, Math.min(content / 2, content - COLUMN_SPACING - MIN_EDITOR_WIDTH));
	}

	private int editorWidth() {
		return Math.max(MIN_EDITOR_WIDTH, contentWidth() - this.labelWidth - COLUMN_SPACING);
	}

	/** The width the scroll viewport can actually give a row, shared with the host's own sections. */
	public int contentWidth() {
		return Math.max(MIN_CONTENT_WIDTH, windowWidth() - 2 * SIDE_MARGIN - SCROLLBAR_RESERVE);
	}

	private int windowWidth() {
		return this.minecraft.getWindow().getGuiScaledWidth();
	}

	/** One drawn control, the column rule that sizes it, and the label it is paired with if it has one. */
	private record Sized(AbstractWidget widget, Slot slot, Label label) {
	}

	private record Applied(ConfigDraft draft, Failure failure) {
		static Applied written(ConfigDraft draft) {
			return new Applied(draft, null);
		}

		static Applied rejected(ConfigDraft draft, Failure failure) {
			return new Applied(draft, failure);
		}
	}

	/**
	 * One drawn leaf and the way its text gets back into the draft. {@code seeded} is the text the draft put
	 * there, so an editor the operator never touched can be skipped instead of written back.
	 */
	private final class Row {
		private final ConfigPath path;
		private final ConfigNode.Leaf leaf;
		private final LeafEditors.Editor editor;
		private String seeded;

		Row(ConfigPath path, ConfigNode.Leaf leaf, LeafEditors.Editor editor) {
			this.path = path;
			this.leaf = leaf;
			this.editor = editor;
			this.seeded = editor.value();
		}

		ConfigPath path() {
			return this.path;
		}

		AbstractWidget widget() {
			return this.editor.widget();
		}

		Applied apply(ConfigDraft draft) {
			String text = this.editor.value();
			if (text.equals(this.seeded)) {
				// The two advanced editors hold text derived from a whole subtree. Writing that stale text back
				// would undo every tree edit made earlier in the same pass, so untouched has to mean skipped.
				return Applied.written(draft);
			}
			FieldText.Result parsed = FieldText.parse(this.leaf.type(), this.leaf.bounds(),
					this.leaf.choicesFor(draft), text);
			if (parsed instanceof FieldText.Rejected rejected) {
				return Applied.rejected(draft, new Failure(this.path, Component.translatable(
						rejected.messageKey(), rejected.arguments().toArray())));
			}
			try {
				return Applied.written(this.leaf.write().apply(draft, ((FieldText.Accepted) parsed).text()));
			} catch (RuntimeException refused) {
				// The model itself refused the value - an unknown identifier, a blank preset name. Task 14
				// rule 3: it becomes this leaf's error row instead of a stack trace on screen, and only the
				// parser's own words get quoted inside a translatable sentence.
				return Applied.rejected(draft, new Failure(this.path, Component.translatable(
						"rogueengine.config.error.refused", FieldText.describe(refused))));
			}
		}

		void reseed(ConfigDraft draft) {
			this.editor.setValue(FieldText.format(this.leaf.read().apply(draft)));
			this.seeded = this.editor.value();
		}
	}

	/**
	 * A label that reports the tree's column width instead of its own text width, so the editor columns of all
	 * groups line up and a long name wraps inside its own column rather than pushing the controls sideways.
	 */
	private static final class Label extends MultiLineTextWidget {
		private int column;

		Label(Component message, Font font, int column) {
			super(message, font);
			this.column = column;
			setMaxWidth(column);
		}

		void setColumn(int column) {
			if (this.column == column) {
				return;
			}
			this.column = column;
			setMaxWidth(column);
		}

		@Override
		public int getWidth() {
			return this.column;
		}
	}
}
