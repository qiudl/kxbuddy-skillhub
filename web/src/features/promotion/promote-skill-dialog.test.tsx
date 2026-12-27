/** @vitest-environment jsdom */
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { PromotionSourceTargets, SkillVersion } from '@/api/types'
import { PromoteSkillDialog } from './promote-skill-dialog'

vi.mock('react-i18next', async () => {
  const actual = await vi.importActual<typeof import('react-i18next')>('react-i18next')
  return {
    ...actual,
    useTranslation: () => ({
      i18n: { language: 'en' },
      t: (key: string, values?: Record<string, unknown>) => {
        if (!values) {
          return key
        }
        return `${key}:${JSON.stringify(values)}`
      },
    }),
  }
})

const personalTargets: PromotionSourceTargets = {
  sourceSkillId: 10,
  sourceScopeKind: 'personal',
  targets: [
    {
      targetNamespaceId: 201,
      targetScopeKind: 'project',
      targetDisplayName: 'Project Alpha',
      targetNamespaceSlug: 'proj-alpha',
      actorTargetRole: 'member',
      state: 'PENDING',
      targetSkillId: null,
      currentTargetVersion: null,
      pendingPromotionId: 90,
    },
    {
      targetNamespaceId: 202,
      targetScopeKind: 'project',
      targetDisplayName: 'Project Beta',
      targetNamespaceSlug: 'proj-beta',
      actorTargetRole: 'admin',
      state: 'INITIAL',
      targetSkillId: null,
      currentTargetVersion: null,
      pendingPromotionId: null,
    },
    {
      targetNamespaceId: 203,
      targetScopeKind: 'project',
      targetDisplayName: 'Project Gamma',
      targetNamespaceSlug: 'proj-gamma',
      actorTargetRole: 'owner',
      state: 'UPDATE',
      targetSkillId: 505,
      currentTargetVersion: '1.0.0',
      pendingPromotionId: null,
    },
  ],
}

const versions: SkillVersion[] = [
  {
    id: 11,
    version: '1.1.0',
    status: 'UPLOADED',
    fileCount: 3,
    totalSize: 1024,
    publishedAt: '2026-12-27T10:00:00Z',
    downloadAvailable: false,
  },
  {
    id: 10,
    version: '1.0.0',
    status: 'PUBLISHED',
    fileCount: 3,
    totalSize: 1024,
    publishedAt: '2026-12-26T10:00:00Z',
    downloadAvailable: true,
  },
]

describe('PromoteSkillDialog', () => {
  afterEach(() => cleanup())

  it('displays single-hop tier path, SAFE snapshot notice, disables PENDING targets, and submits chosen target', async () => {
    const onSubmit = vi.fn().mockResolvedValue(undefined)
    render(
      <PromoteSkillDialog
        open
        onOpenChange={vi.fn()}
        skillDisplayName="My Personal Skill"
        versions={versions}
        defaultVersionId={11}
        sourceTargets={personalTargets}
        isSubmitting={false}
        onSubmit={onSubmit}
      />,
    )

    expect(screen.getByText('promotions.scopePersonal')).toBeTruthy()
    expect(screen.getByText('promotions.safeSnapshotNotice')).toBeTruthy()

    const alphaRadio = screen.getByRole('radio', { name: /Project Alpha/ }) as HTMLButtonElement
    const betaRadio = screen.getByRole('radio', { name: /Project Beta/ }) as HTMLButtonElement
    const gammaRadio = screen.getByRole('radio', { name: /Project Gamma/ }) as HTMLButtonElement

    expect(alphaRadio.disabled).toBe(true)
    expect(betaRadio.getAttribute('aria-checked')).toBe('true')
    expect(screen.getByRole('button', { name: 'promotions.submitShareButton' })).toBeTruthy()

    fireEvent.click(gammaRadio)
    expect(gammaRadio.getAttribute('aria-checked')).toBe('true')
    const upgradeButton = screen.getByRole('button', { name: 'promotions.submitUpgradeButton' })
    fireEvent.click(upgradeButton)

    await waitFor(() =>
      expect(onSubmit).toHaveBeenCalledWith({
        sourceVersionId: 11,
        target: personalTargets.targets[2],
      }),
    )
  })

  it('requires PUBLISHED versions for project/organization sources', () => {
    const onSubmit = vi.fn()
    render(
      <PromoteSkillDialog
        open
        onOpenChange={vi.fn()}
        skillDisplayName="Project Skill"
        versions={[versions[0]!]}
        sourceTargets={{
          sourceSkillId: 20,
          sourceScopeKind: 'project',
          targets: [
            {
              targetNamespaceId: 301,
              targetScopeKind: 'organization',
              targetDisplayName: 'Acme Corp',
              targetNamespaceSlug: 'org-acme',
              actorTargetRole: 'admin',
              state: 'INITIAL',
              targetSkillId: null,
              currentTargetVersion: null,
              pendingPromotionId: null,
            },
          ],
        }}
        isSubmitting={false}
        onSubmit={onSubmit}
      />,
    )

    expect(screen.getByText('promotions.noEligibleVersion')).toBeTruthy()
    const submitBtn = screen.getByRole('button', { name: 'promotions.submitShareButton' }) as HTMLButtonElement
    expect(submitBtn.disabled).toBe(true)
  })
})
