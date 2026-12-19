package com.sneakyav.client.audio;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The character names the server sends (NAMES), by account. Once it has sent one, they are all there is to show: someone
 * it gives no name may have hidden it, so the tab list isn't asked. No Minecraft classes here, so it can be tested alone.
 */
final class CharacterNames {

    private static final int MOST_PER_MESSAGE = 256, MOST_UNITS = 64, MOST_KEPT = 1024;

    static final CharacterNames LIVE = new CharacterNames();

    private final Map<UUID, String> names = new HashMap<>();
    private boolean sent;

    /** A NAMES after its type byte. One that is wrong anywhere changes nothing. */
    void read(DataInputStream in) throws IOException {
        boolean all = in.readBoolean();
        int count = in.readShort();
        if (count < 0 || count > MOST_PER_MESSAGE) throw new IOException("NAMES with " + count + " names");
        Map<UUID, String> read = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            UUID id = new UUID(in.readLong(), in.readLong());
            String name = in.readUTF();
            if (name.length() > MOST_UNITS) throw new IOException("NAMES with a name of " + name.length());
            if (!plain(name)) throw new IOException("NAMES with a name that isn't plain text");
            read.put(id, name);
        }
        if (in.available() > 0) throw new IOException("NAMES with " + in.available() + " bytes left over");
        put(all, read);
    }

    /** No formatting or control characters, and no spaces at its ends. */
    private static boolean plain(String name) {
        if (name.isEmpty()) return true;
        if (Character.isSpaceChar(name.codePointAt(0)) || Character.isSpaceChar(name.codePointBefore(name.length()))) return false;
        return name.codePoints().noneMatch(c -> c == '\u00A7' || switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        });
    }

    private synchronized void put(boolean all, Map<UUID, String> read) {
        sent = true;
        if (all) names.clear();
        read.forEach((id, name) -> {
            if (name.isEmpty()) names.remove(id);
            else if (names.size() < MOST_KEPT || names.containsKey(id)) names.put(id, name);
        });
    }

    /** That player's character name, empty when they have none to show; null while the server has sent no NAMES. */
    synchronized String of(UUID id) {
        return sent ? names.getOrDefault(id, "") : null;
    }

    /** On disconnect, and on joining. */
    synchronized void clear() {
        names.clear();
        sent = false;
    }
}
