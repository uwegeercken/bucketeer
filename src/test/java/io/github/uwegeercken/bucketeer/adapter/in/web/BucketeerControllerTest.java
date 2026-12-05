package io.github.uwegeercken.bucketeer.adapter.in.web;

import io.github.uwegeercken.bucketeer.application.ListingReport;
import io.github.uwegeercken.bucketeer.domain.model.ActionEntry;
import io.github.uwegeercken.bucketeer.domain.model.PrefixScan;
import io.github.uwegeercken.bucketeer.domain.port.in.BucketeerUseCase;
import io.github.uwegeercken.bucketeer.domain.port.out.S3StoragePort;
import io.github.uwegeercken.bucketeer.infrastructure.db.DuckDbRepository;
import io.github.uwegeercken.bucketeer.infrastructure.history.ActionHistory;
import io.github.uwegeercken.bucketeer.infrastructure.config.AppSettings;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.ui.Model;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BucketeerControllerTest {

    private BucketeerUseCase useCase;
    private RecordingDuckDb duckDb;
    private RecordingActionHistory actionHistory;
    private BucketeerController controller;
    private S3StoragePort storage;
    private AppSettings appSettings;

    @BeforeEach
    void setUp() {
        useCase = mock(BucketeerUseCase.class);
        duckDb = new RecordingDuckDb();
        SessionContext sessionContext = new SessionContext() {
            @Override
            public String getSelectedServer() {
                return "server";
            }
        };
        storage = mock(S3StoragePort.class);
        actionHistory = new RecordingActionHistory();
        appSettings = mock(AppSettings.class);
        when(appSettings.getMaxFileSizeMb()).thenReturn(100);
        controller = new BucketeerController(useCase, storage, sessionContext, duckDb,
                new ThreadPoolTaskExecutor(), actionHistory, appSettings);
    }

    @Test
    @DisplayName("a skipped move leaves the source row in the results cache")
    void moveSkippedKeepsSourceRow() {
        when(useCase.moveObject("server", "bucket", "a/old.txt",
                CartController.targetKey("a/old.txt", "new/old.txt"))).thenReturn(false);

        Map<String, Object> resp = controller.moveObject(
                new BucketeerController.ObjectMoveRequest(null, "bucket", "a/old.txt", "new/old.txt"),
                mock(HttpSession.class));

        assertThat(resp.get("ok")).isEqualTo(true);
        assertThat(resp.get("skipped")).isEqualTo(true);
        assertThat(duckDb.deletedKeys).isEmpty();
    }

    @Test
    @DisplayName("a successful move removes the source row from the results cache")
    void moveSuccessUpdatesCache() {
        when(useCase.moveObject("server", "bucket", "a/old.txt",
                CartController.targetKey("a/old.txt", "new/old.txt"))).thenReturn(true);

        controller.moveObject(
                new BucketeerController.ObjectMoveRequest(null, "bucket", "a/old.txt", "new/old.txt"),
                mock(HttpSession.class));

        assertThat(duckDb.deletedKeys).containsExactly("bucket", "a/old.txt");
    }

    @Test
    @DisplayName("a failed cache update after a successful delete still reports success")
    void deleteReportsOkEvenIfCacheUpdateFails() {
        duckDb.failDelete = true;

        Map<String, Object> resp = controller.deleteObject(
                new BucketeerController.ObjectDeleteRequest(null, "bucket", "k.txt"),
                mock(HttpSession.class));

        assertThat(resp.get("ok")).isEqualTo(true);
        verify(useCase).deleteObject("server", "bucket", "k.txt");
    }

    @Test
    @DisplayName("a failed S3 delete reports the error")
    void deleteReportsFailureOnS3Error() {
        org.mockito.Mockito.doThrow(new RuntimeException("Access Denied"))
                .when(useCase).deleteObject("server", "bucket", "k.txt");

        Map<String, Object> resp = controller.deleteObject(
                new BucketeerController.ObjectDeleteRequest(null, "bucket", "k.txt"),
                mock(HttpSession.class));

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(duckDb.deletedKeys).isEmpty();
    }

    @Test
    @DisplayName("objectTags returns the tags for the selected server")
    void objectTagsReturnsTags() {
        when(useCase.getObjectTags("server", "bucket", "k.txt"))
                .thenReturn(Map.of("env", "prod"));

        Map<String, Object> resp = controller.objectTags("bucket", "k.txt");

        assertThat(resp.get("ok")).isEqualTo(true);
        assertThat(resp.get("tags")).isEqualTo(Map.of("env", "prod"));
    }

    @Test
    @DisplayName("objectTags reports an error when the S3 call fails")
    void objectTagsReportsFailureOnS3Error() {
        org.mockito.Mockito.doThrow(new RuntimeException("Access Denied"))
                .when(useCase).getObjectTags("server", "bucket", "k.txt");

        Map<String, Object> resp = controller.objectTags("bucket", "k.txt");

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(resp.get("error")).isEqualTo("Access Denied");
    }

    @Test
    @DisplayName("uploadFile rejects a file larger than the configured max file size without calling S3")
    void uploadRejectsOversizedFile() throws Exception {
        org.mockito.Mockito.when(appSettings.getMaxFileSizeMb()).thenReturn(1);
        MultipartFile big = new org.springframework.mock.web.MockMultipartFile(
                "file", "big.bin", "application/octet-stream", new byte[2 * 1024 * 1024]);

        Map<String, Object> resp = controller.uploadFile(big, "server", "bucket", "");

        assertThat(resp.get("success")).isEqualTo(false);
        assertThat(resp.get("error").toString()).contains("exceeds the configured max file size");
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
                .putObject(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("uploadFile logs the uploaded object key as target key, not as source key")
    void uploadLogsKeyAsTarget() {
        MultipartFile file = new org.springframework.mock.web.MockMultipartFile(
                "file", "a.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));

        Map<String, Object> resp = controller.uploadFile(file, "server", "bucket", "dir/");

        assertThat(resp.get("success")).isEqualTo(true);
        assertThat(actionHistory.entries).hasSize(1);
        ActionEntry entry = actionHistory.entries.get(0);
        assertThat(entry.action()).isEqualTo(ActionEntry.Action.UPLOAD);
        assertThat(entry.sourceKey()).isNull();
        assertThat(entry.targetKey()).isEqualTo("dir/a.txt");
        assertThat(entry.status()).isEqualTo(ActionEntry.Status.UPLOADED);
    }

    @Test
    @DisplayName("previewObject returns the content of a small text object")
    void previewReturnsSmallObject() {
        when(storage.downloadObject("server", "bucket", "dir/a.txt"))
                .thenReturn(new ByteArrayInputStream("hello\nworld".getBytes(StandardCharsets.UTF_8)));

        Map<String, Object> resp = controller.previewObject("bucket", "dir/a.txt");

        assertThat(resp.get("ok")).isEqualTo(true);
        assertThat(resp.get("content")).isEqualTo("hello\nworld");
        assertThat(resp.get("key")).isEqualTo("dir/a.txt");
    }

    @Test
    @DisplayName("previewObject rejects an oversized object without reading it completely")
    void previewRejectsOversizedObjectWithoutReadingAll() {
        CountingInputStream big = new CountingInputStream(BucketeerController.PREVIEW_MAX_BYTES * 3L);
        when(storage.downloadObject("server", "bucket", "big.csv")).thenReturn(big);

        Map<String, Object> resp = controller.previewObject("bucket", "big.csv");

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(resp.get("error").toString()).contains("File too large to preview");
        assertThat(big.bytesRead).isLessThanOrEqualTo(BucketeerController.PREVIEW_MAX_BYTES + 1L);
        assertThat(big.closed).isTrue();
    }

    @Test
    @DisplayName("previewObject rejects unsupported file types without calling S3")
    void previewRejectsUnsupportedType() {
        Map<String, Object> resp = controller.previewObject("bucket", "data.parquet");

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(resp.get("error").toString()).contains("cannot be previewed");
        verify(storage, never()).downloadObject(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("isPreviewable accepts text, table and config formats case-insensitively and rejects binary ones")
    void isPreviewableMatchesSupportedExtensions() {
        assertThat(BucketeerController.isPreviewable("dir/a.TSV")).isTrue();
        assertThat(BucketeerController.isPreviewable("x.ndjson")).isTrue();
        assertThat(BucketeerController.isPreviewable("x.jsonl")).isTrue();
        assertThat(BucketeerController.isPreviewable("conf/c.yml")).isTrue();
        assertThat(BucketeerController.isPreviewable("logs/d.log")).isTrue();
        assertThat(BucketeerController.isPreviewable("e.parquet")).isFalse();
        assertThat(BucketeerController.isPreviewable("f.json.gz")).isFalse();
        assertThat(BucketeerController.isPreviewable("noext")).isFalse();
        assertThat(BucketeerController.isPreviewable("dir.csv/noext")).isFalse();
        assertThat(BucketeerController.isPreviewable("trailingdot.")).isFalse();
    }

    @Test
    @DisplayName("clearQuery empties the cached objects and removes the query session attributes")
    void clearQueryStartsFresh() {
        HttpSession session = mock(HttpSession.class);

        Map<String, Object> resp = controller.clearQuery(session);

        assertThat(resp.get("ok")).isEqualTo(true);
        verify(session).removeAttribute(QueryContext.SESSION_KEY);
        verify(session).removeAttribute("bucketeer_query_params");
        verify(session).removeAttribute("bucketeer_snapshot_context");
    }

    // --- searchTarget: wildcard '*' vs. template prefixes ---

    @Test
    @DisplayName("searchTarget: template + wildcard lists under derived prefix, star not passed to template")
    void searchTargetTemplateWildcard() {
        when(useCase.resolveTemplate("data/{split(key, /, 2)}/", "2024/12/photo", "bucket"))
                .thenReturn("data/12/");

        BucketeerController.SearchTarget target =
                controller.searchTarget("data/{split(key, /, 2)}/", "2024/12/photo*", "bucket");

        assertThat(target.s3Prefix()).isEqualTo("data/12/");
        assertThat(target.keyFilter()).isNull();
        verify(useCase).resolveTemplate("data/{split(key, /, 2)}/", "2024/12/photo", "bucket");
    }

    @Test
    @DisplayName("searchTarget: template without wildcard appends key and matches exactly")
    void searchTargetTemplateExact() {
        when(useCase.resolveTemplate("data/{split(key, /, 2)}/", "2024/12/photo", "bucket"))
                .thenReturn("data/12/");

        BucketeerController.SearchTarget target =
                controller.searchTarget("data/{split(key, /, 2)}/", "2024/12/photo", "bucket");

        assertThat(target.s3Prefix()).isEqualTo("data/12/2024/12/photo");
        assertThat(target.keyFilter()).isEqualTo("data/12/2024/12/photo");
        verify(useCase).resolveTemplate("data/{split(key, /, 2)}/", "2024/12/photo", "bucket");
    }

    @Test
    @DisplayName("searchTarget: literal prefix + wildcard appends star-less key")
    void searchTargetLiteralWildcard() {
        when(useCase.resolveTemplate("data/", "2024", "bucket")).thenReturn("data/");

        BucketeerController.SearchTarget target =
                controller.searchTarget("data/", "2024*", "bucket");

        assertThat(target.s3Prefix()).isEqualTo("data/2024");
        assertThat(target.keyFilter()).isNull();
    }

    @Test
    @DisplayName("searchTarget: literal prefix without wildcard matches exactly")
    void searchTargetLiteralExact() {
        when(useCase.resolveTemplate("data/", "2024", "bucket")).thenReturn("data/");

        BucketeerController.SearchTarget target =
                controller.searchTarget("data/", "2024", "bucket");

        assertThat(target.s3Prefix()).isEqualTo("data/2024");
        assertThat(target.keyFilter()).isEqualTo("data/2024");
    }

    @Test
    @DisplayName("searchTarget: empty key browses the normalized resolved prefix")
    void searchTargetEmptyKey() {
        when(useCase.resolveTemplate("data/", "", "bucket")).thenReturn("data/");

        BucketeerController.SearchTarget target =
                controller.searchTarget("data/", "", "bucket");

        assertThat(target.s3Prefix()).isEqualTo("data/");
        assertThat(target.keyFilter()).isNull();
    }

    @Test
    @DisplayName("searchTarget: key of just '*' browses the normalized resolved prefix")
    void searchTargetJustStar() {
        when(useCase.resolveTemplate("data/", "", "bucket")).thenReturn("data/");

        BucketeerController.SearchTarget target =
                controller.searchTarget("data/", "*", "bucket");

        assertThat(target.s3Prefix()).isEqualTo("data/");
        assertThat(target.keyFilter()).isNull();
        verify(useCase).resolveTemplate("data/", "", "bucket");
    }

    @Test
    @DisplayName("searchTarget: escaped literal braces are not treated as a template")
    void searchTargetEscapedBracesAreLiteral() {
        when(useCase.resolveTemplate("data/\\{foo\\}/", "2024", "bucket")).thenReturn("data/\\{foo\\}/");

        BucketeerController.SearchTarget target =
                controller.searchTarget("data/\\{foo\\}/", "2024*", "bucket");

        assertThat(target.s3Prefix()).isEqualTo("data/\\{foo\\}/2024");
        assertThat(target.keyFilter()).isNull();
    }

    @Test
    @DisplayName("scanPrefixes returns prefixes for the selected server using the requested limit")
    void scanPrefixesReturnsPrefixes() {
        when(useCase.scanPrefixes("server", "bucket", "data/", 25, "tok"))
                .thenReturn(new PrefixScan(List.of("data/2024/", "data/2025/"), "next-tok", true));
        when(useCase.countPrefixes("server", "bucket", List.of("data/")))
                .thenReturn(List.of("2"));

        Map<String, Object> resp = controller.scanPrefixes(null, "bucket", "data/", "25", "tok");

        assertThat(resp.get("prefixes")).isEqualTo(List.of("data/2024/", "data/2025/"));
        assertThat(resp.get("pathCounts")).isEqualTo(List.of("2"));
        assertThat(resp.get("hasMore")).isEqualTo(true);
        assertThat(resp.get("nextToken")).isEqualTo("next-tok");
    }

    @Test
    @DisplayName("scanPrefixes passes an empty token as null to the service")
    void scanPrefixesEmptyTokenBecomesNull() {
        when(useCase.scanPrefixes("server", "bucket", "", 0, null))
                .thenReturn(new PrefixScan(List.of(), null, false));

        Map<String, Object> resp = controller.scanPrefixes(null, "bucket", "", null, "");

        assertThat(resp.get("prefixes")).isEqualTo(List.of());
        assertThat(resp.get("pathCounts")).isEqualTo(List.of());
        assertThat(resp.get("hasMore")).isEqualTo(false);
        verify(useCase).scanPrefixes("server", "bucket", "", 0, null);
    }

    @Test
    @DisplayName("scanPrefixes uses an explicitly passed server instead of the session server")
    void scanPrefixesUsesExplicitServer() {
        when(useCase.scanPrefixes("other", "bucket", "", 0, null))
                .thenReturn(new PrefixScan(List.of("x/"), null, false));

        Map<String, Object> resp = controller.scanPrefixes("other", "bucket", "", null, null);

        assertThat(resp.get("prefixes")).isEqualTo(List.of("x/"));
        verify(useCase).scanPrefixes("other", "bucket", "", 0, null);
    }

    @Test
    @DisplayName("scanPrefixes requires a bucket")
    void scanPrefixesRequiresBucket() {
        Map<String, Object> resp = controller.scanPrefixes(null, null, "", null, null);

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(resp.get("error")).isEqualTo("Bucket is required");
    }

    @Test
    @DisplayName("scanPrefixes reports guard and scan failures")
    void scanPrefixesReportsFailure() {
        org.mockito.Mockito.doThrow(new IllegalArgumentException("Scan depth exceeds configured maximum of 10 levels"))
                .when(useCase).scanPrefixes(org.mockito.ArgumentMatchers.eq("server"),
                        org.mockito.ArgumentMatchers.eq("bucket"),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.any());

        Map<String, Object> resp = controller.scanPrefixes(null, "bucket", "a/b/c/d/e/f/g/h/i/j/k/", null, null);

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(resp.get("error").toString()).contains("maximum of 10");
    }

    @Test
    @DisplayName("queryStatus includes the listing report of the finished query")
    void queryStatusIncludesListingReport() {
        QueryContext qc = new QueryContext();
        qc.setListingReport(new ListingReport("server", "bucket", "data/",
                Instant.parse("2026-10-06T09:30:00Z"), 4,
                ListingReport.Decision.PARALLEL, 1000, 2, 2, false));
        qc.done();
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute(QueryContext.SESSION_KEY)).thenReturn(qc);

        Map<String, Object> resp = controller.queryStatus(session);

        assertThat(resp.get("status")).isEqualTo("DONE");
        assertThat(resp.get("report")).isSameAs(qc.getListingReport());
    }

    @Test
    @DisplayName("queryStatus reports a null listing report without a query context")
    void queryStatusWithoutContextHasNullReport() {
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute(QueryContext.SESSION_KEY)).thenReturn(null);

        Map<String, Object> resp = controller.queryStatus(session);

        assertThat(resp.get("status")).isEqualTo("IDLE");
        assertThat(resp.get("report")).isNull();
        assertThat(resp.get("startedAt")).isNull();
        assertThat(resp.get("finishedAt")).isNull();
    }

    @Test
    @DisplayName("queryStatus reports the timestamps of a finished query")
    void queryStatusIncludesTimestamps() {
        QueryContext qc = new QueryContext();
        qc.start();
        qc.done();
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute(QueryContext.SESSION_KEY)).thenReturn(qc);

        Map<String, Object> resp = controller.queryStatus(session);

        assertThat(resp.get("status")).isEqualTo("DONE");
        assertThat(resp.get("startedAt")).isNotNull();
        assertThat(resp.get("finishedAt")).isNotNull();
        Instant started = Instant.parse((String) resp.get("startedAt"));
        Instant finished = Instant.parse((String) resp.get("finishedAt"));
        assertThat(finished).isAfterOrEqualTo(started);
    }

    @Test
    @DisplayName("cancelQuery aborts a running query and reports CANCELLED")
    void cancelRunningQueryMarksCancelled() {
        QueryContext qc = new QueryContext();
        qc.start();
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute(QueryContext.SESSION_KEY)).thenReturn(qc);

        Map<String, Object> resp = controller.cancelQuery(session);

        assertThat(resp.get("status")).isEqualTo("CANCELLED");
        assertThat(qc.isCancelled()).isTrue();
        assertThat(qc.getObjectsFound()).isZero();
        assertThat(resp.get("error")).isEqualTo("");
    }

    @Test
    @DisplayName("cancelQuery is a no-op without a query context")
    void cancelWithoutContextIsIdle() {
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute(QueryContext.SESSION_KEY)).thenReturn(null);

        Map<String, Object> resp = controller.cancelQuery(session);

        assertThat(resp.get("status")).isEqualTo("IDLE");
    }

    @Test
    @DisplayName("cancelQuery leaves a finished query untouched")
    void cancelFinishedQueryIsNoOp() {
        QueryContext qc = new QueryContext();
        qc.start();
        qc.done();
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute(QueryContext.SESSION_KEY)).thenReturn(qc);

        Map<String, Object> resp = controller.cancelQuery(session);

        assertThat(resp.get("status")).isEqualTo("DONE");
        assertThat(qc.isCancelled()).isFalse();
    }

    @Test
    @DisplayName("a cancelled search task marks the query context CANCELLED, not ERROR")
    void cancelledSearchTaskMarksContextCancelled() {
        when(useCase.availableFunctions()).thenReturn(List.of());
        when(useCase.fetchAllObjects(any(), any(), any(), anyLong(), any(), any()))
                .thenAnswer(inv -> { throw new QueryCancelledException(); });
        HttpSession session = mock(HttpSession.class);
        AtomicReference<QueryContext> controllerQc = new AtomicReference<>();
        doAnswer(inv -> {
            controllerQc.set(inv.getArgument(1));
            return null;
        }).when(session).setAttribute(eq(QueryContext.SESSION_KEY), any());

        BucketeerController c = new BucketeerController(useCase, storage,
                new SessionContext() {
                    @Override
                    public String getSelectedServer() {
                        return "server";
                    }
                }, duckDb, new ThreadPoolTaskExecutor() {
                    @Override
                    public void execute(Runnable task) {
                        task.run();
                    }
                }, new RecordingActionHistory(), appSettings);
        c.index("bucket", "data/", null, true, 0, session, mock(Model.class));

        verify(useCase, org.mockito.Mockito.atLeastOnce())
                .fetchAllObjects(any(), any(), any(), anyLong(), any(), any());

        assertThat(controllerQc.get()).isNotNull();
        assertThat(controllerQc.get().getStatus()).isEqualTo(QueryContext.Status.CANCELLED);

        when(session.getAttribute(QueryContext.SESSION_KEY)).thenReturn(controllerQc.get());
        Map<String, Object> resp = controller.queryStatus(session);
        assertThat(resp.get("status")).isEqualTo("CANCELLED");
        assertThat(resp.get("error")).isEqualTo("");
    }

    /** Endless-looking stream of {@code size} bytes that records how much was read and whether it was closed. */

    @Test
    @DisplayName("uploadFile on a read-only server is refused without calling S3 or logging")
    void uploadRefusedOnReadOnlyServer() {
        when(storage.isReadOnly("server")).thenReturn(true);
        MultipartFile file = new org.springframework.mock.web.MockMultipartFile(
                "file", "a.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));

        Map<String, Object> resp = controller.uploadFile(file, "server", "bucket", "");

        assertThat(resp.get("success")).isEqualTo(false);
        assertThat(resp.get("error").toString()).contains("read-only");
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
                .putObject(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        assertThat(actionHistory.entries).isEmpty();
    }

    @Test
    @DisplayName("deleteObject on a read-only server is refused without calling the use case")
    void deleteRefusedOnReadOnlyServer() {
        when(useCase.isReadOnly("server")).thenReturn(true);

        Map<String, Object> resp = controller.deleteObject(
                new BucketeerController.ObjectDeleteRequest(null, "bucket", "k.txt"),
                mock(HttpSession.class));

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(resp.get("error").toString()).contains("read-only");
        org.mockito.Mockito.verify(useCase, org.mockito.Mockito.never()).deleteObject(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        assertThat(actionHistory.entries).isEmpty();
    }

    @Test
    @DisplayName("moveObject on a read-only server is refused without calling the use case")
    void moveRefusedOnReadOnlyServer() {
        when(useCase.isReadOnly("server")).thenReturn(true);

        Map<String, Object> resp = controller.moveObject(
                new BucketeerController.ObjectMoveRequest(null, "bucket", "a/old.txt", "new/"),
                mock(HttpSession.class));

        assertThat(resp.get("ok")).isEqualTo(false);
        assertThat(resp.get("error").toString()).contains("read-only");
        org.mockito.Mockito.verify(useCase, org.mockito.Mockito.never()).moveObject(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        assertThat(actionHistory.entries).isEmpty();
    }

    private static class CountingInputStream extends InputStream {
        private final long size;
        long bytesRead;
        boolean closed;

        CountingInputStream(long size) {
            this.size = size;
        }

        @Override
        public int read() {
            if (bytesRead >= size) return -1;
            bytesRead++;
            return 'x';
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) return 0;
            if (bytesRead >= size) return -1;
            int n = (int) Math.min(len, size - bytesRead);
            java.util.Arrays.fill(b, off, off + n, (byte) 'x');
            bytesRead += n;
            return n;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    @DisplayName("selecting an unknown (e.g. deleted) server changes nothing")
    void selectUnknownServerIsIgnored() {
        when(useCase.serverNames()).thenReturn(List.of("a", "b"));
        SessionContext ctx = new SessionContext();
        ctx.setSelectedServer("a");
        DuckDbRepository db = mock(DuckDbRepository.class);
        BucketeerController c = new BucketeerController(useCase, storage, ctx, db,
                new ThreadPoolTaskExecutor(), new RecordingActionHistory(), appSettings);
        org.springframework.mock.web.MockHttpServletResponse response =
                new org.springframework.mock.web.MockHttpServletResponse();

        String view = c.selectServer("deleted", mock(HttpSession.class), response);

        assertThat(view).isEqualTo("redirect:/");
        assertThat(ctx.getSelectedServer()).isEqualTo("a");
        assertThat(response.getHeader("Set-Cookie")).isNull();
        verify(db, never()).clear();
    }

    @Test
    @DisplayName("selecting a known server switches the session and writes the cookie")
    void selectKnownServerSwitches() {
        when(useCase.serverNames()).thenReturn(List.of("a", "b"));
        SessionContext ctx = new SessionContext();
        ctx.setSelectedServer("a");
        BucketeerController c = new BucketeerController(useCase, storage, ctx,
                mock(DuckDbRepository.class), new ThreadPoolTaskExecutor(),
                new RecordingActionHistory(), appSettings);
        org.springframework.mock.web.MockHttpServletResponse response =
                new org.springframework.mock.web.MockHttpServletResponse();

        c.selectServer("b", mock(HttpSession.class), response);

        assertThat(ctx.getSelectedServer()).isEqualTo("b");
        assertThat(response.getHeader("Set-Cookie")).contains("bucketeer_server=b");
    }

    private static class RecordingDuckDb extends DuckDbRepository {
        final List<String> deletedKeys = new ArrayList<>();
        boolean failDelete;

        @Override
        public long deleteByKey(String bucket, String key) {
            if (failDelete) {
                throw new RuntimeException("cache failure");
            }
            deletedKeys.add(bucket);
            deletedKeys.add(key);
            return 1;
        }
    }

    private static class RecordingActionHistory extends ActionHistory {
        final List<ActionEntry> entries = new ArrayList<>();

        @Override
        public void append(ActionEntry entry) {
            entries.add(entry);
        }
    }
}
