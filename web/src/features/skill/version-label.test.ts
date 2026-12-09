import { describe, expect, it } from 'vitest'
import { skillVersionLabel } from './version-label'

describe('skillVersionLabel', () => {
  it('shows the upstream-declared version of a synced version', () => {
    expect(skillVersionLabel({ version: '0.0.0-gabc-1', displayVersion: '1.4.0' })).toBe('v1.4.0')
    expect(skillVersionLabel({ version: '0.0.0-gabc-1', displayVersion: '0.0.2' })).toBe('v0.0.2')
  })

  it('keeps the stored version when nothing overrides it', () => {
    expect(skillVersionLabel({ version: '1.2.3' })).toBe('v1.2.3')
    expect(skillVersionLabel({ version: '1.2.3', displayVersion: null })).toBe('v1.2.3')
  })
})
