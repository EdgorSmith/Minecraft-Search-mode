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
import ru.searchmod.client.render.xray.XRayHider;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Draggable settings GUI for SearchMod.
 *
 * <p>Tabs: {@code BLOCKS}, {@code ENTITIES}, {@code 1 BLOCK}, {@code SELECTED},
 * {@code SETTINGS}.
 *
 * <p>The {@code BLOCKS} and {@code ENTITIES} tabs are multi-select lists with
 * a search box and a per-row checkbox; {@code 1 BLOCK} is single-select (radio).
 * {@code SELECTED} consolidates everything currently picked across blocks and
 * entities so the user can remove items individually or clear them all in one click.
 *
 * <p>Lists have a thick, draggable scrollbar on the right edge (8 px wide). Settings
 * has interactive sliders for both the result {@link SearchConfig#limit} and the
 * {@link SearchConfig#scanRadius} (chunks) — earlier versions had a click-to-cycle
 * radius row which was very easy to miss.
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
	private static final int LINE = 0xFF40404A;
	private static final int TEXT_PRIMARY = 0xFFFFFFFF;
	private static final int TEXT_SECONDARY = 0xFFBFBFC8;
	private static final int CHECK_ON = 0xFF44CC44;
	private static final int CHECK_OFF = 0xFF333340;
	/** Width of the list scrollbar track. Was 3 in v1 (un-draggable, almost invisible). */
	private static final int SCROLLBAR_W = 8;

	private enum Tab {
		BLOCKS("BLOCKS"),
		ENTITIES("ENTS"),
		SINGLE("1 BLK"),
		SELECTED("SEL"),
		SETTINGS("CFG");

		final String label;
		Tab(String label) { this.label = label; }
	}

	/** Vertical spacing for a settings row. */
	private static final int SETTINGS_ROW_H = 18;
	/**
	 * Number of toggle rows in the SETTINGS tab. Increment when adding a new toggle.
	 * Current rows: Module / Tracers / Boxes / X-Ray-walls / X-Ray-Hide / SingleMode / AutoMine.
	 */
	private static final int SETTINGS_TOGGLE_COUNT = 7;
	/** Offset (from top of content area = panelY + TITLE_H + TAB_H) of the limit slider. */
	private static final int SLIDER_DY = 6 + SETTINGS_ROW_H * SETTINGS_TOGGLE_COUNT + 14;
	/** Offset of the "REMOVE LIMIT" button (below the limit slider). */
	private static final int UNLIMITED_DY = SLIDER_DY + 24;
	/** Offset of the scan-radius slider (below the unlimited button). */
	private static final int SCAN_RADIUS_DY = UNLIMITED_DY + 28;

	private int panelX;
	private int panelY;
	private Tab tab = Tab.BLOCKS;

	private boolean dragging = false;
	private int dragOffX;
	private int dragOffY;

	/** True while the user is grabbing the list scrollbar thumb. */
	private boolean scrollbarDragging = false;
	/** Offset within the thumb at which the drag started, in pixels. */
	private int scrollbarThumbGrabY = 0;

	private EditBox searchBox;
	private LimitSlider limitSlider;
	private ScanRadiusSlider radiusSlider;

	private final List<Item> allBlocks = new ArrayList<>();
	private final List<Item> allEntities = new ArrayList<>();
	private List<Item> filtered = new ArrayList<>();
	private int listScroll = 0;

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
				allBlocks.add(new Item(rl.toString(), b.getName().getString()));
			}
			allBlocks.sort(Comparator.comparing(Item::id));
		}
		if (allEntities.isEmpty()) {
			for (ResourceLocation rl : BuiltInRegistries.ENTITY_TYPE.keySet()) {
				EntityType<?> t = BuiltInRegistries.ENTITY_TYPE.getValue(rl);
				if (t == null) continue;
				allEntities.add(new Item(rl.toString(), t.getDescription().getString()));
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

		radiusSlider = new ScanRadiusSlider(
				panelX + 12, panelY + TITLE_H + TAB_H + SCAN_RADIUS_DY,
				W - 24, 18, cfg.scanRadius);
		addRenderableWidget(radiusSlider);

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
			case BLOCKS, SINGLE -> allBlocks;
			case ENTITIES -> allEntities;
			case SELECTED, SETTINGS -> allBlocks; // unused; these tabs don't render the filter list
		};
	}

	/** Returns the multi-select set for the current list tab, or {@code null} for SINGLE/SELECTED/SETTINGS. */
	private Set<String> activeSelection() {
		return switch (tab) {
			case BLOCKS -> ConfigManager.get().selectedBlocks;
			case ENTITIES -> ConfigManager.get().selectedEntities;
			case SINGLE, SELECTED, SETTINGS -> null;
		};
	}

	private void refreshFilter() {
		String q = searchBox == null ? "" : searchBox.getValue().toLowerCase(Locale.ROOT);
		filtered.clear();
		if (tab == Tab.SELECTED) {
			SearchConfig cfg = ConfigManager.get();
			// Build a synthesized list of [blocks then entities] from the user's selection.
			// We rebuild from allBlocks/allEntities so the displayName is filled in.
			for (Item it : allBlocks) {
				if (cfg.selectedBlocks.contains(it.id()) && matches(q, it)) filtered.add(it);
			}
			for (Item it : allEntities) {
				if (cfg.selectedEntities.contains(it.id()) && matches(q, it)) filtered.add(it);
			}
		} else {
			for (Item it : activeSource()) {
				if (matches(q, it)) filtered.add(it);
			}
		}
		listScroll = 0;
	}

	private static boolean matches(String q, Item it) {
		return q.isEmpty()
				|| it.id().toLowerCase(Locale.ROOT).contains(q)
				|| it.displayName().toLowerCase(Locale.ROOT).contains(q);
	}

	private void updateWidgetVisibility() {
		boolean listTab = tab == Tab.BLOCKS || tab == Tab.ENTITIES
				|| tab == Tab.SINGLE || tab == Tab.SELECTED;
		searchBox.visible = listTab;
		searchBox.active = listTab;
		limitSlider.visible = tab == Tab.SETTINGS;
		limitSlider.active = tab == Tab.SETTINGS;
		radiusSlider.visible = tab == Tab.SETTINGS;
		radiusSlider.active = tab == Tab.SETTINGS;
	}

	private void movePanel(int dx, int dy) {
		panelX = clampX(panelX + dx);
		panelY = clampY(panelY + dy);
		searchBox.setX(panelX + 6);
		searchBox.setY(panelY + TITLE_H + TAB_H + 4);
		limitSlider.setX(panelX + 12);
		limitSlider.setY(panelY + TITLE_H + TAB_H + SLIDER_DY);
		radiusSlider.setX(panelX + 12);
		radiusSlider.setY(panelY + TITLE_H + TAB_H + SCAN_RADIUS_DY);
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

		if (tab == Tab.SETTINGS) {
			renderSettings(g, mouseX, mouseY);
		} else {
			renderList(g, mouseX, mouseY);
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
		drawToggleRow(g, cx, cy + row * 3, mx, my, "X-Ray ESP (thru walls)", cfg.xray);
		drawToggleRow(g, cx, cy + row * 4, mx, my, "X-Ray HIDE non-selected", cfg.xrayHideOthers);
		drawToggleRow(g, cx, cy + row * 5, mx, my, "Single block mode", cfg.singleMode);
		drawToggleRow(g, cx, cy + row * 6, mx, my, "Auto Miner (B)", cfg.autoMine);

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

		// Scan radius slider label (above the slider widget itself)
		g.drawString(this.font, "Scan radius: " + cfg.scanRadius + " chunks",
				cx, panelY + TITLE_H + TAB_H + SCAN_RADIUS_DY - 12, TEXT_PRIMARY, false);
	}

	private static String shortBlockId(String id) {
		if (id == null || id.isEmpty()) return "<none>";
		int colon = id.indexOf(':');
		return colon >= 0 ? id.substring(colon + 1) : id;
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

		// SELECTED tab: reserve top strip for "Clear all" button.
		int clearBtnY = 0;
		if (tab == Tab.SELECTED) {
			clearBtnY = y0;
			y0 += 18;
			boolean hover = inside(mx, my, x0, clearBtnY, x1 - x0, 14);
			SearchConfig cfg = ConfigManager.get();
			boolean any = !cfg.selectedBlocks.isEmpty() || !cfg.selectedEntities.isEmpty();
			int bg = !any ? 0xFF303038 : (hover ? 0xFFC04040 : 0xFF802020);
			g.fill(x0, clearBtnY, x1, clearBtnY + 14, bg);
			String t = "Clear all selected (" + (cfg.selectedBlocks.size() + cfg.selectedEntities.size()) + ")";
			int tw = this.font.width(t);
			g.drawString(this.font, t, x0 + (x1 - x0 - tw) / 2, clearBtnY + 3, TEXT_PRIMARY, false);
		}

		g.fill(x0, y0, x1, y1, 0xFF14141A);
		Set<String> sel = activeSelection();
		String single = (tab == Tab.SINGLE) ? ConfigManager.get().singleBlock : null;

		// Reserve room for the scrollbar on the right edge.
		int listX1 = x1 - SCROLLBAR_W - 2;
		int rowsVisible = (y1 - y0) / ROW_H;
		int total = filtered.size();
		int maxScroll = Math.max(0, total - rowsVisible);
		if (listScroll > maxScroll) listScroll = maxScroll;
		if (listScroll < 0) listScroll = 0;

		g.enableScissor(x0, y0, listX1, y1);
		for (int i = 0; i < rowsVisible && (i + listScroll) < total; i++) {
			Item item = filtered.get(i + listScroll);
			int ry = y0 + i * ROW_H;
			boolean hover = inside(mx, my, x0, ry, listX1 - x0, ROW_H);
			if (hover) g.fill(x0, ry, listX1, ry + ROW_H, 0xFF242430);
			boolean on;
			if (tab == Tab.SELECTED) {
				on = true; // always shown as checked; click removes
			} else if (sel != null) {
				on = sel.contains(item.id());
			} else {
				on = item.id().equals(single);
			}
			if (tab == Tab.SINGLE) {
				g.fill(x0 + 4, ry + 2, x0 + 14, ry + 12, on ? CHECK_ON : CHECK_OFF);
				g.fill(x0 + 6, ry + 4, x0 + 12, ry + 10, on ? 0xFF66FF66 : 0xFF1A1A22);
			} else if (tab == Tab.SELECTED) {
				// Red X button — click to remove.
				int bx = x0 + 4;
				int by = ry + 2;
				g.fill(bx, by, bx + 10, by + 10, hover ? 0xFFCC4040 : 0xFF802020);
				g.drawString(this.font, "x", bx + 3, by + 1, TEXT_PRIMARY, false);
			} else {
				g.fill(x0 + 4, ry + 2, x0 + 14, ry + 12, on ? CHECK_ON : CHECK_OFF);
				g.fill(x0 + 5, ry + 3, x0 + 13, ry + 11, on ? 0xFF66FF66 : 0xFF1A1A22);
			}
			String label = item.displayName().isEmpty() ? item.id() : (item.displayName() + "  (" + item.id() + ")");
			int maxW = listX1 - (x0 + 18) - 4;
			while (this.font.width(label) > maxW && label.length() > 4) {
				label = label.substring(0, label.length() - 2);
			}
			g.drawString(this.font, label, x0 + 18, ry + 3, TEXT_PRIMARY, false);
		}
		g.disableScissor();

		// Scrollbar (8px wide, draggable). Hit-tested in mouseClicked / mouseDragged.
		int sbX = x1 - SCROLLBAR_W;
		int sbH = (y1 - y0);
		g.fill(sbX, y0, sbX + SCROLLBAR_W, y1, 0xFF202028);
		if (total > 0) {
			int thumbH = (maxScroll == 0)
					? sbH
					: Math.max(16, sbH * rowsVisible / Math.max(1, total));
			int thumbY = (maxScroll == 0)
					? y0
					: y0 + (sbH - thumbH) * listScroll / maxScroll;
			int thumbColor = scrollbarDragging ? 0xFFA0C0FF : 0xFF6080C0;
			g.fill(sbX + 1, thumbY, sbX + SCROLLBAR_W - 1, thumbY + thumbH, thumbColor);
		}

		// Footer
		int sy = y1 - 10;
		String info;
		SearchConfig cfg = ConfigManager.get();
		if (tab == Tab.SINGLE) {
			info = (cfg.singleMode ? "mode ON " : "mode OFF ")
					+ "|  picked: " + shortBlockId(cfg.singleBlock)
					+ "  |  showing " + total;
		} else if (tab == Tab.SELECTED) {
			info = "blocks: " + cfg.selectedBlocks.size()
					+ "  ents: " + cfg.selectedEntities.size()
					+ "  |  showing " + total;
		} else {
			info = "selected " + (sel == null ? 0 : sel.size()) + "  |  showing " + total
					+ (tab == Tab.BLOCKS ? " blocks" : " entities");
		}
		g.drawString(this.font, info, panelX + 6, sy, TEXT_SECONDARY, false);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent ev, boolean dblClick) {
		double mx = ev.x();
		double my = ev.y();

		if (inside((int) mx, (int) my, panelX + W - 14, panelY + 2, 12, 12)) {
			this.onClose();
			return true;
		}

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
			return handleSettingsClick(mx, my) || super.mouseClicked(ev, dblClick);
		}

		// List-mode clicks (BLOCKS / ENTITIES / SINGLE / SELECTED).
		int x0 = panelX + 4;
		int y0 = panelY + TITLE_H + TAB_H + 22;
		int x1 = panelX + W - 4;
		int y1 = panelY + H - 4;

		// SELECTED "Clear all" button.
		if (tab == Tab.SELECTED && inside((int) mx, (int) my, x0, y0, x1 - x0, 14)) {
			SearchConfig cfg = ConfigManager.get();
			if (!cfg.selectedBlocks.isEmpty() || !cfg.selectedEntities.isEmpty()) {
				cfg.selectedBlocks.clear();
				cfg.selectedEntities.clear();
				ConfigManager.save();
				refreshFilter();
			}
			return true;
		}
		int listY0 = (tab == Tab.SELECTED) ? y0 + 18 : y0;
		int listX1 = x1 - SCROLLBAR_W - 2;

		// Scrollbar drag: grab the thumb (or jump-click outside thumb).
		int sbX = x1 - SCROLLBAR_W;
		int sbH = (y1 - listY0);
		int rowsVisible = (y1 - listY0) / ROW_H;
		int total = filtered.size();
		int maxScroll = Math.max(0, total - rowsVisible);
		if (mx >= sbX && mx < sbX + SCROLLBAR_W && my >= listY0 && my < y1) {
			int thumbH = (maxScroll == 0)
					? sbH
					: Math.max(16, sbH * rowsVisible / Math.max(1, total));
			int thumbY = (maxScroll == 0)
					? listY0
					: listY0 + (sbH - thumbH) * listScroll / maxScroll;
			if (my >= thumbY && my < thumbY + thumbH) {
				scrollbarDragging = true;
				scrollbarThumbGrabY = (int) (my - thumbY);
			} else {
				// Jump-click: center thumb on click point.
				scrollbarDragging = true;
				scrollbarThumbGrabY = thumbH / 2;
				int newThumbY = (int) my - scrollbarThumbGrabY;
				int rel = newThumbY - listY0;
				if (sbH - thumbH > 0 && maxScroll > 0) {
					listScroll = clamp((int) Math.round(rel * (double) maxScroll / (sbH - thumbH)), 0, maxScroll);
				}
			}
			return true;
		}

		// Row click.
		if (mx >= x0 && mx < listX1 && my >= listY0 && my < y1) {
			int row = (int) ((my - listY0) / ROW_H);
			int idx = row + listScroll;
			if (row >= 0 && row < rowsVisible && idx >= 0 && idx < filtered.size()) {
				Item item = filtered.get(idx);
				SearchConfig cfg = ConfigManager.get();
				if (tab == Tab.SINGLE) {
					cfg.singleBlock = item.id();
					ConfigManager.save();
				} else if (tab == Tab.SELECTED) {
					// Click anywhere on the row removes it (the red X is just a hint).
					cfg.selectedBlocks.remove(item.id());
					cfg.selectedEntities.remove(item.id());
					ConfigManager.save();
					refreshFilter();
				} else {
					Set<String> sel = activeSelection();
					if (sel != null) {
						if (sel.contains(item.id())) sel.remove(item.id());
						else sel.add(item.id());
						ConfigManager.save();
					}
				}
				return true;
			}
		}

		return super.mouseClicked(ev, dblClick);
	}

	/** Returns true if the settings click hit one of our custom hot-spots. */
	private boolean handleSettingsClick(double mx, double my) {
		SearchConfig cfg = ConfigManager.get();
		int cx = panelX + 12;
		int cy = panelY + TITLE_H + TAB_H + 6;
		int row = SETTINGS_ROW_H;
		if (inside((int) mx, (int) my, cx, cy + row * 0, W - 24, 14)) {
			cfg.enabled = !cfg.enabled;
			XRayHider.refresh();
			XRayHider.forceWorldReload();
			ConfigManager.save();
			return true;
		}
		if (inside((int) mx, (int) my, cx, cy + row * 1, W - 24, 14)) {
			cfg.tracers = !cfg.tracers;
			ConfigManager.save();
			return true;
		}
		if (inside((int) mx, (int) my, cx, cy + row * 2, W - 24, 14)) {
			cfg.boxes = !cfg.boxes;
			ConfigManager.save();
			return true;
		}
		if (inside((int) mx, (int) my, cx, cy + row * 3, W - 24, 14)) {
			cfg.xray = !cfg.xray;
			ConfigManager.save();
			return true;
		}
		if (inside((int) mx, (int) my, cx, cy + row * 4, W - 24, 14)) {
			cfg.xrayHideOthers = !cfg.xrayHideOthers;
			ConfigManager.save();
			XRayHider.refresh();
			XRayHider.forceWorldReload();
			return true;
		}
		if (inside((int) mx, (int) my, cx, cy + row * 5, W - 24, 14)) {
			cfg.singleMode = !cfg.singleMode;
			ConfigManager.save();
			return true;
		}
		if (inside((int) mx, (int) my, cx, cy + row * 6, W - 24, 14)) {
			cfg.autoMine = !cfg.autoMine;
			ConfigManager.save();
			return true;
		}
		// REMOVE LIMIT button
		int ubx = panelX + 12;
		int uby = panelY + TITLE_H + TAB_H + UNLIMITED_DY;
		int ubw = (W - 24);
		int ubh = 16;
		if (inside((int) mx, (int) my, ubx, uby, ubw, ubh)) {
			cfg.limit = (cfg.limit < 0) ? 64 : -1;
			if (cfg.limit > 0) limitSlider.setFromValue(cfg.limit);
			ConfigManager.save();
			return true;
		}
		return false;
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
		if (scrollbarDragging) {
			scrollbarDragging = false;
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
		if (scrollbarDragging) {
			// Map current pointer-y to a new listScroll.
			int x0 = panelX + 4;
			int y0Base = panelY + TITLE_H + TAB_H + 22;
			int y0 = (tab == Tab.SELECTED) ? y0Base + 18 : y0Base;
			int y1 = panelY + H - 4;
			int sbH = y1 - y0;
			int rowsVisible = sbH / ROW_H;
			int total = filtered.size();
			int maxScroll = Math.max(0, total - rowsVisible);
			int thumbH = (maxScroll == 0)
					? sbH
					: Math.max(16, sbH * rowsVisible / Math.max(1, total));
			int newThumbY = (int) ev.y() - scrollbarThumbGrabY;
			int rel = newThumbY - y0;
			if (sbH - thumbH > 0 && maxScroll > 0) {
				listScroll = clamp((int) Math.round(rel * (double) maxScroll / (sbH - thumbH)), 0, maxScroll);
			}
			return true;
		}
		return super.mouseDragged(ev, dx, dy);
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double sx, double sy) {
		if (tab != Tab.SETTINGS) {
			int x0 = panelX + 4;
			int y0Base = panelY + TITLE_H + TAB_H + 22;
			int y0 = (tab == Tab.SELECTED) ? y0Base + 18 : y0Base;
			int x1 = panelX + W - 4;
			int y1 = panelY + H - 4;
			if (mx >= x0 && mx < x1 && my >= y0 && my < y1) {
				listScroll -= (int) Math.signum(sy) * 3;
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

	private static int clamp(int v, int lo, int hi) {
		return v < lo ? lo : (v > hi ? hi : v);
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
			if (cfg.limit < 0) return;
			cfg.limit = fromSlider(this.value);
			ConfigManager.save();
		}
	}

	/** Slider 1..16 chunks controlling {@link SearchConfig#scanRadius}. */
	private static class ScanRadiusSlider extends AbstractSliderButton {
		private static final int MIN_R = 1;
		private static final int MAX_R = 16;

		ScanRadiusSlider(int x, int y, int width, int height, int currentRadius) {
			super(x, y, width, height, Component.literal("Radius"),
					toSlider(currentRadius));
			updateMessage();
		}

		private static double toSlider(int v) {
			int c = Math.max(MIN_R, Math.min(MAX_R, v));
			return (c - MIN_R) / (double) (MAX_R - MIN_R);
		}

		private static int fromSlider(double s) {
			int v = (int) Math.round(MIN_R + s * (MAX_R - MIN_R));
			return Math.max(MIN_R, Math.min(MAX_R, v));
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.literal("Radius: " + fromSlider(this.value) + " ch"));
		}

		@Override
		protected void applyValue() {
			SearchConfig cfg = ConfigManager.get();
			int v = fromSlider(this.value);
			if (cfg.scanRadius != v) {
				cfg.scanRadius = v;
				ConfigManager.save();
			}
		}
	}
}
