# PT-124 integration candidate (not an integration approval)

Reservation: https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11054

## Composition and protection

- Original PR115: a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7, untouched.
- develop snapshot: 52184cd9d087e8b1f1216a30007c29c493e40097, merged only into this candidate (merge 0af62a6).
- PR109 fix: 4fc6084a522177cda5b262ba0c277475e42dae24, cherry-picked as 1e5002f9ab0a8d4a499b2c4a06a97aec465f3335.
- Tested product candidate SHA: 1e5002f9ab0a8d4a499b2c4a06a97aec465f3335. Subsequent evidence document commit does not alter tested code.
- Only merge conflict was ScreenService.java class documentation. Both screen summary/detail semantics and MODEL_NAME/default qwen3.5:4b information retained. No runtime/model setting edited.
- Diff against PR115 over screen Controller/DTO/Parser/Service, screen API, modal, WidgetPage and analysis/result/summary utilities contains only this comment. PR107 functionality remains intact.
- PR109 module/test/document fix present: missing/null student session ID never becomes personal storage; retry and delayed creation recheck the context.
- Original PR107/109/115 branches, files and worktrees preserved. This candidate must not bypass their PM reviews/integration order. Its tests do not mean those PRs are merged.

## Actual checks (2026-11-30, KST)

Existing Windows Node24/Java21/Gradle cache reused. No dependency/model installation. Candidate-local node_modules junction reads existing PR115 dependencies.

| Command | Time KST (UTC is KST minus 9h) | Result |
| --- | --- | --- |
| node --test tests/*.test.mjs | 09:42:51-54 | 512 collected/executed/passed, failures/cancelled/skipped 0, exit0 |
| npm run check | 09:42:54 | exit0 |
| npm run build | 09:42:55-57 | exit0; bundle size advisory is not a test failure |
| gradlew.bat test --offline --no-daemon --tests '*learning.conversation.*' --tests '*Screen*Test' --tests '*TutorService*Test' --tests '*TutorCapabilitiesWebTest' --tests '*QuizVariantAccessTest' bootJar | 09:42:59-09:44:01 | 44 JUnit suites, 454 tests, failures/errors/skipped0, exit0; JAR built |
| node tests/widget-storage-ui.mjs | 09:43:27.919-09:44:44.275 | 11/11, failure/skip0, rendererErrors0, exit0 including finally cleanup |
| node tests/screen-detail-ui.mjs | 09:43:27.920-09:44:08.136 | 10/10, failure0, rendererErrors0, exit0 including finally cleanup |
| git diff --check; develop ancestor check | after composition | exit0 |

Counts are separate scopes, not one combined acceptance total. New student-ID regression cases are included in the 512 total.

UI tests run the actual React WidgetPage/SSE client in Electron with synthetic desktop/IPC/API inputs. They cover saved receipt/missing receipt, duplicate preflight, retry snapshot/key, stop before/after saved, late responses, record opening, account/window/pause changes, student scope/end/teacher legacy behavior and detail modal lifecycle/summary-only chat/non-ready/invalid responses. UI tests do not connect to real Spring/DB or a real model. JUnit tests likewise do not establish a real DB end-to-end run.

Both UI finally blocks closed their owned Electron/Vite and removed their own validated temporary profiles; exit0. Candidate JAR was built, not started. No Docker/DB/server/model runtime or existing env/deployment settings changed. Do not claim a full baseline hash audit; no existing service was used or restarted.

Evidence: D:/Tutipal/outputs/pt124-integration-candidate/*.log and D:/Tutipal/outputs/pt124-integration-spring.log; JUnit XML under candidate tutipal_back/build/test-results/test. No test failures in this run. Expected initial merge conflict was resolved only in the candidate.

## Remaining gates

PM review and normal integration of original PRs, fresh develop synchronization/affected retesting and real Spring/DB integrated checks remain separate. Cancellation/save race PT12411020/PT10611023 is unresolved. Actual OAuth, screen recognition/model quality, upstream GPU cancellation and deployment are not verified. This candidate is a reviewable experiment, not a replacement PR115 or permission to merge stacked unapproved changes.
