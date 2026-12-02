import { Markdown } from './Markdown'
import { Schema, typeLabel } from './Schema'
import Link from 'next/link'
import { type ApiName, getOperation, getParameters, getSpec, groupOf, resolveRef } from './spec'

export function MethodBadge({ method, small }: { method: string; small?: boolean }) {
  const m = method.toLowerCase()
  return <span className={`api-method api-method-${m}${small ? ' api-method-sm' : ''}`}>{m.toUpperCase()}</span>
}

/** Method badge + path, shown under the operation title. */
export function ApiEndpoint({ api, op }: { api: ApiName; op: string }) {
  const { method, path, operation } = getOperation(api, op)
  const tag: string | undefined = operation.tags?.[0]
  const group = tag ? groupOf(api, tag) : undefined
  return (
    <div className="api-endpoint">
      <MethodBadge method={method} />
      <code className="api-endpoint-path">
        {path.split(/(\{[^}]+\})/).map((part, i) =>
          part.startsWith('{') ? (
            <span key={i} className="api-path-param">
              {part}
            </span>
          ) : (
            part
          )
        )}
      </code>
      {operation.deprecated && <span className="api-chip api-chip-warn">deprecated</span>}
      {tag && (
        <span className="api-endpoint-tag">
          {group ? <Link href={group.route}>{tag}</Link> : tag}
        </span>
      )}
    </div>
  )
}

/** Path, query, header or cookie parameters of one operation. */
export function ApiParameters({ api, op, location }: { api: ApiName; op: string; location: string }) {
  const spec = getSpec(api)
  const params = getParameters(api, op).filter((p) => p.in === location)
  if (!params.length) return null
  return (
    <ul className="api-props api-params">
      {params.map((p) => {
        const schema = resolveRef(spec, p.schema || {}).schema
        const items = schema.items ? resolveRef(spec, schema.items).schema : undefined
        const enumValues = schema.enum || items?.enum
        const example = p.example ?? schema.example
        return (
          <li key={p.name} className="api-prop">
            <div className="api-prop-head">
              <span className="api-prop-name">{p.name}</span>
              {p.required && <span className="api-required">required</span>}
              <span className="api-type">{typeLabel(spec, p.schema || {})}</span>
              {schema.format && <span className="api-chip">format: {schema.format}</span>}
              {schema.default !== undefined && (
                <span className="api-chip">default: {JSON.stringify(schema.default)}</span>
              )}
              {schema.minimum !== undefined && <span className="api-chip">&gt;= {schema.minimum}</span>}
              {schema.maximum !== undefined && <span className="api-chip">&lt;= {schema.maximum}</span>}
              {p.deprecated && <span className="api-chip api-chip-warn">deprecated</span>}
            </div>
            <Markdown text={p.description} className="api-prop-desc" />
            {enumValues?.length ? (
              <div className="api-enum">
                <span className="api-muted">Allowed values:</span>
                {enumValues.map((v: any) => (
                  <code key={String(v)}>{String(v)}</code>
                ))}
              </div>
            ) : null}
            {example !== undefined && example !== '' && (
              <div className="api-example">
                <span className="api-muted">Example:</span> <code>{String(example)}</code>
              </div>
            )}
          </li>
        )
      })}
    </ul>
  )
}

function MediaTypes({ spec, content }: { spec: any; content: Record<string, any> }) {
  return (
    <>
      {Object.entries<any>(content).map(([mediaType, media]) => (
        <div key={mediaType} className="api-media">
          <div className="api-media-type">
            <span className="api-muted">Media type</span> <code>{mediaType}</code>
          </div>
          {media.schema && <Schema spec={spec} schema={media.schema} />}
        </div>
      ))}
    </>
  )
}

export function ApiRequestBody({ api, op }: { api: ApiName; op: string }) {
  const spec = getSpec(api)
  const { operation } = getOperation(api, op)
  if (!operation.requestBody) return null
  const body = resolveRef(spec, operation.requestBody).schema
  return (
    <div className="api-body">
      {body.required && <span className="api-required">required</span>}
      <Markdown text={body.description} />
      <MediaTypes spec={spec} content={body.content || {}} />
    </div>
  )
}

export function ApiResponse({ api, op, status }: { api: ApiName; op: string; status: string }) {
  const spec = getSpec(api)
  const { operation } = getOperation(api, op)
  const raw = operation.responses?.[status]
  if (!raw) return null
  const response = resolveRef(spec, raw).schema
  return (
    <div className="api-body">
      <Markdown text={response.description} />
      {response.content ? (
        <MediaTypes spec={spec} content={response.content} />
      ) : (
        <p className="api-muted">No response body.</p>
      )}
    </div>
  )
}

/** Operation description (markdown from the spec). */
export function ApiDescription({ api, op }: { api: ApiName; op: string }) {
  const { operation } = getOperation(api, op)
  return <Markdown text={operation.description} className="api-description" />
}

/** Tag description (markdown from the spec's tags section). */
export function ApiTagDescription({ api, tag }: { api: ApiName; tag: string }) {
  const def = (getSpec(api).tags || []).find((t: any) => t.name === tag)
  return <Markdown text={def?.description} className="api-description" />
}
