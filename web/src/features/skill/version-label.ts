interface DisplayableVersion {
  version: string
  /** Set on synced versions: the upstream-declared version, or 0.0.<revision> when upstream declared none. */
  displayVersion?: string | null
}

/** The "v…" label people read; `version` itself stays the identity used for install, download and compare. */
export function skillVersionLabel(version: DisplayableVersion): string {
  return `v${version.displayVersion ?? version.version}`
}
