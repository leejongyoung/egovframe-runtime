// The official client scopes all transfers to the current workflow run.
import { ArtifactNotFoundError, DefaultArtifactClient } from '@actions/artifact'
import { basename, dirname } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

const [mode, file] = process.argv.slice(2)
const name = `${process.env.CHANNEL}-${process.env.GITHUB_RUN_ATTEMPT}-${basename(file)}`
const client = new DefaultArtifactClient()
if (mode === 'publish') {
  await client.uploadArtifact(name, [file], dirname(file), { retentionDays: 1 })
} else if (mode === 'receive') {
  // Either host can still be queued at startup. Never extend an in-flight transaction.
  const initial = ['segment-0.json', 'sync-ready.json', 'synced-ready.json', 'ledger-open.json',
    'sync-ledger-book-prepare.json', 'ledger-quorum-start.json'].includes(basename(file))
  // A decision host idles between requests, and the arm64 one starts long before its first.
  // Its acknowledgements (hosted-*) keep the short limit.
  const idle = basename(file).match(/^host-\w+-(\d+)\.json$/)
  const limit = idle ? (idle[1] === '0' ? 2100000 : 600000) : initial ? 840000 : 80000
  const deadline = Date.now() + limit
  while (true) {
    try {
      const { artifact } = await client.getArtifact(name)
      await client.downloadArtifact(artifact.id, { path: dirname(file) })
      break
    } catch (error) {
      // The name can be visible before the download service can resolve its ID.
      if (!(error instanceof ArtifactNotFoundError)) throw error
    }
    if (Date.now() >= deadline) throw new Error(`Missing log delivery: ${name}`)
    await delay(initial || idle?.[1] === '0' ? 5000 : 1000)
  }
} else {
  throw new Error('Expected publish or receive')
}
