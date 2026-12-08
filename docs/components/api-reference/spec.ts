// Access to the generated OpenAPI specs that back the API reference pages.
//
// The JSON files under openapi/<version>/generated are written by scripts/generate-api-reference.mjs
// (raw springdoc spec + descriptions taken from the source code). Only server components import
// this module, so the specs are never shipped to the browser.
import core from '../../openapi/v3/generated/core.json'
import blockfrost from '../../openapi/v3/generated/blockfrost.json'
import analytics from '../../openapi/v3/generated/analytics.json'
import v2Core from '../../openapi/v2/generated/core.json'

// v3 specs keep their plain names; older versions are prefixed (the generator's `spec` key).
export type ApiName = 'core' | 'blockfrost' | 'analytics' | 'v2-core'

const SPECS: Record<ApiName, any> = { core, blockfrost, analytics, 'v2-core': v2Core }

export const HTTP_METHODS = ['get', 'post', 'put', 'patch', 'delete', 'head', 'options'] as const

export function getSpec(api: ApiName): any {
  const spec = SPECS[api]
  if (!spec) throw new Error(`Unknown API spec: ${api}`)
  return spec
}

export interface OperationRef {
  method: string
  path: string
  operation: any
  pathItem: any
}

const opIndex = new Map<string, Map<string, OperationRef>>()

export function getOperation(api: ApiName, operationId: string): OperationRef {
  let index = opIndex.get(api)
  if (!index) {
    index = new Map()
    const spec = getSpec(api)
    for (const [path, pathItem] of Object.entries<any>(spec.paths || {})) {
      for (const method of HTTP_METHODS) {
        const operation = pathItem[method]
        if (operation?.operationId) index.set(operation.operationId, { method, path, operation, pathItem })
      }
    }
    opIndex.set(api, index)
  }
  const ref = index.get(operationId)
  if (!ref) throw new Error(`Operation ${operationId} not found in ${api} spec`)
  return ref
}

/** Resolves a local "#/components/..." reference. Returns the schema and the referenced name. */
export function resolveRef(spec: any, schema: any): { schema: any; refName?: string } {
  let current = schema
  let refName: string | undefined
  const guard = new Set<string>()
  while (current && typeof current.$ref === 'string') {
    const ref: string = current.$ref
    if (guard.has(ref)) break
    guard.add(ref)
    refName = ref.split('/').pop()
    current = ref
      .replace(/^#\//, '')
      .split('/')
      .reduce((node: any, key: string) => (node ? node[decodeURIComponent(key)] : undefined), spec)
  }
  return { schema: current ?? {}, refName }
}

/** Path + operation-level parameters, with refs resolved and operation-level overrides applied. */
export function getParameters(api: ApiName, operationId: string): any[] {
  const spec = getSpec(api)
  const { operation, pathItem } = getOperation(api, operationId)
  const merged = new Map<string, any>()
  for (const p of [...(pathItem.parameters || []), ...(operation.parameters || [])]) {
    const param = resolveRef(spec, p).schema
    merged.set(`${param.in}:${param.name}`, param)
  }
  return [...merged.values()]
}

export interface DocGroup {
  title: string
  route: string
  tags: string[]
}

/** The sidebar group (written by the generator as x-doc-groups) that holds a tag. */
export function groupOf(api: ApiName, tag: string): DocGroup | undefined {
  const groups: DocGroup[] = getSpec(api)['x-doc-groups'] || []
  return groups.find((g) => g.tags.includes(tag))
}
