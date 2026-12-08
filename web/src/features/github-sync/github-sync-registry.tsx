import { useTranslation } from 'react-i18next'
import { toast } from '@/shared/lib/toast'
import { Button } from '@/shared/ui/button'
import { Card } from '@/shared/ui/card'
import { type GithubRegistrySource } from '@/api/client'
import { useGithubRegistryScans, useGithubRegistrySources, useUpdateGithubRegistrySource } from './use-github-sync-admin'

export function GithubSyncRegistry({ visible }: { visible: boolean }) {
  const { t } = useTranslation()
  const sources = useGithubRegistrySources(visible)
  const scans = useGithubRegistryScans(visible)
  const update = useUpdateGithubRegistrySource()

  const toggle = async (source: GithubRegistrySource) => {
    const paused = source.status === 'PAUSED'
    try {
      await update.mutateAsync({ sourceId: source.sourceId, status: paused ? 'ENABLED' : 'PAUSED' })
      toast.success(t(paused ? 'githubSync.registryResumeRequested' : 'githubSync.registryPauseRequested'))
    } catch (error) {
      toast.error(t('githubSync.saveFailed'), error instanceof Error ? error.message : '')
    }
  }

  return <>
    <Card className="sync-section p-4 sm:p-5">
      <h2 className="font-semibold">{t('githubSync.registryTitle')}</h2>
      <p className="mt-1 text-sm text-muted-foreground">{t('githubSync.registryHelp')}</p>
      {sources.isLoading ? <p className="mt-3 text-sm text-muted-foreground">{t('githubSync.loading')}</p> : null}
      {sources.error ? <p role="alert" className="mt-3 text-sm text-destructive">{t('githubSync.loadFailed')}: {sources.error.message}</p> : null}
      {!sources.isLoading && !sources.error && !sources.data?.length ? <p className="mt-3 text-sm text-muted-foreground">{t('githubSync.registryEmpty')}</p> : null}
      {sources.data?.length ? <div className="mt-3 divide-y">
        {sources.data.map((source) => {
          const paused = source.status === 'PAUSED'
          return <div key={source.sourceId} className="sync-ledger-row py-2 text-sm">
            <div className="min-w-0">
              <p className="font-mono text-xs break-all">{source.baseUrl}</p>
              <p className="mt-1 text-xs text-muted-foreground">{t('githubSync.registryScanInterval', { count: source.scanIntervalMinutes })} · {t('githubSync.registryBatchPages', { count: source.batchPages })} · {t('githubSync.registryLastTotal', { count: source.lastTotal })}</p>
            </div>
            <div className="flex items-center gap-2">
              <span className="sync-state" data-tone={paused ? 'amber' : 'teal'}>{t(`githubSync.registryState.${source.status}`, { defaultValue: source.status ?? '—' })}</span>
              <Button data-analytics-id={paused ? 'github.registry.resume.request' : 'github.registry.pause.request'} size="sm" variant={paused ? 'outline' : 'default'} disabled={update.isPending} onClick={() => void toggle(source)}>{t(paused ? 'githubSync.registryResume' : 'githubSync.registryPause')}</Button>
            </div>
          </div>
        })}
      </div> : null}
    </Card>
    <Card className="sync-section p-4 sm:p-5">
      <h2 className="font-semibold">{t('githubSync.registryScansTitle')}</h2>
      {scans.isLoading ? <p className="mt-3 text-sm text-muted-foreground">{t('githubSync.loading')}</p> : null}
      {scans.error ? <p role="alert" className="mt-3 text-sm text-destructive">{t('githubSync.loadFailed')}: {scans.error.message}</p> : null}
      {!scans.isLoading && !scans.error && !scans.data?.length ? <p className="mt-3 text-sm text-muted-foreground">{t('githubSync.registryEmpty')}</p> : null}
      {scans.data?.length ? <div className="mt-3 divide-y">
        {scans.data.map((scan) => <div key={scan.sourceId} className="sync-ledger-row py-2 text-sm">
          <div className="min-w-0">
            <p className="font-mono text-xs break-all">{scan.baseUrl}</p>
            <p className="mt-1 text-xs text-muted-foreground">{t('githubSync.registryScanPages', { count: scan.totalPages })} · {t('githubSync.registryScanInProgress', { count: scan.inProgress })} · {t('githubSync.registryScanCompleted', { count: scan.completed })}</p>
          </div>
          <span className="sync-state" data-tone={scan.status === 'PAUSED' ? 'amber' : 'teal'}>{t(`githubSync.registryState.${scan.status}`, { defaultValue: scan.status ?? '—' })}</span>
        </div>)}
      </div> : null}
    </Card>
  </>
}
