package io.github.uwegeercken.bucketeer.adapter.out.s3;

import io.github.uwegeercken.bucketeer.domain.model.Etags;
import io.github.uwegeercken.bucketeer.domain.model.HeadObjectResult;
import io.github.uwegeercken.bucketeer.domain.model.LevelListing;
import io.github.uwegeercken.bucketeer.domain.model.ObjectListing;
import io.github.uwegeercken.bucketeer.domain.model.PrefixCount;
import io.github.uwegeercken.bucketeer.domain.model.PrefixScan;
import io.github.uwegeercken.bucketeer.domain.model.S3Object;
import io.github.uwegeercken.bucketeer.domain.port.out.ReadOnlyServerException;
import io.github.uwegeercken.bucketeer.domain.port.out.S3StoragePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class S3Adapter implements S3StoragePort {

    private static final Logger log = LoggerFactory.getLogger(S3Adapter.class);

    private static final int MAX_SUBPREFIX_COUNT = 1000;

    private final S3ClientRegistry registry;

    public S3Adapter(S3ClientRegistry registry) {
        this.registry = registry;
    }

    @Override
    public List<String> serverNames() {
        return registry.serverNames();
    }

    @Override
    public List<String> listBuckets(String serverName) {
        return registry.listBuckets(serverName);
    }

    @Override
    public ObjectListing listObjects(String serverName, String bucket, String prefix, String continuationToken, long maxKeys) {
        S3Client client = registry.clientFor(serverName);

        ListObjectsV2Request.Builder builder = ListObjectsV2Request.builder()
                .bucket(bucket)
                .prefix(prefix != null ? prefix : "");
        if (continuationToken != null && !continuationToken.isBlank()) {
            builder.continuationToken(continuationToken);
        }
        if (maxKeys > 0) {
            builder.maxKeys((int) Math.min(maxKeys, 1000));
        }

        ListObjectsV2Response response = client.listObjectsV2(builder.build());
        List<S3Object> objects = response.contents().stream()
                .map(obj -> new S3Object(obj.key(), bucket, obj.size(), obj.lastModified(), Etags.stripQuotes(obj.eTag())))
                .toList();

        return new ObjectListing(objects, response.nextContinuationToken(), Boolean.TRUE.equals(response.isTruncated()));
    }

    @Override
    public LevelListing listObjectsWithLevel(String serverName, String bucket, String prefix,
                                             String continuationToken, long maxKeys) {
        S3Client client = registry.clientFor(serverName);

        ListObjectsV2Request.Builder builder = ListObjectsV2Request.builder()
                .bucket(bucket)
                .prefix(prefix != null ? prefix : "")
                .delimiter("/");
        if (continuationToken != null && !continuationToken.isBlank()) {
            builder.continuationToken(continuationToken);
        }
        if (maxKeys > 0) {
            builder.maxKeys((int) Math.min(maxKeys, 1000));
        }

        ListObjectsV2Response response = client.listObjectsV2(builder.build());
        List<S3Object> objects = response.contents().stream()
                .map(obj -> new S3Object(obj.key(), bucket, obj.size(), obj.lastModified(), Etags.stripQuotes(obj.eTag())))
                .toList();
        List<String> prefixes = response.commonPrefixes().stream().map(p -> p.prefix()).toList();

        return new LevelListing(objects, prefixes, response.nextContinuationToken(), Boolean.TRUE.equals(response.isTruncated()));
    }

    @Override
    public PrefixScan scanCommonPrefixes(String serverName, String bucket, String prefix,
                                         String continuationToken, long maxKeys) {
        S3Client client = registry.clientFor(serverName);

        ListObjectsV2Request.Builder builder = ListObjectsV2Request.builder()
                .bucket(bucket)
                .prefix(prefix != null ? prefix : "")
                .delimiter("/");
        if (continuationToken != null && !continuationToken.isBlank()) {
            builder.continuationToken(continuationToken);
        }
        if (maxKeys > 0) {
            builder.maxKeys((int) Math.min(maxKeys, 1000));
        }

        ListObjectsV2Response response = client.listObjectsV2(builder.build());
        List<String> prefixes = response.commonPrefixes().stream().map(p -> p.prefix()).toList();

        return new PrefixScan(prefixes, response.nextContinuationToken(), Boolean.TRUE.equals(response.isTruncated()));
    }

    @Override
    public PrefixCount countCommonPrefixes(String serverName, String bucket, String prefix) {
        S3Client client = registry.clientFor(serverName);
        int total = 0;
        String continuationToken = null;
        boolean truncated = true;
        while (truncated && total < MAX_SUBPREFIX_COUNT) {
            ListObjectsV2Request.Builder builder = ListObjectsV2Request.builder()
                    .bucket(bucket)
                    .prefix(prefix != null ? prefix : "")
                    .delimiter("/")
                    .maxKeys(1000);
            if (continuationToken != null && !continuationToken.isBlank()) {
                builder.continuationToken(continuationToken);
            }
            ListObjectsV2Response response = client.listObjectsV2(builder.build());
            total += response.commonPrefixes().size();
            continuationToken = response.nextContinuationToken();
            truncated = Boolean.TRUE.equals(response.isTruncated())
                    && continuationToken != null && !continuationToken.isBlank();
        }
        return new PrefixCount(total, truncated && total >= MAX_SUBPREFIX_COUNT);
    }

    @Override
    public InputStream downloadObject(String serverName, String bucket, String key) {
        S3Client client = registry.clientFor(serverName);
        GetObjectRequest request = GetObjectRequest.builder().bucket(bucket).key(key).build();
        ResponseInputStream<GetObjectResponse> response = client.getObject(request);
        return response;
    }

    @Override
    public HeadObjectResult headObject(String serverName, String bucket, String key) {
        try {
            S3Client client = registry.clientFor(serverName);
            HeadObjectRequest request = HeadObjectRequest.builder().bucket(bucket).key(key).build();
            HeadObjectResponse response = client.headObject(request);
            return new HeadObjectResult(
                    true,
                    response.contentLength(),
                    response.lastModified(),
                    Etags.stripQuotes(response.eTag())
            );
        } catch (NoSuchKeyException e) {
            return HeadObjectResult.notFound();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return HeadObjectResult.notFound();
            }
            log.error("HEAD request failed for {}/{}: {}", bucket, key, e.getMessage());
            throw e;
        }
    }

    @Override
    public Map<String, String> getObjectTags(String serverName, String bucket, String key) {
        S3Client client = registry.clientFor(serverName);
        GetObjectTaggingResponse response = client.getObjectTagging(
                GetObjectTaggingRequest.builder().bucket(bucket).key(key).build());
        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : response.tagSet()) {
            tags.put(tag.key(), tag.value());
        }
        return tags;
    }

    @Override
    public boolean copyObject(String serverName, String sourceBucket, String sourceKey,
                              String destinationBucket, String destinationKey, boolean overwrite) {
        requireWritable(serverName);
        if (!overwrite && headObject(serverName, destinationBucket, destinationKey).exists()) {
            return false;
        }

        S3Client client = registry.clientFor(serverName);

        CopyObjectRequest request = CopyObjectRequest.builder()
                .sourceBucket(sourceBucket)
                .sourceKey(sourceKey)
                .destinationBucket(destinationBucket)
                .destinationKey(destinationKey)
                .build();

        try {
            client.copyObject(request);
            return true;
        } catch (S3Exception e) {
            throw e;
        }
    }

    @Override
    public void deleteObject(String serverName, String bucket, String key) {
        requireWritable(serverName);
        S3Client client = registry.clientFor(serverName);
        client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
    }

    @Override
    public void putObject(String serverName, String bucket, String key, byte[] data) {
        requireWritable(serverName);
        S3Client client = registry.clientFor(serverName);
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentLength((long) data.length)
                .build();
        client.putObject(request, RequestBody.fromBytes(data));
    }

    @Override
    public boolean isReadOnly(String serverName) {
        return registry.isReadOnly(serverName);
    }

    /** Last line of defence: no write reaches a server configured as read-only. */
    private void requireWritable(String serverName) {
        if (registry.isReadOnly(serverName)) {
            throw new ReadOnlyServerException(serverName);
        }
    }
}
