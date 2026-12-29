package com.sneakyav.client.relief;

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

    /** The blocks from number {@code first} on. Changed as one, so whoever reads meanwhile sees the old or the new. */
    private record Blocks(int first, Object[][] of) {
        Object[] get(int index) {
            int at = index - first;
            return at >= 0 && at < of.length ? of[at] : null;
        }
    }

    private static final Blocks NONE = new Blocks(0, new Object[0][]);
    private volatile Blocks blocks = NONE;

    public Object get(int character) {
        Object[] block = blocks.get(character >> 8);
        return block == null ? null : block[character & 255];
    }

    /** Returns what was there. */
    public Object put(int character, Object value) {
        int index = character >> 8;
        Object[] block = blocks.get(index);
        if (block == null) blocks = with(blocks, index, block = new Object[256]);
        Object before = block[character & 255];
        block[character & 255] = value;
        return before;
    }

    private static Blocks with(Blocks old, int index, Object[] block) {
        if (old == NONE) return new Blocks(index, new Object[][] {block});
        int first = Math.min(old.first, index), end = Math.max(old.first + old.of.length, index + 1);
        Object[][] wider = new Object[end - first][];
        System.arraycopy(old.of, 0, wider, old.first - first, old.of.length);
        wider[index - first] = block;
        return new Blocks(first, wider);
    }

    public void clear() {
        blocks = NONE;
    }

    /** In order of the characters. */
    public void forEach(Each each) {
        Blocks now = blocks;
        for (int i = 0; i < now.of.length; i++) {
            if (now.of[i] == null) continue;
            for (int j = 0; j < 256; j++) if (now.of[i][j] != null) each.accept(now.first + i << 8 | j, now.of[i][j]);
        }
    }

    /** How many blocks there is room for. */
    int width() {
        return blocks.of.length;
    }
}
