package io.github.uwegeercken.bucketeer.adapter.in.web;

import io.github.uwegeercken.bucketeer.domain.model.ActionEntry;
import io.github.uwegeercken.bucketeer.domain.model.S3Object;
import io.github.uwegeercken.bucketeer.domain.port.in.BucketeerUseCase;
import io.github.uwegeercken.bucketeer.domain.port.out.ReadOnlyServerException;
import io.github.uwegeercken.bucketeer.domain.port.out.S3StoragePort;
import io.github.uwegeercken.bucketeer.domain.template.LabelTemplate;
import io.github.uwegeercken.bucketeer.infrastructure.db.DuckDbRepository;
import io.github.uwegeercken.bucketeer.infrastructure.history.ActionHistory;
import io.github.uwegeercken.bucketeer.infrastructure.config.AppSettings;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Controller
public class BucketeerController {

    private static final Logger log = LoggerFactory.getLogger(BucketeerController.class);

    /** A literal '{' is only a template marker when it is not escaped with a backslash. */
    private static final Pattern UNESCAPED_OPEN_BRACE = Pattern.compile("(?<!\\\\)\\{");

    /** Largest object (in bytes) the preview dialog loads; larger objects are rejected. */
    static final int PREVIEW_MAX_BYTES = 20 * 1024 * 1024;

    /** File extensions (lower case, without dot) the preview dialog can show. Keep in sync with PREVIEW_EXTS in layout.html. */
    static final java.util.Set<String> PREVIEW_EXTENSIONS = java.util.Set.of(
            "csv", "tsv", "json", "jsonl", "ndjson", "txt", "log", "md", "xml", "yaml", "yml",
            "properties", "ini", "conf", "toml", "sql", "html", "htm");

    /** True if the key's extension (case-insensitive) is one the preview dialog supports. */
    static boolean isPreviewable(String key) {
        if (key == null) return false;
        int dot = key.lastIndexOf('.');
        if (dot < 0 || dot == key.length() - 1 || key.indexOf('/', dot) >= 0) return false;
        return PREVIEW_EXTENSIONS.contains(key.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
    }

    private final BucketeerUseCase bucketeerUseCase;
    private final S3StoragePort s3StoragePort;
    private final SessionContext sessionContext;
    private final DuckDbRepository duckDb;
    private final ThreadPoolTaskExecutor executor;
    private final ActionHistory actionHistory;
    private final AppSettings appSettings;

    public BucketeerController(BucketeerUseCase bucketeerUseCase,
                               S3StoragePort s3StoragePort,
                               SessionContext sessionContext,
                               DuckDbRepository duckDb,
                               @Qualifier("taskExecutor") ThreadPoolTaskExecutor executor,
                               ActionHistory actionHistory,
                               AppSettings appSettings) {
        this.bucketeerUseCase = bucketeerUseCase;
        this.s3StoragePort    = s3StoragePort;
        this.sessionContext   = sessionContext;
        this.duckDb           = duckDb;
        this.executor         = executor;
        this.actionHistory    = actionHistory;
        this.appSettings      = appSettings;
    }

    @GetMapping("/")
    public String index(
            @RequestParam(required = false) String bucket,
            @RequestParam(required = false) String prefix,
            @RequestParam(required = false) String key,
            @RequestParam(required = false) Boolean search,
            @RequestParam(required = false, defaultValue = "0") long maxObjects,
            HttpSession session,
            Model model) {

        String currentServer = sessionContext.getSelectedServer();

        model.addAttribute("availableFunctions", bucketeerUseCase.availableFunctions());
        model.addAttribute("bucket", bucket);
        model.addAttribute("prefix", prefix);
        model.addAttribute("key", key);

        String tooltipText = "<strong>Available functions:</strong><br/>" +
                bucketeerUseCase.availableFunctions().stream()
                        .map(f -> "<code>{" + f + "(ref, ...)}</code>")
                        .collect(Collectors.joining("<br/>"));
        List<LabelTemplate> prefixVariables = appSettings.getLabelTemplates();
        if (prefixVariables != null && !prefixVariables.isEmpty()) {
            tooltipText += "<br/><strong>Prefix variables:</strong><br/>" +
                    prefixVariables.stream()
                            .map(v -> "<code>@{" + v.name() + "}</code>")
                            .collect(Collectors.joining("<br/>"));
        }
        model.addAttribute("tooltipText", tooltipText);

        if (Boolean.TRUE.equals(search) && currentServer != null && StringUtils.hasText(bucket)) {

            SearchTarget target = searchTarget(prefix, key, bucket);

            final String finalS3Prefix  = target.s3Prefix();
            final String finalKeyFilter = target.keyFilter();
            final String finalServer    = currentServer;
            final String finalBucket    = bucket;

            // create QueryContext as plain object and store in session
            QueryContext qc = new QueryContext();
            session.setAttribute(QueryContext.SESSION_KEY, qc);

            // store query parameters for snapshot matching
            QueryParams qp = new QueryParams(currentServer, bucket, prefix, key, null, null, null);
            session.setAttribute("bucketeer_query_params", qp);
            session.removeAttribute("bucketeer_snapshot_context");

            duckDb.clear();
            qc.start();

            executor.execute(() -> {
                try {
                    boolean limitReached = bucketeerUseCase.fetchAllObjects(
                            finalServer, finalBucket, finalS3Prefix,
                            Math.max(0, maxObjects),
                            page -> {
                                if (qc.isCancelled()) {
                                    throw new QueryCancelledException();
                                }
                                List<S3Object> filtered = page.objects().stream()
                                        .filter(obj -> !obj.key().endsWith("/"))
                                        .filter(obj -> finalKeyFilter == null ||
                                                obj.key().equals(finalKeyFilter))
                                        .toList();
                                duckDb.insertBatch(filtered);
                                qc.incrementFound(filtered.size());
                            },
                            qc::setListingReport);
                    if (limitReached) {
                        qc.limitReached();
                        log.info("Query limit of {} objects reached for {}/{}",
                                maxObjects, finalServer, finalBucket);
                    }
                    // the cancel endpoint may have set CANCELLED while this page was
                    // in flight - do not overwrite it with DONE
                    if (qc.isCancelled()) {
                        qc.markCancelled();
                    } else {
                        qc.done();
                    }
                } catch (QueryCancelledException e) {
                    log.info("Query cancelled for {}/{} '{}'", finalServer, finalBucket, finalS3Prefix);
                    qc.markCancelled();
                } catch (Exception e) {
                    log.error("Query failed for server {}/{}: {}", finalServer, finalBucket, e.getMessage());
                    qc.error(e.getMessage());
                }
            });

            model.addAttribute("queryStarted", true);
        } else {
            QueryContext qc = (QueryContext) session.getAttribute(QueryContext.SESSION_KEY);
            if (qc != null && qc.getStatus() == QueryContext.Status.DONE && duckDb.count() > 0) {
                model.addAttribute("queryStarted", true);
            }
            SnapshotMeta snapshotMeta = (SnapshotMeta) session.getAttribute("bucketeer_snapshot_context");
            if (snapshotMeta != null) {
                model.addAttribute("snapshotServer",    snapshotMeta.serverName() != null ? snapshotMeta.serverName() : "");
                model.addAttribute("snapshotBucket",    snapshotMeta.bucket() != null ? snapshotMeta.bucket() : "");
                model.addAttribute("snapshotPrefix",    snapshotMeta.prefix() != null ? snapshotMeta.prefix() : "");
                model.addAttribute("snapshotCreatedAt", snapshotMeta.createdAt() != null ? snapshotMeta.createdAt().toString() : "");
                model.addAttribute("snapshotName",      snapshotMeta.name() != null ? snapshotMeta.name() : "");
                model.addAttribute("snapshotRowCount",  snapshotMeta.rowCount());
            }
        }

        return "index";
    }

    /**
     * Builds the S3 listing prefix and key filter for a search.
     *
     * A trailing '*' on the key signals a wildcard (prefix) search. The '*' is stripped before the
     * prefix template is resolved, so template functions never see a literal asterisk.
     * When the prefix is a template, the wildcard lists everything under the derived (resolved)
     * prefix without appending the key; for a literal prefix the star-less key is appended as before.
     * Without a wildcard the full key is appended and matched exactly.
     */
    public SearchTarget searchTarget(String prefix, String key, String bucket) {
        boolean wildcard   = key != null && key.endsWith("*");
        String effectiveKey = wildcard ? key.substring(0, key.length() - 1) : key;

        String resolvedPrefix = bucketeerUseCase.resolveTemplate(prefix, effectiveKey, bucket);
        String normalizedPrefix = StringUtils.hasText(resolvedPrefix) && !resolvedPrefix.endsWith("/")
                ? resolvedPrefix + "/" : resolvedPrefix;

        boolean isTemplate = prefix != null && UNESCAPED_OPEN_BRACE.matcher(prefix).find();

        String s3Prefix  = normalizedPrefix;
        String keyFilter = null;

        if (StringUtils.hasText(effectiveKey)) {
            if (!wildcard) {
                s3Prefix  = normalizedPrefix + effectiveKey;
                keyFilter = s3Prefix;
            } else if (!isTemplate) {
                s3Prefix = normalizedPrefix + effectiveKey;
            }
        }
        return new SearchTarget(s3Prefix, keyFilter);
    }

    record SearchTarget(String s3Prefix, String keyFilter) {
    }

    @PostMapping("/session/server")
    public String selectServer(@RequestParam String serverName, HttpSession session,
                               HttpServletResponse response) {
        if (!bucketeerUseCase.serverNames().contains(serverName)) {
            log.warn("Ignoring selection of unknown server '{}'", serverName);
            return "redirect:/";
        }
        sessionContext.setSelectedServer(serverName);
        SelectedServerInterceptor.writeCookie(response, serverName);
        duckDb.clear();
        session.removeAttribute(QueryContext.SESSION_KEY);
        session.removeAttribute("bucketeer_query_params");
        session.removeAttribute("bucketeer_snapshot_context");
        return "redirect:/";
    }

    @GetMapping(value = "/api/server-names", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public List<String> listServerNames() {
        try {
            return bucketeerUseCase.serverNames();
        } catch (Exception e) {
            log.error("Failed to list server names: {}", e.getMessage());
            return List.of();
        }
    }

    @GetMapping(value = "/api/buckets", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public List<String> listBuckets(@RequestParam(required = false) String serverName) {
        String server = (serverName != null && !serverName.isBlank()) ? serverName : sessionContext.getSelectedServer();
        if (server == null) return List.of();
        try {
            return bucketeerUseCase.listBuckets(server);
        } catch (Exception e) {
            log.error("Failed to list buckets for server {}: {}", server, e.getMessage());
            return List.of();
        }
    }

    @GetMapping(value = "/api/query/status", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> queryStatus(HttpSession session) {
        QueryContext qc = (QueryContext) session.getAttribute(QueryContext.SESSION_KEY);
        return statusPayload(qc);
    }

    /**
     * Aborts the currently running search. No-op when there is no query context or the
     * query already reached a terminal state. The status flips to CANCELLED immediately
     * so the browser can react without waiting for the fetch loop to notice; the running
     * task confirms the transition idempotently and never overwrites it with DONE.
     */
    @PostMapping(value = "/api/query/cancel", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> cancelQuery(HttpSession session) {
        QueryContext qc = (QueryContext) session.getAttribute(QueryContext.SESSION_KEY);
        if (qc != null && qc.getStatus() == QueryContext.Status.RUNNING) {
            qc.cancel();
            qc.markCancelled();
        }
        return statusPayload(qc);
    }

    private static Map<String, Object> statusPayload(QueryContext qc) {
        if (qc == null) {
            Map<String, Object> idle = new HashMap<>();
            idle.put("status", "IDLE");
            idle.put("objectsFound", 0L);
            idle.put("error", "");
            idle.put("limitReached", false);
            idle.put("report", null);
            idle.put("startedAt", null);
            idle.put("finishedAt", null);
            return idle;
        }
        Map<String, Object> result = new HashMap<>();
        result.put("status", qc.getStatus().name());
        result.put("objectsFound", qc.getObjectsFound());
        result.put("limitReached", qc.isLimitReached());
        result.put("error", qc.getErrorMessage() != null ? qc.getErrorMessage() : "");
        result.put("report", qc.getListingReport());
        result.put("startedAt", qc.getStartedAt() != null ? qc.getStartedAt().toString() : null);
        result.put("finishedAt", qc.getFinishedAt() != null ? qc.getFinishedAt().toString() : null);
        return result;
    }

    @GetMapping(value = "/api/query/results", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> queryResults(
            @RequestParam(required = false) String keyFilter,
            @RequestParam(required = false) Double minSizeKb,
            @RequestParam(required = false) Double maxSizeKb,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int pageSize,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir) {

        List<S3Object> results = duckDb.query(keyFilter, minSizeKb, maxSizeKb, dateFrom, dateTo, page, pageSize, sortBy, sortDir);
        long total = duckDb.queryCount(keyFilter, minSizeKb, maxSizeKb, dateFrom, dateTo);

        DuckDbRepository.DateRange dateRange = duckDb.queryDateRange(keyFilter, minSizeKb, maxSizeKb, dateFrom, dateTo);
        DuckDbRepository.SizeRange sizeRange = duckDb.querySizeRange(keyFilter, minSizeKb, maxSizeKb, dateFrom, dateTo);
        List<DuckDbRepository.FileTypeCount> fileTypes = duckDb.queryFileTypeDistribution(keyFilter, minSizeKb, maxSizeKb, dateFrom, dateTo);


        List<Map<String, Object>> rows = results.stream()
                .map(obj -> Map.<String, Object>of(
                        "key",          obj.key(),
                        "bucket",       obj.bucket(),
                        "sizeBytes",    obj.sizeBytes(),
                        "sizeKb",       String.format("%.2f", obj.sizeBytes() / 1024.0),
                        "lastModified", obj.lastModified() != null ? obj.lastModified().toString() : "",
                        "etag",         obj.etag() != null ? obj.etag() : ""
                ))
                .toList();

        Map<String, Object> response = new java.util.HashMap<>();
        response.put("rows", rows);
        response.put("total", total);
        response.put("page", page);
        response.put("pageSize", pageSize);
        response.put("hasMore", (long)(page + 1) * pageSize < total);
        response.put("minDate", dateRange.min() != null ? dateRange.min().toString() : null);
        response.put("maxDate", dateRange.max() != null ? dateRange.max().toString() : null);
        response.put("minSizeBytes", sizeRange.min());
        response.put("maxSizeBytes", sizeRange.max());
        response.put("fileTypes", fileTypes.stream()
                .map(ft -> Map.<String, Object>of("ext", ft.ext(), "count", ft.count()))
                .toList());
        return response;
    }

    @PostMapping(value = "/api/query/clear", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> clearQuery(HttpSession session) {
        duckDb.clear();
        session.removeAttribute(QueryContext.SESSION_KEY);
        session.removeAttribute("bucketeer_query_params");
        session.removeAttribute("bucketeer_snapshot_context");
        return Map.of("ok", true);
    }

    @PostMapping(value = "/api/upload", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> uploadFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam String serverName,
            @RequestParam String bucket,
            @RequestParam(required = false, defaultValue = "") String prefix) {
        String filename = StringUtils.hasText(file.getOriginalFilename()) ? file.getOriginalFilename() : "upload";
        String key = prefix.isEmpty() ? filename : (prefix.endsWith("/") ? prefix + filename : prefix + "/" + filename);
        String server = resolveServer(serverName);
        if (s3StoragePort.isReadOnly(server)) {
            return Map.of("success", false, "error", ReadOnlyServerException.message(server));
        }
        long maxFileBytes = appSettings.getMaxFileSizeMb() * 1024L * 1024L;
        if (file.getSize() > maxFileBytes) {
            String msg = "File '" + filename + "' (" + file.getSize() + " bytes) exceeds the configured max file size of "
                    + appSettings.getMaxFileSizeMb() + " MB.";
            log.warn(msg);
            actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.UPLOAD, ActionEntry.Origin.RESULTS,
                    null, server, bucket, null, key, ActionEntry.Status.FAILED, msg));
            return Map.of("success", false, "error", msg);
        }
        try {
            s3StoragePort.putObject(server, bucket, key, file.getBytes());
            actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.UPLOAD, ActionEntry.Origin.RESULTS,
                    null, server, bucket, null, key, ActionEntry.Status.UPLOADED, null));
            return Map.of("success", true, "key", key, "size", file.getSize());
        } catch (Exception e) {
            log.error("Upload failed for {}/{}: {}", bucket, key, e.getMessage());
            actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.UPLOAD, ActionEntry.Origin.RESULTS,
                    null, server, bucket, null, key, ActionEntry.Status.FAILED, e.getMessage()));
            return Map.of("success", false, "error", e.getMessage());
        }
    }

    @GetMapping("/api/query/export")
    public void exportParquet(
            @RequestParam(required = false) String keyFilter,
            @RequestParam(required = false) Double minSizeKb,
            @RequestParam(required = false) Double maxSizeKb,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(required = false) String bucket,
            HttpServletResponse response) throws IOException {

        String timestamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String bucketPart = (bucket != null && !bucket.isBlank())
                ? bucket.replaceAll("[^a-zA-Z0-9_-]", "_") + "-" : "";
        String filename = "bucketeer-" + bucketPart + timestamp + ".parquet";

        java.nio.file.Path exportDir = java.nio.file.Path.of(
                System.getProperty("user.home"), ".bucketeer", "exports");
        try {
            java.nio.file.Files.createDirectories(exportDir);
        } catch (IOException e) {
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "Could not create export directory: " + e.getMessage());
            return;
        }

        java.nio.file.Path exportPath = exportDir.resolve(filename);

        try {
            long count = duckDb.exportToParquet(exportPath.toString(),
                    keyFilter, minSizeKb, maxSizeKb, dateFrom, dateTo);

            response.setContentType("application/octet-stream");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
            response.setHeader("X-Export-Count", String.valueOf(count));

            try (InputStream in = java.nio.file.Files.newInputStream(exportPath)) {
                in.transferTo(response.getOutputStream());
            }
        } finally {
            // delete temp file after streaming
            try { java.nio.file.Files.deleteIfExists(exportPath); }
            catch (IOException e) { log.error("Could not delete export file: {}: {}", exportPath, e.getMessage()); }
        }
    }

    @GetMapping(value = "/api/resolve-prefix", produces = MediaType.TEXT_PLAIN_VALUE)
    @ResponseBody
    public String resolvePrefix(
            @RequestParam(required = false) String prefix,
            @RequestParam(required = false) String key,
            @RequestParam(required = false) String bucket) {
        if (!StringUtils.hasText(prefix)) return "";
        try {
            return bucketeerUseCase.resolveTemplate(prefix, key, bucket);
        } catch (Exception e) {
            return "";
        }
    }

    @GetMapping(value = "/api/validate-prefix", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> validatePrefix(
            @RequestParam(required = false) String prefix,
            @RequestParam(required = false) String key,
            @RequestParam(required = false) String bucket) {
        if (!StringUtils.hasText(prefix)) return Map.of("valid", true, "error", "");
        String previewKey = key != null && key.endsWith("*") ? key.substring(0, key.length() - 1) : key;
        List<String> problems = bucketeerUseCase.validateTemplate(prefix, previewKey, bucket);
        if (problems.isEmpty()) return Map.of("valid", true, "error", "");
        return Map.of("valid", false, "error", String.join("; ", problems));
    }

    @GetMapping(value = "/api/scan-prefixes", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> scanPrefixes(
            @RequestParam(required = false) String serverName,
            @RequestParam(required = false) String bucket,
            @RequestParam(required = false) String prefix,
            @RequestParam(required = false) String maxPrefixes,
            @RequestParam(required = false) String continuationToken) {
        if (!StringUtils.hasText(bucket)) {
            return Map.of("ok", false, "error", "Bucket is required");
        }
        // Upload- und Move-Dialog koennen einen anderen Server als den der Session scannen.
        String server = StringUtils.hasText(serverName) ? serverName : sessionContext.getSelectedServer();
        if (server == null) {
            return Map.of("ok", false, "error", "No server selected");
        }
        try {
            long limit = 0;
            if (StringUtils.hasText(maxPrefixes)) {
                limit = Long.parseLong(maxPrefixes);
            }
            String token = StringUtils.hasText(continuationToken) ? continuationToken : null;
            var scan = bucketeerUseCase.scanPrefixes(server, bucket, prefix, Math.max(0, limit), token);
            List<String> pathCounts = List.of();
            if (StringUtils.hasText(prefix)) {
                String agg = "";
                List<String> segments = new ArrayList<>();
                for (String segment : prefix.split("/")) {
                    if (!segment.isBlank()) {
                        agg += segment + "/";
                        segments.add(agg);
                    }
                }
                pathCounts = bucketeerUseCase.countPrefixes(server, bucket, segments);
            }
            return Map.of(
                    "ok", true,
                    "prefixes", scan.prefixes(),
                    "pathCounts", pathCounts,
                    "hasMore", scan.truncated(),
                    "nextToken", scan.nextContinuationToken() != null ? scan.nextContinuationToken() : "");
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (Exception e) {
            log.error("Failed to scan prefixes {}/{} '{}': {}", server, bucket, prefix, e.getMessage());
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    @GetMapping("/download")
    public void download(
            @RequestParam String bucket,
            @RequestParam String key,
            HttpServletResponse response) throws IOException {

        String currentServer = sessionContext.getSelectedServer();
        if (currentServer == null) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "No server selected");
            return;
        }
        String filename = key.contains("/") ? key.substring(key.lastIndexOf('/') + 1) : key;
        response.setContentType("application/octet-stream");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        try (InputStream in = s3StoragePort.downloadObject(currentServer, bucket, key)) {
            in.transferTo(response.getOutputStream());
        }
    }

    @PostMapping(value = "/api/object/delete", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> deleteObject(@RequestBody ObjectDeleteRequest req, HttpSession session) {
        if (req == null || !StringUtils.hasText(req.bucket()) || !StringUtils.hasText(req.key())) {
            return Map.of("ok", false, "error", "Bucket and key are required");
        }
        String server = resolveServer(req.serverName());
        if (bucketeerUseCase.isReadOnly(server)) {
            return Map.of("ok", false, "error", ReadOnlyServerException.message(server));
        }
        try {
            bucketeerUseCase.deleteObject(server, req.bucket(), req.key());
        } catch (Exception e) {
            log.error("Delete failed for {}/{}: {}", req.bucket(), req.key(), e.getMessage());
            actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.DELETE, ActionEntry.Origin.RESULTS,
                    null, server, req.bucket(), req.key(), null, ActionEntry.Status.FAILED, e.getMessage()));
            return Map.of("ok", false, "error", e.getMessage());
        }
        try {
            duckDb.deleteByKey(req.bucket(), req.key());
            CartController.removeItem(session, server, req.bucket(), req.key());
        } catch (Exception e) {
            log.error("Failed to update results/cart after delete {}/{}: {}", req.bucket(), req.key(), e.getMessage());
        }
        actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.DELETE, ActionEntry.Origin.RESULTS,
                null, server, req.bucket(), req.key(), null, ActionEntry.Status.DELETED, null));
        return Map.of("ok", true);
    }

    @PostMapping(value = "/api/object/move", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> moveObject(@RequestBody ObjectMoveRequest req, HttpSession session) {
        if (req == null || !StringUtils.hasText(req.bucket())
                || !StringUtils.hasText(req.sourceKey()) || !StringUtils.hasText(req.toPrefix())) {
            return Map.of("ok", false, "error", "Bucket, source key and target prefix are required");
        }
        String server = resolveServer(req.serverName());
        if (bucketeerUseCase.isReadOnly(server)) {
            return Map.of("ok", false, "error", ReadOnlyServerException.message(server));
        }
        String targetKey = CartController.targetKey(req.sourceKey(), req.toPrefix());
        if (targetKey.equals(req.sourceKey())) {
            actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.MOVE, ActionEntry.Origin.RESULTS,
                    null, server, req.bucket(), req.sourceKey(), targetKey,
                    ActionEntry.Status.SKIPPED, "Target equals source"));
            return Map.of("ok", true, "skipped", true, "sameKey", true);
        }
        boolean moved;
        try {
            moved = bucketeerUseCase.moveObject(server, req.bucket(), req.sourceKey(), targetKey);
        } catch (Exception e) {
            log.error("Move failed for {}/{}: {}", req.bucket(), req.sourceKey(), e.getMessage());
            actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.MOVE, ActionEntry.Origin.RESULTS,
                    null, server, req.bucket(), req.sourceKey(), targetKey,
                    ActionEntry.Status.FAILED, e.getMessage()));
            return Map.of("ok", false, "error", e.getMessage());
        }
        if (moved) {
            try {
                duckDb.deleteByKey(req.bucket(), req.sourceKey());
                CartController.removeItem(session, server, req.bucket(), req.sourceKey());
            } catch (Exception e) {
                log.error("Failed to update results/cart after move {}/{}: {}", req.bucket(), req.sourceKey(), e.getMessage());
            }
        }
        actionHistory.append(new ActionEntry(Instant.now(), ActionEntry.Action.MOVE, ActionEntry.Origin.RESULTS,
                null, server, req.bucket(), req.sourceKey(), targetKey,
                moved ? ActionEntry.Status.MOVED : ActionEntry.Status.SKIPPED, null));
        return Map.of("ok", true, "skipped", !moved);
    }

    private String resolveServer(String serverName) {
        if (StringUtils.hasText(serverName)) {
            return serverName;
        }
        return sessionContext.getSelectedServer();
    }

    @GetMapping(value = "/api/object/tags", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> objectTags(@RequestParam String bucket, @RequestParam String key) {
        if (!StringUtils.hasText(bucket) || !StringUtils.hasText(key)) {
            return Map.of("ok", false, "error", "Bucket and key are required");
        }
        String server = resolveServer(null);
        try {
            return Map.of("ok", true, "tags", bucketeerUseCase.getObjectTags(server, bucket, key));
        } catch (Exception e) {
            log.error("Failed to fetch tags for {}/{}: {}", bucket, key, e.getMessage());
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    @GetMapping(value = "/api/object/preview", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Object> previewObject(@RequestParam String bucket, @RequestParam String key) {
        if (!StringUtils.hasText(bucket) || !StringUtils.hasText(key)) {
            return Map.of("ok", false, "error", "Bucket and key are required");
        }
        if (!isPreviewable(key)) {
            return Map.of("ok", false, "error", "This file type cannot be previewed");
        }
        String server = resolveServer(null);
        try (InputStream in = s3StoragePort.downloadObject(server, bucket, key)) {
            // Read at most one byte past the limit: an oversized object must not be pulled into the heap completely
            byte[] bytes = in.readNBytes(PREVIEW_MAX_BYTES + 1);
            if (bytes.length > PREVIEW_MAX_BYTES) {
                return Map.of("ok", false, "error", "File too large to preview (> 20MB)");
            }
            String content = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            return Map.of("ok", true, "content", content, "key", key);
        } catch (Exception e) {
            log.error("Failed to preview object {}/{}: {}", bucket, key, e.getMessage());
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    public record ObjectDeleteRequest(String serverName, String bucket, String key) {}

    public record ObjectMoveRequest(String serverName, String bucket, String sourceKey, String toPrefix) {}
}