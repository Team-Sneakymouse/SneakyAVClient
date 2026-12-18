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

    @Test
    void theEstimateIsAtLeastWhatJOrbisAllocatesToSetUpAStream() throws Exception {
        // the copies shape at sizes JOrbis can set up (1, 16 and 22 copies of a 79,507-entry residue look, the last
        // near the limit), and a real file
        List<String> files = List.of("/copies-1x1.ogg", "/copies-4x4.ogg", "/copies-11x2.ogg", "/tone-44k-stereo.ogg");
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        // JOrbis's classes load (and fill their static tables) once, not per stream: not counted
        setUp(info(read("/tone-44k-stereo.ogg")));
        List<String> seen = new ArrayList<>();
        List<String> under = new ArrayList<>();
        for (String name : files) {
            byte[] data = read(name);
            long estimate = headers(data);
            com.jcraft.jorbis.Info info = info(data);
            long id = Thread.currentThread().threadId();
            long before = threads.getThreadAllocatedBytes(id);
            setUp(info);
            long allocated = threads.getThreadAllocatedBytes(id) - before;
            seen.add(name + ": estimated " + estimate + " bytes, JOrbis allocated " + allocated);
            if (estimate < allocated) under.add(seen.getLast());
            assertTrue(estimate < AudioDecoder.MAX_SETUP_BYTES, name + ": " + estimate);
        }
        assertEquals(List.of(), under, seen.toString());
    }

    private byte[] read(String name) throws Exception {
        try (var in = getClass().getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }

    private static void setUp(com.jcraft.jorbis.Info info) {
        com.jcraft.jorbis.DspState dsp = new com.jcraft.jorbis.DspState();
        dsp.synthesis_init(info);
        new com.jcraft.jorbis.Block(dsp).init(dsp);
    }

    /** The stream's Info, its three headers read by JOrbis. */
    private static com.jcraft.jorbis.Info info(byte[] bytes) {
        SyncState sync = new SyncState();
        sync.init();
        int at = sync.buffer(bytes.length);
        System.arraycopy(bytes, 0, sync.data, at, bytes.length);
        sync.wrote(bytes.length);
        com.jcraft.jorbis.Info info = new com.jcraft.jorbis.Info();
        info.init();
        com.jcraft.jorbis.Comment comment = new com.jcraft.jorbis.Comment();
        comment.init();
        StreamState stream = null;
        Page page = new Page();
        Packet packet = new Packet();
        int headers = 0;
        while (headers < 3 && sync.pageout(page) == 1) {
            if (stream == null) {
                stream = new StreamState();
                stream.init(page.serialno());
            }
            stream.pagein(page);
            while (headers < 3 && stream.packetout(packet) == 1) {
                if (info.synthesis_headerin(comment, packet) < 0) throw new IllegalStateException("header " + headers);
                headers++;
            }
        }
        return info;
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
