import { useEffect, useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ArrowRight, ArrowUpCircle, CheckCircle2, Clock, ShieldCheck } from 'lucide-react'
import type { PromotionSourceTargets, PromotionTargetOption, SkillVersion } from '@/api/types'
import { filterPromotableVersions, getPromotionScopeLabelKey } from '@/features/promotion/promotion-scope'
import { cn } from '@/shared/lib/utils'
import { Button } from '@/shared/ui/button'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/shared/ui/dialog'
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/shared/ui/select'

export interface PromoteSkillDialogProps {
  open: boolean
  onOpenChange: (open: boolean) => void
  skillDisplayName: string
  versions: readonly SkillVersion[]
  defaultVersionId?: number | null
  sourceTargets: PromotionSourceTargets
  isSubmitting: boolean
  onSubmit: (params: { sourceVersionId: number; target: PromotionTargetOption }) => Promise<void> | void
}

function resolveTargetStateLabelKey(state: string): string {
  switch (state) {
    case 'PENDING':
      return 'promotions.targetStatePending'
    case 'UPDATE':
      return 'promotions.targetStateUpdate'
    default:
      return 'promotions.targetStateInitial'
  }
}

/**
 * Tiered upward single-hop promotion dialog (personal -> project -> organization -> public).
 * Displays eligible versions, SAFE scan + Copy-on-Promote notice, and live per-target state.
 */
export function PromoteSkillDialog({
  open,
  onOpenChange,
  skillDisplayName,
  versions,
  defaultVersionId,
  sourceTargets,
  isSubmitting,
  onSubmit,
}: PromoteSkillDialogProps) {
  const { t } = useTranslation()
  const eligibleVersions = useMemo(
    () => filterPromotableVersions(versions, sourceTargets.sourceScopeKind),
    [versions, sourceTargets.sourceScopeKind],
  )
  const firstActionableTarget = useMemo(
    () => sourceTargets.targets.find((target) => target.state !== 'PENDING') ?? null,
    [sourceTargets.targets],
  )

  const [selectedVersionId, setSelectedVersionId] = useState<string>(() => {
    const preferred = eligibleVersions.find((v) => v.id === defaultVersionId) ?? eligibleVersions[0]
    return preferred ? String(preferred.id) : ''
  })
  const [selectedTargetId, setSelectedTargetId] = useState<number | null>(
    () => firstActionableTarget?.targetNamespaceId ?? null,
  )

  useEffect(() => {
    if (!open) {
      return
    }
    const preferred = eligibleVersions.find((v) => v.id === defaultVersionId) ?? eligibleVersions[0]
    setSelectedVersionId(preferred ? String(preferred.id) : '')
    setSelectedTargetId(firstActionableTarget?.targetNamespaceId ?? null)
  }, [open, defaultVersionId, eligibleVersions, firstActionableTarget])

  const selectedVersion = eligibleVersions.find((v) => String(v.id) === selectedVersionId) ?? eligibleVersions[0] ?? null
  const selectedTarget = sourceTargets.targets.find((target) => target.targetNamespaceId === selectedTargetId) ?? null
  const sourceTierKey = getPromotionScopeLabelKey(sourceTargets.sourceScopeKind)
  const targetTierKey = getPromotionScopeLabelKey(sourceTargets.targets[0]?.targetScopeKind)
  const canSubmit = Boolean(selectedVersion && selectedTarget && selectedTarget.state !== 'PENDING' && !isSubmitting)

  const handleConfirm = async () => {
    if (!selectedVersion || !selectedTarget || selectedTarget.state === 'PENDING') {
      return
    }
    await onSubmit({
      sourceVersionId: selectedVersion.id,
      target: selectedTarget,
    })
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent aria-label={t('promotions.dialogTitle')} className="overflow-x-hidden sm:max-w-lg">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <ArrowUpCircle className="h-5 w-5 text-primary" />
            <span>{t('promotions.dialogTitle')}</span>
          </DialogTitle>
          <DialogDescription>
            {t('promotions.dialogDescription', { skill: skillDisplayName })}
          </DialogDescription>
        </DialogHeader>

        <div className="space-y-4">
          {sourceTierKey && targetTierKey && (
            <div className="flex flex-wrap items-center gap-2 rounded-lg border border-border/70 bg-muted/40 px-3 py-2 text-xs font-medium text-foreground">
              <span className="rounded-md bg-secondary px-2 py-0.5 text-foreground">{t(sourceTierKey)}</span>
              <ArrowRight className="h-3.5 w-3.5 text-muted-foreground" aria-hidden="true" />
              <span className="rounded-md bg-primary/15 px-2 py-0.5 text-primary">{t(targetTierKey)}</span>
              <span className="text-muted-foreground">{t('promotions.singleHopHint')}</span>
            </div>
          )}

          <div className="flex items-start gap-2.5 rounded-lg border border-border/70 bg-secondary/40 px-3 py-2.5 text-xs leading-relaxed text-muted-foreground">
            <ShieldCheck className="mt-0.5 h-4 w-4 shrink-0 text-primary" aria-hidden="true" />
            <span>{t('promotions.safeSnapshotNotice')}</span>
          </div>

          <div className="space-y-1.5">
            <label htmlFor="tiered-promotion-version" className="block text-sm font-medium text-foreground">
              {t('skillDetail.promotionSourceVersion')}
            </label>
            {eligibleVersions.length > 0 ? (
              <Select value={selectedVersion ? String(selectedVersion.id) : ''} onValueChange={setSelectedVersionId}>
                <SelectTrigger id="tiered-promotion-version" aria-label={t('skillDetail.promotionSourceVersion')}>
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  {eligibleVersions.map((version) => (
                    <SelectItem key={version.id} value={String(version.id)}>
                      v{version.version} ({version.status})
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            ) : (
              <p className="rounded-lg border border-dashed border-border/70 px-3 py-2 text-sm text-muted-foreground">
                {t('promotions.noEligibleVersion')}
              </p>
            )}
          </div>

          <div className="space-y-2">
            <div className="text-sm font-medium text-foreground">{t('promotions.selectTargetLabel')}</div>
            <div className="max-h-64 space-y-2 overflow-y-auto pr-1" role="radiogroup" aria-label={t('promotions.selectTargetLabel')}>
              {sourceTargets.targets.map((target) => {
                const isPending = target.state === 'PENDING'
                const isSelected = selectedTargetId === target.targetNamespaceId && !isPending
                const tierKey = getPromotionScopeLabelKey(target.targetScopeKind)
                return (
                  <button
                    key={target.targetNamespaceId}
                    type="button"
                    role="radio"
                    aria-checked={isSelected}
                    disabled={isPending}
                    onClick={() => setSelectedTargetId(target.targetNamespaceId)}
                    className={cn(
                      'w-full rounded-xl border p-3 text-left transition-colors',
                      isPending
                        ? 'cursor-not-allowed border-border/60 bg-muted/30 opacity-75'
                        : isSelected
                          ? 'border-primary bg-primary/10 ring-1 ring-primary'
                          : 'border-border/70 bg-background hover:border-border hover:bg-accent/50',
                    )}
                  >
                    <div className="flex flex-wrap items-start justify-between gap-2">
                      <div className="min-w-0 flex-1">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="truncate text-sm font-semibold text-foreground">{target.targetDisplayName}</span>
                          {tierKey && (
                            <span className="shrink-0 rounded-full border border-border/70 bg-secondary/70 px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
                              {t(tierKey)}
                            </span>
                          )}
                        </div>
                        <p className="mt-0.5 break-all text-xs text-muted-foreground">@{target.targetNamespaceSlug}</p>
                      </div>
                      <span
                        className={cn(
                          'inline-flex shrink-0 items-center gap-1 rounded-full px-2.5 py-0.5 text-xs font-medium',
                          isPending
                            ? 'bg-secondary text-muted-foreground'
                            : target.state === 'UPDATE'
                              ? 'bg-primary/15 text-primary'
                              : 'border border-border/70 bg-background text-foreground',
                        )}
                      >
                        {isPending ? (
                          <Clock className="h-3 w-3" aria-hidden="true" />
                        ) : target.state === 'UPDATE' ? (
                          <CheckCircle2 className="h-3 w-3" aria-hidden="true" />
                        ) : null}
                        {t(resolveTargetStateLabelKey(target.state))}
                      </span>
                    </div>
                    {target.currentTargetVersion && (
                      <p className="mt-1.5 text-xs text-muted-foreground">
                        {t('promotions.targetCurrentVersionLabel', { version: target.currentTargetVersion })}
                      </p>
                    )}
                  </button>
                )
              })}
            </div>
          </div>
        </div>

        <DialogFooter>
          <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
            {t('dialog.cancel')}
          </Button>
          <Button type="button" onClick={handleConfirm} disabled={!canSubmit}>
            {isSubmitting
              ? t('skillDetail.processing')
              : selectedTarget?.state === 'UPDATE'
                ? t('promotions.submitUpgradeButton')
                : t('promotions.submitShareButton')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
