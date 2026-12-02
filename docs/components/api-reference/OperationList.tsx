import Link from 'next/link'
import { MethodBadge } from './Operation'
import { type ApiName, type DocGroup, getSpec, HTTP_METHODS } from './spec'

interface Entry {
  method: string
  path: string
  summary: string
  route: string
  deprecated?: boolean
}

function collect(api: ApiName): Map<string, Entry[]> {
  const spec = getSpec(api)
  const byTag = new Map<string, Entry[]>()
  for (const [path, pathItem] of Object.entries<any>(spec.paths || {})) {
    for (const method of HTTP_METHODS) {
      const op = pathItem[method]
      if (!op || !op['x-doc-route']) continue
      const tag = op.tags?.[0] || 'Other'
      if (!byTag.has(tag)) byTag.set(tag, [])
      byTag.get(tag)!.push({
        method,
        path,
        summary: op.summary || op.operationId,
        route: op['x-doc-route'],
        deprecated: op.deprecated,
      })
    }
  }
  // Same order as the sidebar: by path, then method.
  for (const entries of byTag.values()) {
    entries.sort((a, b) =>
      a.path === b.path
        ? HTTP_METHODS.indexOf(a.method as any) - HTTP_METHODS.indexOf(b.method as any)
        : a.path.localeCompare(b.path)
    )
  }
  return byTag
}

function Rows({ entries }: { entries: Entry[] }) {
  return (
    <ul className="api-oplist">
      {entries.map((e) => (
        <li key={e.route}>
          <Link href={e.route} className="api-oplist-link">
            <MethodBadge method={e.method} small />
            <span className="api-oplist-text">
              <span className="api-oplist-summary">{e.summary}</span>
              <code className="api-oplist-path">{e.path}</code>
            </span>
            {e.deprecated && <span className="api-chip api-chip-warn">deprecated</span>}
          </Link>
        </li>
      ))}
    </ul>
  )
}

/** Operations of one tag (group pages), or of the whole API grouped like the sidebar (overview). */
export function ApiOperationList({ api, tag }: { api: ApiName; tag?: string }) {
  const byTag = collect(api)
  if (tag) return <Rows entries={byTag.get(tag) || []} />
  const groups: DocGroup[] = getSpec(api)['x-doc-groups'] || []
  return (
    <div className="api-overview-groups">
      {groups.map((g) => {
        const entries = g.tags.flatMap((t) => byTag.get(t) || [])
        return (
          <section key={g.route} className="api-overview-group">
            <h3 className="api-overview-group-title">
              <Link href={g.route}>{g.title}</Link>
              <span className="api-muted"> · {entries.length}</span>
            </h3>
            <Rows entries={entries} />
          </section>
        )
      })}
    </div>
  )
}
