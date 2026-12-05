package io.github.uwegeercken.bucketeer.infrastructure.config.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServerConfigRepositoryTest {

    @TempDir
    Path tempDir;

    private Path configFile;
    private CredentialEncryptor encryptor;
    private ServerConfigRepository repository;

    @BeforeEach
    void setUp() {
        encryptor = mock(CredentialEncryptor.class);
        when(encryptor.encrypt(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(encryptor.decrypt(anyString())).thenAnswer(inv -> inv.getArgument(0));
        configFile = tempDir.resolve("servers.json");
        repository = new ServerConfigRepository(encryptor, configFile);
        repository.saveAll(List.of(server("a"), server("b"), server("c")));
    }

    private static ServerConfig server(String name) {
        return new ServerConfig(name, "http://localhost:9000", "us-east-1", "ak", "sk", true);
    }

    private List<String> names() {
        return repository.loadAll().stream().map(ServerConfig::name).toList();
    }

    @Test
    @DisplayName("saving an existing server keeps its position")
    void saveExistingKeepsPosition() {
        repository.save(new ServerConfig("a", "http://other:9000", "eu-west-1", "ak", "sk", false));

        assertThat(names()).containsExactly("a", "b", "c");
        assertThat(repository.loadAll().getFirst().endpoint()).isEqualTo("http://other:9000");
    }

    @Test
    @DisplayName("saving a new server appends it at the end")
    void saveNewAppends() {
        repository.save(server("d"));

        assertThat(names()).containsExactly("a", "b", "c", "d");
    }

    @Test
    @DisplayName("loadAll decrypts once and serves repeat calls from the cache")
    void loadAllIsCached() {
        repository.saveAll(List.of(server("x")));
        clearInvocations(encryptor);

        ServerConfigRepository fresh = new ServerConfigRepository(encryptor, configFile);
        fresh.loadAll();
        fresh.loadAll();

        verify(encryptor, times(2)).decrypt(anyString());   // accessKey + secretKey, once
    }

    @Test
    @DisplayName("an external change to servers.json invalidates the cache")
    void externalChangeInvalidatesCache() throws Exception {
        ServerConfigRepository other = new ServerConfigRepository(encryptor, configFile);
        other.saveAll(List.of(server("z"), server("y")));
        Files.setLastModifiedTime(configFile, FileTime.fromMillis(System.currentTimeMillis() + 5_000));

        assertThat(names()).containsExactly("z", "y");
    }

    @Test
    @DisplayName("reorder applies a complete new order and persists it")
    void reorderPersists() {
        assertThat(repository.reorder(List.of("c", "a", "b"))).isTrue();

        assertThat(names()).containsExactly("c", "a", "b");
        assertThat(new ServerConfigRepository(encryptor, configFile).serverNames())
                .containsExactly("c", "a", "b");
    }

    @Test
    @DisplayName("reorder ignores unknown names and keeps missing servers at the end")
    void reorderPartialAndUnknown() {
        assertThat(repository.reorder(List.of("nope", "c"))).isTrue();

        assertThat(names()).containsExactly("c", "a", "b");
    }

    @Test
    @DisplayName("reorder with the current order is a no-op")
    void reorderUnchangedIsNoOp() throws Exception {
        String before = Files.readString(configFile);

        assertThat(repository.reorder(List.of("a", "b", "c"))).isFalse();

        assertThat(Files.readString(configFile)).isEqualTo(before);
    }

    @Test
    @DisplayName("reorder neither encrypts nor decrypts credentials and keeps them intact")
    void reorderDoesNoCrypto() {
        clearInvocations(encryptor);

        repository.reorder(List.of("b", "c", "a"));
        List<ServerConfig> servers = repository.loadAll();   // served from the warm cache

        assertThat(servers).extracting(ServerConfig::name).containsExactly("b", "c", "a");
        assertThat(servers).allSatisfy(s -> {
            assertThat(s.accessKey()).isEqualTo("ak");
            assertThat(s.secretKey()).isEqualTo("sk");
        });
        verify(encryptor, never()).encrypt(anyString());
        verify(encryptor, never()).decrypt(anyString());
    }

    @Test
    @DisplayName("serverNames returns names in file order")
    void serverNamesInOrder() {
        assertThat(repository.serverNames()).containsExactly("a", "b", "c");
    }

    @Test
    @DisplayName("the read-only flag survives a save/load round trip")
    void readOnlyRoundTrip() {
        repository.save(new ServerConfig("ro", "http://localhost:9000", "us-east-1", "ak", "sk",
                true, 0, 3, true));

        ServerConfig loaded = new ServerConfigRepository(encryptor, configFile).loadAll().stream()
                .filter(s -> s.name().equals("ro")).findFirst().orElseThrow();
        assertThat(loaded.readOnly()).isTrue();
    }

    @Test
    @DisplayName("an entry written before the read-only option existed loads as writable")
    void legacyEntryWithoutReadOnly() throws Exception {
        Files.writeString(configFile, """
                [ { "name": "old", "endpoint": "http://localhost:9000", "region": "us-east-1",
                    "accessKey": "ak", "secretKey": "sk", "verifyCertificate": true } ]
                """);

        List<ServerConfig> servers = new ServerConfigRepository(encryptor, configFile).loadAll();
        assertThat(servers).hasSize(1);
        assertThat(servers.getFirst().readOnly()).isFalse();
    }
}
