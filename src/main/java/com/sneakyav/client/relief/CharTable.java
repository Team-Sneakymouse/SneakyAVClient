package com.sneakyav.client.relief;

import java.util.Arrays;

/**
 * Something for each character, in blocks of 256, with room only from the first block that holds something to the last.
 * Minecraft's own table has room for all 4352 blocks of Unicode in every image of a font (17 KB), and most hold a few
 * characters.
 */
public final class CharTable {
    /** Takes a character and what it has. */
    public interface Each {
        void accept(int character, Object value);
    }

    private static final Object[][] NONE = new Object[0][];
    private int first;
    private Object[][] blocks = NONE;

    public Object get(int character) {
        int at = (character >> 8) - first;
        Object[] block = at >= 0 && at < blocks.length ? blocks[at] : null;
        return block == null ? null : block[character & 255];
    }

    /** Returns what was there. */
    public Object put(int character, Object value) {
        int index = character >> 8;
        if (blocks.length == 0) {
            first = index;
            blocks = new Object[1][];
        } else if (index < first) {
            Object[][] wider = new Object[first + blocks.length - index][];
            System.arraycopy(blocks, 0, wider, first - index, blocks.length);
            blocks = wider;
            first = index;
        } else if (index >= first + blocks.length) {
            blocks = Arrays.copyOf(blocks, index - first + 1);
        }
        Object[] block = blocks[index - first];
        if (block == null) block = blocks[index - first] = new Object[256];
        Object before = block[character & 255];
        block[character & 255] = value;
        return before;
    }

    public void clear() {
        blocks = NONE;
    }

    /** In order of the characters. */
    public void forEach(Each each) {
        for (int i = 0; i < blocks.length; i++) {
            if (blocks[i] == null) continue;
            for (int j = 0; j < 256; j++) if (blocks[i][j] != null) each.accept(first + i << 8 | j, blocks[i][j]);
        }
    }

    /** How many blocks there is room for. */
    int width() {
        return blocks.length;
    }
}
