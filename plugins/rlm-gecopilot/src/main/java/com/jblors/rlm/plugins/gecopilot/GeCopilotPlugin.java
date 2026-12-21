package com.jblors.rlm.plugins.gecopilot;

import com.google.gson.Gson;
import com.google.inject.Provides;
import com.jblors.rlm.plugins.gecopilot.GeMaths.BuyLimitTracker;
import com.jblors.rlm.plugins.gecopilot.LocalStore.AccountData;
import com.jblors.rlm.plugins.gecopilot.LocalStore.FiveMinCache;
import com.jblors.rlm.plugins.gecopilot.LocalStore.HourlyCache;
import com.jblors.rlm.plugins.gecopilot.LocalStore.MappingCache;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PortfolioState;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.text.NumberFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.inject.Inject;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.Menu;
import net.runelite.api.MenuAction;
import net.runelite.api.MenuEntry;
import net.runelite.api.WorldType;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.GrandExchangeOfferChanged;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.MenuOpened;
import net.runelite.api.events.PostMenuSort;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.VarClientIntChanged;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.ItemID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.util.Text;
import net.runelite.client.RuneLite;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageBuilder;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.ImageUtil;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone on-device GE Copilot plugin for RuneLite Mobile (Java 11).
 *
 * Strictly suggestion-only:
 * - Never clicks, types, injects menu entries, places, modifies, or cancels any GE offer.
 * - Uses a dedicated background worker so Wiki HTTP sync never stalls RuneLite's executor,
 *   and catches all Throwables so status banners never freeze on "Syncing...".
 */
@PluginDescriptor(
    name = RlmName.PREFIX + "GE Copilot",
    description = "On-device suggestion-only Grand Exchange flipping assistant (after 2% tax, scam-filtered, 5m-24h modes, sell-only). Never automates input.",
    tags = {"grand exchange", "ge", "flipping", "merch", "profit", "mobile"}
)
public final class GeCopilotPlugin extends Plugin
{
    private static final Logger log = LoggerFactory.getLogger(GeCopilotPlugin.class);
    private static final String CONFIG_GROUP = "rlmgecopilot";

    private static final Color COLOR_INFO = new Color(158, 195, 255);
    private static final Color COLOR_WARN = new Color(245, 197, 66);
    private static final Color COLOR_ERR = new Color(248, 88, 80);

    @Inject private Client client;
    @Inject private ClientThread clientThread;
    @Inject private ChatMessageManager chatMessageManager;
    @Inject private GeCopilotConfig config;
    @Inject private ConfigManager configManager;
    @Inject private ClientToolbar clientToolbar;
    @Inject private OverlayManager overlayManager;
    @Inject private ItemManager itemManager;
    @Inject private OkHttpClient okHttpClient;
    @Inject private Gson gson;
    @Inject private ScheduledExecutorService scheduler;
    @Inject private GeCopilotOverlay overlay;

    private ExecutorService worker;
    private RiskEngine riskEngine;
    private FlipEngine flipEngine;
    private WikiMarketClient wikiClient;
    private LocalStore localStore;
    private BuyLimitTracker buyLimitTracker;
    private FifoProfitTracker fifoTracker;
    private GeChatboxHelper chatboxHelper;
    private PredictionAccuracyTracker accuracyTracker;
    private AlphaV5Engine alphaV5Engine;
    private ArbitrageEngine arbitrageEngine;
    private SwingEngine swingEngine;
    private CrowdFeedbackTracker crowdTracker;
    private FcComparisonLogger fcComparisonLogger;

    private GeCopilotPanel panel;
    private GePriceGraphFrame priceGraphFrame;
    private NavigationButton navButton;
    private ScheduledFuture<?> wikiPollTask;

    private final Map<Integer, OpenOffer> slotOffers = new ConcurrentHashMap<>();
    private final Map<Integer, int[]> lastFillSnap = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastSpentSnap = new ConcurrentHashMap<>();
    private final Map<Integer, Long> offerFirstSeen = new ConcurrentHashMap<>();

    private final Map<Integer, Integer> cachedInventory = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> cachedBank = new ConcurrentHashMap<>();
    private final Set<Integer> playerBlocklist = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Long> skippedItems = new ConcurrentHashMap<>();
    private final Map<String, List<Double>> playerFillHistory = new ConcurrentHashMap<>();
    // Cached live Alpha v5 [buyPrice, sellPrice] per item for open GE offers so manual Modify gets 1-click pricing
    private final Map<Integer, long[]> cachedOfferPrices = new ConcurrentHashMap<>();

    private final AtomicReference<AllocationResult> lastResult = new AtomicReference<>();
    private final AtomicBoolean syncInFlight = new AtomicBoolean(false);
    private final AtomicBoolean enrichInFlight = new AtomicBoolean(false);

    private volatile long cachedCoins = 0L;
    private volatile boolean cachedMembers = true;
    private volatile boolean paused = false;
    private volatile boolean loggedIn = false;
    private volatile String activeAccountKey = "default";
    private volatile long sessionStartEpochSec = 0L;
    private volatile String lastChatSuggestionKey = null;
    private volatile long lastEnrichEpochSec = 0L;

    @Provides
    GeCopilotConfig provideConfig(ConfigManager cm)
    {
        return cm.getConfig(GeCopilotConfig.class);
    }

    @Override
    protected void startUp()
    {
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ge-copilot-worker");
            t.setDaemon(true);
            return t;
        });

        riskEngine = new RiskEngine();
        flipEngine = new FlipEngine(riskEngine);
        wikiClient = new WikiMarketClient(okHttpClient, gson);
        File dataDir = new File(RuneLite.RUNELITE_DIR, "ge-copilot");
        localStore = new LocalStore(dataDir, gson);
        buyLimitTracker = new BuyLimitTracker();
        fifoTracker = new FifoProfitTracker(riskEngine.getTaxExempt());
        chatboxHelper = new GeChatboxHelper(client);
        accuracyTracker = new PredictionAccuracyTracker(dataDir, riskEngine.getTaxExempt());
        alphaV5Engine = AlphaV5Engine.loadDefault(riskEngine.getTaxExempt());
        arbitrageEngine = new ArbitrageEngine(riskEngine.getTaxExempt());
        swingEngine = new SwingEngine(riskEngine.getTaxExempt());
        crowdTracker = new CrowdFeedbackTracker();
        fcComparisonLogger = new FcComparisonLogger(dataDir, gson);
        sessionStartEpochSec = Instant.now().getEpochSecond();

        panel = new GeCopilotPanel(itemManager, new GeCopilotPanel.Callbacks()
        {
            @Override
            public void onRefresh()
            {
                clientThread.invokeLater(() -> {
                    readCurrentClientContainers();
                    triggerWikiSyncAndRecompute(true);
                });
            }

            @Override
            public void onSkip(int itemId)
            {
                long now = Instant.now().getEpochSecond();
                skippedItems.put(itemId, now + config.skipMinutes() * 60L);
                if (crowdTracker != null && config.enableAntiCrowd())
                {
                    crowdTracker.recordSkip(itemId, now);
                }
                saveAccountAsync();
                recomputeSuggestionsAsync();
            }

            @Override
            public void onBlock(int itemId)
            {
                playerBlocklist.add(itemId);
                saveAccountAsync();
                recomputeSuggestionsAsync();
            }

            @Override
            public void onTradingModeSelected(TradingMode mode)
            {
                configManager.setConfiguration(CONFIG_GROUP, "tradingMode", mode);
            }

            @Override
            public void onRiskSelected(RiskProfile risk)
            {
                configManager.setConfiguration(CONFIG_GROUP, "riskProfile", risk);
            }

            @Override
            public void onAdjustSelected(AdjustMode mode)
            {
                configManager.setConfiguration(CONFIG_GROUP, "adjustMode", mode);
            }

            @Override
            public void onSellOnlyToggled(boolean enabled)
            {
                configManager.setConfiguration(CONFIG_GROUP, "sellOnlyMode", enabled);
            }

            @Override
            public void onPauseToggled(boolean isPaused)
            {
                paused = isPaused;
                if (paused)
                {
                    panel.setStatus("Paused", COLOR_WARN);
                }
                else
                {
                    recomputeSuggestionsAsync();
                }
            }

            @Override
            public void onMinProfitSelected(int minProfitGp)
            {
                configManager.setConfiguration(CONFIG_GROUP, "minPredictedProfitGp", minProfitGp);
            }

            @Override
            public void onReservedSlotsSelected(int reservedSlots)
            {
                configManager.setConfiguration(CONFIG_GROUP, "reservedSlots", reservedSlots);
            }

            @Override
            public void onResetSession()
            {
                sessionStartEpochSec = Instant.now().getEpochSecond();
                saveAccountAsync();
                refreshStatsUi();
            }

            @Override
            public void onOpenGraph(int itemId, Long offerPrice, String offerLabel)
            {
                openPriceGraph(itemId, offerPrice, offerLabel);
            }
        });
        syncPanelModes();
        panel.setFcSamplesLogged(fcComparisonLogger.getTotalLogged());

        BufferedImage icon = ImageUtil.loadImageResource(getClass(), "icon.png");
        navButton = NavigationButton.builder()
            .tooltip("GE Copilot")
            .icon(icon)
            .priority(5)
            .panel(panel)
            .build();
        clientToolbar.addNavigation(navButton);
        overlayManager.add(overlay);

        // Load disk caches off the EDT/client thread so startup never blocks the UI
        worker.execute(() -> {
            try
            {
                panel.setStatus("Loading cache...", COLOR_INFO);
                MappingCache mc = localStore.loadMappingCache();
                if (mc != null) wikiClient.loadCachedMappings(mc.items, mc.savedAt);
                FiveMinCache fmc = localStore.loadFiveMinCache();
                if (fmc != null) wikiClient.loadCached5m(fmc.buckets);
                HourlyCache hc = localStore.loadHourlyCache();
                if (hc != null) wikiClient.loadCachedHourly(hc.buckets);
            }
            catch (Throwable t)
            {
                log.warn("Cache load skipped: {}", t.getMessage());
            }
            triggerWikiSyncAndRecompute(true);
        });

        wikiPollTask = scheduler.scheduleWithFixedDelay(this::scheduledWikiTick, 30, 30, TimeUnit.SECONDS);

        loggedIn = (client.getGameState() == GameState.LOGGED_IN);
        if (loggedIn)
        {
            clientThread.invokeLater(this::onLoggedInInit);
        }
        log.info("GE Copilot Mobile started");
    }

    @Override
    protected void shutDown()
    {
        if (wikiPollTask != null)
        {
            wikiPollTask.cancel(false);
            wikiPollTask = null;
        }
        saveAccountState();
        if (worker != null)
        {
            worker.shutdownNow();
            worker = null;
        }
        overlayManager.remove(overlay);
        if (chatboxHelper != null && clientThread != null)
        {
            final GeChatboxHelper helperToClear = chatboxHelper;
            clientThread.invokeLater(helperToClear::clearPromptWidget);
        }
        if (priceGraphFrame != null)
        {
            final GePriceGraphFrame frameToClose = priceGraphFrame;
            priceGraphFrame = null;
            javax.swing.SwingUtilities.invokeLater(frameToClose::dispose);
        }
        if (navButton != null)
        {
            clientToolbar.removeNavigation(navButton);
            navButton = null;
        }
        slotOffers.clear();
        lastFillSnap.clear();
        lastSpentSnap.clear();
        offerFirstSeen.clear();
        cachedOfferPrices.clear();
        cachedInventory.clear();
        cachedBank.clear();
        lastResult.set(null);
        lastChatSuggestionKey = null;
        paused = false;
        loggedIn = false;
        syncInFlight.set(false);
        enrichInFlight.set(false);
        fcComparisonLogger = null;
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event)
    {
        loggedIn = (event.getGameState() == GameState.LOGGED_IN);
        if (loggedIn)
        {
            clientThread.invokeLater(this::onLoggedInInit);
        }
        else if (event.getGameState() == GameState.LOGIN_SCREEN)
        {
            saveAccountAsync();
            slotOffers.clear();
            cachedInventory.clear();
            cachedBank.clear();
            cachedCoins = 0L;
        }
    }

    @Subscribe
    public void onGrandExchangeOfferChanged(GrandExchangeOfferChanged event)
    {
        long now = Instant.now().getEpochSecond();
        cachedMembers = client.getWorldType().contains(WorldType.MEMBERS);
        processOfferUpdate(event.getSlot(), event.getOffer(), now, true);
        recomputeSuggestionsAsync();
    }

    @Subscribe
    public void onItemContainerChanged(ItemContainerChanged event)
    {
        int id = event.getContainerId();
        if (id == InventoryID.INV)
        {
            readInventory(event.getItemContainer());
            recomputeSuggestionsAsync();
        }
        else if (id == InventoryID.BANK && config.includeBankItems())
        {
            readBank(event.getItemContainer());
            recomputeSuggestionsAsync();
        }
    }

    @Subscribe
    public void onConfigChanged(ConfigChanged event)
    {
        if (!CONFIG_GROUP.equals(event.getGroup()))
        {
            return;
        }
        syncPanelModes();
        panel.setFcSamplesLogged(fcComparisonLogger.getTotalLogged());
        if (!config.includeBankItems())
        {
            cachedBank.clear();
        }
        recomputeSuggestionsAsync();
    }

    @Subscribe
    public void onScriptPostFired(ScriptPostFired event)
    {
        if (event.getScriptId() == GeChatboxHelper.SCRIPT_GE_SEARCH_BUILD && chatboxHelper != null)
        {
            chatboxHelper.showSuggestedItemInSearch(getActiveSuggestion());
        }
    }

    @Subscribe
    public void onVarClientIntChanged(VarClientIntChanged event)
    {
        if (event.getIndex() != VarClientID.MESLAYERMODE || chatboxHelper == null)
        {
            return;
        }
        int inputType = client.getVarcIntValue(VarClientID.MESLAYERMODE);
        if (inputType == GeChatboxHelper.INPUT_TYPE_GE_SEARCH)
        {
            clientThread.invokeLater(() -> chatboxHelper.showSuggestedItemInSearch(getActiveSuggestion()));
        }
        else if (inputType == GeChatboxHelper.INPUT_TYPE_INT || inputType == GeChatboxHelper.INPUT_TYPE_LONG)
        {
            clientThread.invokeLater(() -> chatboxHelper.showQuantityOrPricePrompt(getMatchingSuggestionForOpenGe()));
        }
        else
        {
            chatboxHelper.clearPromptWidget();
        }
    }

    @Subscribe
    public void onGameTick(GameTick event)
    {
        if (fcComparisonLogger == null || client == null)
        {
            return;
        }
        int inputType = client.getVarcIntValue(VarClientID.MESLAYERMODE);
        if (inputType != GeChatboxHelper.INPUT_TYPE_INT && inputType != GeChatboxHelper.INPUT_TYPE_LONG)
        {
            return;
        }
        FcComparisonLogger.WidgetObservation obs = FcComparisonLogger.scanOpenPricePrompt(client, chatboxHelper);
        if (obs != null)
        {
            logFcComparisonAsync("chatbox_widget", obs.itemId, obs.side, obs.price, null, obs.rawText);
        }
    }

    @Subscribe
    public void onChatMessage(ChatMessage event)
    {
        if (fcComparisonLogger == null || event == null)
        {
            return;
        }
        FcComparisonLogger.ChatObservation obs = FcComparisonLogger.parseChatSuggestion(event.getMessage());
        if (obs == null || worker == null || worker.isShutdown())
        {
            return;
        }
        worker.execute(() -> {
            if (wikiClient == null) return;
            int itemId = wikiClient.findItemIdByName(obs.itemName);
            if (itemId > 0)
            {
                recordFcComparisonOnWorker("chat_message", itemId, obs.side, obs.price, obs.qty, obs.rawText);
            }
        });
    }

    private void logFcComparisonAsync(String source, int itemId, String side, long fcPrice, Long fcQty, String rawText)
    {
        if (worker == null || worker.isShutdown() || fcComparisonLogger == null)
        {
            return;
        }
        worker.execute(() -> recordFcComparisonOnWorker(source, itemId, side, fcPrice, fcQty, rawText));
    }

    private void recordFcComparisonOnWorker(String source, int itemId, String side, long fcPrice, Long fcQty, String rawText)
    {
        FcComparisonLogger logger = fcComparisonLogger;
        if (logger == null) return;
        int count = logger.recordComparison(
            source,
            itemId,
            side,
            fcPrice,
            fcQty,
            rawText,
            config != null ? config.adjustMode().minutes : 30,
            config != null ? config.riskProfile().name() : "MEDIUM",
            wikiClient,
            alphaV5Engine,
            flipEngine,
            riskEngine,
            riskEngine != null ? riskEngine.getTaxExempt() : GeMaths.getTaxExemptIds()
        );
        if (count > 0 && panel != null)
        {
            panel.setFcSamplesLogged(count);
        }
    }

    /**
     * Adds a purely informational "GE Copilot graph" right-click menu entry on Grand Exchange
     * offer slots (and GE setup/details screens) to open the interactive price & volume graph.
     */
    @Subscribe
    public void onMenuOpened(MenuOpened event)
    {
        if (!config.enablePriceGraphMenu())
        {
            return;
        }
        MenuEntry[] entries = event.getMenuEntries();
        if (entries == null || entries.length == 0)
        {
            return;
        }
        int targetItemId = -1;
        Long offerPrice = null;
        String offerLabel = "offer buy price";

        for (MenuEntry entry : entries)
        {
            if (entry == null) continue;
            int widgetId = entry.getParam1();
            if (widgetId < InterfaceID.GeOffers.INDEX_0 || widgetId > InterfaceID.GeOffers.INDEX_7)
            {
                if (entry.getWidget() != null)
                {
                    widgetId = entry.getWidget().getId();
                }
            }
            int slot = widgetId - InterfaceID.GeOffers.INDEX_0;
            if (slot >= 0 && slot < 8)
            {
                OpenOffer offer = slotOffers.get(slot);
                if (offer != null && offer.itemId > 0)
                {
                    targetItemId = offer.itemId;
                    offerPrice = offer.price;
                    offerLabel = offer.state.startsWith("SELL") ? "offer sell price" : "offer buy price";
                    break;
                }
            }
            // Also support right-clicking inside GE Setup / Offer Details window
            if (widgetId == InterfaceID.GeOffers.SETUP || widgetId == InterfaceID.GeOffers.DETAILS)
            {
                int selectedItem = client.getVarpValue(VarPlayerID.TRADINGPOST_SEARCH);
                if (selectedItem > 0)
                {
                    targetItemId = selectedItem;
                    offerLabel = "suggested buy";
                    break;
                }
            }
        }

        if (targetItemId <= 0)
        {
            return;
        }

        // Prevent duplicate insertion if already present
        for (MenuEntry entry : entries)
        {
            if (entry != null && "GE Copilot graph".equals(entry.getOption()))
            {
                return;
            }
        }

        final int itemToOpen = targetItemId;
        final Long priceToShow = offerPrice;
        final String labelToShow = offerLabel;
        Menu menu = client.getMenu();
        if (menu != null)
        {
            menu.createMenuEntry(1)
                .setOption("GE Copilot graph")
                .setTarget("")
                .setType(MenuAction.RUNELITE)
                .onClick(e -> openPriceGraph(itemToOpen, priceToShow, labelToShow));
        }
    }

    public void openPriceGraph(int itemId, Long offerPrice, String offerLabel)
    {
        if (itemId <= 0 || wikiClient == null || worker == null || worker.isShutdown())
        {
            return;
        }
        worker.execute(() -> {
            try
            {
                long now = Instant.now().getEpochSecond();
                ItemFeatures feat = wikiClient.buildItemFeatures(itemId, now, riskEngine);
                String name = feat != null && feat.name != null ? feat.name : wikiClient.getItemName(itemId);
                FlipEngine.PricePair suggested = null;
                AlphaV5Engine.AlphaPrediction alphaPred = null;
                if (alphaV5Engine != null && alphaV5Engine.isReady())
                {
                    alphaPred = alphaV5Engine.predictItem(itemId, config.adjustMode().minutes);
                    if (alphaPred != null)
                    {
                        suggested = alphaPred.pricePair;
                    }
                }
                if (suggested == null && feat != null && flipEngine != null)
                {
                    long refP = feat.low != null ? feat.low : (feat.high != null ? feat.high : 0L);
                    RiskEngine.TierCfg tc = riskEngine.getTierCfg(RiskEngine.classifyTier(refP));
                    suggested = flipEngine.selectPrices(feat, tc, config.adjustMode());
                }
                final ItemFeatures finalFeat = feat;
                final FlipEngine.PricePair finalSuggested = suggested;
                final AlphaV5Engine.AlphaPrediction finalAlphaPred = alphaPred;
                final String finalName = name;
                javax.swing.SwingUtilities.invokeLater(() -> {
                    if (priceGraphFrame == null)
                    {
                        priceGraphFrame = new GePriceGraphFrame(wikiClient, itemManager, worker, flipEngine != null ? flipEngine.getQuantileModel() : null);
                    }
                    priceGraphFrame.showItem(itemId, finalName, finalFeat, finalSuggested, finalAlphaPred, offerPrice, offerLabel);
                });
            }
            catch (Throwable t)
            {
                log.warn("Failed to open GE Copilot price graph for item {}", itemId, t);
            }
        });
    }

    /**
     * Standard RuneLite Menu Entry Swapper pattern: promotes the existing "Modify offer"
     * entry to left-click on GE slots that GE Copilot recommends repricing, and "Abort offer"
     * on slots recommended for cancellation. Never injects entries or automates clicks (1 tap = 1 player action).
     */
    @Subscribe
    public void onPostMenuSort(PostMenuSort event)
    {
        if (!config.swapAbortLeftClick() || client.isMenuOpen())
        {
            return;
        }
        Menu menu = client.getMenu();
        if (menu == null)
        {
            return;
        }
        MenuEntry[] entries = menu.getMenuEntries();
        if (entries == null || entries.length < 2)
        {
            return;
        }
        AllocationResult res = lastResult.get();
        if (res == null || res.suggestions == null || res.suggestions.isEmpty())
        {
            return;
        }
        int swapIdx = -1;
        for (int i = 0; i < entries.length; i++)
        {
            MenuEntry entry = entries[i];
            if (entry == null)
            {
                continue;
            }
            String rawOpt = entry.getOption();
            if (rawOpt == null)
            {
                continue;
            }
            String opt = Text.removeTags(rawOpt).trim();
            boolean isModifyOpt = opt.regionMatches(true, 0, "Modify", 0, "Modify".length());
            boolean isAbortOpt = "Abort offer".equalsIgnoreCase(opt);
            if (!isModifyOpt && !isAbortOpt)
            {
                continue;
            }
            int widgetId = entry.getParam1();
            if (widgetId < InterfaceID.GeOffers.INDEX_0 || widgetId > InterfaceID.GeOffers.INDEX_7)
            {
                if (entry.getWidget() != null)
                {
                    widgetId = entry.getWidget().getId();
                }
            }
            int slot = widgetId - InterfaceID.GeOffers.INDEX_0;
            if (slot < 0 || slot >= 8)
            {
                continue;
            }
            OpenOffer offer = slotOffers.get(slot);
            if (isModifyOpt && shouldSwapModifyForSlot(slot, res, offer))
            {
                swapIdx = i;
                break;
            }
            if (isAbortOpt && shouldSwapAbortForSlot(slot, res, offer))
            {
                swapIdx = i;
                break;
            }
        }
        if (swapIdx >= 0 && swapIdx < entries.length - 1)
        {
            MenuEntry targetEntry = entries[swapIdx];
            System.arraycopy(entries, swapIdx + 1, entries, swapIdx, entries.length - 1 - swapIdx);
            entries[entries.length - 1] = targetEntry;
            menu.setMenuEntries(entries);
        }
    }

    /**
     * Returns true when an active GE slot should have its left-click menu option swapped
     * to "Modify offer" (price changes / reprices, including sell cut-loss price adjustments).
     */
    public static boolean shouldSwapModifyForSlot(int slot, AllocationResult res, OpenOffer offer)
    {
        if (slot < 0 || slot >= 8 || res == null || res.suggestions == null || offer == null)
        {
            return false;
        }
        if (!"BUYING".equalsIgnoreCase(offer.state) && !"SELLING".equalsIgnoreCase(offer.state))
        {
            return false;
        }
        for (Suggestion s : res.suggestions)
        {
            if (s != null && s.slot == slot && "reprice".equalsIgnoreCase(s.type))
            {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true when an active GE slot should have its left-click menu option swapped
     * from "View offer" to "Abort offer" (full cancellations or sell-only open buy cancels).
     */
    public static boolean shouldSwapAbortForSlot(int slot, AllocationResult res, OpenOffer offer)
    {
        if (slot < 0 || slot >= 8 || res == null || res.suggestions == null || offer == null)
        {
            return false;
        }
        if (!"BUYING".equalsIgnoreCase(offer.state) && !"SELLING".equalsIgnoreCase(offer.state))
        {
            return false;
        }
        for (Suggestion s : res.suggestions)
        {
            if (s != null && s.slot == slot)
            {
                if ("cancel".equalsIgnoreCase(s.type))
                {
                    return true;
                }
                if ("sell".equalsIgnoreCase(s.type) && "BUYING".equalsIgnoreCase(offer.state))
                {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the suggestion matching the currently open GE slot / setup item.
     * Prefers the currently selected panel suggestion, but also matches any open slot's
     * "reprice" suggestion if the player clicked Modify on another slot directly.
     */
    public Suggestion getMatchingSuggestionForOpenGe()
    {
        Suggestion active = getActiveSuggestion();
        int openSlot = client != null ? (client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1) : -1;
        int currentItem = GeChatboxHelper.resolveOpenGeItemId(client);
        boolean isSell = client != null && client.getVarbitValue(VarbitID.GE_NEWOFFER_TYPE) == 1;
        String offerType = isSell ? "sell" : "buy";

        if (active != null)
        {
            if (currentItem > 0 && currentItem == active.itemId
                && ("reprice".equalsIgnoreCase(active.type) || offerType.equalsIgnoreCase(active.type)))
            {
                return active;
            }
            if (openSlot >= 0 && active.slot == openSlot && "reprice".equalsIgnoreCase(active.type))
            {
                return active;
            }
        }
        AllocationResult res = lastResult.get();
        if (res != null && res.suggestions != null)
        {
            for (Suggestion s : res.suggestions)
            {
                if (s == null || !"reprice".equalsIgnoreCase(s.type))
                {
                    continue;
                }
                if ((openSlot >= 0 && s.slot == openSlot) || (currentItem > 0 && s.itemId == currentItem))
                {
                    return s;
                }
            }
            if (currentItem > 0)
            {
                for (Suggestion s : res.suggestions)
                {
                    if (s != null && s.itemId == currentItem && offerType.equalsIgnoreCase(s.type))
                    {
                        return s;
                    }
                }
            }
        }
        if (openSlot >= 0 && openSlot < 8)
        {
            OpenOffer open = slotOffers.get(openSlot);
            if (open != null && open.itemId > 0
                && ("BUYING".equalsIgnoreCase(open.state) || "SELLING".equalsIgnoreCase(open.state)))
            {
                long[] pair = cachedOfferPrices.get(open.itemId);
                if (pair != null)
                {
                    long suggestedPrice = "SELLING".equalsIgnoreCase(open.state) ? pair[1] : pair[0];
                    if (suggestedPrice > 0L)
                    {
                        Suggestion fallback = new Suggestion();
                        fallback.type = "reprice";
                        fallback.slot = openSlot;
                        fallback.itemId = open.itemId;
                        fallback.itemName = wikiClient != null ? wikiClient.getItemName(open.itemId) : ("Item #" + open.itemId);
                        fallback.price = suggestedPrice;
                        fallback.qty = Math.max(1L, open.total - open.filled);
                        return fallback;
                    }
                }
            }
        }
        return active;
    }

    public GeChatboxHelper getChatboxHelper()
    {
        return chatboxHelper;
    }

    public AllocationResult getLastResult()
    {
        return lastResult.get();
    }

    public Suggestion getActiveSuggestion()
    {
        return panel != null ? panel.getCurrentSuggestion() : null;
    }

    public List<OpenOffer> getCachedOffers()
    {
        int maxSlots = cachedMembers ? 8 : 3;
        List<OpenOffer> out = new ArrayList<>();
        for (int s = 0; s < maxSlots; s++)
        {
            OpenOffer o = slotOffers.get(s);
            if (o != null) out.add(o);
        }
        return out;
    }

    private void onLoggedInInit()
    {
        if (client.getGameState() != GameState.LOGGED_IN)
        {
            loggedIn = false;
            return;
        }
        loggedIn = true;
        String name = client.getLocalPlayer() != null ? client.getLocalPlayer().getName() : "anon";
        activeAccountKey = LocalStore.hashAccount(client.getAccountHash(), name);
        loadAccountState(activeAccountKey);
        readCurrentClientContainers();
        refreshStatsUi();
        recomputeSuggestionsAsync();
    }

    private void readCurrentClientContainers()
    {
        if (client.getGameState() != GameState.LOGGED_IN)
        {
            loggedIn = false;
            return;
        }
        loggedIn = true;
        cachedMembers = client.getWorldType().contains(WorldType.MEMBERS);
        long now = Instant.now().getEpochSecond();
        GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
        if (offers != null)
        {
            for (int i = 0; i < offers.length; i++)
            {
                processOfferUpdate(i, offers[i], now, false);
            }
        }
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv != null)
        {
            readInventory(inv);
        }
        if (config.includeBankItems())
        {
            ItemContainer bank = client.getItemContainer(InventoryID.BANK);
            if (bank != null)
            {
                readBank(bank);
            }
        }
        int totalSlots = cachedMembers ? 8 : 3;
        panel.updateCashAndSlots(cachedCoins, Math.max(0, totalSlots - getCachedOffers().size()), totalSlots);
    }

    private void processOfferUpdate(int slot, GrandExchangeOffer offer, long now, boolean recordFills)
    {
        if (offer == null || offer.getState() == GrandExchangeOfferState.EMPTY)
        {
            slotOffers.remove(slot);
            lastFillSnap.remove(slot);
            lastSpentSnap.remove(slot);
            offerFirstSeen.remove(slot);
            return;
        }

        GrandExchangeOfferState state = offer.getState();
        OpenOffer prev = slotOffers.get(slot);
        long updatedAt = now;
        if (prev != null
            && prev.itemId == offer.getItemId()
            && prev.state.equals(state.name())
            && prev.price == offer.getPrice()
            && prev.total == offer.getTotalQuantity()
            && prev.filled == offer.getQuantitySold()
            && prev.spent == offer.getSpent())
        {
            updatedAt = prev.updatedAt;
        }

        OpenOffer current = new OpenOffer(
            slot, offer.getItemId(), state.name(), offer.getPrice(),
            offer.getTotalQuantity(), offer.getQuantitySold(), offer.getSpent(), updatedAt
        );
        slotOffers.put(slot, current);

        int side = (state == GrandExchangeOfferState.BUYING
            || state == GrandExchangeOfferState.BOUGHT
            || state == GrandExchangeOfferState.CANCELLED_BUY) ? 0 : 1;

        int[] prevSnap = lastFillSnap.get(slot);
        long prevSpent = lastSpentSnap.getOrDefault(slot, 0L);
        int prevFilled = (prevSnap != null && prevSnap[0] == offer.getItemId() && prevSnap[1] == side
            && offer.getQuantitySold() >= prevSnap[2]) ? prevSnap[2] : 0;

        if (prevSnap == null || prevSnap[0] != offer.getItemId() || prevSnap[1] != side)
        {
            offerFirstSeen.put(slot, now);
            prevSpent = 0L;
        }

        int deltaQty = offer.getQuantitySold() - prevFilled;
        if (recordFills && crowdTracker != null && side == 0)
        {
            // Detect manual buy bid bump while unfilled -> strong signal the item is contested
            if (prev != null
                && "BUYING".equals(prev.state)
                && state == GrandExchangeOfferState.BUYING
                && prev.itemId == offer.getItemId()
                && offer.getPrice() > prev.price
                && offer.getQuantitySold() == prev.filled)
            {
                crowdTracker.recordOutbid(offer.getItemId(), now);
                saveAccountAsync();
            }
            else if (state == GrandExchangeOfferState.CANCELLED_BUY)
            {
                long started = offerFirstSeen.getOrDefault(slot, now);
                boolean mostlyUnfilled = offer.getQuantitySold() == 0
                    || (offer.getTotalQuantity() > 0 && offer.getQuantitySold() * 4L < offer.getTotalQuantity() && (now - started) >= 120L);
                if (mostlyUnfilled)
                {
                    crowdTracker.recordUnfilledCancel(offer.getItemId(), now);
                    saveAccountAsync();
                }
            }
        }

        if (recordFills && deltaQty > 0)
        {
            long deltaGp = Math.max(0L, offer.getSpent() - prevSpent);
            long unitPrice = deltaGp > 0 ? (deltaGp / deltaQty) : offer.getPrice();
            if (side == 0)
            {
                buyLimitTracker.recordBuy(offer.getItemId(), deltaQty, now);
                fifoTracker.recordBuy(offer.getItemId(), deltaQty, unitPrice, now);
            }
            else
            {
                String itemName = wikiClient != null ? wikiClient.getItemName(offer.getItemId()) : ("#" + offer.getItemId());
                fifoTracker.recordSell(offer.getItemId(), itemName, deltaQty, unitPrice, now);
            }
            if (state == GrandExchangeOfferState.BOUGHT || state == GrandExchangeOfferState.SOLD)
            {
                long started = offerFirstSeen.getOrDefault(slot, now);
                double fillMin = Math.max(0.5, (now - started) / 60.0);
                String hKey = offer.getItemId() + (side == 0 ? ":buy" : ":sell");
                List<Double> list = playerFillHistory.computeIfAbsent(hKey, k -> new ArrayList<>());
                synchronized (list)
                {
                    list.add(fillMin);
                    if (list.size() > 25) list.remove(0);
                }
                if (side == 0 && crowdTracker != null)
                {
                    int expectedEta = config != null ? Math.max(10, config.adjustMode().minutes) : 30;
                    crowdTracker.recordBuyFill(offer.getItemId(), fillMin, expectedEta, now);
                }
            }
            saveAccountAsync();
            refreshStatsUi();
        }

        if (state == GrandExchangeOfferState.BOUGHT
            || state == GrandExchangeOfferState.SOLD
            || state == GrandExchangeOfferState.CANCELLED_BUY
            || state == GrandExchangeOfferState.CANCELLED_SELL)
        {
            lastFillSnap.remove(slot);
            lastSpentSnap.remove(slot);
            offerFirstSeen.remove(slot);
        }
        else
        {
            lastFillSnap.put(slot, new int[]{offer.getItemId(), side, offer.getQuantitySold()});
            lastSpentSnap.put(slot, offer.getSpent());
        }
    }

    private void readInventory(ItemContainer c)
    {
        cachedInventory.clear();
        long coins = 0L;
        if (c != null)
        {
            for (Item it : c.getItems())
            {
                if (it == null || it.getId() <= 0 || it.getQuantity() <= 0) continue;
                if (it.getId() == ItemID.COINS)
                {
                    coins += it.getQuantity();
                }
                else
                {
                    int cid = itemManager != null ? itemManager.canonicalize(it.getId()) : it.getId();
                    cachedInventory.merge(cid, it.getQuantity(), (a, b) -> (int) Math.min((long) a + b, Integer.MAX_VALUE));
                }
            }
        }
        cachedCoins = coins;
    }

    private void readBank(ItemContainer c)
    {
        cachedBank.clear();
        if (c == null) return;
        for (Item it : c.getItems())
        {
            if (it == null || it.getId() <= 0 || it.getQuantity() <= 0 || it.getId() == ItemID.COINS) continue;
            int cid = itemManager != null ? itemManager.canonicalize(it.getId()) : it.getId();
            cachedBank.merge(cid, it.getQuantity(), (a, b) -> (int) Math.min((long) a + b, Integer.MAX_VALUE));
        }
    }

    private void scheduledWikiTick()
    {
        if (!config.enableWikiSync() || paused)
        {
            return;
        }
        triggerWikiSyncAndRecompute(false);
    }

    private void triggerWikiSyncAndRecompute(boolean showProgress)
    {
        if (!config.enableWikiSync())
        {
            panel.setStatus("Wiki sync disabled", COLOR_WARN);
            return;
        }
        if (worker == null || worker.isShutdown() || !syncInFlight.compareAndSet(false, true))
        {
            return;
        }
        worker.execute(() -> {
            try
            {
                long now = Instant.now().getEpochSecond();
                boolean ok = wikiClient.syncFast(now, showProgress ? msg -> panel.setStatus(msg, COLOR_INFO) : null);
                if (!ok)
                {
                    panel.setStatus("Sync failed: " + wikiClient.getLastError(), COLOR_ERR);
                }
                recomputeSuggestionsNow();

                if (ok && !wikiClient.isBackfillDone())
                {
                    Runnable saveCaches = () -> {
                        try
                        {
                            long saveNow = Instant.now().getEpochSecond();
                            localStore.saveMappingCache(wikiClient.getMappings(), saveNow);
                            localStore.saveFiveMinCache(wikiClient.export5mCache(saveNow), saveNow);
                            localStore.saveHourlyCache(wikiClient.exportHourlyCache(saveNow), saveNow);
                        }
                        catch (Throwable cacheErr)
                        {
                            log.warn("Cache save skipped: {}", cacheErr.getMessage());
                        }
                    };
                    wikiClient.backfillHistoryIfNeeded(
                        now,
                        msg -> panel.setStatus(msg, COLOR_INFO),
                        this::recomputeSuggestionsNow,
                        saveCaches
                    );
                    saveCaches.run();
                    recomputeSuggestionsNow();
                }
            }
            catch (Throwable t)
            {
                log.warn("GE Copilot sync error", t);
                panel.setStatus("Error: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()), COLOR_ERR);
            }
            finally
            {
                syncInFlight.set(false);
            }
        });
    }

    private void recomputeSuggestionsAsync()
    {
        if (paused || worker == null || worker.isShutdown())
        {
            return;
        }
        worker.execute(() -> {
            try
            {
                recomputeSuggestionsNow();
            }
            catch (Throwable t)
            {
                log.warn("GE Copilot compute error", t);
                panel.setStatus("Compute err: " + t.getClass().getSimpleName(), COLOR_ERR);
            }
        });
    }

    private void recomputeSuggestionsNow()
    {
        if (paused || wikiClient == null)
        {
            return;
        }
        long now = Instant.now().getEpochSecond();
        boolean stale = wikiClient.isDataStale(now);
        String staleReason = stale
            ? (wikiClient.getLastError() != null ? wikiClient.getLastError() : "Waiting for Wiki")
            : null;

        Set<Integer> activeSkips = new HashSet<>();
        for (Map.Entry<Integer, Long> e : skippedItems.entrySet())
        {
            if (e.getValue() > now) activeSkips.add(e.getKey());
            else skippedItems.remove(e.getKey());
        }

        PortfolioState p = new PortfolioState();
        p.members = cachedMembers;
        p.coins = cachedCoins;
        p.offers = getCachedOffers();
        p.inventory = new HashMap<>(cachedInventory);
        if (config.includeBankItems())
        {
            p.bank = new HashMap<>(cachedBank);
        }
        p.riskProfile = config.riskProfile();
        p.cashReservePct = config.cashReservePct();
        p.adjustIntervalMinutes = config.adjustMode().minutes;
        p.sellOnly = config.sellOnlyMode();
        p.minPredictedProfitGp = config.minPredictedProfitGp();
        p.reservedSlots = config.reservedSlots();
        p.f2pOnly = config.f2pOnlyMode();

        TradingMode mode = config.tradingMode() != null ? config.tradingMode() : TradingMode.FLIP;
        CrowdFeedbackTracker activeCrowd = config.enableAntiCrowd() ? crowdTracker : null;

        AllocationResult res = null;
        boolean usedAlphaV5 = false;
        if (mode == TradingMode.ARBITRAGE && arbitrageEngine != null)
        {
            res = arbitrageEngine.allocate(
                p, wikiClient, buyLimitTracker, now, playerBlocklist, activeSkips,
                fifoTracker.getOpenCostBasis(), stale, staleReason, activeCrowd
            );
        }
        else if (mode == TradingMode.SWING && swingEngine != null)
        {
            res = swingEngine.allocate(
                p, wikiClient, buyLimitTracker, now, playerBlocklist, activeSkips,
                fifoTracker.getOpenCostBasis(), stale, staleReason, activeCrowd
            );
        }
        else
        {
            if (alphaV5Engine != null && alphaV5Engine.isReady())
            {
                AllocationResult v5 = alphaV5Engine.allocate(
                    p, wikiClient, buyLimitTracker, now, playerBlocklist, activeSkips,
                    fifoTracker.getOpenCostBasis(), stale, staleReason, activeCrowd
                );
                if (alphaV5Engine.getLastScoredCount() > 0)
                {
                    res = v5;
                    usedAlphaV5 = true;
                }
            }
            if (res == null)
            {
                Map<Integer, ItemFeatures> features = wikiClient.buildAllFeatures(now, riskEngine);
                res = flipEngine.allocate(
                    p, features, buyLimitTracker, now, playerBlocklist, activeSkips,
                    fifoTracker.getOpenCostBasis(), playerFillHistory, stale, staleReason
                );
            }
        }
        lastResult.set(res);
        int totalSlots = cachedMembers ? 8 : 3;
        panel.updateResult(res, p.offers, cachedCoins, totalSlots);
        maybeNotifyChatSuggestion(res);
        if (accuracyTracker != null && !stale && mode == TradingMode.FLIP)
        {
            accuracyTracker.recordSuggestions(res.suggestions, p.adjustIntervalMinutes, now);
            accuracyTracker.evaluateMature(wikiClient, now);
        }
        if (usedAlphaV5 && p.offers != null && !p.offers.isEmpty())
        {
            int adjMin = p.adjustIntervalMinutes;
            for (OpenOffer o : p.offers)
            {
                if (o != null && o.itemId > 0 && ("BUYING".equalsIgnoreCase(o.state) || "SELLING".equalsIgnoreCase(o.state)))
                {
                    AlphaV5Engine.AlphaPrediction ap = alphaV5Engine.predictItem(o.itemId, adjMin);
                    if (ap != null && ap.pricePair != null)
                    {
                        cachedOfferPrices.put(o.itemId, new long[]{ap.pricePair.buyPrice, ap.pricePair.sellPrice});
                    }
                }
            }
        }
        else if (!usedAlphaV5 && mode == TradingMode.FLIP)
        {
            maybeEnrichTop5mAsync(res, p.offers, now);
        }
        if (chatboxHelper != null && clientThread != null)
        {
            clientThread.invokeLater(() -> {
                if (client.getVarcIntValue(VarClientID.MESLAYERMODE) == GeChatboxHelper.INPUT_TYPE_GE_SEARCH)
                {
                    chatboxHelper.showSuggestedItemInSearch(getActiveSuggestion());
                }
            });
        }
    }

    /**
     * Background 5-minute /timeseries enrichment for active GE offers and top suggestions
     * (rate-limited to once every 3 minutes) so the 24-feature ML model's 30m EMAs stay live.
     */
    private void maybeEnrichTop5mAsync(AllocationResult res, List<OpenOffer> offers, long now)
    {
        if (paused || wikiClient == null || worker == null || worker.isShutdown() || !config.enableWikiSync())
        {
            return;
        }
        if ((now - lastEnrichEpochSec) < 180L || !enrichInFlight.compareAndSet(false, true))
        {
            return;
        }
        Set<Integer> targetIds = new LinkedHashSet<>();
        if (offers != null)
        {
            for (OpenOffer o : offers)
            {
                if (o != null && o.itemId > 0) targetIds.add(o.itemId);
            }
        }
        if (res != null && res.suggestions != null)
        {
            for (Suggestion s : res.suggestions)
            {
                if (s != null && s.itemId > 0 && targetIds.size() < 18) targetIds.add(s.itemId);
            }
        }
        if (targetIds.isEmpty())
        {
            enrichInFlight.set(false);
            return;
        }
        lastEnrichEpochSec = now;
        worker.execute(() -> {
            try
            {
                int count = wikiClient.enrich5mSeries(targetIds);
                if (count > 0 && !paused)
                {
                    recomputeSuggestionsNow();
                }
            }
            catch (Throwable t)
            {
                log.debug("5m background enrichment skipped: {}", t.getMessage());
            }
            finally
            {
                enrichInFlight.set(false);
            }
        });
    }

    private void maybeNotifyChatSuggestion(AllocationResult res)
    {
        if (!config.enableChatNotifications() || paused || chatMessageManager == null
            || !loggedIn
            || res == null || res.suggestions == null || res.suggestions.isEmpty())
        {
            return;
        }
        Suggestion top = res.suggestions.get(0);
        if (top == null || top.itemId <= 0)
        {
            return;
        }
        String key = top.type + ":" + top.slot + ":" + top.itemId + ":" + top.qty + ":" + top.price;
        if (key.equals(lastChatSuggestionKey))
        {
            return;
        }
        lastChatSuggestionKey = key;

        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.US);
        String name = top.itemName != null ? top.itemName : ("Item #" + top.itemId);
        String text;
        if ("buy".equalsIgnoreCase(top.type))
        {
            text = "GE Copilot: Buy " + nf.format(top.qty) + " " + name + " for " + nf.format(top.price) + " gp";
        }
        else if ("sell".equalsIgnoreCase(top.type))
        {
            text = "GE Copilot: Sell " + nf.format(top.qty) + " " + name + " for " + nf.format(top.price) + " gp";
        }
        else if ("reprice".equalsIgnoreCase(top.type))
        {
            text = "GE Copilot: Modify Slot " + (top.slot + 1) + " (" + name + ") to " + nf.format(top.price) + " gp";
        }
        else if ("cancel".equalsIgnoreCase(top.type))
        {
            text = "GE Copilot: Abort Slot " + (top.slot + 1) + " (" + name + ")";
        }
        else if ("unpack".equalsIgnoreCase(top.type))
        {
            text = "GE Copilot: Unpack " + nf.format(top.qty) + " " + name + " at GE Clerk -> sell pieces";
        }
        else if ("pack".equalsIgnoreCase(top.type))
        {
            text = "GE Copilot: Pack " + nf.format(top.qty) + " " + name + " at GE Clerk -> then sell set";
        }
        else if ("decant".equalsIgnoreCase(top.type))
        {
            text = "GE Copilot: Decant " + nf.format(top.qty) + " " + name + " at Bob Barter -> sell (4)";
        }
        else
        {
            return;
        }

        String formatted = new ChatMessageBuilder()
            .append(new Color(0, 64, 255), text)
            .build();
        chatMessageManager.queue(QueuedMessage.builder()
            .type(ChatMessageType.CONSOLE)
            .runeLiteFormattedMessage(formatted)
            .build());
    }

    private void syncPanelModes()
    {
        if (panel != null)
        {
            panel.syncModeControls(
                config.tradingMode(),
                config.riskProfile(),
                config.adjustMode(),
                config.sellOnlyMode(),
                paused,
                config.minPredictedProfitGp(),
                config.reservedSlots()
            );
        }
    }

    private void refreshStatsUi()
    {
        if (panel != null && fifoTracker != null)
        {
            long now = Instant.now().getEpochSecond();
            panel.updateStatsAndFlips(
                fifoTracker.computeSessionStats(sessionStartEpochSec, now),
                fifoTracker.getRecentFlips(25)
            );
        }
    }

    private void loadAccountState(String key)
    {
        AccountData data = localStore.loadAccount(key);
        sessionStartEpochSec = data.sessionStartEpochSec > 0 ? data.sessionStartEpochSec : Instant.now().getEpochSecond();
        buyLimitTracker.loadEvents(data.buyLimitEvents);
        fifoTracker.restore(data.openLots, data.completedFlips);
        playerBlocklist.clear();
        if (data.blocklist != null) playerBlocklist.addAll(data.blocklist);
        skippedItems.clear();
        if (data.skips != null) skippedItems.putAll(data.skips);
        playerFillHistory.clear();
        if (data.fillHistory != null) playerFillHistory.putAll(data.fillHistory);
        if (crowdTracker != null) crowdTracker.loadRecords(data.crowdFeedback);
    }

    private void saveAccountAsync()
    {
        if (worker != null && !worker.isShutdown())
        {
            worker.execute(this::saveAccountState);
        }
    }

    private void saveAccountState()
    {
        if (localStore == null || buyLimitTracker == null || fifoTracker == null)
        {
            return;
        }
        try
        {
            long now = Instant.now().getEpochSecond();
            AccountData data = new AccountData();
            data.sessionStartEpochSec = sessionStartEpochSec;
            data.buyLimitEvents = buyLimitTracker.exportActiveEvents(now);
            data.openLots = fifoTracker.exportOpenLots();
            data.completedFlips = fifoTracker.getRecentFlips(300);
            data.blocklist = new HashSet<>(playerBlocklist);
            data.skips = new HashMap<>(skippedItems);
            data.fillHistory = new HashMap<>(playerFillHistory);
            if (crowdTracker != null)
            {
                data.crowdFeedback = crowdTracker.exportActiveRecords(now);
            }
            localStore.saveAccount(activeAccountKey, data);
        }
        catch (Throwable t)
        {
            log.warn("Account save skipped: {}", t.getMessage());
        }
    }
}
