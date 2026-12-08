package id.ac.upnvj.gearrent.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Routes inspection photo storage to either S3/MinIO or local temp disk based on configuration. */
@ApplicationScoped
public class PhotoStorageRouter implements PhotoStorageService {

    @ConfigProperty(name = "gearrent.storage.provider", defaultValue = "s3")
    String provider;

    @Inject
    LocalPhotoStorageService localStorage;

    @Inject
    MinioPhotoStorageService minioStorage;

    @Override
    public StoredPhoto store(String tenantId, Long inspectionId, String filename, String contentType, byte[] data) {
        return delegate().store(tenantId, inspectionId, filename, contentType, data);
    }

    @Override
    public byte[] load(String objectKey) {
        return delegate().load(objectKey);
    }

    private PhotoStorageService delegate() {
        if ("local".equalsIgnoreCase(provider)) {
            return localStorage;
        }
        if ("s3".equalsIgnoreCase(provider) || "minio".equalsIgnoreCase(provider)) {
            return minioStorage;
        }
        throw new IllegalStateException("Unsupported gearrent.storage.provider: " + provider);
    }
}
