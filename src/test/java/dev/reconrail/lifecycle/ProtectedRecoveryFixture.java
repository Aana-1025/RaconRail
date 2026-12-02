package dev.reconrail.lifecycle;

import com.sun.net.httpserver.HttpServer;
import dev.reconrail.ReconRailApplication;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Disposable loopback acceptance fixture. This class is absent from the application artifact. */
public final class ProtectedRecoveryFixture {
    private static final int MAX_BODY = 2048;
    private static final String KEY = "protected-fixture";

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && "journal".equals(args[0])) {
            serveJournal();
        } else {
            new SpringApplication(ReconRailApplication.class, Wiring.class).run(args);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("rr-protected-fixture")
    static class Wiring {
        @Bean IndependentDeletionJournal journalFixture() { return new Adapter(); }
    }

    private static final class Adapter implements IndependentDeletionJournal {
        private final UUID predecessor = UUID.fromString(required("RR_FIXTURE_EXITED_RUNTIME"));
        private final UUID removed = UUID.fromString(required("RR_FIXTURE_REMOVED_HANDLE"));
        private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

        @Override public void requireVerifiedExit(UUID id) throws IOException {
            if (!predecessor.equals(id)) throw new IOException("FIXTURE_EXIT_ID_MISMATCH");
        }
        @Override public boolean reconcileStagedHandle(UUID id, UUID handle) {
            return predecessor.equals(id) && removed.equals(handle);
        }
        @Override public void reconcile(UUID runtime, LocalBarrier head) { }
        @Override public LocalIntentJournal openLocalJournal() throws IOException {
            return journal(Path.of(required("RR_FIXTURE_MIRROR")));
        }
        @Override public RecoveryAdmission.IndependentBarrier readIndependentBarrier(UUID id) throws IOException {
            try (var body = request("/head", null)) {
                return new RecoveryAdmission.IndependentBarrier(UUID.fromString(body.readUTF()), body.readLong(), body.readNBytes(32));
            }
        }
        @Override public synchronized AppendReceipt putIntent(JournalIntent intent) throws IOException {
            try (var body = request("/intent", writeIntent(intent)); var mirror = openLocalJournal()) {
                var receipt = new AppendReceipt(UUID.fromString(body.readUTF()), body.readLong(), body.readNBytes(32));
                if (!receipt.equals(mirror.putIntent(intent))) throw new IOException("FIXTURE_MIRROR_MISMATCH");
                return receipt;
            }
        }
        @Override public Optional<JournalIntent> getIntent(UUID id) {
            try (var mirror = openLocalJournal()) { return mirror.getIntent(id); }
            catch (IOException unavailable) { throw new IllegalStateException("FIXTURE_MIRROR_UNAVAILABLE", unavailable); }
        }
        @Override public LocalBarrier readLocalBarrier() {
            try (var mirror = openLocalJournal()) { return mirror.readLocalBarrier(); }
            catch (IOException unavailable) { throw new IllegalStateException("FIXTURE_MIRROR_UNAVAILABLE", unavailable); }
        }
        private DataInputStream request(String path, byte[] payload) throws IOException {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port() + path))
                .timeout(Duration.ofSeconds(4)).header("X-Fixture-Key", required("RR_FIXTURE_KEY"));
            if (payload != null) request.POST(HttpRequest.BodyPublishers.ofByteArray(payload));
            try {
                var response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
                try (var input = response.body()) {
                    byte[] bytes = input.readNBytes(MAX_BODY + 1);
                    if (response.statusCode() != 200 || bytes.length > MAX_BODY) throw new IOException("FIXTURE_JOURNAL_UNAVAILABLE");
                    return new DataInputStream(new ByteArrayInputStream(bytes));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("FIXTURE_JOURNAL_INTERRUPTED", interrupted);
            }
        }
    }

    private static void serveJournal() throws IOException {
        Path source = Path.of(required("RR_FIXTURE_AUTHORITY"));
        try (var initial = journal(source)) { initial.requireReplayable(initial.readLocalBarrier()); }
        Path mirror = Path.of(required("RR_FIXTURE_MIRROR"));
        if (Files.notExists(mirror)) Files.copy(source, mirror);
        var authority = journal(source);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port()), 4);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (!required("RR_FIXTURE_KEY").equals(exchange.getRequestHeaders().getFirst("X-Fixture-Key"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] result;
                try {
                    String path = exchange.getRequestURI().getPath();
                    if ("GET".equals(exchange.getRequestMethod()) && "/head".equals(path)) {
                        var head = authority.readLocalBarrier();
                        result = headBytes(head.journalId(), head.sequence(), head.recordDigest());
                    } else if ("POST".equals(exchange.getRequestMethod()) && "/intent".equals(path)) {
                        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
                        if (bytes.length > MAX_BODY) throw new IOException("FIXTURE_FRAME_LIMIT");
                        var receipt = authority.putIntent(readIntent(bytes));
                        result = headBytes(receipt.journalId(), receipt.sequence(), receipt.recordDigest());
                    } else {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                } catch (IOException | IllegalArgumentException invalid) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, result.length);
                exchange.getResponseBody().write(result);
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(0);
            try { authority.close(); } catch (IOException ignored) { }
        }));
        server.start();
    }

    private static byte[] writeIntent(JournalIntent intent) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(bytes)) {
            var scope = intent.scope();
            data.writeUTF(intent.commandId().toString());
            data.writeUTF(scope.accountId().toString());
            data.writeLong(scope.accountGeneration());
            data.writeBoolean(scope.kind() == AuthorityScope.Kind.CASE);
            if (scope.kind() == AuthorityScope.Kind.CASE) {
                data.writeUTF(scope.workspaceId().toString());
                data.writeUTF(scope.resourceId().toString());
                data.writeLong(scope.resourceGeneration());
            }
            data.writeUTF(intent.requestedAt().toString());
            data.writeUTF(intent.deadlineBase().toString());
            data.writeUTF(intent.commandKey());
            data.write(intent.fingerprint());
            if (intent.receiptSha256() != null) data.write(intent.receiptSha256());
        }
        return bytes.toByteArray();
    }

    private static JournalIntent readIntent(byte[] bytes) throws IOException {
        try (var data = new DataInputStream(new ByteArrayInputStream(bytes))) {
            UUID operation = UUID.fromString(data.readUTF()), account = UUID.fromString(data.readUTF());
            long generation = data.readLong();
            var scope = data.readBoolean()
                ? AuthorityScope.caseScope(account, generation, UUID.fromString(data.readUTF()), UUID.fromString(data.readUTF()), data.readLong())
                : AuthorityScope.account(account, generation);
            var requested = Instant.parse(data.readUTF());
            var deadline = Instant.parse(data.readUTF());
            String command = data.readUTF();
            byte[] fingerprint = data.readNBytes(32);
            byte[] digest = data.readAllBytes();
            return new JournalIntent(operation, scope, requested, deadline, fingerprint, command, "FingerprintV1",
                digest.length == 0 ? null : digest);
        }
    }

    private static byte[] headBytes(UUID id, long sequence, byte[] digest) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(bytes)) {
            data.writeUTF(id.toString());
            data.writeLong(sequence);
            data.write(digest);
        }
        return bytes.toByteArray();
    }
    private static LocalIntentJournal journal(Path path) throws IOException {
        Map<String, SecretKey> keys = Map.of(KEY, new SecretKeySpec(HexFormat.of().parseHex(required("RR_FIXTURE_KEY")), "HmacSHA256"));
        return new LocalIntentJournal(path, keys, KEY);
    }
    private static int port() { return Integer.parseInt(required("RR_FIXTURE_JOURNAL_PORT")); }
    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("FIXTURE_CONFIGURATION_REQUIRED");
        return value;
    }
}
