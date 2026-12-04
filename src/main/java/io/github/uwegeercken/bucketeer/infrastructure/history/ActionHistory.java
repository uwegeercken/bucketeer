package io.github.uwegeercken.bucketeer.infrastructure.history;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import io.github.uwegeercken.bucketeer.domain.model.ActionEntry;
import io.github.uwegeercken.bucketeer.infrastructure.config.AppSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.stream.Stream;

/**
 * Append-only audit log of delete/move/upload actions, stored as JSONL under
 * ~/.bucketeer/actions/actions.jsonl.
 *
 * <p>The log is capped at a configurable number of entries ({@link AppSettings#getActionHistoryMax()}):
 * {@link #list()} never returns more than that, and the file is trimmed to the newest
 * entries once it grows a little beyond the limit (the slack avoids rewriting the file
 * after every single entry of a large batch).
 */
@Component
public class ActionHistory {

    private static final Logger log = LoggerFactory.getLogger(ActionHistory.class);

    private final Path file;
    private final IntSupplier maxEntries;
    private final ObjectMapper mapper;
    private final Object lock = new Object();

    /** Cached number of lines in the file; -1 = not counted yet. */
    private int lineCount = -1;

    @Autowired
    public ActionHistory(AppSettings appSettings) {
        this(defaultFile(), appSettings::getActionHistoryMax);
    }

    /** Uses the default location and the default entry limit. */
    public ActionHistory() {
        this(defaultFile());
    }

    ActionHistory(Path file) {
        this(file, () -> AppSettings.DEFAULT_ACTION_HISTORY_MAX);
    }

    ActionHistory(Path file, IntSupplier maxEntries) {
        this.file = file;
        this.maxEntries = maxEntries;
        this.mapper = new ObjectMapper();
    }

    private static Path defaultFile() {
        return Path.of(System.getProperty("user.home"), ".bucketeer", "actions", "actions.jsonl");
    }

    private int max() {
        return Math.max(1, maxEntries.getAsInt());
    }

    /** Number of additional entries tolerated before the file is trimmed back to the limit. */
    static int slack(int max) {
        return Math.max(50, max / 10);
    }

    /** Appends an entry to the log. Failures are logged as error messages only. */
    public void append(ActionEntry entry) {
        synchronized (lock) {
            try {
                Files.createDirectories(file.getParent());
                String line = mapper.writeValueAsString(entry);
                if (lineCount < 0) {
                    lineCount = countLines();
                }
                Files.writeString(file, line + System.lineSeparator(),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                lineCount++;
                int max = max();
                if (lineCount > max + slack(max)) {
                    trim(max);
                }
            } catch (IOException e) {
                log.error("Failed to append action history entry: {}", e.getMessage());
            }
        }
    }

    /** Returns at most the configured number of entries, newest first. */
    public List<ActionEntry> list() {
        synchronized (lock) {
            if (!Files.exists(file)) {
                return List.of();
            }
            List<ActionEntry> entries = new ArrayList<>();
            try (Stream<String> lines = Files.lines(file)) {
                lines.forEach(line -> {
                    if (line.isBlank()) return;
                    try {
                        entries.add(mapper.readValue(line, ActionEntry.class));
                    } catch (JacksonException e) {
                        log.error("Failed to parse action history entry: {}", e.getMessage());
                    }
                });
            } catch (IOException e) {
                log.error("Failed to read action history: {}", e.getMessage());
            }
            Collections.reverse(entries);
            int max = max();
            return entries.size() > max ? new ArrayList<>(entries.subList(0, max)) : entries;
        }
    }

    /** Deletes the log file. */
    public void clear() {
        synchronized (lock) {
            try {
                Files.deleteIfExists(file);
                lineCount = 0;
            } catch (IOException e) {
                log.error("Failed to clear action history: {}", e.getMessage());
            }
        }
    }

    private int countLines() throws IOException {
        if (!Files.exists(file)) {
            return 0;
        }
        try (Stream<String> lines = Files.lines(file)) {
            return (int) lines.filter(l -> !l.isBlank()).count();
        }
    }

    /** Rewrites the file keeping only the newest {@code max} non-blank lines. */
    private void trim(int max) throws IOException {
        List<String> lines;
        try (Stream<String> stream = Files.lines(file)) {
            lines = stream.filter(l -> !l.isBlank()).toList();
        }
        if (lines.size() <= max) {
            lineCount = lines.size();
            return;
        }
        List<String> keep = lines.subList(lines.size() - max, lines.size());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, keep);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        lineCount = keep.size();
        log.info("Trimmed action history to the newest {} entries ({} removed)", max, lines.size() - max);
    }
}
