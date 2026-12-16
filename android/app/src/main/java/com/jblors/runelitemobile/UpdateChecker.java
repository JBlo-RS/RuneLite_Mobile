package com.jblors.runelitemobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks https://github.com/JBlo-RS/RuneLite_Mobile (branch: jagex-accounts) for newer builds.
 *
 * Pure Java (zero external or Android-only dependencies) so it works on Android 8+ and
 * can be unit-tested directly on a standard JDK.
 *
 * How JBlo-RS/RuneLite_Mobile builds APKs:
 * 1. Primary: reads versionName from android/app/build.gradle.kts on jagex-accounts and locates
 *    the latest successful GitHub Actions run of build-apk.yml (artifact: runelite-mobile-apk).
 * 2. Also checks GitHub Releases (/releases/latest) and /apk in case a direct APK is published.
 * 3. Fetches the 5 newest commits on jagex-accounts for the changelog.
 */
public final class UpdateChecker {
    public static final String REPO_OWNER = "JBlo-RS";
    public static final String REPO_NAME = "RuneLite_Mobile";
    public static final String BRANCH = "jagex-accounts";
    public static final String REPO_URL = "https://github.com/" + REPO_OWNER + "/" + REPO_NAME + "/tree/" + BRANCH;
    public static final String ACTIONS_URL = "https://github.com/" + REPO_OWNER + "/" + REPO_NAME + "/actions/workflows/build-apk.yml";
    public static final String RELEASES_LATEST_WEB_URL = "https://github.com/" + REPO_OWNER + "/" + REPO_NAME + "/releases/latest";
    private static final String RELEASE_DOWNLOAD_PREFIX = "https://github.com/" + REPO_OWNER + "/" + REPO_NAME + "/releases/download/";
    private static final String RELEASE_TAG_PREFIX = "https://github.com/" + REPO_OWNER + "/" + REPO_NAME + "/releases/tag/";

    private static final String API_BASE = "https://api.github.com/repos/" + REPO_OWNER + "/" + REPO_NAME;
    private static final String RAW_GRADLE_URL =
            "https://raw.githubusercontent.com/" + REPO_OWNER + "/" + REPO_NAME + "/" + BRANCH + "/android/app/build.gradle.kts";
    private static final String USER_AGENT = "RuneLite-Mobile-Launcher";
    private static final int TIMEOUT_MS = 12_000;

    private static final Pattern GRADLE_VERSION_PATTERN =
            Pattern.compile("versionName\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern APK_VERSION_PATTERN =
            Pattern.compile("runelite-mobile-([0-9]+(?:\\.[0-9]+)*)(?:-[^./]+)?\\.apk$", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMMIT_VERSION_PATTERN =
            Pattern.compile("\\bv?([0-9]+\\.[0-9]+(?:\\.[0-9]+)*)\\b");

    private UpdateChecker() {
    }

    public static final class UpdateResult {
        public final String currentVersion;
        public final String latestVersion;
        public final boolean updateAvailable;
        public final String apkName;
        public final long apkSizeBytes;
        public final String downloadUrl;
        public final boolean isDirectApk;
        public final String pageUrl;
        public final String latestCommitSha;
        public final String latestCommitDate;
        public final List<String> recentChanges;
        public final String error;

        public UpdateResult(
                String currentVersion,
                String latestVersion,
                boolean updateAvailable,
                String apkName,
                long apkSizeBytes,
                String downloadUrl,
                boolean isDirectApk,
                String pageUrl,
                String latestCommitSha,
                String latestCommitDate,
                List<String> recentChanges,
                String error
        ) {
            this.currentVersion = currentVersion;
            this.latestVersion = latestVersion;
            this.updateAvailable = updateAvailable;
            this.apkName = apkName;
            this.apkSizeBytes = apkSizeBytes;
            this.downloadUrl = downloadUrl;
            this.isDirectApk = isDirectApk;
            this.pageUrl = pageUrl;
            this.latestCommitSha = latestCommitSha;
            this.latestCommitDate = latestCommitDate;
            this.recentChanges = recentChanges;
            this.error = error;
        }
    }

    /** Blocking network check: call from a background thread, never the UI thread. */
    public static UpdateResult check(String currentVersion) {
        String curVer = currentVersion != null ? currentVersion.trim() : "0.0.0";
        String bestVersion = null;
        String bestApkName = null;
        long bestApkSize = 0L;
        String bestDownloadUrl = null;
        boolean bestIsDirectApk = false;
        String bestPageUrl = ACTIONS_URL;
        String latestSha = null;
        String latestDate = null;
        List<String> changes = new ArrayList<>();
        String firstError = null;

        // 1. Primary (0 API quota): read versionName from build.gradle.kts on jagex-accounts
        try {
            String gradleText = httpGet(RAW_GRADLE_URL);
            String ver = extractGradleVersion(gradleText);
            if (ver != null) {
                bestVersion = ver;
                bestDownloadUrl = ACTIONS_URL;
                bestIsDirectApk = false;
            }
        } catch (IOException e) {
            firstError = e.getMessage();
        }

        // 2. Zero-API-quota direct Release APK probe:
        //    build-apk.yml publishes runelite-mobile-v<ver>.apk under tag v<ver> on github.com
        //    (never hits api.github.com's 60 req/hr unauthenticated rate limit).
        if (bestVersion != null) {
            String tag = "v" + bestVersion;
            String apkName = "runelite-mobile-" + tag + ".apk";
            String directUrl = RELEASE_DOWNLOAD_PREFIX + tag + "/" + apkName;
            long len = probeDirectApkSize(directUrl);
            if (len > 1024L) {
                bestApkName = apkName;
                bestApkSize = len;
                bestDownloadUrl = directUrl;
                bestIsDirectApk = true;
                bestPageUrl = RELEASE_TAG_PREFIX + tag;
            }
        }

        // 3. Zero-API-quota fallback: follow github.com/releases/latest redirect to find latest published tag
        if (!bestIsDirectApk) {
            String latestTag = resolveLatestReleaseTagWeb();
            String latestTagVer = normalizeVersion(latestTag);
            if (latestTagVer != null && (bestVersion == null || compareVersions(latestTagVer, bestVersion) >= 0)) {
                String tag = "v" + latestTagVer;
                String apkName = "runelite-mobile-" + tag + ".apk";
                String directUrl = RELEASE_DOWNLOAD_PREFIX + tag + "/" + apkName;
                long len = probeDirectApkSize(directUrl);
                if (len > 1024L) {
                    bestVersion = latestTagVer;
                    bestApkName = apkName;
                    bestApkSize = len;
                    bestDownloadUrl = directUrl;
                    bestIsDirectApk = true;
                    bestPageUrl = RELEASE_TAG_PREFIX + tag;
                }
            }
        }

        // 4. Only fall back to GitHub API endpoints when direct Release APK was not found
        if (!bestIsDirectApk) {
            try {
                String relJson = httpGet(API_BASE + "/releases/latest");
                Object parsed = JsonMini.parse(relJson);
                if (parsed instanceof Map<?, ?>) {
                    Map<?, ?> rel = (Map<?, ?>) parsed;
                    String tag = normalizeVersion(asString(rel.get("tag_name")));
                    if (tag != null && (bestVersion == null || compareVersions(tag, bestVersion) >= 0)) {
                        String html = asString(rel.get("html_url"));
                        Object assetsObj = rel.get("assets");
                        if (assetsObj instanceof List<?>) {
                            for (Object a : (List<?>) assetsObj) {
                                if (!(a instanceof Map<?, ?>)) continue;
                                Map<?, ?> asset = (Map<?, ?>) a;
                                String aName = asString(asset.get("name"));
                                if (aName != null && aName.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                                    bestVersion = tag;
                                    bestApkName = aName;
                                    bestApkSize = asLong(asset.get("size"), 0L);
                                    bestDownloadUrl = asString(asset.get("browser_download_url"));
                                    bestIsDirectApk = true;
                                    if (html != null && !html.isEmpty()) bestPageUrl = html;
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        if (!bestIsDirectApk) {
            try {
                String runsJson = httpGet(API_BASE + "/actions/workflows/build-apk.yml/runs?branch=" + BRANCH + "&status=success&per_page=1");
                Object parsed = JsonMini.parse(runsJson);
                if (parsed instanceof Map<?, ?>) {
                    Object runsObj = ((Map<?, ?>) parsed).get("workflow_runs");
                    if (runsObj instanceof List<?> && !((List<?>) runsObj).isEmpty()) {
                        Object first = ((List<?>) runsObj).get(0);
                        if (first instanceof Map<?, ?>) {
                            String runUrl = asString(((Map<?, ?>) first).get("html_url"));
                            if (runUrl != null && !runUrl.isEmpty()) {
                                bestDownloadUrl = runUrl;
                                bestPageUrl = runUrl;
                                bestIsDirectApk = false;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                if (firstError == null) firstError = e.getMessage();
            }
        }

        // 5. Optional best-effort changelog (1 API call; ignored cleanly if rate-limited)
        try {
            String commitsJson = httpGet(API_BASE + "/commits?sha=" + BRANCH + "&per_page=5");
            Object parsed = JsonMini.parse(commitsJson);
            if (parsed instanceof List<?>) {
                for (Object item : (List<?>) parsed) {
                    if (!(item instanceof Map<?, ?>)) continue;
                    Map<?, ?> entry = (Map<?, ?>) item;
                    String sha = asString(entry.get("sha"));
                    Object commitObj = entry.get("commit");
                    String msg = null;
                    String date = null;
                    if (commitObj instanceof Map<?, ?>) {
                        Map<?, ?> c = (Map<?, ?>) commitObj;
                        msg = asString(c.get("message"));
                        Object committerObj = c.get("committer");
                        if (committerObj instanceof Map<?, ?>) {
                            date = asString(((Map<?, ?>) committerObj).get("date"));
                        }
                    }
                    String firstLine = msg != null ? msg.split("\\r?\\n")[0].trim() : "";
                    if (latestSha == null && sha != null && sha.length() >= 7) {
                        latestSha = sha.substring(0, 7);
                        if (date != null && date.length() >= 10) latestDate = date.substring(0, 10);
                        if (bestVersion == null) {
                            Matcher m = COMMIT_VERSION_PATTERN.matcher(firstLine);
                            if (m.find()) bestVersion = m.group(1);
                        }
                    }
                    if (!firstLine.isEmpty()) {
                        changes.add(firstLine);
                    }
                }
            }
        } catch (IOException ignored) {
            // Optional changelog only; never fail a working direct-APK update check on API rate limit
        }

        if (bestVersion == null && latestSha == null) {
            String err = firstError != null ? firstError : "Could not reach GitHub";
            return new UpdateResult(curVer, null, false, null, 0L, null, false, ACTIONS_URL, null, null, changes, err);
        }

        boolean available = bestVersion != null && compareVersions(bestVersion, curVer) > 0;
        return new UpdateResult(
                curVer,
                bestVersion != null ? bestVersion : curVer,
                available,
                bestApkName,
                bestApkSize,
                bestDownloadUrl != null ? bestDownloadUrl : ACTIONS_URL,
                bestIsDirectApk,
                bestPageUrl,
                latestSha,
                latestDate,
                changes,
                null
        );
    }

    public static String extractGradleVersion(String gradleText) {
        if (gradleText == null) return null;
        Matcher m = GRADLE_VERSION_PATTERN.matcher(gradleText);
        return m.find() ? normalizeVersion(m.group(1)) : null;
    }

    public static String extractApkVersion(String filename) {
        if (filename == null) return null;
        Matcher m = APK_VERSION_PATTERN.matcher(filename.trim());
        return m.find() ? m.group(1) : null;
    }

    public static String normalizeVersion(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int dash = s.indexOf('-');
        if (dash > 0) s = s.substring(0, dash);
        return s.isEmpty() ? null : s;
    }

    /** Numeric semantic version comparison: >0 if a > b, 0 if equal, <0 if a < b. */
    public static int compareVersions(String a, String b) {
        String na = normalizeVersion(a);
        String nb = normalizeVersion(b);
        if (na == null && nb == null) return 0;
        if (na == null) return -1;
        if (nb == null) return 1;
        String[] pa = na.split("\\.");
        String[] pb = nb.split("\\.");
        int max = Math.max(pa.length, pb.length);
        for (int i = 0; i < max; i++) {
            int va = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int vb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') break;
            val = val * 10 + (c - '0');
        }
        return val;
    }

    public static String formatSizeMb(long bytes) {
        if (bytes <= 0L) return "";
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /**
     * Checks whether a direct GitHub Release APK exists via HTTP HEAD (following cross-host redirects
     * to release-assets.githubusercontent.com). Uses zero GitHub REST API quota.
     * Returns file size in bytes, or -1 if not found.
     */
    private static long probeDirectApkSize(String urlStr) {
        try {
            URL current = new URL(urlStr);
            for (int hop = 0; hop < 8; hop++) {
                HttpURLConnection conn = (HttpURLConnection) current.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("HEAD");
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                try {
                    int code = conn.getResponseCode();
                    if (code == HttpURLConnection.HTTP_MOVED_PERM
                            || code == HttpURLConnection.HTTP_MOVED_TEMP
                            || code == HttpURLConnection.HTTP_SEE_OTHER
                            || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.isEmpty()) return -1L;
                        current = new URL(current, loc);
                        continue;
                    }
                    if (code >= 200 && code < 300) {
                        long len = conn.getContentLengthLong();
                        return len > 0L ? len : 2048L;
                    }
                    return -1L;
                } finally {
                    conn.disconnect();
                }
            }
        } catch (IOException ignored) {
        }
        return -1L;
    }

    /** Follows github.com/.../releases/latest redirect (zero API quota) to read the latest tag name. */
    private static String resolveLatestReleaseTagWeb() {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(RELEASES_LATEST_WEB_URL).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            try {
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc != null) {
                        int idx = loc.lastIndexOf("/tag/");
                        if (idx >= 0) return loc.substring(idx + 5);
                    }
                }
            } finally {
                conn.disconnect();
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static String httpGet(String urlStr) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        if (urlStr.contains("api.github.com")) {
            conn.setRequestProperty("Accept", "application/vnd.github+json");
        }
        try {
            int code = conn.getResponseCode();
            if (code == 403) {
                throw new IOException("GitHub API rate limit reached (HTTP 403). Try again shortly.");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("GitHub HTTP " + code);
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    baos.write(buf, 0, n);
                }
                return baos.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String asString(Object o) {
        return o instanceof String ? (String) o : null;
    }

    private static long asLong(Object o, long def) {
        return o instanceof Number ? ((Number) o).longValue() : def;
    }

    /** Minimal RFC-8259 JSON parser (strings, numbers, booleans, null, arrays, objects). */
    static final class JsonMini {
        private final String s;
        private int pos;

        private JsonMini(String s) {
            this.s = s;
        }

        static Object parse(String json) {
            if (json == null) return null;
            JsonMini p = new JsonMini(json);
            return p.readValue();
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        private Object readValue() {
            skipWs();
            if (pos >= s.length()) return null;
            char c = s.charAt(pos);
            if (c == '{') return readObject();
            if (c == '[') return readArray();
            if (c == '"') return readString();
            if (c == 't' && s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", pos)) { pos += 4; return null; }
            return readNumber();
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return map; }
            while (pos < s.length()) {
                skipWs();
                String key = readString();
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ':') pos++;
                Object val = readValue();
                if (key != null) map.put(key, val);
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < s.length() && s.charAt(pos) == '}') { pos++; break; }
                break;
            }
            return map;
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return list; }
            while (pos < s.length()) {
                list.add(readValue());
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < s.length() && s.charAt(pos) == ']') { pos++; break; }
                break;
            }
            return list;
        }

        private String readString() {
            if (pos >= s.length() || s.charAt(pos) != '"') return null;
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\' && pos < s.length()) {
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 <= s.length()) {
                                int cp = Integer.parseInt(s.substring(pos, pos + 4), 16);
                                sb.append((char) cp);
                                pos += 4;
                            }
                            break;
                        default: sb.append(esc); break;
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private Number readNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') pos++;
                else break;
            }
            String num = s.substring(start, pos);
            try {
                if (num.indexOf('.') >= 0 || num.indexOf('e') >= 0 || num.indexOf('E') >= 0) {
                    return Double.parseDouble(num);
                }
                return Long.parseLong(num);
            } catch (NumberFormatException e) {
                return 0L;
            }
        }
    }
}
