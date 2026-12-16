package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.text.NumberFormat;
import java.util.List;
import java.util.Locale;
import javax.inject.Inject;
import net.runelite.api.Client;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.util.Text;

/**
 * Guided step-by-step Grand Exchange visual highlight overlay (100% visual only).
 *
 * - GE Home Screen: highlights the Buy bag button on the suggested empty slot, the item in the
 *   GE inventory for Sell suggestions, and colour-codes open offers (green OK, amber reprice,
 *   red cancel / cut-loss).
 * - GE Setup Offer Screen: highlights the clickable GE Copilot search row in the chatbox,
 *   then the `...` Quantity button (child 51) if qty differs, then the `...` Price button
 *   (child 54) if price differs, then the Confirm button (child 58) once both match!
 * - Chatbox Prompt: highlights the clickable "Tap to set GE Copilot qty/price" line.
 */
public final class GeCopilotOverlay extends Overlay
{
    public static final int GE_FIRST_SLOT_CHILD = 7;
    private static final int GE_DETAILS_MODIFY_CHILD = 25;
    private static final int GE_SETUP_CONTAINER_CHILD = 26;
    private static final int GE_SETUP_QTY_BTN_CHILD = 51;
    private static final int GE_SETUP_PRICE_BTN_CHILD = 54;
    private static final int GE_SETUP_CONFIRM_BTN_CHILD = 58;

    private static final Color CYAN_FILL = new Color(56, 189, 248, 65);
    private static final Color CYAN_BORDER = new Color(56, 189, 248, 240);
    private static final Color GREEN_FILL = new Color(63, 185, 80, 65);
    private static final Color GREEN_BORDER = new Color(63, 185, 80, 240);
    private static final Color AMBER_BORDER = new Color(240, 173, 78, 235);
    private static final Color RED_BORDER = new Color(248, 81, 73, 240);
    private static final Color BADGE_BG = new Color(20, 24, 30, 230);

    private static final NumberFormat NF = NumberFormat.getIntegerInstance(Locale.US);

    private final Client client;
    private final GeCopilotPlugin plugin;
    private final GeCopilotConfig config;

    @Inject
    public GeCopilotOverlay(Client client, GeCopilotPlugin plugin, GeCopilotConfig config)
    {
        this.client = client;
        this.plugin = plugin;
        this.config = config;
        setPosition(OverlayPosition.DYNAMIC);
        setLayer(OverlayLayer.ABOVE_WIDGETS);
    }

    @Override
    public Dimension render(Graphics2D g)
    {
        if (!config.showGeOverlay())
        {
            return null;
        }
        Widget geFirstSlot = client.getWidget(InterfaceID.GE_OFFERS, GE_FIRST_SLOT_CHILD);
        if (geFirstSlot == null)
        {
            return null;
        }

        Suggestion active = plugin.getActiveSuggestion();
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));

        int openSlot = client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1;
        if (openSlot >= 0)
        {
            renderSetupHighlights(g, openSlot, plugin.getMatchingSuggestionForOpenGe());
        }
        else
        {
            renderHomeScreenHighlights(g, active);
        }
        return null;
    }

    private void renderHomeScreenHighlights(Graphics2D g, Suggestion active)
    {
        List<OpenOffer> openOffers = plugin.getCachedOffers();
        AllocationResult res = plugin.getLastResult();
        boolean hasCompletedOrCancelled = false;

        // 1. Colour-code all open offers
        for (OpenOffer offer : openOffers)
        {
            Widget slotWidget = client.getWidget(InterfaceID.GE_OFFERS, GE_FIRST_SLOT_CHILD + offer.slot);
            if (slotWidget == null || slotWidget.isHidden() || slotWidget.getBounds() == null)
            {
                continue;
            }
            Rectangle b = slotWidget.getBounds();
            Color border = GREEN_BORDER;
            String label = null;
            boolean collectableSlot = isOfferCollectableState(offer.state);
            if (collectableSlot)
            {
                hasCompletedOrCancelled = true;
                border = ("BOUGHT".equalsIgnoreCase(offer.state) || "SOLD".equalsIgnoreCase(offer.state))
                    ? GREEN_BORDER
                    : CYAN_BORDER;
                label = "COLLECT";
            }
            else if (res != null)
            {
                for (Suggestion s : res.suggestions)
                {
                    if (s.slot == offer.slot)
                    {
                        if ("reprice".equalsIgnoreCase(s.type))
                        {
                            border = s.isCutLoss ? RED_BORDER : AMBER_BORDER;
                            label = "MODIFY -> " + GeCopilotPanel.formatCompactGp(s.price);
                        }
                        else if ("cancel".equalsIgnoreCase(s.type) || s.isCutLoss)
                        {
                            border = RED_BORDER;
                            label = s.isCutLoss ? "CUT LOSS (ABORT)" : "ABORT";
                        }
                        else if ("sell".equalsIgnoreCase(s.type) && "BUYING".equalsIgnoreCase(offer.state))
                        {
                            border = RED_BORDER;
                            label = "ABORT";
                        }
                        break;
                    }
                }
            }
            g.setStroke(new BasicStroke(2.0f));
            g.setColor(border);
            g.drawRect(b.x + 1, b.y + 1, b.width - 2, b.height - 2);
            if (label != null)
            {
                drawBadge(g, b.x + 4, b.y + 15, label, border);
            }
        }

        // 2. Highlight the "Collect" button whenever any offer is complete/cancelled or Collect is visible
        Rectangle collectBounds = findVisibleCollectButtonBounds();
        if (collectBounds != null && (hasCompletedOrCancelled || isCollectButtonActive()))
        {
            highlightBox(g, collectBounds, GREEN_FILL, GREEN_BORDER);
            drawBadge(g, collectBounds.x, collectBounds.y - 3, "COLLECT", GREEN_BORDER);
        }

        if (active == null)
        {
            return;
        }

        // 3. Guide active suggestion on Home Screen
        if ("buy".equalsIgnoreCase(active.type) && active.slot >= 0 && active.slot < 8)
        {
            Widget slotW = client.getWidget(InterfaceID.GE_OFFERS, GE_FIRST_SLOT_CHILD + active.slot);
            if (slotW != null && !slotW.isHidden())
            {
                Widget buyBtn = slotW.getChild(0);
                Rectangle target = (buyBtn != null && !buyBtn.isHidden() && buyBtn.getBounds() != null)
                    ? buyBtn.getBounds()
                    : slotW.getBounds();
                if (target != null)
                {
                    highlightBox(g, target, CYAN_FILL, CYAN_BORDER);
                    drawBadge(g, target.x, target.y - 3, "BUY", CYAN_BORDER);
                }
            }
        }
        else if ("sell".equalsIgnoreCase(active.type))
        {
            // Highlight the matching item in the GE side inventory
            Widget sideInv = client.getWidget(InterfaceID.GE_OFFERS_SIDE, 0);
            if (sideInv != null && !sideInv.isHidden() && sideInv.getDynamicChildren() != null)
            {
                for (Widget itemW : sideInv.getDynamicChildren())
                {
                    if (itemW != null && itemW.getItemId() == active.itemId && itemW.getBounds() != null)
                    {
                        highlightBox(g, itemW.getBounds(), CYAN_FILL, CYAN_BORDER);
                        break;
                    }
                }
            }
        }
    }

    private void renderSetupHighlights(Graphics2D g, int openSlot, Suggestion active)
    {
        // 0. If viewing an existing offer's Details screen, highlight collectable boxes or the Modify button
        Widget detailsCollect = client.getWidget(InterfaceID.GeOffers.DETAILS_COLLECT);
        if (detailsCollect != null && !detailsCollect.isHidden())
        {
            Widget[] dChildren = detailsCollect.getDynamicChildren();
            if (dChildren != null)
            {
                for (Widget c : dChildren)
                {
                    if (c != null && !c.isHidden() && c.getItemId() > 0 && c.getItemQuantity() > 0 && c.getBounds() != null)
                    {
                        highlightBox(g, c.getBounds(), GREEN_FILL, GREEN_BORDER);
                    }
                }
            }
        }

        Widget detailsModify = client.getWidget(InterfaceID.GE_OFFERS, GE_DETAILS_MODIFY_CHILD);
        if (detailsModify != null && !detailsModify.isHidden() && detailsModify.getBounds() != null)
        {
            Suggestion repriceForSlot = null;
            AllocationResult res = plugin.getLastResult();
            if (res != null && res.suggestions != null)
            {
                for (Suggestion s : res.suggestions)
                {
                    if (s != null && s.slot == openSlot && "reprice".equalsIgnoreCase(s.type))
                    {
                        repriceForSlot = s;
                        break;
                    }
                }
            }
            if (repriceForSlot != null)
            {
                Rectangle mb = detailsModify.getBounds();
                Color border = repriceForSlot.isCutLoss ? RED_BORDER : AMBER_BORDER;
                highlightBox(g, mb, CYAN_FILL, border);
                drawBadge(g, mb.x, mb.y - 3, "MODIFY -> " + GeCopilotPanel.formatCompactGp(repriceForSlot.price), border);
            }
        }

        int inputType = client.getVarcIntValue(VarClientID.MESLAYERMODE);
        GeChatboxHelper helper = plugin.getChatboxHelper();

        // 1. If GE search chatbox is open, highlight our clickable GE Copilot item row
        if (inputType == GeChatboxHelper.INPUT_TYPE_GE_SEARCH && helper != null)
        {
            Widget row = helper.getActiveSearchRowWidget();
            if (row != null && !row.isHidden() && row.getBounds() != null)
            {
                highlightBox(g, row.getBounds(), CYAN_FILL, CYAN_BORDER);
            }
            return;
        }

        // 2. If numeric quantity/price chatbox prompt is open, highlight Set button first, then Enter button
        if ((inputType == GeChatboxHelper.INPUT_TYPE_INT || inputType == GeChatboxHelper.INPUT_TYPE_LONG) && helper != null)
        {
            Widget prompt = helper.getActivePromptWidget();
            Widget enterBtn = helper.getActiveEnterWidget();
            boolean filled = helper.isPromptValueFilled();
            if (!filled && prompt != null && !prompt.isHidden() && prompt.getBounds() != null)
            {
                highlightBox(g, prompt.getBounds(), CYAN_FILL, CYAN_BORDER);
            }
            else if (enterBtn != null && !enterBtn.isHidden() && enterBtn.getBounds() != null)
            {
                highlightBox(g, enterBtn.getBounds(), GREEN_FILL, GREEN_BORDER);
            }
            return;
        }

        if (active == null)
        {
            return;
        }
        Widget setup = client.getWidget(InterfaceID.GE_OFFERS, GE_SETUP_CONTAINER_CHILD);
        if (setup == null || setup.isHidden())
        {
            return;
        }

        // 3. On GE Set up offer window: highlight `...` Quantity, `...` Price, or Confirm!
        int currentItem = client.getVarpValue(VarPlayerID.TRADINGPOST_SEARCH);
        boolean isSell = client.getVarbitValue(VarbitID.GE_NEWOFFER_TYPE) == 1;
        String offerType = isSell ? "sell" : "buy";
        if (currentItem != active.itemId)
        {
            return;
        }
        if (!"reprice".equalsIgnoreCase(active.type) && !offerType.equalsIgnoreCase(active.type))
        {
            return;
        }

        int currentQty = client.getVarbitValue(VarbitID.GE_NEWOFFER_QUANTITY);
        long currentPrice = client.getVarpLongValue(VarPlayerID.GE_NEWOFFER_PRICE);

        // On Modify offer ("reprice"), keep the offer's existing remaining quantity and only change price
        boolean qtyMatches = "reprice".equalsIgnoreCase(active.type) || currentQty == active.qty;
        boolean priceMatches = currentPrice == active.price;

        if (qtyMatches && priceMatches)
        {
            Widget confirmBtn = setup.getChild(GE_SETUP_CONFIRM_BTN_CHILD);
            if (confirmBtn != null && !confirmBtn.isHidden() && confirmBtn.getBounds() != null)
            {
                highlightBox(g, confirmBtn.getBounds(), GREEN_FILL, GREEN_BORDER);
            }
            return;
        }

        if (!qtyMatches)
        {
            Widget qtyBtn = setup.getChild(GE_SETUP_QTY_BTN_CHILD);
            if (qtyBtn != null && !qtyBtn.isHidden() && qtyBtn.getBounds() != null)
            {
                Rectangle b = qtyBtn.getBounds();
                highlightBox(g, b, CYAN_FILL, CYAN_BORDER);
                drawBadge(g, b.x - 4, b.y - 4, "Qty: " + NF.format(active.qty), CYAN_BORDER);
            }
        }

        if (!priceMatches)
        {
            Widget priceBtn = setup.getChild(GE_SETUP_PRICE_BTN_CHILD);
            if (priceBtn != null && !priceBtn.isHidden() && priceBtn.getBounds() != null)
            {
                Rectangle b = priceBtn.getBounds();
                highlightBox(g, b, CYAN_FILL, CYAN_BORDER);
                drawBadge(g, b.x - 16, b.y - 4, NF.format(active.price) + " gp", CYAN_BORDER);
            }
        }
    }

    public static boolean isOfferCollectableState(String state)
    {
        return "BOUGHT".equalsIgnoreCase(state)
            || "SOLD".equalsIgnoreCase(state)
            || "CANCELLED_BUY".equalsIgnoreCase(state)
            || "CANCELLED_SELL".equalsIgnoreCase(state);
    }

    private boolean isCollectButtonActive()
    {
        Widget collectAll = client.getWidget(InterfaceID.GeOffers.COLLECTALL);
        if (collectAll == null || collectAll.isHidden())
        {
            return false;
        }
        Widget[] children = collectAll.getDynamicChildren();
        if (children != null)
        {
            for (Widget c : children)
            {
                if (c != null && !c.isHidden() && c.getText() != null
                    && "Collect".equalsIgnoreCase(Text.removeTags(c.getText()).trim()))
                {
                    return true;
                }
            }
        }
        return false;
    }

    private Rectangle findVisibleCollectButtonBounds()
    {
        Widget collectAll = client.getWidget(InterfaceID.GeOffers.COLLECTALL);
        if (collectAll == null || collectAll.isHidden())
        {
            return null;
        }
        Widget btn = collectAll.getChild(2);
        if (btn != null && !btn.isHidden() && btn.getBounds() != null
            && btn.getBounds().width > 10 && btn.getBounds().height > 10)
        {
            return btn.getBounds();
        }
        Widget[] children = collectAll.getDynamicChildren();
        if (children != null)
        {
            for (Widget c : children)
            {
                if (c != null && !c.isHidden() && c.getText() != null
                    && "Collect".equalsIgnoreCase(Text.removeTags(c.getText()).trim())
                    && c.getBounds() != null)
                {
                    return c.getBounds();
                }
            }
        }
        return collectAll.getBounds();
    }

    private void highlightBox(Graphics2D g, Rectangle b, Color fill, Color border)
    {
        g.setColor(fill);
        g.fillRect(b.x, b.y, b.width, b.height);
        g.setStroke(new BasicStroke(2.2f));
        g.setColor(border);
        g.drawRect(b.x, b.y, b.width, b.height);
    }

    private void drawBadge(Graphics2D g, int x, int y, String text, Color textColor)
    {
        int w = g.getFontMetrics().stringWidth(text) + 8;
        int h = g.getFontMetrics().getHeight() + 2;
        g.setColor(BADGE_BG);
        g.fillRoundRect(x - 3, y - h + 4, w, h, 5, 5);
        g.setColor(textColor);
        g.drawString(text, x + 1, y);
    }
}
