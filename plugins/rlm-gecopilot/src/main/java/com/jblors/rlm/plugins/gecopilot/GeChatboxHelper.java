package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.awt.Canvas;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.swing.SwingUtilities;
import net.runelite.api.Client;
import net.runelite.api.FontID;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.JavaScriptCallback;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetPositionMode;
import net.runelite.api.widgets.WidgetTextAlignment;
import net.runelite.api.widgets.WidgetType;

/**
 * Adds clickable suggestion helpers inside the Grand Exchange chatbox prompts
 * (RuneLite Plugin Hub widget pattern, tailored for mobile touchscreens):
 *
 * 1. GE Item Search ("What would you like to buy?"): displays a clickable
 *    "GE Copilot:" item row in MES_LAYER_SCROLLCONTENTS so the player can tap
 *    the suggested item directly without typing on a phone keyboard.
 * 2. Quantity / Price Prompts ("How many do you wish to buy/sell?",
 *    "Set a price for each item:"): displays a touch-friendly bar in MES_LAYER
 *    with a clickable "Set qty/price" button (fills the input text) and an
 *    adjacent clickable "Enter" button (sends one Enter key press when tapped).
 *
 * Strictly user-initiated (1 tap = 1 action): tapping "Set" only fills the value
 * and never auto-submits; tapping "Enter" dispatches a single Enter press.
 */
public final class GeChatboxHelper
{
    public static final int INPUT_TYPE_INT = 7;
    public static final int INPUT_TYPE_GE_SEARCH = 14;
    public static final int INPUT_TYPE_LONG = 30;
    public static final int SCRIPT_GE_SEARCH_BUILD = 750;
    private static final int SCRIPT_GE_SELECT_ITEM = 754;

    private static final int SET_BG_NORMAL = 0x162436;
    private static final int SET_BG_HOVER = 0x223B59;
    private static final int SET_BG_FILLED = 0x1A3024;
    private static final int SET_TEXT_COLOR = 0xE6F4FF;

    private static final int ENTER_BG_NORMAL = 0x1E6B3A;
    private static final int ENTER_BG_HOVER = 0x2EA043;
    private static final int ENTER_TEXT_COLOR = 0xFFFFFF;

    private static final NumberFormat NF = NumberFormat.getIntegerInstance(Locale.US);

    private final Client client;
    private final List<Widget> activePromptWidgets = new ArrayList<>();
    private Widget activePromptWidget;
    private Widget activeEnterWidget;
    private Widget activeSearchRowWidget;
    private volatile boolean promptValueFilled = false;

    public GeChatboxHelper(Client client)
    {
        this.client = client;
    }

    public Widget getActiveSearchRowWidget()
    {
        return activeSearchRowWidget;
    }

    public Widget getActivePromptWidget()
    {
        return activePromptWidget;
    }

    public Widget getActiveEnterWidget()
    {
        return activeEnterWidget;
    }

    public boolean isPromptValueFilled()
    {
        return promptValueFilled;
    }

    public boolean isOwnPromptWidget(Widget w)
    {
        return w != null && activePromptWidgets.contains(w);
    }

    public void clearPromptWidget()
    {
        for (Widget w : activePromptWidgets)
        {
            if (w != null)
            {
                w.setHidden(true);
            }
        }
        activePromptWidgets.clear();
        activePromptWidget = null;
        activeEnterWidget = null;
        promptValueFilled = false;
    }

    /**
     * Populates the clickable suggested item row inside the GE search chatbox
     * when the player has not typed a search query yet.
     */
    public void showSuggestedItemInSearch(Suggestion suggestion)
    {
        activeSearchRowWidget = null;
        if (suggestion == null || !"buy".equalsIgnoreCase(suggestion.type))
        {
            return;
        }
        String typed = client.getVarcStrValue(VarClientID.MESLAYERINPUT);
        if (typed != null && !typed.isEmpty())
        {
            return;
        }

        Widget searchResults = client.getWidget(InterfaceID.Chatbox.MES_LAYER_SCROLLCONTENTS);
        if (searchResults == null || searchResults.isHidden())
        {
            return;
        }

        String itemName = suggestion.itemName != null ? suggestion.itemName : ("Item #" + suggestion.itemId);
        Widget[] children = searchResults.getChildren();
        boolean hasPrevSearch = children != null && children.length >= 4 && children[0] != null && children[1] != null;

        if (hasPrevSearch)
        {
            Widget bg = searchResults.getChild(0);
            bg.setHasListener(true);
            bg.setOnOpListener(SCRIPT_GE_SELECT_ITEM, suggestion.itemId, 84);
            bg.setOnKeyListener(SCRIPT_GE_SELECT_ITEM, suggestion.itemId, -2147483640);
            bg.setName("<col=ff9040>" + itemName + "</col>");
            bg.setAction(0, "Select");
            bg.revalidate();

            Widget label = searchResults.getChild(1);
            label.setText("GE Copilot:");
            label.setOriginalWidth(90);
            label.setXTextAlignment(WidgetTextAlignment.LEFT);
            label.revalidate();

            Widget nameW = searchResults.getChild(2);
            nameW.setText(itemName);
            nameW.revalidate();

            Widget iconW = searchResults.getChild(3);
            iconW.setItemId(suggestion.itemId);
            iconW.revalidate();

            activeSearchRowWidget = bg;
        }
        else
        {
            // Create the clickable row when OSRS hasn't built a "Last searched" row yet
            Widget bg = searchResults.createChild(0, WidgetType.RECTANGLE);
            bg.setFilled(true);
            bg.setTextColor(0xFFFFFF);
            bg.setOpacity(255);
            bg.setOriginalX(114);
            bg.setOriginalY(0);
            bg.setOriginalWidth(256);
            bg.setOriginalHeight(32);
            bg.setName("<col=ff9040>" + itemName + "</col>");
            bg.setAction(0, "Select");
            bg.setHasListener(true);
            bg.setOnOpListener(SCRIPT_GE_SELECT_ITEM, suggestion.itemId, 84);
            bg.setOnKeyListener(SCRIPT_GE_SELECT_ITEM, suggestion.itemId, -2147483640);
            bg.setOnMouseOverListener((JavaScriptCallback) ev -> bg.setOpacity(200));
            bg.setOnMouseLeaveListener((JavaScriptCallback) ev -> bg.setOpacity(255));
            bg.revalidate();

            Widget label = searchResults.createChild(1, WidgetType.TEXT);
            label.setText("GE Copilot:");
            label.setFontId(FontID.PLAIN_12);
            label.setTextColor(0x000000);
            label.setOriginalX(118);
            label.setOriginalY(0);
            label.setOriginalWidth(84);
            label.setOriginalHeight(32);
            label.setXTextAlignment(WidgetTextAlignment.LEFT);
            label.setYTextAlignment(WidgetTextAlignment.CENTER);
            label.revalidate();

            Widget nameW = searchResults.createChild(2, WidgetType.TEXT);
            nameW.setText(itemName);
            nameW.setFontId(FontID.PLAIN_12);
            nameW.setTextColor(0x000000);
            nameW.setOriginalX(244);
            nameW.setOriginalY(0);
            nameW.setOriginalWidth(124);
            nameW.setOriginalHeight(32);
            nameW.setXTextAlignment(WidgetTextAlignment.LEFT);
            nameW.setYTextAlignment(WidgetTextAlignment.CENTER);
            nameW.revalidate();

            Widget iconW = searchResults.createChild(3, WidgetType.GRAPHIC);
            iconW.setItemId(suggestion.itemId);
            iconW.setItemQuantity(1);
            iconW.setBorderType(1);
            iconW.setOriginalX(204);
            iconW.setOriginalY(0);
            iconW.setOriginalWidth(36);
            iconW.setOriginalHeight(32);
            iconW.revalidate();

            activeSearchRowWidget = bg;
        }
    }

    public static int resolveOpenGeItemId(Client client)
    {
        if (client == null)
        {
            return -1;
        }
        int openSlot = client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1;
        if (openSlot >= 0 && openSlot < 8)
        {
            GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
            if (offers != null && openSlot < offers.length && offers[openSlot] != null)
            {
                GrandExchangeOffer o = offers[openSlot];
                if (o.getState() != GrandExchangeOfferState.EMPTY && o.getItemId() > 0)
                {
                    return o.getItemId();
                }
            }
        }
        int searched = client.getVarpValue(VarPlayerID.TRADINGPOST_SEARCH);
        return searched > 0 ? searched : -1;
    }

    /**
     * Displays a clickable quantity/price button and an adjacent clickable "Enter"
     * button inside the chatbox when the player clicks the `...` Quantity or `...` Price
     * button on GE Setup.
     */
    public void showQuantityOrPricePrompt(Suggestion suggestion)
    {
        clearPromptWidget();

        Widget titleWidget = client.getWidget(InterfaceID.Chatbox.MES_TEXT);
        Widget parent = client.getWidget(InterfaceID.Chatbox.MES_LAYER);
        if (titleWidget == null || parent == null)
        {
            return;
        }
        String titleText = titleWidget.getText();
        if (titleText == null)
        {
            return;
        }

        String lowerTitle = titleText.toLowerCase(Locale.ROOT);
        boolean isQtyPrompt = titleText.equals("How many do you wish to buy?")
            || titleText.equals("How many do you wish to sell?")
            || lowerTitle.contains("how many");
        boolean isPricePrompt = titleText.equals("Set a price for each item:")
            || lowerTitle.contains("price");
        if (!isQtyPrompt && !isPricePrompt)
        {
            return;
        }

        boolean matchesSuggestion = false;
        if (suggestion != null)
        {
            int openSlot = client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1;
            int currentItem = resolveOpenGeItemId(client);
            boolean isSell = client.getVarbitValue(VarbitID.GE_NEWOFFER_TYPE) == 1;
            String offerType = isSell ? "sell" : "buy";
            if ("reprice".equalsIgnoreCase(suggestion.type))
            {
                if ((currentItem > 0 && currentItem == suggestion.itemId)
                    || (openSlot >= 0 && openSlot == suggestion.slot))
                {
                    matchesSuggestion = true;
                }
            }
            else if (currentItem > 0 && currentItem == suggestion.itemId && offerType.equalsIgnoreCase(suggestion.type))
            {
                matchesSuggestion = true;
            }
        }

        // Ensure clean vertical separation between our top touch bar (y=10..36) and MES_TEXT
        if (titleWidget.getOriginalY() < 44)
        {
            titleWidget.setOriginalY(44);
            titleWidget.revalidate();
        }

        int parentW = parent.getWidth() > 200 ? parent.getWidth() : 480;
        int pad = 14;
        int gap = 8;
        int enterW = 96;
        int barY = 10;
        int barH = 26;

        int setX = pad;
        int setW = Math.max(180, parentW - pad * 2 - gap - enterW);
        int enterX = matchesSuggestion ? (setX + setW + gap) : ((parentW - enterW) / 2);

        if (matchesSuggestion)
        {
            final long targetVal = isQtyPrompt ? suggestion.qty : suggestion.price;

            Widget setBg = parent.createChild(-1, WidgetType.RECTANGLE);
            setBg.setFilled(true);
            setBg.setTextColor(SET_BG_NORMAL);
            setBg.setOpacity(30);
            setBg.setYPositionMode(WidgetPositionMode.ABSOLUTE_TOP);
            setBg.setOriginalX(setX);
            setBg.setOriginalY(barY);
            setBg.setOriginalWidth(setW);
            setBg.setOriginalHeight(barH);
            setBg.setHasListener(false);
            setBg.revalidate();
            activePromptWidgets.add(setBg);

            Widget setBtn = parent.createChild(-1, WidgetType.TEXT);
            setBtn.setFontId(FontID.VERDANA_11_BOLD);
            setBtn.setTextColor(SET_TEXT_COLOR);
            setBtn.setTextShadowed(true);
            setBtn.setYPositionMode(WidgetPositionMode.ABSOLUTE_TOP);
            setBtn.setOriginalX(setX);
            setBtn.setOriginalY(barY);
            setBtn.setOriginalWidth(setW);
            setBtn.setOriginalHeight(barH);
            setBtn.setXTextAlignment(WidgetTextAlignment.CENTER);
            setBtn.setYTextAlignment(WidgetTextAlignment.CENTER);
            setBtn.setHasListener(true);
            setBtn.setOnMouseOverListener((JavaScriptCallback) ev -> setBg.setTextColor(SET_BG_HOVER));
            setBtn.setOnMouseLeaveListener((JavaScriptCallback) ev -> setBg.setTextColor(promptValueFilled ? SET_BG_FILLED : SET_BG_NORMAL));

            if (isQtyPrompt)
            {
                setBtn.setText("Set qty: " + NF.format(targetVal));
                setBtn.setAction(0, "Set quantity");
            }
            else
            {
                setBtn.setText("Set price: " + NF.format(targetVal) + " gp");
                setBtn.setAction(0, "Set price");
            }
            setBtn.setOnOpListener((JavaScriptCallback) ev -> {
                fillChatboxInput(targetVal);
                promptValueFilled = true;
                setBg.setTextColor(SET_BG_FILLED);
            });
            setBtn.revalidate();
            activePromptWidgets.add(setBtn);
            activePromptWidget = setBtn;
        }

        // Adjacent clickable "Enter" button for mobile players (1 tap = 1 Enter press)
        Widget enterBg = parent.createChild(-1, WidgetType.RECTANGLE);
        enterBg.setFilled(true);
        enterBg.setTextColor(ENTER_BG_NORMAL);
        enterBg.setOpacity(20);
        enterBg.setYPositionMode(WidgetPositionMode.ABSOLUTE_TOP);
        enterBg.setOriginalX(enterX);
        enterBg.setOriginalY(barY);
        enterBg.setOriginalWidth(enterW);
        enterBg.setOriginalHeight(barH);
        enterBg.setHasListener(false);
        enterBg.revalidate();
        activePromptWidgets.add(enterBg);

        Widget enterBtn = parent.createChild(-1, WidgetType.TEXT);
        enterBtn.setFontId(FontID.BOLD_12);
        enterBtn.setTextColor(ENTER_TEXT_COLOR);
        enterBtn.setTextShadowed(true);
        enterBtn.setText("Enter");
        enterBtn.setAction(0, "Enter");
        enterBtn.setYPositionMode(WidgetPositionMode.ABSOLUTE_TOP);
        enterBtn.setOriginalX(enterX);
        enterBtn.setOriginalY(barY);
        enterBtn.setOriginalWidth(enterW);
        enterBtn.setOriginalHeight(barH);
        enterBtn.setXTextAlignment(WidgetTextAlignment.CENTER);
        enterBtn.setYTextAlignment(WidgetTextAlignment.CENTER);
        enterBtn.setHasListener(true);
        enterBtn.setOnMouseOverListener((JavaScriptCallback) ev -> enterBg.setTextColor(ENTER_BG_HOVER));
        enterBtn.setOnMouseLeaveListener((JavaScriptCallback) ev -> enterBg.setTextColor(ENTER_BG_NORMAL));
        enterBtn.setOnOpListener((JavaScriptCallback) ev -> submitChatboxEnter());
        enterBtn.revalidate();
        activePromptWidgets.add(enterBtn);
        activeEnterWidget = enterBtn;
    }

    private void fillChatboxInput(long value)
    {
        Widget input = client.getWidget(InterfaceID.Chatbox.MES_TEXT2);
        if (input != null)
        {
            input.setText(value + "*");
        }
        client.setVarcStrValue(VarClientID.MESLAYERINPUT, String.valueOf(value));
    }

    /**
     * Dispatches a single Enter key press to the game canvas when the player explicitly
     * taps the on-screen "Enter" button (1 tap = 1 key press, equivalent to an on-screen key).
     */
    private void submitChatboxEnter()
    {
        Canvas canvas = client.getCanvas();
        if (canvas == null)
        {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            long now = System.currentTimeMillis();
            KeyEvent pressed = new KeyEvent(
                canvas, KeyEvent.KEY_PRESSED, now, 0, KeyEvent.VK_ENTER, '\n', KeyEvent.KEY_LOCATION_STANDARD);
            KeyEvent typed = new KeyEvent(
                canvas, KeyEvent.KEY_TYPED, now, 0, KeyEvent.VK_UNDEFINED, '\n', KeyEvent.KEY_LOCATION_UNKNOWN);
            KeyEvent released = new KeyEvent(
                canvas, KeyEvent.KEY_RELEASED, now, 0, KeyEvent.VK_ENTER, '\n', KeyEvent.KEY_LOCATION_STANDARD);

            if (canvas.isFocusOwner())
            {
                canvas.dispatchEvent(pressed);
                canvas.dispatchEvent(typed);
                canvas.dispatchEvent(released);
            }
            else
            {
                canvas.requestFocusInWindow();
                KeyListener[] listeners = canvas.getKeyListeners();
                if (listeners != null && listeners.length > 0)
                {
                    for (KeyListener kl : listeners)
                    {
                        kl.keyPressed(pressed);
                        if (pressed.isConsumed()) break;
                    }
                    for (KeyListener kl : listeners)
                    {
                        kl.keyTyped(typed);
                        if (typed.isConsumed()) break;
                    }
                    for (KeyListener kl : listeners)
                    {
                        kl.keyReleased(released);
                        if (released.isConsumed()) break;
                    }
                }
                else
                {
                    canvas.dispatchEvent(pressed);
                    canvas.dispatchEvent(typed);
                    canvas.dispatchEvent(released);
                }
            }
        });
    }
}
