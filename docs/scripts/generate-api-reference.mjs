#!/usr/bin/env node
// Generates the API reference pages from OpenAPI specs, per docs version:
//   v3: Core, Blockfrost and Analytics APIs (3.0.x)
//   v2: Core APIs only (2.0.x has no Blockfrost or Analytics APIs)
//
//   node scripts/generate-api-reference.mjs          # every version
//   node scripts/generate-api-reference.mjs v2       # one version
//
// Inputs (all under openapi/<version>):
//   raw/<api>.json           springdoc spec captured from a running Yaci Store
//                            with every optional API enabled: 3.x serves one spec per group at
//                            GET /v3/api-docs/{core-apis|blockfrost|analytics}, 2.0.x serves a
//                            single spec at GET /v3/api-docs. Servers are rewritten to
//                            localhost:8080.
//   descriptions/<api>.json  descriptions taken from the source code for operations, parameters,
//                            tags and schema properties. A value here replaces the spec's: it was
//                            written from the implementation, either because the spec had nothing
//                            or because the spec's text was a placeholder or inaccurate.
//                            It can also patch the spec: `addSchemas` adds components, an
//                            operation's `responseSchemas` replaces a wrong response schema and a
//                            schema's `propertySchemas` replaces a property's type (e.g. a number
//                            the JSON serializer writes as a string).
//   intro/<api>.mdx          hand-written intro for the API's overview page.
//
// Outputs:
//   generated/<api>.json                          enriched spec read by components/api-reference
//   app/docs/<version>/api-reference/<api>/**     overview, one page per tag, one page per operation
//
// The output folders are deleted and rewritten on every run; edit the inputs, not the outputs.
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const BASE_URL = 'http://localhost:8080'
const METHODS = ['get', 'post', 'put', 'patch', 'delete']

// springdoc tags are per controller and too fine-grained for a sidebar; group them.
const CORE_GROUPS = [
  { slug: 'blocks', title: 'Blocks', tags: ['Block Service'] },
  { slug: 'transactions', title: 'Transactions', tags: ['Transaction Service', 'Tx Submission Service', 'Utilities'] },
  { slug: 'addresses-utxos', title: 'Addresses & UTXOs', tags: ['Address Service'] },
  { slug: 'assets', title: 'Assets', tags: ['Asset Service', 'Asset API'] },
  { slug: 'token-metadata', title: 'Token Metadata', tags: ['Token Metadata Subjects', 'CIP-26 Metadata', 'CIP-68 Metadata'] },
  { slug: 'epochs-network', title: 'Epochs & Network', tags: ['Epoch Service', 'Local Epoch Service', 'Network Service', 'Network API'] },
  { slug: 'scripts', title: 'Scripts & Datums', tags: ['Script Service'] },
  { slug: 'staking-pools', title: 'Staking & Pools', tags: ['Staking Service', 'Pool Service', 'EpochStake API'] },
  { slug: 'accounts-rewards', title: 'Accounts & Rewards', tags: ['Account API', 'Reward API', 'MIR Service', 'AdaPot API'] },
  {
    slug: 'governance',
    title: 'Governance',
    tags: ['GovActionProposal Service', 'VotingProcedure Service', 'DRep Service', 'Delegation Vote Service', 'Committee Service', 'Constitution Service'],
  },
  { slug: 'governance-live', title: 'Governance (Live Node)', tags: ['Local Committee Service', 'Local Constitution Service', 'Local DRep Service'] },
  { slug: 'governance-state', title: 'Governance State', tags: ['Proposal API', 'DRep API', 'Governance Stats API'] },
  { slug: 'admin', title: 'Admin & Plugins', tags: ['Admin API', 'Plugin API', 'Scheduler Admin API'] },
]

const CORE = {
  name: 'core',
  title: 'Core APIs',
  // Admin UI backend endpoints that springdoc picks up but are internal to the bundled UI.
  excludePaths: [/^\/api\/admin-ui\//],
  tagSlug: (tag) => slugify(tag),
  groups: CORE_GROUPS,
}

const V3_APIS = [
  CORE,
  {
    name: 'blockfrost',
    title: 'Blockfrost APIs',
    excludePaths: [],
    tagSlug: (tag) => slugify(tag.replace(/^Blockfrost\s+/, '')),
  },
  {
    name: 'analytics',
    title: 'Analytics APIs',
    excludePaths: [],
    tagSlug: (tag) => slugify(tag),
  },
]

// `spec` is the key components/api-reference/spec.ts registers the generated spec under; the
// generated pages pass it as their `api` prop.
const VERSIONS = {
  v3: { apis: V3_APIS.map((api) => ({ ...api, spec: api.name })) },
  v2: { apis: [{ ...CORE, spec: 'v2-core' }] },
}

function slugify(text) {
  return String(text)
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
}

function readJson(file, fallback) {
  if (!fs.existsSync(file)) return fallback
  return JSON.parse(fs.readFileSync(file, 'utf8'))
}

/** Escapes text for use in MDX prose (headings), where { } < > are syntax. */
function mdxText(text) {
  return String(text)
    .replace(/\\/g, '\\\\')
    .replace(/([{}<>*_`[\]])/g, '\\$1')
}

function yamlString(text) {
  return JSON.stringify(String(text ?? ''))
}

function firstSentence(text) {
  if (!text) return ''
  const plain = text.replace(/`/g, '').replace(/\s+/g, ' ').trim()
  const m = /^(.+?[.!?])(\s|$)/.exec(plain)
  return (m ? m[1] : plain).slice(0, 200)
}

function resolveRef(spec, node) {
  let current = node
  const seen = new Set()
  while (current && current.$ref && !seen.has(current.$ref)) {
    seen.add(current.$ref)
    current = current.$ref
      .replace(/^#\//, '')
      .split('/')
      .reduce((n, k) => (n ? n[k] : undefined), spec)
  }
  return current || {}
}

// ---------------------------------------------------------------------------------------------
// Enrichment
// ---------------------------------------------------------------------------------------------

function applyDescriptions(spec, desc, api) {
  const stats = { ops: 0, params: 0, props: 0, missingOps: [] }

  // Tags: keep spec descriptions, fill gaps, make sure every used tag is declared.
  const tagDefs = new Map((spec.tags || []).map((t) => [t.name, { ...t }]))
  for (const [name, text] of Object.entries(desc.tags || {})) {
    const def = tagDefs.get(name) || { name }
    def.description = text
    tagDefs.set(name, def)
  }

  for (const [p, pathItem] of Object.entries(spec.paths)) {
    for (const method of METHODS) {
      const op = pathItem[method]
      if (!op) continue
      const key = `${method.toUpperCase()} ${p}`
      const d = desc.operations?.[key]
      if (d) {
        if (d.summary) op.summary = d.summary
        if (d.description) op.description = d.description
        // Corrects a response schema the spec got wrong (e.g. two DTOs sharing a simple class
        // name, which springdoc collapses into one component).
        for (const [status, schema] of Object.entries(d.responseSchemas || {})) {
          const response = op.responses?.[status]
          if (!response) {
            console.warn(`  [${api}] descriptions: ${key} has no ${status} response`)
            continue
          }
          for (const media of Object.values(response.content || {})) media.schema = schema
        }
        stats.ops++
      }
      for (const param of op.parameters || []) {
        const text = d?.parameters?.[param.name] ?? (param.description ? undefined : desc.parameters?.[param.name])
        if (text) {
          param.description = text
          stats.params++
        }
      }
      if (!op.summary) {
        stats.missingOps.push(key)
        op.summary = op.operationId
      }
      for (const tag of op.tags || []) if (!tagDefs.has(tag)) tagDefs.set(tag, { name: tag })
    }
  }

  const schemas = spec.components?.schemas || {}
  for (const [name, schema] of Object.entries(desc.addSchemas || {})) {
    if (schemas[name]) console.warn(`  [${api}] descriptions: addSchemas.${name} already exists, kept the spec's`)
    else schemas[name] = schema
  }
  for (const [name, d] of Object.entries(desc.schemas || {})) {
    const schema = schemas[name]
    if (!schema) {
      console.warn(`  [${api}] descriptions: unknown schema ${name}`)
      continue
    }
    if (!schema.description && d.description) schema.description = d.description
    for (const [prop, override] of Object.entries(d.propertySchemas || {})) {
      const target = schema.properties?.[prop]
      if (!target) {
        console.warn(`  [${api}] descriptions: unknown property ${name}.${prop}`)
        continue
      }
      schema.properties[prop] = { ...override, ...(target.description ? { description: target.description } : {}) }
    }
    for (const [prop, text] of Object.entries(d.properties || {})) {
      const target = schema.properties?.[prop]
      if (!target) {
        console.warn(`  [${api}] descriptions: unknown property ${name}.${prop}`)
        continue
      }
      target.description = text
      stats.props++
    }
  }

  spec.tags = [...tagDefs.values()]
  return stats
}

// ---------------------------------------------------------------------------------------------
// Code samples
// ---------------------------------------------------------------------------------------------

function sampleValue(spec, rawSchema, depth = 0) {
  const schema = resolveRef(spec, rawSchema || {})
  if (schema.example !== undefined) return schema.example
  if (schema.default !== undefined) return schema.default
  if (schema.enum?.length) return schema.enum[0]
  if (depth > 4) return null
  if (schema.allOf) return Object.assign({}, ...schema.allOf.map((s) => sampleValue(spec, s, depth + 1)))
  if (schema.oneOf || schema.anyOf) return sampleValue(spec, (schema.oneOf || schema.anyOf)[0], depth + 1)
  const type = Array.isArray(schema.type) ? schema.type.find((t) => t !== 'null') : schema.type
  if (type === 'array' || schema.items) return [sampleValue(spec, schema.items, depth + 1)]
  if (type === 'object' || schema.properties) {
    const out = {}
    for (const [k, v] of Object.entries(schema.properties || {})) out[k] = sampleValue(spec, v, depth + 1)
    if (!schema.properties && schema.additionalProperties && typeof schema.additionalProperties === 'object') {
      out.key = sampleValue(spec, schema.additionalProperties, depth + 1)
    }
    return out
  }
  if (type === 'integer' || type === 'number') return 0
  if (type === 'boolean') return false
  if (schema.format === 'date') return '2025-01-01'
  if (schema.format === 'date-time') return '2025-01-01T00:00:00Z'
  return 'string'
}

function paramSample(spec, param) {
  const schema = resolveRef(spec, param.schema || {})
  const v = param.example ?? schema.example ?? schema.default ?? schema.enum?.[0]
  return v === undefined ? undefined : String(v)
}

function buildSamples(spec, method, p, op) {
  const params = (op.parameters || []).map((x) => resolveRef(spec, x))
  let url = BASE_URL + p
  for (const param of params.filter((x) => x.in === 'path')) {
    const v = paramSample(spec, param)
    if (v !== undefined) url = url.replace(`{${param.name}}`, encodeURIComponent(v))
  }
  const query = params
    .filter((x) => x.in === 'query' && x.required)
    .map((x) => `${encodeURIComponent(x.name)}=${encodeURIComponent(paramSample(spec, x) ?? `{${x.name}}`)}`)
  if (query.length) url += `?${query.join('&')}`

  const headers = []
  let curlBody = null
  let fetchBody = null
  const body = op.requestBody ? resolveRef(spec, op.requestBody) : null
  if (body?.content) {
    const types = Object.keys(body.content)
    const mediaType = types.find((t) => t.includes('json')) || types[0]
    headers.push(['Content-Type', mediaType])
    const bodySchema = resolveRef(spec, body.content[mediaType].schema || {})
    if (mediaType.includes('json')) {
      const sample = JSON.stringify(sampleValue(spec, body.content[mediaType].schema), null, 2)
      curlBody = `--data '${sample.replace(/'/g, "'\\''")}'`
      fetchBody = `JSON.stringify(${sample.replace(/\n/g, '\n  ')})`
    } else if (bodySchema.format === 'byte' || bodySchema.format === 'binary') {
      // springdoc marks a byte[] request body as format: byte; those endpoints read raw bytes.
      curlBody = '--data-binary @tx.cbor'
      fetchBody = 'cborBytes // Uint8Array with the CBOR-serialized transaction'
    } else {
      // A String request body (also when the media type is application/cbor) is read as hex text.
      curlBody = "--data '<hex-encoded CBOR>'"
      fetchBody = "'<hex-encoded CBOR>'"
    }
  }

  // How a successful response should be read.
  const success = Object.entries(op.responses || {}).find(([status]) => /^2/.test(status))?.[1]
  const responseTypes = Object.keys(resolveRef(spec, success || {}).content || {})
  const binary = responseTypes.length > 0 && responseTypes.every((t) => /octet-stream|cbor/.test(t))
  const text = responseTypes.length > 0 && responseTypes.every((t) => t.startsWith('text/'))

  const curl = [`curl --request ${method.toUpperCase()} \\`, `  --url '${url}'`]
  for (const [k, v] of headers) curl[curl.length - 1] += ' \\', curl.push(`  --header '${k}: ${v}'`)
  if (curlBody) curl[curl.length - 1] += ' \\', curl.push(`  ${curlBody}`)
  if (binary) curl[curl.length - 1] += ' \\', curl.push('  --output response.cbor')

  const options = [`method: '${method.toUpperCase()}'`]
  if (headers.length) options.push(`headers: { ${headers.map(([k, v]) => `'${k}': '${v}'`).join(', ')} }`)
  if (fetchBody) options.push(`body: ${fetchBody}`)
  const js = [
    `const response = await fetch('${url}', {`,
    ...options.map((o, i) => `  ${o}${i < options.length - 1 ? ',' : ''}`),
    '})',
    binary
      ? 'const bytes = new Uint8Array(await response.arrayBuffer())'
      : text
        ? 'const data = await response.text()'
        : 'const data = await response.json()',
  ]
  return { curl: curl.join('\n'), js: js.join('\n') }
}

// ---------------------------------------------------------------------------------------------
// Page generation
// ---------------------------------------------------------------------------------------------

const STATUS_TEXT = {
  200: 'OK', 201: 'Created', 202: 'Accepted', 204: 'No Content', 400: 'Bad Request', 401: 'Unauthorized',
  403: 'Forbidden', 404: 'Not Found', 408: 'Request Timeout', 409: 'Conflict', 422: 'Unprocessable Entity', 425: 'Too Early',
  429: 'Too Many Requests', 500: 'Internal Server Error', 503: 'Service Unavailable',
}

function metaFile(entries) {
  const lines = entries.map(([key, title]) => `  ${JSON.stringify(key)}: ${title}`)
  return `// Generated by scripts/generate-api-reference.mjs. Do not edit.\nexport default {\n${lines.join(',\n')}\n}\n`
}

function navTitle(method, title) {
  // Sidebar entry with a method badge. The badge is drawn by CSS (::before from data-method) so
  // the element's only child is the title string: Nextra derives breadcrumb/pagination title
  // attributes from the text children, and nested elements there break hydration.
  return `<span className="api-nav-item api-nav-${method}" data-method="${method.toUpperCase()}">{${JSON.stringify(title)}}</span>`
}

function operationPage(api, spec, ref) {
  const { method, path: p, op, tag } = ref
  const params = (op.parameters || []).map((x) => resolveRef(spec, x))
  const locations = ['path', 'query', 'header', 'cookie'].filter((l) => params.some((x) => x.in === l))
  const samples = buildSamples(spec, method, p, op)
  const description = op.description || ''
  const out = []
  out.push('---')
  out.push(`title: ${yamlString(op.summary)}`)
  out.push(`description: ${yamlString(firstSentence(description) || `${method.toUpperCase()} ${p}`)}`)
  out.push('---')
  out.push('')
  out.push("import { Tabs } from 'nextra/components'")
  out.push("import { ApiEndpoint, ApiParameters, ApiRequestBody, ApiResponse, ApiDescription } from '@/components/api-reference'")
  out.push('')
  out.push(`# ${mdxText(op.summary)}`)
  out.push('')
  out.push(`<ApiEndpoint api="${api.spec}" op="${op.operationId}" />`)
  out.push('')
  out.push(`<ApiDescription api="${api.spec}" op="${op.operationId}" />`)
  out.push('')
  out.push("<Tabs items={['cURL', 'JavaScript']} storageKey=\"api-code-sample\">")
  out.push('  <Tabs.Tab>')
  out.push('```bash')
  out.push(samples.curl)
  out.push('```')
  out.push('  </Tabs.Tab>')
  out.push('  <Tabs.Tab>')
  out.push('```js')
  out.push(samples.js)
  out.push('```')
  out.push('  </Tabs.Tab>')
  out.push('</Tabs>')
  out.push('')
  if (locations.length) {
    out.push('## Parameters')
    out.push('')
    for (const l of locations) {
      out.push(`### ${l[0].toUpperCase()}${l.slice(1)} parameters`)
      out.push('')
      out.push(`<ApiParameters api="${api.spec}" op="${op.operationId}" location="${l}" />`)
      out.push('')
    }
  }
  if (op.requestBody) {
    out.push('## Request body')
    out.push('')
    out.push(`<ApiRequestBody api="${api.spec}" op="${op.operationId}" />`)
    out.push('')
  }
  const statuses = Object.keys(op.responses || {})
  if (statuses.length) {
    out.push('## Responses')
    out.push('')
    for (const status of statuses) {
      const text = STATUS_TEXT[status]
      out.push(`### ${status}${text ? ` ${text}` : ''}`)
      out.push('')
      out.push(`<ApiResponse api="${api.spec}" op="${op.operationId}" status="${status}" />`)
      out.push('')
    }
  }
  return out.join('\n')
}

function groupPage(api, spec, group) {
  const defs = group.tags.map((t) => spec.tags.find((d) => d.name === t))
  const out = []
  out.push('---')
  out.push(`title: ${yamlString(group.title)}`)
  out.push(`description: ${yamlString(firstSentence(defs[0]?.description) || `${group.title} — ${api.title} reference`)}`)
  out.push('---')
  out.push('')
  out.push("import { ApiOperationList, ApiTagDescription } from '@/components/api-reference'")
  out.push('')
  out.push(`# ${mdxText(group.title)}`)
  out.push('')
  if (group.tags.length === 1) {
    out.push(`<ApiTagDescription api="${api.spec}" tag=${JSON.stringify(group.tags[0])} />`)
    out.push('')
    out.push('## Operations')
    out.push('')
    out.push(`<ApiOperationList api="${api.spec}" tag=${JSON.stringify(group.tags[0])} />`)
    out.push('')
  } else {
    for (const tag of group.tags) {
      out.push(`## ${mdxText(tag)}`)
      out.push('')
      out.push(`<ApiTagDescription api="${api.spec}" tag=${JSON.stringify(tag)} />`)
      out.push('')
      out.push(`<ApiOperationList api="${api.spec}" tag=${JSON.stringify(tag)} />`)
      out.push('')
    }
  }
  return out.join('\n')
}

function overviewPage(api, intro) {
  const out = []
  out.push('---')
  out.push(`title: ${yamlString(api.title)}`)
  out.push(`description: ${yamlString(`Yaci Store ${api.title} reference`)}`)
  out.push('---')
  out.push('')
  out.push("import { ApiOperationList } from '@/components/api-reference'")
  out.push(intro.trim())
  out.push('')
  out.push('## Operations')
  out.push('')
  out.push(`<ApiOperationList api="${api.spec}" />`)
  out.push('')
  return out.join('\n')
}

function generate(version, api) {
  const OPENAPI_DIR = path.join(ROOT, 'openapi', version)
  const PAGES_DIR = path.join(ROOT, 'app', 'docs', version, 'api-reference')
  const ROUTE_BASE = `/docs/${version}/api-reference`
  const spec = readJson(path.join(OPENAPI_DIR, 'raw', `${api.name}.json`))
  const desc = readJson(path.join(OPENAPI_DIR, 'descriptions', `${api.name}.json`), {})
  const introFile = path.join(OPENAPI_DIR, 'intro', `${api.name}.mdx`)
  const intro = fs.existsSync(introFile) ? fs.readFileSync(introFile, 'utf8') : `# ${api.title}`

  for (const p of Object.keys(spec.paths)) {
    if (api.excludePaths.some((re) => re.test(p))) delete spec.paths[p]
  }
  const stats = applyDescriptions(spec, desc, api.name)

  // Collect operations by tag.
  const byTag = new Map()
  for (const [p, pathItem] of Object.entries(spec.paths)) {
    for (const method of METHODS) {
      const op = pathItem[method]
      if (!op) continue
      const tag = op.tags?.[0] || 'Other'
      if (!byTag.has(tag)) byTag.set(tag, [])
      byTag.get(tag).push({ method, path: p, op, tag })
    }
  }

  // Sidebar groups: configured for core (many fine-grained tags), one group per tag otherwise.
  const tags = [...byTag.keys()].sort((a, b) => a.localeCompare(b))
  let groups
  if (api.groups) {
    groups = api.groups.map((g) => ({ ...g, tags: g.tags.filter((t) => byTag.has(t)) })).filter((g) => g.tags.length)
    const grouped = new Set(groups.flatMap((g) => g.tags))
    const ungrouped = tags.filter((t) => !grouped.has(t))
    if (ungrouped.length) {
      console.warn(`  [${api.name}] tags not in any group (added as "Other"): ${ungrouped.join(', ')}`)
      groups.push({ slug: 'other', title: 'Other', tags: ungrouped })
    }
  } else {
    groups = tags.map((t) => ({ slug: api.tagSlug(t), title: t.replace(/^Blockfrost\s+/, ''), tags: [t] }))
  }

  const apiDir = path.join(PAGES_DIR, api.name)
  fs.rmSync(apiDir, { recursive: true, force: true })
  fs.mkdirSync(apiDir, { recursive: true })

  const groupMeta = []
  const docGroups = []
  for (const group of groups) {
    const groupRoute = `${ROUTE_BASE}/${api.name}/${group.slug}`
    const groupDir = path.join(apiDir, group.slug)
    fs.mkdirSync(groupDir, { recursive: true })
    groupMeta.push([group.slug, JSON.stringify(group.title)])
    docGroups.push({ title: group.title, route: groupRoute, tags: group.tags })

    const usedSlugs = new Set()
    const opMeta = []
    for (const tag of group.tags) {
      // Stable order inside a tag: by path, then method.
      const refs = byTag.get(tag).sort((a, b) =>
        a.path === b.path ? METHODS.indexOf(a.method) - METHODS.indexOf(b.method) : a.path.localeCompare(b.path)
      )
      for (const ref of refs) {
        let slug = slugify(ref.op.summary) || slugify(`${ref.method}-${ref.path}`)
        if (usedSlugs.has(slug)) slug = `${slug}-${ref.method}`
        let n = 2
        const base = slug
        while (usedSlugs.has(slug)) slug = `${base}-${n++}`
        usedSlugs.add(slug)
        ref.op['x-doc-route'] = `${groupRoute}/${slug}`
        opMeta.push([slug, navTitle(ref.method, ref.op.summary)])
        fs.mkdirSync(path.join(groupDir, slug), { recursive: true })
        fs.writeFileSync(path.join(groupDir, slug, 'page.mdx'), operationPage(api, spec, ref))
      }
    }
    // The group overview is the folder's own page, so clicking the sidebar folder opens it.
    fs.writeFileSync(path.join(groupDir, 'page.mdx'), groupPage(api, spec, group))
    fs.writeFileSync(path.join(groupDir, '_meta.jsx'), metaFile(opMeta))
  }

  fs.mkdirSync(path.join(apiDir, 'overview'), { recursive: true })
  fs.writeFileSync(path.join(apiDir, 'overview', 'page.mdx'), overviewPage(api, intro))
  fs.writeFileSync(path.join(apiDir, '_meta.jsx'), metaFile([['overview', JSON.stringify('Overview')], ...groupMeta]))

  spec['x-doc-groups'] = docGroups
  fs.mkdirSync(path.join(OPENAPI_DIR, 'generated'), { recursive: true })
  fs.writeFileSync(path.join(OPENAPI_DIR, 'generated', `${api.name}.json`), JSON.stringify(spec))

  const opCount = [...byTag.values()].reduce((n, r) => n + r.length, 0)
  console.log(
    `${version}/${api.name}: ${opCount} operations, ${tags.length} tags in ${groups.length} groups; descriptions applied to ` +
      `${stats.ops} operations, ${stats.params} parameters, ${stats.props} schema properties`
  )
  if (stats.missingOps.length) console.warn(`  operations without a summary: ${stats.missingOps.join(', ')}`)
}

const requested = process.argv.slice(2)
const unknown = requested.filter((v) => !VERSIONS[v])
if (unknown.length) {
  console.error(`Unknown version(s): ${unknown.join(', ')}. Known: ${Object.keys(VERSIONS).join(', ')}`)
  process.exit(1)
}
for (const version of requested.length ? requested : Object.keys(VERSIONS)) {
  for (const api of VERSIONS[version].apis) generate(version, api)
}
