package com.sneakyav.protocol;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Messages on {@value AvProtocol#CORE}: the one handshake every module shares, the clock, and status reports.
 *
 * <pre>
 * c->s HELLO(protocol, modVersion, modules)    the mod is present; vanilla clients never send it
 * s->c WELCOME(protocol, serverVersion, modules) the modules the server turned on for this player
 * c->s PING(clientNanos)  s->c PONG(clientNanos, serverNanos)   clock sync (client keeps the lowest round trip)
 * c->s STATUS(module, subject, key, value)      numbers a module reports (join time, decode cost, errors)
 * s->c RESET()   the server's plugin stopped or started: drop everything it sent and say HELLO again
 * </pre>
 */
public sealed interface CoreMessage {
    int HELLO = 0, WELCOME = 1, PING = 2, PONG = 3, STATUS = 4, RESET = 5;

    byte[] encode();

    /**
     * One module's entry in the handshake: its id ({@code "video"}, later {@code "audio"}), its own protocol version,
     * capability bits and limits whose meaning the module defines.
     */
    record Module(String id, int version, int caps, List<Integer> limits) {
        public Module {
            limits = List.copyOf(limits);
        }

        public boolean has(int cap) {
            return (caps & cap) == cap;
        }

        public int limit(int index, int fallback) {
            return index < limits.size() ? limits.get(index) : fallback;
        }
    }

    record Hello(int protocol, String modVersion, List<Module> modules) implements CoreMessage {
        public Hello {
            modules = List.copyOf(modules);
        }

        public Module module(String id) {
            return modules.stream().filter(m -> m.id().equals(id)).findFirst().orElse(null);
        }

        @Override
        public byte[] encode() {
            return AvProtocol.encode(HELLO, out -> {
                out.writeInt(protocol);
                out.writeUTF(modVersion);
                writeModules(out, modules);
            });
        }
    }

    record Welcome(int protocol, String serverVersion, List<Module> modules) implements CoreMessage {
        public Welcome {
            modules = List.copyOf(modules);
        }

        public Module module(String id) {
            return modules.stream().filter(m -> m.id().equals(id)).findFirst().orElse(null);
        }

        @Override
        public byte[] encode() {
            return AvProtocol.encode(WELCOME, out -> {
                out.writeInt(protocol);
                out.writeUTF(serverVersion);
                writeModules(out, modules);
            });
        }
    }

    record Ping(long clientNanos) implements CoreMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(PING, out -> out.writeLong(clientNanos));
        }
    }

    record Pong(long clientNanos, long serverNanos) implements CoreMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(PONG, out -> {
                out.writeLong(clientNanos);
                out.writeLong(serverNanos);
            });
        }
    }

    record Status(String module, int subject, String key, long value) implements CoreMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(STATUS, out -> {
                out.writeUTF(module);
                out.writeInt(subject);
                out.writeUTF(key);
                out.writeLong(value);
            });
        }
    }

    /** The server's plugin went away or came back: the client forgets what it was sent and says HELLO again. */
    record Reset() implements CoreMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(RESET, out -> { });
        }
    }

    /** Decodes one message; {@code null} for a type this version doesn't know. Throws on malformed input. */
    static CoreMessage decode(byte[] data) throws IOException {
        DataInputStream in = AvProtocol.in(data);
        int type = in.readUnsignedByte();
        CoreMessage m = switch (type) {
            case HELLO -> new Hello(in.readInt(), AvProtocol.readUTF(in), readModules(in));
            case WELCOME -> new Welcome(in.readInt(), AvProtocol.readUTF(in), readModules(in));
            case PING -> new Ping(in.readLong());
            case PONG -> new Pong(in.readLong(), in.readLong());
            case STATUS -> new Status(AvProtocol.readUTF(in), in.readInt(), AvProtocol.readUTF(in), in.readLong());
            case RESET -> new Reset();
            default -> null;
        };
        if (m != null) AvProtocol.end(in);
        return m;
    }

    private static void writeModules(java.io.DataOutputStream out, List<Module> modules) throws IOException {
        out.writeShort(modules.size());
        for (Module m : modules) {
            out.writeUTF(m.id());
            out.writeInt(m.version());
            out.writeInt(m.caps());
            AvProtocol.writeInts(out, m.limits());
        }
    }

    private static List<Module> readModules(DataInputStream in) throws IOException {
        int n = AvProtocol.count(in, 32, 12);
        List<Module> modules = new ArrayList<>(n);
        for (int i = 0; i < n; i++) modules.add(new Module(AvProtocol.readUTF(in), in.readInt(), in.readInt(), AvProtocol.readInts(in, 32)));
        return modules;
    }
}
