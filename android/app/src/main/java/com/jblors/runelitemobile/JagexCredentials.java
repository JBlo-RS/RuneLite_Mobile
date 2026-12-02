package com.jblors.runelitemobile;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * Saved Jagex Account characters. Each one holds the values the Jagex Launcher passes to the
 * game as JX_* environment variables (JX_SESSION_ID, JX_CHARACTER_ID, JX_DISPLAY_NAME); the
 * game client reads them from the environment, and we set them for the JVM process the same way.
 *
 * <p>Characters come from a credentials.properties written by RuneLite on a PC with
 * --insecure-write-credentials, or from signing in on the phone ({@link JagexLoginActivity}).
 * One of them is "active": that one is used for the next Play.
 *
 * <p>Layout, all in app-private storage:
 * <pre>
 *   files/jagex/accounts/&lt;character id&gt;.properties   one per character
 *   files/jagex/active                                 id of the active character (absent = none)
 * </pre>
 * The active id is a file, not SharedPreferences, because the game runs in the separate :jvm
 * process and SharedPreferences are not reliable across processes.
 */
final class JagexCredentials {
    /** Keys the game client reads (seen in the injected client), in the order we set them. */
    static final String[] KEYS = {
            "JX_SESSION_ID", "JX_CHARACTER_ID", "JX_DISPLAY_NAME", "JX_REFRESH_TOKEN", "JX_ACCESS_TOKEN",
    };

    /** Our own extra keys, kept beside the JX_* ones but never passed to the game. */
    static final String NICKNAME = "rlm.nickname";
    static final String SOURCE = "rlm.source";
    static final String ADDED = "rlm.added";

    /** One saved character. */
    static final class Account {
        final String id;
        final Properties props;

        Account(String id, Properties props) {
            this.id = id;
            this.props = props;
        }

        String displayName() {
            String d = props.getProperty("JX_DISPLAY_NAME");
            return isBlank(d) ? "Character " + props.getProperty("JX_CHARACTER_ID", id) : d;
        }

        /** The nickname if one was set, else the in-game name. */
        String title() {
            String n = props.getProperty(NICKNAME);
            return isBlank(n) ? displayName() : n;
        }

        String sourceLabel() {
            return "login".equals(props.getProperty(SOURCE)) ? "signed in on this phone" : "imported";
        }
    }

    private JagexCredentials() {}

    private static File dir(Context ctx) {
        return new File(ctx.getFilesDir(), "jagex");
    }

    private static File accountsDir(Context ctx) {
        return new File(dir(ctx), "accounts");
    }

    private static File activeFile(Context ctx) {
        return new File(dir(ctx), "active");
    }

    /** Before multi-account support there was one file; move it into the new layout once. */
    private static void migrate(Context ctx) {
        File old = new File(dir(ctx), "credentials.properties");
        if (!old.isFile()) return;
        Properties p = read(old);
        if (p != null && !isBlank(p.getProperty("JX_CHARACTER_ID"))) {
            p.setProperty(SOURCE, "import");
            try {
                String id = save(ctx, p);
                setActive(ctx, id);
            } catch (IOException ignored) {
                return; // keep the old file and try again next time
            }
        }
        old.delete();
    }

    /** All saved characters, sorted by title. */
    static List<Account> list(Context ctx) {
        migrate(ctx);
        List<Account> out = new ArrayList<>();
        File[] files = accountsDir(ctx).listFiles((d, name) -> name.endsWith(".properties"));
        if (files == null) return out;
        for (File f : files) {
            Properties p = read(f);
            if (p == null) continue;
            String id = f.getName().substring(0, f.getName().length() - ".properties".length());
            out.add(new Account(id, p));
        }
        Collections.sort(out, (a, b) -> a.title().compareToIgnoreCase(b.title()));
        return out;
    }

    static Account get(Context ctx, String id) {
        if (id == null) return null;
        Properties p = read(new File(accountsDir(ctx), id + ".properties"));
        return p == null ? null : new Account(id, p);
    }

    /** The active character, or null if none (normal username/password login). */
    static Account active(Context ctx) {
        migrate(ctx);
        return get(ctx, activeId(ctx));
    }

    static String activeId(Context ctx) {
        File f = activeFile(ctx);
        if (!f.isFile()) return null;
        try {
            String id = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
            return id.isEmpty() ? null : id;
        } catch (IOException e) {
            return null;
        }
    }

    /** Makes a character active; null means none (log in with username and password in game). */
    static void setActive(Context ctx, String id) {
        File f = activeFile(ctx);
        if (id == null) {
            f.delete();
            return;
        }
        f.getParentFile().mkdirs();
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(id.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    /**
     * The game's JX_* values for the active character, or null if none. Only the JX_* keys are
     * returned, so callers can pass or write them as they are.
     */
    static Properties load(Context ctx) {
        Account a = active(ctx);
        if (a == null) return null;
        Properties keep = new Properties();
        for (String k : KEYS) {
            String v = a.props.getProperty(k);
            if (!isBlank(v)) keep.setProperty(k, v.trim());
        }
        return keep;
    }

    /**
     * Validates and saves a credentials.properties stream and makes it active; returns null on
     * success or an error message.
     */
    static String importFrom(Context ctx, InputStream in) throws IOException {
        Properties src = new Properties();
        src.load(in);
        if (isBlank(src.getProperty("JX_SESSION_ID")) || isBlank(src.getProperty("JX_CHARACTER_ID"))) {
            return "That file has no JX_SESSION_ID / JX_CHARACTER_ID. Pick the credentials.properties "
                    + "RuneLite wrote with --insecure-write-credentials.";
        }
        Properties keep = new Properties();
        for (String k : KEYS) {
            String v = src.getProperty(k);
            if (!isBlank(v)) keep.setProperty(k, v.trim());
        }
        keep.setProperty(SOURCE, "import");
        setActive(ctx, save(ctx, keep));
        return null;
    }

    /** Adds a character from a phone sign-in (or updates it if it's already saved); returns its id. */
    static String addFromLogin(Context ctx, String sessionId, String characterId, String displayName)
            throws IOException {
        Properties p = new Properties();
        p.setProperty("JX_SESSION_ID", sessionId);
        p.setProperty("JX_CHARACTER_ID", characterId);
        if (!isBlank(displayName)) p.setProperty("JX_DISPLAY_NAME", displayName);
        p.setProperty(SOURCE, "login");
        return save(ctx, p);
    }

    /**
     * Saves a character under its character id. If it already exists, the new login values
     * replace the old ones but its nickname is kept.
     */
    private static String save(Context ctx, Properties p) throws IOException {
        String id = safeId(p.getProperty("JX_CHARACTER_ID"));
        File f = new File(accountsDir(ctx), id + ".properties");
        Properties old = read(f);
        if (old != null && !isBlank(old.getProperty(NICKNAME)) && isBlank(p.getProperty(NICKNAME))) {
            p.setProperty(NICKNAME, old.getProperty(NICKNAME));
        }
        p.setProperty(ADDED, String.valueOf(System.currentTimeMillis()));
        f.getParentFile().mkdirs();
        try (OutputStream out = new FileOutputStream(f)) {
            p.store(out, "RuneLite Mobile: Jagex character");
        }
        return id;
    }

    static void rename(Context ctx, String id, String nickname) {
        Account a = get(ctx, id);
        if (a == null) return;
        if (isBlank(nickname)) a.props.remove(NICKNAME);
        else a.props.setProperty(NICKNAME, nickname.trim());
        try (OutputStream out = new FileOutputStream(new File(accountsDir(ctx), id + ".properties"))) {
            a.props.store(out, "RuneLite Mobile: Jagex character");
        } catch (IOException ignored) {
        }
    }

    static void remove(Context ctx, String id) {
        new File(accountsDir(ctx), id + ".properties").delete();
        if (id.equals(activeId(ctx))) setActive(ctx, null);
    }

    private static Properties read(File f) {
        if (!f.isFile()) return null;
        Properties p = new Properties();
        try (InputStream in = new FileInputStream(f)) {
            p.load(in);
            return p;
        } catch (IOException e) {
            return null;
        }
    }

    private static String safeId(String characterId) {
        String s = characterId == null ? "" : characterId.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        return s.isEmpty() ? "character" : s;
    }

    static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
