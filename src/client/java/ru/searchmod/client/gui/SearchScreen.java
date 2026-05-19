package ru.searchmod.client.gui;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;
import ru.searchmod.SearchMod;
import ru.searchmod.client.SearchModClient;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Draggable settings GUI for SearchMod.
 *
 * <p>Layout:
 * <pre>
 *  +-------------------- title bar (drag) ----------------- X +
 *  | [BLOCKS] [ENTITIES] [SELECTED] [SETTINGS]                |
 *  | [search ............................................. ] |
 *  | [x] minecraft:diamond_ore         #colored               |
 *  | [ ] minecraft:emerald_ore                                |
 *  | ...                                                      |
 *  +----------------------------------------------------------+
 * </pre>
 *
 * <p>The {@code SELECTED} tab shows two stacked panes — BLOCKS on top, ENTITIES on
 * bottom — each listing only the items currently in the corresponding selection set.
 * Clicking a row removes it from the selection (quick toggle-off without searching).
 * The colored swatch on each row cycles through a preset palette so the player can
 * recolor specific blocks / entities (tracers + chams).
 */
public class SearchScreen extends Screen {
	private static final int W = 260;
	/** Panel height with the AutoMiner sub-menu collapsed. */
	private static final int H_BASE = 264;
	/** Panel height when the AutoMiner sub-menu is expanded — room for 3 sub-rows. */
	private static final int H_EXPANDED = H_BASE + 56;
	private static final int TITLE_H = 16;
	private static final int TAB_H = 16;
	private static final int ROW_H = 14;
	private static final int BG = 0xCC0F0F14;
	private static final int TITLE_BG = 0xFF1E5BCB;
	private static final int TITLE_BG_DIS = 0xFF555570;
	private static final int TAB_BG = 0xFF202028;
	private static final int TAB_BG_ACTIVE = 0xFF3060A0;
	private static final int SECTION_BG = 0xFF181822;
	private static final int LINE = 0xFF40404A;
	private static final int TEXT_PRIMARY = 0xFFFFFFFF;
	private static final int TEXT_SECONDARY = 0xFFBFBFC8;
	private static final int CHECK_ON = 0xFF44CC44;
	private static final int CHECK_OFF = 0xFF333340;
	private static final int X_BTN = 0xFFAA3333;
	private static final int X_BTN_HOVER = 0xFFCC4444;

	/* ===== color wheel picker =====
	 * Clicking a swatch in the SELECTED tab opens a full HSV color-wheel picker
	 * centered on the screen. Hue varies by angle (red at top, going clockwise
	 * through orange / yellow / green / cyan / blue / magenta — matches the
	 * reference palette image), saturation by radius (white at center, fully
	 * saturated at the edge), value fixed at 100%. The wheel is rendered from a
	 * single 128×128 RGBA texture generated lazily on first open, with pixels
	 * outside the circle alpha=0 so the background of the picker stays
	 * transparent (no square block behind the donut). */
	/** Side length of the wheel texture in texels. */
	private static final int WHEEL_TEX_SIZE = 128;
	/** Radius of the wheel widget on screen, in GUI pixels. */
	private static final int PICKER_RADIUS = 60;
	/** Lazy-built HSV wheel texture. Built once and re-used for every open. */
	private static DynamicTexture wheelTexture = null;
	/** ResourceLocation under which {@link #wheelTexture} is registered with the
	 *  texture manager. {@code null} until {@link #ensureWheelTexture()} runs. */
	private static ResourceLocation wheelTextureLoc = null;

	private enum Tab {
		BLOCKS("BLOCKS"),
		ENTITIES("ENTITIES"),
		SELECTED("SELECTED"),
		SETTINGS("SETTINGS");

		final String label;
		Tab(String label) { this.label = label; }
	}

	/** Vertical spacing for a settings row. */
	private static final int SETTINGS_ROW_H = 18;
	/** Number of toggle rows in the SETTINGS tab (the always-visible ones). */
	private static final int SETTINGS_TOGGLE_COUNT = 5;
	/** Extra rows added when the AutoMiner sub-menu is expanded. */
	private static final int SUBMENU_ROW_COUNT = 3;

	private int panelX;
	private int panelY;
	private Tab tab = Tab.BLOCKS;

	private boolean dragging = false;
	private int dragOffX;
	private int dragOffY;

	/**
	 * Scrollbar drag tracking. {@code activeScrollbar} = which list's scrollbar is
	 * being dragged: 0=main (BLOCKS/ENTITIES list), 1=SELECTED blocks pane, 2=SELECTED
	 * entities pane, -1=none. {@code scrollbarDragYOffset} captures where in the
	 * thumb the user clicked so the thumb tracks the cursor without snapping.
	 */
	private int activeScrollbar = -1;
	private int scrollbarDragYOffset = 0;

	/* ===== picker state =====
	 * When {@code pickerTargetId} is non-null the color wheel picker is open. All
	 * input (clicks, drags, key presses) is routed through the picker first so it
	 * acts as a modal overlay. {@code pickerOverrides} is the underlying override
	 * map (either {@code cfg.blockColorOverrides} or {@code cfg.entityColorOverrides})
	 * that we write back to when the user picks a color. */
	private String pickerTargetId = null;
	private Map<String, Integer> pickerOverrides = null;
	private int pickerCx = 0;
	private int pickerCy = 0;
	/** True while the mouse is being dragged inside the wheel — pick continuously. */
	private boolean pickerDragging = false;

	private EditBox searchBox;
	private LimitSlider limitSlider;
	private ScanRadiusSlider scanRadiusSlider;
	private SpeedSlider speedSlider;

	private final List<Item> allBlocks = new ArrayList<>();
	private final List<Item> allEntities = new ArrayList<>();
	private final Map<String, Item> blockById = new HashMap<>();
	private final Map<String, Item> entityById = new HashMap<>();
	private List<Item> filtered = new ArrayList<>();
	private int listScroll = 0;
	/** Independent scrolls for the two stacked sections of the SELECTED tab. */
	private int selectedBlocksScroll = 0;
	private int selectedEntitiesScroll = 0;

	private record Item(String id, String displayName) {}

	public SearchScreen() {
		super(Component.literal("Search Mod"));
	}

	/** Active panel height — depends on whether the AutoMiner sub-menu is expanded. */
	private int panelH() {
		return ConfigManager.get().autoMineMenuExpanded ? H_EXPANDED : H_BASE;
	}

	/** Y offset (from settings content top) of the limit-label / limit-slider block. */
	private int limitSliderDy() {
		int extra = ConfigManager.get().autoMineMenuExpanded ? SETTINGS_ROW_H * SUBMENU_ROW_COUNT : 0;
		return 6 + SETTINGS_ROW_H * SETTINGS_TOGGLE_COUNT + extra + 14;
	}

	private int unlimitedDy()        { return limitSliderDy() + 24; }
	private int scanRadiusLabelDy()  { return unlimitedDy() + 28; }
	private int scanRadiusSliderDy() { return scanRadiusLabelDy() + 10; }
	private int selectedStatusDy()   { return scanRadiusSliderDy() + 22; }

	/** Y offset of the SPEED slider inside the autoMine sub-menu (1st sub-row). */
	private int submenuSpeedDy() {
		int row = 6 + SETTINGS_ROW_H * SETTINGS_TOGGLE_COUNT;
		return row + 2;
	}

	@Override
	protected void init() {
		SearchConfig cfg = ConfigManager.get();
		panelX = clampX(cfg.guiX);
		panelY = clampY(cfg.guiY);

		if (allBlocks.isEmpty()) {
			for (ResourceLocation rl : BuiltInRegistries.BLOCK.keySet()) {
				Block b = BuiltInRegistries.BLOCK.getValue(rl);
				if (b == null || b == net.minecraft.world.level.block.Blocks.AIR) continue;
				Item item = new Item(rl.toString(), b.getName().getString());
				allBlocks.add(item);
				blockById.put(item.id(), item);
			}
			allBlocks.sort(Comparator.comparing(Item::id));
		}
		if (allEntities.isEmpty()) {
			for (ResourceLocation rl : BuiltInRegistries.ENTITY_TYPE.keySet()) {
				EntityType<?> t = BuiltInRegistries.ENTITY_TYPE.getValue(rl);
				if (t == null) continue;
				Item item = new Item(rl.toString(), t.getDescription().getString());
				allEntities.add(item);
				entityById.put(item.id(), item);
			}
			allEntities.sort(Comparator.comparing(Item::id));
		}

		searchBox = new EditBox(this.font,
				panelX + 6, panelY + TITLE_H + TAB_H + 4,
				W - 12, 14,
				Component.literal("search"));
		searchBox.setMaxLength(64);
		searchBox.setHint(Component.literal("type to filter..."));
		searchBox.setResponder(s -> refreshFilter());
		addRenderableWidget(searchBox);

		limitSlider = new LimitSlider(
				panelX + 12, panelY + TITLE_H + TAB_H + limitSliderDy(),
				W - 24, 18, cfg.limit);
		addRenderableWidget(limitSlider);

		scanRadiusSlider = new ScanRadiusSlider(
				panelX + 12, panelY + TITLE_H + TAB_H + scanRadiusSliderDy(),
				W - 24, 14, cfg.scanRadius);
		addRenderableWidget(scanRadiusSlider);

		// Speed slider for the AutoMiner sub-menu. Added unconditionally so its
		// state survives tab switches; updateWidgetVisibility hides it when the
		// sub-menu is collapsed (or the SETTINGS tab isn't active).
		speedSlider = new SpeedSlider(
				panelX + 22, panelY + TITLE_H + TAB_H + submenuSpeedDy(),
				W - 34, 14, cfg.autoMineSpeedPreset);
		addRenderableWidget(speedSlider);

		refreshFilter();
		updateWidgetVisibility();
	}

	private int clampX(int x) {
		return Math.max(0, Math.min(x, this.width - W));
	}

	private int clampY(int y) {
		return Math.max(0, Math.min(y, this.height - panelH()));
	}

	private List<Item> activeSource() {
		return switch (tab) {
			case BLOCKS -> allBlocks;
			case ENTITIES -> allEntities;
			case SELECTED, SETTINGS -> allBlocks; // unused; not rendered as a single list
		};
	}

	/** Returns the multi-select set for the current list tab, or {@code null} otherwise. */
	private Set<String> activeSelection() {
		return switch (tab) {
			case BLOCKS -> ConfigManager.get().selectedBlocks;
			case ENTITIES -> ConfigManager.get().selectedEntities;
			case SELECTED, SETTINGS -> null;
		};
	}

	private void refreshFilter() {
		String q = searchBox == null ? "" : searchBox.getValue().toLowerCase(Locale.ROOT);
		filtered.clear();
		if (tab == Tab.BLOCKS || tab == Tab.ENTITIES) {
			for (Item it : activeSource()) {
				if (q.isEmpty()
						|| it.id().toLowerCase(Locale.ROOT).contains(q)
						|| it.displayName().toLowerCase(Locale.ROOT).contains(q)) {
					filtered.add(it);
				}
			}
		}
		listScroll = 0;
	}

	private void updateWidgetVisibility() {
		boolean searchVisible = tab == Tab.BLOCKS || tab == Tab.ENTITIES;
		searchBox.visible = searchVisible;
		searchBox.active = searchVisible;
		boolean settingsVisible = tab == Tab.SETTINGS;
		limitSlider.visible = settingsVisible;
		limitSlider.active = settingsVisible;
		scanRadiusSlider.visible = settingsVisible;
		scanRadiusSlider.active = settingsVisible;
		boolean submenuVisible = settingsVisible && ConfigManager.get().autoMineMenuExpanded;
		speedSlider.visible = submenuVisible;
		speedSlider.active = submenuVisible;
	}

	private void movePanel(int dx, int dy) {
		panelX = clampX(panelX + dx);
		panelY = clampY(panelY + dy);
		repositionWidgets();
	}

	/** Push all widget positions to match the current panel coordinates and
	 *  sub-menu state. Called after every panel move or sub-menu toggle. */
	private void repositionWidgets() {
		searchBox.setX(panelX + 6);
		searchBox.setY(panelY + TITLE_H + TAB_H + 4);
		limitSlider.setX(panelX + 12);
		limitSlider.setY(panelY + TITLE_H + TAB_H + limitSliderDy());
		scanRadiusSlider.setX(panelX + 12);
		scanRadiusSlider.setY(panelY + TITLE_H + TAB_H + scanRadiusSliderDy());
		speedSlider.setX(panelX + 22);
		speedSlider.setY(panelY + TITLE_H + TAB_H + submenuSpeedDy());
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		super.render(g, mouseX, mouseY, partialTick);

		int H = panelH();
		g.fill(panelX, panelY, panelX + W, panelY + H, BG);
		SearchConfig cfg = ConfigManager.get();
		g.fill(panelX, panelY, panelX + W, panelY + TITLE_H, cfg.enabled ? TITLE_BG : TITLE_BG_DIS);
		String title = cfg.enabled ? "Search Mod (ON)" : "Search Mod (OFF)";
		g.drawString(this.font, title, panelX + 6, panelY + 4, TEXT_PRIMARY, false);

		boolean overClose = inside(mouseX, mouseY, panelX + W - 14, panelY + 2, 12, 12);
		g.drawString(this.font, "X", panelX + W - 10, panelY + 4,
				overClose ? 0xFFFF5555 : TEXT_PRIMARY, false);

		// Tabs
		Tab[] tabs = Tab.values();
		int tabCount = tabs.length;
		int tabW = W / tabCount;
		for (int i = 0; i < tabCount; i++) {
			Tab t = tabs[i];
			int x0 = panelX + i * tabW;
			int x1 = (i == tabCount - 1) ? panelX + W : x0 + tabW;
			int y0 = panelY + TITLE_H;
			int y1 = y0 + TAB_H;
			boolean active = (t == tab);
			boolean hover = inside(mouseX, mouseY, x0, y0, x1 - x0, TAB_H);
			int bg = active ? TAB_BG_ACTIVE : (hover ? 0xFF383848 : TAB_BG);
			g.fill(x0, y0, x1, y1, bg);
			String name = t.label;
			int tw = this.font.width(name);
			g.drawString(this.font, name, x0 + (x1 - x0 - tw) / 2, y0 + 4,
					TEXT_PRIMARY, false);
		}

		g.fill(panelX, panelY + TITLE_H + TAB_H, panelX + W, panelY + TITLE_H + TAB_H + 1, LINE);

		switch (tab) {
			case SETTINGS -> renderSettings(g, mouseX, mouseY);
			case SELECTED -> renderSelected(g, mouseX, mouseY);
			case BLOCKS, ENTITIES -> renderList(g, mouseX, mouseY);
		}

		// Color wheel picker is rendered last so it sits on top of everything
		// else (and dims the rest of the screen while open).
		renderPicker(g, mouseX, mouseY);
	}

	private void renderSettings(GuiGraphics g, int mx, int my) {
		SearchConfig cfg = ConfigManager.get();
		int cx = panelX + 12;
		int cy = panelY + TITLE_H + TAB_H + 6;
		int row = SETTINGS_ROW_H;

		drawToggleRow(g, cx, cy + row * 0, mx, my, "Module enabled", cfg.enabled);
		drawToggleRow(g, cx, cy + row * 1, mx, my, "Tracers (lines)", cfg.tracers);
		drawToggleRow(g, cx, cy + row * 2, mx, my, "Outline boxes",  cfg.boxes);
		drawToggleRow(g, cx, cy + row * 3, mx, my, "X-Ray (through walls)", cfg.xray);
		drawToggleRow(g, cx, cy + row * 4, mx, my, "Auto Miner (B)", cfg.autoMine);

		// Expand/collapse arrow next to "Auto Miner". Click handled in handleSettingsClick.
		int arrowX = panelX + W - 24;
		int arrowY = cy + row * 4 + 2;
		boolean arrowHover = inside(mx, my, arrowX - 2, arrowY - 2, 16, 14);
		String arrow = cfg.autoMineMenuExpanded ? "v" : ">";
		g.fill(arrowX - 2, arrowY - 2, arrowX + 14, arrowY + 12,
				arrowHover ? 0xFF3060A0 : 0xFF202028);
		g.drawString(this.font, arrow, arrowX + 4, arrowY + 1, TEXT_PRIMARY, false);

		if (cfg.autoMineMenuExpanded) {
			int subStartY = cy + row * SETTINGS_TOGGLE_COUNT;
			int speedY = subStartY;
			g.drawString(this.font, "  Speed: " + speedPresetName(cfg.autoMineSpeedPreset),
					cx + 4, speedY + 3, TEXT_PRIMARY, false);
			int subToggleY1 = subStartY + row;
			int subToggleY2 = subStartY + row * 2;
			drawToggleRow(g, cx + 8, subToggleY1, mx, my, "Full inventory tool swap", cfg.autoMineUseFullInventory);
			drawToggleRow(g, cx + 8, subToggleY2, mx, my, "Per-block tool", cfg.autoMinePerBlockTool);
		}

		String limitTxt = cfg.limit > 0 ? ("Limit: " + cfg.limit) : "Limit: UNLIMITED";
		g.drawString(this.font, limitTxt, cx, panelY + TITLE_H + TAB_H + limitSliderDy() - 12, TEXT_PRIMARY, false);

		int ubx = panelX + 12;
		int uby = panelY + TITLE_H + TAB_H + unlimitedDy();
		int ubw = (W - 24);
		int ubh = 16;
		boolean ubHover = inside(mx, my, ubx, uby, ubw, ubh);
		int ubBg = (cfg.limit < 0) ? 0xFF44AA44 : (ubHover ? 0xFF606078 : 0xFF404048);
		g.fill(ubx, uby, ubx + ubw, uby + ubh, ubBg);
		String s = cfg.limit < 0 ? "REMOVE LIMIT (active)" : "REMOVE LIMIT";
		int sw = this.font.width(s);
		g.drawString(this.font, s, ubx + (ubw - sw) / 2, uby + 4, TEXT_PRIMARY, false);

		int hy = panelY + TITLE_H + TAB_H + scanRadiusLabelDy();
		g.drawString(this.font, "Scan radius: " + cfg.scanRadius + " chunks",
				cx, hy, TEXT_PRIMARY, false);
		// Scan radius slider rendered by addRenderableWidget.
		g.drawString(this.font, "Selected: " + cfg.selectedBlocks.size() + " blocks, "
						+ cfg.selectedEntities.size() + " entities",
				cx, panelY + TITLE_H + TAB_H + selectedStatusDy(), TEXT_SECONDARY, false);
	}

	private static String speedPresetName(int preset) {
		return switch (preset) {
			case 0 -> "Very slow";
			case 1 -> "Slow";
			case 2 -> "Normal";
			case 3 -> "Fast";
			case 4 -> "Very fast";
			default -> "?";
		};
	}

	private void drawToggleRow(GuiGraphics g, int x, int y, int mx, int my,
								String label, boolean value) {
		boolean hover = inside(mx, my, x, y, W - 24, 14);
		g.fill(x, y + 2, x + 10, y + 12, value ? CHECK_ON : CHECK_OFF);
		g.fill(x + 1, y + 3, x + 9, y + 11, value ? 0xFF77FF77 : 0xFF1A1A22);
		g.drawString(this.font, label, x + 14, y + 3,
				hover ? 0xFFFFFFAA : TEXT_PRIMARY, false);
	}

	private void renderList(GuiGraphics g, int mx, int my) {
		int x0 = panelX + 4;
		int y0 = panelY + TITLE_H + TAB_H + 22;
		int x1 = panelX + W - 4;
		int y1 = panelY + panelH() - 14;
		g.fill(x0, y0, x1, y1, 0xFF14141A);
		Set<String> sel = activeSelection();

		int rowsVisible = (y1 - y0) / ROW_H;
		int total = filtered.size();
		int maxScroll = Math.max(0, total - rowsVisible);
		if (listScroll > maxScroll) listScroll = maxScroll;
		if (listScroll < 0) listScroll = 0;

		g.enableScissor(x0, y0, x1, y1);
		for (int i = 0; i < rowsVisible && (i + listScroll) < total; i++) {
			Item item = filtered.get(i + listScroll);
			int ry = y0 + i * ROW_H;
			boolean hover = inside(mx, my, x0, ry, x1 - x0, ROW_H);
			if (hover) g.fill(x0, ry, x1, ry + ROW_H, 0xFF242430);
			boolean on = sel != null && sel.contains(item.id());
			g.fill(x0 + 4, ry + 2, x0 + 14, ry + 12, on ? CHECK_ON : CHECK_OFF);
			g.fill(x0 + 5, ry + 3, x0 + 13, ry + 11, on ? 0xFF66FF66 : 0xFF1A1A22);
			String label = item.displayName().isEmpty() ? item.id() : (item.displayName() + "  (" + item.id() + ")");
			int maxW = x1 - (x0 + 18) - 6;
			while (this.font.width(label) > maxW && label.length() > 4) {
				label = label.substring(0, label.length() - 2);
			}
			g.drawString(this.font, label, x0 + 18, ry + 3, TEXT_PRIMARY, false);
		}
		g.disableScissor();

		// Scrollbar — 10px wide so clicks land reliably; click anywhere on the
		// track jumps the thumb there and starts a drag.
		if (maxScroll > 0) {
			drawScrollbar(g, x1 - 10, y0, x1, y1, rowsVisible, total, listScroll, maxScroll, mx, my);
		}

		int sy = panelY + panelH() - 12;
		String info = "selected " + (sel == null ? 0 : sel.size()) + "  |  showing " + total
				+ (tab == Tab.BLOCKS ? " blocks" : " entities");
		g.drawString(this.font, info, panelX + 6, sy, TEXT_SECONDARY, false);
	}

	/**
	 * SELECTED tab layout: two stacked panes — BLOCKS on top, ENTITIES on bottom,
	 * each with its own header, scrollbar, and click-to-remove rows.
	 */
	private void renderSelected(GuiGraphics g, int mx, int my) {
		SearchConfig cfg = ConfigManager.get();
		int contentTop = panelY + TITLE_H + TAB_H + 4;
		int contentBottom = panelY + panelH() - 4;
		int contentHeight = contentBottom - contentTop;
		int headerH = 12;
		int halfH = contentHeight / 2;

		int bTop = contentTop;
		int bBottom = contentTop + halfH - 2;
		drawSelectedSection(g, mx, my,
				"BLOCKS (" + cfg.selectedBlocks.size() + ")",
				bTop, bBottom, headerH,
				toItems(cfg.selectedBlocks, blockById),
				cfg.blockColorOverrides,
				selectedBlocksScroll,
				/* isBlockSection */ true);

		int eTop = bBottom + 4;
		int eBottom = contentBottom;
		drawSelectedSection(g, mx, my,
				"ENTITIES (" + cfg.selectedEntities.size() + ")",
				eTop, eBottom, headerH,
				toItems(cfg.selectedEntities, entityById),
				cfg.entityColorOverrides,
				selectedEntitiesScroll,
				/* isBlockSection */ false);
	}

	/** Materialize the selection-set into Items (sorted by id for stable display). */
	private List<Item> toItems(Set<String> ids, Map<String, Item> registry) {
		List<Item> items = new ArrayList<>(ids.size());
		for (String id : ids) {
			Item it = registry.get(id);
			items.add(it != null ? it : new Item(id, ""));
		}
		items.sort(Comparator.comparing(Item::id));
		return items;
	}

	private void drawSelectedSection(GuiGraphics g, int mx, int my,
									 String header, int top, int bottom, int headerH,
									 List<Item> items, Map<String, Integer> colorOverrides,
									 int scroll, boolean isBlockSection) {
		int x0 = panelX + 4;
		int x1 = panelX + W - 4;
		g.fill(x0, top, x1, top + headerH, 0xFF202030);
		g.drawString(this.font, header, x0 + 4, top + 2, TEXT_PRIMARY, false);

		int listTop = top + headerH + 1;
		int listBottom = bottom;
		g.fill(x0, listTop, x1, listBottom, SECTION_BG);

		int rowsVisible = Math.max(1, (listBottom - listTop) / ROW_H);
		int total = items.size();
		int maxScroll = Math.max(0, total - rowsVisible);
		if (scroll > maxScroll) scroll = maxScroll;
		if (scroll < 0) scroll = 0;

		g.enableScissor(x0, listTop, x1, listBottom);
		for (int i = 0; i < rowsVisible && (i + scroll) < total; i++) {
			Item item = items.get(i + scroll);
			int ry = listTop + i * ROW_H;
			boolean rowHover = inside(mx, my, x0 + 28, ry, x1 - x0 - 28, ROW_H);
			if (rowHover) g.fill(x0 + 28, ry, x1, ry + ROW_H, 0xFF242430);

			boolean xHover = inside(mx, my, x0 + 4, ry + 2, 10, 10);
			int xBg = xHover ? X_BTN_HOVER : X_BTN;
			g.fill(x0 + 4, ry + 2, x0 + 14, ry + 12, xBg);
			int xw = this.font.width("x");
			g.drawString(this.font, "x", x0 + 4 + (10 - xw) / 2, ry + 3, TEXT_PRIMARY, false);

			// Color swatch — current effective color for this id; click to cycle palette.
			int swatchX = x0 + 16;
			int swatchY = ry + 2;
			int swatchW = 10;
			int swatchH = 10;
			int swatchColor = effectiveSwatchColor(item.id(), colorOverrides);
			boolean swatchHover = inside(mx, my, swatchX, swatchY, swatchW, swatchH);
			g.fill(swatchX - 1, swatchY - 1, swatchX + swatchW + 1, swatchY + swatchH + 1,
					swatchHover ? 0xFFCCCCCC : 0xFF000000);
			g.fill(swatchX, swatchY, swatchX + swatchW, swatchY + swatchH, swatchColor);

			String label = item.displayName().isEmpty() ? item.id() : (item.displayName() + "  (" + item.id() + ")");
			int maxW = x1 - (x0 + 32) - 6;
			while (this.font.width(label) > maxW && label.length() > 4) {
				label = label.substring(0, label.length() - 2);
			}
			g.drawString(this.font, label, x0 + 32, ry + 3, TEXT_PRIMARY, false);
		}
		g.disableScissor();

		if (maxScroll > 0) {
			drawScrollbar(g, x1 - 10, listTop, x1, listBottom, rowsVisible, total, scroll, maxScroll, mx, my);
		}

		if (total == 0) {
			g.drawString(this.font, "<empty>", x0 + 6, listTop + 4, TEXT_SECONDARY, false);
		}

		if (isBlockSection) selectedBlocksScroll = scroll;
		else selectedEntitiesScroll = scroll;
	}

	/** Common scrollbar render. Geometry must match {@link #scrollbarThumbBounds}
	 *  exactly because the click handlers reconstruct hit-boxes from those metrics. */
	private void drawScrollbar(GuiGraphics g, int sbX, int y0, int x1, int y1,
								int rowsVisible, int total, int scroll, int maxScroll,
								int mx, int my) {
		int sbW = x1 - sbX;
		int sbH = (y1 - y0);
		int trackBg = 0xFF202028;
		g.fill(sbX, y0, x1, y1, trackBg);
		int thumbH = Math.max(12, sbH * rowsVisible / total);
		int thumbY = y0 + (sbH - thumbH) * scroll / maxScroll;
		boolean thumbHover = inside(mx, my, sbX, thumbY, sbW, thumbH);
		int thumbColor = thumbHover || activeScrollbar >= 0 ? 0xFF80A0E0 : 0xFF6080C0;
		g.fill(sbX, thumbY, x1, thumbY + thumbH, thumbColor);
	}

	/** Compute thumb bounds for a scrollbar so click-tests in mouseClicked don't
	 *  reimplement the geometry. */
	private static int[] scrollbarThumbBounds(int y0, int y1, int rowsVisible,
											  int total, int scroll, int maxScroll) {
		if (maxScroll <= 0) return null;
		int sbH = y1 - y0;
		int thumbH = Math.max(12, sbH * rowsVisible / total);
		int thumbY = y0 + (sbH - thumbH) * scroll / maxScroll;
		return new int[]{thumbY, thumbH};
	}

	/** What color should the swatch display? Falls back to the deterministic hash
	 *  color when there is no override. */
	private int effectiveSwatchColor(String id, Map<String, Integer> overrides) {
		Integer override = overrides == null ? null : overrides.get(id);
		if (override != null) return 0xFF000000 | (override & 0xFFFFFF);
		float[] rgb = ru.searchmod.client.scan.SearchScanner.colorForId(id);
		int r = (int) (rgb[0] * 255) & 0xFF;
		int gg = (int) (rgb[1] * 255) & 0xFF;
		int b = (int) (rgb[2] * 255) & 0xFF;
		return 0xFF000000 | (r << 16) | (gg << 8) | b;
	}

	/* ===== color wheel picker helpers ===== */

	/** Lazy-build the HSV wheel texture and register it with the texture manager.
	 *  Idempotent — subsequent calls are a no-op once {@link #wheelTexture} has
	 *  been initialized. Pixels outside the circle are alpha=0 so the picker has
	 *  no visible square background (just the donut), exactly like the reference
	 *  palette image. Edge pixels are anti-aliased by linearly fading alpha within
	 *  one texel of the boundary so the wheel reads as a smooth circle even at
	 *  the relatively low texture resolution. */
	private static void ensureWheelTexture() {
		if (wheelTexture != null) return;
		NativeImage img = new NativeImage(NativeImage.Format.RGBA, WHEEL_TEX_SIZE, WHEEL_TEX_SIZE, false);
		double cx = (WHEEL_TEX_SIZE - 1) / 2.0;
		double cy = (WHEEL_TEX_SIZE - 1) / 2.0;
		double rMax = WHEEL_TEX_SIZE / 2.0 - 0.5;
		for (int y = 0; y < WHEEL_TEX_SIZE; y++) {
			for (int x = 0; x < WHEEL_TEX_SIZE; x++) {
				double dx = x - cx;
				double dy = y - cy;
				double dist = Math.sqrt(dx * dx + dy * dy);
				if (dist > rMax + 0.5) {
					img.setPixelABGR(x, y, 0);
					continue;
				}
				double angle = Math.atan2(dy, dx);
				double hue = (angle + Math.PI / 2.0) / (Math.PI * 2.0);
				if (hue < 0) hue += 1.0;
				if (hue >= 1.0) hue -= 1.0;
				double sat = Math.min(1.0, dist / rMax);
				int rgb = java.awt.Color.HSBtoRGB((float) hue, (float) sat, 1.0f);
				int r = (rgb >> 16) & 0xFF;
				int g = (rgb >> 8) & 0xFF;
				int b = rgb & 0xFF;
				int alpha = 0xFF;
				double edge = rMax - dist;
				if (edge < 1.0) {
					double a = (edge + 0.5);
					if (a < 0) a = 0;
					if (a > 1) a = 1;
					alpha = (int) Math.round(255.0 * a);
				}
				// NativeImage RGBA format stores pixels in ABGR little-endian order.
				int abgr = (alpha << 24) | (b << 16) | (g << 8) | r;
				img.setPixelABGR(x, y, abgr);
			}
		}
		DynamicTexture tex = new DynamicTexture(() -> "searchmod_color_wheel", img);
		ResourceLocation loc = ResourceLocation.fromNamespaceAndPath(SearchMod.MOD_ID, "color_wheel");
		Minecraft.getInstance().getTextureManager().register(loc, tex);
		wheelTexture = tex;
		wheelTextureLoc = loc;
	}

	/** Open the color wheel picker against the given id + override map. The picker
	 *  is centered on the current screen so it works regardless of where the user
	 *  has dragged the main panel. */
	private void openPicker(String id, Map<String, Integer> overrides) {
		pickerTargetId = id;
		pickerOverrides = overrides;
		pickerCx = this.width / 2;
		pickerCy = this.height / 2;
		pickerDragging = false;
		ensureWheelTexture();
	}

	private void closePicker() {
		pickerTargetId = null;
		pickerOverrides = null;
		pickerDragging = false;
	}

	/** Render the color wheel picker as a modal overlay. The whole screen is
	 *  dimmed slightly so the picker reads as a foreground element while the
	 *  panel underneath stays visible for context. The wheel itself is alpha-
	 *  premultiplied so the area outside the donut shows the dimmed background
	 *  (no square block behind the circle). */
	private void renderPicker(GuiGraphics g, int mx, int my) {
		if (pickerTargetId == null) return;
		// Dim background.
		g.fill(0, 0, this.width, this.height, 0xA0000000);

		int x = pickerCx - PICKER_RADIUS;
		int y = pickerCy - PICKER_RADIUS;
		int size = PICKER_RADIUS * 2;
		if (wheelTextureLoc != null) {
			g.blit(RenderPipelines.GUI_TEXTURED, wheelTextureLoc,
					x, y, 0f, 0f, size, size, size, size);
		}

		// Selected-color marker — only shown if an override is set. Position the
		// marker at (hue, sat) inside the wheel. Without an override we leave the
		// wheel unannotated; that visually communicates "AUTO / no override".
		if (pickerOverrides != null) {
			Integer ovr = pickerOverrides.get(pickerTargetId);
			if (ovr != null) {
				int rgb = ovr & 0xFFFFFF;
				float[] hsb = java.awt.Color.RGBtoHSB(
						(rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF, null);
				double angle = hsb[0] * Math.PI * 2.0 - Math.PI / 2.0;
				double r = hsb[1] * PICKER_RADIUS;
				int mxPos = (int) Math.round(pickerCx + r * Math.cos(angle));
				int myPos = (int) Math.round(pickerCy + r * Math.sin(angle));
				drawMarker(g, mxPos, myPos);
			}
		}

		// Title text above the wheel.
		String title = "Color: " + pickerTargetId;
		int tw = this.font.width(title);
		int titleY = pickerCy - PICKER_RADIUS - 16;
		g.fill(pickerCx - tw / 2 - 4, titleY - 2, pickerCx + tw / 2 + 4, titleY + 10, 0xCC000000);
		g.drawString(this.font, title, pickerCx - tw / 2, titleY, TEXT_PRIMARY, false);

		// AUTO button — clears the override and returns to the deterministic
		// per-id color. Positioned below the wheel.
		int btnW = 60, btnH = 16;
		int btnX = pickerCx - btnW / 2;
		int btnY = pickerCy + PICKER_RADIUS + 8;
		boolean btnHover = inside(mx, my, btnX, btnY, btnW, btnH);
		g.fill(btnX, btnY, btnX + btnW, btnY + btnH, btnHover ? 0xFF3060A0 : 0xFF202028);
		g.fill(btnX, btnY, btnX + btnW, btnY + 1, 0xFF80A0E0);
		g.fill(btnX, btnY + btnH - 1, btnX + btnW, btnY + btnH, 0xFF80A0E0);
		g.fill(btnX, btnY, btnX + 1, btnY + btnH, 0xFF80A0E0);
		g.fill(btnX + btnW - 1, btnY, btnX + btnW, btnY + btnH, 0xFF80A0E0);
		int aw = this.font.width("AUTO");
		g.drawString(this.font, "AUTO", btnX + (btnW - aw) / 2, btnY + 4, TEXT_PRIMARY, false);

		// Hint text below the AUTO button.
		String hint = "Click outside or press ESC to close";
		int hw = this.font.width(hint);
		int hy = btnY + btnH + 6;
		g.drawString(this.font, hint, pickerCx - hw / 2, hy, TEXT_SECONDARY, false);
	}

	/** Draw a small white-on-black ring at (cx, cy) for the picker's selected-
	 *  color marker. Six pixels across, with a 1px black border so it stays
	 *  legible on both the bright outer edge and the white center of the wheel. */
	private static void drawMarker(GuiGraphics g, int cx, int cy) {
		int x0 = cx - 3, y0 = cy - 3;
		int x1 = cx + 3, y1 = cy + 3;
		// Outer black ring.
		g.fill(x0 - 1, y0 - 1, x1 + 1, y0, 0xFF000000);
		g.fill(x0 - 1, y1, x1 + 1, y1 + 1, 0xFF000000);
		g.fill(x0 - 1, y0, x0, y1, 0xFF000000);
		g.fill(x1, y0, x1 + 1, y1, 0xFF000000);
		// Inner white ring.
		g.fill(x0, y0, x1, y0 + 1, 0xFFFFFFFF);
		g.fill(x0, y1 - 1, x1, y1, 0xFFFFFFFF);
		g.fill(x0, y0, x0 + 1, y1, 0xFFFFFFFF);
		g.fill(x1 - 1, y0, x1, y1, 0xFFFFFFFF);
	}

	/** Translate a screen click inside the wheel into an HSV color, write it
	 *  back to the override map, and ConfigManager.save. Returns {@code true} if
	 *  the click was inside the wheel (in which case the caller should consume
	 *  the click), {@code false} otherwise. */
	private boolean applyPickerSample(double mx, double my) {
		if (pickerTargetId == null || pickerOverrides == null) return false;
		double dx = mx - pickerCx;
		double dy = my - pickerCy;
		double dist = Math.sqrt(dx * dx + dy * dy);
		if (dist > PICKER_RADIUS) return false;
		double angle = Math.atan2(dy, dx);
		double hue = (angle + Math.PI / 2.0) / (Math.PI * 2.0);
		if (hue < 0) hue += 1.0;
		if (hue >= 1.0) hue -= 1.0;
		double sat = Math.min(1.0, dist / PICKER_RADIUS);
		int rgb = java.awt.Color.HSBtoRGB((float) hue, (float) sat, 1.0f) & 0xFFFFFF;
		pickerOverrides.put(pickerTargetId, rgb);
		ConfigManager.save();
		return true;
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent ev, boolean dblClick) {
		double mx = ev.x();
		double my = ev.y();

		// Picker is modal: while open it consumes ALL clicks. AUTO clears the
		// override; clicking the wheel picks a color and starts a drag-pick;
		// anything else (background, outside both wheel and AUTO) closes the
		// picker so the user can dismiss it without ESC.
		if (pickerTargetId != null) {
			int btnW = 60, btnH = 16;
			int btnX = pickerCx - btnW / 2;
			int btnY = pickerCy + PICKER_RADIUS + 8;
			if (inside((int) mx, (int) my, btnX, btnY, btnW, btnH)) {
				if (pickerOverrides != null) pickerOverrides.remove(pickerTargetId);
				ConfigManager.save();
				closePicker();
				return true;
			}
			if (applyPickerSample(mx, my)) {
				pickerDragging = true;
				return true;
			}
			closePicker();
			return true;
		}

		// Close X
		if (inside((int) mx, (int) my, panelX + W - 14, panelY + 2, 12, 12)) {
			this.onClose();
			return true;
		}

		// Title bar -> drag
		if (inside((int) mx, (int) my, panelX, panelY, W - 16, TITLE_H)) {
			dragging = true;
			dragOffX = (int) mx - panelX;
			dragOffY = (int) my - panelY;
			return true;
		}

		// Tab strip
		if (my >= panelY + TITLE_H && my < panelY + TITLE_H + TAB_H
				&& mx >= panelX && mx < panelX + W) {
			Tab[] tabs = Tab.values();
			int tabCount = tabs.length;
			int tabW = W / tabCount;
			int idx = (int) ((mx - panelX) / tabW);
			if (idx < 0) idx = 0;
			if (idx >= tabCount) idx = tabCount - 1;
			tab = tabs[idx];
			refreshFilter();
			updateWidgetVisibility();
			return true;
		}

		// Scrollbar drag-start before any per-tab handling so the user can grab the
		// scrollbar even if the click also happens to overlap a row.
		if (tab == Tab.BLOCKS || tab == Tab.ENTITIES) {
			if (tryStartScrollbarDrag(0, (int) mx, (int) my)) return true;
		} else if (tab == Tab.SELECTED) {
			if (tryStartScrollbarDrag(1, (int) mx, (int) my)) return true;
			if (tryStartScrollbarDrag(2, (int) mx, (int) my)) return true;
		}

		if (tab == Tab.SETTINGS) {
			// Sliders first as an explicit safety net: route the click straight
			// into the slider widget AND mark it as the focused element so the
			// follow-up mouseDragged ticks reach it. Without this the limit /
			// scan-radius / speed sliders were occasionally "swallowed" by some
			// upstream handler and never registered the click.
			if (dispatchSliderClick(ev, mx, my)) return true;
			// Then our custom click handling (toggles, REMOVE LIMIT button,
			// automine sub-menu).
			if (handleSettingsClick((int) mx, (int) my)) return true;
			// Finally, regular Screen dispatch as a last resort (the standard
			// path that handles other built-in widgets).
			return super.mouseClicked(ev, dblClick);
		}
		if (tab == Tab.SELECTED) {
			if (handleSelectedClick((int) mx, (int) my)) return true;
			return super.mouseClicked(ev, dblClick);
		}

		// BLOCKS / ENTITIES list click
		int x0 = panelX + 4;
		int y0 = panelY + TITLE_H + TAB_H + 22;
		int x1 = panelX + W - 4;
		int y1 = panelY + panelH() - 14;
		if (mx >= x0 && mx < x1 && my >= y0 && my < y1) {
			int rowsVisible = (y1 - y0) / ROW_H;
			int row = (int) ((my - y0) / ROW_H);
			int idx = row + listScroll;
			if (row >= 0 && row < rowsVisible && idx >= 0 && idx < filtered.size()) {
				Item item = filtered.get(idx);
				Set<String> sel = activeSelection();
				if (sel != null) {
					if (sel.contains(item.id())) sel.remove(item.id());
					else sel.add(item.id());
					ConfigManager.save();
				}
				return true;
			}
		}

		return super.mouseClicked(ev, dblClick);
	}

	/** Hand the click straight to whichever slider widget it lands on, so the
	 *  three sliders (Limit, Scan radius, Speed) never get swallowed by anything
	 *  else in this screen's event chain. Also flags the slider as focused so the
	 *  subsequent {@code mouseDragged} ticks reach it. */
	private boolean dispatchSliderClick(MouseButtonEvent ev, double mx, double my) {
		AbstractSliderButton[] sliders = { limitSlider, scanRadiusSlider, speedSlider };
		for (AbstractSliderButton s : sliders) {
			if (s == null || !s.active || !s.visible) continue;
			if (!s.isMouseOver(mx, my)) continue;
			boolean handled = s.mouseClicked(ev, false);
			if (handled) {
				this.setFocused(s);
				return true;
			}
		}
		return false;
	}

	/** Probe the given scrollbar (kind = 0/1/2) for a thumb-hit and, if hit, capture
	 *  drag-offset and start tracking. Returns true if a drag was started or the
	 *  track was clicked for page-scroll. */
	private boolean tryStartScrollbarDrag(int kind, int mx, int my) {
		int[] box = scrollbarHitBox(kind);
		if (box == null) return false;
		int sbX = box[0];
		int y0 = box[1];
		int x1 = box[2];
		int y1 = box[3];
		int total = box[4];
		int rowsVisible = box[5];
		int scroll = box[6];
		int maxScroll = Math.max(0, total - rowsVisible);
		if (maxScroll <= 0) return false;
		if (mx < sbX || mx >= x1) return false;
		if (my < y0 || my >= y1) return false;
		int[] thumb = scrollbarThumbBounds(y0, y1, rowsVisible, total, scroll, maxScroll);
		if (thumb == null) return false;
		int thumbY = thumb[0];
		int thumbH = thumb[1];
		if (my >= thumbY && my < thumbY + thumbH) {
			activeScrollbar = kind;
			scrollbarDragYOffset = my - thumbY;
			return true;
		}
		// Click anywhere else on the track → snap the thumb so its centre is on
		// the cursor and immediately start a drag from there. That's how scrollbars
		// in browsers / OS chrome behave, and it makes the 10px-wide track usable
		// without having to chase a tiny moving thumb.
		int sbH = y1 - y0;
		int trackH = sbH - thumbH;
		if (trackH <= 0) return false;
		int newThumbRel = my - y0 - thumbH / 2;
		if (newThumbRel < 0) newThumbRel = 0;
		if (newThumbRel > trackH) newThumbRel = trackH;
		int newScroll = (int) Math.round((newThumbRel / (double) trackH) * maxScroll);
		setScroll(kind, newScroll);
		activeScrollbar = kind;
		scrollbarDragYOffset = thumbH / 2;
		return true;
	}

	/** Hit-box / metrics for a scrollbar by kind:
	 *  {sbX, y0, x1, y1, total, rowsVisible, scroll}. */
	private int[] scrollbarHitBox(int kind) {
		if (kind == 0) {
			int x0 = panelX + 4;
			int x1 = panelX + W - 4;
			int y0 = panelY + TITLE_H + TAB_H + 22;
			int y1 = panelY + panelH() - 14;
			int sbX = x1 - 10;
			int rowsVisible = (y1 - y0) / ROW_H;
			int total = filtered.size();
			return new int[]{sbX, y0, x1, y1, total, rowsVisible, listScroll};
		}
		SearchConfig cfg = ConfigManager.get();
		int contentTop = panelY + TITLE_H + TAB_H + 4;
		int contentBottom = panelY + panelH() - 4;
		int contentHeight = contentBottom - contentTop;
		int headerH = 12;
		int halfH = contentHeight / 2;
		int bTop = contentTop;
		int bBottom = contentTop + halfH - 2;
		int eTop = bBottom + 4;
		int eBottom = contentBottom;
		int x0 = panelX + 4;
		int x1 = panelX + W - 4;
		int sbX = x1 - 10;
		if (kind == 1) {
			int listTop = bTop + headerH + 1;
			int listBottom = bBottom;
			int rowsVisible = Math.max(1, (listBottom - listTop) / ROW_H);
			return new int[]{sbX, listTop, x1, listBottom,
					cfg.selectedBlocks.size(), rowsVisible, selectedBlocksScroll};
		} else if (kind == 2) {
			int listTop = eTop + headerH + 1;
			int listBottom = eBottom;
			int rowsVisible = Math.max(1, (listBottom - listTop) / ROW_H);
			return new int[]{sbX, listTop, x1, listBottom,
					cfg.selectedEntities.size(), rowsVisible, selectedEntitiesScroll};
		}
		return null;
	}

	private void setScroll(int kind, int newScroll) {
		int[] box = scrollbarHitBox(kind);
		if (box == null) return;
		int total = box[4];
		int rowsVisible = box[5];
		int max = Math.max(0, total - rowsVisible);
		if (newScroll < 0) newScroll = 0;
		if (newScroll > max) newScroll = max;
		switch (kind) {
			case 0 -> listScroll = newScroll;
			case 1 -> selectedBlocksScroll = newScroll;
			case 2 -> selectedEntitiesScroll = newScroll;
			default -> {}
		}
	}

	private boolean handleSettingsClick(int mx, int my) {
		SearchConfig cfg = ConfigManager.get();
		int cx = panelX + 12;
		int cy = panelY + TITLE_H + TAB_H + 6;
		int row = SETTINGS_ROW_H;
		if (inside(mx, my, cx, cy + row * 0, W - 24, 14)) {
			cfg.enabled = !cfg.enabled;
			ConfigManager.save();
			return true;
		}
		if (inside(mx, my, cx, cy + row * 1, W - 24, 14)) {
			cfg.tracers = !cfg.tracers;
			ConfigManager.save();
			return true;
		}
		if (inside(mx, my, cx, cy + row * 2, W - 24, 14)) {
			cfg.boxes = !cfg.boxes;
			ConfigManager.save();
			return true;
		}
		if (inside(mx, my, cx, cy + row * 3, W - 24, 14)) {
			cfg.xray = !cfg.xray;
			ConfigManager.save();
			return true;
		}
		int arrowX = panelX + W - 24;
		int arrowY = cy + row * 4 + 2;
		if (inside(mx, my, arrowX - 2, arrowY - 2, 16, 14)) {
			cfg.autoMineMenuExpanded = !cfg.autoMineMenuExpanded;
			ConfigManager.save();
			// Re-clamp panel position so the (now taller/shorter) panel still fits.
			panelY = clampY(panelY);
			repositionWidgets();
			updateWidgetVisibility();
			return true;
		}
		if (inside(mx, my, cx, cy + row * 4, W - 28, 14)) {
			cfg.autoMine = !cfg.autoMine;
			ConfigManager.save();
			return true;
		}
		if (cfg.autoMineMenuExpanded) {
			int subStartY = cy + row * SETTINGS_TOGGLE_COUNT;
			int subToggleY1 = subStartY + row;
			int subToggleY2 = subStartY + row * 2;
			if (inside(mx, my, cx + 8, subToggleY1, W - 32, 14)) {
				cfg.autoMineUseFullInventory = !cfg.autoMineUseFullInventory;
				ConfigManager.save();
				return true;
			}
			if (inside(mx, my, cx + 8, subToggleY2, W - 32, 14)) {
				cfg.autoMinePerBlockTool = !cfg.autoMinePerBlockTool;
				ConfigManager.save();
				return true;
			}
		}
		int ubx = panelX + 12;
		int uby = panelY + TITLE_H + TAB_H + unlimitedDy();
		int ubw = (W - 24);
		int ubh = 16;
		if (inside(mx, my, ubx, uby, ubw, ubh)) {
			cfg.limit = (cfg.limit < 0) ? 64 : -1;
			if (cfg.limit > 0) limitSlider.setFromValue(cfg.limit);
			ConfigManager.save();
			return true;
		}
		return false;
	}

	/** Click handling for SELECTED tab. The X button (left) removes the row, the
	 *  color swatch opens the HSV color wheel picker; clicking anywhere else on
	 *  the row also removes it. */
	private boolean handleSelectedClick(int mx, int my) {
		SearchConfig cfg = ConfigManager.get();
		int contentTop = panelY + TITLE_H + TAB_H + 4;
		int contentBottom = panelY + panelH() - 4;
		int contentHeight = contentBottom - contentTop;
		int headerH = 12;
		int halfH = contentHeight / 2;

		int bTop = contentTop;
		int bBottom = contentTop + halfH - 2;
		int eTop = bBottom + 4;
		int eBottom = contentBottom;

		List<Item> blocks = toItems(cfg.selectedBlocks, blockById);
		List<Item> entities = toItems(cfg.selectedEntities, entityById);

		if (clickSelectedSection(mx, my, bTop, bBottom, headerH, blocks,
				selectedBlocksScroll, cfg.selectedBlocks, cfg.blockColorOverrides)) {
			ConfigManager.save();
			return true;
		}
		if (clickSelectedSection(mx, my, eTop, eBottom, headerH, entities,
				selectedEntitiesScroll, cfg.selectedEntities, cfg.entityColorOverrides)) {
			ConfigManager.save();
			return true;
		}
		return false;
	}

	private boolean clickSelectedSection(int mx, int my, int top, int bottom, int headerH,
										 List<Item> items, int scroll, Set<String> target,
										 Map<String, Integer> overrides) {
		int x0 = panelX + 4;
		int x1 = panelX + W - 4;
		int listTop = top + headerH + 1;
		int listBottom = bottom;
		if (mx < x0 || mx >= x1 || my < listTop || my >= listBottom) return false;

		int rowsVisible = Math.max(1, (listBottom - listTop) / ROW_H);
		int row = (my - listTop) / ROW_H;
		int idx = row + scroll;
		if (row < 0 || row >= rowsVisible) return false;
		if (idx < 0 || idx >= items.size()) return false;
		Item item = items.get(idx);
		int ry = listTop + row * ROW_H;

		// X button click → remove.
		if (inside(mx, my, x0 + 4, ry + 2, 10, 10)) {
			target.remove(item.id());
			overrides.remove(item.id());
			return true;
		}
		// Color swatch click → open the HSV color wheel picker over the screen.
		// Picker writes back to {@code overrides} for this id, so the swatch is
		// effectively a "colour for this block / entity" affordance.
		int swatchX = x0 + 16;
		int swatchY = ry + 2;
		if (inside(mx, my, swatchX, swatchY, 10, 10)) {
			openPicker(item.id(), overrides);
			return true;
		}
		// Anywhere else on the row → remove.
		target.remove(item.id());
		overrides.remove(item.id());
		return true;
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent ev) {
		if (pickerDragging) {
			pickerDragging = false;
			return true;
		}
		if (dragging) {
			dragging = false;
			ConfigManager.get().guiX = panelX;
			ConfigManager.get().guiY = panelY;
			ConfigManager.save();
			return true;
		}
		if (activeScrollbar >= 0) {
			activeScrollbar = -1;
			return true;
		}
		return super.mouseReleased(ev);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent ev, double dx, double dy) {
		// While dragging inside the picker — continuously sample new colors.
		if (pickerDragging && pickerTargetId != null) {
			double pdx = ev.x() - pickerCx;
			double pdy = ev.y() - pickerCy;
			double pdist = Math.sqrt(pdx * pdx + pdy * pdy);
			if (pdist <= PICKER_RADIUS) {
				applyPickerSample(ev.x(), ev.y());
			} else {
				// Clamp to wheel edge so dragging beyond the circle still picks the
				// most-saturated colour along the cursor's direction — feels less
				// twitchy than freezing the color when the cursor leaves the wheel.
				double ang = Math.atan2(pdy, pdx);
				double ex = pickerCx + Math.cos(ang) * (PICKER_RADIUS - 0.5);
				double ey = pickerCy + Math.sin(ang) * (PICKER_RADIUS - 0.5);
				applyPickerSample(ex, ey);
			}
			return true;
		}
		if (dragging) {
			int newX = clampX((int) ev.x() - dragOffX);
			int newY = clampY((int) ev.y() - dragOffY);
			movePanel(newX - panelX, newY - panelY);
			return true;
		}
		if (activeScrollbar >= 0) {
			int[] box = scrollbarHitBox(activeScrollbar);
			if (box != null) {
				int y0 = box[1];
				int y1 = box[3];
				int total = box[4];
				int rowsVisible = box[5];
				int maxScroll = Math.max(0, total - rowsVisible);
				if (maxScroll > 0) {
					int sbH = y1 - y0;
					int thumbH = Math.max(12, sbH * rowsVisible / total);
					int newThumbY = (int) ev.y() - scrollbarDragYOffset;
					int trackH = sbH - thumbH;
					if (trackH <= 0) return true;
					int newThumbRel = newThumbY - y0;
					if (newThumbRel < 0) newThumbRel = 0;
					if (newThumbRel > trackH) newThumbRel = trackH;
					int newScroll = (int) Math.round((newThumbRel / (double) trackH) * maxScroll);
					setScroll(activeScrollbar, newScroll);
				}
			}
			return true;
		}
		return super.mouseDragged(ev, dx, dy);
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double sx, double sy) {
		if (tab == Tab.BLOCKS || tab == Tab.ENTITIES) {
			int x0 = panelX + 4;
			int y0 = panelY + TITLE_H + TAB_H + 22;
			int x1 = panelX + W - 4;
			int y1 = panelY + panelH() - 14;
			if (mx >= x0 && mx < x1 && my >= y0 && my < y1) {
				listScroll -= (int) Math.signum(sy) * 3;
				int rowsVisible = (y1 - y0) / ROW_H;
				int maxScroll = Math.max(0, filtered.size() - rowsVisible);
				if (listScroll < 0) listScroll = 0;
				if (listScroll > maxScroll) listScroll = maxScroll;
				return true;
			}
		} else if (tab == Tab.SELECTED) {
			SearchConfig cfg = ConfigManager.get();
			int contentTop = panelY + TITLE_H + TAB_H + 4;
			int contentBottom = panelY + panelH() - 4;
			int contentHeight = contentBottom - contentTop;
			int headerH = 12;
			int halfH = contentHeight / 2;
			int bTop = contentTop;
			int bBottom = contentTop + halfH - 2;
			int eTop = bBottom + 4;
			int eBottom = contentBottom;
			int x0 = panelX + 4;
			int x1 = panelX + W - 4;

			if (mx >= x0 && mx < x1 && my >= bTop + headerH + 1 && my < bBottom) {
				int rowsVisible = Math.max(1, (bBottom - bTop - headerH - 1) / ROW_H);
				int maxScroll = Math.max(0, cfg.selectedBlocks.size() - rowsVisible);
				selectedBlocksScroll -= (int) Math.signum(sy) * 3;
				if (selectedBlocksScroll < 0) selectedBlocksScroll = 0;
				if (selectedBlocksScroll > maxScroll) selectedBlocksScroll = maxScroll;
				return true;
			}
			if (mx >= x0 && mx < x1 && my >= eTop + headerH + 1 && my < eBottom) {
				int rowsVisible = Math.max(1, (eBottom - eTop - headerH - 1) / ROW_H);
				int maxScroll = Math.max(0, cfg.selectedEntities.size() - rowsVisible);
				selectedEntitiesScroll -= (int) Math.signum(sy) * 3;
				if (selectedEntitiesScroll < 0) selectedEntitiesScroll = 0;
				if (selectedEntitiesScroll > maxScroll) selectedEntitiesScroll = maxScroll;
				return true;
			}
		}
		return super.mouseScrolled(mx, my, sx, sy);
	}

	@Override
	public boolean keyPressed(KeyEvent ev) {
		// While the color picker is open, ESC closes the picker (not the whole
		// screen) so the user can dismiss the picker without losing their
		// position in the SELECTED list.
		if (pickerTargetId != null && ev.key() == InputConstants.KEY_ESCAPE) {
			closePicker();
			return true;
		}
		// Re-press the "open menu" key (default R) while the screen is open ⇒ close it.
		// Lets the user toggle the GUI with a single key without reaching for ESC.
		if (isOpenMenuKey(ev)) {
			this.onClose();
			return true;
		}
		return super.keyPressed(ev);
	}

	/** True if the keypress matches the user-configurable "open menu" keybind.
	 *  Uses {@link KeyMapping#matches(int, int)} so it works for rebinds and
	 *  scan-code-only keys (numpad, etc.) without us having to manually
	 *  reconstruct the {@code InputConstants.Key}. */
	private static boolean isOpenMenuKey(KeyEvent ev) {
		try {
			KeyMapping km = SearchModClient.getOpenMenuKey();
			if (km == null) return false;
			return km.matches(ev);
		} catch (Throwable t) {
			// Any unexpected lookup failure → not our key; fall through to default handling.
			return false;
		}
	}

	@Override
	public void onClose() {
		closePicker();
		ConfigManager.get().guiX = panelX;
		ConfigManager.get().guiY = panelY;
		ConfigManager.save();
		super.onClose();
	}

	private static boolean inside(int mx, int my, int x, int y, int w, int h) {
		return mx >= x && mx < x + w && my >= y && my < y + h;
	}

	/** Slider 1..16 controlling SearchConfig.scanRadius (chunks). */
	private static class ScanRadiusSlider extends AbstractSliderButton {
		private static final int MIN_CHUNKS = 1;
		private static final int MAX_CHUNKS = 16;

		ScanRadiusSlider(int x, int y, int width, int height, int currentChunks) {
			super(x, y, width, height, Component.literal("Chunks"),
					toSlider(currentChunks));
			updateMessage();
		}

		private static double toSlider(int v) {
			int c = Math.max(MIN_CHUNKS, Math.min(MAX_CHUNKS, v));
			return (c - MIN_CHUNKS) / (double) (MAX_CHUNKS - MIN_CHUNKS);
		}

		private static int fromSlider(double s) {
			int c = (int) Math.round(MIN_CHUNKS + s * (MAX_CHUNKS - MIN_CHUNKS));
			return Math.max(MIN_CHUNKS, Math.min(MAX_CHUNKS, c));
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.literal("Chunks: " + fromSlider(this.value)));
		}

		@Override
		protected void applyValue() {
			SearchConfig cfg = ConfigManager.get();
			cfg.scanRadius = fromSlider(this.value);
			ConfigManager.save();
		}
	}

	/** Slider 1..1000 controlling SearchConfig.limit. Disabled while limit==-1. */
	private static class LimitSlider extends AbstractSliderButton {
		LimitSlider(int x, int y, int width, int height, int currentLimit) {
			super(x, y, width, height, Component.literal("Limit"),
					currentLimit > 0 ? toSlider(currentLimit) : toSlider(64));
			updateMessage();
		}

		void setFromValue(int v) {
			this.value = toSlider(Math.max(1, Math.min(1000, v)));
			updateMessage();
		}

		private static double toSlider(int v) {
			return (Math.max(1, Math.min(1000, v)) - 1) / 999.0;
		}

		private static int fromSlider(double s) {
			return Math.max(1, Math.min(1000, (int) Math.round(1 + s * 999.0)));
		}

		@Override
		protected void updateMessage() {
			SearchConfig cfg = ConfigManager.get();
			String txt = (cfg.limit < 0) ? "Unlimited" : ("Limit: " + fromSlider(this.value));
			this.setMessage(Component.literal(txt));
		}

		@Override
		protected void applyValue() {
			SearchConfig cfg = ConfigManager.get();
			cfg.limit = fromSlider(this.value);
			ConfigManager.save();
		}
	}

	/** Slider 0..4 controlling SearchConfig.autoMineSpeedPreset. */
	private static class SpeedSlider extends AbstractSliderButton {
		SpeedSlider(int x, int y, int width, int height, int currentPreset) {
			super(x, y, width, height, Component.literal("Speed"),
					toSlider(currentPreset));
			updateMessage();
		}

		private static double toSlider(int v) {
			int c = Math.max(0, Math.min(4, v));
			return c / 4.0;
		}

		private static int fromSlider(double s) {
			int c = (int) Math.round(s * 4.0);
			return Math.max(0, Math.min(4, c));
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.literal(speedPresetName(fromSlider(this.value))));
		}

		@Override
		protected void applyValue() {
			SearchConfig cfg = ConfigManager.get();
			cfg.autoMineSpeedPreset = fromSlider(this.value);
			ConfigManager.save();
		}
	}
}
