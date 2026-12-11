export type Role = 'AUTHOR' | 'REVIEWER' | 'AUDITOR' | 'AGENT'
export type Kind = 'TOOL' | 'RESOURCE' | 'TEMPLATE' | 'PROMPT'
export type Status = 'ACTIVE' | 'DRAFT' | 'SUSPENDED'

export const roleNames: Record<Role, string> = {
  AUTHOR: '配置开发者',
  REVIEWER: '发布审核人',
  AUDITOR: '安全审计员',
  AGENT: 'Agent',
}

export const kindNames: Record<Kind, string> = {
  TOOL: '工具',
  RESOURCE: '静态资源',
  TEMPLATE: '资源模板',
  PROMPT: '提示词',
}

export const statusNames: Record<Status, string> = { ACTIVE: '已上线', DRAFT: '草稿', SUSPENDED: '已停用' }

export interface Actor {
  tenant: string
  subject: string
  displayName: string
  role: Role
}

export interface Capability {
  kind: Kind
  key: string
  title: string
  description: string | null
  operation?: string
  inputSchema?: Record<string, unknown>
  outputSchema?: Record<string, unknown>
  sampleArguments?: Record<string, unknown>
  sampleAsset?: string
  text?: string
  message?: string
  arguments?: { name: string; description: string; required: boolean }[]
}

export interface Draft {
  name: string
  description: string
  instructions: string
  capabilities: Capability[]
}

export interface Service {
  slug: string
  draft: Draft
  draftVersion: number
  status: Status
  activeReleaseId: string | null
  activeVersion: string | null
  activationEpoch: number
  policyEpoch: number
  suspended: boolean
  updatedAt: string
}

export interface ServiceSummary {
  slug: string
  name: string
  description: string
  status: Status
  activeVersion: string | null
  capabilityCount: number
  updatedAt: string
}

export interface TestCase {
  kind: Kind
  key: string
  passed: boolean
  code: string
}

export interface TestReport {
  id: string
  draftVersion: number | null
  manifestHash: string
  cases: TestCase[]
  passed: boolean
  createdAt: string
  sourceReleaseId?: string
  sourceReleaseVersion?: string
}

export interface Release {
  id: string
  version: string
  manifestHash: string
  baseEpoch: number
  reportId: string
  state: 'CANDIDATE' | 'APPROVED' | 'REJECTED'
  author: string
  reviewer: string | null
  reviewNote: string | null
  summary: string
  createdAt: string
  activatedBefore: boolean
}

export interface FrozenRelease {
  release: Release
  manifest: { draft: Draft; operationFingerprints: Record<string, string> }
}

export interface Revalidation {
  report: TestReport
  candidate: Release | null
}

export type ImpactSeverity = 'BREAKING' | 'REVIEW' | 'COMPATIBLE'
export type ImpactReason = 'CAPABILITY_ADDED' | 'CAPABILITY_REMOVED' | 'INPUT_REMOVED' | 'INPUT_REQUIRED' | 'INPUT_NARROWED'
  | 'INPUT_OPTIONAL_ADDED' | 'INPUT_DEFAULT_CHANGED' | 'OUTPUT_ADDED' | 'OUTPUT_REMOVED' | 'OUTPUT_OPTIONAL'
  | 'OUTPUT_WIDENED' | 'OUTPUT_REQUIRED' | 'OUTPUT_NARROWED' | 'BINDING_CHANGED' | 'CONTENT_CHANGED' | 'DEFINITION_UPDATED'

export interface ReleaseImpact {
  service: string
  baseline: { id: string; version: string } | null
  target: { id: string; version: string }
  activationEpoch: number
  policyEpoch: number
  instructionsChanged: boolean
  unavailableTargets: { kind: Kind; key: string }[]
  changes: { kind: Kind; key: string; title: string; severity: ImpactSeverity; grantedAgents: number
    findings: { severity: ImpactSeverity; reason: ImpactReason; field: string | null }[] }[]
}

export interface Operation {
  key: string
  title: string
  queryArguments: string[]
  outputFields: string[]
  approvalRequired: boolean
  bodyArguments: string[]
  connection?: BusinessConnectionRef
}

export interface BusinessConnectionRef {
  key: string
  system: string
  environment: 'TEST' | 'PRODUCTION'
}

export interface BusinessConnection extends BusinessConnectionRef {
  systemName: string
  enabled: boolean
  epoch: number
  accountMode: 'EMPLOYEE_DELEGATION' | 'SERVICE_ACCOUNT'
}

export interface Scope {
  kind: Kind
  key: string
  discover: boolean
  use: boolean
  allowedAssets: string[]
  submitWrite?: boolean | null
}

export interface Access {
  policyEpoch: number
  connect: boolean
  capabilities: Scope[]
}

export type ConnectionIssue = 'SERVICE_UNPUBLISHED' | 'SERVICE_SUSPENDED' | 'AGENT_DISABLED' | 'CONNECTION_NOT_GRANTED'
export type AccessVerdict = 'ALLOWED' | 'CONNECTION_BLOCKED' | 'OPERATION_UNAVAILABLE' | 'DISCOVERY_NOT_GRANTED'
  | 'INVOCATION_NOT_GRANTED' | 'ASSET_REQUIRED' | 'ASSET_NOT_GRANTED' | 'WRITE_SUBMISSION_NOT_GRANTED' | 'WRITE_APPROVAL_REQUIRED'

export interface AccessReadiness {
  service: string
  subject: string
  asset: string | null
  releaseId: string | null
  releaseVersion: string | null
  activationEpoch: number
  policyEpoch: number
  checkedAt: string
  connectionIssues: ConnectionIssue[]
  capabilities: { kind: Kind; key: string; title: string; discovery: AccessVerdict; invocation: AccessVerdict }[]
}

export interface Subject {
  slug: string
  name: string
  role: Role
  enabled: boolean
}

export type WriteState = 'PENDING' | 'APPROVED' | 'REJECTED' | 'EXECUTING' | 'SUCCEEDED' | 'UNKNOWN' | 'RECONCILED' | 'EXPIRED' | 'WITHDRAWN'
export type ExternalOutcome = 'APPLIED' | 'NOT_APPLIED'

export const writeStateNames: Record<WriteState, string> = {
  PENDING: '待审核', APPROVED: '已批准', REJECTED: '已驳回', EXECUTING: '执行中', SUCCEEDED: '已完成',
  UNKNOWN: '待对账', RECONCILED: '已对账', EXPIRED: '已过期', WITHDRAWN: '已撤回',
}

export function writeStateTone(state: WriteState) {
  if (state === 'SUCCEEDED' || state === 'APPROVED' || state === 'RECONCILED') return 'ACTIVE'
  if (state === 'PENDING' || state === 'UNKNOWN') return 'CANDIDATE'
  if (state === 'REJECTED' || state === 'EXPIRED' || state === 'WITHDRAWN') return 'REJECTED'
  return 'DRAFT'
}

export interface WriteRequest {
  cursor: string
  id: string
  subject: string
  tool: string
  operation: string
  connectionKey: string | null
  connectionEpoch: number
  executionAccount: string | null
  releaseId: string
  activationEpoch: number
  policyEpoch: number
  payloadHash: string
  state: WriteState
  reviewer: string | null
  reviewNote: string | null
  reconciledBy: string | null
  reconciliation: ExternalOutcome | null
  reconciliationNote: string | null
  createdAt: string
  expiresAt: string
  updatedAt: string
  startedAt: string | null
  reconciliationRequestedAt?: string | null
}

export interface WriteDetail {
  request: WriteRequest
  arguments: Record<string, unknown> | null
}

export type McpProtocol = 'legacy' | 'modern'

export interface ConnectionEndpoint {
  protocol: McpProtocol
  protocolVersion: string
  path: string
  oauthMetadataPath: string | null
}

export interface ConnectionProfile {
  schemaVersion: 1
  tenant: string
  service: string
  transport: 'streamable-http'
  origin: string | null
  endpoints: [ConnectionEndpoint, ...ConnectionEndpoint[]]
  authentication: {
    apiKeyEnabled: boolean
    oauthIssuers: { issuer: string; requireDpop: boolean }[]
    oauthScope: string
  }
}

export interface KeyInfo {
  id: string
  subject: string
  expiresAt: string
  revokedAt: string | null
}

export interface IssuedKey {
  id: string
  secret: string
  expiresAt: string
}

export type RevocationState = 'PENDING' | 'CONFIRMED' | 'ATTENTION' | 'RECONCILED'

export interface EmployeeRevocation {
  id: string
  grantId: string
  connection: string
  subject: string
  account: string
  state: RevocationState
  attempts: number
  requestedBy: string
  requestId: string
  lastAttemptAt: string | null
  lastResult: string | null
  nextAttemptAt: string | null
  deadlineAt: string
  reconciliation: { reference: string; reviewer: string; recordedAt: string; requestId: string } | null
}

export interface AuditEvent {
  id: string
  subject: string
  requestId: string
  service: string | null
  releaseId: string | null
  action: string
  target: string
  result: string
  durationMs: number
  createdAt: string
}

export interface Page<T> {
  items: T[]
  nextCursor: string | null
}

export interface AuditExport extends Page<AuditEvent> {
  schemaVersion: number
  tenant: string
  exportedBy: string
  requestId: string
  exportedAt: string
  filters: Record<string, string | null>
  before: string | null
}

export function timeLabel(instant: string) {
  return new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium', timeZone: 'UTC' }).format(new Date(instant))
}
