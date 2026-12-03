import type { Capability, Kind } from './types'

const inputSchema = {
  type: 'object',
  properties: { asset_id: { type: 'string', minLength: 1, maxLength: 64 } },
  required: ['asset_id'],
  additionalProperties: false,
}

const outputSchema = {
  type: 'object',
  properties: {
    asset_id: { type: 'string', maxLength: 64 },
    mount: { type: 'string' },
    usage_percent: { type: 'number', minimum: 0, maximum: 100 },
  },
  required: ['asset_id', 'mount', 'usage_percent'],
  additionalProperties: false,
}

export function blankCapability(kind: Kind, operation?: string): Capability {
  const base = { kind, title: '', description: '', key: '' }
  switch (kind) {
    case 'TOOL':
      return { ...base, operation: operation ?? '', inputSchema: structuredClone(inputSchema),
        outputSchema: structuredClone(outputSchema), sampleArguments: { asset_id: 'SERVER-001' } }
    case 'TEMPLATE':
      return { ...base, key: 'inventory://assets/{asset_id}', operation: operation ?? '',
        outputSchema: structuredClone(outputSchema), sampleAsset: 'SERVER-001' }
    case 'RESOURCE':
      return { ...base, key: 'emp://inventory/guide', text: '' }
    case 'PROMPT':
      return { ...base, message: '', arguments: [] }
  }
}

export function inventoryExample(): Capability[] {
  return [
    { ...blankCapability('TOOL', 'inventory_disk_read'), key: 'server_disk_usage', title: '磁盘使用率',
      description: '按资产编号读取已授权资产的磁盘使用率。' },
    { ...blankCapability('RESOURCE'), title: '巡检指南', description: '了解资产磁盘巡检流程。',
      text: '巡检前确认资产编号。磁盘使用率达到 80% 时记录异常，并按运维流程复核。' },
    { ...blankCapability('TEMPLATE', 'inventory_disk_read'), title: '资产磁盘详情', description: '读取指定资产的磁盘使用情况。' },
    { ...blankCapability('PROMPT'), key: 'inspection_report', title: '巡检报告', description: '生成结构化运维巡检报告。',
      arguments: [{ name: 'asset_group', description: '需要覆盖的资产分组', required: true }],
      message: '请整理 ${asset_group} 的资产巡检报告，包含资产编号、磁盘使用率、异常和处置建议。' },
  ]
}

export function maintenanceExample(): Capability {
  return {
    kind: 'TOOL',
    key: 'request_maintenance',
    title: '提交维护工单',
    description: '为已授权资产申请维护工单。首次提交生成待审核记录，审核通过后使用相同参数和 request_key 执行。',
    operation: 'maintenance_request_create',
    inputSchema: {
      type: 'object', additionalProperties: false, required: ['asset_id', 'request_key', 'note'],
      properties: {
        asset_id: { type: 'string', maxLength: 64 },
        request_key: { type: 'string', minLength: 36, maxLength: 36, description: '本次业务请求的稳定 UUID。' },
        note: { type: 'string', minLength: 1, maxLength: 256 },
      },
    },
    outputSchema: {
      type: 'object', additionalProperties: false, required: ['asset_id', 'maintenance_id', 'status'],
      properties: { asset_id: { type: 'string' }, maintenance_id: { type: 'string' }, status: { type: 'string' } },
    },
    sampleArguments: { asset_id: 'SERVER-001', request_key: '00000000-0000-0000-0000-000000000001', note: '安排巡检' },
  }
}
