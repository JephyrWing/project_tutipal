package com.my.tutipal_back.rag.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * V41 (text check; the real PostgreSQL run is RagSearchRepositoryPostgresTest in ragDbTest): nullable token columns
 * on material_chunks, tokens and tokenizer version set together, a partial index for the backfill, and the next
 * free version number after V40 with nothing else touched.
 */
class ChunkTokenMigrationTest {

    private static final String PATH = "/db/migration/V41__chunk_bm25_tokens.sql";
    private List<String> statements;

    @BeforeEach
    void load() throws IOException {
        try (InputStream in = ChunkTokenMigrationTest.class.getResourceAsStream(PATH)) {
            assertThat(in).as(PATH + " on the classpath").isNotNull();
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceAll("--[^\n]*", " ")
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("\\s+", " ");
            statements = Arrays.stream(sql.split(";")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        }
    }

    @Test
    void addsNullableTokenColumnsToMaterialChunks() {
        assertThat(statements).contains(
                "alter table material_chunks add column bm25_tokens text[]",
                "alter table material_chunks add column bm25_tokenizer varchar(100)");
        // existing chunks stay valid without tokens: no NOT NULL, no default that would fake a version
        assertThat(String.join(";", statements)).doesNotContain("not null").doesNotContain("default");
    }

    @Test
    void tokensAndVersionAreSetTogether() {
        assertThat(statements).anyMatch(s -> s.startsWith("alter table material_chunks add constraint")
                && s.contains("check ((bm25_tokens is null) = (bm25_tokenizer is null))"));
    }

    @Test
    void backfillHasAPartialIndexOnMissingTokens() {
        assertThat(statements).anyMatch(s -> s.matches(
                "create index \\w+ on material_chunks \\(id\\) where bm25_tokenizer is null"));
    }

    @Test
    void onlyMaterialChunksIsChangedAndNothingIsDropped() {
        assertThat(statements).hasSize(4).allMatch(s -> s.contains("material_chunks"));
        assertThat(statements).noneMatch(s -> s.contains("drop ") || s.contains("update ") || s.contains("delete "));
    }

    @Test
    void isTheOnlyV41NextToV40() throws Exception {
        Path dir = Path.of(getClass().getResource("/db/migration").toURI());
        List<Integer> versions;
        try (Stream<Path> files = Files.list(dir)) {
            versions = files.map(f -> f.getFileName().toString())
                    .filter(n -> n.matches("V\\d+__.*\\.sql"))
                    .map(n -> Integer.parseInt(n.substring(1, n.indexOf("__"))))
                    .toList();
        }
        assertThat(versions).filteredOn(v -> v == 41).hasSize(1);
        assertThat(versions).contains(40);
    }
}
