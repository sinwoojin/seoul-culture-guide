package culture.web;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class CommitWire implements AutoCloseable {
    enum Fault { BEFORE, AFTER, UNLOCK }
    private final InetAddress loopback = InetAddress.getByName("127.0.0.1");
    private final ServerSocket listener = new ServerSocket(0, 1, loopback);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger commits = new AtomicInteger();
    private final Fault mode;
    private volatile Socket downstream;
    private volatile Socket upstream;
    private volatile boolean awaitingCommit;
    private volatile boolean awaitingUnlock;

    CommitWire(int postgresPort, Fault mode) throws IOException {
        this.mode = mode;
        Thread.startVirtualThread(() -> {
            try (Socket client = listener.accept();
                 Socket server = new Socket(loopback, postgresPort)) {
                downstream = client;
                upstream = server;
                var fromClient = new DataInputStream(client.getInputStream());
                var toServer = new DataOutputStream(server.getOutputStream());
                int startupLength = fromClient.readInt();
                toServer.writeInt(startupLength);
                toServer.write(fromClient.readNBytes(startupLength - 4));
                Thread.startVirtualThread(this::serverToClient);
                for (;;) {
                    int type = fromClient.readUnsignedByte();
                    byte[] payload = fromClient.readNBytes(fromClient.readInt() - 4);
                    String command = type == 'Q' && payload.length > 0
                        ? new String(payload, 0, payload.length - 1, StandardCharsets.UTF_8).strip() : "";
                    if (command.equalsIgnoreCase("COMMIT")) {
                        commits.incrementAndGet();
                        if (mode == Fault.BEFORE) return;
                        awaitingCommit = true;
                    }
                    if (command.startsWith("SELECT pg_advisory_unlock")) awaitingUnlock = true;
                    forward(toServer, type, payload);
                }
            } catch (IOException ignored) { }
        });
    }

    Connection connect() throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + listener.getLocalPort()
            + "/culture_fixture?sslmode=disable&gssEncMode=disable&preferQueryMode=simple&connectTimeout=5&cancelSignalTimeout=1",
            "postgres", "");
    }

    int commits() { return commits.get(); }

    private void serverToClient() {
        try {
            var fromServer = new DataInputStream(upstream.getInputStream());
            var toClient = new DataOutputStream(downstream.getOutputStream());
            for (;;) {
                int type = fromServer.readUnsignedByte();
                byte[] payload = fromServer.readNBytes(fromServer.readInt() - 4);
                if (mode == Fault.AFTER && awaitingCommit && type == 'C' && payload.length > 0
                    && new String(payload, StandardCharsets.UTF_8).startsWith("COMMIT")) {
                    release.await(15, TimeUnit.SECONDS);
                    return;
                }
                if (mode == Fault.UNLOCK && awaitingUnlock) {
                    release.await(15, TimeUnit.SECONDS);
                    return;
                }
                forward(toClient, type, payload);
            }
        } catch (IOException ignored) {
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private static void forward(DataOutputStream output, int type, byte[] payload) throws IOException {
        output.writeByte(type);
        output.writeInt(payload.length + 4);
        output.write(payload);
        output.flush();
    }

    @Override
    public void close() throws IOException {
        release.countDown();
        listener.close();
        if (downstream != null) downstream.close();
        if (upstream != null) upstream.close();
    }
}
