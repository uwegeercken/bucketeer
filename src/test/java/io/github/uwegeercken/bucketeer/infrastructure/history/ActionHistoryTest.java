package io.github.uwegeercken.bucketeer.infrastructure.history;

import io.github.uwegeercken.bucketeer.domain.model.ActionEntry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ActionHistoryTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("append and list round-trip entries, newest first")
    void appendAndList() {
        ActionHistory history = new ActionHistory(tempDir.resolve("actions.jsonl"));
        ActionEntry move = new ActionEntry(Instant.parse("2026-08-01T10:00:00Z"),
                ActionEntry.Action.MOVE, ActionEntry.Origin.RESULTS, null,
                "server1", "bucket1", "a/old.txt", "a/new.txt", ActionEntry.Status.MOVED, null);
        ActionEntry delete = new ActionEntry(Instant.parse("2026-08-01T11:00:00Z"),
                ActionEntry.Action.DELETE, ActionEntry.Origin.SELECTION, "batch1",
                "server1", "bucket1", "a/gone.txt", null, ActionEntry.Status.DELETED, null);

        history.append(move);
        history.append(delete);

        List<ActionEntry> entries = history.list();
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0)).isEqualTo(delete);
        assertThat(entries.get(1)).isEqualTo(move);
    }

    @Test
    @DisplayName("list returns empty when the log file does not exist")
    void listEmptyWhenNoFile() {
        ActionHistory history = new ActionHistory(tempDir.resolve("missing.jsonl"));
        assertThat(history.list()).isEmpty();
    }

    private static ActionEntry deleteEntry(int i) {
        return new ActionEntry(Instant.parse("2026-08-01T10:00:00Z").plusSeconds(i),
                ActionEntry.Action.DELETE, ActionEntry.Origin.RESULTS, null,
                "s", "b", "k" + i, null, ActionEntry.Status.DELETED, null);
    }

    @Test
    @DisplayName("list returns at most the configured number of entries, newest first")
    void listIsLimited() {
        ActionHistory history = new ActionHistory(tempDir.resolve("actions.jsonl"), () -> 5);
        for (int i = 0; i < 20; i++) history.append(deleteEntry(i));

        List<ActionEntry> entries = history.list();
        assertThat(entries).hasSize(5);
        assertThat(entries.get(0).sourceKey()).isEqualTo("k19");
        assertThat(entries.get(4).sourceKey()).isEqualTo("k15");
    }

    @Test
    @DisplayName("append trims the file to the newest entries once the limit plus slack is exceeded")
    void appendTrimsFile() throws Exception {
        Path file = tempDir.resolve("actions.jsonl");
        int max = 5;
        ActionHistory history = new ActionHistory(file, () -> max);
        int total = max + ActionHistory.slack(max);
        for (int i = 0; i < total; i++) history.append(deleteEntry(i));
        assertThat(Files.readAllLines(file)).hasSize(total);

        history.append(deleteEntry(total));

        List<String> lines = Files.readAllLines(file);
        assertThat(lines).hasSize(max);
        assertThat(lines.get(max - 1)).contains("\"k" + total + "\"");
        assertThat(lines.get(0)).contains("\"k" + (total - max + 1) + "\"");
    }

    @Test
    @DisplayName("an existing oversized file is trimmed on the next append")
    void appendTrimsPreexistingFile() throws Exception {
        Path file = tempDir.resolve("actions.jsonl");
        ActionHistory unlimited = new ActionHistory(file, () -> 10000);
        for (int i = 0; i < 100; i++) unlimited.append(deleteEntry(i));

        ActionHistory history = new ActionHistory(file, () -> 10);
        history.append(deleteEntry(100));

        assertThat(Files.readAllLines(file)).hasSize(10);
        assertThat(history.list().get(0).sourceKey()).isEqualTo("k100");
    }

    @Test
    @DisplayName("clear removes all entries")
    void clearRemovesFile() {
        ActionHistory history = new ActionHistory(tempDir.resolve("actions.jsonl"));
        history.append(new ActionEntry(Instant.now(), ActionEntry.Action.DELETE, ActionEntry.Origin.RESULTS,
                null, "s", "b", "k", null, ActionEntry.Status.DELETED, null));
        assertThat(history.list()).hasSize(1);

        history.clear();
        assertThat(history.list()).isEmpty();
    }
}
