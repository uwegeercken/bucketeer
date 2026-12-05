package io.github.uwegeercken.bucketeer.adapter.out.s3;

import io.github.uwegeercken.bucketeer.infrastructure.config.server.ServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.Bucket;

import javax.net.ssl.*;
import java.net.URI;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;

@Component
public class S3ClientRegistry {

    private static final Logger log = LoggerFactory.getLogger(S3ClientRegistry.class);

    /**
     * Connection pool size per server. Must stay above the parallel worker counts (listing and
     * ZIP downloads use up to 32 threads) so parallel requests reuse pooled connections instead
     * of opening a new TCP/TLS connection per request.
     */
    static final int MAX_CONNECTIONS = 64;

    private volatile Map<String, S3Client> clients = new LinkedHashMap<>();
    /** Names of servers configured as read-only (see {@link ServerConfig#readOnly()}). */
    private volatile Set<String> readOnlyServers = Set.of();
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    public void reload(List<ServerConfig> servers) {
        lock.writeLock().lock();
        try {
            clients.values().forEach(c -> {
                try { c.close(); } catch (Exception e) {
                    log.error("Error closing S3 client: {}", e.getMessage());
                }
            });
            Map<String, S3Client> newClients = new LinkedHashMap<>();
            for (ServerConfig server : servers) {
                newClients.put(server.name(), buildClient(server));
                log.info("Initialized S3 client for '{}' (verifyCert={})",
                        server.name(), server.verifyCertificate());
            }
            clients = newClients;
            readOnlyServers = servers.stream()
                    .filter(ServerConfig::readOnly)
                    .map(ServerConfig::name)
                    .collect(Collectors.toUnmodifiableSet());
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Re-orders the existing clients to match {@code orderedNames} without rebuilding them.
     * Names not currently registered are ignored; registered clients missing from the list
     * keep their relative order at the end.
     */
    public void reorder(List<String> orderedNames) {
        lock.writeLock().lock();
        try {
            Map<String, S3Client> reordered = new LinkedHashMap<>();
            for (String name : orderedNames) {
                S3Client client = clients.get(name);
                if (client != null) reordered.put(name, client);
            }
            clients.forEach(reordered::putIfAbsent);
            clients = reordered;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public List<String> serverNames() {
        lock.readLock().lock();
        try { return List.copyOf(clients.keySet()); }
        finally { lock.readLock().unlock(); }
    }

    /** True if the server is configured as read-only in Bucketeer (writes are refused). */
    public boolean isReadOnly(String serverName) {
        return serverName != null && readOnlyServers.contains(serverName);
    }

    public S3Client clientFor(String serverName) {
        lock.readLock().lock();
        try {
            S3Client client = clients.get(serverName);
            if (client == null) throw new IllegalArgumentException("Unknown S3 server: " + serverName);
            return client;
        } finally { lock.readLock().unlock(); }
    }

    public List<String> listBuckets(String serverName) {
        return clientFor(serverName).listBuckets().buckets()
                .stream().map(Bucket::name).sorted().toList();
    }

    private S3Client buildClient(ServerConfig server) {
        S3ClientBuilder builder = S3Client.builder()
                .endpointOverride(URI.create(server.endpoint()))
                .region(Region.of(server.region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(server.accessKey(), server.secretKey())))
                .forcePathStyle(true);

        ClientOverrideConfiguration.Builder overrideBuilder =
                ClientOverrideConfiguration.builder()
                        .retryPolicy(RetryPolicy.builder()
                                .numRetries(Math.max(0, server.retries()))
                                .build());
        if (server.timeoutSeconds() > 0) {
            overrideBuilder.apiCallTimeout(Duration.ofSeconds(server.timeoutSeconds()));
        }
        builder.overrideConfiguration(overrideBuilder.build());

        Apache5HttpClient.Builder httpClient = Apache5HttpClient.builder()
                .maxConnections(MAX_CONNECTIONS);
        if (!server.verifyCertificate()) {
            httpClient.tlsTrustManagersProvider(
                    () -> new TrustManager[]{ new TrustAllTrustManager() });
        }
        builder.httpClientBuilder(httpClient);

        return builder.build();
    }

    /** Trust manager that accepts all certificates. Only used when verifyCertificate=false. */
    private static class TrustAllTrustManager implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}