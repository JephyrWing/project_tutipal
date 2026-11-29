package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.client.AiClient;

/**
 * PT-86 check-gold (static query/anchor checks before a set is frozen). Synthetic corpus for each rule, then the
 * committed sealed-v3 file against the real corpus and PDFBox extraction.
 */
class RagEvalGoldCheckTest {

    private static final List<RagEvalMain.Doc> CORPUS = List.of(
            new RagEvalMain.Doc("session-a", 1, "a1-notes.md", List.of(new AiClient.Page(null,
                    "# Hash\n\nOpen addressing keeps\nevery entry in the bucket array.\nSecond line here."))),
            new RagEvalMain.Doc("session-a", 1, "a4-notes.pdf", List.of(
                    new AiClient.Page(1, "Page one talks about processes.\n"),
                    new AiClient.Page(2, "Page two talks about   spin locks\non a single core.\n"))),
            new RagEvalMain.Doc("session-b", 2, "b1-index.md", List.of(new AiClient.Page(null,
                    "B+ trees keep leaves linked."))));

    private static RagEvalMain.Gold gold(String file, Integer page, String anchor) {
        return new RagEvalMain.Gold(file, page, anchor);
    }

    private static RagEvalMain.Query q(String id, String session, String text, String note, RagEvalMain.Gold... gold) {
        return new RagEvalMain.Query(id, session, text, List.of(gold), note);
    }

    private static RagEvalGoldCheck.Report check(List<RagEvalMain.Query> queries, List<RagEvalMain.Query> refs) {
        return RagEvalGoldCheck.check(queries, CORPUS, refs, RagEvalGoldCheck.DEFAULT_DUPLICATE_THRESHOLD);
    }

    @Test
    void anchorsMatchAfterTheHarnessWhitespaceNormalisation() {
        var report = check(List.of(
                q("n-1", "session-a", "where do entries live with probing?", "type=paraphrase",
                        gold("session-a/a1-notes.md", null, "Open addressing keeps every entry in the bucket array.")),
                q("n-2", "session-a", "why are spinning locks useless with one cpu?", "type=paraphrase",
                        gold("session-a/a4-notes.pdf", 2, "spin locks on a single core."))), List.of());

        assertThat(report.errors()).isEmpty();
        assertThat(report.info()).anyMatch(l -> l.startsWith("n-1: longest run copied from anchor"));
    }

    @Test
    void missingAnchorWrongPdfPageAndPageOnTextFileAreErrors() {
        var report = check(List.of(
                q("n-1", "session-a", "q one", "type=fact", gold("session-a/a1-notes.md", null, "not in the file")),
                q("n-2", "session-a", "q two", "type=fact", gold("session-a/a4-notes.pdf", 1, "spin locks")),
                q("n-3", "session-a", "q three", "type=fact", gold("session-a/a1-notes.md", 1, "Second line here.")),
                q("n-4", "session-a", "q four", "type=fact", gold("session-a/a4-notes.pdf", null, "spin locks")),
                q("n-5", "session-a", "q five", "type=fact", gold("session-a/a4-notes.pdf", 3, "spin locks"))),
                List.of());

        assertThat(report.errors()).hasSize(5)
                .anySatisfy(e -> assertThat(e).startsWith("n-1: anchor not found verbatim"))
                .anySatisfy(e -> assertThat(e).startsWith("n-2: anchor not found").contains("found on page [2]"))
                .anySatisfy(e -> assertThat(e).startsWith("n-3: non-PDF gold must have page null"))
                .anySatisfy(e -> assertThat(e).startsWith("n-4: PDF gold needs a page"))
                .anySatisfy(e -> assertThat(e).startsWith("n-5: PDF gold needs a page"));
    }

    @Test
    void goldMustStayInsideTheQuerySessionAndExist() {
        var report = check(List.of(
                q("n-1", "session-a", "leaf links?", "type=fact", gold("session-b/b1-index.md", null, "B+ trees")),
                q("n-2", "session-a", "unknown file?", "type=fact", gold("session-a/zz.md", null, "x")),
                q("n-3", "session-c", "unknown session?", "type=noanswer")), List.of());

        assertThat(report.errors())
                .anySatisfy(e -> assertThat(e).startsWith("n-1: gold file session-b/b1-index.md is outside session-a"))
                .anySatisfy(e -> assertThat(e).startsWith("n-2: gold file session-a/zz.md not in corpus"))
                .anySatisfy(e -> assertThat(e).startsWith("n-3: unknown session"));
    }

    @Test
    void noAnswerTypeIffEmptyGoldAndMultiNeedsTwoGolds() {
        var report = check(List.of(
                q("n-1", "session-a", "no gold but typed fact", "type=fact"),
                q("n-2", "session-a", "gold but typed noanswer", "type=noanswer",
                        gold("session-a/a1-notes.md", null, "Second line here.")),
                q("n-3", "session-a", "only one gold for multi", "type=multi",
                        gold("session-a/a1-notes.md", null, "Second line here.")),
                q("n-4", "session-a", "missing type", "leakpair=hash"),
                q("n-5", "session-a", "a correct unanswerable question", "type=noanswer;not in session-a")),
                List.of());

        assertThat(report.errors())
                .anySatisfy(e -> assertThat(e).startsWith("n-1: type=noanswer must have empty gold"))
                .anySatisfy(e -> assertThat(e).startsWith("n-2: type=noanswer must have empty gold"))
                .anySatisfy(e -> assertThat(e).startsWith("n-3: type=multi needs two or more gold"))
                .anySatisfy(e -> assertThat(e).startsWith("n-4: note needs type="))
                .noneMatch(e -> e.startsWith("n-5"));
    }

    @Test
    void duplicateIdsAndNearDuplicateTextsAreErrors() {
        RagEvalMain.Query ref = q("dev-01", "session-a", "해시 테이블을 체이닝으로 만들면 꽉 찬 정도를 어느 정도로 유지해야 제일 빨라?",
                "type=paraphrase", gold("session-a/a1-notes.md", null, "Second line here."));
        var report = check(List.of(
                q("n-1", "session-a", "해시 테이블을 체이닝으로 만들면 꽉 찬 정도를 얼마로 유지해야 제일 빨라?", "type=noanswer"),
                q("n-2", "session-a", "해시 테이블을 체이닝으로 만들면, 꽉 찬 정도를 어느 정도로 유지해야 제일 빨라!", "type=noanswer"),
                q("n-3", "session-a", "B+트리 리프는 어떻게 연결돼 있어?", "type=noanswer"),
                q("n-3", "session-a", "완전히 다른 질문인데 아이디만 겹쳐", "type=noanswer"),
                q("dev-01", "session-a", "같은 아이디 다른 질문", "type=noanswer")), List.of(ref));

        assertThat(report.errors())
                .anySatisfy(e -> assertThat(e).startsWith("n-1: near-duplicate of dev-01"))
                .anySatisfy(e -> assertThat(e).startsWith("n-2: same normalised text as dev-01"))
                .anySatisfy(e -> assertThat(e).isEqualTo("n-3: duplicate id"))
                .anySatisfy(e -> assertThat(e).startsWith("dev-01: id already used by a different reference"))
                .noneMatch(e -> e.startsWith("n-3: near-duplicate") || e.startsWith("n-3: same normalised"));
    }

    @Test
    void carriedOverReferenceQueriesAreAcceptedUnchanged() {
        RagEvalMain.Query ref = q("sealed-01", "session-a", "where do entries live with probing?", "type=paraphrase",
                gold("session-a/a1-notes.md", null, "Open addressing keeps every entry in the bucket array."));

        assertThat(check(List.of(ref), List.of(ref)).errors()).isEmpty();
    }

    @Test
    void carriedOverQueriesAreStillCheckedAgainstTheCorpus() {
        RagEvalMain.Query stale = q("sealed-01", "session-a", "old question", "type=fact",
                gold("session-a/a1-notes.md", null, "a sentence the corpus no longer has"));

        assertThat(check(List.of(stale), List.of(stale)).errors())
                .containsExactly("sealed-01: anchor not found verbatim in session-a/a1-notes.md");
    }

    @Test
    void diceAndCompactAreSymmetricAndPunctuationBlind() {
        assertThat(RagEvalGoldCheck.compact("TCP 는, 몇 번?")).isEqualTo("tcp는몇번");
        assertThat(RagEvalGoldCheck.dice("abcd", "abcd")).isEqualTo(1.0);
        assertThat(RagEvalGoldCheck.dice("abcd", "wxyz")).isZero();
        assertThat(RagEvalGoldCheck.dice("abcde", "abxde")).isEqualTo(RagEvalGoldCheck.dice("abxde", "abcde"));
        assertThat(RagEvalGoldCheck.longestCommonRun("xxabcdyy", "zabcdz")).isEqualTo(4);
    }

    // ---- the committed set ----

    @Test
    void committedSealedV3PassesCheckGoldAgainstTheRealCorpus() throws IOException {
        List<RagEvalMain.Query> references = RagEvalGoldCheck.references(RagEvalMain.SealedSet.V3.queriesFile());
        var report = RagEvalGoldCheck.check(RagEvalMain.queries("sealed-v3"), RagEvalMain.corpus(), references,
                RagEvalGoldCheck.DEFAULT_DUPLICATE_THRESHOLD);

        assertThat(references).hasSize(20 + 30 + 30);
        assertThat(report.errors()).isEmpty();
    }

    @Test
    void earlierFrozenSetsAlsoPassCheckGold() throws IOException {
        var corpus = RagEvalMain.corpus();
        assertThat(RagEvalGoldCheck.check(RagEvalMain.queries("dev"), corpus, List.of(),
                RagEvalGoldCheck.DEFAULT_DUPLICATE_THRESHOLD).errors()).as("dev").isEmpty();
        for (RagEvalMain.SealedSet set : List.of(RagEvalMain.SealedSet.V1, RagEvalMain.SealedSet.V2)) {
            var report = RagEvalGoldCheck.check(RagEvalMain.queries(set.split()), corpus,
                    RagEvalGoldCheck.references(set.queriesFile()), RagEvalGoldCheck.DEFAULT_DUPLICATE_THRESHOLD);

            assertThat(report.errors()).as(set.id()).isEmpty();
        }
    }

    @Test
    void aV3QueryRewrittenUnderAnOldIdIsRejectedButTheV2RewriteIsCarriedOver() throws IOException {
        List<RagEvalMain.Query> v3 = new ArrayList<>(RagEvalMain.queries("sealed-v3"));
        RagEvalMain.Query old = v3.get(1);   // sealed-02 (the v2 wording, also differs from v1)
        v3.set(1, new RagEvalMain.Query(old.id(), old.session(), "다른 문구로 바꾼 질문", old.gold(), old.note()));

        var report = RagEvalGoldCheck.check(v3, RagEvalMain.corpus(),
                RagEvalGoldCheck.references(RagEvalMain.SealedSet.V3.queriesFile()),
                RagEvalGoldCheck.DEFAULT_DUPLICATE_THRESHOLD);

        assertThat(report.errors()).containsExactly("sealed-02: id already used by a different reference query");
    }
}
