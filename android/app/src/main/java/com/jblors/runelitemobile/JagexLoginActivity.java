package com.jblors.runelitemobile;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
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
 * Signs in to a Jagex Account on the phone, the way the Jagex Launcher does (and the open-source
 * Bolt launcher, which this follows), and saves its characters with {@link JagexCredentials}.
 *
 * <ol>
 *   <li>Jagex's sign-in page (OAuth2 + PKCE, the launcher's client id) in a WebView.</li>
 *   <li>Its redirect to the launcher-redirect URL carries a code; swap it for tokens.</li>
 *   <li>A second, "consent" request with the id_token redirects to http://localhost/#code=...&id_token=...</li>
 *   <li>That id_token is swapped for a game session id, which lists the account's characters.</li>
 * </ol>
 * Each character is saved with JX_SESSION_ID / JX_CHARACTER_ID / JX_DISPLAY_NAME, the same values
 * the launcher hands to RuneLite. Nothing is logged.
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

    private static final int BG = 0xFF171717;
    private static final int TEXT = 0xFFE6E6E6;
    private static final int MUTED = 0xFF8C8C8C;

    private final SecureRandom random = new SecureRandom();
    private final Handler main = new Handler(Looper.getMainLooper());

    private WebView web;
    private View busy;
    private TextView busyText;

    private String verifier, loginState, consentState, nonce;
    /** Each step runs once, even if the WebView reports the same redirect twice. */
    private boolean gotLoginCode, gotConsent, finished;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(BG);

        TextView title = new TextView(this);
        title.setText("Add Jagex account");
        title.setTextSize(18);
        title.setTextColor(TEXT);
        title.setPadding(dp(16), dp(14), dp(16), dp(2));
        col.addView(title);
        TextView hint = new TextView(this);
        hint.setText("Sign in on Jagex's own page. The app keeps only the game session for your "
                + "characters, never your password.");
        hint.setTextSize(12);
        hint.setTextColor(MUTED);
        hint.setPadding(dp(16), 0, dp(16), dp(10));
        col.addView(hint);

        FrameLayout frame = new FrameLayout(this);
        web = new WebView(this);
        frame.addView(web, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(0xEE171717);
        overlay.addView(new ProgressBar(this));
        busyText = new TextView(this);
        busyText.setTextColor(TEXT);
        busyText.setTextSize(15);
        busyText.setPadding(0, dp(12), 0, 0);
        overlay.addView(busyText);
        overlay.setVisibility(View.GONE);
        busy = overlay;
        frame.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        col.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1f));
        col.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return WindowInsets.CONSUMED;
            }
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(col);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return intercept(request.getUrl().toString());
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                // Some redirects skip shouldOverrideUrlLoading; catch them here too
                if (intercept(url)) view.stopLoading();
            }
        });

        // Start signed out, so "Add account" always asks which account
        cookies.removeAllCookies(done -> startLogin());
    }

    private void startLogin() {
        verifier = randomToken(48);
        loginState = randomToken(16);
        String challenge = base64Url(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        Map<String, String> q = new LinkedHashMap<>();
        q.put("auth_method", "");
        q.put("login_type", "");
        q.put("flow", "launcher");
        q.put("response_type", "code");
        q.put("client_id", LAUNCHER_CLIENT_ID);
        q.put("redirect_uri", LAUNCHER_REDIRECT);
        q.put("code_challenge", challenge);
        q.put("code_challenge_method", "S256");
        q.put("prompt", "login");
        q.put("scope", "openid offline gamesso.token.create user.profile.read");
        q.put("state", loginState);
        web.loadUrl(ORIGIN + "/oauth2/auth?" + form(q));
    }

    /** Returns true if this URL is one of our redirects (and handles it). */
    private boolean intercept(String url) {
        if (url == null) return false;
        if (url.startsWith(LAUNCHER_REDIRECT)) {
            Uri u = Uri.parse(url);
            onLoginCode(u.getQueryParameter("code"), u.getQueryParameter("state"));
            return true;
        }
        if (url.startsWith("jagex:")) {
            // The launcher-redirect page normally hands off to jagex:code=...,state=...
            Map<String, String> p = params(url.substring("jagex:".length()), "[,&]");
            onLoginCode(p.get("code"), p.get("state"));
            return true;
        }
        if (url.startsWith(CONSENT_REDIRECT)) {
            String fragment = url.contains("#") ? url.substring(url.indexOf('#') + 1) : "";
            String query = url.contains("?") ? url.substring(url.indexOf('?') + 1).split("#")[0] : "";
            Map<String, String> p = params(fragment.isEmpty() ? query : fragment, "&");
            onConsent(p.get("id_token"), p.get("state"), p.get("error_description"));
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------ step 1: code → tokens

    private void onLoginCode(String code, String state) {
        if (gotLoginCode) return;
        gotLoginCode = true;
        if (code == null || !loginState.equals(state)) {
            fail("Jagex didn't return a valid sign-in code. Please try again.");
            return;
        }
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
                        "application/x-www-form-urlencoded", form(body), null));
                String idToken = tokens.getString("id_token");
                main.post(() -> startConsent(idToken));
            } catch (Exception e) {
                main.post(() -> fail("Sign-in failed while getting tokens: " + e.getMessage()));
            }
        }, "jagex-login").start();
    }

    // ------------------------------------------------------------ step 2: consent → id_token

    private void startConsent(String idToken) {
        nonce = randomToken(24);
        consentState = randomToken(16);
        Map<String, String> q = new LinkedHashMap<>();
        q.put("id_token_hint", idToken);
        q.put("nonce", nonce);
        q.put("prompt", "consent");
        q.put("redirect_uri", CONSENT_REDIRECT);
        q.put("response_type", "id_token code");
        q.put("state", consentState);
        q.put("client_id", CONSENT_CLIENT_ID);
        q.put("scope", "openid offline");
        hideBusy(); // the consent page may need a tap
        web.loadUrl(ORIGIN + "/oauth2/auth?" + form(q));
    }

    private void onConsent(String idToken, String state, String error) {
        if (gotConsent) return;
        gotConsent = true;
        if (idToken == null || !consentState.equals(state)) {
            fail(error != null ? "Jagex said: " + error : "Jagex didn't confirm the sign-in. Please try again.");
            return;
        }
        if (!nonce.equals(jwtClaim(idToken, "nonce"))) {
            fail("The sign-in response didn't match this request. Please try again.");
            return;
        }
        showBusy("Getting your characters…");
        new Thread(() -> {
            try {
                // ------------------------------------------------ step 3: game session + characters
                JSONObject session = new JSONObject(post(GAME_SESSION_API + "/sessions", "application/json",
                        new JSONObject().put("idToken", idToken).toString(), null));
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
                    if (saved.isEmpty()) {
                        fail("Signed in, but this Jagex account has no OSRS characters yet. Create one "
                                + "in the Jagex Launcher first.");
                        return;
                    }
                    finished = true;
                    setResult(RESULT_OK, new Intent().putExtra(EXTRA_SAVED_IDS, saved.toArray(new String[0])));
                    finish();
                });
            } catch (Exception e) {
                main.post(() -> fail("Signed in, but getting your characters failed: " + e.getMessage()));
            }
        }, "jagex-session").start();
    }

    // ------------------------------------------------------------ helpers

    private void fail(String message) {
        if (finished || isFinishing()) return;
        finished = true;
        hideBusy();
        new AlertDialog.Builder(this)
                .setTitle("Couldn't add account")
                .setMessage(message)
                .setPositiveButton("OK", (d, w) -> finish())
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void showBusy(String text) {
        busyText.setText(text);
        busy.setVisibility(View.VISIBLE);
    }

    private void hideBusy() {
        busy.setVisibility(View.GONE);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack() && busy.getVisibility() != View.VISIBLE) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.stopLoading();
            web.destroy();
        }
        // Don't leave the Jagex sign-in cookies behind
        CookieManager.getInstance().removeAllCookies(null);
        super.onDestroy();
    }

    private static String post(String url, String contentType, String body, String bearer) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", contentType);
            c.setRequestProperty("Accept", "application/json");
            if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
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

    private static Map<String, String> params(String s, String separator) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String part : s.split(separator)) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            out.put(Uri.decode(part.substring(0, eq)), Uri.decode(part.substring(eq + 1)));
        }
        return out;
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

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
