package id.ac.upnvj.gearrent.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinioPhotoStorageServiceTest {

    private HttpServer server;
    private MinioPhotoStorageService storage;
    private final Set<String> buckets = ConcurrentHashMap.newKeySet();
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final AtomicInteger bucketCreates = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handleS3);
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        storage = new MinioPhotoStorageService(endpoint, "us-east-1", "gearrent-inspections", "minioadmin", "minioadmin");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void handleS3(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        String amzDate = exchange.getRequestHeaders().getFirst("x-amz-date");
        String payloadSha = exchange.getRequestHeaders().getFirst("x-amz-content-sha256");
        assertNotNull(auth, "Missing SigV4 Authorization header");
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 Credential=minioadmin/"), "Unexpected auth header: " + auth);
        assertTrue(auth.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date"), "Missing signed headers");
        assertNotNull(amzDate, "Missing x-amz-date");
        assertNotNull(payloadSha, "Missing x-amz-content-sha256");

        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        String[] parts = path.substring(1).split("/", 2);
        String bucket = parts[0];

        if (parts.length == 1) {
            if ("HEAD".equals(method)) {
                int code = buckets.contains(bucket) ? 200 : 404;
                exchange.sendResponseHeaders(code, -1);
                exchange.close();
                return;
            }
            if ("PUT".equals(method)) {
                buckets.add(bucket);
                bucketCreates.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
        } else {
            String key = parts[1];
            String fullKey = bucket + "/" + key;
            if ("PUT".equals(method)) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                objects.put(fullKey, body);
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            if ("GET".equals(method)) {
                byte[] data = objects.get(fullKey);
                if (data == null) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
                exchange.close();
                return;
            }
        }

        exchange.sendResponseHeaders(405, -1);
        exchange.close();
    }

    @Test
    void storeCreatesBucketOnceAndRoundTripsPhotoBytes() {
        byte[] sample = new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5};
        PhotoStorageService.StoredPhoto stored = storage.store("tenant-a", 42L, "front view.png", "image/png", sample);

        assertEquals("gearrent-inspections", stored.bucket());
        assertEquals("image/png", stored.contentType());
        assertEquals(sample.length, stored.sizeBytes());
        assertTrue(stored.objectKey().startsWith("tenant-a/inspections/42/"));
        assertTrue(stored.objectKey().endsWith("-front_view.png"));
        assertEquals(1, bucketCreates.get());

        // Second store reuses cached bucket readiness
        storage.store("tenant-a", 43L, "back.png", "image/png", new byte[] {9, 8});
        assertEquals(1, bucketCreates.get());

        byte[] loaded = storage.load(stored.objectKey());
        assertArrayEquals(sample, loaded);
    }

    @Test
    void loadMissingObjectReturns404AndTraversalReturns400() {
        WebApplicationException missing = assertThrows(
            WebApplicationException.class,
            () -> storage.load("tenant-a/inspections/999/missing.png")
        );
        assertEquals(404, missing.getResponse().getStatus());

        WebApplicationException traversal = assertThrows(
            WebApplicationException.class,
            () -> storage.load("../etc/passwd")
        );
        assertEquals(400, traversal.getResponse().getStatus());
    }
}
