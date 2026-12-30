package com.termux.view;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;

import com.termux.terminal.CellHash;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TextStyle;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/**
 * Shows the terminal on the e-ink panel of a Bigme tablet character by character, through the layer that the firmware
 * has for the pen ({@code com.xrz.HandwrittenClient}, served by {@code /system/bin/handwrittenservice}).
 * <p>
 * An ordinary window is composed, dithered and compared in software as a whole for every change, and the whole screen is
 * refreshed in one mode. Here the text is drawn into the layer, and the panel gets the characters that changed and no
 * others: in the pen's own mode, which is on the glass in 0.16 seconds instead of 0.38, and sharp once they rest.
 * <p>
 * The layer covers everything else, so this is only on while the terminal is alone on the screen, see {@link #check()}.
 * Whatever goes wrong here leads back to the ordinary way.
 */
public final class PenScreen {

    /** What the activity knows about the screen. */
    public interface Owner {
        /** Is there nothing but the terminal in its window, and is it to be shown this way? */
        boolean isTerminalAlone();
    }

    private static final String LOG_TAG = "PenScreen";
    private static final String CLIENT = "com.xrz.HandwrittenClient";

    /** The refresh modes: the pen's own, one that is as quick as others get, and one that leaves no traces. */
    private static final int PEN = 0x405, FAST = 0x4b2, SHARP = 0x4b1;
    /**
     * The mode of a window that the composer is to leave out. It does so with this flag as long as not exactly the whole
     * window has changed, and the text has a margin. Of an app's window that has a mode of its own in the system's
     * settings only such flags count.
     */
    private static final int NONE = 0x40000 | FAST;

    /**
     * The largest mask for an area in the pen's mode, in bytes. The driver asks the kernel for one piece of memory with
     * a byte for each pixel. If there is none, it reports that with a message whose first argument was forgotten
     * ({@code eink_new_process}), and the number of the refresh is taken for the address of a text: from the 4096th
     * refresh after a start on that stops the kernel. The kernel never refuses pieces of up to 32 KB.
     */
    private static final int MASK = 32768;

    private static final long MS = 1000000L;
    /** How long the panel works on a refresh: in the pen's mode, and in the others, where the area counts as well. */
    private static final long QUICK = 190 * MS, SLOW = 430 * MS, SLOW_PER_PIXEL = 25;
    /** The least time between two large changes. */
    private static final long GAP = 40 * MS;
    /** What has rested for this long is made sharp, and what waits in a busy line after this long at the latest. */
    private static final long REST = 400 * MS, LATEST = 3000 * MS;
    /** So many pieces at once are for the pen's mode. More of them go to the panel in one go, as when text scrolls. */
    private static final int PIECES = 10;
    /** The most areas for a change that is not for the pen's mode. */
    private static final int SPOTS = 4;
    /** Gaps of so many characters in a line are refreshed with their neighbours. */
    private static final int GLUE = 4;
    /**
     * A refresh in the pen's mode joins the one that runs if it comes within 0.1 seconds after the last. Later it waits
     * for that one to finish, which takes 0.23 seconds, and holds up all others. The pen never leaves such a gap. While
     * text flows, and for a moment after, a tiny refresh where nothing changed fills it.
     */
    private static final long PULSE = 80 * MS, FLOW = 1500 * MS;
    /**
     * At the start the composer sends the window once more as a whole. The page follows after a moment, once the composer
     * rests, and the panel is busy with both for this long. With "anti-flicker" the window comes yet another time, 0.6
     * seconds later.
     */
    private static final long PAGE = 400, PASSING = 1200, PASSING_TWICE = 3000;
    /** For so many milliseconds the terminal must have been alone before this begins, and the cursor at one place. */
    private static final long SETTLE = 600, CURSOR_REST = 250;
    /** The window gets the text as well, for screenshots: once the panel rests, and at the latest after this long. */
    private static final long WINDOW_REST = 300, WINDOW_LATEST = 1000;
    /**
     * How often to look whether the composer sends something by itself: it says so for 0.2 seconds. The terminal's window
     * is left out there once the start is over, for which there is some time to spare, so that is another one on top of
     * it, such as a notice. It gets the panel for some time, and for longer if it is still there then.
     */
    private static final long LOOK = 150, LOOK_FROM = 800, NOTICE = 5000, NOTICE_STILL = 3000, NOTICE_MOST = 300000;

    private final TerminalView view;
    private final Window window;
    private final Owner owner;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** Is the panel ours? Only the main thread changes it. */
    private volatile boolean active;
    private boolean broken, waiting, checking, drawing, listening;
    /** At the start: has the composer sent something since the panel got the page? */
    private boolean pageDue;
    private Layer layer;
    private Panel panel;
    /** The window's mode before. */
    private int windowMode;
    private int rotation;
    /** When this began and how long that takes, for how long it stopped last for a notice, when the window was drawn last. */
    private long since, passing, pause, windowAt;

    Grid grid;
    /** The page as it should look. Finished spots are copied from here to the layer, whose memory is slow and turned. */
    Bitmap page;
    private int ground;
    private long[] line = new long[0];
    private final Paint copy = new Paint();

    /** Where the terminal has the cursor and since when, where it is drawn, and what is below it there. */
    private int cursorAt = -1;
    int cursorDrawn = -1;
    private long cursorSince, cursorCell;

    public PenScreen(TerminalView view, Window window, Owner owner) {
        this.view = view;
        this.window = window;
        this.owner = owner;
        copy.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        copy.setFilterBitmap(false);
        view.mPen = this;
    }

    /** Has this device a layer for the pen? */
    public static boolean isSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        try {
            Class.forName(CLIENT);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    // ---- When the panel is ours. All of this runs on the main thread. ----

    /** To be called when something else came onto the screen or left it. */
    public void check() {
        listen();
        if (!mayRun()) {
            main.removeCallbacks(turnOnLater);
            waiting = false;
            if (active) turnOff();
        } else if (!active && !waiting) {
            waiting = true;
            main.postDelayed(turnOnLater, SETTLE);
        }
    }

    /** To be called when the terminal is no longer seen. The next {@link #check()} starts anew, also after an error. */
    public void close() {
        main.removeCallbacksAndMessages(null);
        waiting = checking = drawing = false;
        if (active) turnOff();
        release();
        unlisten();
        broken = false;
    }

    private void release() {
        if (panel != null) panel.interrupt();
        panel = null;
        if (layer != null) layer.close();
        layer = null;
        grid = null;
        if (page != null) page.recycle();
        page = null;
    }

    private boolean mayRun() {
        if (broken || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        if (view.mEmulator == null || view.mRenderer == null || view.isSelectingText()) return false;
        if (!view.isShown() || !view.hasWindowFocus() || !owner.isTerminalAlone()) return false;
        WindowInsets insets = view.getRootWindowInsets();
        if (insets == null || insets.isVisible(WindowInsets.Type.ime()) || insets.isVisible(WindowInsets.Type.statusBars())) return false;
        // Turned by half a circle the page is as large as before, but the layer lies the other way round.
        if (active && view.getDisplay().getRotation() != rotation) return false;
        // The panel lies on its side. In portrait the lines of text would run across the driver's, and share them.
        DisplayMetrics display = display();
        View root = view.getRootView();
        if (display.widthPixels <= display.heightPixels || root.getWidth() != display.widthPixels || root.getHeight() != display.heightPixels) return false;
        return view.getWidth() < root.getWidth() || view.getHeight() < root.getHeight();
    }

    private DisplayMetrics display() {
        DisplayMetrics metrics = new DisplayMetrics();
        view.getDisplay().getRealMetrics(metrics);
        return metrics;
    }

    private final Runnable turnOnLater = this::turnOn;

    private void turnOn() {
        waiting = false;
        if (active || !mayRun()) return;
        try {
            DisplayMetrics display = display();
            if (layer != null && !layer.fits(display)) release();
            if (layer == null) {
                layer = new Layer(view.getContext(), display.widthPixels, display.heightPixels);
                panel = new Panel();
                panel.start();
            }
            windowMode = (Integer) Window.class.getMethod("getRefreshMode").invoke(window);
            Window.class.getMethod("setRefreshMode", int.class).invoke(window, NONE);
            view.drawWindow();
            grid = null;
            rotation = view.getDisplay().getRotation();
            active = true;
            since = windowAt = SystemClock.uptimeMillis();
            passing = "1".equals(property("vendor.xrz.anti_flicker_enabled")) ? PASSING_TWICE : PASSING;
            pageDue = true;
            main.postDelayed(lookLater, PAGE);
            draw();
            Log.i(LOG_TAG, "on, " + grid.columns + "x" + grid.rows + " characters of " + grid.width + "x" + grid.height);
        } catch (Throwable e) {
            failed(e);
        }
    }

    private void turnOff() {
        active = false;
        if (panel != null) panel.rest();
        main.removeCallbacks(copyLater);
        main.removeCallbacks(drawAgain);
        main.removeCallbacks(lookLater);
        try {
            Window.class.getMethod("setRefreshMode", int.class).invoke(window, windowMode);
        } catch (Throwable e) {
            Log.e(LOG_TAG, "The window's mode stays", e);
        }
        view.drawWindow();
        Log.i(LOG_TAG, "off");
    }

    private void comeBack(long delay) {
        turnOff();
        main.removeCallbacks(turnOnLater);
        waiting = true;
        main.postDelayed(turnOnLater, delay);
    }

    private final Runnable lookLater = this::look;

    private void look() {
        if (!"0".equals(property("vendor.xrz.hwc_idle"))) {
            if (pageDue) {
                pageDue = false;
                panel.page();
            }
        } else if (SystemClock.uptimeMillis() - since < passing + LOOK_FROM) {
            // The window itself, or a notice that goes: its picture is older than ours, and covers it on the panel.
            pageDue = true;
        } else {
            giveWay();
            return;
        }
        main.postDelayed(lookLater, LOOK);
    }

    /** There is another window on top of the terminal's. */
    private void giveWay() {
        boolean still = SystemClock.uptimeMillis() - since < passing + LOOK_FROM + NOTICE_STILL;
        pause = still ? Math.max(NOTICE, Math.min(NOTICE_MOST, pause * 2)) : NOTICE;
        Log.i(LOG_TAG, "another window is there, " + pause / 1000 + " s for it");
        comeBack(pause);
    }

    private void failed(Throwable e) {
        Log.e(LOG_TAG, "Back to the ordinary way", e instanceof InvocationTargetException ? e.getCause() : e);
        broken = true;
        if (active) turnOff();
    }

    private final ViewTreeObserver.OnGlobalLayoutListener onLayout = this::check;
    private final ViewTreeObserver.OnWindowFocusChangeListener onFocus = has -> check();
    /** A full refresh shows what the window has, so it gets the panel for a moment. */
    private final BroadcastReceiver onGlobalRefresh = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (active) comeBack(3000);
        }
    };

    private final DisplayManager.DisplayListener onDisplay = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayChanged(int id) {
            check();
        }

        @Override
        public void onDisplayAdded(int id) {
        }

        @Override
        public void onDisplayRemoved(int id) {
        }
    };

    private DisplayManager displays() {
        return (DisplayManager) view.getContext().getSystemService(Context.DISPLAY_SERVICE);
    }

    private void listen() {
        if (listening || !view.isAttachedToWindow()) return;
        listening = true;
        displays().registerDisplayListener(onDisplay, main);
        view.getViewTreeObserver().addOnGlobalLayoutListener(onLayout);
        view.getViewTreeObserver().addOnWindowFocusChangeListener(onFocus);
        IntentFilter filter = new IntentFilter("com.xrz.GlobalRefresh");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            view.getContext().registerReceiver(onGlobalRefresh, filter, Context.RECEIVER_EXPORTED);
        else
            view.getContext().registerReceiver(onGlobalRefresh, filter);
    }

    private void unlisten() {
        if (!listening) return;
        listening = false;
        view.getViewTreeObserver().removeOnGlobalLayoutListener(onLayout);
        view.getViewTreeObserver().removeOnWindowFocusChangeListener(onFocus);
        view.getContext().unregisterReceiver(onGlobalRefresh);
        displays().unregisterDisplayListener(onDisplay);
    }

    // ---- What the terminal view tells. ----

    /** The view has something new to show. False if it has to draw that itself. */
    boolean changed() {
        if (active) {
            if (!drawing) {
                drawing = true;
                view.postOnAnimation(drawNow);
            }
            return true;
        }
        if (!broken && !waiting && !checking) {
            checking = true;
            main.postDelayed(checkSoon, 300);
        }
        return false;
    }

    private final Runnable checkSoon = () -> {
        checking = false;
        check();
    };

    /** A key was pressed. The panel needs 45 ms to start, so it does that before the letter is there. */
    void typed() {
        if (active && panel != null) panel.typed();
    }

    // ---- Drawing, on the main thread. ----

    private final Runnable drawNow = () -> {
        drawing = false;
        drawSafely();
    };
    private final Runnable drawAgain = this::drawSafely;

    private void drawSafely() {
        if (!active) return;
        if (!mayRun()) {
            check();
            return;
        }
        try {
            draw();
        } catch (Throwable e) {
            failed(e);
        }
    }

    /** Which characters differ from what was drawn last? They go into the layer at once, and to the panel's thread. */
    private void draw() throws Exception {
        TerminalEmulator emulator = view.mEmulator;
        Grid g = grid;
        int[] place = new int[2];
        view.getLocationOnScreen(place);
        boolean whole = g == null || !g.fits(view, place);
        if (whole) {
            g = grid = new Grid(view, place, layer);
            line = new long[g.columns];
            cursorAt = cursorDrawn = -1;
            if (page == null || page.getWidth() != layer.width || page.getHeight() != layer.height) page = Bitmap.createBitmap(layer.width, layer.height, Bitmap.Config.ARGB_8888);
        }

        int[] colors = emulator.mColors.mCurrentColors;
        int back = colors[emulator.isReverseVideo() ? TextStyle.COLOR_INDEX_FOREGROUND : TextStyle.COLOR_INDEX_BACKGROUND];
        whole |= back != ground;
        ground = back;

        long seed = Arrays.hashCode(colors) * 31L + (emulator.isReverseVideo() ? 1 : 0) + emulator.getCursorStyle() * 7L;
        int top = view.mTopRow, cursor = cursor(g, seed);
        BitSet changed = new BitSet();
        for (int row = 0; row < g.rows; row++) {
            CellHash.of(emulator, top + row, cursor >= 0 && cursor / g.columns == top + row ? cursor % g.columns : -1, seed, line);
            for (int column = 0, cell = row * g.columns; column < g.columns; column++, cell++) {
                if (line[column] == g.cells[cell] && !whole) continue;
                g.cells[cell] = line[column];
                changed.set(cell);
            }
        }
        if (changed.isEmpty()) return;

        TerminalRenderer renderer = view.mRenderer;
        Canvas canvas = new Canvas(page);
        List<Rect> areas = new ArrayList<>();
        if (whole) {
            canvas.drawColor(back);
            areas.add(g.page);
        } else {
            Path clip = new Path();
            renderer.mLines = new BitSet();
            for (int[] spot : g.spots(changed)) {
                Rect r = g.ink(spot);
                areas.add(r);
                clip.addRect(new RectF(r), Path.Direction.CW);
                // What reaches over from the lines above and below is drawn again as well.
                renderer.mLines.set(Math.max(0, spot[0] - 1), Math.min(g.rows, spot[1] + 1));
            }
            canvas.clipPath(clip);
            canvas.drawColor(back);
        }
        canvas.translate(g.left, g.top);
        renderer.mCursorAt = cursor;
        try {
            renderer.render(emulator, canvas, top, -1, -1, -1, -1);
        } finally {
            renderer.mLines = null;
            renderer.mCursorAt = TerminalRenderer.CURSOR_OF_TERMINAL;
        }

        Canvas target = layer.canvas();
        for (Rect r : areas) target.drawBitmap(page, r, r, copy);
        target.restore();
        if (whole) panel.all(g); else panel.changed(changed);

        long now = SystemClock.uptimeMillis();
        main.removeCallbacks(copyLater);
        // A change of the window while the composer sends its picture once more would make it do that again and again.
        main.postDelayed(copyLater, Math.max(since + passing - now, Math.min(WINDOW_REST, windowAt + WINDOW_LATEST - now)));
    }

    /** The window has the text as well then, for screenshots and for the moment when it gets the panel back. */
    private void copyToWindow() {
        windowAt = SystemClock.uptimeMillis();
        view.drawWindow();
    }

    private final Runnable copyLater = this::copyToWindow;

    /**
     * Where the cursor is drawn, as row * columns + column, or -1: only where it has been for a moment. After a letter its
     * block would lie just where the next one comes, and the panel needs 0.2 seconds to take it away again.
     */
    private int cursor(Grid g, long seed) {
        TerminalEmulator emulator = view.mEmulator;
        int at = emulator.shouldCursorBeVisible() ? emulator.getCursorRow() * g.columns + Math.min(g.columns - 1, emulator.getCursorCol()) : -1;
        long now = SystemClock.uptimeMillis();
        if (at != cursorAt) {
            cursorAt = at;
            cursorSince = now;
        }
        if (at == cursorDrawn) return at;
        if (now - cursorSince >= CURSOR_REST) {
            cursorDrawn = at;
            if (at >= 0) cursorCell = cell(g, at, seed);
            return at;
        }
        // Something was written where it is drawn: that is no place for it any more.
        if (cursorDrawn >= 0 && cell(g, cursorDrawn, seed) != cursorCell) cursorDrawn = -1;
        main.removeCallbacks(drawAgain);
        main.postDelayed(drawAgain, cursorSince + CURSOR_REST + 5 - now);
        return cursorDrawn;
    }

    private long cell(Grid g, int at, long seed) {
        CellHash.of(view.mEmulator, at / g.columns, -1, seed, line);
        return line[at % g.columns];
    }

    /** What the composer tells about itself. Empty if it does not. */
    private static String property(String name) {
        try {
            return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, name);
        } catch (ReflectiveOperationException e) {
            return "";
        }
    }

    /** The text's place on the page, and what the panel does there. Spots are {first row, end, first column, end}. */
    static final class Grid {
        final TerminalEmulator emulator;
        final TerminalRenderer renderer;
        final Layer layer;
        final int columns, rows, left, top, ascent, height;
        final float width;
        /** What belongs to the terminal, without the system's bars. */
        final Rect page;
        /** A place without text, for a refresh that shows nothing. Null if there is none. */
        final Rect idle;
        /** The most columns for one piece in the pen's mode. */
        final int most;

        /** What each cell shows, as a number. For the main thread. */
        final long[] cells;
        /** The rest is for the panel's thread. When a cell was handed over last. */
        final long[] givenAt;
        /** Until when the panel works on a cell in the pen's mode, and until when in the others. */
        final long[] penUntil, otherUntil;
        /** When a line changed last, and at which column that ended: the next change is likely to come there. */
        final long[] lineAt;
        final int[] lineEnd;

        Grid(TerminalView view, int[] place, Layer layer) {
            this.layer = layer;
            emulator = view.mEmulator;
            renderer = view.mRenderer;
            columns = emulator.mColumns;
            rows = emulator.mRows;
            left = place[0];
            top = place[1];
            ascent = renderer.mFontLineSpacingAndAscent;
            height = renderer.mFontLineSpacing;
            width = renderer.mFontWidth;
            page = new Rect(0, 0, layer.width, layer.height);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsets insets = view.getRootWindowInsets();
                if (insets != null) {
                    android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                    page.set(bars.left, bars.top, layer.width - bars.right, layer.height - bars.bottom);
                }
            }

            int below = top + ascent + rows * height + 2, beside = (int) (left + columns * width) + 2 + 7 & ~7;
            if (below + 2 <= page.bottom) idle = new Rect(page.left + 7 & ~7, below, (page.left + 7 & ~7) + 8, Math.min(below + 8, page.bottom));
            else if (beside + 8 <= page.right) idle = new Rect(beside, page.top, beside + 8, page.top + 8);
            else idle = null;

            int n = 1;
            // A piece can cover 8 pixels more than this one, depending on where it begins.
            while (n < columns && layer.mask(area(new int[]{0, 1, 0, n + 1})) + 16 * (height + 1) <= MASK) n++;
            most = n;

            cells = new long[rows * columns];
            givenAt = new long[rows * columns];
            penUntil = new long[rows * columns];
            otherUntil = new long[rows * columns];
            lineAt = new long[rows];
            lineEnd = new int[rows];
        }

        boolean fits(TerminalView view, int[] place) {
            return emulator == view.mEmulator && renderer == view.mRenderer && columns == emulator.mColumns && rows == emulator.mRows && left == place[0] && top == place[1];
        }

        /** Where the ink of a spot can be. */
        Rect ink(int[] spot) {
            Rect r = new Rect((int) (left + spot[2] * width) - 4 & ~7, top + ascent + spot[0] * height - 2, (int) (left + spot[3] * width) + 5 + 7 & ~7, top + ascent + spot[1] * height + 2);
            r.intersect(page);
            return r;
        }

        /**
         * What is refreshed for a spot: exactly its lines, so that areas in lines beside each other do not overlap. The
         * driver works on overlapping ones one after the other, and holds up the pen's mode until all are done.
         */
        Rect area(int[] spot) {
            Rect r = new Rect((int) (left + spot[2] * width) - 1 & ~7, top + ascent + spot[0] * height, (int) Math.ceil(left + spot[3] * width) + 1 + 7 & ~7, top + ascent + spot[1] * height);
            r.intersect(page);
            return r;
        }

        int row(int y) {
            return Math.max(0, Math.min(rows - 1, (y - top - ascent) / height));
        }

        int column(int x) {
            return Math.max(0, Math.min(columns - 1, (int) ((x - left) / width)));
        }

        /** When is the panel done with an area in the modes other than the pen's? */
        long otherUntil(Rect r) {
            long end = 0;
            for (int row = row(r.top); row <= row(r.bottom - 1); row++)
                for (int column = column(r.left); column <= column(r.right - 1); column++) end = Math.max(end, otherUntil[row * columns + column]);
            return end;
        }

        void setOtherUntil(Rect r, long end) {
            for (int row = row(r.top); row <= row(r.bottom - 1); row++)
                Arrays.fill(otherUntil, row * columns + column(r.left), row * columns + column(r.right - 1) + 1, end);
        }

        /** The cells as runs in their lines, with small gaps bridged. */
        List<int[]> runs(BitSet cells, int glue) {
            List<int[]> runs = new ArrayList<>();
            for (int from = cells.nextSetBit(0); from >= 0; ) {
                int row = from / columns, begin = row * columns, end = begin + columns, to = Math.min(end, cells.nextClearBit(from)), next;
                while ((next = cells.nextSetBit(to)) >= 0 && next < end && next - to <= glue) to = Math.min(end, cells.nextClearBit(next));
                runs.add(new int[]{row, row + 1, from - begin, to - begin});
                from = cells.nextSetBit(to);
            }
            return runs;
        }

        /** The cells as a few spots: runs are joined where that adds little, and then the two that waste the least. */
        List<int[]> spots(BitSet cells) {
            List<int[]> spots = new ArrayList<>(), runs = runs(cells, GLUE);
            if (runs.size() > 60) runs = runs(cells, columns);
            for (int[] run : runs) {
                int i = spots.size() - 1;
                for (; i >= 0; i--) {
                    int[] spot = spots.get(i);
                    if (spot[1] < run[0] || waste(spot, run) * 3 > size(spot) + size(run)) continue;
                    spots.set(i, both(spot, run));
                    break;
                }
                if (i < 0) spots.add(run);
            }
            while (spots.size() > SPOTS) {
                int a = 0, b = 1, least = Integer.MAX_VALUE;
                for (int i = 0; i < spots.size(); i++)
                    for (int j = i + 1; j < spots.size(); j++) {
                        int waste = waste(spots.get(i), spots.get(j));
                        if (waste >= least) continue;
                        least = waste;
                        a = i;
                        b = j;
                    }
                spots.set(a, both(spots.get(a), spots.get(b)));
                spots.remove(b);
            }
            return spots;
        }

        private static int size(int[] s) {
            return (s[1] - s[0]) * (s[3] - s[2]);
        }

        private static int[] both(int[] a, int[] b) {
            return new int[]{Math.min(a[0], b[0]), Math.max(a[1], b[1]), Math.min(a[2], b[2]), Math.max(a[3], b[3])};
        }

        private static int waste(int[] a, int[] b) {
            return size(both(a, b)) - size(a) - size(b);
        }
    }

    /** Hands the changed characters to the service, one area after the other. */
    private final class Panel extends Thread {
        private Grid grid;
        /** Is the whole page due, and does everything wait until it may go? */
        private boolean all, held;
        /** Cells that changed since they were handed over, and cells that are on the glass but not sharp yet. */
        private final BitSet fresh = new BitSet(), rough = new BitSet();
        /** When the last area was handed over, when the last one in the pen's mode, and when text or a key came last. */
        private long last, beat, flow;
        /** When to go on. */
        private long wake;

        /** The areas that are due, and their mode. */
        private List<Rect> areas;
        private int[] piece;
        private int mode;

        Panel() {
            super("PenScreen");
            setDaemon(true);
        }

        synchronized void all(Grid g) {
            // The window's refreshes only hold up the start, not a change of the font or the colours later on.
            if (grid == null) {
                Arrays.fill(g.otherUntil, System.nanoTime() + passing * MS);
                held = true;
            }
            grid = g;
            again();
        }

        /** The composer rests: the page may go, also once more. */
        synchronized void page() {
            held = false;
            if (grid != null) again();
        }

        private void again() {
            all = true;
            fresh.clear();
            rough.clear();
            notify();
        }

        synchronized void changed(BitSet cells) {
            if (grid == null) return;
            long now = System.nanoTime();
            for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1)) {
                grid.lineAt[i / grid.columns] = now;
                grid.lineEnd[i / grid.columns] = i % grid.columns + 1;
            }
            fresh.or(cells);
            notify();
        }

        synchronized void typed() {
            flow = System.nanoTime();
            notify();
        }

        synchronized void rest() {
            grid = null;
            all = false;
            fresh.clear();
            rough.clear();
        }

        @Override
        public void run() {
            while (!isInterrupted()) {
                try {
                    Grid g = next();
                    if (g != null) handOver(g);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    if (isInterrupted()) return;
                    rest();
                    main.post(() -> {
                        if (panel == this) failed(e);
                    });
                }
            }
        }

        /** Decides what is due: new text, then what has rested, then a pulse. Null after waiting, to look again. */
        private synchronized Grid next() throws InterruptedException {
            if (grid == null || held) {
                wait();
                return null;
            }
            long now = System.nanoTime();
            wake = now + 60000 * MS;
            areas = null;
            piece = null;
            if (all) {
                all = false;
                due(SHARP, grid.page);
            } else if (!text(now) && !sharp(now) && !pulse(now)) {
                wait(Math.max(1, (wake - now + MS / 2) / MS));
                return null;
            }
            return grid;
        }

        private void due(int mode, Rect area) {
            this.mode = mode;
            areas = new ArrayList<>();
            areas.add(area);
        }

        private void due(int mode, BitSet cells) {
            this.mode = mode;
            areas = new ArrayList<>();
            for (int[] spot : grid.spots(cells)) areas.add(grid.area(spot));
        }

        /** New text goes in the pen's mode, piece by piece, each as soon as the panel is done with its place. */
        private boolean text(long now) {
            if (fresh.isEmpty()) return false;
            List<int[]> pieces = pieces();
            if (pieces.size() > PIECES) {
                if (now - last < GAP) {
                    wake = Math.min(wake, last + GAP);
                    return false;
                }
                due(FAST, fresh);
                given(fresh, now);
                fresh.clear();
                return true;
            }
            for (int[] p : pieces) {
                Rect area = grid.area(p);
                long free = grid.otherUntil(area);
                for (int i = p[0] * grid.columns + p[2]; i < p[0] * grid.columns + p[3]; i++) free = Math.max(free, grid.penUntil[i]);
                if (free > now) {
                    wake = Math.min(wake, free);
                    continue;
                }
                due(PEN, area);
                piece = p;
                BitSet cells = new BitSet();
                cells.set(p[0] * grid.columns + p[2], p[0] * grid.columns + p[3]);
                given(cells, now);
                fresh.andNot(cells);
                return true;
            }
            return false;
        }

        private void given(BitSet cells, long now) {
            for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1)) grid.givenAt[i] = now;
            rough.or(cells);
        }

        /** The fresh cells in pieces that are small enough for the pen's mode, those in the cursor's line first. */
        private List<int[]> pieces() {
            List<int[]> pieces = new ArrayList<>();
            int typing = grid.emulator.getCursorRow();
            for (int[] run : grid.runs(fresh, GLUE))
                for (int from = run[2]; from < run[3]; from += grid.most)
                    pieces.add(run[0] == typing ? 0 : pieces.size(), new int[]{run[0], run[1], from, Math.min(run[3], from + grid.most)});
            return pieces;
        }

        /**
         * A line is made sharp when it has rested, or when something in it has waited long enough: not while the panel
         * works on it, and not where its next characters are likely to come, since they would have to wait.
         */
        private boolean sharp(long now) {
            if (rough.isEmpty()) return false;
            BitSet cells = new BitSet();
            boolean due = false;
            long soon = now + 120 * MS;
            for (int i = rough.nextSetBit(0), row; i >= 0; i = rough.nextSetBit((row + 1) * grid.columns)) {
                row = i / grid.columns;
                int begin = row * grid.columns, end = begin + grid.columns;
                boolean young = now < grid.lineAt[row] + LATEST;
                long oldest = Long.MAX_VALUE, free = 0, later = Long.MAX_VALUE;
                BitSet ready = new BitSet();
                for (; i >= 0 && i < end; i = rough.nextSetBit(i + 1)) {
                    if (fresh.get(i)) continue;
                    boolean next = young && Math.abs(i - begin - grid.lineEnd[row] + 1) <= 2;
                    if (next || grid.givenAt[i] + REST > soon) {
                        later = Math.min(later, next ? grid.lineAt[row] + LATEST : grid.givenAt[i] + REST);
                        continue;
                    }
                    ready.set(i);
                    oldest = Math.min(oldest, grid.givenAt[i]);
                    free = Math.max(free, grid.otherUntil[i]);
                }
                if (ready.isEmpty()) {
                    wake = Math.min(wake, later);
                    continue;
                }
                long at = Math.max(free, Math.min(grid.lineAt[row] + REST, oldest + LATEST));
                if (at <= now) due = true;
                else wake = Math.min(wake, at);
                if (at <= soon) cells.or(ready);
            }
            if (!due) return false;
            due(SHARP, cells);
            rough.andNot(cells);
            return true;
        }

        private boolean pulse(long now) {
            if (grid.idle == null || now - flow > FLOW) return false;
            long free = Math.max(beat + PULSE, grid.otherUntil(grid.idle));
            if (free > now) {
                wake = Math.min(wake, free);
                return false;
            }
            due(PEN, grid.idle);
            return true;
        }

        private void handOver(Grid g) throws Exception {
            for (Rect area : areas) {
                if (!active) return;
                g.layer.refresh(area, mode);
                long now = System.nanoTime();
                if (mode != PEN) {
                    g.setOtherUntil(area, Math.max(g.otherUntil(area), now + SLOW + SLOW_PER_PIXEL * area.width() * area.height()));
                } else {
                    beat = now;
                    if (piece == null) continue;
                    flow = now;
                    Arrays.fill(g.penUntil, piece[0] * g.columns + piece[2], piece[0] * g.columns + piece[3], now + QUICK);
                }
                last = now;
            }
        }
    }

    /**
     * The layer of the pen, in the pixels of the page. It is neither blended with the window nor an overlay: then the
     * service hands each area to the driver by itself. Otherwise it joins those that wait into the one rectangle around
     * them all, which is too large for the pen's mode, see {@link #MASK}.
     */
    static final class Layer {
        final int width, height;
        private final Object client;
        private final int turn;
        private final Method inValidate, getCanvas, isIdle;

        Layer(Context context, int width, int height) throws Exception {
            this.width = width;
            this.height = height;
            Class<?> type = Class.forName(CLIENT);
            client = type.getConstructor(Context.class).newInstance(context);
            inValidate = type.getMethod("inValidate", Rect.class, int.class);
            getCanvas = type.getMethod("getCanvas");
            isIdle = type.getMethod("isIdle");
            if (!(Boolean) call("connect", width, height)) throw new IllegalStateException("The pen's service refuses");
            turn = (Integer) call("getPhyRotation");
            if (turn != 0 && turn != 180) {
                close();
                throw new IllegalStateException("The page lies across the panel: " + turn);
            }
            call("setUseRawInputEvent", true);
            call("setInputEnabled", false);
            call("setBlendEnabled", false);
            call("setOverlayEnabled", false);
            call("setLayoutRect", new Rect(0, 0, width, height));
        }

        private Object call(String name, Object... args) throws Exception {
            for (Method m : client.getClass().getMethods()) {
                if (!m.getName().equals(name) || m.getParameterTypes().length != args.length) continue;
                try {
                    return m.invoke(client, args);
                } catch (IllegalArgumentException e) {
                    // Another one of that name.
                }
            }
            throw new NoSuchMethodException(name);
        }

        boolean fits(DisplayMetrics display) throws Exception {
            return width == display.widthPixels && height == display.heightPixels && turn == (Integer) call("getPhyRotation");
        }

        private Rect toPanel(Rect r) {
            return turn == 0 ? r : new Rect(width - r.right, height - r.bottom, width - r.left, height - r.top);
        }

        /** To draw on, until {@link Canvas#restore()}. */
        Canvas canvas() throws Exception {
            Canvas canvas = (Canvas) getCanvas.invoke(client);
            canvas.save();
            if (turn == 180) canvas.rotate(180, width / 2f, height / 2f);
            return canvas;
        }

        /** The bytes that the driver takes for the mask of an area. */
        int mask(Rect area) {
            Rect r = toPanel(area);
            return ((r.right + 8 & ~7) - (r.left & ~7)) * (r.height() + 1);
        }

        /** Refreshes an area and waits until the service has it, since two that wait would be joined. */
        void refresh(Rect area, int mode) throws Exception {
            if (mode == PEN && mask(area) > MASK) throw new IllegalArgumentException("Too large for the pen's mode: " + area);
            waitUntilFetched();
            inValidate.invoke(client, toPanel(area), mode);
            waitUntilFetched();
        }

        private void waitUntilFetched() throws Exception {
            for (long end = SystemClock.uptimeMillis() + 5000; !(Boolean) isIdle.invoke(client); Thread.sleep(1))
                if (SystemClock.uptimeMillis() > end) throw new IllegalStateException("The pen's service does not answer");
        }

        void close() {
            try {
                call("disconnect");
            } catch (Exception e) {
                Log.w(LOG_TAG, "The pen's service was left without a word", e);
            }
        }
    }

}
