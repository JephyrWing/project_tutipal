package com.my.tutipal_back.rag.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** PT-86 spec 2: tutipal.rag.rerank.* defaults and candidate clamping, tutipal.materials.chunker default. */
class RagRerankPropertiesTest {

    private static StandardEnvironment applicationYaml() throws Exception {
        var env = new StandardEnvironment();
        for (var source : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))) {
            env.getPropertySources().addLast(source);
        }
        return env;
    }

    @Test
    void applicationYamlBindsRerankDefaults() throws Exception {
        RagRerankProperties props = Binder.get(applicationYaml()).bind("tutipal.rag.rerank", RagRerankProperties.class).get();

        // adopted hybrid rerank (docs/PT-86_RAG_EVAL.md 35, PM 2026-12-09): on, C = 20, timeout re-set for GPU + tunnel
        assertThat(props.enabled()).isTrue();
        assertThat(props.candidates()).isEqualTo(20);
        assertThat(props.timeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(props.minCandidates()).isEqualTo(2);
    }

    @Test
    void applicationYamlBindsHybridAndContextDefaults() throws Exception {
        Binder binder = Binder.get(applicationYaml());
        RagHybridProperties hybrid = binder.bind("tutipal.rag.hybrid", RagHybridProperties.class).get();
        RagContextProperties context = binder.bind("tutipal.rag.context", RagContextProperties.class).get();

        assertThat(hybrid.enabled()).isTrue();
        assertThat(hybrid.bm25Candidates()).isEqualTo(20);
        assertThat(hybrid.tokenizeTimeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(hybrid.indexTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(hybrid.backfill()).isEqualTo(new RagHybridProperties.Backfill(true, 64, 8));
        assertThat(applicationYaml().getProperty("tutipal.rag.hybrid.backfill.interval")).isEqualTo("30s");
        assertThat(context.maxItems()).isEqualTo(5);
    }

    @Test
    void hybridAndContextValuesAreClamped() {
        RagHybridProperties hybrid = new RagHybridProperties(true, 100, Duration.ZERO, null,
                new RagHybridProperties.Backfill(true, 500, 0));
        assertThat(hybrid.bm25Candidates()).isEqualTo(32);
        assertThat(hybrid.tokenizeTimeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(hybrid.indexTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(hybrid.backfill().batchSize()).isEqualTo(64);
        assertThat(hybrid.backfill().maxBatches()).isEqualTo(1);
        assertThat(new RagHybridProperties(true, 0, null, null, null).bm25Candidates()).isEqualTo(1);
        // C (<= 32) + B (<= 32) always fits one /v1/rerank request (<= 64 documents)
        assertThat(RagRerankProperties.MAX_CANDIDATES + RagHybridProperties.MAX_BM25_CANDIDATES).isEqualTo(64);
        assertThat(new RagContextProperties(9).maxItems()).isEqualTo(5);
        assertThat(new RagContextProperties(0).maxItems()).isEqualTo(1);
    }

    @Test
    void applicationYamlDefaultsChunkerToChar800() throws Exception {
        assertThat(applicationYaml().getProperty("tutipal.materials.chunker")).isEqualTo("char800-v1");
    }

    @Test
    void kebabCaseKeysBindOverrides() {
        var source = new MapConfigurationPropertySource(Map.of(
                "tutipal.rag.rerank.enabled", "true",
                "tutipal.rag.rerank.candidates", "10",
                "tutipal.rag.rerank.timeout", "1500ms",
                "tutipal.rag.rerank.min-candidates", "3"));

        RagRerankProperties props = new Binder(source).bind("tutipal.rag.rerank", RagRerankProperties.class).get();

        assertThat(props.enabled()).isTrue();
        assertThat(props.candidates()).isEqualTo(10);
        assertThat(props.timeout()).isEqualTo(Duration.ofMillis(1500));
        assertThat(props.minCandidates()).isEqualTo(3);
    }

    @Test
    void candidatesAboveThirtyTwoAreClamped() {
        assertThat(new RagRerankProperties(true, 100, Duration.ofSeconds(2), 2).candidates()).isEqualTo(32);
        assertThat(new RagRerankProperties(true, 33, Duration.ofSeconds(2), 2).candidates()).isEqualTo(32);
    }

    @Test
    void candidatesBelowOneAreClamped() {
        assertThat(new RagRerankProperties(true, 0, Duration.ofSeconds(2), 2).candidates()).isEqualTo(1);
        assertThat(new RagRerankProperties(true, -5, Duration.ofSeconds(2), 2).candidates()).isEqualTo(1);
    }

    @Test
    void candidatesInsideRangeAreKept() {
        assertThat(new RagRerankProperties(true, 1, Duration.ofSeconds(2), 2).candidates()).isEqualTo(1);
        assertThat(new RagRerankProperties(true, 32, Duration.ofSeconds(2), 2).candidates()).isEqualTo(32);
    }
}
