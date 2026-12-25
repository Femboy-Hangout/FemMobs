package dev.femmobs.proxy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** What the proxy tells the servers: every server's player count and whether it's in maintenance. Names are lowercase. */
public record NetworkStatus(Map<String, Server> servers) {

    public record Server(int players, boolean maintenance) {}

    public static final String CHANNEL = "femmobs:servers";
    private static final int FORMAT = 1;

    public NetworkStatus {
        Map<String, Server> lower = new HashMap<>();
        servers.forEach((name, server) -> lower.put(name.toLowerCase(Locale.ROOT), server));
        servers = Map.copyOf(lower);
    }

    /** Null for a server the proxy doesn't have. */
    public Server server(String name) {
        return servers.get(name.toLowerCase(Locale.ROOT));
    }

    public byte[] write() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(FORMAT);
            out.writeShort(servers.size());
            for (Map.Entry<String, Server> entry : servers.entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeInt(entry.getValue().players());
                out.writeBoolean(entry.getValue().maintenance());
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static NetworkStatus read(byte[] data) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        int format = in.readUnsignedByte();
        if (format != FORMAT) throw new IOException("unknown format " + format);
        int count = in.readUnsignedShort();
        Map<String, Server> servers = new HashMap<>();
        for (int i = 0; i < count; i++) servers.put(in.readUTF(), new Server(in.readInt(), in.readBoolean()));
        return new NetworkStatus(servers);
    }
}
