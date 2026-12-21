package com.jblors.rlm.plugins.gecopilot;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Range;

@ConfigGroup("rlmgecopilot")
public interface GeCopilotConfig extends Config
{
    @ConfigSection(
        name = "Flipping Strategy",
        description = "Risk level, adjust frequency, sell-only mode, profit floor, and slot reservation.",
        position = 0
    )
    String strategySection = "strategy";

    @ConfigSection(
        name = "Market Data & Privacy",
        description = "100% on-device scoring. Makes read-only GET requests to OSRS Wiki Prices API v2; never uploads your offers, coins, or account data.",
        position = 1
    )
    String dataSection = "data";

    @ConfigSection(
        name = "Display & Overlays",
        description = "Visual hints in the Grand Exchange interface (never automates clicks or typing).",
        position = 2
    )
    String displaySection = "display";

    @ConfigItem(
        keyName = "tradingMode",
        name = "Trading Strategy",
        description = "Flip (Alpha v5 active), Swing (4h-24h overnight dips & daily cycles), or Arb (GE Item Sets & Bob Barter Potion Decanting).",
        section = strategySection,
        position = 0
    )
    default TradingMode tradingMode()
    {
        return TradingMode.FLIP;
    }

    @ConfigItem(
        keyName = "enableAntiCrowd",
        name = "Anti-Crowd Feedback",
        description = "Automatically deprioritize items where your buy offers repeatedly get outbid or cancelled unfilled, and boost items that fill cleanly.",
        section = strategySection,
        position = 1
    )
    default boolean enableAntiCrowd()
    {
        return true;
    }

    @ConfigItem(
        keyName = "riskProfile",
        name = "Risk Level",
        description = "Low / Safe (25%/item), Med / Balanced (35%/item), High / Aggressive (50%/item + dump alerts).",
        section = strategySection,
        position = 2
    )
    default MarketModels.RiskProfile riskProfile()
    {
        return MarketModels.RiskProfile.BALANCED;
    }

    @ConfigItem(
        keyName = "adjustMode",
        name = "Adjust Offer Frequency",
        description = "How often you adjust offers (5m active, 30m standard, 2h/8h/24h passive holds).",
        section = strategySection,
        position = 3
    )
    default AdjustMode adjustMode()
    {
        return AdjustMode.THIRTY_MIN;
    }

    @ConfigItem(
        keyName = "sellOnlyMode",
        name = "Sell-Only Mode",
        description = "Stop all new buy suggestions and liquidate held items / open buy offers.",
        section = strategySection,
        position = 2
    )
    default boolean sellOnlyMode()
    {
        return false;
    }

    @ConfigItem(
        keyName = "f2pOnlyMode",
        name = "F2P-Only Mode",
        description = "Restrict suggestions to F2P items even on a members world.",
        section = strategySection,
        position = 3
    )
    default boolean f2pOnlyMode()
    {
        return false;
    }

    @Range(min = 0, max = 10000000)
    @ConfigItem(
        keyName = "minPredictedProfitGp",
        name = "Min. Predicted Profit (gp)",
        description = "Skip buy suggestions whose expected after-tax profit is below this amount (0 = off).",
        section = strategySection,
        position = 4
    )
    default int minPredictedProfitGp()
    {
        return 0;
    }

    @Range(min = 0, max = 7)
    @ConfigItem(
        keyName = "reservedSlots",
        name = "Reserved GE Slots",
        description = "Keep this many GE slots free for your own personal trades.",
        section = strategySection,
        position = 5
    )
    default int reservedSlots()
    {
        return 0;
    }

    @Range(min = 0, max = 90)
    @ConfigItem(
        keyName = "cashReservePct",
        name = "Cash Reserve (%)",
        description = "Percentage of coins to keep unallocated.",
        section = strategySection,
        position = 6
    )
    default int cashReservePct()
    {
        return 5;
    }

    @ConfigItem(
        keyName = "includeBankItems",
        name = "Sell From Bank (Opt-In)",
        description = "Include items seen in your bank container so GE Copilot can suggest selling them.",
        section = strategySection,
        position = 7
    )
    default boolean includeBankItems()
    {
        return false;
    }

    @Range(min = 5, max = 240)
    @ConfigItem(
        keyName = "skipMinutes",
        name = "Skip Duration (min)",
        description = "How long to hide an item after tapping Skip.",
        section = strategySection,
        position = 8
    )
    default int skipMinutes()
    {
        return 30;
    }

    @ConfigItem(
        keyName = "enableWikiSync",
        name = "Enable OSRS Wiki Price Sync",
        description = "Fetches live public GE prices from prices.runescape.wiki/api/v2/osrs (read-only; no personal/account data is ever sent).",
        section = dataSection,
        position = 0
    )
    default boolean enableWikiSync()
    {
        return true;
    }

    @ConfigItem(
        keyName = "showGeOverlay",
        name = "Show GE Interface Highlights",
        description = "Draw colour-coded slot borders, Collect highlights, and price/quantity hint badges over the Grand Exchange (visual only).",
        section = displaySection,
        position = 0
    )
    default boolean showGeOverlay()
    {
        return true;
    }

    @ConfigItem(
        keyName = "swapAbortLeftClick",
        name = "Swap Left-Click to Modify / Abort",
        description = "Promotes 'Modify offer' to left-click on GE slots to reprice, and 'Abort offer' on slots to cancel (1 tap = 1 action).",
        section = displaySection,
        position = 1
    )
    default boolean swapAbortLeftClick()
    {
        return true;
    }

    @ConfigItem(
        keyName = "enablePriceGraphMenu",
        name = "Enable Price Graph Menu Option",
        description = "Adds a 'GE Copilot graph' right-click option on Grand Exchange offers to open the interactive price & volume graph.",
        section = displaySection,
        position = 2
    )
    default boolean enablePriceGraphMenu()
    {
        return true;
    }

    @ConfigItem(
        keyName = "enableChatNotifications",
        name = "Enable Chat Notifications",
        description = "Prints GE Copilot buy, sell, and abort suggestions in the game chatbox whenever the top suggestion changes.",
        section = displaySection,
        position = 3
    )
    default boolean enableChatNotifications()
    {
        return true;
    }
}
