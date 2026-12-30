package com.termux.terminal;

/** What a line shows, as one number for each cell: its text, its style and the cursor. */
public final class CellHash {

    private CellHash() {
    }

    /**
     * @param row          the line, counted from the top of the screen; lines of the history are negative.
     * @param cursorColumn where the cursor is drawn in this line, or -1.
     * @param seed         stands for all that changes every cell, such as the colours.
     * @param out          the result, as long as the terminal has columns.
     */
    public static void of(TerminalEmulator emulator, int row, int cursorColumn, long seed, long[] out) {
        TerminalBuffer screen = emulator.getScreen();
        TerminalRow line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
        char[] text = line.mText;
        int used = line.getSpaceUsed(), i = 0, column = 0;
        while (column < out.length && i < used) {
            int codePoint = Character.codePointAt(text, i, used);
            i += Character.charCount(codePoint);
            long hash = (seed ^ codePoint) * 0x9E3779B97F4A7C15L + line.getStyle(column);
            // Combining characters belong to the one before.
            while (i < used) {
                int next = Character.codePointAt(text, i, used);
                if (WcWidth.width(next) > 0) break;
                hash = hash * 1000003 + next;
                i += Character.charCount(next);
            }
            hash ^= hash >>> 29;
            for (int n = Math.max(1, WcWidth.width(codePoint)); n > 0 && column < out.length; n--, column++) out[column] = column == cursorColumn ? ~hash : hash;
        }
        for (; column < out.length; column++) out[column] = column == cursorColumn ? ~seed : seed;
    }

}
