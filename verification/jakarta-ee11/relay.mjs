// The official client scopes all transfers to the current workflow run.
import { DefaultArtifactClient } from '@actions/artifact'
import { basename, dirname } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

const [mode, file] = process.argv.slice(2)
const name = `${process.env.CHANNEL}-${process.env.GITHUB_RUN_ATTEMPT}-${basename(file)}`
const client = new DefaultArtifactClient()
if (mode === 'publish') {
  await client.uploadArtifact(name, [file], dirname(file), { retentionDays: 1 })
} else if (mode === 'receive') {
  const deadline = Date.now() + (basename(file) === 'segment-0.json' ? 720000 : 80000)
  while (true) {
    const { artifacts } = await client.listArtifacts()
    const item = artifacts.find(artifact => artifact.name === name)
    if (item) {
      await client.downloadArtifact(item.id, { path: dirname(file) })
      break
    }
    if (Date.now() >= deadline) throw new Error(`Missing log delivery: ${name}`)
    await delay(basename(file) === 'segment-0.json' ? 5000 : 1000)
  }
} else {
  throw new Error('Expected publish or receive')
}
