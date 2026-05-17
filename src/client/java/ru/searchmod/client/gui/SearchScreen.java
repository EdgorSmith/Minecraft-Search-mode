package ru.searchmod.client.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;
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
 * <p>The {@code SELECTED} tab shows two stacked sections — BLOCKS on top, ENTITIES on
 * bottom — each listing only the items currently in the corresponding selection set.
 * Clicking a row removes it from the selection (quick toggle-off without searching).
 */
public class SearchScreen extends Screen {
	private static final int W = 260;
	private static final int H = 250;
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
	/** Number of toggle rows in the SETTINGS tab. */
	private static final int SETTINGS_TOGGLE_COUNT = 5;
	/**
	 * Offset (from top of content area = panelY + TITLE_H + TAB_H) of the limit slider.
	 * Leaves enough room for the toggle rows and a small gap for the "Limit:" label.
	 */
	private static final int SLIDER_DY = 6 + SETTINGS_ROW_H * SETTINGS_TOGGLE_COUNT + 14;
	/** Offset of the "REMOVE LIMIT" button (below the slider). */
	private static final int UNLIMITED_DY = SLIDER_DY + 24;
	/** Offset of the "Scan radius:" label. */
	private static final int SCAN_RADIUS_LABEL_DY = UNLIMITED_DY + 28;
	/** Offset of the scan-radius slider (right below its label). */
	private static final int SCAN_RADIUS_SLIDER_DY = SCAN_RADIUS_LABEL_DY + 10;
	/** Offset of the "Selected: X blocks, Y entities" status row. */
	private static final int SELECTED_STATUS_DY = SCAN_RADIUS_SLIDER_DY + 22;

	private int panelX;
	private int panelY;
	private Tab tab = Tab.BLOCKS;

	private boolean dragging = false;
	private int dragOffX;
	private int dragOffY;

	private EditBox searchBox;
	private LimitSlider limitSlider;
	private ScanRadiusSlider scanRadiusSlider;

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
				panelX + 12, panelY + TITLE_H + TAB_H + SLIDER_DY,
				W - 24, 18, cfg.limit);
		addRenderableWidget(limitSlider);

		scanRadiusSlider = new ScanRadiusSlider(
				panelX + 12, panelY + TITLE_H + TAB_H + SCAN_RADIUS_SLIDER_DY,
				W - 24, 14, cfg.scanRadius);
		addRenderableWidget(scanRadiusSlider);

		refreshFilter();
		updateWidgetVisibility();
	}

	private int clampX(int x) {
		return Math.max(0, Math.min(x, this.width - W));
	}

	private int clampY(int y) {
		return Math.max(0, Math.min(y, this.height - H));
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
	}

	private void movePanel(int dx, int dy) {
		panelX = clampX(panelX + dx);
		panelY = clampY(panelY + dy);
		searchBox.setX(panelX + 6);
		searchBox.setY(panelY + TITLE_H + TAB_H + 4);
		limitSlider.setX(panelX + 12);
		limitSlider.setY(panelY + TITLE_H + TAB_H + SLIDER_DY);
		scanRadiusSlider.setX(panelX + 12);
		scanRadiusSlider.setY(panelY + TITLE_H + TAB_H + SCAN_RADIUS_SLIDER_DY);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		super.render(g, mouseX, mouseY, partialTick);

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

		String limitTxt = cfg.limit > 0 ? ("Limit: " + cfg.limit) : "Limit: UNLIMITED";
		g.drawString(this.font, limitTxt, cx, panelY + TITLE_H + TAB_H + SLIDER_DY - 12, TEXT_PRIMARY, false);

		int ubx = panelX + 12;
		int uby = panelY + TITLE_H + TAB_H + UNLIMITED_DY;
		int ubw = (W - 24);
		int ubh = 16;
		boolean ubHover = inside(mx, my, ubx, uby, ubw, ubh);
		int ubBg = (cfg.limit < 0) ? 0xFF44AA44 : (ubHover ? 0xFF606078 : 0xFF404048);
		g.fill(ubx, uby, ubx + ubw, uby + ubh, ubBg);
		String s = cfg.limit < 0 ? "REMOVE LIMIT (active)" : "REMOVE LIMIT";
		int sw = this.font.width(s);
		g.drawString(this.font, s, ubx + (ubw - sw) / 2, uby + 4, TEXT_PRIMARY, false);

		int hy = panelY + TITLE_H + TAB_H + SCAN_RADIUS_LABEL_DY;
		g.drawString(this.font, "Scan radius: " + cfg.scanRadius + " chunks",
				cx, hy, TEXT_PRIMARY, false);
		// Slider itself is rendered by addRenderableWidget at SCAN_RADIUS_SLIDER_DY.
		g.drawString(this.font, "Selected: " + cfg.selectedBlocks.size() + " blocks, "
						+ cfg.selectedEntities.size() + " entities",
				cx, panelY + TITLE_H + TAB_H + SELECTED_STATUS_DY, TEXT_SECONDARY, false);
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
		int y1 = panelY + H - 4;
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
			int maxW = x1 - (x0 + 18) - 4;
			while (this.font.width(label) > maxW && label.length() > 4) {
				label = label.substring(0, label.length() - 2);
			}
			g.drawString(this.font, label, x0 + 18, ry + 3, TEXT_PRIMARY, false);
		}
		g.disableScissor();

		if (maxScroll > 0) {
			int sbX = x1 - 3;
			int sbH = (y1 - y0);
			g.fill(sbX, y0, sbX + 3, y1, 0xFF202028);
			int thumbH = Math.max(10, sbH * rowsVisible / total);
			int thumbY = y0 + (sbH - thumbH) * listScroll / maxScroll;
			g.fill(sbX, thumbY, sbX + 3, thumbY + thumbH, 0xFF6080C0);
		}

		int sy = y1 - 10;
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
		int contentBottom = panelY + H - 4;
		int contentHeight = contentBottom - contentTop;
		int headerH = 12;
		int halfH = contentHeight / 2;

		// BLOCKS section (top)
		int bTop = contentTop;
		int bBottom = contentTop + halfH - 2;
		drawSelectedSection(g, mx, my,
				"BLOCKS (" + cfg.selectedBlocks.size() + ")",
				bTop, bBottom, headerH,
				toItems(cfg.selectedBlocks, blockById),
				selectedBlocksScroll);

		// ENTITIES section (bottom)
		int eTop = bBottom + 4;
		int eBottom = contentBottom;
		drawSelectedSection(g, mx, my,
				"ENTITIES (" + cfg.selectedEntities.size() + ")",
				eTop, eBottom, headerH,
				toItems(cfg.selectedEntities, entityById),
				selectedEntitiesScroll);
	}

	/** Materialize the selection-set into Items (preserve insertion order is fine
	 *  since the set is a HashSet — we sort by id for stable display). */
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
									 List<Item> items, int scroll) {
		int x0 = panelX + 4;
		int x1 = panelX + W - 4;
		// Header
		g.fill(x0, top, x1, top + headerH, 0xFF202030);
		g.drawString(this.font, header, x0 + 4, top + 2, TEXT_PRIMARY, false);

		// List area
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
			boolean rowHover = inside(mx, my, x0, ry, x1 - x0, ROW_H);
			if (rowHover) g.fill(x0, ry, x1, ry + ROW_H, 0xFF242430);

			// "X" remove button on the left
			boolean xHover = inside(mx, my, x0 + 4, ry + 2, 10, 10);
			int xBg = xHover ? X_BTN_HOVER : X_BTN;
			g.fill(x0 + 4, ry + 2, x0 + 14, ry + 12, xBg);
			int xw = this.font.width("x");
			g.drawString(this.font, "x", x0 + 4 + (10 - xw) / 2, ry + 3, TEXT_PRIMARY, false);

			String label = item.displayName().isEmpty() ? item.id() : (item.displayName() + "  (" + item.id() + ")");
			int maxW = x1 - (x0 + 18) - 4;
			while (this.font.width(label) > maxW && label.length() > 4) {
				label = label.substring(0, label.length() - 2);
			}
			g.drawString(this.font, label, x0 + 18, ry + 3, TEXT_PRIMARY, false);
		}
		g.disableScissor();

		if (maxScroll > 0) {
			int sbX = x1 - 3;
			int sbH = (listBottom - listTop);
			g.fill(sbX, listTop, sbX + 3, listBottom, 0xFF202028);
			int thumbH = Math.max(10, sbH * rowsVisible / total);
			int thumbY = listTop + (sbH - thumbH) * scroll / maxScroll;
			g.fill(sbX, thumbY, sbX + 3, thumbY + thumbH, 0xFF6080C0);
		}

		if (total == 0) {
			g.drawString(this.font, "<empty>", x0 + 6, listTop + 4, TEXT_SECONDARY, false);
		}

		// Persist clamped scroll back to the appropriate field.
		if (header.startsWith("BLOCKS")) selectedBlocksScroll = scroll;
		else selectedEntitiesScroll = scroll;
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent ev, boolean dblClick) {
		double mx = ev.x();
		double my = ev.y();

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

		if (tab == Tab.SETTINGS) {
			return handleSettingsClick((int) mx, (int) my);
		}
		if (tab == Tab.SELECTED) {
			return handleSelectedClick((int) mx, (int) my);
		}

		// BLOCKS / ENTITIES list click
		int x0 = panelX + 4;
		int y0 = panelY + TITLE_H + TAB_H + 22;
		int x1 = panelX + W - 4;
		int y1 = panelY + H - 4;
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
		if (inside(mx, my, cx, cy + row * 4, W - 24, 14)) {
			cfg.autoMine = !cfg.autoMine;
			ConfigManager.save();
			return true;
		}
		int ubx = panelX + 12;
		int uby = panelY + TITLE_H + TAB_H + UNLIMITED_DY;
		int ubw = (W - 24);
		int ubh = 16;
		if (inside(mx, my, ubx, uby, ubw, ubh)) {
			cfg.limit = (cfg.limit < 0) ? 64 : -1;
			if (cfg.limit > 0) limitSlider.setFromValue(cfg.limit);
			ConfigManager.save();
			return true;
		}
		// Scan radius is now driven by ScanRadiusSlider — no click handling here.
		return false;
	}

	/** Click handling for SELECTED tab. Anywhere on a row removes the item from
	 *  the selection — the prominent "x" button on the left is mostly a visual
	 *  affordance. */
	private boolean handleSelectedClick(int mx, int my) {
		SearchConfig cfg = ConfigManager.get();
		int contentTop = panelY + TITLE_H + TAB_H + 4;
		int contentBottom = panelY + H - 4;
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
				selectedBlocksScroll, cfg.selectedBlocks)) {
			ConfigManager.save();
			return true;
		}
		if (clickSelectedSection(mx, my, eTop, eBottom, headerH, entities,
				selectedEntitiesScroll, cfg.selectedEntities)) {
			ConfigManager.save();
			return true;
		}
		return false;
	}

	private boolean clickSelectedSection(int mx, int my, int top, int bottom, int headerH,
										 List<Item> items, int scroll, Set<String> target) {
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
		target.remove(item.id());
		return true;
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent ev) {
		if (dragging) {
			dragging = false;
			ConfigManager.get().guiX = panelX;
			ConfigManager.get().guiY = panelY;
			ConfigManager.save();
			return true;
		}
		return super.mouseReleased(ev);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent ev, double dx, double dy) {
		if (dragging) {
			int newX = clampX((int) ev.x() - dragOffX);
			int newY = clampY((int) ev.y() - dragOffY);
			movePanel(newX - panelX, newY - panelY);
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
			int y1 = panelY + H - 4;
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
			int contentBottom = panelY + H - 4;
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
		return super.keyPressed(ev);
	}

	@Override
	public void onClose() {
		ConfigManager.get().guiX = panelX;
		ConfigManager.get().guiY = panelY;
		ConfigManager.save();
		super.onClose();
	}

	private static boolean inside(int mx, int my, int x, int y, int w, int h) {
		return mx >= x && mx < x + w && my >= y && my < y + h;
	}

	/** Slider 1..16 controlling SearchConfig.scanRadius (chunks).
	 *  Same shape as LimitSlider but writes scanRadius and has no "unlimited". */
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
			// Dragging the slider is the user's explicit intent to set a limit, so
			// it must take effect even if "REMOVE LIMIT" was previously active —
			// otherwise the slider silently does nothing and looks broken.
			SearchConfig cfg = ConfigManager.get();
			cfg.limit = fromSlider(this.value);
			ConfigManager.save();
		}
	}
}
