package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;

/**
 * PUSH flow control, the client's side (VideoMessage MARK/ACK): the SEGMENT data bytes that have reached us since the
 * server's MARK, with the tag of the last chunk, acked about every {@link VideoMessage#ACK_EVERY} bytes, at the end of
 * each segment and within {@link VideoMessage#ACK_WITHIN_MS} ms of any bytes not acked yet ({@link #due}, from the
 * client tick). Every chunk counts, for any screen, kept or dropped: the count belongs to the connection, not to
 * screens, and starts again only at a new MARK (or a new connection). Client thread only.
 */
public final class PushAcks {
    /** {@link #due} acks bytes this old: the client tick (50 ms) then stays within ACK_WITHIN_MS. */
    static final long FLUSH_NANOS = (VideoMessage.ACK_WITHIN_MS - 60) * 1_000_000L;

    private long epoch, received, acked, lastTag, unackedSince;
    private boolean marked;

    /** MARK: count from zero under {@code newEpoch}; the ACK to send at once. */
    public VideoMessage.Ack mark(long newEpoch) {
        marked = true;
        epoch = lastTag = newEpoch;
        received = acked = 0;
        return new VideoMessage.Ack(epoch, 0, epoch);
    }

    /** A SEGMENT arrived ({@code now}: nanos): the ACK to send now, or null. */
    public VideoMessage.Ack chunk(VideoMessage.Segment s, long now) {
        if (!marked || s.data().length == 0) return null; // the server never sends an empty chunk
        if (received == acked) unackedSince = now;
        received += s.data().length;
        lastTag = s.tag();
        boolean segmentDone = s.total() >= 0 && (long) s.offset() + s.data().length >= s.total();
        return received - acked >= VideoMessage.ACK_EVERY || segmentDone ? flush() : null;
    }

    /** Client tick: the ACK for bytes waiting about {@link VideoMessage#ACK_WITHIN_MS} ms, or null. */
    public VideoMessage.Ack due(long now) {
        return marked && received > acked && now - unackedSince >= FLUSH_NANOS ? flush() : null;
    }

    private VideoMessage.Ack flush() {
        acked = received;
        return new VideoMessage.Ack(epoch, received, lastTag);
    }

    /** The connection ended: nothing is acked until the next MARK. */
    public void disconnected() {
        marked = false;
        received = acked = 0;
    }
}
