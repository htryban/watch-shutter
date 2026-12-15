package com.trydent.watchshutter

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture

/**
 * Tile with 3 s / 10 s buttons and a Back/Front selector.
 *
 * The delay buttons LAUNCH the app (with a "delay" extra) instead of sending from the tile:
 * a tile's "last clicked id" survives re-renders, so sending from onTileRequest would re-fire the
 * shutter every time the tile is shown again. The Back/Front buttons are idempotent (set, not
 * toggle), so repeating them is harmless.
 */
class ShutterTileService : TileService() {
    private val ver = "1"

    override fun onTileRequest(req: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        when (req.currentState.lastClickableId) {
            "back" -> Prefs.setFront(this, false)
            "front" -> Prefs.setFront(this, true)
        }
        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(ver)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout()))
            .build()
        return CallbackToFutureAdapter.getFuture { it.set(tile); "tile" }
    }

    override fun onTileResourcesRequest(req: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> {
        val r = ResourceBuilders.Resources.Builder().setVersion(ver).build()
        return CallbackToFutureAdapter.getFuture { it.set(r); "res" }
    }

    private fun button(label: String, selected: Boolean, clickable: ModifiersBuilders.Clickable, w: Float): LayoutElement =
        LayoutElementBuilders.Box.Builder()
            .setWidth(expand()).setHeight(dp(48f))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable)
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(if (selected) 0xFF8AB4F8.toInt() else 0xFF303134.toInt()))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(24f)).build())
                            .build()
                    ).build()
            )
            .addContent(
                LayoutElementBuilders.Text.Builder().setText(label)
                    .setFontStyle(
                        LayoutElementBuilders.FontStyle.Builder()
                            .setSize(androidx.wear.protolayout.DimensionBuilders.sp(18f))
                            .setColor(argb(if (selected) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()))
                            .build()
                    ).build()
            ).build()

    private fun launch(delay: Int?, live: Boolean = false): ModifiersBuilders.Clickable {
        val a = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(MainActivity::class.java.name)
        if (delay != null) a.addKeyToExtraMapping("delay", ActionBuilders.intExtra(delay))
        if (live) a.addKeyToExtraMapping("live", ActionBuilders.booleanExtra(true))
        return ModifiersBuilders.Clickable.Builder()
            .setId("go${delay ?: if (live) "live" else "app"}")
            .setOnClick(ActionBuilders.LaunchAction.Builder().setAndroidActivity(a.build()).build())
            .build()
    }

    private fun load(id: String) = ModifiersBuilders.Clickable.Builder()
        .setId(id).setOnClick(ActionBuilders.LoadAction.Builder().build()).build()

    private fun spacer() = LayoutElementBuilders.Spacer.Builder().setWidth(dp(6f)).setHeight(dp(6f)).build()

    private fun row(vararg items: LayoutElement): LayoutElement {
        val r = LayoutElementBuilders.Row.Builder().setWidth(expand()).setHeight(dp(48f))
        items.forEachIndexed { i, e -> if (i > 0) r.addContent(spacer()); r.addContent(e) }
        return r.build()
    }

    private fun layout(): LayoutElement {
        val front = Prefs.front(this)
        return LayoutElementBuilders.Column.Builder()
            .setWidth(expand()).setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(row(button("3 s", false, launch(3), 1f), button("10 s", false, launch(10), 1f)))
            .addContent(spacer())
            .addContent(row(button("Back", !front, load("back"), 1f), button("Front", front, load("front"), 1f)))
            .addContent(spacer())
            .addContent(row(button("Preview", false, launch(null, live = true), 1f), button("More...", false, launch(null), 1f)))
            .build()
    }
}
