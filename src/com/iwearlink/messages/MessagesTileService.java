package com.iwearlink.messages;

import androidx.annotation.NonNull;
import androidx.concurrent.futures.CallbackToFutureAdapter;
import androidx.wear.protolayout.ActionBuilders;
import androidx.wear.protolayout.ColorBuilders;
import androidx.wear.protolayout.DimensionBuilders;
import androidx.wear.protolayout.LayoutElementBuilders;
import androidx.wear.protolayout.ModifiersBuilders;
import androidx.wear.protolayout.ResourceBuilders;
import androidx.wear.protolayout.TimelineBuilders;
import androidx.wear.tiles.RequestBuilders;
import androidx.wear.tiles.TileBuilders;
import androidx.wear.tiles.TileService;

import com.google.common.util.concurrent.ListenableFuture;

import java.util.List;

/**
 * Jetpack Wear OS Tile for OffGrid Messages.
 *
 * Shows unread badge / connection state, a one-tap "Town Channel" button (`#group`),
 * and the top 2 pinned contacts launching straight into their conversation threads
 * via {@link MainActivity#EXTRA_OPEN_THREAD}.
 */
public final class MessagesTileService extends TileService {

    private static final String RESOURCES_VERSION = "1";

    private static final int COL_BG      = 0xFF000000;
    private static final int COL_CARD    = 0xFF151C26;
    private static final int COL_CARD_HI = 0xFF1F2A38;
    private static final int COL_BLUE    = 0xFF2563EB;
    private static final int COL_WHITE   = 0xFFF4F7FB;
    private static final int COL_MUTED   = 0xFF93A4B8;
    private static final int COL_EMERALD = 0xFF34D399;
    private static final int COL_CYAN    = 0xFF38BDF8;
    private static final int COL_AMBER   = 0xFFF59E0B;

    @NonNull
    @Override
    protected ListenableFuture<TileBuilders.Tile> onTileRequest(@NonNull RequestBuilders.TileRequest requestParams) {
        return CallbackToFutureAdapter.getFuture(completer -> {
            TileBuilders.Tile tile = new TileBuilders.Tile.Builder()
                    .setResourcesVersion(RESOURCES_VERSION)
                    .setFreshnessIntervalMillis(15L * 60L * 1000L)
                    .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(buildLayout()))
                    .build();
            completer.set(tile);
            return "offgrid_messages_tile_request";
        });
    }

    @NonNull
    @Override
    protected ListenableFuture<ResourceBuilders.Resources> onTileResourcesRequest(
            @NonNull RequestBuilders.ResourcesRequest requestParams) {
        return CallbackToFutureAdapter.getFuture(completer -> {
            completer.set(new ResourceBuilders.Resources.Builder()
                    .setVersion(RESOURCES_VERSION)
                    .build());
            return "offgrid_messages_tile_resources";
        });
    }

    private LayoutElementBuilders.LayoutElement buildLayout() {
        MessagesRadioEngine engine = MessagesRadioEngine.get(this);
        MessageStore store = engine.getStore();
        int totalUnread = store.getTotalUnreadCount();
        List<MessageStore.Contact> sortedContacts = store.listContactsSorted();

        LayoutElementBuilders.LayoutElement statusOrBadge;
        if (totalUnread > 0) {
            String badgeTxt = (totalUnread == 1) ? "1 unread" : (totalUnread + " unread");
            statusOrBadge = new LayoutElementBuilders.Box.Builder()
                    .setWidth(DimensionBuilders.wrap())
                    .setHeight(DimensionBuilders.dp(18f))
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .setModifiers(new ModifiersBuilders.Modifiers.Builder()
                            .setPadding(new ModifiersBuilders.Padding.Builder()
                                    .setStart(DimensionBuilders.dp(9f))
                                    .setEnd(DimensionBuilders.dp(9f))
                                    .build())
                            .setBackground(new ModifiersBuilders.Background.Builder()
                                    .setColor(ColorBuilders.argb(COL_BLUE))
                                    .setCorner(new ModifiersBuilders.Corner.Builder()
                                            .setRadius(DimensionBuilders.dp(9f))
                                            .build())
                                    .build())
                            .build())
                    .addContent(text(badgeTxt, 10f, COL_WHITE, LayoutElementBuilders.FONT_WEIGHT_BOLD))
                    .build();
        } else {
            String statusLine;
            int statusColor;
            if (engine.mode == MessagesRadioEngine.LinkMode.BLE_RNODE) {
                statusLine = "● " + engine.getFriendlyRadioLabel();
                statusColor = COL_EMERALD;
            } else if (engine.mode == MessagesRadioEngine.LinkMode.DEMO) {
                statusLine = "● Demo Mode";
                statusColor = COL_AMBER;
            } else {
                statusLine = "#" + engine.channel + " · Off-Grid";
                statusColor = COL_CYAN;
            }
            statusOrBadge = text(statusLine, 10.5f, statusColor, LayoutElementBuilders.FONT_WEIGHT_MEDIUM);
        }

        int groupUnread = store.getUnreadCount(MessageStore.GROUP_THREAD_ID);
        String townLabel = (groupUnread > 0) ? ("Town Channel (" + groupUnread + ")") : "Town Channel";

        LayoutElementBuilders.Column.Builder content = new LayoutElementBuilders.Column.Builder()
                .setWidth(DimensionBuilders.wrap())
                .setHeight(DimensionBuilders.wrap())
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .addContent(text("OffGrid Messages", 14.2f, COL_WHITE, LayoutElementBuilders.FONT_WEIGHT_BOLD))
                .addContent(vSpacer(4f))
                .addContent(statusOrBadge)
                .addContent(vSpacer(9f))
                .addContent(actionPill(townLabel, 148f, 38f, 19f, COL_BLUE, COL_WHITE, 12f,
                        "tile_town_group", MessageStore.GROUP_THREAD_ID))
                .addContent(vSpacer(7f));

        // Bottom row: top 2 pinned contacts (falling back cleanly to Inbox when fewer contacts exist)
        if (sortedContacts.size() >= 2) {
            MessageStore.Contact c1 = sortedContacts.get(0);
            MessageStore.Contact c2 = sortedContacts.get(1);
            int u1 = store.getUnreadCount(c1.callsign);
            int u2 = store.getUnreadCount(c2.callsign);
            content.addContent(new LayoutElementBuilders.Row.Builder()
                    .setWidth(DimensionBuilders.wrap())
                    .setHeight(DimensionBuilders.wrap())
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(actionPill(formatContactChip(c1.displayName, u1), 71f, 34f, 17f,
                            u1 > 0 ? COL_CARD_HI : COL_CARD, u1 > 0 ? COL_CYAN : COL_WHITE, 10.8f,
                            "tile_c1_" + c1.callsign, c1.callsign))
                    .addContent(hSpacer(6f))
                    .addContent(actionPill(formatContactChip(c2.displayName, u2), 71f, 34f, 17f,
                            u2 > 0 ? COL_CARD_HI : COL_CARD, u2 > 0 ? COL_CYAN : COL_WHITE, 10.8f,
                            "tile_c2_" + c2.callsign, c2.callsign))
                    .build());
        } else if (sortedContacts.size() == 1) {
            MessageStore.Contact c1 = sortedContacts.get(0);
            int u1 = store.getUnreadCount(c1.callsign);
            content.addContent(new LayoutElementBuilders.Row.Builder()
                    .setWidth(DimensionBuilders.wrap())
                    .setHeight(DimensionBuilders.wrap())
                    .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                    .addContent(actionPill(formatContactChip(c1.displayName, u1), 76f, 34f, 17f,
                            COL_CARD_HI, COL_WHITE, 10.8f, "tile_c1_" + c1.callsign, c1.callsign))
                    .addContent(hSpacer(6f))
                    .addContent(actionPill("Inbox", 66f, 34f, 17f, COL_CARD, COL_MUTED, 10.8f,
                            "tile_inbox", null))
                    .build());
        } else {
            content.addContent(actionPill("Open Inbox", 118f, 34f, 17f, COL_CARD_HI, COL_WHITE, 11f,
                    "tile_inbox_only", null));
        }

        return new LayoutElementBuilders.Box.Builder()
                .setWidth(DimensionBuilders.expand())
                .setHeight(DimensionBuilders.expand())
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .setModifiers(new ModifiersBuilders.Modifiers.Builder()
                        .setBackground(new ModifiersBuilders.Background.Builder()
                                .setColor(ColorBuilders.argb(COL_BG))
                                .build())
                        .build())
                .addContent(content.build())
                .build();
    }

    private static String formatContactChip(String name, int unread) {
        String clean = (name == null || name.trim().isEmpty()) ? "Chat" : name.trim();
        if (clean.length() > 8) clean = clean.substring(0, 7) + "…";
        return (unread > 0) ? ("● " + clean) : clean;
    }

    private LayoutElementBuilders.LayoutElement actionPill(
            String label, float widthDp, float heightDp, float radiusDp,
            int fillColor, int textColor, float textSp,
            String clickId, String threadId) {
        ModifiersBuilders.Modifiers mods = new ModifiersBuilders.Modifiers.Builder()
                .setPadding(new ModifiersBuilders.Padding.Builder()
                        .setStart(DimensionBuilders.dp(6f))
                        .setEnd(DimensionBuilders.dp(6f))
                        .build())
                .setBackground(new ModifiersBuilders.Background.Builder()
                        .setColor(ColorBuilders.argb(fillColor))
                        .setCorner(new ModifiersBuilders.Corner.Builder()
                                .setRadius(DimensionBuilders.dp(radiusDp))
                                .build())
                        .build())
                .setClickable(new ModifiersBuilders.Clickable.Builder()
                        .setId(clickId)
                        .setOnClick(launchThreadAction(threadId))
                        .build())
                .build();

        return new LayoutElementBuilders.Box.Builder()
                .setWidth(DimensionBuilders.dp(widthDp))
                .setHeight(DimensionBuilders.dp(heightDp))
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .setModifiers(mods)
                .addContent(text(label, textSp, textColor, LayoutElementBuilders.FONT_WEIGHT_BOLD))
                .build();
    }

    private ActionBuilders.Action launchThreadAction(String threadId) {
        ActionBuilders.AndroidActivity.Builder activity = new ActionBuilders.AndroidActivity.Builder()
                .setPackageName(getPackageName())
                .setClassName(MainActivity.class.getName());
        if (threadId != null && !threadId.isEmpty()) {
            activity.addKeyToExtraMapping(MainActivity.EXTRA_OPEN_THREAD,
                    new ActionBuilders.AndroidStringExtra.Builder()
                            .setValue(threadId)
                            .build());
        }
        return new ActionBuilders.LaunchAction.Builder()
                .setAndroidActivity(activity.build())
                .build();
    }

    private static LayoutElementBuilders.LayoutElement text(String s, float sp, int color, int weight) {
        return new LayoutElementBuilders.Text.Builder()
                .setText(s)
                .setMaxLines(1)
                .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE_END)
                .setFontStyle(new LayoutElementBuilders.FontStyle.Builder()
                        .setSize(DimensionBuilders.sp(sp))
                        .setColor(ColorBuilders.argb(color))
                        .setWeight(weight)
                        .build())
                .build();
    }

    private static LayoutElementBuilders.LayoutElement vSpacer(float dp) {
        return new LayoutElementBuilders.Spacer.Builder()
                .setWidth(DimensionBuilders.dp(1f))
                .setHeight(DimensionBuilders.dp(dp))
                .build();
    }

    private static LayoutElementBuilders.LayoutElement hSpacer(float dp) {
        return new LayoutElementBuilders.Spacer.Builder()
                .setWidth(DimensionBuilders.dp(dp))
                .setHeight(DimensionBuilders.dp(1f))
                .build();
    }
}
