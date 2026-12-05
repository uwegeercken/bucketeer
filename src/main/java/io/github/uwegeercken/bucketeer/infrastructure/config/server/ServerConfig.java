package io.github.uwegeercken.bucketeer.infrastructure.config.server;

/**
 * Represents a configured S3 server entry.
 * accessKey and secretKey are stored encrypted in the JSON file.
 *
 * <p>{@code readOnly} makes Bucketeer refuse every write (upload, move, delete) on this
 * server, independent of the permissions of the access key - a safeguard against
 * accidentally configuring a key with write access.
 */
public record ServerConfig(
        String name,
        String endpoint,
        String region,
        String accessKey,
        String secretKey,
        boolean verifyCertificate,
        int timeoutSeconds,
        int retries,
        boolean readOnly
) {
    /** Default constructor with certificate verification enabled. */
    public ServerConfig(String name, String endpoint, String region,
                        String accessKey, String secretKey) {
        this(name, endpoint, region, accessKey, secretKey, true, 0, 3, false);
    }

    /** Constructor with certificate verification, SDK-default timeout and retries. */
    public ServerConfig(String name, String endpoint, String region,
                        String accessKey, String secretKey, boolean verifyCertificate) {
        this(name, endpoint, region, accessKey, secretKey, verifyCertificate, 0, 3, false);
    }

    /** Constructor without the read-only flag (writes allowed). */
    public ServerConfig(String name, String endpoint, String region,
                        String accessKey, String secretKey, boolean verifyCertificate,
                        int timeoutSeconds, int retries) {
        this(name, endpoint, region, accessKey, secretKey, verifyCertificate, timeoutSeconds, retries, false);
    }
}
