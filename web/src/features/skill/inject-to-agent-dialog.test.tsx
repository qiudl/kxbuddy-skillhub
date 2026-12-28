// @vitest-environment jsdom
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { InjectToAgentDialog } from './inject-to-agent-dialog'

const mockListManageable = vi.fn()
const mockApplyLifecycle = vi.fn()

vi.mock('@/api/client', () => ({
  slarkAgentApi: {
    listManageable: (...args: unknown[]) => mockListManageable(...args),
    applyLifecycle: (...args: unknown[]) => mockApplyLifecycle(...args),
  },
}))

vi.mock('@/shared/lib/toast', () => ({
  toast: {
    success: vi.fn(),
    error: vi.fn(),
  },
}))

vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string, params?: Record<string, unknown>) =>
      params ? `${key}:${JSON.stringify(params)}` : key,
  }),
}))

describe('InjectToAgentDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  afterEach(() => {
    cleanup()
  })

  it('renders grouped manageable agents, grays out personal-skill team restriction, and executes batch inject', async () => {
    mockListManageable.mockResolvedValue({
      ok: true,
      versionYanked: false,
      groups: [
        {
          targetKind: 'personal',
          groupId: 'personal',
          groupName: '个人 Agent 与数字分身',
          items: [
            {
              targetKind: 'personal',
              targetId: 'ag-personal-1',
              projectId: 'proj-1',
              projectName: 'Alpha',
              displayName: 'My Twin',
              agentKind: 'personal',
              online: true,
              disabledByEmergencyLock: false,
              currentVersionId: null,
              currentVersion: null,
              currentRevision: '0',
              previousVersionId: null,
              assignmentState: 'not_installed',
              eligible: true,
              ineligibleReason: null,
            },
          ],
        },
        {
          targetKind: 'team_project',
          groupId: 'proj-1',
          groupName: 'Alpha',
          items: [
            {
              targetKind: 'team_project',
              targetId: 'ag-team-1',
              projectId: 'proj-1',
              projectName: 'Alpha',
              displayName: 'Team Reviewer',
              agentKind: 'team',
              online: true,
              disabledByEmergencyLock: false,
              currentVersionId: null,
              currentVersion: null,
              currentRevision: '0',
              previousVersionId: null,
              assignmentState: 'not_installed',
              eligible: false,
              ineligibleReason: 'PERSONAL_SKILL_TEAM_AGENT_FORBIDDEN',
            },
          ],
        },
      ],
    })
    mockApplyLifecycle.mockResolvedValue({
      ok: true,
      results: [
        {
          targetKind: 'personal',
          targetId: 'ag-personal-1',
          projectId: 'proj-1',
          ok: true,
          appliedRevision: '1',
          state: 'active',
        },
      ],
    })

    render(
      <InjectToAgentDialog
        open
        onOpenChange={vi.fn()}
        skillId={101}
        versionId={1001}
        skillDisplayName="Demo Skill"
        versionLabel="1.0.0"
      />,
    )

    await waitFor(() => {
      expect(screen.getByText('My Twin')).toBeTruthy()
      expect(screen.getByText('Team Reviewer')).toBeTruthy()
    })

    // Personal-skill team restriction reason shown & checkbox disabled
    expect(screen.getByText('skillDetail.injectToAgent.reasons.personalSkillTeamForbidden')).toBeTruthy()
    const checkboxes = screen.getAllByRole('checkbox') as HTMLInputElement[]
    expect(checkboxes[0]?.disabled).toBe(false)
    expect(checkboxes[1]?.disabled).toBe(true)

    fireEvent.click(checkboxes[0]!)
    fireEvent.click(screen.getByTestId('confirm-inject-agents-button'))

    await waitFor(() => {
      expect(mockApplyLifecycle).toHaveBeenCalledTimes(1)
      expect(mockListManageable).toHaveBeenCalledTimes(2)
    })
    const payload = mockApplyLifecycle.mock.calls[0]?.[0]
    expect(payload.action).toBe('install')
    expect(payload.skillId).toBe(101)
    expect(payload.versionId).toBe(1001)
    expect(payload.targets).toHaveLength(1)
    expect(payload.targets[0].targetId).toBe('ag-personal-1')
  })

  it('shows Yank warning banner and allows removing a yanked binding', async () => {
    mockListManageable.mockResolvedValue({
      ok: true,
      versionYanked: true,
      groups: [
        {
          targetKind: 'personal',
          groupId: 'personal',
          groupName: '个人 Agent 与数字分身',
          items: [
            {
              targetKind: 'personal',
              targetId: 'ag-yanked',
              projectId: 'proj-1',
              displayName: 'Yanked Bot',
              agentKind: 'personal',
              online: true,
              disabledByEmergencyLock: false,
              currentVersionId: 'v-1',
              currentVersion: '1.0.0',
              currentRevision: '2',
              previousVersionId: null,
              assignmentState: 'yanked_invalidated',
              eligible: false,
              ineligibleReason: 'VERSION_YANKED',
            },
          ],
        },
      ],
    })
    mockApplyLifecycle.mockResolvedValue({
      ok: true,
      results: [{ targetKind: 'personal', targetId: 'ag-yanked', ok: true, state: 'removed' }],
    })

    render(
      <InjectToAgentDialog
        open
        onOpenChange={vi.fn()}
        skillId={101}
        versionId={1001}
        skillDisplayName="Demo Skill"
        versionLabel="1.0.0"
      />,
    )

    await waitFor(() => {
      expect(screen.getByTestId('inject-version-yanked-banner')).toBeTruthy()
    })

    const removeBtn = screen.getByRole('button', { name: /skillDetail\.injectToAgent\.actions\.remove/ })
    fireEvent.click(removeBtn)

    await waitFor(() => {
      expect(mockApplyLifecycle).toHaveBeenCalledWith(
        expect.objectContaining({
          action: 'remove',
          skillId: 101,
        }),
      )
      expect(mockListManageable).toHaveBeenCalledTimes(2)
    })
  })
})
