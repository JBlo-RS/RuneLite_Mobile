package com.jblors.rlm.plugins.gecopilot;

import com.jblors.rlm.plugins.gecopilot.FlipEngine.PricePair;
import com.jblors.rlm.plugins.gecopilot.MarketModels.ItemFeatures;
import com.jblors.rlm.plugins.gecopilot.MarketModels.PriceBucket;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Frame;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Insets;
import java.awt.Point;
import java.awt.Polygon;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.awt.Toolkit;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseMotionAdapter;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSeparator;
import javax.swing.KeyStroke;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import net.runelite.client.game.ItemManager;
import net.runelite.client.util.AsyncBufferedImage;

/**
 * Interactive Flipping Copilot-style dark Price & Volume Graph window.
 *
 * Displays:
 * - Blue insta-sell (low) and orange insta-buy (high) historical series from OSRS Wiki /timeseries
 * - Forecast cone on the right showing GE Copilot's predicted Low/High & IQR bands
 * - Horizontal dashed reference line for an open GE offer or suggested buy/sell price
 * - Stacked blue/orange volume histogram aligned with the price timeline
 * - Interactive crosshair hover tooltip + right-side item stats sidebar
 *
 * Strictly display-only (zero game automation).
 */
public final class GePriceGraphFrame extends JDialog
{
    public enum RangePreset
    {
        MONTH("Month", "6h", 30L * 86400L),
        WEEK("Week", "1h", 7L * 86400L),
        DAY("Day", "5m", 24L * 3600L),
        SIX_HOURS("6h", "5m", 6L * 3600L);

        final String label;
        final String timestep;
        final long windowSeconds;

        RangePreset(String label, String timestep, long windowSeconds)
        {
            this.label = label;
            this.timestep = timestep;
            this.windowSeconds = windowSeconds;
        }
    }

    private static final Color BG_WINDOW = new Color(24, 26, 30);
    private static final Color BG_PANEL = new Color(30, 32, 37);
    private static final Color BG_SIDEBAR = new Color(28, 30, 35);
    private static final Color GRID_LINE = new Color(46, 50, 58);
    private static final Color BORDER_COL = new Color(56, 60, 68);
    private static final Color LOW_BLUE = new Color(56, 168, 240);
    private static final Color LOW_IQR = new Color(56, 168, 240, 52);
    private static final Color HIGH_ORANGE = new Color(238, 126, 46);
    private static final Color HIGH_IQR = new Color(238, 126, 46, 52);
    private static final Color TEXT_MAIN = new Color(232, 236, 242);
    private static final Color TEXT_MUTED = new Color(150, 158, 170);
    private static final Color PROFIT_GREEN = new Color(76, 212, 102);
    private static final Color LOSS_RED = new Color(244, 88, 80);
    private static final Color BTN_OFF = new Color(46, 50, 58);
    private static final Color BTN_ACTIVE = new Color(217, 138, 24);
    private static final Color IND_SMA = new Color(208, 213, 221, 210);
    private static final Color IND_EMA = new Color(236, 72, 153, 225);
    private static final Color IND_BB_LINE = new Color(156, 163, 175, 160);
    private static final Color IND_BB_FILL = new Color(156, 163, 175, 24);
    private static final Color IND_VWAP = new Color(34, 197, 94, 225);

    private static final NumberFormat NF = NumberFormat.getIntegerInstance(Locale.US);
    private static final DateTimeFormatter FMT_TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter FMT_DAY = DateTimeFormatter.ofPattern("d MMM").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter FMT_FULL = DateTimeFormatter.ofPattern("d MMM HH:mm:ss").withZone(ZoneId.systemDefault());

    private final WikiMarketClient wikiClient;
    private final ItemManager itemManager;
    private final ExecutorService worker;
    private final QuantileModel quantileModel;

    private final JLabel headerIcon = new JLabel();
    private final JLabel headerTitle = new JLabel("Price Graph");
    private final JLabel headerStatus = new JLabel(" ");
    private final Map<RangePreset, JButton> rangeButtons = new EnumMap<>(RangePreset.class);
    private final JButton smaToggle = makeBtn("SMA");
    private final JButton emaToggle = makeBtn("EMA");
    private final JButton bbToggle = makeBtn("BB");
    private final JButton vwapToggle = makeBtn("VWAP");
    private final GraphCanvas canvas = new GraphCanvas();

    // Right sidebar labels
    private final JLabel sideIcon = new JLabel();
    private final JLabel sideName = new JLabel("-");
    private final JLabel valDailyVol = new JLabel("-");
    private final JLabel valLastLowTime = new JLabel("-");
    private final JLabel valLastLowPrice = new JLabel("-");
    private final JLabel valLastHighTime = new JLabel("-");
    private final JLabel valLastHighPrice = new JLabel("-");
    private final JLabel valChange24h = new JLabel("-");
    private final JLabel valChangeWeek = new JLabel("-");
    private final JLabel forecastHeader = new JLabel("GE Copilot Forecast");
    private final JLabel valSuggestedBuy = new JLabel("-");
    private final JLabel valSuggestedSell = new JLabel("-");
    private final JLabel valNetMargin = new JLabel("-");
    private final JLabel valAlphaTrend = new JLabel("-");
    private final JLabel valAlphaCrash = new JLabel("-");
    private final JLabel valOpenOffer = new JLabel("-");

    private volatile int currentItemId = -1;
    private volatile String currentItemName = "";
    private volatile Long currentOfferPrice = null;
    private volatile String currentOfferLabel = "offer buy price";
    private volatile ItemFeatures currentFeatures = null;
    private volatile PricePair currentSuggestedPrices = null;
    private volatile AlphaV5Engine.AlphaPrediction currentAlphaPred = null;
    private volatile RangePreset activeRange = RangePreset.DAY;
    private volatile long loadToken = 0L;

    public GePriceGraphFrame(WikiMarketClient wikiClient, ItemManager itemManager, ExecutorService worker)
    {
        this(wikiClient, itemManager, worker, null);
    }

    public GePriceGraphFrame(WikiMarketClient wikiClient, ItemManager itemManager, ExecutorService worker, QuantileModel quantileModel)
    {
        super((Frame) null, "GE Copilot - Price Graph", false);
        this.wikiClient = wikiClient;
        this.itemManager = itemManager;
        this.worker = worker;
        this.quantileModel = quantileModel;

        setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        setResizable(true);
        getContentPane().setBackground(BG_WINDOW);
        setLayout(new BorderLayout(0, 0));

        add(buildHeader(), BorderLayout.NORTH);
        add(canvas, BorderLayout.CENTER);
        add(buildSidebarScroll(), BorderLayout.EAST);

        getRootPane().registerKeyboardAction(
            e -> closeGraph(),
            KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
            JComponent.WHEN_IN_FOCUSED_WINDOW
        );
        fitToScreen();
    }

    private void closeGraph()
    {
        setVisible(false);
        dispose();
    }

    private boolean isMobileRuntime()
    {
        try
        {
            Class.forName("com.jblors.rlm.ScreenCompositor");
            return true;
        }
        catch (Throwable ignored)
        {
            return false;
        }
    }

    private Rectangle getScreenBounds()
    {
        // On RuneLite Mobile, ScreenCompositor.layout() returns the exact visible game canvas
        // (excluding the off-screen RuneLite sidebar region).
        try
        {
            Class<?> sc = Class.forName("com.jblors.rlm.ScreenCompositor");
            int[] l = (int[]) sc.getMethod("layout").invoke(null);
            if (l != null && l.length >= 4 && l[2] > 100 && l[3] > 100)
            {
                return new Rectangle(l[0], l[1], l[2], l[3]);
            }
        }
        catch (Throwable ignored)
        {
        }
        try
        {
            Rectangle max = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            if (max != null && max.width > 100 && max.height > 100)
            {
                return max;
            }
        }
        catch (Throwable ignored)
        {
        }
        Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
        return new Rectangle(0, 0, Math.max(640, scr.width), Math.max(400, scr.height));
    }

    private boolean isCompactScreen()
    {
        if (isMobileRuntime())
        {
            return true;
        }
        Rectangle b = getScreenBounds();
        return b.width <= 1350 || b.height <= 820;
    }

    private void fitToScreen()
    {
        Rectangle bounds = getScreenBounds();
        boolean compact = isCompactScreen();
        int maxW = Math.max(360, bounds.width - 48);
        int maxH = Math.max(260, bounds.height - 48);
        int targetW = compact ? Math.min((int) (bounds.width * 0.78), 660) : 980;
        int targetH = compact ? Math.min((int) (bounds.height * 0.76), 410) : 580;
        int w = Math.max(360, Math.min(targetW, maxW));
        int h = Math.max(260, Math.min(targetH, maxH));
        setMinimumSize(new Dimension(Math.min(360, w), Math.min(260, h)));
        setSize(w, h);
        int x = bounds.x + Math.max(0, (bounds.width - w) / 2);
        int y = bounds.y + Math.max(0, (bounds.height - h) / 2);
        setLocation(x, y);
    }

    public void showItem(
        int itemId,
        String itemName,
        ItemFeatures features,
        PricePair suggestedPrices,
        Long offerPrice,
        String offerLabel
    )
    {
        showItem(itemId, itemName, features, suggestedPrices, null, offerPrice, offerLabel);
    }

    public void showItem(
        int itemId,
        String itemName,
        ItemFeatures features,
        PricePair suggestedPrices,
        AlphaV5Engine.AlphaPrediction alphaPred,
        Long offerPrice,
        String offerLabel
    )
    {
        SwingUtilities.invokeLater(() -> {
            this.currentItemId = itemId;
            this.currentItemName = (itemName != null && !itemName.isEmpty()) ? itemName : ("Item #" + itemId);
            this.currentFeatures = features;
            this.currentSuggestedPrices = suggestedPrices;
            this.currentAlphaPred = alphaPred;
            this.currentOfferPrice = offerPrice;
            this.currentOfferLabel = offerLabel != null ? offerLabel : "offer price";

            setTitle("GE Copilot - " + this.currentItemName);
            headerTitle.setText(this.currentItemName);
            sideName.setText("<html>" + escapeHtml(this.currentItemName) + "</html>");
            loadItemIcon(itemId);
            updateSidebarStatic();

            fitToScreen();
            if (!isVisible())
            {
                setVisible(true);
            }
            toFront();
            requestFocus();
            loadRange(activeRange, false);
        });
    }

    private JPanel buildHeader()
    {
        boolean compact = isCompactScreen();
        JPanel outer = new JPanel();
        outer.setLayout(new BoxLayout(outer, BoxLayout.Y_AXIS));
        outer.setBackground(BG_PANEL);
        outer.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, BORDER_COL),
            new EmptyBorder(compact ? 5 : 8, 10, compact ? 5 : 8, 10)
        ));

        // Allow dragging the window by its header bar (essential on mobile/tablet touchscreens)
        final Point[] dragOffset = new Point[1];
        outer.addMouseListener(new MouseAdapter()
        {
            @Override
            public void mousePressed(MouseEvent e)
            {
                dragOffset[0] = e.getPoint();
            }
        });
        outer.addMouseMotionListener(new MouseMotionAdapter()
        {
            @Override
            public void mouseDragged(MouseEvent e)
            {
                if (dragOffset[0] == null) return;
                Rectangle b = getScreenBounds();
                Point loc = getLocation();
                int nx = loc.x + e.getX() - dragOffset[0].x;
                int ny = loc.y + e.getY() - dragOffset[0].y;
                nx = Math.max(b.x, Math.min(nx, b.x + Math.max(0, b.width - getWidth())));
                ny = Math.max(b.y, Math.min(ny, b.y + Math.max(0, b.height - getHeight())));
                setLocation(nx, ny);
            }
        });

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        left.setOpaque(false);
        headerIcon.setPreferredSize(new Dimension(26, 22));
        headerTitle.setFont(new Font(Font.SANS_SERIF, Font.BOLD, compact ? 13 : 15));
        headerTitle.setForeground(TEXT_MAIN);
        headerStatus.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        headerStatus.setForeground(TEXT_MUTED);
        left.add(headerIcon);
        left.add(headerTitle);
        left.add(headerStatus);

        JPanel controls = new JPanel(new FlowLayout(compact ? FlowLayout.LEFT : FlowLayout.RIGHT, 4, 0));
        controls.setOpaque(false);

        // Toggleable 24h technical indicators (SMA, EMA, Bollinger Bands ±2σ, VWAP)
        smaToggle.setToolTipText("24h Moving Average (SMA)");
        emaToggle.setToolTipText("24h Exponential Moving Average (EMA)");
        bbToggle.setToolTipText("24h Bollinger Bands (±2σ)");
        vwapToggle.setToolTipText("24h Volume-Weighted Average Price (VWAP)");
        smaToggle.addActionListener(e -> { canvas.toggleSma(); updateIndicatorStyles(); });
        emaToggle.addActionListener(e -> { canvas.toggleEma(); updateIndicatorStyles(); });
        bbToggle.addActionListener(e -> { canvas.toggleBollinger(); updateIndicatorStyles(); });
        vwapToggle.addActionListener(e -> { canvas.toggleVwap(); updateIndicatorStyles(); });
        controls.add(smaToggle);
        controls.add(emaToggle);
        controls.add(bbToggle);
        controls.add(vwapToggle);
        controls.add(Box.createHorizontalStrut(4));

        for (RangePreset rp : RangePreset.values())
        {
            JButton btn = makeBtn(rp.label);
            btn.addActionListener(e -> loadRange(rp, false));
            rangeButtons.put(rp, btn);
            controls.add(btn);
        }
        JButton refreshBtn = makeBtn("Refresh");
        refreshBtn.addActionListener(e -> loadRange(activeRange, true));
        controls.add(Box.createHorizontalStrut(4));
        controls.add(refreshBtn);

        // Always-visible Close button pinned to top-right so you can NEVER get trapped on tablet/mobile
        JButton closeBtn = makeBtn("X Close");
        closeBtn.setBackground(new Color(195, 52, 48));
        closeBtn.setForeground(Color.WHITE);
        closeBtn.setMargin(new Insets(4, 10, 4, 10));
        closeBtn.addActionListener(e -> closeGraph());

        if (compact)
        {
            // Place red Close button on the top-left so it is ALWAYS visible and reachable on mobile/tablet
            JPanel row1 = new JPanel(new BorderLayout(8, 0));
            row1.setOpaque(false);
            row1.add(closeBtn, BorderLayout.WEST);
            row1.add(left, BorderLayout.CENTER);
            outer.add(row1);
            outer.add(Box.createVerticalStrut(4));
            outer.add(controls);
        }
        else
        {
            JPanel row1 = new JPanel(new BorderLayout(8, 0));
            row1.setOpaque(false);
            controls.add(Box.createHorizontalStrut(6));
            controls.add(closeBtn);
            row1.add(left, BorderLayout.WEST);
            row1.add(controls, BorderLayout.EAST);
            outer.add(row1);
        }

        updateRangeStyles();
        updateIndicatorStyles();
        return outer;
    }

    private JScrollPane buildSidebarScroll()
    {
        JPanel side = buildSidebar();
        JScrollPane sp = new JScrollPane(
            side,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        );
        sp.setBorder(BorderFactory.createMatteBorder(0, 1, 0, 0, BORDER_COL));
        sp.getViewport().setBackground(BG_SIDEBAR);
        int sideW = isCompactScreen() ? 168 : 228;
        sp.setPreferredSize(new Dimension(sideW, 0));
        sp.getVerticalScrollBar().setUnitIncrement(16);
        return sp;
    }

    private void updateIndicatorStyles()
    {
        styleIndBtn(smaToggle, canvas.showSma, new Color(120, 128, 140));
        styleIndBtn(emaToggle, canvas.showEma, new Color(190, 48, 120));
        styleIndBtn(bbToggle, canvas.showBollinger, new Color(96, 104, 118));
        styleIndBtn(vwapToggle, canvas.showVwap, new Color(28, 148, 72));
    }

    private static void styleIndBtn(JButton b, boolean active, Color activeCol)
    {
        b.setBackground(active ? activeCol : BTN_OFF);
        b.setForeground(active ? Color.WHITE : TEXT_MUTED);
    }

    private JPanel buildSidebar()
    {
        JPanel side = new JPanel();
        side.setLayout(new BoxLayout(side, BoxLayout.Y_AXIS));
        side.setBackground(BG_SIDEBAR);
        side.setBorder(new EmptyBorder(10, 10, 10, 10));

        JPanel head = new JPanel(new BorderLayout(8, 0));
        head.setOpaque(false);
        head.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        head.setAlignmentX(LEFT_ALIGNMENT);
        sideIcon.setPreferredSize(new Dimension(32, 28));
        sideName.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        sideName.setForeground(TEXT_MAIN);
        head.add(sideIcon, BorderLayout.WEST);
        head.add(sideName, BorderLayout.CENTER);

        side.add(head);
        side.add(Box.createVerticalStrut(10));
        side.add(addStatRow("Daily volume", valDailyVol));
        side.add(addStatRow("Last low time", valLastLowTime));
        side.add(addStatRow("Last low price", valLastLowPrice));
        side.add(addStatRow("Last high time", valLastHighTime));
        side.add(addStatRow("Last high price", valLastHighPrice));
        side.add(addStatRow("24h change", valChange24h));
        side.add(addStatRow("Week change", valChangeWeek));

        side.add(Box.createVerticalStrut(10));
        JSeparator sep = new JSeparator();
        sep.setForeground(BORDER_COL);
        sep.setMaximumSize(new Dimension(Integer.MAX_VALUE, 2));
        sep.setAlignmentX(LEFT_ALIGNMENT);
        side.add(sep);
        side.add(Box.createVerticalStrut(10));

        forecastHeader.setText(quantileModel != null && quantileModel.isLoaded() ? "LightGBM ML Forecast" : "GE Copilot Forecast");
        forecastHeader.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        forecastHeader.setForeground(new Color(92, 225, 230));
        forecastHeader.setAlignmentX(LEFT_ALIGNMENT);
        side.add(forecastHeader);
        side.add(Box.createVerticalStrut(6));

        valSuggestedBuy.setForeground(LOW_BLUE);
        valSuggestedSell.setForeground(HIGH_ORANGE);
        side.add(addStatRow("Suggested buy", valSuggestedBuy));
        side.add(addStatRow("Suggested sell", valSuggestedSell));
        side.add(addStatRow("Est. net margin", valNetMargin));
        side.add(addStatRow("30m AI trend", valAlphaTrend));
        side.add(addStatRow("Crash risk", valAlphaCrash));
        side.add(addStatRow("Reference line", valOpenOffer));
        side.add(Box.createVerticalGlue());
        return side;
    }

    private JPanel addStatRow(String label, JLabel value)
    {
        JPanel row = new JPanel(new BorderLayout(4, 0));
        row.setOpaque(false);
        row.setAlignmentX(LEFT_ALIGNMENT);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 22));
        JLabel k = new JLabel(label);
        k.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        k.setForeground(TEXT_MUTED);
        value.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));
        if (value.getForeground() == null || value.getForeground().equals(Color.BLACK))
        {
            value.setForeground(TEXT_MAIN);
        }
        value.setHorizontalAlignment(SwingConstants.RIGHT);
        row.add(k, BorderLayout.WEST);
        row.add(value, BorderLayout.EAST);
        return row;
    }

    private JButton makeBtn(String text)
    {
        JButton b = new JButton(text);
        b.setFocusPainted(false);
        b.setBorderPainted(false);
        b.setOpaque(true);
        b.setBackground(BTN_OFF);
        b.setForeground(TEXT_MAIN);
        b.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));
        b.setMargin(new Insets(4, 10, 4, 10));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    private void updateRangeStyles()
    {
        for (Map.Entry<RangePreset, JButton> e : rangeButtons.entrySet())
        {
            boolean sel = e.getKey() == activeRange;
            e.getValue().setBackground(sel ? BTN_ACTIVE : BTN_OFF);
            e.getValue().setForeground(sel ? Color.WHITE : TEXT_MAIN);
        }
    }

    private void loadItemIcon(int itemId)
    {
        if (itemManager == null)
        {
            return;
        }
        try
        {
            AsyncBufferedImage img = itemManager.getImage(itemId);
            if (img != null)
            {
                Runnable apply = () -> {
                    ImageIcon ic = new ImageIcon(img);
                    headerIcon.setIcon(ic);
                    sideIcon.setIcon(ic);
                };
                apply.run();
                img.onLoaded(() -> SwingUtilities.invokeLater(apply));
            }
        }
        catch (Throwable ignored)
        {
        }
    }

    private void updateSidebarStatic()
    {
        ItemFeatures f = currentFeatures;
        if (f != null)
        {
            valDailyVol.setText(NF.format(f.vol24hTotal));
            valLastLowTime.setText(f.lowTime != null ? FMT_FULL.format(Instant.ofEpochSecond(f.lowTime)) : "-");
            valLastLowPrice.setText(f.low != null ? NF.format(f.low) : "-");
            valLastHighTime.setText(f.highTime != null ? FMT_FULL.format(Instant.ofEpochSecond(f.highTime)) : "-");
            valLastHighPrice.setText(f.high != null ? NF.format(f.high) : "-");
        }
        else
        {
            valDailyVol.setText("-");
            valLastLowTime.setText("-");
            valLastLowPrice.setText("-");
            valLastHighTime.setText("-");
            valLastHighPrice.setText("-");
        }

        PricePair pp = currentSuggestedPrices;
        if (pp != null)
        {
            valSuggestedBuy.setText(NF.format(pp.buyPrice));
            valSuggestedSell.setText(NF.format(pp.sellPrice));
            valNetMargin.setText((pp.netMarginGp >= 0 ? "+" : "") + NF.format(pp.netMarginGp));
            valNetMargin.setForeground(pp.netMarginGp >= 0 ? PROFIT_GREEN : LOSS_RED);
        }
        else
        {
            valSuggestedBuy.setText("-");
            valSuggestedSell.setText("-");
            valNetMargin.setText("-");
            valNetMargin.setForeground(TEXT_MUTED);
        }

        AlphaV5Engine.AlphaPrediction ap = currentAlphaPred;
        if (ap != null)
        {
            forecastHeader.setText("Alpha v5 AI Forecast");
            double driftPct = ap.predDrift30m * 100.0;
            valAlphaTrend.setText(String.format(Locale.US, "%+.2f%%", driftPct));
            valAlphaTrend.setForeground(driftPct >= 0.0 ? PROFIT_GREEN : LOSS_RED);
            double crashPct = ap.crashProb * 100.0;
            valAlphaCrash.setText(String.format(Locale.US, "%.1f%%", crashPct));
            valAlphaCrash.setForeground(crashPct <= 12.0 ? PROFIT_GREEN : (crashPct <= 25.0 ? HIGH_ORANGE : LOSS_RED));
        }
        else
        {
            forecastHeader.setText(quantileModel != null && quantileModel.isLoaded() ? "LightGBM ML Forecast" : "GE Copilot Forecast");
            valAlphaTrend.setText("-");
            valAlphaTrend.setForeground(TEXT_MUTED);
            valAlphaCrash.setText("-");
            valAlphaCrash.setForeground(TEXT_MUTED);
        }

        if (currentOfferPrice != null)
        {
            valOpenOffer.setText(NF.format(currentOfferPrice));
            valOpenOffer.setForeground(TEXT_MAIN);
        }
        else if (pp != null)
        {
            valOpenOffer.setText(NF.format(pp.buyPrice));
            valOpenOffer.setForeground(TEXT_MUTED);
        }
        else
        {
            valOpenOffer.setText("-");
        }
    }

    private void loadRange(RangePreset preset, boolean forceRefresh)
    {
        if (currentItemId <= 0 || wikiClient == null || worker == null || worker.isShutdown())
        {
            return;
        }
        this.activeRange = preset;
        updateRangeStyles();
        final int itemId = this.currentItemId;
        final long tok = ++this.loadToken;
        headerStatus.setText("Loading " + preset.label + "...");
        canvas.setLoading(true, null);

        worker.execute(() -> {
            try
            {
                List<PriceBucket> raw = wikiClient.fetchTimeseries(itemId, preset.timestep, forceRefresh);
                long nowSec = Instant.now().getEpochSecond();
                long cutoff = nowSec - preset.windowSeconds;
                List<PriceBucket> filtered = new ArrayList<>();
                for (PriceBucket b : raw)
                {
                    if (b.timestamp >= cutoff)
                    {
                        filtered.add(b);
                    }
                }
                if (filtered.isEmpty())
                {
                    filtered = raw;
                }

                // Also pull 1h series quietly for accurate 24h / 7d % change in sidebar (anchored to live mid)
                Double liveMid = null;
                if (currentFeatures != null)
                {
                    if (currentFeatures.high != null && currentFeatures.low != null)
                    {
                        liveMid = 0.5 * (currentFeatures.high + currentFeatures.low);
                    }
                    else if (currentFeatures.high != null)
                    {
                        liveMid = currentFeatures.high.doubleValue();
                    }
                    else if (currentFeatures.low != null)
                    {
                        liveMid = currentFeatures.low.doubleValue();
                    }
                }
                Double chg24h = computeChangePct(raw, nowSec - 86400L, liveMid);
                Double chg7d = null;
                try
                {
                    List<PriceBucket> weekSeries = "1h".equals(preset.timestep)
                        ? raw : wikiClient.fetchTimeseries(itemId, "1h", false);
                    if (chg24h == null)
                    {
                        chg24h = computeChangePct(weekSeries, nowSec - 86400L, liveMid);
                    }
                    chg7d = computeChangePct(weekSeries, nowSec - 7L * 86400L, liveMid);
                }
                catch (Throwable ignored)
                {
                }

                final List<PriceBucket> displayPoints = filtered;
                final Double final24h = chg24h;
                final Double final7d = chg7d;
                SwingUtilities.invokeLater(() -> {
                    if (tok != loadToken)
                    {
                        return;
                    }
                    headerStatus.setText(displayPoints.size() + " points (" + preset.timestep + ")");
                    setChangeLabel(valChange24h, final24h);
                    setChangeLabel(valChangeWeek, final7d);
                    QuantileModel.QuantileForecast qf = (quantileModel != null && quantileModel.isLoaded() && currentFeatures != null)
                        ? quantileModel.predict(currentFeatures) : null;
                    canvas.setData(displayPoints, preset, currentFeatures, currentSuggestedPrices, currentOfferPrice, currentOfferLabel, final24h, final7d, qf);
                });
            }
            catch (Throwable t)
            {
                SwingUtilities.invokeLater(() -> {
                    if (tok != loadToken) return;
                    headerStatus.setText("Load failed");
                    canvas.setLoading(false, "Failed to load chart: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
                });
            }
        });
    }

    private static Double computeChangePct(List<PriceBucket> pts, long targetTs, Double liveMid)
    {
        if (pts == null || pts.size() < 2) return null;
        Double lastMid = liveMid;
        if (lastMid == null)
        {
            for (int i = pts.size() - 1; i >= 0; i--)
            {
                lastMid = mid(pts.get(i));
                if (lastMid != null) break;
            }
        }
        Double startMid = null;
        for (PriceBucket b : pts)
        {
            if (b.timestamp >= targetTs)
            {
                startMid = mid(b);
                if (startMid != null) break;
            }
        }
        if (lastMid == null || startMid == null || startMid <= 0.0) return null;
        return ((lastMid - startMid) / startMid) * 100.0;
    }

    private static Double mid(PriceBucket b)
    {
        if (b.avgHighPrice != null && b.avgLowPrice != null) return 0.5 * (b.avgHighPrice + b.avgLowPrice);
        if (b.avgHighPrice != null) return b.avgHighPrice;
        return b.avgLowPrice;
    }

    private static void setChangeLabel(JLabel lbl, Double pct)
    {
        if (pct == null)
        {
            lbl.setText("-");
            lbl.setForeground(TEXT_MUTED);
            return;
        }
        lbl.setText(String.format(Locale.US, "%+.2f%%", pct));
        lbl.setForeground(pct >= 0.0 ? PROFIT_GREEN : LOSS_RED);
    }

    private static String escapeHtml(String s)
    {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String formatAxisPrice(double v)
    {
        double a = Math.abs(v);
        if (a >= 1_000_000_000.0) return String.format(Locale.US, "%.2fB", v / 1_000_000_000.0);
        if (a >= 10_000_000.0) return String.format(Locale.US, "%.1fM", v / 1_000_000.0);
        if (a >= 1_000_000.0) return String.format(Locale.US, "%.2fM", v / 1_000_000.0);
        if (a >= 10_000.0) return String.format(Locale.US, "%.1fK", v / 1_000.0);
        return NF.format(Math.round(v));
    }

    /** Custom high-DPI Swing chart rendering price lines, forecast IQR bands, volume bars & tooltip. */
    private static final class GraphCanvas extends JPanel
    {
        private List<PriceBucket> points = new ArrayList<>();
        private RangePreset range = RangePreset.DAY;
        private ItemFeatures features;
        private PricePair suggestedPrices;
        private Long offerPrice;
        private String offerLabel = "offer buy price";
        private Double change24hPct = null;
        private Double changeWeekPct = null;
        private QuantileModel.QuantileForecast mlForecast = null;
        boolean showSma = false;
        boolean showEma = true;
        boolean showBollinger = true;
        boolean showVwap = true;
        private boolean loading = false;
        private String errorMsg = null;
        private int hoverX = -1;
        private int hoverY = -1;

        GraphCanvas()
        {
            setBackground(BG_WINDOW);
            addMouseMotionListener(new MouseMotionAdapter()
            {
                @Override
                public void mouseMoved(MouseEvent e)
                {
                    hoverX = e.getX();
                    hoverY = e.getY();
                    repaint();
                }
            });
            addMouseListener(new MouseAdapter()
            {
                @Override
                public void mouseExited(MouseEvent e)
                {
                    hoverX = -1;
                    hoverY = -1;
                    repaint();
                }
            });
        }

        void toggleSma() { showSma = !showSma; repaint(); }
        void toggleEma() { showEma = !showEma; repaint(); }
        void toggleBollinger() { showBollinger = !showBollinger; repaint(); }
        void toggleVwap() { showVwap = !showVwap; repaint(); }

        void setLoading(boolean isLoading, String err)
        {
            this.loading = isLoading;
            this.errorMsg = err;
            repaint();
        }

        void setData(
            List<PriceBucket> pts,
            RangePreset preset,
            ItemFeatures feat,
            PricePair suggested,
            Long offer,
            String label,
            Double chg24h,
            Double chgWeek,
            QuantileModel.QuantileForecast qf
        )
        {
            this.points = pts != null ? pts : new ArrayList<>();
            this.range = preset;
            this.features = feat;
            this.suggestedPrices = suggested;
            this.offerPrice = offer;
            this.offerLabel = label != null ? label : "offer buy price";
            this.change24hPct = chg24h;
            this.changeWeekPct = chgWeek;
            this.mlForecast = qf;
            this.loading = false;
            this.errorMsg = null;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g0)
        {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0.create();
            try
            {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

                int w = getWidth();
                int h = getHeight();
                if (loading)
                {
                    drawCentered(g, w, h, "Loading live OSRS Wiki price history...", TEXT_MUTED);
                    return;
                }
                if (errorMsg != null)
                {
                    drawCentered(g, w, h, errorMsg, LOSS_RED);
                    return;
                }
                if (points.isEmpty())
                {
                    drawCentered(g, w, h, "No price history available for this item.", TEXT_MUTED);
                    return;
                }

                int padL = 62;
                int padR = 16;
                int padT = 32;
                int padB = 26;
                int gapPV = 16;
                int plotW = Math.max(80, w - padL - padR);
                int totalH = Math.max(120, h - padT - padB - gapPV);
                int priceH = (int) (totalH * 0.74);
                int volH = totalH - priceH;
                int priceTop = padT;
                int priceBot = priceTop + priceH;
                int volTop = priceBot + gapPV;
                int volBot = volTop + volH;

                // Legend across top
                drawLegend(g, padL, 18);

                // Reserve right 20% of X axis for forecast cone when we have EWMA forecast stats
                boolean hasForecast = features != null && features.ewmaLow6h != null && features.ewmaHigh6h != null;
                int histW = hasForecast ? (int) (plotW * 0.78) : plotW;
                int fcW = plotW - histW;

                long minTs = points.get(0).timestamp;
                long maxTs = points.get(points.size() - 1).timestamp;
                long spanTs = Math.max(300L, maxTs - minTs);

                double minP = Double.MAX_VALUE;
                double maxP = -Double.MAX_VALUE;
                long maxVol = 1L;
                for (PriceBucket b : points)
                {
                    if (b.avgLowPrice != null)
                    {
                        minP = Math.min(minP, b.avgLowPrice);
                        maxP = Math.max(maxP, b.avgLowPrice);
                    }
                    if (b.avgHighPrice != null)
                    {
                        minP = Math.min(minP, b.avgHighPrice);
                        maxP = Math.max(maxP, b.avgHighPrice);
                    }
                    maxVol = Math.max(maxVol, b.lowPriceVolume + b.highPriceVolume);
                }

                Long refLinePrice = offerPrice != null ? offerPrice
                    : (suggestedPrices != null ? Long.valueOf(suggestedPrices.buyPrice) : null);
                if (refLinePrice != null)
                {
                    minP = Math.min(minP, refLinePrice.doubleValue());
                    maxP = Math.max(maxP, refLinePrice.doubleValue());
                }
                if (hasForecast)
                {
                    double sigL = features.sigmaLow6h > 0 ? features.sigmaLow6h : features.ewmaLow6h * 0.005;
                    double sigH = features.sigmaHigh6h > 0 ? features.sigmaHigh6h : features.ewmaHigh6h * 0.005;
                    minP = Math.min(minP, features.ewmaLow6h - sigL * 1.4);
                    maxP = Math.max(maxP, features.ewmaHigh6h + sigH * 1.4);
                }

                if (minP >= maxP)
                {
                    minP = Math.max(0.0, minP * 0.98);
                    maxP = maxP * 1.02 + 1.0;
                }
                double padRange = (maxP - minP) * 0.08;
                minP = Math.max(0.0, minP - padRange);
                maxP += padRange;

                // Horizontal price grid + Y labels
                g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
                int yTicks = 6;
                for (int i = 0; i <= yTicks; i++)
                {
                    double frac = (double) i / yTicks;
                    int y = priceBot - (int) Math.round(frac * priceH);
                    double val = minP + frac * (maxP - minP);
                    g.setColor(GRID_LINE);
                    g.drawLine(padL, y, padL + plotW, y);
                    g.setColor(TEXT_MUTED);
                    String lbl = formatAxisPrice(val);
                    int sw = g.getFontMetrics().stringWidth(lbl);
                    g.drawString(lbl, padL - sw - 6, y + 3);
                }

                // Vertical time grid + X labels
                int xTicks = 6;
                for (int i = 0; i <= xTicks; i++)
                {
                    double frac = (double) i / xTicks;
                    int x = padL + (int) Math.round(frac * histW);
                    long ts = minTs + (long) (frac * spanTs);
                    g.setColor(GRID_LINE);
                    g.drawLine(x, priceTop, x, volBot);
                    g.setColor(TEXT_MUTED);
                    String lbl = (range == RangePreset.DAY || range == RangePreset.SIX_HOURS)
                        ? FMT_TIME.format(Instant.ofEpochSecond(ts))
                        : FMT_DAY.format(Instant.ofEpochSecond(ts));
                    int sw = g.getFontMetrics().stringWidth(lbl);
                    g.drawString(lbl, x - sw / 2, volBot + 15);
                }

                // Forecast cone (right 20% matching Flipping Copilot)
                if (hasForecast && fcW > 20)
                {
                    drawForecastCone(g, padL + histW, fcW, priceTop, priceH, minP, maxP);
                }

                // Draw 24h Technical Indicators (Bollinger Bands ±2σ, SMA, EMA, VWAP) beneath price lines
                drawIndicators(g, padL, histW, priceTop, priceH, minTs, spanTs, minP, maxP);

                // Draw historical High (orange) and Low (blue) lines + dots
                drawSeries(g, padL, histW, priceTop, priceH, minTs, spanTs, minP, maxP, true, HIGH_ORANGE);
                drawSeries(g, padL, histW, priceTop, priceH, minTs, spanTs, minP, maxP, false, LOW_BLUE);

                // Horizontal dashed reference line (open offer or suggested buy)
                if (refLinePrice != null && refLinePrice >= minP && refLinePrice <= maxP)
                {
                    int ry = priceToY(refLinePrice, priceTop, priceH, minP, maxP);
                    Stroke prevStroke = g.getStroke();
                    g.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0, new float[]{5f, 4f}, 0));
                    g.setColor(new Color(230, 235, 240, 210));
                    g.drawLine(padL, ry, padL + plotW, ry);
                    g.setStroke(prevStroke);
                    String rl = offerLabel + ": " + NF.format(refLinePrice);
                    int rlw = g.getFontMetrics().stringWidth(rl);
                    g.setColor(new Color(220, 226, 234));
                    g.drawString(rl, padL + plotW - rlw - 4, ry + 12);
                }

                // Volume histogram border + stacked bars
                g.setColor(BORDER_COL);
                g.drawLine(padL, volTop - 2, padL + plotW, volTop - 2);
                g.setColor(TEXT_MUTED);
                g.drawString(formatAxisPrice(maxVol), 6, volTop + 10);
                g.drawString("0", padL - 14, volBot);

                int barW = Math.max(2, Math.min(10, histW / Math.max(1, points.size()) - 1));
                for (PriceBucket b : points)
                {
                    int x = padL + (int) Math.round(((double) (b.timestamp - minTs) / spanTs) * histW);
                    int lowH = (int) Math.round(((double) b.lowPriceVolume / maxVol) * (volH - 4));
                    int hiH = (int) Math.round(((double) b.highPriceVolume / maxVol) * (volH - 4));
                    if (lowH > 0)
                    {
                        g.setColor(new Color(56, 168, 240, 195));
                        g.fillRect(x - barW / 2, volBot - lowH, barW, lowH);
                    }
                    if (hiH > 0)
                    {
                        g.setColor(new Color(238, 126, 46, 195));
                        g.fillRect(x - barW / 2, volBot - lowH - hiH, barW, hiH);
                    }
                }

                // Interactive crosshair + floating tooltip
                if (hoverX >= padL && hoverX <= padL + histW && hoverY >= priceTop && hoverY <= volBot)
                {
                    PriceBucket nearest = findNearest(hoverX, padL, histW, minTs, spanTs);
                    if (nearest != null)
                    {
                        int nx = padL + (int) Math.round(((double) (nearest.timestamp - minTs) / spanTs) * histW);
                        g.setColor(new Color(200, 210, 225, 110));
                        g.drawLine(nx, priceTop, nx, volBot);
                        drawTooltip(g, nearest, nx, hoverY, w, h);
                    }
                }
            }
            finally
            {
                g.dispose();
            }
        }

        private void drawLegend(Graphics2D g, int startX, int y)
        {
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
            int x = startX;
            x = drawLegendItem(g, x, y, LOW_BLUE, "Lows (insta-sell)", false);
            x = drawLegendItem(g, x + 14, y, HIGH_ORANGE, "Highs (insta-buy)", false);
            x = drawLegendItem(g, x + 14, y, LOW_BLUE, "Low prediction", true);
            drawLegendItem(g, x + 14, y, HIGH_ORANGE, "High prediction", true);
        }

        private int drawLegendItem(Graphics2D g, int x, int y, Color col, String text, boolean dashed)
        {
            Stroke prev = g.getStroke();
            g.setColor(col);
            if (dashed)
            {
                g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0, new float[]{4f, 3f}, 0));
            }
            else
            {
                g.setStroke(new BasicStroke(2.0f));
            }
            g.drawLine(x, y - 4, x + 14, y - 4);
            g.setStroke(prev);
            g.setColor(TEXT_MUTED);
            g.drawString(text, x + 18, y);
            return x + 18 + g.getFontMetrics().stringWidth(text);
        }

        private void drawForecastCone(Graphics2D g, int startX, int fcW, int priceTop, int priceH, double minP, double maxP)
        {
            // 1. Anchor t=0 seamlessly to the live/last plotted low and high prices (zero vertical jump)
            double lastLow = findLastSidePrice(false, features.low != null ? features.low.doubleValue() : features.ewmaLow6h);
            double lastHigh = findLastSidePrice(true, features.high != null ? features.high.doubleValue() : features.ewmaHigh6h);
            if (lastHigh < lastLow)
            {
                double tmp = lastHigh;
                lastHigh = lastLow;
                lastLow = tmp;
            }

            // 2. Use trained LightGBM ML p25/p50/p75 predictions when available, falling back to empirical EWMA
            double[] lowDist = computeEmpiricalEqAndIqr(false, features.ewmaLow6h, features.sigmaLow6h);
            double[] highDist = computeEmpiricalEqAndIqr(true, features.ewmaHigh6h, features.sigmaHigh6h);

            double eqLow;
            double eqHigh;
            double iqrLow;
            double iqrHigh;
            if (mlForecast != null)
            {
                eqLow = mlForecast.lowP50;
                eqHigh = mlForecast.highP50;
                iqrLow = Math.max(0.5 * (mlForecast.lowP75 - mlForecast.lowP25), eqLow * 0.004);
                iqrHigh = Math.max(0.5 * (mlForecast.highP75 - mlForecast.highP25), eqHigh * 0.004);
            }
            else
            {
                eqLow = 0.65 * features.ewmaLow6h + 0.35 * lowDist[0];
                eqHigh = 0.65 * features.ewmaHigh6h + 0.35 * highDist[0];
                iqrLow = Math.max(lowDist[1], Math.max(features.sigmaLow6h, eqLow * 0.0045));
                iqrHigh = Math.max(highDist[1], Math.max(features.sigmaHigh6h, eqHigh * 0.0045));
            }

            // 3. Ornstein-Uhlenbeck mean-reversion time constants: spikes revert faster (~1.6h), normal gentle (~3.0h)
            double tauLow = Math.abs(lastLow - eqLow) > 1.5 * iqrLow ? 1.6 : 3.0;
            double tauHigh = Math.abs(lastHigh - eqHigh) > 1.5 * iqrHigh ? 1.6 : 3.0;

            // Gentle damped macro drift (from 24h/week trend, clamped so equilibrium curves softly without shooting off)
            double macroDriftPerHr = 0.0;
            if (changeWeekPct != null)
            {
                macroDriftPerHr += (changeWeekPct / 100.0) / 168.0 * 0.5;
            }
            if (change24hPct != null)
            {
                macroDriftPerHr += (change24hPct / 100.0) / 24.0 * 0.15;
            }
            macroDriftPerHr = Math.max(-0.0018, Math.min(0.0018, macroDriftPerHr));

            double horizonHrs;
            switch (range)
            {
                case SIX_HOURS: horizonHrs = 4.0; break;
                case WEEK:      horizonHrs = 24.0; break;
                case MONTH:     horizonHrs = 48.0; break;
                default:        horizonHrs = 12.0; break;
            }

            int steps = 28;
            Polygon lowPoly = new Polygon();
            Polygon highPoly = new Polygon();
            int[] xs = new int[steps + 1];
            int[] lowMidY = new int[steps + 1];
            int[] highMidY = new int[steps + 1];
            double[] lowBandTop = new double[steps + 1];
            double[] lowBandBot = new double[steps + 1];
            double[] highBandTop = new double[steps + 1];
            double[] highBandBot = new double[steps + 1];

            double minSpread = Math.max(1.0, (eqHigh - eqLow) * 0.35);

            for (int i = 0; i <= steps; i++)
            {
                double frac = (double) i / steps;
                double t = frac * horizonHrs;

                // Equilibrium with gentle macro drift
                double driftFactor = 1.0 + macroDriftPerHr * Math.min(t, 12.0);
                double eqLt = eqLow * driftFactor;
                double eqHt = eqHigh * driftFactor;

                // Smooth OU exponential curve from live price (t=0) toward equilibrium
                double pL = eqLt + (lastLow - eqLow) * Math.exp(-t / tauLow);
                double pH = eqHt + (lastHigh - eqHigh) * Math.exp(-t / tauHigh);
                if (pH < pL + minSpread)
                {
                    pH = pL + minSpread;
                }

                // OU diffusion IQR: starts pinched tightly at t=0 and expands smoothly into ribbons
                double ouGrow = Math.sqrt(0.05 + (1.0 - Math.exp(-t / 2.2)) * 1.05) * Math.sqrt(1.0 + t / 20.0);
                double bL = iqrLow * ouGrow;
                double bH = iqrHigh * ouGrow;

                int x = startX + (int) Math.round(frac * fcW);
                xs[i] = x;
                lowMidY[i] = priceToY(pL, priceTop, priceH, minP, maxP);
                highMidY[i] = priceToY(pH, priceTop, priceH, minP, maxP);
                lowBandTop[i] = pL + bL;
                lowBandBot[i] = pL - bL;
                highBandTop[i] = pH + bH;
                highBandBot[i] = pH - bH;

                lowPoly.addPoint(x, priceToY(lowBandTop[i], priceTop, priceH, minP, maxP));
                highPoly.addPoint(x, priceToY(highBandTop[i], priceTop, priceH, minP, maxP));
            }
            for (int i = steps; i >= 0; i--)
            {
                lowPoly.addPoint(xs[i], priceToY(lowBandBot[i], priceTop, priceH, minP, maxP));
                highPoly.addPoint(xs[i], priceToY(highBandBot[i], priceTop, priceH, minP, maxP));
            }

            g.setColor(LOW_IQR);
            g.fillPolygon(lowPoly);
            g.setColor(HIGH_IQR);
            g.fillPolygon(highPoly);

            Stroke prev = g.getStroke();
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0, new float[]{4f, 4f}, 0));
            g.setColor(LOW_BLUE);
            g.drawPolyline(xs, lowMidY, steps + 1);
            g.setColor(HIGH_ORANGE);
            g.drawPolyline(xs, highMidY, steps + 1);
            g.setStroke(prev);
        }

        private double findLastSidePrice(boolean highSide, double fallback)
        {
            if (points != null)
            {
                for (int i = points.size() - 1; i >= 0; i--)
                {
                    Double v = highSide ? points.get(i).avgHighPrice : points.get(i).avgLowPrice;
                    if (v != null && v > 0.0)
                    {
                        return v;
                    }
                }
            }
            return fallback;
        }

        private double[] computeEmpiricalEqAndIqr(boolean highSide, double fallbackEq, double fallbackSig)
        {
            List<Double> vals = new ArrayList<>();
            if (points != null && !points.isEmpty())
            {
                int start = Math.max(0, points.size() - 144); // ~12h on 5m series
                for (int i = start; i < points.size(); i++)
                {
                    Double v = highSide ? points.get(i).avgHighPrice : points.get(i).avgLowPrice;
                    if (v != null && v > 0.0)
                    {
                        vals.add(v);
                    }
                }
            }
            if (vals.size() < 4)
            {
                return new double[]{fallbackEq, fallbackSig};
            }
            vals.sort(Double::compareTo);
            double p25 = vals.get(vals.size() / 4);
            double p50 = vals.get(vals.size() / 2);
            double p75 = vals.get((vals.size() * 3) / 4);
            double iqrHalf = Math.max((p75 - p25) * 0.5, p50 * 0.004);
            return new double[]{p50, iqrHalf};
        }

        private void drawIndicators(
            Graphics2D g,
            int padL,
            int histW,
            int priceTop,
            int priceH,
            long minTs,
            long spanTs,
            double minP,
            double maxP
        )
        {
            if ((!showSma && !showEma && !showBollinger && !showVwap) || points.size() < 3)
            {
                return;
            }
            int n = points.size();
            long winSec = 24L * 3600L;
            int[] xs = new int[n];
            double[] sma = new double[n];
            double[] std = new double[n];
            double[] ema = new double[n];
            double[] vwap = new double[n];
            boolean[] valid = new boolean[n];

            double emaVal = -1.0;
            // Choose EMA smoothing factor matching ~24h window (2 / (N_win + 1))
            double stepSec = Math.max(300.0, (double) spanTs / Math.max(1, n - 1));
            double winPts = Math.max(6.0, winSec / stepSec);
            double alpha = 2.0 / (winPts + 1.0);

            for (int i = 0; i < n; i++)
            {
                PriceBucket cur = points.get(i);
                xs[i] = padL + (int) Math.round(((double) (cur.timestamp - minTs) / spanTs) * histW);
                Double curMid = mid(cur);
                if (curMid != null)
                {
                    emaVal = (emaVal < 0.0) ? curMid : (alpha * curMid + (1.0 - alpha) * emaVal);
                }

                long cutoff = cur.timestamp - winSec;
                double sum = 0.0;
                double sumSq = 0.0;
                int cnt = 0;
                double pvSum = 0.0;
                double vSum = 0.0;
                for (int j = i; j >= 0; j--)
                {
                    PriceBucket b = points.get(j);
                    if (b.timestamp < cutoff) break;
                    Double m = mid(b);
                    if (m != null)
                    {
                        sum += m;
                        sumSq += m * m;
                        cnt++;
                        double vol = Math.max(1.0, (double) (b.highPriceVolume + b.lowPriceVolume));
                        pvSum += m * vol;
                        vSum += vol;
                    }
                }
                if (cnt > 0 && emaVal > 0.0)
                {
                    double mean = sum / cnt;
                    double var = Math.max(0.0, (sumSq / cnt) - mean * mean);
                    sma[i] = mean;
                    std[i] = Math.sqrt(var);
                    ema[i] = emaVal;
                    vwap[i] = vSum > 0.0 ? (pvSum / vSum) : mean;
                    valid[i] = true;
                }
            }

            if (showBollinger)
            {
                Polygon bbPoly = new Polygon();
                List<Integer> vIdx = new ArrayList<>(n);
                for (int i = 0; i < n; i++)
                {
                    if (valid[i])
                    {
                        vIdx.add(i);
                        bbPoly.addPoint(xs[i], priceToY(sma[i] + 2.0 * std[i], priceTop, priceH, minP, maxP));
                    }
                }
                for (int k = vIdx.size() - 1; k >= 0; k--)
                {
                    int i = vIdx.get(k);
                    bbPoly.addPoint(xs[i], priceToY(sma[i] - 2.0 * std[i], priceTop, priceH, minP, maxP));
                }
                if (vIdx.size() >= 2)
                {
                    g.setColor(IND_BB_FILL);
                    g.fillPolygon(bbPoly);
                    g.setColor(IND_BB_LINE);
                    g.setStroke(new BasicStroke(1.0f));
                    for (int k = 1; k < vIdx.size(); k++)
                    {
                        int a = vIdx.get(k - 1);
                        int b = vIdx.get(k);
                        g.drawLine(xs[a], priceToY(sma[a] + 2.0 * std[a], priceTop, priceH, minP, maxP),
                            xs[b], priceToY(sma[b] + 2.0 * std[b], priceTop, priceH, minP, maxP));
                        g.drawLine(xs[a], priceToY(sma[a] - 2.0 * std[a], priceTop, priceH, minP, maxP),
                            xs[b], priceToY(sma[b] - 2.0 * std[b], priceTop, priceH, minP, maxP));
                    }
                }
            }

            if (showSma) drawIndicatorLine(g, xs, sma, valid, priceTop, priceH, minP, maxP, IND_SMA);
            if (showVwap) drawIndicatorLine(g, xs, vwap, valid, priceTop, priceH, minP, maxP, IND_VWAP);
            if (showEma) drawIndicatorLine(g, xs, ema, valid, priceTop, priceH, minP, maxP, IND_EMA);
        }

        private static void drawIndicatorLine(
            Graphics2D g,
            int[] xs,
            double[] ys,
            boolean[] valid,
            int priceTop,
            int priceH,
            double minP,
            double maxP,
            Color col
        )
        {
            g.setColor(col);
            g.setStroke(new BasicStroke(1.4f));
            int prevX = -1;
            int prevY = -1;
            for (int i = 0; i < xs.length; i++)
            {
                if (!valid[i]) continue;
                int y = priceToY(ys[i], priceTop, priceH, minP, maxP);
                if (prevX >= 0)
                {
                    g.drawLine(prevX, prevY, xs[i], y);
                }
                prevX = xs[i];
                prevY = y;
            }
        }

        private void drawSeries(
            Graphics2D g,
            int padL,
            int histW,
            int priceTop,
            int priceH,
            long minTs,
            long spanTs,
            double minP,
            double maxP,
            boolean highSide,
            Color color
        )
        {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.5f));
            int prevX = -1;
            int prevY = -1;
            for (PriceBucket b : points)
            {
                Double v = highSide ? b.avgHighPrice : b.avgLowPrice;
                if (v == null) continue;
                int x = padL + (int) Math.round(((double) (b.timestamp - minTs) / spanTs) * histW);
                int y = priceToY(v, priceTop, priceH, minP, maxP);
                if (prevX >= 0)
                {
                    g.drawLine(prevX, prevY, x, y);
                }
                g.fillOval(x - 2, y - 2, 4, 4);
                prevX = x;
                prevY = y;
            }
        }

        private PriceBucket findNearest(int mx, int padL, int histW, long minTs, long spanTs)
        {
            long targetTs = minTs + (long) (((double) (mx - padL) / histW) * spanTs);
            PriceBucket best = null;
            long bestDiff = Long.MAX_VALUE;
            for (PriceBucket b : points)
            {
                long d = Math.abs(b.timestamp - targetTs);
                if (d < bestDiff)
                {
                    bestDiff = d;
                    best = b;
                }
            }
            return best;
        }

        private void drawTooltip(Graphics2D g, PriceBucket b, int nx, int my, int w, int h)
        {
            List<String> lines = new ArrayList<>();
            lines.add(FMT_FULL.format(Instant.ofEpochSecond(b.timestamp)));
            if (b.avgHighPrice != null)
            {
                lines.add("High: " + NF.format(Math.round(b.avgHighPrice)) + " (v=" + b.highPriceVolume + ")");
            }
            if (b.avgLowPrice != null)
            {
                lines.add("Low:  " + NF.format(Math.round(b.avgLowPrice)) + " (v=" + b.lowPriceVolume + ")");
            }
            if (b.avgHighPrice != null && b.avgLowPrice != null)
            {
                long lo = Math.round(b.avgLowPrice);
                long hi = Math.round(b.avgHighPrice);
                long net = GeMaths.netMargin(lo, hi, features != null ? features.itemId : 0);
                lines.add("Net (after 2% tax): " + (net >= 0 ? "+" : "") + NF.format(net));
            }

            g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            FontMetrics fm = g.getFontMetrics();
            int boxW = 0;
            for (String s : lines) boxW = Math.max(boxW, fm.stringWidth(s));
            boxW += 16;
            int lineH = fm.getHeight() + 2;
            int boxH = lines.size() * lineH + 10;

            int bx = (nx + 14 + boxW < w) ? (nx + 14) : Math.max(8, nx - boxW - 14);
            int by = Math.max(36, Math.min(h - boxH - 12, my - boxH / 2));

            g.setColor(new Color(18, 20, 24, 238));
            g.fillRoundRect(bx, by, boxW, boxH, 6, 6);
            g.setColor(BORDER_COL);
            g.drawRoundRect(bx, by, boxW, boxH, 6, 6);

            int ty = by + 16;
            for (int i = 0; i < lines.size(); i++)
            {
                String line = lines.get(i);
                if (i == 0) g.setColor(TEXT_MUTED);
                else if (line.startsWith("High")) g.setColor(HIGH_ORANGE);
                else if (line.startsWith("Low")) g.setColor(LOW_BLUE);
                else g.setColor(line.contains("+") ? PROFIT_GREEN : LOSS_RED);
                g.drawString(line, bx + 8, ty);
                ty += lineH;
            }
        }

        private static int priceToY(double val, int top, int height, double minP, double maxP)
        {
            double frac = (val - minP) / Math.max(1e-6, maxP - minP);
            frac = Math.max(0.0, Math.min(1.0, frac));
            return top + height - (int) Math.round(frac * height);
        }

        private static void drawCentered(Graphics2D g, int w, int h, String msg, Color col)
        {
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
            g.setColor(col);
            int sw = g.getFontMetrics().stringWidth(msg);
            g.drawString(msg, (w - sw) / 2, h / 2);
        }
    }
}
