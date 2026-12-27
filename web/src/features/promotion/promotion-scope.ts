import type { PromotionScopeKind, SkillVersion } from '@/api/types'

export const PROMOTION_SCOPE_LABEL_KEYS: Record<string, string> = {
  personal: 'promotions.scopePersonal',
  project: 'promotions.scopeProject',
  organization: 'promotions.scopeOrganization',
  public: 'promotions.scopePublic',
}

export function getPromotionScopeLabelKey(scopeKind: PromotionScopeKind | null | undefined): string | null {
  if (!scopeKind) {
    return null
  }
  return PROMOTION_SCOPE_LABEL_KEYS[scopeKind.toLowerCase()] ?? null
}

/**
 * Returns versions eligible for upward promotion according to the source scope:
 * - personal: PUBLISHED or UPLOADED (backed by SAFE scan gate on submit)
 * - project / organization / native: PUBLISHED only
 */
export function filterPromotableVersions(
  versions: readonly SkillVersion[] | undefined,
  sourceScopeKind?: PromotionScopeKind | null,
): SkillVersion[] {
  if (!versions?.length) {
    return []
  }
  const allowUploaded = sourceScopeKind?.toLowerCase() === 'personal'
  return versions.filter((version) =>
    version.status === 'PUBLISHED' || (allowUploaded && version.status === 'UPLOADED'),
  )
}
