package com.jblors.runelitemobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Signs in to a Jagex Account in the phone's own browser, the way the Jagex Launcher does (and
 * the open-source Bolt launcher, which this follows), then saves its characters with
 * {@link JagexCredentials}.
 *
 * <p>Jagex refuses its sign-in page inside an app's WebView, so the sign-in runs in the real
 * browser instead, which Jagex allows:
 * <ol>
 *   <li>Sign-in page (OAuth2 + PKCE, the launcher's client id). Jagex then hands the result to
 *       {@code jagex:code=...,state=...}, which this activity is registered to receive. If the
 *       browser doesn't hand it over, the user pastes the address they ended up on.</li>
 *   <li>The code is swapped for tokens.</li>
 *   <li>A "consent" page with the id_token ends at {@code http://localhost/#code=...&id_token=...}.
 *       An app can't receive that address, so the user copies it from the address bar and pastes
 *       it here.</li>
 *   <li>The id_token is swapped for a game session id, which lists the account's characters.</li>
 * </ol>
 * Each character is saved with JX_SESSION_ID / JX_CHARACTER_ID / JX_DISPLAY_NAME, the values the
 * launcher hands to RuneLite. Nothing is logged.
 *
 * <p>The browser may take the app out of memory, so the in-progress state is kept in
 * private SharedPreferences (main process only) and cleared when done.
 */
public class JagexLoginActivity extends Activity {
    /** Result extra: ids of the characters that were saved (String[]). */
    static final String EXTRA_SAVED_IDS = "savedIds";

    private static final String ORIGIN = "https://account.jagex.com";
    private static final String LAUNCHER_CLIENT_ID = "com_jagex_auth_desktop_launcher";
    private static final String LAUNCHER_REDIRECT = "https://secure.runescape.com/m=weblogin/launcher-redirect";
    private static final String CONSENT_CLIENT_ID = "1fddee4e-b100-4f4e-b2b0-097f9088f9d2";
    private static final String CONSENT_REDIRECT = "http://localhost";
    private static final String GAME_SESSION_API = "https://auth.jagex.com/game-session/v1";

    /** Steps of the sign-in, kept in prefs across the trip to the browser. */
    private static final int STEP_START = 0, STEP_LOGIN = 1, STEP_CONSENT = 2;
    /** In-progress sign-ins older than this are started over. */
    private static final long MAX_AGE_MS = 15 * 60_000L;

    private static final int BG = 0xFF171717;
    private static final int CARD = 0xFF232323;
    private static final int ORANGE = 0xFFDC8A00;
    private static final int TEXT = 0xFFE6E6E6;
    private static final int MUTED = 0xFF8C8C8C;

    private final SecureRandom random = new SecureRandom();
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView stepTitle, stepText, openButton;
    private EditText pasteBox;
    private View busy;
    private TextView busyText;
    private boolean working, done;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        buildUi();
        if (state == null && getIntent().getData() == null) {
            // Opened from the app (not from the browser): start a fresh sign-in
            prefs().edit().clear().apply();
        }
        handleIncoming(getIntent());
        render();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncoming(intent);
    }

    /** The browser hands the sign-in result back as jagex:code=...,state=... */
    private void handleIncoming(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data != null && !working) submit(data.toString());
    }

    // ------------------------------------------------------------ UI

    private void buildUi() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(16), dp(20), dp(24));

        TextView title = text("Add Jagex account", 22, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);
        col.addView(text("Signing in happens in your browser, on Jagex's own site. The app keeps "
                + "only the game session for your characters, never your password.", 13, MUTED), top(6));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(16));
        card.setBackground(round(CARD, 16, 0));
        stepTitle = text("", 13, ORANGE);
        stepTitle.setTypeface(Typeface.DEFAULT_BOLD);
        stepTitle.setLetterSpacing(0.08f);
        card.addView(stepTitle);
        stepText = text("", 15, TEXT);
        card.addView(stepText, top(8));

        openButton = button("", true);
        openButton.setOnClickListener(v -> openStep());
        card.addView(openButton, top(16, dp(52)));

        card.addView(text("PASTE THE ADDRESS HERE", 11, MUTED), top(18));
        pasteBox = new EditText(this);
        pasteBox.setTextColor(TEXT);
        pasteBox.setHintTextColor(MUTED);
        pasteBox.setTextSize(13);
        pasteBox.setHint("http://localhost/#code=…");
        pasteBox.setMinLines(2);
        pasteBox.setBackground(round(0xFF2B2B2B, 10, 0));
        pasteBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.addView(pasteBox, top(6));

        LinearLayout row = new LinearLayout(this);
        TextView paste = button("Paste", false);
        paste.setOnClickListener(v -> pasteFromClipboard());
        TextView next = button("Continue", false);
        next.setOnClickListener(v -> submit(pasteBox.getText().toString()));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        row.addView(paste, lp);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lp2.leftMargin = dp(8);
        row.addView(next, lp2);
        card.addView(row, top(10));
        col.addView(card, top(18));

        TextView startOver = text("Start over", 14, MUTED);
        startOver.setPadding(0, dp(16), 0, dp(4));
        startOver.setOnClickListener(v -> {
            prefs().edit().clear().apply();
            pasteBox.setText("");
            render();
        });
        col.addView(startOver);

        LinearLayout busyRow = new LinearLayout(this);
        busyRow.setGravity(Gravity.CENTER_VERTICAL);
        busyRow.addView(new ProgressBar(this), new LinearLayout.LayoutParams(dp(32), dp(32)));
        busyText = text("", 14, TEXT);
        busyText.setPadding(dp(12), 0, 0, 0);
        busyRow.addView(busyText);
        busyRow.setVisibility(View.GONE);
        busy = busyRow;
        col.addView(busyRow, top(12));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        scroll.addView(col);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return WindowInsets.CONSUMED;
            }
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(scroll);
    }

    private void render() {
        int step = step();
        if (step == STEP_CONSENT) {
            stepTitle.setText("STEP 2 OF 2");
            stepText.setText("Open the confirmation page. It ends on a page that can't load, with an "
                    + "address starting http://localhost/#code= — that's expected.\n\n"
                    + "Tap the address bar, copy the whole address, come back here and tap Paste, "
                    + "then Continue.");
            openButton.setText("Open confirmation page");
            pasteBox.setHint("http://localhost/#code=…");
        } else {
            stepTitle.setText("STEP 1 OF 2");
            stepText.setText("Sign in to the Jagex account you want to add. When you're done, the "
                    + "browser should bring you back here (allow it to open RuneLite Mobile if asked).\n\n"
                    + "If it doesn't, copy the address of the page you end up on and paste it below.");
            openButton.setText(step == STEP_LOGIN ? "Open sign-in again" : "Sign in with Jagex");
            pasteBox.setHint("Address of the page after signing in");
        }
    }

    // ------------------------------------------------------------ steps

    private void openStep() {
        if (working) return;
        if (step() == STEP_CONSENT) {
            openBrowser(consentUrl());
            return;
        }
        String verifier = randomToken(48);
        String state = randomToken(16);
        prefs().edit()
                .putInt("step", STEP_LOGIN)
                .putString("verifier", verifier)
                .putString("loginState", state)
                .putLong("started", System.currentTimeMillis())
                .apply();
        Map<String, String> q = new LinkedHashMap<>();
        q.put("auth_method", "");
        q.put("login_type", "");
        q.put("flow", "launcher");
        q.put("response_type", "code");
        q.put("client_id", LAUNCHER_CLIENT_ID);
        q.put("redirect_uri", LAUNCHER_REDIRECT);
        q.put("code_challenge", base64Url(sha256(verifier.getBytes(StandardCharsets.US_ASCII))));
        q.put("code_challenge_method", "S256");
        q.put("prompt", "login");
        q.put("scope", "openid offline gamesso.token.create user.profile.read");
        q.put("state", state);
        render();
        openBrowser(ORIGIN + "/oauth2/auth?" + form(q));
    }

    private String consentUrl() {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("id_token_hint", prefs().getString("idToken", ""));
        q.put("nonce", prefs().getString("nonce", ""));
        q.put("prompt", "consent");
        q.put("redirect_uri", CONSENT_REDIRECT);
        q.put("response_type", "id_token code");
        q.put("state", prefs().getString("consentState", ""));
        q.put("client_id", CONSENT_CLIENT_ID);
        q.put("scope", "openid offline");
        return ORIGIN + "/oauth2/auth?" + form(q);
    }

    /** A result from the browser or a pasted address: route it to the step it belongs to. */
    private void submit(String text) {
        if (working || done) return;
        Map<String, String> p = params(text == null ? "" : text.trim());
        int step = step();
        if (p.containsKey("id_token")) {
            if (step != STEP_CONSENT) {
                fail("That's the address for step 2, but step 1 isn't finished. Tap Start over.", false);
                return;
            }
            onConsent(p.get("id_token"), p.get("state"));
        } else if (p.containsKey("code")) {
            if (step != STEP_LOGIN) {
                fail(step == STEP_CONSENT
                        ? "That looks like the step 1 address. For step 2, copy the address that starts "
                        + "with http://localhost/#code= and contains id_token."
                        : "Tap \"Sign in with Jagex\" first.", false);
                return;
            }
            onLoginCode(p.get("code"), p.get("state"));
        } else if (p.containsKey("error")) {
            String d = p.get("error_description");
            fail("Jagex said: " + (d != null ? d : p.get("error")), false);
        } else {
            fail("That address doesn't contain a sign-in result. Copy the whole address from the "
                    + "browser's address bar and try again.", false);
        }
    }

    // step 1 → tokens
    private void onLoginCode(String code, String state) {
        if (!state(state, "loginState")) {
            fail("That sign-in doesn't match this one (it may be from an older attempt). Tap Start over.", false);
            return;
        }
        String verifier = prefs().getString("verifier", "");
        showBusy("Signing in…");
        new Thread(() -> {
            try {
                Map<String, String> body = new LinkedHashMap<>();
                body.put("grant_type", "authorization_code");
                body.put("client_id", LAUNCHER_CLIENT_ID);
                body.put("code", code);
                body.put("code_verifier", verifier);
                body.put("redirect_uri", LAUNCHER_REDIRECT);
                JSONObject tokens = new JSONObject(post(ORIGIN + "/oauth2/token",
                        "application/x-www-form-urlencoded", form(body)));
                String idToken = tokens.getString("id_token");
                main.post(() -> {
                    hideBusy();
                    prefs().edit()
                            .putInt("step", STEP_CONSENT)
                            .putString("idToken", idToken)
                            .putString("nonce", randomToken(24))
                            .putString("consentState", randomToken(16))
                            .remove("verifier")
                            .apply();
                    pasteBox.setText("");
                    render();
                    openBrowser(consentUrl());
                });
            } catch (Exception e) {
                main.post(() -> fail("Signing in failed while getting tokens (" + e.getMessage()
                        + "). Tap Start over and try again.", false));
            }
        }, "jagex-login").start();
    }

    // step 2 → session → characters
    private void onConsent(String idToken, String state) {
        if (!state(state, "consentState")) {
            fail("That address doesn't match this sign-in (it may be from an older attempt). "
                    + "Tap \"Open confirmation page\" and copy the new address.", false);
            return;
        }
        if (!prefs().getString("nonce", "").equals(jwtClaim(idToken, "nonce"))) {
            fail("The sign-in response didn't match this request. Tap Start over.", false);
            return;
        }
        showBusy("Getting your characters…");
        new Thread(() -> {
            try {
                JSONObject session = new JSONObject(post(GAME_SESSION_API + "/sessions", "application/json",
                        new JSONObject().put("idToken", idToken).toString()));
                String sessionId = session.getString("sessionId");
                JSONArray chars = new JSONArray(get(GAME_SESSION_API + "/accounts", sessionId));
                ArrayList<String> saved = new ArrayList<>();
                for (int i = 0; i < chars.length(); i++) {
                    JSONObject c = chars.getJSONObject(i);
                    String charId = c.optString("accountId", "");
                    if (charId.isEmpty()) continue;
                    String name = c.isNull("displayName") ? "" : c.optString("displayName", "");
                    saved.add(JagexCredentials.addFromLogin(this, sessionId, charId, name));
                }
                main.post(() -> {
                    hideBusy();
                    if (saved.isEmpty()) {
                        fail("Signed in, but this Jagex account has no OSRS characters yet. Create one "
                                + "in the Jagex Launcher first.", true);
                        return;
                    }
                    done = true;
                    prefs().edit().clear().apply();
                    // Back to the main screen, which shows what was added. (Not setResult: this
                    // activity may have been reopened by the browser, outside the result chain.)
                    startActivity(new Intent(this, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra(EXTRA_SAVED_IDS, saved.toArray(new String[0])));
                    finish();
                });
            } catch (Exception e) {
                main.post(() -> fail("Signed in, but getting your characters failed (" + e.getMessage()
                        + "). Tap Start over and try again.", false));
            }
        }, "jagex-session").start();
    }

    // ------------------------------------------------------------ helpers

    private SharedPreferences prefs() {
        return getSharedPreferences("jagexLogin", MODE_PRIVATE);
    }

    private int step() {
        SharedPreferences p = prefs();
        if (System.currentTimeMillis() - p.getLong("started", 0) > MAX_AGE_MS) return STEP_START;
        return p.getInt("step", STEP_START);
    }

    private boolean state(String got, String key) {
        String want = prefs().getString(key, null);
        return want != null && want.equals(got);
    }

    private void openBrowser(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException e) {
            fail("No web browser found on this phone.", false);
        }
    }

    private void pasteFromClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = cm == null ? null : cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            fail("The clipboard is empty. Copy the address in the browser first.", false);
            return;
        }
        CharSequence t = clip.getItemAt(0).coerceToText(this);
        pasteBox.setText(t);
    }

    private void fail(String message, boolean close) {
        if (isFinishing()) return;
        hideBusy();
        new AlertDialog.Builder(this)
                .setTitle(close ? "Couldn't add account" : "Not quite")
                .setMessage(message)
                .setPositiveButton("OK", (d, w) -> {
                    if (close) {
                        prefs().edit().clear().apply();
                        finish();
                    }
                })
                .show();
        render();
    }

    private void showBusy(String text) {
        working = true;
        busyText.setText(text);
        busy.setVisibility(View.VISIBLE);
    }

    private void hideBusy() {
        working = false;
        busy.setVisibility(View.GONE);
    }

    /**
     * key=value pairs from anywhere in a URL: query, #fragment, or jagex:a=b,c=d. Also works on a
     * bare "code=...&state=..." string.
     */
    static Map<String, String> params(String url) {
        Map<String, String> out = new LinkedHashMap<>();
        String s = url.startsWith("jagex:") ? url.substring("jagex:".length()) : url;
        int start = -1;
        for (char c : new char[]{'?', '#'}) {
            int i = s.indexOf(c);
            if (i >= 0 && (start < 0 || i < start)) start = i;
        }
        if (start >= 0) s = s.substring(start + 1);
        for (String part : s.split("[&,#?\\s]+")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            out.put(Uri.decode(part.substring(0, eq)), Uri.decode(part.substring(eq + 1)));
        }
        return out;
    }

    private static String post(String url, String contentType, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", contentType);
            c.setRequestProperty("Accept", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            return read(c);
        } finally {
            c.disconnect();
        }
    }

    private static String get(String url, String bearer) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Authorization", "Bearer " + bearer);
            return read(c);
        } finally {
            c.disconnect();
        }
    }

    private static String read(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (in != null) {
            try (InputStream s = in) {
                byte[] b = new byte[8192];
                int n;
                while ((n = s.read(b)) > 0) buf.write(b, 0, n);
            }
        }
        if (code >= 400) throw new IOException("HTTP " + code);
        return buf.toString("UTF-8");
    }

    private static String form(Map<String, String> q) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : q.entrySet()) {
                if (sb.length() > 0) sb.append('&');
                sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                        .append(URLEncoder.encode(e.getValue(), "UTF-8").replace("+", "%20"));
            }
        } catch (IOException ignored) {
            // UTF-8 is always supported
        }
        return sb.toString();
    }

    private static String jwtClaim(String jwt, String claim) {
        try {
            String[] parts = jwt.split("\\.");
            if (parts.length != 3) return null;
            byte[] json = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            return new JSONObject(new String(json, StandardCharsets.UTF_8)).optString(claim, null);
        } catch (Exception e) {
            return null;
        }
    }

    private String randomToken(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        return base64Url(b);
    }

    private static String base64Url(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private TextView button(String label, boolean primary) {
        TextView b = text(label, primary ? 17 : 15, primary ? 0xFF111111 : TEXT);
        b.setGravity(Gravity.CENTER);
        if (primary) b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(round(primary ? ORANGE : 0xFF2B2B2B, 12, 0));
        return b;
    }

    private GradientDrawable round(int color, int radiusDp, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private LinearLayout.LayoutParams top(int marginDp) {
        return top(marginDp, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams top(int marginDp, int height) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height);
        lp.topMargin = dp(marginDp);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
