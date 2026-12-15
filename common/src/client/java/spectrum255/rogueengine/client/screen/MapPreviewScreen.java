package spectrum255.rogueengine.client.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.layouts.CommonLayouts;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;

import spectrum255.rogueengine.client.DraftState;
import spectrum255.rogueengine.client.MapPreviewLoader;
import spectrum255.rogueengine.map.MapPreviewModel;
import spectrum255.rogueengine.tool.config.FieldText;
import spectrum255.rogueengine.tool.config.LayoutAudit;

/**
 * The preview canvas and the three switches that decide which canvas is drawn, on one row. The controls go
 * through a layout so the drawing area can be read back from them: it starts where they stop and ends where the
 * footer begins, which is the only reason a narrow window no longer clips the map.
 */
public final class MapPreviewScreen extends AbstractConfigScreen {
	private static final Rotation[] ROTATIONS = {
			Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.CLOCKWISE_180, Rotation.COUNTERCLOCKWISE_90
	};
	private static final Mirror[] MIRRORS = { Mirror.NONE, Mirror.LEFT_RIGHT, Mirror.FRONT_BACK };
	private static final int HEADER_HEIGHT = 33;
	private static final int FOOTER_HEIGHT = 33;
	private static final int ROW_SPACING = 4;
	private static final int CONTROL_HEIGHT = 20;
	private static final int FIELD_WIDTH = 360;
	private static final int BUTTON_WIDTH = 160;
	/** The floor a cycled switch may shrink to before its own label stops being readable. */
	private static final int MIN_BUTTON_WIDTH = 64;
	/** Breathing room kept between the layout's own edges and the drawn cells. */
	private static final int CANVAS_MARGIN = 8;

	private HeaderAndFooterLayout frame;
	private LinearLayout controls;
	private Source source = Source.SNAPSHOT;
	private int rotationIndex;
	private int mirrorIndex;
	private EditBox mapId;
	private final List<Button> cycleButtons = new ArrayList<>();
	private MapPreviewModel model;

	public MapPreviewScreen(Screen parent, DraftState state) {
		super(Component.translatable("rogueengine.config.preview"), parent, state);
	}

	@Override
	protected void init() {
		this.frame = new HeaderAndFooterLayout(this, HEADER_HEIGHT, FOOTER_HEIGHT);
		this.controls = this.frame.addToContents(LinearLayout.vertical().spacing(ROW_SPACING),
				settings -> settings.alignHorizontallyCenter().alignVerticallyTop());
		this.mapId = new EditBox(this.font, 0, 0, FIELD_WIDTH, CONTROL_HEIGHT,
				Component.translatable("rogueengine.config.map_id"));
		this.mapId.setValue("rogueengine:example_room");
		this.mapId.setMaxLength(512);
		this.controls.addChild(CommonLayouts.labeledElement(this.font, this.mapId,
				Component.translatable("rogueengine.config.map_id")));
		addCycleRow();
		bindHeaderAndFooter(this.frame);
		LinearLayout footer = this.frame.addToFooter(LinearLayout.horizontal().spacing(ROW_SPACING),
				settings -> settings.alignVerticallyBottom());
		footer.addChild(Button.builder(Component.translatable("rogueengine.config.load"), button -> load())
				.width(BUTTON_WIDTH).build());
		footer.addChild(Button.builder(Component.translatable("gui.done"), button -> onClose())
				.width(BUTTON_WIDTH).build());
		this.frame.visitWidgets(widget -> {
			widget.setTabOrderGroup(1);
			this.addRenderableWidget(widget);
		});
		repositionElements();
	}

	private void addCycleRow() {
		// One row, three switches side by side. They share the width equally in repositionElements() rather than
		// wrapping onto a second row, which is what used to leave 镜像 alone under the other two.
		LinearLayout row = this.controls.addChild(LinearLayout.horizontal().spacing(ROW_SPACING));
		this.cycleButtons.clear();
		row.addChild(cycleButton("rogueengine.config.source", () -> {
			this.source = switch (this.source) {
				case SNAPSHOT -> Source.STRUCTURE;
				case STRUCTURE -> Source.PREBUILT;
				case PREBUILT -> Source.SNAPSHOT;
			};
			setStatus("rogueengine.config.selected", this.source.name().toLowerCase(Locale.ROOT));
		}));
		row.addChild(cycleButton("rogueengine.config.rotation", () -> {
			this.rotationIndex = (this.rotationIndex + 1) % ROTATIONS.length;
			setStatus("rogueengine.config.selected",
					ROTATIONS[this.rotationIndex].name().toLowerCase(Locale.ROOT));
		}));
		row.addChild(cycleButton("rogueengine.config.mirror", () -> {
			this.mirrorIndex = (this.mirrorIndex + 1) % MIRRORS.length;
			setStatus("rogueengine.config.selected", MIRRORS[this.mirrorIndex].name().toLowerCase(Locale.ROOT));
		}));
	}

	private Button cycleButton(String key, Runnable action) {
		Button cycle = Button.builder(Component.translatable(key), button -> action.run()).width(BUTTON_WIDTH)
				.build();
		this.cycleButtons.add(cycle);
		return cycle;
	}

	@Override
	protected void repositionElements() {
		if (this.frame == null || this.cycleButtons.isEmpty()) {
			return;
		}
		this.mapId.setWidth(Math.min(FIELD_WIDTH, this.width - 2 * CANVAS_MARGIN));
		// Three buttons on one row have to fit the window instead of wrapping, so the row splits whatever width
		// is left equally between them and only stops at the point where a label would stop being readable.
		int shared = Math.max(MIN_BUTTON_WIDTH, Math.min(BUTTON_WIDTH,
				(this.width - 2 * CANVAS_MARGIN - (this.cycleButtons.size() - 1) * ROW_SPACING)
						/ this.cycleButtons.size()));
		for (Button button : this.cycleButtons) {
			button.setWidth(shared);
		}
		this.frame.arrangeElements();
	}

	/** The height the frame can give its content, which is what the screen audit judges the layout against. */
	public int contentHeight() {
		return this.frame == null ? 0 : this.frame.getContentHeight();
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
		int top = this.controls.getY() + this.controls.getHeight() + CANVAS_MARGIN;
		int bottom = this.height - this.frame.getFooterHeight() - CANVAS_MARGIN;
		int availableWidth = Math.max(1, this.width - 2 * CANVAS_MARGIN);
		int availableHeight = Math.max(1, bottom - top);
		if (LayoutAudit.tooSmall(availableHeight)) {
			// The same floor and the same sentence the tree screen uses, reported where the map would be.
			graphics.centeredText(this.font, Component.translatable("rogueengine.config.too_small"),
					this.width / 2, top + availableHeight / 2, 0xFF5555);
			return;
		}
		if (this.model == null) {
			graphics.centeredText(this.font, Component.translatable("rogueengine.config.preview_empty"),
					this.width / 2, top + availableHeight / 2, 0xAAAAAA);
			return;
		}
		int columns = Math.min(this.model.width(), availableWidth);
		int rows = Math.min(this.model.depth(), availableHeight);
		int stepX = Math.max(1, this.model.width() / columns);
		int stepZ = Math.max(1, this.model.depth() / rows);
		int cell = Math.max(1, Math.min(availableWidth / columns, availableHeight / rows));
		int startX = (this.width - columns * cell) / 2;
		int startY = top + (availableHeight - rows * cell) / 2;
		for (int row = 0; row < rows; row++) {
			for (int column = 0; column < columns; column++) {
				int color = this.model.colorAt(column * stepX, row * stepZ);
				int x = startX + column * cell;
				int y = startY + row * cell;
				graphics.fill(x, y, x + cell, y + cell, color == 0 ? 0xFF202020 : color);
			}
		}
	}

	private void load() {
		try {
			Identifier id = Identifier.parse(this.mapId.getValue().trim());
			Rotation rotation = ROTATIONS[this.rotationIndex];
			Mirror mirror = MIRRORS[this.mirrorIndex];
			this.model = switch (this.source) {
				case SNAPSHOT -> MapPreviewLoader.loadSnapshot(id, rotation, mirror);
				case STRUCTURE -> MapPreviewLoader.loadStructure(id, rotation, mirror);
				// A prebuilt area is drawn from its compile manifest, so rotation and mirror do not apply.
				case PREBUILT -> MapPreviewLoader.loadPrebuilt(id);
			};
			setStatus("rogueengine.config.preview_loaded", this.model.width(), this.model.depth());
		} catch (Exception exception) {
			this.model = null;
			setStatusMessage(Component.translatable("rogueengine.config.error.failed",
					FieldText.describe(exception)));
		}
	}

	private enum Source {
		SNAPSHOT,
		STRUCTURE,
		PREBUILT
	}
}
