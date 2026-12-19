package com.sneakyav.client.audio;

import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

/**
 * Decodes a cached ogg/wav to 48 kHz mono 16-bit PCM, streaming: the file is read a few KiB at a time, and each block
 * is downmixed, resampled and stored as it comes, so nothing but the result ({@link Pcm}, within its budget) grows
 * with the track. Files over {@link #MAX_SECONDS} long, or with a sample rate or channel count outside what real audio
 * uses, are turned down as soon as that's known. {@code cancelled} is checked as it goes.
 */
public final class AudioDecoder {

    public static final int RATE = 48_000;
    /*
     * What this mod plays: the protocol's limits. The server's Playable has the same four values and refuses other files
     * too, so it never offers one this would refuse; they change together, with the protocol.
     */
    /** The longest track (the server's audio.max-seconds may be lower, never higher). */
    static final int MAX_SECONDS = 600;
    static final int MIN_RATE = 8_000;
    static final int MAX_RATE = 192_000;
    static final int MAX_CHANNELS = 8;
    private static final int READ = 4096;

    /** Takes the 48 kHz samples as they're decoded; either method may throw to end the decode. */
    interface Sink extends Resampler.Out {
        /** Called for every page or read, sound or not: the place to stop if nobody wants it any more. */
        void check();

        /** Called before making tables that take {@code bytes}, held until the decode ends. */
        default void reserve(long bytes) throws IOException {
        }

        /** The biggest audio packet it takes. */
        default long maxPacketBytes() {
            return MAX_PACKET_BYTES;
        }
    }

    static Pcm decode(Path file) throws IOException {
        return decode(file, MAX_SECONDS, () -> false);
    }

    static Pcm decode(Path file, int maxSeconds, BooleanSupplier cancelled) throws IOException {
        Pcm.Builder out = new Pcm.Builder(cancelled);
        try {
            decode(file, maxSeconds, out);
            if (out.length() == 0) throw new IOException("no audio in it");
            return out.finish();
        } finally {
            out.abandon(); // does nothing once finished
        }
    }

    /** Decodes into {@code out} from the start, with the same limits and checks whatever takes it. */
    static void decode(Path file, int maxSeconds, Sink out) throws IOException {
        try (FileChannel open = FileChannel.open(file)) {
            decode(open, maxSeconds, out);
        }
    }

    /** As above, from the start of a file that's open and stays open. */
    static void decode(FileChannel file, int maxSeconds, Sink out) throws IOException {
        InputStream in = new BufferedInputStream(Channels.newInputStream(file.position(0)));
        // by what the bytes are, not the name they were stored under: an OFFER's extension is the server's word
        in.mark(12);
        byte[] magic = in.readNBytes(12);
        in.reset();
        if (magic.length == 12 && ascii(magic, 0, "OggS")) decodeOgg(in, maxSeconds, out);
        else if (magic.length == 12 && ascii(magic, 0, "RIFF") && ascii(magic, 8, "WAVE")) decodeWav(in, file.size(), maxSeconds, out);
        else throw new IOException("not an Ogg or WAV file");
    }

    private static void check(int channels, float rate) throws IOException {
        if (channels < 1 || channels > MAX_CHANNELS) throw new IOException(channels + " channels");
        if (!(rate >= MIN_RATE && rate <= MAX_RATE)) throw new IOException("sample rate " + rate);
    }

    /** Mono samples at the file's rate, in blocks: resampled to 48 kHz on the way into {@code out}. */
    private static final class Mono {
        private final Resampler resampler;
        private final Sink out;
        private final long maxFrames;
        private final int maxSeconds;
        private long frames;

        Mono(int rate, int maxSeconds, Sink out) throws IOException {
            if (rate != RATE) out.reserve(Resampler.bytes(rate, RATE));
            this.resampler = rate == RATE ? null : new Resampler(rate, RATE, out::check);
            this.out = out;
            this.maxFrames = (long) maxSeconds * rate;
            this.maxSeconds = maxSeconds;
        }

        void push(float[] block, int length) throws IOException {
            frames += length;
            if (frames > maxFrames) throw new IOException("longer than " + maxSeconds + " s");
            if (resampler == null) {
                for (int i = 0; i < length; i++) out.put(block[i]);
            } else {
                resampler.push(block, length, out);
            }
        }

        void finish() throws IOException {
            if (resampler != null) resampler.finish(out);
        }
    }

    /**
     * Ogg Vorbis through JOrbis, the same pure-Java decoder the server uses. Not stb_vorbis: Minecraft's LWJGL allocates
     * its output on a different heap than LibCStdlib.free releases, which corrupted the native heap and crashed the game.
     */
    private static void decodeOgg(InputStream in, int maxSeconds, Sink pcmOut) throws IOException {
        SyncState sync = new SyncState();
        sync.init();
        StreamState stream = new StreamState();
        Page page = new Page();
        Packet packet = new Packet();
        Info info = new Info();
        info.init();
        Comment comment = new Comment();
        comment.init();
        DspState dsp = new DspState();
        Block block = new Block(dsp);
        try {
            if (!feed(sync, in) || sync.pageout(page) != 1) throw new IOException("not an Ogg file");
            int serial = page.serialno();
            stream.init(serial);
            if (stream.pagein(page) < 0 || stream.packetout(packet) != 1) throw new IOException("broken Ogg header");
            Ident ident = Ident.of(packet);
            if (ident == null || info.synthesis_headerin(comment, packet) < 0) throw new IOException("not an Ogg Vorbis file");
            check(info.channels, info.rate);
            int headers = 1;
            long headerBytes = READ;
            int last = number(page);
            boolean skipping = false; // inside a comment header of many pages
            while (headers < 3) {
                pcmOut.check();
                int result = sync.pageout(page);
                if (result == 0) {
                    // a header packet is assembled whole before it's checked: bound what that can take
                    if ((headerBytes += READ) > MAX_HEADER_BYTES) throw new IOException("Vorbis headers too big");
                    if (!skipping) pcmOut.reserve(READ);
                    if (!feed(sync, in)) throw new IOException("Ogg file ends inside its headers");
                } else if (result == 1) {
                    if (page.serialno() != serial) continue;
                    int number = number(page);
                    boolean follows = number == last + 1;
                    last = number;
                    // cover art in the comments: those pages are passed over, not put together
                    if (headers == 1 && (skipping ? continued(page) : !continued(page) && isComment(page.body_base, page.body, page.body_len))
                            && !endsPacket(page)) {
                        if (!follows) throw new IOException("broken Vorbis header"); // one is missing, or was damaged
                        skipping = true;
                        continue;
                    }
                    if (skipping) {
                        if (!follows || !continued(page)) throw new IOException("broken Vorbis header");
                        skipping = false;
                        stream.reset(); // so it leaves out the end of what it hasn't seen the start of
                        if (info.synthesis_headerin(comment, NO_COMMENTS.get()) < 0) throw new IOException("broken Vorbis header");
                        headers++;
                    }
                    stream.pagein(page);
                    while (headers < 3) {
                        int r = stream.packetout(packet);
                        if (r == 0) break;
                        if (r < 0) throw new IOException("broken Vorbis header");
                        pcmOut.reserve(checkSetup(packet, ident)); // any header packet that says it's the setup
                        boolean comments = isComment(packet.packet_base, packet.packet, packet.bytes);
                        if (info.synthesis_headerin(comment, comments ? NO_COMMENTS.get() : packet) < 0) throw new IOException("broken Vorbis header");
                        headers++;
                    }
                }
            }
            int channels = info.channels;
            Mono mono = new Mono(info.rate, maxSeconds, pcmOut);
            dsp.synthesis_init(info);
            block.init(dsp);
            float[][][] pcm = new float[1][][];
            int[] index = new int[channels];
            float[] mixed = new float[READ];
            boolean ended = false;
            long pending = 0;
            long maxPacket = pcmOut.maxPacketBytes();
            pcmOut.reserve(maxPacket + 2 * MAX_PAGE_BODY); // the packet, the page it ends on and the one being read
            while (!ended) {
                pcmOut.check();
                int result = sync.pageout(page);
                if (result == 0) {
                    if (!feed(sync, in)) ended = true;
                } else if (result == 1) {
                    if (page.serialno() != serial) continue; // another stream's, in the same file
                    // JOrbis assembles a packet whole, however many pages it spans: bound what one can take. The last
                    // page may also hold the start of the next packet, so one page more is allowed here; the packet
                    // itself is held to the limit exactly once it's out.
                    if ((pending += page.body_len) > maxPacket + MAX_PAGE_BODY) throw new IOException("Vorbis packet too big");
                    stream.pagein(page);
                    while (true) {
                        int r = stream.packetout(packet);
                        if (r == 0) break;
                        pending = 0;
                        if (r < 0) continue; // a gap in the data: carry on from the next good packet
                        // the page count above misses up to a page that started this packet: the packet itself too
                        if (packet.bytes > maxPacket) throw new IOException("Vorbis packet too big");
                        if (block.synthesis(packet) == 0) dsp.synthesis_blockin(block);
                        int samples;
                        while ((samples = dsp.synthesis_pcmout(pcm, index)) > 0) {
                            int n = Math.min(samples, mixed.length);
                            for (int i = 0; i < n; i++) {
                                float sum = 0;
                                for (int c = 0; c < channels; c++) sum += pcm[0][c][index[c] + i];
                                mixed[i] = Math.max(-32768f, Math.min(32767f, sum / channels * 32767f));
                            }
                            mono.push(mixed, n);
                            dsp.synthesis_read(n);
                        }
                    }
                    if (page.eos() != 0) ended = true;
                }
            }
            mono.finish();
        } finally {
            stream.clear();
            block.clear();
            dsp.clear();
            info.clear();
            sync.clear();
        }
    }

    private static boolean feed(SyncState sync, InputStream in) throws IOException {
        int at = sync.buffer(READ);
        int n = in.read(sync.data, at, READ);
        if (n <= 0) return false;
        sync.wrote(n);
        return true;
    }

    /** What JOrbis is given for any comment header: it would copy every comment, cover art and all, and nothing reads them. */
    private static final java.util.function.Supplier<Packet> NO_COMMENTS = () -> {
        byte[] data = {3, 'v', 'o', 'r', 'b', 'i', 's', 0, 0, 0, 0, 0, 0, 0, 0, 1}; // no vendor, no comments, the framing bit
        Packet packet = new Packet();
        packet.packet_base = data;
        packet.bytes = data.length;
        return packet;
    };

    private static boolean isComment(byte[] data, int at, int length) {
        return length >= 7 && data[at] == 3 && ascii(data, at + 1, "vorbis");
    }

    private static int number(Page page) {
        byte[] b = page.header_base;
        int at = page.header + 18;
        return b[at] & 255 | (b[at + 1] & 255) << 8 | (b[at + 2] & 255) << 16 | (b[at + 3] & 255) << 24;
    }

    /** Whether a page starts in the middle of a packet. */
    private static boolean continued(Page page) {
        return (page.header_base[page.header + 5] & 1) != 0;
    }

    /** Whether a packet ends on a page: one of its segments isn't full. */
    private static boolean endsPacket(Page page) {
        int segments = page.header_base[page.header + 26] & 255;
        for (int i = 0; i < segments; i++) if (page.header_base[page.header + 27 + i] != -1) return true;
        return false;
    }

    /** All three Vorbis headers together: room for cover art in the comments, not for a header that eats memory. */
    static final long MAX_HEADER_BYTES = 8L << 20;
    /** One audio packet, as on the server: real ones are a few kilobytes. */
    static final long MAX_PACKET_BYTES = 1L << 20;
    /** The most an Ogg page can carry: 255 segments of 255 bytes. */
    private static final int MAX_PAGE_BODY = 255 * 255;
    /** Floor 1 points JOrbis has room for (VIF_POSIT). */
    static final int MAX_FLOOR1_POSTS = 63;
    /** All the tables JOrbis's synthesis_init makes for a stream, estimated: real files take well under a megabyte. */
    static final long MAX_SETUP_BYTES = 64L << 20;
    /** A java object's header and a few fields. */
    private static final long OBJECT = 32;
    /**
     * The small things JOrbis makes for any stream (its states, window holders, a packet buffer): under 10 KB measured,
     * with room to spare. VorbisCorpusTest checks the estimate against what JOrbis really allocates.
     */
    private static final long SMALL_OBJECTS = 32L * 1024;
    /** DspState's output buffer, samples a channel (pcm_storage), whatever the block size. */
    private static final long DSP_PCM_SAMPLES = 8192;
    /** Floor 1's look: a handful of arrays of VIF_POSIT + 2. */
    private static final long FLOOR1_LOOK_BYTES = 8 * ((16 + 4 * 65 + 7) & ~7L) + OBJECT;
    /** What JOrbis may allocate for a setup header's codebooks, in 4-byte values: tens of MB at most. */
    static final long MAX_BOOK_VALUES = 8L << 20;
    /** Residue classification tables (classifications to the classbook's dimensions). */
    static final long MAX_RESIDUE_PARTVALS = 1L << 18;
    /** A residue's range: Vorbis blocks are at most 8192 samples, so its half is 4096. */
    static final int MAX_RESIDUE_END = 1 << 16;

    /**
     * The Vorbis setup header's table sizes, checked before JOrbis allocates what they say (Vorbis I spec 4.2.4): a few
     * kilobytes of header can ask for gigabytes of codebooks or residue tables, or loop for ever. Reads the codebooks,
     * time transforms, floors, residues, mappings and modes, and turns down a file whose codebooks would take more
     * than {@link #MAX_BOOK_VALUES} values, whose floor 1 has more than {@link #MAX_FLOOR1_POSTS} points, whose one
     * residue table would have more than {@link #MAX_RESIDUE_PARTVALS} entries, whose tables all together (each mode
     * gets its own copy of its mapping's floors and residues) would take more than {@link #MAX_SETUP_BYTES}, or whose
     * header doesn't add up. [ident] is the stream's identification header. Returns that estimate in bytes (0 for any
     * other packet).
     */
    static long checkSetup(Packet packet, Ident ident) throws IOException {
        if (packet.bytes < 7 || packet.packet_base[packet.packet] != 5) return 0; // not the setup header
        Bits in = new Bits(packet.packet_base, packet.packet + 7, packet.bytes - 7);
        int books = in.read(8) + 1;
        int[] dims = new int[books];
        long values = 0;
        // what JOrbis 0.0.17 makes for the books: StaticCodeBook.unpack's lengths and quantized values, then
        // CodeBook.init_decode's unpacked vectors, decode tree (ptr0, ptr1: 2 * entries each), codewords (make_words)
        // and fast lookup tables (tab, tabl: 2^max(5, ilog(entries) - 4) each)
        long bookBytes = ints(books);
        for (int b = 0; b < books; b++) {
            if (in.read(24) != 0x564342) throw new IOException("broken Vorbis codebook");
            int dim = in.read(16);
            long entries = in.read(24);
            // JOrbis steps through vectors dim at a time (residues, floor 0, lookups): dim 0 would never end
            if (dim == 0) throw new IOException("broken Vorbis codebook");
            dims[b] = dim;
            values += entries * 4; // lengths, codewords, the decode tree
            if (values > MAX_BOOK_VALUES) throw new IOException("Vorbis codebooks too big");
            int tabn = Math.max(5, ilog(entries) - 4);
            bookBytes += ints(entries) + 2 * ints(2 * entries) + ints(entries) + ints(33) + 2 * ints(1L << tabn) + 3 * OBJECT;
            if (in.read(1) == 1) { // ordered: runs of entries of each length
                in.read(5);
                long entry = 0;
                while (entry < entries) {
                    entry += in.read(ilog(entries - entry));
                    if (entry > entries) throw new IOException("broken Vorbis codebook");
                }
            } else {
                boolean sparse = in.read(1) == 1;
                for (long e = 0; e < entries; e++) {
                    if (!sparse || in.read(1) == 1) in.read(5);
                }
            }
            int lookup = in.read(4);
            if (lookup == 1 || lookup == 2) {
                // JOrbis works out lookup 1's values with int powers in a loop: (vals+1)^dim past an int can
                // overflow into one that never ends
                if (lookup == 1 && Math.pow(lookup1Values(entries, dim) + 1, dim) > Integer.MAX_VALUE) {
                    throw new IOException("broken Vorbis codebook");
                }
                in.skip(64);
                int bits = in.read(4) + 1;
                in.read(1);
                long quantvals = lookup == 1 ? lookup1Values(entries, dim) : entries * dim;
                values += quantvals + entries * dim; // and JOrbis unpacks every entry's vector
                if (values > MAX_BOOK_VALUES) throw new IOException("Vorbis codebooks too big");
                bookBytes += ints(quantvals) + ints(entries * dim);
                in.skip(quantvals * bits); // they're in the packet
            } else if (lookup != 0) {
                throw new IOException("broken Vorbis codebook");
            }
        }
        int times = in.read(6) + 1;
        for (int i = 0; i < times; i++) if (in.read(16) != 0) throw new IOException("broken Vorbis setup");
        int floors = in.read(6) + 1;
        // what each floor's look takes, for a short (index 0) and a long block: JOrbis makes one per mode and submap
        long[][] floorBytes = new long[floors][2];
        for (int i = 0; i < floors; i++) {
            int type = in.read(16);
            if (type == 0) {
                in.read(8); // order
                in.read(16); // rate
                int barkmap = in.read(16); // its FFT is 2 * barkmap
                in.read(6);
                in.read(8);
                in.skip(8L * (in.read(4) + 1));
                for (int f = 0; f < 2; f++) {
                    floorBytes[i][f] = ints(ident.blocksize(f) / 2) + ints(3L * 2 * barkmap) + ints(32) + OBJECT;
                }
            } else if (type == 1) {
                floorBytes[i][0] = floorBytes[i][1] = FLOOR1_LOOK_BYTES;
                int partitions = in.read(5);
                int[] classOf = new int[partitions];
                int maxClass = -1;
                for (int p = 0; p < partitions; p++) maxClass = Math.max(maxClass, classOf[p] = in.read(4));
                int[] classDims = new int[maxClass + 1];
                for (int c = 0; c <= maxClass; c++) {
                    classDims[c] = in.read(3) + 1;
                    int subclasses = in.read(2);
                    if (subclasses != 0) in.read(8);
                    in.skip(8L << subclasses);
                }
                in.read(2);
                int rangeBits = in.read(4);
                int posts = 0;
                for (int p = 0; p < partitions; p++) {
                    posts += classDims[classOf[p]];
                    in.skip((long) rangeBits * classDims[classOf[p]]);
                }
                if (posts > MAX_FLOOR1_POSTS) throw new IOException("broken Vorbis floor");
            } else {
                throw new IOException("broken Vorbis floor");
            }
        }
        int residues = in.read(6) + 1;
        long[] residueBytes = new long[residues];
        for (int i = 0; i < residues; i++) {
            if (in.read(16) > 2) throw new IOException("broken Vorbis residue");
            int begin = in.read(24);
            int end = in.read(24);
            int partitionSize = in.read(24) + 1;
            int classifications = in.read(6) + 1;
            int classbook = in.read(8);
            if (classbook >= books || end < begin || end > MAX_RESIDUE_END) throw new IOException("broken Vorbis residue");
            double partvals = Math.pow(classifications, dims[classbook]);
            if (partvals * Math.max(1, dims[classbook]) > MAX_RESIDUE_PARTVALS) throw new IOException("Vorbis residue tables too big");
            // its look: a decode map of partvals int[dim] arrays, and the stage books of each classification
            residueBytes[i] = ints((long) partvals) + (long) partvals * ints(dims[classbook])
                    + ints(classifications) + classifications * ints(8) + OBJECT;
            int stages = 0;
            for (int c = 0; c < classifications; c++) {
                int cascade = in.read(3);
                if (in.read(1) == 1) cascade |= in.read(5) << 3;
                stages += Integer.bitCount(cascade);
            }
            in.skip(8L * stages);
        }
        int mappings = in.read(6) + 1;
        int[][] submapFloors = new int[mappings][];
        int[][] submapResidues = new int[mappings][];
        // the width JOrbis reads coupling channels in (its Util.ilog2: floor(log2(channels))), not the spec's
        // ilog(channels - 1): they differ for 3, 5, 6 and 7 channels, and this must read the header as JOrbis will
        int channelBits = 31 - Integer.numberOfLeadingZeros(ident.channels());
        for (int i = 0; i < mappings; i++) {
            if (in.read(16) != 0) throw new IOException("broken Vorbis mapping");
            int submaps = in.read(1) == 1 ? in.read(4) + 1 : 1;
            if (in.read(1) == 1) {
                int steps = in.read(8) + 1;
                for (int c = 0; c < steps; c++) {
                    int magnitude = in.read(channelBits);
                    int angle = in.read(channelBits);
                    if (magnitude == angle || magnitude >= ident.channels() || angle >= ident.channels()) {
                        throw new IOException("broken Vorbis mapping");
                    }
                }
            }
            if (in.read(2) != 0) throw new IOException("broken Vorbis mapping");
            if (submaps > 1) {
                for (int c = 0; c < ident.channels(); c++) if (in.read(4) >= submaps) throw new IOException("broken Vorbis mapping");
            }
            submapFloors[i] = new int[submaps];
            submapResidues[i] = new int[submaps];
            for (int m = 0; m < submaps; m++) {
                in.read(8); // time
                if ((submapFloors[i][m] = in.read(8)) >= floors) throw new IOException("broken Vorbis mapping");
                if ((submapResidues[i][m] = in.read(8)) >= residues) throw new IOException("broken Vorbis mapping");
            }
        }
        // Everything synthesis_init will take, in one sum: the codebooks, every mode's own copy of its mapping's floor
        // and residue looks (a few hundred modes and submaps can repeat a table that passed on its own a thousand
        // times), and the per-channel and per-block buffers.
        long bytes = bookBytes + SMALL_OBJECTS;
        long shortBlock = ident.blocksize(0);
        long longBlock = ident.blocksize(1);
        // DspState.init: an MDCT for each block size (bit reversal n/4, trig n + n/4), the windows (one short, four
        // long), and 8192 samples of output a channel whatever the block size; Block's own samples, a long block a channel
        for (long n : new long[] {shortBlock, longBlock}) bytes += ints(n / 4) + ints(n + n / 4) + 2 * OBJECT;
        bytes += ints(shortBlock) + 4 * ints(longBlock) + 8 * ints(2);
        bytes += ident.channels() * (ints(DSP_PCM_SAMPLES) + ints(longBlock)) + 2 * ints(ident.channels()) + 4 * OBJECT;
        int modes = in.read(6) + 1;
        for (int i = 0; i < modes; i++) {
            int blockflag = in.read(1);
            in.read(16); // window type
            in.read(16); // transform type
            int mapping = in.read(8);
            if (mapping >= mappings) throw new IOException("broken Vorbis mode");
            // Mapping0.look: the look, and six arrays of one per submap
            bytes += 2 * OBJECT + 6 * ints(submapFloors[mapping].length);
            for (int m = 0; m < submapFloors[mapping].length; m++) {
                bytes += floorBytes[submapFloors[mapping][m]][blockflag] + residueBytes[submapResidues[mapping][m]];
            }
            if (bytes > MAX_SETUP_BYTES) throw new IOException("Vorbis tables too big");
        }
        if (bytes > MAX_SETUP_BYTES) throw new IOException("Vorbis tables too big");
        return bytes;
    }

    /** What an int[] (or float[]) of n takes on the heap: a 16-byte header, rounded up to 8 bytes. */
    private static long ints(long n) {
        return (16 + 4 * n + 7) & ~7L;
    }

    /** The identification header: channels and the two block sizes, which size the setup's tables. */
    record Ident(int channels, int blockExp0, int blockExp1) {
        int blocksize(int flag) {
            return 1 << (flag == 0 ? blockExp0 : blockExp1);
        }

        /** The identification header's values, or null if this isn't one; broken ones throw. */
        static Ident of(Packet packet) throws IOException {
            byte[] data = packet.packet_base;
            int at = packet.packet;
            if (packet.bytes < 30 || data[at] != 1) return null;
            int channels = data[at + 11] & 0xFF;
            int exp0 = data[at + 28] & 0x0F;
            int exp1 = (data[at + 28] >> 4) & 0x0F;
            // Vorbis blocks are 64 to 8192 samples, the short no longer than the long
            if (channels == 0 || exp0 < 6 || exp1 > 13 || exp0 > exp1) throw new IOException("broken Vorbis header");
            return new Ident(channels, exp0, exp1);
        }
    }

    /** The Vorbis lookup1_values: the largest r with r^dim <= entries. */
    static long lookup1Values(long entries, int dim) {
        long r = (long) Math.floor(Math.pow(entries, 1.0 / dim));
        while (r > 0 && Math.pow(r, dim) > entries) r--;
        while (Math.pow(r + 1, dim) <= entries) r++;
        return r;
    }

    private static int ilog(long v) {
        return 64 - Long.numberOfLeadingZeros(v);
    }

    /** Vorbis bits, least significant first, within one packet: reading past its end is a broken header. */
    private static final class Bits {
        private final byte[] data;
        private final long end;
        private long at;

        Bits(byte[] data, int from, int length) {
            this.data = data;
            this.at = (long) from * 8;
            this.end = (long) (from + length) * 8;
        }

        int read(int n) throws IOException {
            if (n == 0) return 0;
            if (end - at < n) throw new IOException("Vorbis setup header ends early");
            int v = 0;
            for (int i = 0; i < n; i++, at++) v |= ((data[(int) (at >> 3)] >> (at & 7)) & 1) << i;
            return v;
        }

        void skip(long n) throws IOException {
            if (n < 0 || end - at < n) throw new IOException("Vorbis setup header ends early");
            at += n;
        }
    }

    private static long u32(byte[] data, int at, int end) throws IOException {
        if (at < 0 || end - at < 4) throw new IOException("broken Vorbis comment header");
        return (data[at] & 0xFFL) | (data[at + 1] & 0xFFL) << 8 | (data[at + 2] & 0xFFL) << 16 | (data[at + 3] & 0xFFL) << 24;
    }

    /** PCM WAV's sample formats: format 1, or EXTENSIBLE whose subformat GUID is PCM's. */
    private static final int WAVE_PCM = 1;
    static final int MAX_WAV_CHUNKS = 1024;
    private static final int WAVE_EXTENSIBLE = 0xFFFE;
    /** The PCM subformat GUID after its first two bytes (00000001-0000-0010-8000-00aa00389b71). */
    private static final byte[] PCM_GUID_TAIL = {0, 0, 0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xAA, 0, 0x38, (byte) 0x9B, 0x71};

    /**
     * Uncompressed PCM WAV, read here and never handed to Java Sound: its file readers would take anything they
     * recognise (a MIDI file is synthesized whole) before any limit or cancel could apply. RIFF/WAVE with a PCM fmt
     * chunk (8, 16 or 24 bit) and a data chunk, no longer than the file; anything else is refused.
     */
    private static void decodeWav(InputStream in, long fileBytes, int maxSeconds, Sink out) throws IOException {
        byte[] head = readFully(in, 12);
        if (!ascii(head, 0, "RIFF") || !ascii(head, 8, "WAVE")) throw new IOException("not a WAV file");
        long at = 12;
        int channels = 0;
        int rate = 0;
        int bits = 0;
        int chunks = 0;
        int formats = 0;
        byte[] chunk = new byte[8];
        while (true) {
            // a real file has a handful; the server refuses past the same number
            if (++chunks > MAX_WAV_CHUNKS) throw new IOException("WAV file has more than " + MAX_WAV_CHUNKS + " chunks before its audio");
            if (chunks % 256 == 0) out.check();
            if (fileBytes - at < 8) throw new IOException("WAV file has no data chunk");
            if (in.readNBytes(chunk, 0, 8) < 8) throw new IOException("WAV file ends early");
            at += 8;
            long size = u32(chunk, 4, 8);
            long left = fileBytes - at;
            if (ascii(chunk, 0, "fmt ")) {
                if (formats++ > 0) throw new IOException("WAV file has more than one format chunk"); // as the server
                if (size < 16 || size > 64 || size > left) throw new IOException("broken WAV format chunk");
                byte[] fmt = readFully(in, (int) size);
                at += size;
                int format = u16(fmt, 0);
                channels = u16(fmt, 2);
                rate = (int) Math.min(u32(fmt, 4, 8), Integer.MAX_VALUE);
                int align = u16(fmt, 12);
                bits = u16(fmt, 14);
                if (format == WAVE_EXTENSIBLE) {
                    if (size < 40 || u16(fmt, 24) != WAVE_PCM || !java.util.Arrays.equals(fmt, 26, 40, PCM_GUID_TAIL, 0, 14)) {
                        throw new IOException("WAV that isn't PCM");
                    }
                } else if (format != WAVE_PCM) {
                    throw new IOException("WAV that isn't PCM");
                }
                if (bits != 8 && bits != 16 && bits != 24) throw new IOException(bits + "-bit WAV");
                check(channels, rate);
                if (align != channels * bits / 8) throw new IOException("broken WAV format chunk");
            } else if (ascii(chunk, 0, "data")) {
                if (bits == 0) throw new IOException("WAV data before its format");
                // 0 and 0xFFFFFFFF are what streaming writers leave: to the end of the file, as on the server (the
                // length limit still holds)
                readWavData(in, size == 0 ? left : Math.min(size, left), channels, rate, bits, maxSeconds, out);
                return;
            } else {
                // another chunk (LIST, fact, cue...): skipped, but never past the end of the file
                if (size > left) throw new IOException("broken WAV chunk");
            }
            long skip = (ascii(chunk, 0, "fmt ") ? 0 : size) + (size & 1); // chunks are padded to even sizes
            if (skip > fileBytes - at) throw new IOException("broken WAV chunk");
            in.skipNBytes(skip);
            at += skip;
        }
    }

    private static void readWavData(InputStream in, long bytes, int channels, int rate, int bits, int maxSeconds, Sink out) throws IOException {
        Mono mono = new Mono(rate, maxSeconds, out);
        int sampleBytes = bits / 8;
        int frameBytes = channels * sampleBytes;
        byte[] raw = new byte[READ * frameBytes];
        float[] mixed = new float[READ];
        long left = bytes - bytes % frameBytes;
        while (left > 0) {
            out.check();
            int n = (int) Math.min(raw.length, left);
            int got = in.readNBytes(raw, 0, n);
            int frames = got / frameBytes;
            for (int f = 0; f < frames; f++) {
                float sum = 0;
                for (int c = 0; c < channels; c++) {
                    int i = (f * channels + c) * sampleBytes;
                    sum += switch (sampleBytes) {
                        case 1 -> ((raw[i] & 0xFF) - 128) << 8; // 8-bit WAV is unsigned
                        case 2 -> (short) ((raw[i] & 0xFF) | raw[i + 1] << 8);
                        default -> ((raw[i] & 0xFF) | (raw[i + 1] & 0xFF) << 8 | raw[i + 2] << 16) / 256f;
                    };
                }
                mixed[f] = sum / channels;
            }
            mono.push(mixed, frames);
            if (got < n) break; // the file ended early: what's there plays
            left -= n;
        }
        mono.finish();
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = in.readNBytes(n);
        if (b.length < n) throw new IOException("WAV file ends early");
        return b;
    }

    private static boolean ascii(byte[] b, int at, String s) {
        for (int i = 0; i < s.length(); i++) if (b[at + i] != s.charAt(i)) return false;
        return true;
    }

    private static int u16(byte[] b, int at) {
        return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8;
    }
}
