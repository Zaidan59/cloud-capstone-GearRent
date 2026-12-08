package id.ac.upnvj.gearrent.service;

import id.ac.upnvj.gearrent.security.AccessContextResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** S3-compatible MinIO implementation of PhotoStorageService signed with AWS Signature V4. */
@ApplicationScoped
@Typed(MinioPhotoStorageService.class)
public class MinioPhotoStorageService implements PhotoStorageService {

    private static final String EMPTY_SHA256 =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final DateTimeFormatter AMZ_DATE_FMT =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FMT =
        DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();

    @ConfigProperty(name = "gearrent.storage.endpoint", defaultValue = "http://127.0.0.1:9000")
    String endpoint;

    @ConfigProperty(name = "gearrent.storage.region", defaultValue = "us-east-1")
    String region;

    @ConfigProperty(name = "gearrent.storage.bucket", defaultValue = "gearrent-inspections")
    String bucket;

    @ConfigProperty(name = "gearrent.storage.access-key", defaultValue = "minioadmin")
    String accessKey;

    @ConfigProperty(name = "gearrent.storage.secret-key", defaultValue = "minioadmin")
    String secretKey;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private final AtomicBoolean bucketReady = new AtomicBoolean(false);

    public MinioPhotoStorageService() {}

    MinioPhotoStorageService(String endpoint, String region, String bucket, String accessKey, String secretKey) {
        this.endpoint = endpoint;
        this.region = region;
        this.bucket = bucket;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
    }

    @Override
    public StoredPhoto store(String tenantId, Long inspectionId, String filename, String contentType, byte[] data) {
        if (data == null || data.length == 0) {
            throw AccessContextResolver.error(Response.Status.BAD_REQUEST, "Photo payload must not be empty.");
        }
        String safeName = sanitizeFilename(filename);
        String objectKey = tenantId + "/inspections/" + inspectionId + "/" + UUID.randomUUID() + "-" + safeName;
        validateObjectKey(objectKey);

        ensureBucketExists();

        String resolvedType = (contentType != null && !contentType.isBlank())
            ? contentType
            : "application/octet-stream";

        HttpResponse<byte[]> response = sendSigned("PUT", objectPath(objectKey), data, resolvedType);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            if (response.statusCode() == 404) {
                bucketReady.set(false);
            }
            throw AccessContextResolver.error(
                Response.Status.INTERNAL_SERVER_ERROR,
                "Failed to store photo in object storage (HTTP " + response.statusCode() + ")."
            );
        }
        return new StoredPhoto(bucket, objectKey, resolvedType, data.length);
    }

    @Override
    public byte[] load(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            throw AccessContextResolver.error(Response.Status.NOT_FOUND, "No photo attached to this inspection.");
        }
        validateObjectKey(objectKey);

        HttpResponse<byte[]> response = sendSigned("GET", objectPath(objectKey), new byte[0], null);
        if (response.statusCode() == 404) {
            throw AccessContextResolver.error(Response.Status.NOT_FOUND, "Stored photo object not found.");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw AccessContextResolver.error(
                Response.Status.INTERNAL_SERVER_ERROR,
                "Failed to read photo from object storage (HTTP " + response.statusCode() + ")."
            );
        }
        return response.body();
    }

    private void ensureBucketExists() {
        if (bucketReady.get()) {
            return;
        }
        synchronized (bucketReady) {
            if (bucketReady.get()) {
                return;
            }
            String bucketPath = "/" + encodeSegment(bucket);
            HttpResponse<byte[]> head = sendSigned("HEAD", bucketPath, new byte[0], null);
            if (head.statusCode() == 200) {
                bucketReady.set(true);
                return;
            }
            if (head.statusCode() != 404) {
                throw AccessContextResolver.error(
                    Response.Status.INTERNAL_SERVER_ERROR,
                    "Unable to check object storage bucket (HTTP " + head.statusCode() + ")."
                );
            }
            HttpResponse<byte[]> create = sendSigned("PUT", bucketPath, new byte[0], null);
            int code = create.statusCode();
            if (code == 200 || code == 204 || code == 409) {
                bucketReady.set(true);
                return;
            }
            throw AccessContextResolver.error(
                Response.Status.INTERNAL_SERVER_ERROR,
                "Unable to create object storage bucket (HTTP " + code + ")."
            );
        }
    }

    private HttpResponse<byte[]> sendSigned(String method, String resourcePath, byte[] body, String contentType) {
        String baseEndpoint = stripTrailingSlash(endpoint);
        URI baseUri = URI.create(baseEndpoint);
        String basePath = baseUri.getRawPath() == null ? "" : stripTrailingSlash(baseUri.getRawPath());
        String canonicalUri = basePath + resourcePath;
        URI targetUri = URI.create(
            baseUri.getScheme() + "://" + baseUri.getRawAuthority() + canonicalUri
        );

        String hostHeader = canonicalHost(baseUri);
        Instant now = Instant.now();
        String amzDate = AMZ_DATE_FMT.format(now);
        String dateStamp = DATE_STAMP_FMT.format(now);
        String payloadHash = body.length == 0 ? EMPTY_SHA256 : sha256Hex(body);

        String canonicalHeaders =
            "host:" + hostHeader + "\n"
                + "x-amz-content-sha256:" + payloadHash + "\n"
                + "x-amz-date:" + amzDate + "\n";
        String signedHeaders = "host;x-amz-content-sha256;x-amz-date";
        String canonicalRequest =
            method + "\n"
                + canonicalUri + "\n"
                + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadHash;

        String credentialScope = dateStamp + "/" + region + "/s3/aws4_request";
        String stringToSign =
            "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        String signature = computeSignature(dateStamp, stringToSign);
        String authorization =
            "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
            .timeout(Duration.ofSeconds(15))
            .header("x-amz-content-sha256", payloadHash)
            .header("x-amz-date", amzDate)
            .header("Authorization", authorization);

        if (contentType != null && !contentType.isBlank()) {
            builder.header("Content-Type", contentType);
        }

        HttpRequest.BodyPublisher publisher = body.length == 0
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(body);

        HttpRequest request = switch (method) {
            case "HEAD" -> builder.method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
            case "GET" -> builder.GET().build();
            case "PUT" -> builder.PUT(publisher).build();
            default -> builder.method(method, publisher).build();
        };

        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw AccessContextResolver.error(
                Response.Status.INTERNAL_SERVER_ERROR,
                "Object storage I/O failure."
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw AccessContextResolver.error(
                Response.Status.INTERNAL_SERVER_ERROR,
                "Object storage request interrupted."
            );
        }
    }

    private String computeSignature(String dateStamp, String stringToSign) {
        byte[] kDate = hmacSha256(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, "s3");
        byte[] kSigning = hmacSha256(kService, "aws4_request");
        return HEX.formatHex(hmacSha256(kSigning, stringToSign));
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to compute HMAC-SHA256", e);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(digest.digest(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to compute SHA-256", e);
        }
    }

    private String objectPath(String objectKey) {
        StringBuilder path = new StringBuilder();
        path.append('/').append(encodeSegment(bucket));
        for (String segment : objectKey.split("/", -1)) {
            path.append('/').append(encodeSegment(segment));
        }
        return path.toString();
    }

    private static void validateObjectKey(String objectKey) {
        if (objectKey.startsWith("/") || objectKey.contains("\\") || objectKey.contains("..")) {
            throw AccessContextResolver.error(Response.Status.BAD_REQUEST, "Invalid photo object key.");
        }
    }

    private static String canonicalHost(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port == -1
            || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)
            || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443);
        return defaultPort ? uri.getHost() : uri.getHost() + ":" + port;
    }

    private static String stripTrailingSlash(String value) {
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static String sanitizeFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            return "inspection.bin";
        }
        return filename.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static String encodeSegment(String segment) {
        byte[] bytes = segment.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int ch = b & 0xFF;
            if ((ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9')
                || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                encoded.append((char) ch);
            } else {
                encoded.append('%')
                    .append(Character.toUpperCase(Character.forDigit((ch >> 4) & 0xF, 16)))
                    .append(Character.toUpperCase(Character.forDigit(ch & 0xF, 16)));
            }
        }
        return encoded.toString();
    }
}
