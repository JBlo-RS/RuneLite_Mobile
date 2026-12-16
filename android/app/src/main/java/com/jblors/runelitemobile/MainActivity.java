package com.jblors.runelitemobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Modern responsive launch screen for RuneLite Mobile:
 * full-width 2-column dashboard on tablets (single column on phones),
 * quick Play / Developer Mode / Local Plugins hub, active Jagex account card,
 * clean non-redundant Display & Performance controls, and 1-tap in-app APK updates.
 */
public class MainActivity extends Activity {
    private static final int REQ_IMPORT_CREDENTIALS = 1;
    private static final int REQ_IMPORT_PLUGIN = 2;
    private static final int REQ_JAGEX_LOGIN = 3;
    private static final int REQ_INSTALL_PACKAGES = 4;

    // Height of the game's virtual screen: higher = sharper picture, smaller buttons and text
    private static final int[] UI_SIZES = {1080, 900, 720, 630, 540};
    private static final String[] UI_SIZE_NAMES = {"1080p", "900p", "720p", "630p", "540p"};
    private static final String[] FPS_NAMES = {"20 FPS", "30 FPS", "50 FPS"};
    private static final int[] FPS_VALUES = {20, 30, 50};

    private static final long AUTO_UPDATE_INTERVAL_MS = 15L * 60L * 1000L;

    // Modern Obsidian + RuneLite Gold palette
    private static final int BG = 0xFF0C0F14;
    private static final int SURFACE = 0xFF151922;
    private static final int SURFACE_ALT = 0xFF1C222E;
    private static final int TRACK = 0xFF0F131B;
    private static final int BORDER = 0xFF262E3E;
    private static final int BORDER_SUBTLE = 0xFF1D2330;

    private static final int GOLD = 0xFFF2A922;
    private static final int GOLD_DEEP = 0xFFC87500;
    private static final int GOLD_TINT = 0x26F2A922;
    private static final int GOLD_BORDER = 0x88F2A922;

    private static final int GREEN = 0xFF2ED573;
    private static final int BLUE = 0xFF53A8FF;
    private static final int BLUE_TINT = 0x2253A8FF;

    private static final int TEXT = 0xFFF3F5F8;
    private static final int TEXT_SEC = 0xFFA2ACBD;
    private static final int MUTED = 0xFF6E788B;
    private static final int INK_DARK = 0xFF111318;
    private static final int RIPPLE_LIGHT = 0x26FFFFFF;
    private static final int RIPPLE_DARK = 0x33000000;

    // Header & update views
    private LinearLayout updatePill;
    private View updateDot;
    private TextView updateBtnText;
    private LinearLayout updateBanner;
    private TextView updateBannerTitle;
    private TextView updateBannerSub;
    private TextView updateBannerAction;

    // Hero & quick-action views
    private View statusDot;
    private TextView statusSummary;
    private TextView pluginsTileSub;

    // Account views
    private TextView accountAvatarText;
    private View accountActiveDot;
    private TextView accountName;
    private TextView accountHint;
    private TextView accountAction;

    // Settings views
    private LinearLayout layoutChoice;
    private LinearLayout sizeChoice;
    private LinearLayout scalingChoice;
    private LinearLayout fpsChoice;
    private LinearLayout gpuChoice;

    // Tools accordion views
    private LinearLayout more;
    private TextView moreChevron;

    // Update & download state
    private boolean checkingUpdates = false;
    private boolean showDialogWhenDone = false;
    private UpdateChecker.UpdateResult cachedUpdate = null;
    private ApkUpdater.DownloadTask activeDownload = null;
    private AlertDialog downloadDialog = null;
    private boolean pendingApkInstall = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        int widthDp = getResources().getConfiguration().screenWidthDp;
        boolean wideLayout = widthDp >= 640;
        int padH = wideLayout ? dp(24) : dp(18);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padH, dp(16), padH, dp(24));

        root.addView(header());
        root.addView(updateBannerView(), marginTop(dp(14)));

        if (wideLayout) {
            // Full-width 2-column tablet dashboard: fills the entire screen cleanly
            LinearLayout columns = new LinearLayout(this);
            columns.setOrientation(LinearLayout.HORIZONTAL);
            columns.setBaselineAligned(false);

            LinearLayout leftCol = new LinearLayout(this);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            leftCol.addView(heroCard());
            leftCol.addView(accountCard(), marginTop(dp(14)));
            leftCol.addView(toolsCard(), marginTop(dp(14)));

            LinearLayout rightCol = new LinearLayout(this);
            rightCol.setOrientation(LinearLayout.VERTICAL);
            rightCol.addView(settingsCard());

            LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
            leftLp.rightMargin = dp(8);
            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f);
            rightLp.leftMargin = dp(8);
            columns.addView(leftCol, leftLp);
            columns.addView(rightCol, rightLp);

            root.addView(columns, marginTop(dp(16)));
        } else {
            // Full-width single-column layout on phones
            root.addView(heroCard(), marginTop(dp(16)));
            root.addView(accountCard(), marginTop(dp(14)));
            root.addView(settingsCard(), marginTop(dp(14)));
            root.addView(toolsCard(), marginTop(dp(14)));
        }

        root.addView(footerView(), marginTop(dp(20)));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        // targetSdk 35 is edge-to-edge on Android 15+: keep content clear of system bars & cutouts
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return WindowInsets.CONSUMED;
            }
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });

        setContentView(scroll);
        applyDarkSystemBars();
        refresh();
        maybeCheckUpdatesSilently();
    }

    private void applyDarkSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ctrl = getWindow().getInsetsController();
            if (ctrl != null) {
                ctrl.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkGpuCrash();
        checkGpuTestCrash();
        refresh();
        if (pendingApkInstall && getPackageManager().canRequestPackageInstalls()
                && ApkProvider.apkFile(this).isFile()) {
            pendingApkInstall = false;
            launchApkInstaller();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (activeDownload != null) {
            activeDownload.cancel();
            activeDownload = null;
        }
        dismissDownloadDialog();
    }

    /** A GPU test that crashed never shows its result: show what it found before the crash. */
    private void checkGpuTestCrash() {
        File log = JvmActivity.logFile(this);
        if (!log.isFile() || log.lastModified() == prefs().getLong("gpuTestCrashSeen", 0)) return;
        String text = readLog();
        if (!text.contains("== GPU test:") || text.contains("== GPU test finished")) return;
        prefs().edit().putLong("gpuTestCrashSeen", log.lastModified()).apply();
        StringBuilder found = new StringBuilder();
        String lastStep = "";
        for (String l : text.split("\n")) {
            if (!l.startsWith("gpu: ")) continue;
            String line = l.substring(5);
            if (line.startsWith("Android") || line.startsWith("Vulkan") || line.startsWith("[")) {
                found.append(line).append('\n');
            } else {
                lastStep = line; // the step it was on (printed before each step runs)
            }
        }
        if (text.contains("assertion")) {
            for (String l : text.split("\n")) if (l.contains("assertion")) lastStep += "\n" + l.trim();
        }
        dialog()
                .setTitle("GPU test crashed")
                .setMessage("The GPU driver crashed during the test, so GPU won't work on this device yet.\n\n"
                        + "Found before the crash:\n" + found + "\nCrashed at: " + lastStep)
                .setPositiveButton("Share log", (d, w) -> shareLog())
                .setNegativeButton("Close", null)
                .show();
    }

    /**
     * If the last run crashed in the OpenGL driver (Mesa/Zink aborts with an assertion on some
     * phones' Vulkan drivers), turn the GPU setting off and say so, once per crash.
     */
    private void checkGpuCrash() {
        if (!gpu()) return;
        File log = JvmActivity.logFile(this);
        if (!log.isFile() || log.lastModified() == prefs().getLong("gpuCrashSeen", 0)) return;
        String text = readLog();
        int tail = Math.max(0, text.length() - 20000);
        String end = text.substring(tail);
        boolean mesaAbort = end.contains("src/gallium/") || end.contains("src/vulkan/")
                || (end.contains("zink_") && end.contains("assertion"));
        if (!mesaAbort) return;
        prefs().edit().putBoolean("gpu", false).putLong("gpuCrashSeen", log.lastModified()).apply();
        String line = "";
        for (String l : end.split("\n")) if (l.contains("assertion") || l.contains("src/gallium/")) line = l.trim();
        dialog()
                .setTitle("GPU turned off")
                .setMessage("The last start crashed in the GPU driver (Zink, OpenGL on this device's Vulkan "
                        + "driver), so GPU has been turned off. RuneLite works as before without it.\n\n"
                        + "This build of Zink doesn't work with some GPUs yet, e.g. Qualcomm Adreno.\n\n" + line)
                .setPositiveButton("OK", null)
                .show();
    }

    // ------------------------------------------------------------ sections

    private View header() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);

        // Logo inside a sleek rounded dark frame
        FrameLayout logoBox = new FrameLayout(this);
        logoBox.setBackground(round(SURFACE_ALT, dp(14), BORDER));
        logoBox.setPadding(dp(7), dp(7), dp(7), dp(7));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.runelite_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logoBox.addView(logo, new FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER));
        row.addView(logoBox, new LinearLayout.LayoutParams(dp(48), dp(48)));

        // Title + version pill
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(12), 0, dp(8), 0);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text("RuneLite", 22, TEXT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setLetterSpacing(-0.02f);
        titleRow.addView(name);

        TextView verPill = text("v" + BuildConfig.VERSION_NAME, 11, GOLD);
        verPill.setTypeface(Typeface.DEFAULT_BOLD);
        verPill.setPadding(dp(8), dp(2), dp(8), dp(2));
        verPill.setBackground(round(GOLD_TINT, dp(99), GOLD_BORDER));
        LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        verLp.leftMargin = dp(8);
        titleRow.addView(verPill, verLp);

        titles.addView(titleRow);
        titles.addView(text("Mobile Launcher", 12, MUTED));
        row.addView(titles, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // Interactive update check pill button
        updatePill = new LinearLayout(this);
        updatePill.setOrientation(LinearLayout.HORIZONTAL);
        updatePill.setGravity(Gravity.CENTER_VERTICAL);
        updatePill.setPadding(dp(13), dp(9), dp(13), dp(9));
        updatePill.setBackground(ripple(round(SURFACE_ALT, dp(99), BORDER), dp(99), RIPPLE_LIGHT));
        updatePill.setClickable(true);
        updatePill.setOnClickListener(v -> onCheckForUpdates(true));

        updateDot = dot(dp(7), MUTED);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.rightMargin = dp(7);
        updatePill.addView(updateDot, dotLp);

        updateBtnText = text("Updates", 12, TEXT);
        updateBtnText.setTypeface(Typeface.DEFAULT_BOLD);
        updateBtnText.setSingleLine(true);
        updatePill.addView(updateBtnText);

        row.addView(updatePill);
        return row;
    }

    private View updateBannerView() {
        updateBanner = new LinearLayout(this);
        updateBanner.setOrientation(LinearLayout.HORIZONTAL);
        updateBanner.setGravity(Gravity.CENTER_VERTICAL);
        updateBanner.setPadding(dp(14), dp(12), dp(14), dp(12));
        updateBanner.setBackground(ripple(round(GOLD_TINT, dp(14), GOLD_BORDER), dp(14), RIPPLE_LIGHT));
        updateBanner.setVisibility(View.GONE);
        updateBanner.setClickable(true);
        updateBanner.setOnClickListener(v -> {
            if (cachedUpdate != null) showUpdateDialog(cachedUpdate);
            else onCheckForUpdates(true);
        });

        View iconDot = dot(dp(9), GOLD);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        iconLp.rightMargin = dp(12);
        updateBanner.addView(iconDot, iconLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        updateBannerTitle = text("Update available", 14, GOLD);
        updateBannerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        updateBannerSub = text("Tap to download & install", 12, TEXT_SEC);
        updateBannerSub.setSingleLine(true);
        updateBannerSub.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(updateBannerTitle);
        texts.addView(updateBannerSub);
        updateBanner.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        updateBannerAction = text("Install", 12, INK_DARK);
        updateBannerAction.setTypeface(Typeface.DEFAULT_BOLD);
        updateBannerAction.setPadding(dp(13), dp(7), dp(13), dp(7));
        updateBannerAction.setBackground(round(GOLD, dp(99), 0));
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.leftMargin = dp(10);
        updateBanner.addView(updateBannerAction, actLp);

        return updateBanner;
    }

    private View heroCard() {
        LinearLayout card = card();

        // Live status summary strip
        LinearLayout strip = new LinearLayout(this);
        strip.setGravity(Gravity.CENTER_VERTICAL);

        statusDot = dot(dp(8), GREEN);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(8);
        strip.addView(statusDot, dotLp);

        statusSummary = text("", 12, TEXT_SEC);
        statusSummary.setSingleLine(true);
        statusSummary.setEllipsize(TextUtils.TruncateAt.END);
        strip.addView(statusSummary, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(strip);

        // Primary Play CTA with warm gold gradient + ripple
        LinearLayout playBtn = new LinearLayout(this);
        playBtn.setOrientation(LinearLayout.VERTICAL);
        playBtn.setGravity(Gravity.CENTER);
        playBtn.setPadding(dp(16), dp(14), dp(16), dp(14));
        playBtn.setBackground(ripple(goldGradient(dp(15)), dp(15), RIPPLE_DARK));
        playBtn.setElevation(dp(4));
        playBtn.setClickable(true);
        playBtn.setOnClickListener(v -> launch(JvmActivity.MODE_RUNELITE));

        TextView playTitle = text("\u25B6   Play RuneLite", 19, INK_DARK);
        playTitle.setTypeface(Typeface.DEFAULT_BOLD);
        playTitle.setGravity(Gravity.CENTER);
        playBtn.addView(playTitle);

        TextView playSub = text("Standard client  ·  Auto-updates RuneLite", 11, 0xCC1A1205);
        playSub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        playBtn.addView(playSub, subLp);

        card.addView(playBtn, marginTop(dp(12)));

        // Secondary quick actions row: Developer Mode & Local Plugins
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout devTile = quickActionTile(
                "DEV", BLUE, BLUE_TINT,
                "Developer Mode",
                "GE Copilot & local plugins",
                v -> launch(JvmActivity.MODE_RUNELITE_DEV));
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        leftLp.rightMargin = dp(5);
        actions.addView(devTile, leftLp);

        LinearLayout pluginsTile = quickActionTile(
                "JAR", GOLD, GOLD_TINT,
                "Local Plugins",
                "Manage or import .jar",
                v -> showPlugins());
        pluginsTileSub = (TextView) pluginsTile.getTag();
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        rightLp.leftMargin = dp(5);
        actions.addView(pluginsTile, rightLp);

        card.addView(actions, marginTop(dp(10)));
        return card;
    }

    private LinearLayout quickActionTile(String glyph, int accentColor, int badgeBg,
                                         String title, String subtitle, View.OnClickListener onClick) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(12), dp(11), dp(12), dp(11));
        tile.setBackground(ripple(round(SURFACE_ALT, dp(13), BORDER), dp(13), RIPPLE_LIGHT));
        tile.setClickable(true);
        tile.setOnClickListener(onClick);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = text(glyph, 9, accentColor);
        badge.setGravity(Gravity.CENTER);
        badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        badge.setBackground(round(badgeBg, dp(7), 0));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(32), dp(22));
        badgeLp.rightMargin = dp(8);
        top.addView(badge, badgeLp);

        TextView t = text(title, 13, TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        tile.addView(top);

        TextView sub = text(subtitle, 11, MUTED);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(sub, marginTop(dp(5)));
        tile.setTag(sub);
        return tile;
    }

    private View accountCard() {
        LinearLayout card = card();
        card.setBackground(ripple(round(SURFACE, dp(16), BORDER), dp(16), RIPPLE_LIGHT));
        card.setClickable(true);
        card.setOnClickListener(v -> onAccountAction());

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);

        // Circular character avatar with active status dot
        FrameLayout avatarWrap = new FrameLayout(this);
        accountAvatarText = text("?", 18, GOLD);
        accountAvatarText.setTypeface(Typeface.DEFAULT_BOLD);
        accountAvatarText.setGravity(Gravity.CENTER);
        accountAvatarText.setBackground(round(GOLD_TINT, dp(99), GOLD_BORDER));
        avatarWrap.addView(accountAvatarText, new FrameLayout.LayoutParams(dp(44), dp(44)));

        accountActiveDot = dot(dp(12), GREEN);
        GradientDrawable dotRing = new GradientDrawable();
        dotRing.setColor(GREEN);
        dotRing.setShape(GradientDrawable.OVAL);
        dotRing.setStroke(dp(2), SURFACE);
        accountActiveDot.setBackground(dotRing);
        FrameLayout.LayoutParams activeDotLp = new FrameLayout.LayoutParams(dp(12), dp(12), Gravity.BOTTOM | Gravity.END);
        avatarWrap.addView(accountActiveDot, activeDotLp);

        LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        avatarLp.rightMargin = dp(13);
        row.addView(avatarWrap, avatarLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(label("ACTIVE ACCOUNT"));

        accountName = text("", 16, TEXT);
        accountName.setTypeface(Typeface.DEFAULT_BOLD);
        accountName.setSingleLine(true);
        accountName.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(accountName, marginTop(dp(2)));

        accountHint = text("", 12, TEXT_SEC);
        accountHint.setSingleLine(true);
        accountHint.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(accountHint, marginTop(dp(1)));
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        accountAction = text("", 13, GOLD);
        accountAction.setTypeface(Typeface.DEFAULT_BOLD);
        accountAction.setGravity(Gravity.CENTER);
        accountAction.setPadding(dp(14), dp(8), dp(14), dp(8));
        accountAction.setBackground(round(GOLD_TINT, dp(10), GOLD_BORDER));
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.leftMargin = dp(10);
        row.addView(accountAction, actLp);

        card.addView(row);
        return card;
    }

    private View settingsCard() {
        LinearLayout card = card();

        TextView heading = text("Display & Performance", 15, TEXT);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(heading);
        card.addView(divider(dp(12)));

        card.addView(label("LAYOUT"), marginTop(dp(12)));
        layoutChoice = segmented(new String[]{"Mobile", "Classic"}, i -> {
            prefs().edit().putBoolean("mobileLayout", i == 0).apply();
            refresh();
        });
        card.addView(layoutChoice, marginTop(dp(7)));
        card.addView(hint("Mobile fills the screen with a slide-in \u25C0 RuneLite sidebar (best in Resizable mode)."),
                marginTop(dp(5)));

        card.addView(label("RESOLUTION"), marginTop(dp(13)));
        sizeChoice = segmented(UI_SIZE_NAMES, i -> {
            prefs().edit().putInt("screenHeight", UI_SIZES[i]).apply();
            refresh();
        });
        card.addView(sizeChoice, marginTop(dp(7)));
        card.addView(hint("Higher is sharper with smaller UI. On a tablet try 900p or 1080p."),
                marginTop(dp(5)));

        card.addView(label("IMAGE SCALING"), marginTop(dp(13)));
        scalingChoice = segmented(new String[]{"Smooth", "Sharp"}, i -> {
            prefs().edit().putBoolean("sharpScaling", i == 1).apply();
            refresh();
        });
        card.addView(scalingChoice, marginTop(dp(7)));
        card.addView(hint("Smooth blends pixels softly; Sharp keeps crisp pixel edges."),
                marginTop(dp(5)));

        card.addView(label("FRAME RATE"), marginTop(dp(13)));
        fpsChoice = segmented(FPS_NAMES, i -> {
            prefs().edit().putInt("maxFps", FPS_VALUES[i]).apply();
            refresh();
        });
        card.addView(fpsChoice, marginTop(dp(7)));
        card.addView(hint("Lower saves battery. Pair with RuneLite's FPS Control plugin for extra savings."),
                marginTop(dp(5)));

        card.addView(label("GPU RENDERER (EXPERIMENTAL)"), marginTop(dp(13)));
        gpuChoice = segmented(new String[]{"Off (CPU)", "On (Zink)"}, i -> {
            prefs().edit().putBoolean("gpu", i == 1).apply();
            refresh();
        });
        card.addView(gpuChoice, marginTop(dp(7)));
        card.addView(hint("Enables OpenGL via Zink on Vulkan. Also turn on RuneLite's GPU plugin in-game."),
                marginTop(dp(5)));

        return card;
    }

    private View toolsCard() {
        LinearLayout card = card();

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(dp(2), dp(4), dp(2), dp(4));
        headerRow.setBackground(ripple(round(Color.TRANSPARENT, dp(10), 0), dp(10), RIPPLE_LIGHT));
        headerRow.setClickable(true);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = text("Tools & Diagnostics", 15, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);
        titleCol.addView(text("Updates, logs & hardware tests", 12, MUTED));
        headerRow.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        moreChevron = text("\u25BE", 15, TEXT_SEC);
        moreChevron.setGravity(Gravity.CENTER);
        moreChevron.setBackground(round(SURFACE_ALT, dp(99), BORDER));
        headerRow.addView(moreChevron, new LinearLayout.LayoutParams(dp(30), dp(30)));

        headerRow.setOnClickListener(v -> {
            boolean show = more.getVisibility() != View.VISIBLE;
            more.setVisibility(show ? View.VISIBLE : View.GONE);
            moreChevron.setText(show ? "\u25B4" : "\u25BE");
        });
        card.addView(headerRow);

        more = new LinearLayout(this);
        more.setOrientation(LinearLayout.VERTICAL);
        more.setVisibility(View.GONE);
        more.addView(toolRow("UPD", GOLD, GOLD_TINT,
                "Check for updates", "Download & install the latest build directly",
                v -> onCheckForUpdates(true)));
        more.addView(toolRow("LOG", TEXT_SEC, SURFACE_ALT,
                "View last log", "Inspect console output from the previous run",
                v -> showLog()));
        more.addView(toolRow("SHR", TEXT_SEC, SURFACE_ALT,
                "Share log", "Export the full run log as a file attachment",
                v -> shareLog()));
        more.addView(toolRow("BOS", TEXT_SEC, SURFACE_ALT,
                "Share boss log", "Export Boss Helper fight details as text",
                v -> shareBossLog()));
        more.addView(toolRow("FC", GOLD, GOLD_TINT,
                "Share FC price log", "Export Flipping Copilot vs GE Copilot price comparisons",
                v -> shareFcComparisonLog()));
        more.addView(toolRow("GPU", BLUE, BLUE_TINT,
                "GPU test", "Verify Vulkan/Zink OpenGL support on this device",
                v -> launch(JvmActivity.MODE_GPU_TEST)));
        more.addView(toolRow("JVM", TEXT_SEC, SURFACE_ALT,
                "JVM probe", "Run a quick check on the embedded Java 17 runtime",
                v -> launch(JvmActivity.MODE_PROBE)));
        more.addView(toolRow("UI", TEXT_SEC, SURFACE_ALT,
                "Swing demo", "Test touch input, keyboard and AWT canvas drawing",
                v -> launch(JvmActivity.MODE_SWING_DEMO)));

        card.addView(more, marginTop(dp(6)));
        return card;
    }

    private View toolRow(String glyph, int glyphColor, int badgeBg,
                         String title, String hint, View.OnClickListener onClick) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(divider(0));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(10), dp(4), dp(10));
        row.setBackground(ripple(round(Color.TRANSPARENT, dp(10), 0), dp(10), RIPPLE_LIGHT));
        row.setClickable(true);
        row.setOnClickListener(onClick);

        TextView icon = text(glyph, 10, glyphColor);
        icon.setGravity(Gravity.CENTER);
        icon.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        icon.setBackground(round(badgeBg, dp(9), 0));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(36), dp(32));
        iconLp.rightMargin = dp(12);
        row.addView(icon, iconLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(title, 14, TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(t);
        texts.addView(text(hint, 12, MUTED));
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = text("\u203A", 18, MUTED);
        arrow.setPadding(dp(8), 0, dp(2), 0);
        row.addView(arrow);

        wrap.addView(row);
        return wrap;
    }

    private View footerView() {
        TextView foot = text("RuneLite Mobile v" + BuildConfig.VERSION_NAME
                + "  ·  Unofficial port  ·  Not affiliated with RuneLite or Jagex", 11, MUTED);
        foot.setGravity(Gravity.CENTER);
        return foot;
    }

    // ------------------------------------------------------------ state

    private SharedPreferences prefs() {
        return getSharedPreferences("settings", MODE_PRIVATE);
    }

    private int fpsIndex() {
        int f = prefs().getInt("maxFps", JvmActivity.DEFAULT_MAX_FPS);
        for (int i = 0; i < FPS_VALUES.length; i++) if (FPS_VALUES[i] == f) return i;
        return 1;
    }

    private int uiSizeIndex() {
        int h = prefs().getInt("screenHeight", JvmActivity.DEFAULT_SCREEN_HEIGHT);
        for (int i = 0; i < UI_SIZES.length; i++) if (UI_SIZES[i] == h) return i;
        return 3; // 630p
    }

    private boolean sharpScaling() {
        return prefs().getBoolean("sharpScaling", false);
    }

    private boolean gpu() {
        return prefs().getBoolean("gpu", false);
    }

    private boolean mobileLayout() {
        return prefs().getBoolean("mobileLayout", true);
    }

    private int countAvailablePlugins() {
        Set<String> unique = new HashSet<>();
        unique.addAll(LocalPlugins.builtIn(this));
        unique.addAll(LocalPlugins.installed(this));
        return unique.size();
    }

    private void refresh() {
        if (layoutChoice == null) return;

        select(layoutChoice, mobileLayout() ? 0 : 1);
        select(sizeChoice, uiSizeIndex());
        select(scalingChoice, sharpScaling() ? 1 : 0);
        select(fpsChoice, fpsIndex());
        select(gpuChoice, gpu() ? 1 : 0);

        String cfg = UI_SIZE_NAMES[uiSizeIndex()]
                + " · " + FPS_VALUES[fpsIndex()] + " FPS"
                + " · " + (mobileLayout() ? "Mobile" : "Classic")
                + " · " + (gpu() ? "GPU" : "CPU");

        int pluginCount = countAvailablePlugins();
        if (pluginsTileSub != null) {
            pluginsTileSub.setText(pluginCount + (pluginCount == 1 ? " plugin" : " plugins") + " · Import .jar");
        }

        JagexCredentials.Account active = JagexCredentials.active(this);
        int saved = JagexCredentials.list(this).size();
        if (active == null) {
            statusDot.setBackground(circle(MUTED));
            statusSummary.setText("Manual login · " + cfg);

            accountAvatarText.setText("?");
            accountAvatarText.setTextColor(MUTED);
            accountAvatarText.setBackground(round(SURFACE_ALT, dp(99), BORDER));
            accountActiveDot.setVisibility(View.GONE);

            accountName.setText("No Jagex account");
            accountHint.setText(saved == 0
                    ? "Sign in with username & password in game"
                    : saved + " saved · manual login selected");
        } else {
            statusDot.setBackground(circle(GREEN));
            statusSummary.setText(active.title() + " · " + cfg);

            String title = active.title().trim();
            String initial = title.isEmpty() ? "R" : title.substring(0, 1).toUpperCase(Locale.ROOT);
            accountAvatarText.setText(initial);
            accountAvatarText.setTextColor(GOLD);
            accountAvatarText.setBackground(round(GOLD_TINT, dp(99), GOLD_BORDER));
            accountActiveDot.setVisibility(View.VISIBLE);

            accountName.setText(active.title());
            String hint = "Auto login";
            if (!active.title().equals(active.displayName())) hint = active.displayName() + " · " + hint;
            if (saved > 1) hint += " · " + saved + " saved";
            accountHint.setText(hint);
        }

        accountAction.setText(saved == 0 ? "Add" : "Switch");
        if (saved == 0) {
            accountAction.setTextColor(INK_DARK);
            accountAction.setBackground(round(GOLD, dp(10), 0));
        } else {
            accountAction.setTextColor(GOLD);
            accountAction.setBackground(round(GOLD_TINT, dp(10), GOLD_BORDER));
        }
    }

    private void launch(String mode) {
        startActivity(JvmActivity.intent(this, mode)
                .putExtra(JvmActivity.EXTRA_SCREEN_HEIGHT, UI_SIZES[uiSizeIndex()])
                .putExtra(JvmActivity.EXTRA_MOBILE_LAYOUT, mobileLayout())
                .putExtra(JvmActivity.EXTRA_GPU, gpu())
                .putExtra(JvmActivity.EXTRA_SHARP_SCALING, sharpScaling())
                .putExtra(JvmActivity.EXTRA_MAX_FPS, FPS_VALUES[fpsIndex()]));
    }

    // ------------------------------------------------------------ Jagex accounts

    /** JagexLoginActivity comes back here with the characters it saved. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String[] ids = intent.getStringArrayExtra(JagexLoginActivity.EXTRA_SAVED_IDS);
        if (ids != null) {
            intent.removeExtra(JagexLoginActivity.EXTRA_SAVED_IDS);
            onAccountsAdded(ids);
        }
    }

    private void onAccountsAdded(String[] ids) {
        if (ids == null || ids.length == 0) return;
        if (ids.length == 1) {
            JagexCredentials.setActive(this, ids[0]);
            JagexCredentials.Account a = JagexCredentials.get(this, ids[0]);
            Toast.makeText(this, "Added " + (a == null ? "account" : a.title()), Toast.LENGTH_LONG).show();
            refresh();
        } else {
            Toast.makeText(this, "Added " + ids.length + " characters. Pick one to play.", Toast.LENGTH_LONG).show();
            refresh();
            showAccounts();
        }
    }

    private void onAccountAction() {
        if (JagexCredentials.list(this).isEmpty()) addAccount();
        else showAccounts();
    }

    /** Pick which saved character the next Play uses. */
    private void showAccounts() {
        List<JagexCredentials.Account> accounts = JagexCredentials.list(this);
        String activeId = JagexCredentials.activeId(this);
        String[] rows = new String[accounts.size() + 1];
        int checked = accounts.size();
        for (int i = 0; i < accounts.size(); i++) {
            JagexCredentials.Account a = accounts.get(i);
            rows[i] = a.title().equals(a.displayName()) ? a.title() : a.title() + "  (" + a.displayName() + ")";
            if (a.id.equals(activeId)) checked = i;
        }
        rows[accounts.size()] = "No Jagex account (username and password)";
        dialog()
                .setTitle("Jagex accounts")
                .setSingleChoiceItems(rows, checked, (d, i) -> {
                    String id = i < accounts.size() ? accounts.get(i).id : null;
                    JagexCredentials.setActive(this, id);
                    refresh();
                    d.dismiss();
                    Toast.makeText(this, id == null ? "Next Play: username and password login"
                            : "Next Play logs in as " + accounts.get(i).title(), Toast.LENGTH_SHORT).show();
                })
                .setPositiveButton("Add account", (d, w) -> addAccount())
                .setNeutralButton("Manage", (d, w) -> manageAccounts())
                .setNegativeButton("Close", null)
                .show();
    }

    private void addAccount() {
        dialog()
                .setTitle("Add Jagex account")
                .setItems(new String[]{
                        "Sign in on this device",
                        "Import credentials.properties from a PC"}, (d, i) -> {
                    if (i == 0) {
                        startActivityForResult(new Intent(this, JagexLoginActivity.class), REQ_JAGEX_LOGIN);
                    } else {
                        importCredentialsHelp();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void importCredentialsHelp() {
        dialog()
                .setTitle("Import Jagex account")
                .setMessage("Pick the credentials.properties file RuneLite wrote on your PC.\n\n"
                        + "On the PC: in the Jagex Launcher, open RuneLite's settings and add the "
                        + "client argument --insecure-write-credentials, then launch RuneLite once. "
                        + "It writes credentials.properties into the .runelite folder in your user "
                        + "folder. Copy that file to this device.\n\n"
                        + "The file logs in to your account, so treat it like a password. It is "
                        + "stored only in this app's private storage.")
                .setPositiveButton("Choose file", (d, w) -> startActivityForResult(
                        new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType("*/*"), REQ_IMPORT_CREDENTIALS))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void manageAccounts() {
        List<JagexCredentials.Account> accounts = JagexCredentials.list(this);
        if (accounts.isEmpty()) {
            showAccounts();
            return;
        }
        String[] rows = new String[accounts.size()];
        for (int i = 0; i < rows.length; i++) {
            JagexCredentials.Account a = accounts.get(i);
            rows[i] = a.title() + "  ·  " + a.sourceLabel();
        }
        dialog()
                .setTitle("Manage accounts")
                .setItems(rows, (d, i) -> manageAccount(accounts.get(i)))
                .setNegativeButton("Back", (d, w) -> showAccounts())
                .show();
    }

    private void manageAccount(JagexCredentials.Account a) {
        dialog()
                .setTitle(a.title())
                .setItems(new String[]{"Rename", "Remove from this device"}, (d, i) -> {
                    if (i == 0) renameAccount(a);
                    else confirmRemove(a);
                })
                .setNegativeButton("Back", (d, w) -> manageAccounts())
                .show();
    }

    private void renameAccount(JagexCredentials.Account a) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(a.displayName());
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        String current = a.props.getProperty(JagexCredentials.NICKNAME);
        if (current != null) input.setText(current);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(input, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        dialog()
                .setTitle("Nickname")
                .setMessage("Shown in this app only. Leave empty to use the in-game name.")
                .setView(wrap)
                .setPositiveButton("Save", (d, w) -> {
                    JagexCredentials.rename(this, a.id, input.getText().toString());
                    refresh();
                    manageAccounts();
                })
                .setNegativeButton("Cancel", (d, w) -> manageAccounts())
                .show();
    }

    private void confirmRemove(JagexCredentials.Account a) {
        dialog()
                .setTitle("Remove " + a.title() + "?")
                .setMessage("This removes its saved login from this device. You can add it again later.")
                .setPositiveButton("Remove", (d, w) -> {
                    JagexCredentials.remove(this, a.id);
                    refresh();
                    if (!JagexCredentials.list(this).isEmpty()) manageAccounts();
                })
                .setNegativeButton("Keep", (d, w) -> manageAccounts())
                .show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_INSTALL_PACKAGES) {
            if (pendingApkInstall && getPackageManager().canRequestPackageInstalls()
                    && ApkProvider.apkFile(this).isFile()) {
                pendingApkInstall = false;
                launchApkInstaller();
            } else {
                pendingApkInstall = false;
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode != REQ_JAGEX_LOGIN && data.getData() == null) return;
        if (requestCode == REQ_IMPORT_PLUGIN) {
            String error = LocalPlugins.importJar(this, data.getData());
            Toast.makeText(this, error == null ? "Plugin imported. Start Developer Mode to use it." : error,
                    Toast.LENGTH_LONG).show();
            refresh();
            if (error == null) showPlugins();
            return;
        }
        if (requestCode == REQ_JAGEX_LOGIN) {
            onAccountsAdded(data.getStringArrayExtra(JagexLoginActivity.EXTRA_SAVED_IDS));
            return;
        }
        if (requestCode != REQ_IMPORT_CREDENTIALS) return;
        try (InputStream in = getContentResolver().openInputStream(data.getData())) {
            String error = JagexCredentials.importFrom(this, in);
            Toast.makeText(this, error == null ? "Jagex account imported" : error, Toast.LENGTH_LONG).show();
        } catch (IOException e) {
            Toast.makeText(this, "Could not read file: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        refresh();
    }

    // ------------------------------------------------------------ updates & in-app APK installer

    private void maybeCheckUpdatesSilently() {
        long last = prefs().getLong("lastAutoUpdateCheck", 0L);
        if (System.currentTimeMillis() - last < AUTO_UPDATE_INTERVAL_MS) return;
        prefs().edit().putLong("lastAutoUpdateCheck", System.currentTimeMillis()).apply();
        onCheckForUpdates(false);
    }

    private void onCheckForUpdates(boolean userInitiated) {
        if (userInitiated) {
            showDialogWhenDone = true;
            if (updatePill != null && updateBtnText != null) {
                updateBtnText.setText("Checking...");
                updatePill.setEnabled(false);
            }
        }
        if (checkingUpdates) return;
        checkingUpdates = true;
        Thread t = new Thread(() -> {
            UpdateChecker.UpdateResult res = UpdateChecker.check(BuildConfig.VERSION_NAME);
            runOnUiThread(() -> {
                checkingUpdates = false;
                boolean shouldShow = showDialogWhenDone;
                showDialogWhenDone = false;
                if (isFinishing() || isDestroyed()) return;
                if (updatePill != null) updatePill.setEnabled(true);
                applyUpdateState(res);
                if (shouldShow) {
                    showUpdateDialog(res);
                }
            });
        }, "rlm-update-check");
        t.setDaemon(true);
        t.start();
    }

    private void applyUpdateState(UpdateChecker.UpdateResult res) {
        if (res.error == null) {
            cachedUpdate = res;
        }
        if (res.error == null && res.updateAvailable && res.latestVersion != null) {
            updateDot.setBackground(circle(GOLD));
            updateBtnText.setText("v" + res.latestVersion);
            updateBtnText.setTextColor(GOLD);
            updatePill.setBackground(ripple(round(GOLD_TINT, dp(99), GOLD_BORDER), dp(99), RIPPLE_LIGHT));

            updateBannerTitle.setText("Update available  ·  v" + res.latestVersion);
            String firstChange = res.recentChanges.isEmpty()
                    ? "Tap to download and install"
                    : res.recentChanges.get(0);
            updateBannerSub.setText(firstChange);
            updateBannerAction.setText(res.isDirectApk ? "Install" : "View");
            updateBanner.setVisibility(View.VISIBLE);
        } else if (res.error == null) {
            updateDot.setBackground(circle(GREEN));
            updateBtnText.setText("Up to date");
            updateBtnText.setTextColor(TEXT);
            updatePill.setBackground(ripple(round(SURFACE_ALT, dp(99), BORDER), dp(99), RIPPLE_LIGHT));
            updateBanner.setVisibility(View.GONE);
        } else {
            updateDot.setBackground(circle(MUTED));
            updateBtnText.setText("Updates");
            updateBtnText.setTextColor(TEXT);
            updatePill.setBackground(ripple(round(SURFACE_ALT, dp(99), BORDER), dp(99), RIPPLE_LIGHT));
        }
    }

    private void showUpdateDialog(UpdateChecker.UpdateResult res) {
        if (res.error != null) {
            dialog()
                    .setTitle("Update check failed")
                    .setMessage("Could not check GitHub for updates.\n\n" + res.error)
                    .setPositiveButton("Open GitHub", (d, w) -> openUrl(UpdateChecker.ACTIONS_URL))
                    .setNegativeButton("Close", null)
                    .show();
            return;
        }

        StringBuilder msg = new StringBuilder();
        if (res.updateAvailable) {
            msg.append("Installed: v").append(res.currentVersion)
                    .append("\nLatest: v").append(res.latestVersion);
            if (res.apkName != null) {
                msg.append("\nPackage: ").append(res.apkName);
                String sz = UpdateChecker.formatSizeMb(res.apkSizeBytes);
                if (!sz.isEmpty()) msg.append(" (").append(sz).append(")");
            } else {
                msg.append("\nDownload the runelite-mobile-apk artifact from the latest Actions build.");
            }
        } else {
            msg.append("You are on the latest version (v").append(res.currentVersion).append(").");
        }

        if (res.latestCommitSha != null) {
            msg.append("\n\nLatest commit: ").append(res.latestCommitSha);
            if (res.latestCommitDate != null) msg.append(" (").append(res.latestCommitDate).append(")");
        }
        if (!res.recentChanges.isEmpty()) {
            msg.append("\n\nRecent updates:");
            for (String line : res.recentChanges) {
                msg.append("\n• ").append(line);
            }
        }

        AlertDialog.Builder b = dialog()
                .setTitle(res.updateAvailable ? ("Update available: v" + res.latestVersion) : "Up to date")
                .setMessage(msg.toString());

        if (res.updateAvailable && res.downloadUrl != null && !res.downloadUrl.isEmpty()) {
            if (res.isDirectApk) {
                b.setPositiveButton("Download & Install", (d, w) -> startInAppUpdate(res));
            } else {
                b.setPositiveButton("Open build page", (d, w) -> openUrl(res.downloadUrl));
            }
            b.setNeutralButton("GitHub", (d, w) -> openUrl(UpdateChecker.REPO_URL));
            b.setNegativeButton("Later", null);
        } else {
            b.setPositiveButton("OK", null);
            b.setNeutralButton("Releases", (d, w) -> openUrl(res.pageUrl != null ? res.pageUrl : UpdateChecker.ACTIONS_URL));
        }
        b.show();
    }

    private void startInAppUpdate(UpdateChecker.UpdateResult res) {
        if (activeDownload != null) {
            activeDownload.cancel();
            activeDownload = null;
        }
        dismissDownloadDialog();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(8));

        TextView statusText = text("Connecting to GitHub...", 13, TEXT_SEC);
        box.addView(statusText);

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setMax(100);
        bar.setProgressTintList(ColorStateList.valueOf(GOLD));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
        box.addView(bar, marginTop(dp(12)));

        TextView bytesText = text("", 12, MUTED);
        box.addView(bytesText, marginTop(dp(8)));

        downloadDialog = dialog()
                .setTitle("Downloading v" + res.latestVersion)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> {
                    if (activeDownload != null) {
                        activeDownload.cancel();
                        activeDownload = null;
                    }
                })
                .create();
        downloadDialog.show();

        activeDownload = ApkUpdater.download(this, res.downloadUrl, res.apkSizeBytes, new ApkUpdater.Listener() {
            @Override
            public void onProgress(long downloadedBytes, long totalBytes) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || downloadDialog == null || !downloadDialog.isShowing()) return;
                    if (totalBytes > 0L) {
                        int pct = (int) Math.min(100L, (downloadedBytes * 100L) / totalBytes);
                        bar.setIndeterminate(false);
                        bar.setProgress(pct);
                        statusText.setText("Downloading update (" + pct + "%)");
                        String dlStr = downloadedBytes > 0L ? UpdateChecker.formatSizeMb(downloadedBytes) : "0.0 MB";
                        bytesText.setText(dlStr + " / " + UpdateChecker.formatSizeMb(totalBytes));
                    } else {
                        bar.setIndeterminate(true);
                        statusText.setText("Downloading update...");
                        bytesText.setText(downloadedBytes > 0L ? UpdateChecker.formatSizeMb(downloadedBytes) : "0.0 MB");
                    }
                });
            }

            @Override
            public void onComplete(File apkFile) {
                runOnUiThread(() -> {
                    activeDownload = null;
                    dismissDownloadDialog();
                    if (isFinishing() || isDestroyed()) return;
                    launchApkInstaller();
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    activeDownload = null;
                    dismissDownloadDialog();
                    if (isFinishing() || isDestroyed()) return;
                    dialog()
                            .setTitle("Download failed")
                            .setMessage("Could not download the APK directly.\n\n" + message)
                            .setPositiveButton("Open in browser", (d, w) -> openUrl(res.downloadUrl))
                            .setNegativeButton("Close", null)
                            .show();
                });
            }

            @Override
            public void onCancelled() {
                runOnUiThread(() -> {
                    activeDownload = null;
                    dismissDownloadDialog();
                });
            }
        });
    }

    private void launchApkInstaller() {
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingApkInstall = true;
            dialog()
                    .setTitle("Allow app installs")
                    .setMessage("Android requires a one-time permission so RuneLite Mobile can install "
                            + "updates directly.\n\nEnable \"Allow from this source\" on the next screen, "
                            + "then come back and the install prompt will open automatically.")
                    .setPositiveButton("Open Settings", (d, w) -> {
                        try {
                            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName()));
                            startActivityForResult(settings, REQ_INSTALL_PACKAGES);
                        } catch (ActivityNotFoundException e) {
                            pendingApkInstall = false;
                            Toast.makeText(this, "Could not open install settings.", Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton("Cancel", (d, w) -> pendingApkInstall = false)
                    .show();
            return;
        }
        try {
            startActivity(ApkUpdater.installIntent());
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "No Android package installer available.", Toast.LENGTH_LONG).show();
        }
    }

    private void dismissDownloadDialog() {
        if (downloadDialog != null) {
            try {
                if (downloadDialog.isShowing()) downloadDialog.dismiss();
            } catch (IllegalArgumentException ignored) {
            }
            downloadDialog = null;
        }
    }

    private void openUrl(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "No browser found to open " + url, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------ plugins

    private void showPlugins() {
        try {
            LocalPlugins.installBuiltIn(this);
        } catch (IOException e) {
            Toast.makeText(this, "Could not install built-in plugins: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        List<String> builtIn = LocalPlugins.builtIn(this);
        List<String> names = LocalPlugins.installed(this);
        String[] rows = new String[names.size()];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = names.get(i) + (builtIn.contains(names.get(i)) ? "  (built-in)" : "");
        }
        AlertDialog.Builder b = dialog()
                .setTitle("Local plugins")
                .setPositiveButton("Import .jar", (d, w) -> startActivityForResult(
                        new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType("*/*"), REQ_IMPORT_PLUGIN))
                .setNegativeButton("Close", null);
        if (rows.length == 0) {
            b.setMessage("No local plugins yet.");
        } else {
            b.setItems(rows, (d, i) -> {
                String name = names.get(i);
                if (builtIn.contains(name)) {
                    dialog().setTitle(name)
                            .setMessage("This plugin comes with the app. Turn it off in RuneLite's plugin "
                                    + "list if you don't want it.")
                            .setPositiveButton("OK", (d2, w2) -> showPlugins())
                            .show();
                    return;
                }
                dialog().setTitle("Remove " + name + "?")
                        .setPositiveButton("Remove", (d2, w2) -> {
                            LocalPlugins.remove(this, name);
                            refresh();
                            showPlugins();
                        })
                        .setNegativeButton("Keep", (d2, w2) -> showPlugins())
                        .show();
            });
        }
        b.show();
    }

    // ------------------------------------------------------------ log

    private String readLog() {
        File f = JvmActivity.logFile(this);
        if (!f.isFile()) return "No log yet. Press Play first.";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "Could not read log: " + e;
        }
    }

    private void showLog() {
        TextView t = text(readLog(), 11, TEXT);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        ScrollView s = new ScrollView(this);
        s.addView(t);
        s.post(() -> s.fullScroll(View.FOCUS_DOWN));
        dialog().setTitle("Last run").setView(s)
                .setPositiveButton("Close", null)
                .setNeutralButton("Share", (d, w) -> shareLog())
                .show();
    }

    /** The whole log, as a file attachment (pasted text is too big for most apps). */
    private void shareLog() {
        if (!JvmActivity.logFile(this).isFile()) {
            Toast.makeText(this, "No log yet. Press Play first.", Toast.LENGTH_LONG).show();
            return;
        }
        Uri uri = LogProvider.uri();
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "RuneLite Mobile log")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri("log", uri));
        startActivity(Intent.createChooser(send, "Share log"));
    }

    /** Just the device lines and the Boss Helper's fight record, as text. */
    private void shareBossLog() {
        StringBuilder out = new StringBuilder();
        int header = 0;
        for (String line : readLog().split("\n")) {
            if (header < 6 || line.contains("rlm-boss:") || line.contains("jblors.rlm.plugins")
                    || (line.contains("Exception") && line.contains("rlm"))) {
                out.append(line).append('\n');
                header++;
            }
        }
        if (!out.toString().contains("rlm-boss:")) {
            Toast.makeText(this, "No fight details in the log. Turn on Boss Helper → Debug → "
                    + "Record fight details, fight, then try again.", Toast.LENGTH_LONG).show();
            return;
        }
        String text = out.length() > 90_000 ? out.substring(out.length() - 90_000) : out.toString();
        startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "RuneLite Mobile boss log")
                .putExtra(Intent.EXTRA_TEXT, text), "Share boss log"));
    }

    /** Shares the GE Copilot vs Flipping Copilot price comparison JSONL file from tablet storage. */
    private void shareFcComparisonLog() {
        File f = LogProvider.fcLogFile(this);
        if (!f.isFile() || f.length() == 0L) {
            Toast.makeText(this, "No FC comparisons logged yet. Run Developer Mode with GE Copilot + "
                    + "Flipping Copilot enabled first.", Toast.LENGTH_LONG).show();
            return;
        }
        Uri uri = LogProvider.fcLogUri();
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "GE Copilot FC comparison log")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri("fc_comparison_log", uri));
        startActivity(Intent.createChooser(send, "Share FC price log"));
    }

    // ------------------------------------------------------------ UI primitives

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert);
    }

    private interface Choice {
        void chosen(int index);
    }

    /** Modern recessed pill track with elevated selected segment. */
    private LinearLayout segmented(String[] labels, Choice onChoose) {
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setPadding(dp(4), dp(4), dp(4), dp(4));
        track.setBackground(round(TRACK, dp(12), BORDER_SUBTLE));
        int sp = labels.length >= 4 ? 12 : 13;

        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView c = text(labels[i], sp, TEXT_SEC);
            c.setGravity(Gravity.CENTER);
            c.setSingleLine(true);
            c.setEllipsize(TextUtils.TruncateAt.END);
            c.setPadding(dp(4), dp(8), dp(4), dp(8));
            c.setOnClickListener(v -> onChoose.chosen(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
            if (i > 0) lp.leftMargin = dp(4);
            track.addView(c, lp);
        }
        return track;
    }

    private void select(LinearLayout segmented, int index) {
        for (int i = 0; i < segmented.getChildCount(); i++) {
            TextView c = (TextView) segmented.getChildAt(i);
            boolean on = i == index;
            if (on) {
                c.setBackground(ripple(round(GOLD_TINT, dp(9), GOLD_BORDER), dp(9), RIPPLE_LIGHT));
                c.setTextColor(GOLD);
                c.setTypeface(Typeface.DEFAULT_BOLD);
            } else {
                c.setBackground(ripple(round(Color.TRANSPARENT, dp(9), 0), dp(9), RIPPLE_LIGHT));
                c.setTextColor(TEXT_SEC);
                c.setTypeface(Typeface.DEFAULT);
            }
        }
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(15), dp(16), dp(15));
        c.setBackground(round(SURFACE, dp(16), BORDER));
        return c;
    }

    /** 1dp hairline divider with explicit height so callers never overwrite it with WRAP_CONTENT. */
    private View divider(int topMarginPx) {
        View line = new View(this);
        line.setBackgroundColor(BORDER_SUBTLE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = topMarginPx;
        line.setLayoutParams(lp);
        return line;
    }

    private TextView label(String s) {
        TextView t = text(s, 10, MUTED);
        t.setLetterSpacing(0.14f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView hint(String s) {
        TextView t = text(s, 11, MUTED);
        t.setLineSpacing(dp(2), 1.0f);
        return t;
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private View dot(int sizePx, int color) {
        View v = new View(this);
        v.setBackground(circle(color));
        v.setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
        return v;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private GradientDrawable round(int color, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private GradientDrawable goldGradient(int radius) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{GOLD, GOLD_DEEP});
        d.setCornerRadius(radius);
        return d;
    }

    private Drawable ripple(Drawable content, int radius, int rippleColor) {
        GradientDrawable mask = round(Color.WHITE, radius, 0);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private LinearLayout.LayoutParams marginTop(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = px;
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
