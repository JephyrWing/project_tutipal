import { test } from '@playwright/test'
import { runRequestedSummaryUi } from '../requested-summary-ui.mjs'

test('PT153 requested summary: limits, explicit memory save, stop and conversation isolation', async () => {
  await runRequestedSummaryUi()
})
