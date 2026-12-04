package com.jblors.runelitemobile;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Android side of the Caciocavallo bridge (src/main/cpp/rlm_awt.c). */
final class AwtBridge {
    // CTCAndroidInput event types
    static final int EVENT_CHAR = 1000;
    static final int EVENT_CURSOR_POS = 1003;
    static final int EVENT_KEY = 1005;
    static final int EVENT_MOUSE_BUTTON = 1006;

    // Button masks for CTCRobotPeer.mousePress. This Cacio build wants the legacy
    // InputEvent.BUTTONn_MASK values: the *_DOWN_MASK ones only work for button 1 and
    // otherwise produce events with button 0 (measured; see README "Input").
    static final int BUTTON_LEFT = 16;  // InputEvent.BUTTON1_MASK
    static final int BUTTON_MIDDLE = 8; // InputEvent.BUTTON2_MASK
    static final int BUTTON_RIGHT = 4;  // InputEvent.BUTTON3_MASK (also sets isPopupTrigger)

    static {
        // Must be loaded by ART before the JVM's CTCScreen loads the same file, so the
        // library sees ART's JavaVM first.
        System.loadLibrary("pojavexec_awt");
    }

    private AwtBridge() {}

    static void init() {
        // Forces the static initializer
    }

    // ------------------------------------------------------------ clipboard
    // The JVM's clipboard (Cacio's CTCClipboard) is connected to Android's through rlm_awt.c.

    private static volatile Context appContext;
    private static volatile ClipboardManager clipboard;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Call on the main thread before the JVM starts. */
    static void initClipboard(Context ctx) {
        appContext = ctx.getApplicationContext();
        clipboard = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
    }

    /** Called from native code (any thread) when RuneLite copies text. */
    @SuppressWarnings("unused")
    static void putClipboard(String text) {
        ClipboardManager c = clipboard;
        if (c == null || text == null) return;
        MAIN.post(() -> {
            try {
                c.setPrimaryClip(ClipData.newPlainText("RuneLite", text));
            } catch (RuntimeException e) {
                // e.g. text too large for a binder transaction
            }
        });
    }

    /**
     * Called from native code (a background thread) when RuneLite pastes: Android's clipboard
     * text, or null. Read on the main thread (Android only lets the focused app read it), with a
     * time limit, because the JVM thread that asked waits for the answer.
     */
    @SuppressWarnings("unused")
    static String readClipboard() {
        ClipboardManager c = clipboard;
        if (c == null) return null;
        String[] out = new String[1];
        CountDownLatch done = new CountDownLatch(1);
        MAIN.post(() -> {
            try {
                ClipData clip = c.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence t = clip.getItemAt(0).coerceToText(appContext);
                    if (t != null) out[0] = t.toString();
                }
            } catch (RuntimeException e) {
                // no access: leave empty
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out[0];
    }

    /** A system property of the JVM (null if unset or the JVM isn't up). */
    static native String jvmProperty(String key);

    /** True once the JVM has loaded the bridge (from CTCScreen). */
    static native boolean isReady();

    /** Copies the Cacio screen into an ARGB_8888 bitmap of the same size. */
    static native boolean renderFrame(Bitmap bitmap);

    static native void sendInput(int type, int a, int b, int c, int d);

    /** Mouse wheel at a screen position; negative rotation = scroll up / zoom in. */
    static native void sendScroll(int x, int y, int rotation);

    /**
     * Holds or releases a modifier key like a PC keyboard (key press/release events), which is
     * how the OSRS client and RuneLite's hotkeys track held keys.
     *
     * <p>Alt does not show up in MouseEvent.isAltDown(): this Cacio build doesn't track Alt
     * in its robot's modifier state, and forcing the bit in makes it report clicks as button
     * 0 (AWT's legacy ALT_MASK equals BUTTON2_MASK). Shift and Ctrl do reach mouse events.
     */
    static void holdModifier(int awtKeyCode, boolean down) {
        key(awtKeyCode, down);
    }

    /**
     * Where the game canvas and the main window are on the virtual screen:
     * {canvasX, canvasY, canvasW, canvasH, winX, winY, winW, winH}, or null if not known yet.
     */
    static native int[] layout();

    /** Opens RuneLite's sidebar if it is closed (mobile layout keeps it open off screen). */
    static native void ensureSidebarOpen();

    /** Shows the RuneLite sidebar panel whose button has this tooltip, e.g. "Configuration". */
    static native void selectSidebarTab(String tooltip);

    /** App in the background (true) or back (false): see jvmhelper ScreenCompositor.setPaused. */
    static native void setPaused(boolean paused);

    /** Maximizes resizable Java frames to the virtual screen (see jvmhelper WindowManager). */
    static native void installWindowManager();

    // ------------------------------------------------------------ convenience

    static void mouseMove(int x, int y) {
        if (isReady()) sendInput(EVENT_CURSOR_POS, x, y, 0, 0);
    }

    static void mouseButton(int buttonMask, boolean down) {
        if (isReady()) sendInput(EVENT_MOUSE_BUTTON, buttonMask, down ? 1 : 0, 0, 0);
    }

    static void click(int x, int y, int buttonMask) {
        mouseMove(x, y);
        mouseButton(buttonMask, true);
        mouseButton(buttonMask, false);
    }

    /** Key press/release by AWT VK code; a press also produces KEY_TYPED for printable keys. */
    static void key(int awtKeyCode, boolean down) {
        if (isReady()) sendInput(EVENT_KEY, 0, awtKeyCode, down ? 1 : 0, 0);
    }

    static void tapKey(int awtKeyCode) {
        key(awtKeyCode, true);
        key(awtKeyCode, false);
    }

    /** Types one character (KEY_TYPED only), for text from the soft keyboard. */
    static void typeChar(char c) {
        if (isReady()) sendInput(EVENT_CHAR, c, 0, 0, 0);
    }

    static void wheel(int x, int y, int rotation) {
        if (isReady() && rotation != 0) sendScroll(x, y, rotation);
    }
}
