# PT-124 widget session access revocation verification

Reservation: https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11037

## Target and isolation

- Test code: bb4153d500e364afbea03e952ff59892f6e02461; this document is a subsequent evidence-only addition.
- Product: PR115 a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7, unmodified.
- Read-only manual runner dependency: PR117 98ac060264a807121aeeb37631795cb2390fb9ff in D:/Tutipal/.tmp/pt124-widget-db-validation. The wrapper refuses a changed or dirty dependency. This dependency is a manual local prerequisite, not bundled into this PR.
- Test branch base: develop 690300d5e2b696a1c05ef17c5f3409d121db835f.
- Real Electron Main/Preload/Widget, Spring development login, conversation/session APIs and PostgreSQL. Synthetic OS pixels, screen API and Agent responses. No model-quality or real OAuth claim.
- Existing JAR SHA256: 7a450811b860bce51d2ad64b9c4b59d36d85a0d23c045e9cb2be285cac592d3a.
- Existing PostgreSQL image: sha256:faa9cb879a56208aecd425eafd52b52b7947315a2914579083f22598d3d17b23.
- The existing environment, original product and other PR files were not modified. New disposable DB, server process, mock provider and temporary Electron profiles only.

## Execution

From this branch's tutipal_front, with existing tools activated:

```powershell
D:/Tutipal/tutipal_ai/.venv/Scripts/python.exe tests/widget-access-run.py --source-root D:/Tutipal/.tmp/pt124-widget-wiring --output D:/Tutipal/outputs/pt124-widget-access-first
```

2026-11-30 09:25:20-09:26:41 KST (00:25:20-00:26:41 UTC), exit 0.
UI execution 09:25:38.632-09:26:40.383 KST. Collected/executed/passed 6; failed/unexecuted 0. Renderer errors 0. This is one run, not an addition to earlier deletion/restart counts.

| Permission change | Existing saved pair then new question | Failed question then retry | Direct replay/fresh turn/session creation |
| --- | --- | --- | --- |
| Student voluntary leave (DELETE participants/me: 204) | blocked before message POST | blocked before message POST | all 404 |
| Teacher removes student (DELETE participants/id: 204) | blocked before message POST | blocked before message POST | all 404 |
| Teacher ends class (POST end: 200) | blocked before message POST | blocked before message POST | all 410 |

The real widget action was clicked in every case. It reloaded session context and invalidated storage before any conversation message POST. The direct server assertions are separate evidence; the widget itself did not receive those POST status codes. Both saved clientMessageId replay and a fresh clientMessageId were denied. Each rejected session-conversation creation also retained its original session scope; no personal fallback was sent.

All six cases: additional conversations 0, additional personal conversations 0, additional AI calls 0. Saved cases kept their original 2 physical message rows; failed cases remained at 0. The fixture selects 14-day class retention. Immediate deletion/retention expiry, record viewing after permission loss and concurrent permission-change/save arbitration were not tested. Automatic fallback observation was bounded to 600 ms plus request/SQL/provider checks, not an indefinite guarantee.

## Cleanup and limitations

All 12 Electron applications completed all 4 cleanup stages (48 stages). Runner checks: original containers unchanged, env hashes unchanged, original ports unchanged, product source unchanged, temporary container absent, runtime absent, temporary ports closed: all true. Ports 49277/49278/49279 were closed. Existing 8080/11434 and original DB/volumes were preserved.

Evidence: D:/Tutipal/outputs/pt124-widget-access-first/ui-result.json, summary.json, provider.json, ui.log, spring.log and synthetic screenshots. summary.json distinguishes accessHarnessSha and runnerDependencySha; its older harnessSha field belongs to the imported PR117 runner. Wrapper does not globally monkey-patch subprocess.

No installation, product/contract/deployment changes, DB migration changes or other PR edits. Preliminary preparation hit a local Python cp949 read error before resource creation; specifying UTF-8 resolved that tooling issue. No test assertion failure was hidden or skipped.

The existing stop/save race (PT124 comment11020; PT106 request11023) remains unresolved. This run does not establish latest-develop product integration, actual model/OAuth quality, GPU cancellation, PT124 completion or PM approval. Historical sources/help restoration remains separate. CI does not automatically execute this manual suite. PM review and permitted integration remain separate from this evidence.
