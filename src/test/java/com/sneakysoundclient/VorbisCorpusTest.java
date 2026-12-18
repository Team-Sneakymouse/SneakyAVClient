package com.sneakysoundclient;

import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Every vanilla Ogg (music, records, sounds) in the local Loom asset cache passes the header checks. The server runs the
 * same corpus through its copy. Needs the cache: on a machine without it this is skipped, which shows nothing.
 */
class VorbisCorpusTest {

    @Test
    void everyVanillaOggPassesTheHeaderChecks() throws Exception {
        Path assets = Path.of(System.getProperty("user.home"), ".gradle/caches/fabric-loom/assets");
        Path index = assets.resolve("indexes/26.4-36.json");
        assumeTrue(Files.isRegularFile(index), "no Loom asset cache here");
        Matcher m = Pattern.compile("\"([^\"]+\\.ogg)\": \\{\"hash\": \"([0-9a-f]{40})\"").matcher(Files.readString(index));
        List<String> failed = new ArrayList<>();
        int checked = 0;
        long most = 0;
        while (m.find()) {
            Path file = assets.resolve("objects").resolve(m.group(2).substring(0, 2)).resolve(m.group(2));
            if (!Files.isRegularFile(file)) continue;
            try {
                most = Math.max(most, headers(Files.readAllBytes(file)));
                checked++;
            } catch (Exception e) {
                failed.add(m.group(1) + ": " + e.getMessage());
            }
        }
        assertTrue(checked > 1000, checked + " checked");
        assertEquals(List.of(), failed);
        assertTrue(most < AudioDecoder.MAX_SETUP_BYTES / 10, "largest tables " + most + " bytes");
    }

    /** Runs the three header packets through the checks; the setup's estimated tables, in bytes. */
    static long headers(byte[] bytes) throws Exception {
        SyncState sync = new SyncState();
        sync.init();
        int at = sync.buffer(bytes.length);
        System.arraycopy(bytes, 0, sync.data, at, bytes.length);
        sync.wrote(bytes.length);
        StreamState stream = null;
        Page page = new Page();
        Packet packet = new Packet();
        int headers = 0;
        long most = 0;
        AudioDecoder.Ident ident = null;
        while (headers < 3 && sync.pageout(page) == 1) {
            if (stream == null) {
                stream = new StreamState();
                stream.init(page.serialno());
            }
            stream.pagein(page);
            while (headers < 3 && stream.packetout(packet) == 1) {
                if (headers++ == 0) ident = AudioDecoder.Ident.of(packet);
                AudioDecoder.checkComment(packet);
                most = Math.max(most, AudioDecoder.checkSetup(packet, ident));
            }
        }
        if (headers < 3) throw new IllegalStateException("only " + headers + " headers");
        return most;
    }
}
