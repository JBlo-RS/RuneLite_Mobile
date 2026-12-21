package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.FifoProfitTracker.Stats;
import com.jblors.rlm.plugins.gecopilot.MarketModels.AllocationResult;
import com.jblors.rlm.plugins.gecopilot.MarketModels.CompletedFlip;
import com.jblors.rlm.plugins.gecopilot.MarketModels.OpenOffer;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RejectedItem;
import com.jblors.rlm.plugins.gecopilot.MarketModels.RiskProfile;
import com.jblors.rlm.plugins.gecopilot.MarketModels.Suggestion;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSeparator;
import javax.swing.JTextArea;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.PluginPanel;
import net.runelite.client.util.AsyncBufferedImage;

/**
 * Sleek, 225px-locked Flipping Copilot-style side panel built for RuneLite & RuneLite Mobile.
 *
 * Key layout guarantees:
 * - Inner container implements Scrollable with getScrollableTracksViewportWidth() = true so
 *   nothing EVER overflows or clips past RuneLite's 225px sidebar width.
 * - Uses FontManager OSRS fonts, flat borderless pill toggles, clean 2-column stats/flips,
 *   and inline expandable "Why?" / two-tap "Block -> Confirm?" (zero modal JOptionPane popups).
 * - Strictly display-only: never clicks, types, or automates any in-game input.
 */
public final class GeCopilotPanel extends PluginPanel
{
    public interface Callbacks
    {
        void onRefresh();
        void onSkip(int itemId);
        void onBlock(int itemId);
        void onTradingModeSelected(TradingMode mode);
        void onRiskSelected(RiskProfile risk);
        void onAdjustSelected(AdjustMode mode);
        void onSellOnlyToggled(boolean enabled);
        void onPauseToggled(boolean paused);
        void onMinProfitSelected(int minProfitGp);
        void onReservedSlotsSelected(int reservedSlots);
        void onResetSession();
        void onOpenGraph(int itemId, Long offerPrice, String offerLabel);
    }

    /** Viewport-locked panel that prevents horizontal overflow inside RuneLite's 225px sidebar. */
    private static final class WidthLockedPanel extends JPanel implements Scrollable
    {
        WidthLockedPanel()
        {
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setBackground(BG_MAIN);
            setBorder(new EmptyBorder(6, 6, 8, 6));
        }

        @Override
        public Dimension getPreferredScrollableViewportSize()
        {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction)
        {
            return 16;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction)
        {
            return 64;
        }

        @Override
        public boolean getScrollableTracksViewportWidth()
        {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight()
        {
            return false;
        }
    }

    private static final NumberFormat NF = NumberFormat.getIntegerInstance(Locale.US);

    private static final Color BG_MAIN = new Color(30, 30, 30);
    private static final Color BG_CARD = new Color(38, 38, 38);
    private static final Color BORDER_SUBTLE = new Color(56, 56, 56);
    private static final Color PILL_OFF = new Color(48, 48, 52);
    private static final Color AMBER_ACTIVE = new Color(217, 138, 24);
    private static final Color BLUE_ACTIVE = new Color(42, 130, 195);
    private static final Color GREEN_ACTIVE = new Color(46, 145, 84);
    private static final Color RED_ACTIVE = new Color(205, 58, 52);
    private static final Color GOLD = new Color(245, 197, 66);
    private static final Color PROFIT_GREEN = new Color(80, 220, 100);
    private static final Color LOSS_RED = new Color(248, 88, 80);
    private static final Color TEXT_PRIMARY = new Color(235, 238, 242);
    private static final Color TEXT_MUTED = new Color(158, 164, 174);

    private static final int[] MIN_PROFIT_VALUES = {0, 50_000, 100_000, 200_000, 500_000, 1_000_000};
    private static final String[] MIN_PROFIT_LABELS = {"Off", "50K", "100K", "200K", "500K", "1M"};

    private final ItemManager itemManager;
    private final Callbacks callbacks;

    // Status bar
    private final JLabel statusLabel = new JLabel("Starting...");
    private final JButton syncMiniBtn = makeFlatButton("Sync", PILL_OFF, TEXT_PRIMARY);

    // Hero suggestion card
    private final JLabel itemIconLabel = new JLabel();
    private final JLabel actionTitleLabel = new JLabel("Loading prices...");
    private final JLabel priceLineLabel = new JLabel(" ");
    private final JLabel profitLineLabel = new JLabel(" ");
    private final JLabel reasonLabel = new JLabel(" ");
    private final JLabel pagerLabel = new JLabel("0/0", SwingConstants.CENTER);
    private final JButton prevBtn = makeFlatButton("<", PILL_OFF, TEXT_PRIMARY);
    private final JButton nextBtn = makeFlatButton(">", PILL_OFF, TEXT_PRIMARY);
    private final JButton skipBtn = makeFlatButton("Skip", PILL_OFF, TEXT_PRIMARY);
    private final JButton blockBtn = makeFlatButton("Block", PILL_OFF, TEXT_PRIMARY);
    private final JButton graphBtn = makeFlatButton("Graph", PILL_OFF, new Color(92, 225, 230));
    private final JButton whyBtn = makeFlatButton("Why", PILL_OFF, TEXT_PRIMARY);
    private final JTextArea whyArea = new JTextArea();
    private final JScrollPane whyScroll = new JScrollPane(whyArea);

    // Inline modes (Strategy + Flipping Copilot layout)
    private final Map<TradingMode, JButton> tradingModeButtons = new EnumMap<>(TradingMode.class);
    private final Map<AdjustMode, JButton> adjustButtons = new EnumMap<>(AdjustMode.class);
    private final Map<RiskProfile, JButton> riskButtons = new EnumMap<>(RiskProfile.class);
    private final JButton sellOnlyBtn = makeFlatButton("Sell-only: OFF", PILL_OFF, TEXT_MUTED);
    private final JButton pauseBtn = makeFlatButton("Pause", PILL_OFF, TEXT_PRIMARY);
    private final JComboBox<String> minProfitCombo = new JComboBox<>(MIN_PROFIT_LABELS);
    private final JComboBox<Integer> reservedSlotsCombo = new JComboBox<>(new Integer[]{0, 1, 2, 3, 4, 5});

    // Session stats (2-column Flipping Copilot table)
    private final JLabel bigProfitLabel = new JLabel("Profit: 0 gp");
    private final JLabel valFlips = new JLabel("0", SwingConstants.RIGHT);
    private final JLabel valRoi = new JLabel("0.00%", SwingConstants.RIGHT);
    private final JLabel valGpHr = new JLabel("0 gp/hr", SwingConstants.RIGHT);
    private final JLabel valCashSlots = new JLabel("0 gp (8)", SwingConstants.RIGHT);
    private final JLabel valFcSamples = new JLabel("0", SwingConstants.RIGHT);

    // Offers + Recent Flips
    private final JPanel offersPanel = new JPanel();
    private final JPanel recentFlipsPanel = new JPanel();

    private List<Suggestion> suggestions = new ArrayList<>();
    private List<RejectedItem> rejections = new ArrayList<>();
    private int currentIndex = 0;
    private volatile Suggestion activeSuggestionSnapshot = null;
    private TradingMode activeTradingMode = TradingMode.FLIP;
    private boolean sellOnlyActive = false;
    private boolean pausedActive = false;
    private boolean whyExpanded = false;
    private boolean updatingControls = false;
    private int pendingBlockItemId = -1;

    public GeCopilotPanel(ItemManager itemManager, Callbacks callbacks)
    {
        super(false);
        this.itemManager = itemManager;
        this.callbacks = callbacks;

        setLayout(new BorderLayout());
        setBackground(BG_MAIN);

        WidthLockedPanel root = new WidthLockedPanel();
        root.add(buildTopStatusBar());
        root.add(Box.createVerticalStrut(5));
        root.add(buildHeroSuggestionCard());
        root.add(Box.createVerticalStrut(6));
        root.add(buildModesSection());
        root.add(Box.createVerticalStrut(6));
        root.add(buildSeparator());
        root.add(Box.createVerticalStrut(5));
        root.add(buildSessionStatsSection());
        root.add(Box.createVerticalStrut(6));
        root.add(buildSeparator());
        root.add(Box.createVerticalStrut(5));
        root.add(buildOpenOffersSection());
        root.add(Box.createVerticalStrut(6));
        root.add(buildSeparator());
        root.add(Box.createVerticalStrut(5));
        root.add(buildRecentFlipsSection());

        JScrollPane scrollPane = new JScrollPane(
            root,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        );
        scrollPane.setBorder(null);
        scrollPane.getViewport().setBackground(BG_MAIN);
        scrollPane.getVerticalScrollBar().setUnitIncrement(16);
        add(scrollPane, BorderLayout.CENTER);
    }

    private static JButton makeFlatButton(String text, Color bg, Color fg)
    {
        JButton b = new JButton(text);
        b.setFocusPainted(false);
        b.setBorderPainted(false);
        b.setOpaque(true);
        b.setBackground(bg);
        b.setForeground(fg);
        b.setFont(FontManager.getRunescapeSmallFont());
        b.setMargin(new Insets(3, 4, 3, 4));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    private static JPanel fullWidthRow(java.awt.LayoutManager lm)
    {
        JPanel p = new JPanel(lm);
        p.setOpaque(false);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1000));
        return p;
    }

    private static Component buildSeparator()
    {
        JSeparator sep = new JSeparator();
        sep.setForeground(BORDER_SUBTLE);
        sep.setBackground(BG_MAIN);
        sep.setAlignmentX(Component.LEFT_ALIGNMENT);
        sep.setMaximumSize(new Dimension(Integer.MAX_VALUE, 2));
        return sep;
    }

    private JPanel buildTopStatusBar()
    {
        JPanel bar = fullWidthRow(new BorderLayout(4, 0));
        bar.setOpaque(true);
        bar.setBackground(BG_CARD);
        bar.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(BORDER_SUBTLE),
            new EmptyBorder(3, 6, 3, 4)
        ));
        bar.setMaximumSize(new Dimension(Integer.MAX_VALUE, 26));

        statusLabel.setFont(FontManager.getRunescapeSmallFont());
        statusLabel.setForeground(TEXT_MUTED);
        syncMiniBtn.setPreferredSize(new Dimension(42, 18));
        syncMiniBtn.addActionListener(e -> callbacks.onRefresh());

        bar.add(statusLabel, BorderLayout.CENTER);
        bar.add(syncMiniBtn, BorderLayout.EAST);
        return bar;
    }

    private JPanel buildHeroSuggestionCard()
    {
        JPanel card = fullWidthRow(new BorderLayout(0, 5));
        card.setOpaque(true);
        card.setBackground(BG_CARD);
        card.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(BORDER_SUBTLE),
            new EmptyBorder(8, 8, 8, 8)
        ));

        // Top: icon + item action & price
        JPanel head = new JPanel(new BorderLayout(8, 0));
        head.setOpaque(false);

        itemIconLabel.setPreferredSize(new Dimension(36, 34));
        itemIconLabel.setHorizontalAlignment(SwingConstants.CENTER);
        head.add(itemIconLabel, BorderLayout.WEST);

        JPanel titleStack = new JPanel();
        titleStack.setLayout(new BoxLayout(titleStack, BoxLayout.Y_AXIS));
        titleStack.setOpaque(false);

        actionTitleLabel.setFont(FontManager.getRunescapeBoldFont());
        actionTitleLabel.setForeground(TEXT_PRIMARY);
        actionTitleLabel.setAlignmentX(Component.LEFT_ALIGNMENT);

        priceLineLabel.setFont(FontManager.getRunescapeFont());
        priceLineLabel.setForeground(GOLD);
        priceLineLabel.setAlignmentX(Component.LEFT_ALIGNMENT);

        titleStack.add(actionTitleLabel);
        titleStack.add(Box.createVerticalStrut(2));
        titleStack.add(priceLineLabel);
        head.add(titleStack, BorderLayout.CENTER);
        card.add(head, BorderLayout.NORTH);

        // Center: green profit line + subtle reason + collapsible why drawer
        JPanel mid = new JPanel();
        mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));
        mid.setOpaque(false);

        profitLineLabel.setFont(FontManager.getRunescapeBoldFont());
        profitLineLabel.setForeground(PROFIT_GREEN);
        profitLineLabel.setAlignmentX(Component.LEFT_ALIGNMENT);

        reasonLabel.setFont(FontManager.getRunescapeSmallFont());
        reasonLabel.setForeground(TEXT_MUTED);
        reasonLabel.setAlignmentX(Component.LEFT_ALIGNMENT);

        whyArea.setEditable(false);
        whyArea.setLineWrap(true);
        whyArea.setWrapStyleWord(true);
        whyArea.setBackground(new Color(24, 24, 28));
        whyArea.setForeground(TEXT_PRIMARY);
        whyArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
        whyScroll.setBorder(BorderFactory.createLineBorder(BORDER_SUBTLE));
        whyScroll.setPreferredSize(new Dimension(190, 96));
        whyScroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, 96));
        whyScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        whyScroll.setVisible(false);

        mid.add(profitLineLabel);
        mid.add(Box.createVerticalStrut(2));
        mid.add(reasonLabel);
        mid.add(Box.createVerticalStrut(4));
        mid.add(whyScroll);
        card.add(mid, BorderLayout.CENTER);

        // Bottom: compact 2-row controls that fit comfortably in 200px
        JPanel btnStack = new JPanel(new GridLayout(2, 1, 0, 4));
        btnStack.setOpaque(false);

        JPanel row1 = new JPanel(new GridLayout(1, 4, 3, 0));
        row1.setOpaque(false);
        skipBtn.setEnabled(false);
        blockBtn.setEnabled(false);
        graphBtn.setEnabled(false);
        whyBtn.setEnabled(false);

        skipBtn.addActionListener(e -> {
            Suggestion cur = getCurrentSuggestion();
            if (cur != null)
            {
                resetBlockConfirm();
                callbacks.onSkip(cur.itemId);
            }
        });
        blockBtn.addActionListener(e -> {
            Suggestion cur = getCurrentSuggestion();
            if (cur == null) return;
            if (pendingBlockItemId == cur.itemId)
            {
                resetBlockConfirm();
                callbacks.onBlock(cur.itemId);
            }
            else
            {
                pendingBlockItemId = cur.itemId;
                blockBtn.setText("Sure?");
                blockBtn.setBackground(RED_ACTIVE);
                blockBtn.setForeground(Color.WHITE);
            }
        });
        graphBtn.addActionListener(e -> {
            Suggestion cur = getCurrentSuggestion();
            if (cur != null)
            {
                String lbl = "sell".equalsIgnoreCase(cur.type) ? "suggested sell" : "suggested buy";
                callbacks.onOpenGraph(cur.itemId, cur.price > 0 ? Long.valueOf(cur.price) : null, lbl);
            }
        });
        whyBtn.addActionListener(e -> {
            whyExpanded = !whyExpanded;
            whyScroll.setVisible(whyExpanded);
            whyBtn.setText(whyExpanded ? "Hide" : "Why");
            whyBtn.setBackground(whyExpanded ? AMBER_ACTIVE : PILL_OFF);
            whyBtn.setForeground(whyExpanded ? Color.WHITE : TEXT_PRIMARY);
            updateWhyText();
            revalidate();
            repaint();
        });
        row1.add(skipBtn);
        row1.add(blockBtn);
        row1.add(graphBtn);
        row1.add(whyBtn);

        JPanel row2 = new JPanel(new GridLayout(1, 3, 4, 0));
        row2.setOpaque(false);
        pagerLabel.setFont(FontManager.getRunescapeSmallFont());
        pagerLabel.setForeground(TEXT_MUTED);
        prevBtn.addActionListener(e -> {
            if (!suggestions.isEmpty())
            {
                resetBlockConfirm();
                currentIndex = (currentIndex - 1 + suggestions.size()) % suggestions.size();
                refreshActiveSuggestionSnapshot();
                renderCurrentSuggestion();
            }
        });
        nextBtn.addActionListener(e -> {
            if (!suggestions.isEmpty())
            {
                resetBlockConfirm();
                currentIndex = (currentIndex + 1) % suggestions.size();
                refreshActiveSuggestionSnapshot();
                renderCurrentSuggestion();
            }
        });
        row2.add(prevBtn);
        row2.add(pagerLabel);
        row2.add(nextBtn);

        btnStack.add(row1);
        btnStack.add(row2);
        card.add(btnStack, BorderLayout.SOUTH);
        return card;
    }

    private JPanel buildModesSection()
    {
        JPanel sec = fullWidthRow(null);
        sec.setLayout(new BoxLayout(sec, BoxLayout.Y_AXIS));

        // 0. Strategy mode row: Flip / Swing / Arb
        JPanel stratRow = fullWidthRow(new BorderLayout(6, 0));
        stratRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));
        JLabel stratLbl = new JLabel("Strategy:");
        stratLbl.setFont(FontManager.getRunescapeSmallFont());
        stratLbl.setForeground(TEXT_MUTED);
        stratRow.add(stratLbl, BorderLayout.WEST);

        JPanel stratPills = new JPanel(new GridLayout(1, 3, 3, 0));
        stratPills.setOpaque(false);
        for (TradingMode tm : TradingMode.values())
        {
            JButton b = makeFlatButton(tm.shortLabel, PILL_OFF, TEXT_MUTED);
            b.addActionListener(e -> {
                if (!updatingControls) callbacks.onTradingModeSelected(tm);
            });
            tradingModeButtons.put(tm, b);
            stratPills.add(b);
        }
        stratRow.add(stratPills, BorderLayout.CENTER);
        sec.add(stratRow);
        sec.add(Box.createVerticalStrut(6));

        // 1. Adjust frequency row
        JLabel freqLbl = new JLabel("How often do you adjust offers?");
        freqLbl.setFont(FontManager.getRunescapeSmallFont());
        freqLbl.setForeground(TEXT_MUTED);
        freqLbl.setAlignmentX(Component.LEFT_ALIGNMENT);
        sec.add(freqLbl);
        sec.add(Box.createVerticalStrut(3));

        JPanel freqRow = fullWidthRow(new GridLayout(1, 5, 3, 0));
        freqRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));
        for (AdjustMode mode : AdjustMode.values())
        {
            JButton b = makeFlatButton(mode.label, PILL_OFF, TEXT_MUTED);
            b.addActionListener(e -> {
                if (!updatingControls) callbacks.onAdjustSelected(mode);
            });
            adjustButtons.put(mode, b);
            freqRow.add(b);
        }
        sec.add(freqRow);
        sec.add(Box.createVerticalStrut(6));

        // 2. Risk level row: Low / Med / High
        JPanel riskRow = fullWidthRow(new BorderLayout(6, 0));
        riskRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));
        JLabel riskLbl = new JLabel("Risk level:");
        riskLbl.setFont(FontManager.getRunescapeSmallFont());
        riskLbl.setForeground(TEXT_MUTED);
        riskRow.add(riskLbl, BorderLayout.WEST);

        JPanel riskPills = new JPanel(new GridLayout(1, 3, 3, 0));
        riskPills.setOpaque(false);
        for (RiskProfile rp : RiskProfile.values())
        {
            JButton b = makeFlatButton(rp.getShortLabel(), PILL_OFF, TEXT_MUTED);
            b.addActionListener(e -> {
                if (!updatingControls) callbacks.onRiskSelected(rp);
            });
            riskButtons.put(rp, b);
            riskPills.add(b);
        }
        riskRow.add(riskPills, BorderLayout.CENTER);
        sec.add(riskRow);
        sec.add(Box.createVerticalStrut(6));

        // 3. Sell-only & Pause
        JPanel toggles = fullWidthRow(new GridLayout(1, 2, 4, 0));
        toggles.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));
        sellOnlyBtn.addActionListener(e -> {
            if (!updatingControls)
            {
                sellOnlyActive = !sellOnlyActive;
                callbacks.onSellOnlyToggled(sellOnlyActive);
            }
        });
        pauseBtn.addActionListener(e -> {
            if (!updatingControls)
            {
                pausedActive = !pausedActive;
                updatePauseVisual();
                callbacks.onPauseToggled(pausedActive);
            }
        });
        toggles.add(sellOnlyBtn);
        toggles.add(pauseBtn);
        sec.add(toggles);
        sec.add(Box.createVerticalStrut(5));

        // 4. Min Profit & Reserve Slots
        JPanel filters = fullWidthRow(new GridLayout(1, 2, 4, 0));
        filters.setMaximumSize(new Dimension(Integer.MAX_VALUE, 24));

        JPanel minP = new JPanel(new BorderLayout(3, 0));
        minP.setOpaque(false);
        JLabel minLbl = new JLabel("Min:");
        minLbl.setFont(FontManager.getRunescapeSmallFont());
        minLbl.setForeground(TEXT_MUTED);
        minProfitCombo.setFont(FontManager.getRunescapeSmallFont());
        minProfitCombo.setPreferredSize(new Dimension(60, 22));
        minProfitCombo.addActionListener(e -> {
            if (!updatingControls)
            {
                int idx = minProfitCombo.getSelectedIndex();
                if (idx >= 0 && idx < MIN_PROFIT_VALUES.length)
                {
                    callbacks.onMinProfitSelected(MIN_PROFIT_VALUES[idx]);
                }
            }
        });
        minP.add(minLbl, BorderLayout.WEST);
        minP.add(minProfitCombo, BorderLayout.CENTER);

        JPanel resP = new JPanel(new BorderLayout(3, 0));
        resP.setOpaque(false);
        JLabel resLbl = new JLabel("Res:");
        resLbl.setFont(FontManager.getRunescapeSmallFont());
        resLbl.setForeground(TEXT_MUTED);
        reservedSlotsCombo.setFont(FontManager.getRunescapeSmallFont());
        reservedSlotsCombo.setPreferredSize(new Dimension(48, 22));
        reservedSlotsCombo.addActionListener(e -> {
            if (!updatingControls)
            {
                Integer v = (Integer) reservedSlotsCombo.getSelectedItem();
                if (v != null) callbacks.onReservedSlotsSelected(v);
            }
        });
        resP.add(resLbl, BorderLayout.WEST);
        resP.add(reservedSlotsCombo, BorderLayout.CENTER);

        filters.add(minP);
        filters.add(resP);
        sec.add(filters);
        return sec;
    }

    private JPanel buildSessionStatsSection()
    {
        JPanel sec = fullWidthRow(null);
        sec.setLayout(new BoxLayout(sec, BoxLayout.Y_AXIS));

        JPanel hdr = fullWidthRow(new BorderLayout());
        hdr.setMaximumSize(new Dimension(Integer.MAX_VALUE, 20));
        JLabel title = new JLabel("Session");
        title.setFont(FontManager.getRunescapeBoldFont());
        title.setForeground(TEXT_PRIMARY);
        JButton resetBtn = makeFlatButton("Reset", BG_MAIN, TEXT_MUTED);
        resetBtn.setMargin(new Insets(1, 4, 1, 2));
        resetBtn.addActionListener(e -> callbacks.onResetSession());
        hdr.add(title, BorderLayout.WEST);
        hdr.add(resetBtn, BorderLayout.EAST);
        sec.add(hdr);
        sec.add(Box.createVerticalStrut(3));

        bigProfitLabel.setFont(FontManager.getRunescapeBoldFont().deriveFont(15f));
        bigProfitLabel.setForeground(PROFIT_GREEN);
        bigProfitLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        sec.add(bigProfitLabel);
        sec.add(Box.createVerticalStrut(4));

        sec.add(kvRow("Flips made:", valFlips, TEXT_PRIMARY));
        sec.add(kvRow("ROI:", valRoi, PROFIT_GREEN));
        sec.add(kvRow("Hourly profit:", valGpHr, PROFIT_GREEN));
        sec.add(kvRow("Cash / Slots:", valCashSlots, GOLD));
        sec.add(kvRow("FC logged:", valFcSamples, new Color(158, 195, 255)));
        return sec;
    }

    private static JPanel kvRow(String key, JLabel valLabel, Color valColor)
    {
        JPanel row = fullWidthRow(new BorderLayout(4, 0));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 17));
        JLabel k = new JLabel(key);
        k.setFont(FontManager.getRunescapeSmallFont());
        k.setForeground(TEXT_MUTED);
        valLabel.setFont(FontManager.getRunescapeSmallFont());
        valLabel.setForeground(valColor);
        row.add(k, BorderLayout.WEST);
        row.add(valLabel, BorderLayout.EAST);
        return row;
    }

    private JPanel buildOpenOffersSection()
    {
        JPanel sec = fullWidthRow(null);
        sec.setLayout(new BoxLayout(sec, BoxLayout.Y_AXIS));

        JLabel title = new JLabel("Open Offers");
        title.setFont(FontManager.getRunescapeBoldFont());
        title.setForeground(GOLD);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        sec.add(title);
        sec.add(Box.createVerticalStrut(3));

        offersPanel.setLayout(new BoxLayout(offersPanel, BoxLayout.Y_AXIS));
        offersPanel.setOpaque(false);
        offersPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel none = new JLabel("No open GE offers");
        none.setFont(FontManager.getRunescapeSmallFont());
        none.setForeground(TEXT_MUTED);
        offersPanel.add(none);
        sec.add(offersPanel);
        return sec;
    }

    private JPanel buildRecentFlipsSection()
    {
        JPanel sec = fullWidthRow(null);
        sec.setLayout(new BoxLayout(sec, BoxLayout.Y_AXIS));

        JLabel title = new JLabel("Recent Flips");
        title.setFont(FontManager.getRunescapeBoldFont());
        title.setForeground(GOLD);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        sec.add(title);
        sec.add(Box.createVerticalStrut(3));

        recentFlipsPanel.setLayout(new BoxLayout(recentFlipsPanel, BoxLayout.Y_AXIS));
        recentFlipsPanel.setOpaque(false);
        recentFlipsPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel none = new JLabel("No flips completed yet");
        none.setFont(FontManager.getRunescapeSmallFont());
        none.setForeground(TEXT_MUTED);
        recentFlipsPanel.add(none);
        sec.add(recentFlipsPanel);
        return sec;
    }

    private void resetBlockConfirm()
    {
        pendingBlockItemId = -1;
        blockBtn.setText("Block");
        blockBtn.setBackground(PILL_OFF);
        blockBtn.setForeground(TEXT_PRIMARY);
    }

    private void updatePauseVisual()
    {
        pauseBtn.setText(pausedActive ? "Resume" : "Pause");
        pauseBtn.setBackground(pausedActive ? RED_ACTIVE : PILL_OFF);
        pauseBtn.setForeground(pausedActive ? Color.WHITE : TEXT_PRIMARY);
    }

    private void refreshActiveSuggestionSnapshot()
    {
        if (suggestions.isEmpty() || currentIndex < 0 || currentIndex >= suggestions.size())
        {
            activeSuggestionSnapshot = null;
        }
        else
        {
            activeSuggestionSnapshot = suggestions.get(currentIndex);
        }
    }

    public Suggestion getCurrentSuggestion()
    {
        return activeSuggestionSnapshot;
    }

    public void setStatus(String message, Color textColor)
    {
        SwingUtilities.invokeLater(() -> {
            statusLabel.setText(message);
            statusLabel.setForeground(textColor);
        });
    }

    public void updateCashAndSlots(long coins, int freeSlots, int totalSlots)
    {
        SwingUtilities.invokeLater(() -> {
            valCashSlots.setText(formatCompactGp(coins) + " (" + freeSlots + "/" + totalSlots + ")");
        });
    }

    public void syncModeControls(
        TradingMode tradingMode,
        RiskProfile risk,
        AdjustMode adjustMode,
        boolean sellOnly,
        boolean paused,
        int minProfitGp,
        int reservedSlots
    )
    {
        SwingUtilities.invokeLater(() -> {
            updatingControls = true;
            try
            {
                TradingMode effMode = tradingMode != null ? tradingMode : TradingMode.FLIP;
                activeTradingMode = effMode;
                for (Map.Entry<TradingMode, JButton> e : tradingModeButtons.entrySet())
                {
                    boolean active = e.getKey() == effMode;
                    Color bg = e.getKey() == TradingMode.SWING ? BLUE_ACTIVE
                        : (e.getKey() == TradingMode.ARBITRAGE ? GREEN_ACTIVE : AMBER_ACTIVE);
                    e.getValue().setBackground(active ? bg : PILL_OFF);
                    e.getValue().setForeground(active ? Color.WHITE : TEXT_MUTED);
                }
                for (Map.Entry<AdjustMode, JButton> e : adjustButtons.entrySet())
                {
                    boolean active = e.getKey() == adjustMode;
                    e.getValue().setBackground(active ? AMBER_ACTIVE : PILL_OFF);
                    e.getValue().setForeground(active ? Color.WHITE : TEXT_MUTED);
                }
                for (Map.Entry<RiskProfile, JButton> e : riskButtons.entrySet())
                {
                    boolean active = e.getKey() == risk;
                    Color bg = e.getKey() == RiskProfile.SAFE ? GREEN_ACTIVE
                        : (e.getKey() == RiskProfile.AGGRESSIVE ? RED_ACTIVE : AMBER_ACTIVE);
                    e.getValue().setBackground(active ? bg : PILL_OFF);
                    e.getValue().setForeground(active ? Color.WHITE : TEXT_MUTED);
                }
                sellOnlyActive = sellOnly;
                sellOnlyBtn.setText(sellOnly ? "Sell-only: ON" : "Sell-only: OFF");
                sellOnlyBtn.setBackground(sellOnly ? AMBER_ACTIVE : PILL_OFF);
                sellOnlyBtn.setForeground(sellOnly ? Color.WHITE : TEXT_MUTED);

                pausedActive = paused;
                updatePauseVisual();

                int bestIdx = 0;
                for (int i = 0; i < MIN_PROFIT_VALUES.length; i++)
                {
                    if (MIN_PROFIT_VALUES[i] <= minProfitGp) bestIdx = i;
                }
                minProfitCombo.setSelectedIndex(bestIdx);
                reservedSlotsCombo.setSelectedItem(Math.max(0, Math.min(5, reservedSlots)));
            }
            finally
            {
                updatingControls = false;
            }
        });
    }

    public void setFcSamplesLogged(int count)
    {
        SwingUtilities.invokeLater(() -> valFcSamples.setText(String.valueOf(Math.max(0, count))));
    }

    public void updateResult(AllocationResult res, List<OpenOffer> openOffers, long coins, int totalSlots)
    {
        SwingUtilities.invokeLater(() -> {
            if (res == null) return;
            this.suggestions = new ArrayList<>(res.suggestions);
            this.rejections = new ArrayList<>(res.rejectedPreview);
            if (currentIndex >= suggestions.size())
            {
                currentIndex = 0;
            }
            refreshActiveSuggestionSnapshot();
            resetBlockConfirm();

            int free = Math.max(0, totalSlots - (openOffers != null ? openOffers.size() : 0));
            valCashSlots.setText(formatCompactGp(coins) + " (" + free + "/" + totalSlots + ")");

            if (pausedActive)
            {
                statusLabel.setText("Paused");
                statusLabel.setForeground(GOLD);
            }
            else if (res.dataStale)
            {
                statusLabel.setText("Stale: " + trimText(res.staleReason != null ? res.staleReason : "offline", 22));
                statusLabel.setForeground(LOSS_RED);
            }
            else if (coins <= 0 && openOffers.isEmpty() && suggestions.isEmpty())
            {
                statusLabel.setText("Withdraw GP to inventory");
                statusLabel.setForeground(GOLD);
            }
            else
            {
                String tag = sellOnlyActive ? "Sell-only" : "Live";
                String mlTag = (res.engineLabel != null && !res.engineLabel.isEmpty())
                    ? (" · " + res.engineLabel)
                    : (res.mlActive ? " · ML" : "");
                statusLabel.setText(tag + mlTag + " · " + suggestions.size() + " suggestion" + (suggestions.size() == 1 ? "" : "s"));
                statusLabel.setForeground(PROFIT_GREEN);
            }

            renderCurrentSuggestion(coins);
            renderOffers(openOffers);
            if (whyExpanded)
            {
                updateWhyText();
            }
        });
    }

    public void updateStatsAndFlips(Stats stats, List<CompletedFlip> recentFlips)
    {
        SwingUtilities.invokeLater(() -> {
            if (stats != null)
            {
                bigProfitLabel.setText("Profit: " + formatCompactGp(stats.totalProfitGp) + " gp");
                bigProfitLabel.setForeground(stats.totalProfitGp >= 0 ? PROFIT_GREEN : LOSS_RED);
                valFlips.setText(Integer.toString(stats.flipsCompleted));
                valRoi.setText(String.format(Locale.US, "%.2f%%", stats.avgRoiPct));
                valGpHr.setText(formatCompactGp(Math.round(stats.gpPerHour)) + " gp/hr");
            }

            recentFlipsPanel.removeAll();
            if (recentFlips == null || recentFlips.isEmpty())
            {
                JLabel empty = new JLabel("No flips completed yet");
                empty.setFont(FontManager.getRunescapeSmallFont());
                empty.setForeground(TEXT_MUTED);
                recentFlipsPanel.add(empty);
            }
            else
            {
                int max = Math.min(25, recentFlips.size());
                for (int i = 0; i < max; i++)
                {
                    CompletedFlip f = recentFlips.get(i);
                    JPanel row = fullWidthRow(new BorderLayout(4, 0));
                    row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 17));
                    String label = f.quantity + " x " + (f.itemName != null ? f.itemName : ("#" + f.itemId));
                    JLabel left = new JLabel(trimText(label, 24));
                    left.setFont(FontManager.getRunescapeSmallFont());
                    left.setForeground(TEXT_PRIMARY);

                    JLabel right;
                    if (f.unknownCostBasis || f.profitGp == null)
                    {
                        right = new JLabel("Owned", SwingConstants.RIGHT);
                        right.setForeground(TEXT_MUTED);
                    }
                    else
                    {
                        right = new JLabel(formatCompactGp(f.profitGp), SwingConstants.RIGHT);
                        right.setForeground(f.profitGp >= 0 ? PROFIT_GREEN : LOSS_RED);
                    }
                    right.setFont(FontManager.getRunescapeSmallFont());
                    row.add(left, BorderLayout.CENTER);
                    row.add(right, BorderLayout.EAST);
                    row.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    row.setToolTipText("Click to open GE Copilot price graph");
                    final int flipItemId = f.itemId;
                    row.addMouseListener(new MouseAdapter()
                    {
                        @Override
                        public void mouseClicked(MouseEvent e)
                        {
                            callbacks.onOpenGraph(flipItemId, null, "suggested buy");
                        }
                    });
                    recentFlipsPanel.add(row);
                }
            }
            recentFlipsPanel.revalidate();
            recentFlipsPanel.repaint();
        });
    }

    private void renderCurrentSuggestion()
    {
        renderCurrentSuggestion(-1L);
    }

    private void renderCurrentSuggestion(long coinsHint)
    {
        Suggestion cur = getCurrentSuggestion();
        if (cur == null)
        {
            itemIconLabel.setIcon(null);
            if (coinsHint == 0L && !sellOnlyActive)
            {
                actionTitleLabel.setText("No coins in inventory");
                priceLineLabel.setText("Withdraw GP to get suggestions");
            }
            else if (sellOnlyActive)
            {
                actionTitleLabel.setText("Sell-only active");
                priceLineLabel.setText("No items to sell right now");
            }
            else if (activeTradingMode == TradingMode.ARBITRAGE)
            {
                actionTitleLabel.setText("No arb gaps right now");
                priceLineLabel.setText("Lower Min profit or try Swing/Flip");
            }
            else if (activeTradingMode == TradingMode.SWING)
            {
                actionTitleLabel.setText("No swing dips right now");
                priceLineLabel.setText("Wait for 24h/7d history or adjust Risk");
            }
            else
            {
                actionTitleLabel.setText("No safe flips right now");
                priceLineLabel.setText("Lower Min profit or adjust Risk");
            }
            profitLineLabel.setText(" ");
            reasonLabel.setText(" ");
            pagerLabel.setText("0/0");
            skipBtn.setEnabled(false);
            blockBtn.setEnabled(false);
            graphBtn.setEnabled(false);
            whyBtn.setEnabled(!rejections.isEmpty());
            return;
        }

        if (itemManager != null)
        {
            AsyncBufferedImage img = itemManager.getImage(cur.itemId);
            if (img != null)
            {
                img.addTo(itemIconLabel);
            }
        }

        String verb = "reprice".equalsIgnoreCase(cur.type) ? "Modify" : capitalize(cur.type);
        if (cur.isCutLoss)
        {
            verb = "reprice".equalsIgnoreCase(cur.type) ? "Modify (Cut Loss)" : "Cut Loss";
        }
        actionTitleLabel.setText("<html><body style='width:140px'>" + verb + " " + NF.format(cur.qty) + " x " + escapeHtml(cur.itemName) + "</body></html>");
        if ("unpack".equalsIgnoreCase(cur.type))
        {
            priceLineLabel.setText("at GE Clerk (Sets) -> sell pieces");
        }
        else if ("pack".equalsIgnoreCase(cur.type))
        {
            priceLineLabel.setText("at GE Clerk (Sets) -> then sell set");
        }
        else if ("decant".equalsIgnoreCase(cur.type))
        {
            priceLineLabel.setText("at Bob Barter (GE SW) -> sell (4)");
        }
        else
        {
            priceLineLabel.setText("for " + NF.format(cur.price) + " gp  (Slot " + (cur.slot + 1) + ")");
        }

        String profPrefix = cur.expectedProfit >= 0 ? "+" : "";
        String etaText = cur.etaMin >= 120
            ? String.format(Locale.US, "~%.1fh", cur.etaMin / 60.0)
            : ("~" + cur.etaMin + "m");
        profitLineLabel.setText(profPrefix + formatCompactGp(cur.expectedProfit) + " profit in " + etaText);
        profitLineLabel.setForeground(cur.expectedProfit >= 0 ? PROFIT_GREEN : LOSS_RED);

        String shortReason = cur.reason != null ? cur.reason : "";
        boolean hasInlinePct = shortReason.contains("% win") || shortReason.contains("% conf");
        String reasonHtml = hasInlinePct
            ? escapeHtml(shortReason)
            : escapeHtml(shortReason) + " (" + (int) Math.round(cur.confidence * 100.0) + "% conf)";
        reasonLabel.setText("<html><body style='width:190px'>" + reasonHtml + "</body></html>");
        pagerLabel.setText((currentIndex + 1) + "/" + suggestions.size());

        skipBtn.setEnabled(true);
        blockBtn.setEnabled(true);
        graphBtn.setEnabled(true);
        whyBtn.setEnabled(true);
    }

    private void renderOffers(List<OpenOffer> openOffers)
    {
        offersPanel.removeAll();
        if (openOffers == null || openOffers.isEmpty())
        {
            JLabel none = new JLabel("No open GE offers");
            none.setFont(FontManager.getRunescapeSmallFont());
            none.setForeground(TEXT_MUTED);
            offersPanel.add(none);
        }
        else
        {
            for (OpenOffer o : openOffers)
            {
                String hint = "OK";
                Color col = PROFIT_GREEN;
                for (Suggestion s : suggestions)
                {
                    if (s.slot == o.slot)
                    {
                        if ("reprice".equalsIgnoreCase(s.type))
                        {
                            hint = "MODIFY " + formatCompactGp(s.price);
                            col = s.isCutLoss ? LOSS_RED : AMBER_ACTIVE;
                        }
                        else if ("cancel".equalsIgnoreCase(s.type) || s.isCutLoss)
                        {
                            hint = s.isCutLoss ? "CUT LOSS" : "CANCEL";
                            col = LOSS_RED;
                        }
                        else if ("sell".equalsIgnoreCase(s.type))
                        {
                            hint = "SELL " + formatCompactGp(s.price);
                            col = new Color(88, 166, 255);
                        }
                        break;
                    }
                }
                JPanel row = fullWidthRow(new BorderLayout(4, 0));
                row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 17));
                JLabel left = new JLabel("S" + (o.slot + 1) + " #" + o.itemId + " " + o.filled + "/" + o.total);
                left.setFont(FontManager.getRunescapeSmallFont());
                left.setForeground(TEXT_PRIMARY);
                JLabel right = new JLabel(hint, SwingConstants.RIGHT);
                right.setFont(FontManager.getRunescapeSmallFont());
                right.setForeground(col);
                row.add(left, BorderLayout.WEST);
                row.add(right, BorderLayout.EAST);
                row.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                row.setToolTipText("Click to open GE Copilot price graph");
                final OpenOffer clickedOffer = o;
                row.addMouseListener(new MouseAdapter()
                {
                    @Override
                    public void mouseClicked(MouseEvent e)
                    {
                        String lbl = clickedOffer.state.startsWith("SELL") ? "offer sell price" : "offer buy price";
                        callbacks.onOpenGraph(clickedOffer.itemId, clickedOffer.price, lbl);
                    }
                });
                offersPanel.add(row);
            }
        }
        offersPanel.revalidate();
        offersPanel.repaint();
    }

    private void updateWhyText()
    {
        StringBuilder sb = new StringBuilder();
        Suggestion cur = getCurrentSuggestion();
        if (cur != null)
        {
            sb.append(cur.type.toUpperCase(Locale.ROOT)).append(" ").append(cur.itemName).append("\n");
            if (cur.sellTarget > 0)
            {
                sb.append("Sell target: ").append(NF.format(cur.sellTarget)).append(" gp\n");
            }
            sb.append(String.format(Locale.US, "Tier: %s | Manip: %.2f\n", cur.tier != null ? cur.tier : "-", cur.manipScore));
            if (!cur.topManipFactors.isEmpty())
            {
                sb.append("Factors: ").append(String.join(", ", cur.topManipFactors)).append("\n");
            }
            if (!cur.passedFilters.isEmpty())
            {
                for (String pf : cur.passedFilters)
                {
                    sb.append("- ").append(pf).append("\n");
                }
            }
            sb.append("\n");
        }
        if (!rejections.isEmpty())
        {
            sb.append("Filtered out:\n");
            for (int i = 0; i < Math.min(6, rejections.size()); i++)
            {
                RejectedItem r = rejections.get(i);
                sb.append("- ").append(r.itemName).append(": ").append(r.reason).append("\n");
            }
        }
        whyArea.setText(sb.toString());
        whyArea.setCaretPosition(0);
    }

    private static String capitalize(String s)
    {
        if (s == null || s.isEmpty()) return "";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase(Locale.ROOT);
    }

    private static String escapeHtml(String s)
    {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String trimText(String s, int maxLen)
    {
        if (s == null) return "";
        return s.length() <= maxLen ? s : (s.substring(0, maxLen - 1) + "…");
    }

    public static String formatCompactGp(long gp)
    {
        long abs = Math.abs(gp);
        String sign = gp < 0 ? "-" : "";
        if (abs >= 1_000_000L)
        {
            return String.format(Locale.US, "%s%.3fM", sign, abs / 1_000_000.0);
        }
        if (abs >= 10_000L)
        {
            return String.format(Locale.US, "%s%.1fK", sign, abs / 1_000.0);
        }
        return NF.format(gp);
    }
}
