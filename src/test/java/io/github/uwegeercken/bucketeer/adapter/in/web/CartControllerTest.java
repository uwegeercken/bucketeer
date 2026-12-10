package io.github.uwegeercken.bucketeer.adapter.in.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CartControllerTest {

    private static CartBatch batch(String id, String server, String bucket) {
        return new CartBatch(id, 1, server, bucket, null, null, null, null, null, null, null,
                0, List.of(), 0, 0, Instant.now());
    }

    private static CartBatch batchWithKeys(String id, String server, String bucket, String... keys) {
        return new CartBatch(id, 1, server, bucket, null, null, null, null, null, null, null,
                0, List.of(keys), keys.length, 0, Instant.now());
    }

    @Test
    @DisplayName("isMixedGroup is false for empty or single-group batches")
    void isMixedGroupSingleGroup() {
        assertThat(CartController.isMixedGroup(List.of())).isFalse();
        assertThat(CartController.isMixedGroup(List.of(
                batch("1", "Server A", "bucket-1"),
                batch("2", "Server A", "bucket-1")))).isFalse();
    }

    @Test
    @DisplayName("isMixedGroup is true when servers or buckets differ")
    void isMixedGroupMixed() {
        assertThat(CartController.isMixedGroup(List.of(
                batch("1", "Server A", "bucket-1"),
                batch("2", "Server A", "bucket-2")))).isTrue();
        assertThat(CartController.isMixedGroup(List.of(
                batch("1", "Server A", "bucket-1"),
                batch("2", "Server B", "bucket-1")))).isTrue();
    }

    @Test
    @DisplayName("replaces the object's own folder with the target prefix")
    void replacesFolder() {
        assertThat(CartController.targetKey("testdata/events/shard-00/event-02992.json", "archive/"))
                .isEqualTo("archive/event-02992.json");
        assertThat(CartController.targetKey("testdata/events/shard-00/test1/futjes.odt", "archive/"))
                .isEqualTo("archive/futjes.odt");
    }

    @Test
    @DisplayName("adds a trailing slash to the target prefix")
    void targetPrefixWithoutTrailingSlash() {
        assertThat(CartController.targetKey("a/b/c.txt", "archive"))
                .isEqualTo("archive/c.txt");
    }

    @Test
    @DisplayName("empty target prefix moves to the bucket root")
    void emptyTargetPrefix() {
        assertThat(CartController.targetKey("a/b/c.txt", ""))
                .isEqualTo("c.txt");
    }

    @Test
    @DisplayName("objects at the bucket root keep their name")
    void keyWithoutFolder() {
        assertThat(CartController.targetKey("top.txt", "move1/"))
                .isEqualTo("move1/top.txt");
    }

    @Test
    @DisplayName("null target prefix behaves like an empty one")
    void nullTargetPrefix() {
        assertThat(CartController.targetKey("a/b/c.txt", null))
                .isEqualTo("c.txt");
    }

    @Test
    @DisplayName("invalid date filters behave like no filter instead of throwing")
    void matchesFiltersIgnoresInvalidDates() {
        Instant t = Instant.parse("2026-08-01T12:00:00Z");
        assertThat(CartController.matchesFilters("a", 10, t, null, null, null, "not-a-date", "also-not",
                ZoneId.of("UTC"))).isTrue();
    }

    @Test
    @DisplayName("valid date filters are applied")
    void matchesFiltersAppliesValidDates() {
        Instant t = Instant.parse("2026-08-01T12:00:00Z");
        assertThat(CartController.matchesFilters("a", 10, t, null, null, null, "2026-08-02", null,
                ZoneId.of("UTC"))).isFalse();
        assertThat(CartController.matchesFilters("a", 10, t, null, null, null, null, "2026-07-31",
                ZoneId.of("UTC"))).isFalse();
    }

    @Test
    @DisplayName("day boundaries follow the configured timezone")
    void matchesFiltersUsesConfiguredTimezone() {
        Instant t = Instant.parse("2026-08-01T22:00:00Z");
        assertThat(CartController.matchesFilters("a", 10, t, null, null, null, "2026-08-02", null,
                ZoneId.of("Europe/Berlin"))).isTrue();
        assertThat(CartController.matchesFilters("a", 10, t, null, null, null, "2026-08-02", null,
                ZoneId.of("UTC"))).isFalse();
    }

    @Test
    @DisplayName("a batch with no failed keys is fully succeeded")
    void batchFullySucceededWithoutFailures() {
        CartBatch b = batchWithKeys("1", "S", "B", "a.txt", "b.txt");
        assertThat(CartController.batchFullySucceeded(b, Set.of())).isTrue();
        assertThat(CartController.batchFullySucceeded(b, Set.of(new CartController.EntryKey("S", "B", "other.txt")))).isTrue();
    }

    @Test
    @DisplayName("a key batch with a failed key is kept in the cart")
    void batchFullySucceededKeepsOnKeyFailure() {
        CartBatch b = batchWithKeys("1", "S", "B", "a.txt", "b.txt");
        assertThat(CartController.batchFullySucceeded(
                b, Set.of(new CartController.EntryKey("S", "B", "a.txt")))).isFalse();
    }

    @Test
    @DisplayName("a live query batch is kept when anything failed")
    void batchFullySucceededKeepsLiveQueryOnAnyFailure() {
        CartBatch live = new CartBatch("2", 1, "S", "B", "pre/", null, null, null, null, null, null,
                0, List.of(), 5, 0, Instant.now());
        assertThat(CartController.batchFullySucceeded(
                live, Set.of(new CartController.EntryKey("S", "B", "x.txt")))).isFalse();
        assertThat(CartController.batchFullySucceeded(live, Set.of())).isTrue();
    }

    private static CartController controllerWith(io.github.uwegeercken.bucketeer.domain.port.in.BucketeerUseCase useCase) {
        return new CartController(
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.domain.port.out.S3StoragePort.class),
                useCase,
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.history.ActionHistory.class),
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.db.DuckDbRepository.class),
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.config.TimeZoneProvider.class),
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.config.AppSettings.class));
    }

    private static org.springframework.mock.web.MockHttpSession sessionWith(CartBatch... batches) {
        org.springframework.mock.web.MockHttpSession session = new org.springframework.mock.web.MockHttpSession();
        session.setAttribute(CartController.SESSION_KEY, new java.util.ArrayList<>(List.of(batches)));
        return session;
    }

    @Test
    @DisplayName("downloadAll mirrors the bucket under a root folder named like the ZIP file and writes a key shared by two batches only once")
    void downloadAllMirrorsBucketAndDeduplicates() throws Exception {
        var s3 = org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.domain.port.out.S3StoragePort.class);
        org.mockito.Mockito.when(s3.downloadObject(
                        org.mockito.ArgumentMatchers.eq("S"), org.mockito.ArgumentMatchers.eq("my-bucket"),
                        org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> new java.io.ByteArrayInputStream(
                        inv.getArgument(2, String.class).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var controller = new CartController(
                s3,
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.domain.port.in.BucketeerUseCase.class),
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.history.ActionHistory.class),
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.db.DuckDbRepository.class),
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.config.TimeZoneProvider.class),
                org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.infrastructure.config.AppSettings.class));
        var response = new org.springframework.mock.web.MockHttpServletResponse();

        controller.downloadAll(sessionWith(
                        batchWithKeys("b1", "S", "my-bucket", "events/shard-01/e1.json", "events/shard-02/e1.json"),
                        batchWithKeys("b2", "S", "my-bucket", "events/shard-01/e1.json", "events/marker/")),
                null, response);

        var disposition = java.util.regex.Pattern
                .compile("attachment; filename=\"(bucketeer-cart-\\d{8}_\\d{6})\\.zip\"")
                .matcher(response.getHeader("Content-Disposition"));
        assertThat(disposition.matches()).isTrue();
        String root = disposition.group(1);
        List<String> entries = new java.util.ArrayList<>();
        try (var zis = new java.util.zip.ZipInputStream(
                new java.io.ByteArrayInputStream(response.getContentAsByteArray()))) {
            for (var e = zis.getNextEntry(); e != null; e = zis.getNextEntry()) {
                entries.add(e.getName());
            }
        }
        assertThat(entries).containsExactly(
                root + "/my-bucket/events/shard-01/e1.json",
                root + "/my-bucket/events/shard-02/e1.json");
    }

    @Test
    @DisplayName("deleteSelected on a read-only server is refused with 400 and no job is started")
    void deleteSelectedRefusedOnReadOnlyServer() {
        var useCase = org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.domain.port.in.BucketeerUseCase.class);
        org.mockito.Mockito.when(useCase.isReadOnly("S")).thenReturn(true);

        var resp = controllerWith(useCase).deleteSelected(
                List.of(new CartController.CartActionRequest("b1")), sessionWith(batch("b1", "S", "B")));

        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(resp.getBody().get("error").toString()).contains("read-only");
        assertThat(resp.getBody()).doesNotContainKey("jobId");
    }

    @Test
    @DisplayName("moveSelected on a read-only server is refused with 400 and no job is started")
    void moveSelectedRefusedOnReadOnlyServer() {
        var useCase = org.mockito.Mockito.mock(io.github.uwegeercken.bucketeer.domain.port.in.BucketeerUseCase.class);
        org.mockito.Mockito.when(useCase.isReadOnly("S")).thenReturn(true);

        var resp = controllerWith(useCase).moveSelected(
                new CartController.CartMoveRequest("S", "B", "target/", List.of(),
                        List.of(new CartController.CartActionRequest("b1"))),
                sessionWith(batch("b1", "S", "B")));

        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(resp.getBody().get("error").toString()).contains("read-only");
        assertThat(resp.getBody()).doesNotContainKey("jobId");
    }
}
