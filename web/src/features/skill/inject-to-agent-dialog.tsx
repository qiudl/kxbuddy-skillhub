import { useCallback, useEffect, useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  AlertTriangle,
  Bot,
  CheckCircle2,
  Laptop,
  Loader2,
  RefreshCw,
  RotateCcw,
  Search,
  Trash2,
  Users,
} from 'lucide-react'
import { slarkAgentApi } from '@/api/client'
import type {
  SlarkAgentLifecycleItemResult,
  SlarkManageableAgentGroup,
  SlarkManageableAgentItem,
} from '@/api/types'
import { cn } from '@/shared/lib/utils'
import { toast } from '@/shared/lib/toast'
import { Button } from '@/shared/ui/button'
import { Input } from '@/shared/ui/input'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/shared/ui/dialog'

export interface InjectToAgentDialogProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  skillId: number
  versionId: number | null
  skillDisplayName: string
  versionLabel: string
}

function itemSelectionKey(item: SlarkManageableAgentItem): string {
  return `${item.targetKind}:${item.projectId ?? item.hostId ?? ''}:${item.targetId}`
}

function resolveIneligibleReasonKey(reason: string | null): string {
  switch (reason) {
    case 'PERSONAL_SKILL_TEAM_AGENT_FORBIDDEN':
      return 'skillDetail.injectToAgent.reasons.personalSkillTeamForbidden'
    case 'PERSONAL_SKILL_OWNER_MISMATCH':
      return 'skillDetail.injectToAgent.reasons.personalSkillOwnerMismatch'
    case 'EMERGENCY_LOCKED':
      return 'skillDetail.injectToAgent.reasons.emergencyLocked'
    case 'VERSION_YANKED':
      return 'skillDetail.injectToAgent.reasons.versionYanked'
    case 'SCOPE_PROJECT_MISMATCH':
      return 'skillDetail.injectToAgent.reasons.scopeProjectMismatch'
    case 'SCOPE_ENTERPRISE_MISMATCH':
      return 'skillDetail.injectToAgent.reasons.scopeEnterpriseMismatch'
    default:
      return 'skillDetail.injectToAgent.reasons.ineligible'
  }
}

function groupIcon(kind: SlarkManageableAgentGroup['targetKind']) {
  if (kind === 'personal') return <Bot className="h-4 w-4 text-primary" />
  if (kind === 'dsh_profile') return <Laptop className="h-4 w-4 text-primary" />
  return <Users className="h-4 w-4 text-primary" />
}

function createIdempotencyKey(action: string, skillId: number): string {
  const rand = typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
  return `sh-${action}-${skillId}-${rand}`.slice(0, 180)
}

/**
 * Unified "Inject to Agent" modal for SkillHub Bridge mode (REQ-20261227-0023 PR-3).
 * Groups live manageable KXBuddy Agents (personal / DSH / team), enforces personal-skill
 * visual hints, highlights Yanked risk bindings, and supports batch inject plus inline
 * upgrade / rollback / remove.
 */
export function InjectToAgentDialog({
  open,
  onOpenChange,
  skillId,
  versionId,
  skillDisplayName,
  versionLabel,
}: InjectToAgentDialogProps) {
  const { t } = useTranslation()
  const [loading, setLoading] = useState(false)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [groups, setGroups] = useState<SlarkManageableAgentGroup[]>([])
  const [versionYanked, setVersionYanked] = useState(false)
  const [searchQuery, setSearchQuery] = useState('')
  const [selectedKeys, setSelectedKeys] = useState<Set<string>>(() => new Set())
  const [submitting, setSubmitting] = useState(false)
  const [busyItemKey, setBusyItemKey] = useState<string | null>(null)
  const [lastResults, setLastResults] = useState<SlarkAgentLifecycleItemResult[] | null>(null)

  const refreshAgents = useCallback(async () => {
    setLoading(true)
    setLoadError(null)
    try {
      const data = await slarkAgentApi.listManageable({
        skillId,
        versionId: versionId ?? undefined,
      })
      setGroups(data.groups ?? [])
      setVersionYanked(Boolean(data.versionYanked))
      setSelectedKeys(new Set())
    } catch (err) {
      const message = err instanceof Error ? err.message : ''
      setLoadError(message)
      setGroups([])
    } finally {
      setLoading(false)
    }
  }, [skillId, versionId])

  useEffect(() => {
    if (!open) {
      return
    }
    setSearchQuery('')
    setLastResults(null)
    void refreshAgents()
  }, [open, refreshAgents])

  const filteredGroups = useMemo(() => {
    const q = searchQuery.trim().toLowerCase()
    if (!q) return groups
    return groups
      .map((group) => ({
        ...group,
        items: group.items.filter(
          (item) =>
            item.displayName.toLowerCase().includes(q)
            || (item.projectName ?? '').toLowerCase().includes(q)
            || group.groupName.toLowerCase().includes(q),
        ),
      }))
      .filter((group) => group.items.length > 0)
  }, [groups, searchQuery])

  const selectableItems = useMemo(() => {
    const list: SlarkManageableAgentItem[] = []
    for (const group of groups) {
      for (const item of group.items) {
        if (item.eligible && item.assignmentState !== 'installed_same' && item.targetKind !== 'dsh_profile') {
          list.push(item)
        }
      }
    }
    return list
  }, [groups])

  const toggleItem = (item: SlarkManageableAgentItem) => {
    const key = itemSelectionKey(item)
    setSelectedKeys((prev) => {
      const next = new Set(prev)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  }

  const handleBatchInject = async () => {
    if (!versionId || selectedKeys.size === 0) return
    const chosen = selectableItems.filter((item) => selectedKeys.has(itemSelectionKey(item)))
    if (chosen.length === 0) return

    const toInstall = chosen.filter((item) => item.assignmentState === 'not_installed')
    const toUpgrade = chosen.filter((item) => item.assignmentState !== 'not_installed')

    setSubmitting(true)
    setLastResults(null)
    try {
      const collected: SlarkAgentLifecycleItemResult[] = []
      if (toInstall.length > 0) {
        const res = await slarkAgentApi.applyLifecycle({
          skillId,
          versionId,
          action: 'install',
          targets: toInstall.map((item) => ({
            targetKind: item.targetKind,
            targetId: item.targetId,
            projectId: item.projectId,
            hostId: item.hostId,
            expectedRevision: item.currentRevision,
          })),
          idempotencyKey: createIdempotencyKey('install', skillId),
        })
        collected.push(...(res.results ?? []))
      }
      if (toUpgrade.length > 0) {
        const res = await slarkAgentApi.applyLifecycle({
          skillId,
          versionId,
          action: 'upgrade',
          targets: toUpgrade.map((item) => ({
            targetKind: item.targetKind,
            targetId: item.targetId,
            projectId: item.projectId,
            hostId: item.hostId,
            expectedRevision: item.currentRevision,
          })),
          idempotencyKey: createIdempotencyKey('upgrade', skillId),
        })
        collected.push(...(res.results ?? []))
      }
      setLastResults(collected)
      const okCount = collected.filter((r) => r.ok).length
      const failCount = collected.length - okCount
      if (failCount === 0) {
        toast.success(t('skillDetail.injectToAgent.batchSuccess', { count: okCount }))
      } else {
        toast.error(t('skillDetail.injectToAgent.batchPartial', { ok: okCount, failed: failCount }))
      }
      await refreshAgents()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('skillDetail.injectToAgent.actionError'))
    } finally {
      setSubmitting(false)
    }
  }

  const handleSingleAction = async (
    item: SlarkManageableAgentItem,
    action: 'upgrade' | 'rollback' | 'remove',
  ) => {
    const key = itemSelectionKey(item)
    setBusyItemKey(key)
    setLastResults(null)
    try {
      const res = await slarkAgentApi.applyLifecycle({
        skillId,
        versionId: action === 'upgrade' ? versionId : null,
        action,
        targets: [
          {
            targetKind: item.targetKind,
            targetId: item.targetId,
            projectId: item.projectId,
            hostId: item.hostId,
            expectedRevision: item.currentRevision,
          },
        ],
        idempotencyKey: createIdempotencyKey(action, skillId),
      })
      const first = res.results?.[0]
      if (first?.ok) {
        toast.success(t(`skillDetail.injectToAgent.singleSuccess.${action}`, { agent: item.displayName }))
      } else {
        toast.error(first?.errorCode ?? t('skillDetail.injectToAgent.actionError'))
      }
      setLastResults(res.results ?? [])
      await refreshAgents()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('skillDetail.injectToAgent.actionError'))
    } finally {
      setBusyItemKey(null)
    }
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-w-2xl bg-card text-foreground border-border">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2 text-foreground">
            <Bot className="h-5 w-5 text-primary" />
            <span>{t('skillDetail.injectToAgent.title')}</span>
          </DialogTitle>
          <DialogDescription className="text-muted-foreground">
            {t('skillDetail.injectToAgent.description', {
              skill: skillDisplayName,
              version: versionLabel,
            })}
          </DialogDescription>
        </DialogHeader>

        {versionYanked && (
          <div
            data-testid="inject-version-yanked-banner"
            className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/10 px-3 py-2.5 text-sm text-destructive"
          >
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
            <span>{t('skillDetail.injectToAgent.versionYankedWarning')}</span>
          </div>
        )}

        <div className="flex items-center gap-2">
          <div className="relative flex-1">
            <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
            <Input
              value={searchQuery}
              onChange={(e) => setSearchQuery(e.target.value)}
              placeholder={t('skillDetail.injectToAgent.searchPlaceholder')}
              className="pl-9 bg-background text-foreground border-border"
            />
          </div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => void refreshAgents()}
            disabled={loading}
          >
            <RefreshCw className={cn('h-4 w-4', loading && 'animate-spin')} />
          </Button>
        </div>

        <div className="max-h-[380px] space-y-4 overflow-y-auto pr-1">
          {loading && (
            <div className="flex items-center justify-center gap-2 py-10 text-sm text-muted-foreground">
              <Loader2 className="h-4 w-4 animate-spin" />
              <span>{t('skillDetail.injectToAgent.loading')}</span>
            </div>
          )}

          {!loading && loadError !== null && (
            <div className="rounded-lg border border-destructive/40 bg-destructive/10 p-4 text-sm text-destructive">
              {loadError || t('skillDetail.injectToAgent.loadError')}
            </div>
          )}

          {!loading && loadError === null && filteredGroups.length === 0 && (
            <div className="rounded-lg border border-border/60 bg-secondary/20 p-6 text-center text-sm text-muted-foreground">
              {t('skillDetail.injectToAgent.empty')}
            </div>
          )}

          {!loading && loadError === null && filteredGroups.map((group) => (
            <div key={group.groupId} className="space-y-2">
              <div className="flex items-center gap-2 text-xs font-semibold uppercase tracking-wide text-muted-foreground">
                {groupIcon(group.targetKind)}
                <span>{group.groupName}</span>
                <span className="rounded-full bg-secondary px-2 py-0.5 text-[11px] font-medium text-foreground">
                  {group.items.length}
                </span>
              </div>
              <div className="space-y-2">
                {group.items.map((item) => {
                  const key = itemSelectionKey(item)
                  const isBusy = busyItemKey === key
                  const canCheck = item.eligible
                    && item.assignmentState !== 'installed_same'
                    && item.targetKind !== 'dsh_profile'
                    && Boolean(versionId)
                  const checked = selectedKeys.has(key)
                  const isYanked = item.assignmentState === 'yanked_invalidated'
                  const isInstalled = item.assignmentState !== 'not_installed'

                  return (
                    <div
                      key={key}
                      data-testid={`agent-item-${item.targetId}`}
                      className={cn(
                        'flex flex-col gap-2 rounded-xl border p-3 transition-colors sm:flex-row sm:items-center sm:justify-between',
                        isYanked
                          ? 'border-destructive/50 bg-destructive/5'
                          : !item.eligible
                            ? 'border-border/50 bg-muted/30 opacity-75'
                            : checked
                              ? 'border-primary/60 bg-primary/5'
                              : 'border-border/70 bg-background',
                      )}
                    >
                      <label className="flex min-w-0 flex-1 cursor-pointer items-start gap-3">
                        <input
                          type="checkbox"
                          className="mt-1 h-4 w-4 rounded border-border accent-primary disabled:cursor-not-allowed"
                          disabled={!canCheck || submitting || isBusy}
                          checked={checked}
                          onChange={() => toggleItem(item)}
                        />
                        <div className="min-w-0 flex-1 space-y-1">
                          <div className="flex flex-wrap items-center gap-2">
                            <span className="truncate text-sm font-medium text-foreground">
                              {item.displayName}
                            </span>
                            {item.assignmentState === 'installed_same' && (
                              <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/15 px-2 py-0.5 text-xs font-medium text-emerald-700 dark:text-emerald-300">
                                <CheckCircle2 className="h-3 w-3" />
                                {t('skillDetail.injectToAgent.stateInstalledSame')}
                              </span>
                            )}
                            {item.assignmentState === 'installed_other' && (
                              <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-xs font-medium text-amber-700 dark:text-amber-300">
                                {t('skillDetail.injectToAgent.stateInstalledOther', {
                                  version: item.currentVersion ?? '-',
                                })}
                              </span>
                            )}
                            {isYanked && (
                              <span className="inline-flex items-center gap-1 rounded-full bg-destructive/15 px-2 py-0.5 text-xs font-medium text-destructive">
                                <AlertTriangle className="h-3 w-3" />
                                {t('skillDetail.injectToAgent.stateYanked', {
                                  version: item.currentVersion ?? '-',
                                })}
                              </span>
                            )}
                          </div>
                          {!item.eligible && (
                            <p className="text-xs text-muted-foreground">
                              {t(resolveIneligibleReasonKey(item.ineligibleReason))}
                            </p>
                          )}
                          {item.eligible && item.targetKind === 'dsh_profile' && (
                            <p className="text-xs text-muted-foreground">
                              {t('skillDetail.injectToAgent.dshDesktopManagedHint')}
                            </p>
                          )}
                        </div>
                      </label>

                      <div className="flex shrink-0 items-center gap-1.5 pl-7 sm:pl-0">
                        {item.eligible
                          && item.targetKind !== 'dsh_profile'
                          && (item.assignmentState === 'installed_other' || isYanked)
                          && versionId && (
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            disabled={isBusy || submitting}
                            onClick={() => void handleSingleAction(item, 'upgrade')}
                          >
                            {t('skillDetail.injectToAgent.actions.upgrade')}
                          </Button>
                        )}
                        {item.targetKind !== 'dsh_profile' && item.previousVersionId && isInstalled && (
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            disabled={isBusy || submitting}
                            onClick={() => void handleSingleAction(item, 'rollback')}
                            title={t('skillDetail.injectToAgent.actions.rollback')}
                          >
                            <RotateCcw className="mr-1 h-3.5 w-3.5" />
                            {t('skillDetail.injectToAgent.actions.rollback')}
                          </Button>
                        )}
                        {isInstalled && (
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            className="text-destructive hover:bg-destructive/10 hover:text-destructive"
                            disabled={isBusy || submitting}
                            onClick={() => void handleSingleAction(item, 'remove')}
                          >
                            <Trash2 className="mr-1 h-3.5 w-3.5" />
                            {t('skillDetail.injectToAgent.actions.remove')}
                          </Button>
                        )}
                      </div>
                    </div>
                  )
                })}
              </div>
            </div>
          ))}
        </div>

        {lastResults && lastResults.some((r) => !r.ok) && (
          <div className="rounded-lg border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
            {lastResults
              .filter((r) => !r.ok)
              .map((r) => `${r.targetId}: ${r.errorCode ?? 'FAILED'}`)
              .join(' · ')}
          </div>
        )}

        <DialogFooter className="gap-2">
          <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
            {t('skillDetail.injectToAgent.close')}
          </Button>
          <Button
            type="button"
            data-testid="confirm-inject-agents-button"
            disabled={submitting || selectedKeys.size === 0 || !versionId || versionYanked}
            onClick={() => void handleBatchInject()}
          >
            {submitting && <Loader2 className="mr-2 h-4 w-4 animate-spin" />}
            {t('skillDetail.injectToAgent.confirmInject', { count: selectedKeys.size })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
