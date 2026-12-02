import React from 'react'
import { Markdown } from './Markdown'
import { resolveRef } from './spec'

// Renders an OpenAPI schema as a nested property tree (similar to starlight-openapi):
// each property shows its name, required flag, type, constraints and description, and
// objects/arrays expand into their own properties with native <details> (no client JS).

const MAX_DEPTH = 8

interface Ctx {
  spec: any
  depth: number
  seen: string[]
}

function mergeAllOf(spec: any, schema: any): any {
  if (!Array.isArray(schema.allOf)) return schema
  const merged: any = { ...schema, allOf: undefined, properties: { ...(schema.properties || {}) } }
  const required = new Set<string>(schema.required || [])
  for (const part of schema.allOf) {
    const resolved = mergeAllOf(spec, resolveRef(spec, part).schema)
    Object.assign(merged.properties, resolved.properties || {})
    for (const r of resolved.required || []) required.add(r)
    for (const key of ['type', 'description', 'format', 'enum', 'items', 'nullable']) {
      if (merged[key] === undefined && resolved[key] !== undefined) merged[key] = resolved[key]
    }
  }
  if (!merged.type && Object.keys(merged.properties).length) merged.type = 'object'
  merged.required = [...required]
  return merged
}

function normalize(spec: any, raw: any): { schema: any; refName?: string } {
  const { schema, refName } = resolveRef(spec, raw)
  return { schema: mergeAllOf(spec, schema), refName }
}

function typeOf(schema: any): string {
  if (Array.isArray(schema.type)) return schema.type.filter((t: string) => t !== 'null').join(' | ')
  if (schema.type) return schema.type
  if (schema.properties || schema.additionalProperties) return 'object'
  if (schema.items) return 'array'
  return ''
}

export function typeLabel(spec: any, raw: any): string {
  const { schema, refName } = normalize(spec, raw)
  const t = typeOf(schema)
  if (t === 'array') {
    const items = schema.items ? typeLabel(spec, schema.items) : 'any'
    return `Array<${items || 'any'}>`
  }
  if (t === 'object' && schema.additionalProperties && !schema.properties) {
    const value =
      schema.additionalProperties === true ? 'any' : typeLabel(spec, schema.additionalProperties) || 'any'
    return `Map<string, ${value}>`
  }
  if (!t && (schema.oneOf || schema.anyOf)) return 'one of'
  if (!t && refName) return refName
  return t || 'any'
}

function hasChildren(spec: any, raw: any): boolean {
  const { schema } = normalize(spec, raw)
  const t = typeOf(schema)
  if (t === 'array') return schema.items ? hasChildren(spec, schema.items) : false
  if (schema.oneOf || schema.anyOf) return true
  if (schema.properties && Object.keys(schema.properties).length) return true
  if (schema.additionalProperties && typeof schema.additionalProperties === 'object') {
    return hasChildren(spec, schema.additionalProperties)
  }
  return false
}

function Constraints({ schema }: { schema: any }) {
  const items: React.ReactNode[] = []
  if (schema.format) items.push(<span key="format" className="api-chip">format: {schema.format}</span>)
  if (schema.default !== undefined) {
    items.push(<span key="default" className="api-chip">default: {JSON.stringify(schema.default)}</span>)
  }
  if (schema.minimum !== undefined) items.push(<span key="min" className="api-chip">&gt;= {schema.minimum}</span>)
  if (schema.maximum !== undefined) items.push(<span key="max" className="api-chip">&lt;= {schema.maximum}</span>)
  if (schema.minLength !== undefined) items.push(<span key="minl" className="api-chip">min length: {schema.minLength}</span>)
  if (schema.maxLength !== undefined) items.push(<span key="maxl" className="api-chip">max length: {schema.maxLength}</span>)
  if (schema.pattern) items.push(<span key="pattern" className="api-chip">pattern: <code>{schema.pattern}</code></span>)
  if (schema.nullable || (Array.isArray(schema.type) && schema.type.includes('null'))) {
    items.push(<span key="nullable" className="api-chip">nullable</span>)
  }
  if (schema.deprecated) items.push(<span key="dep" className="api-chip api-chip-warn">deprecated</span>)
  if (!items.length) return null
  return <span className="api-constraints">{items}</span>
}

function EnumValues({ values }: { values?: any[] }) {
  if (!values?.length) return null
  return (
    <div className="api-enum">
      <span className="api-muted">Allowed values:</span>
      {values.map((v) => (
        <code key={String(v)}>{String(v)}</code>
      ))}
    </div>
  )
}

function Example({ value }: { value: any }) {
  if (value === undefined || value === null || value === '') return null
  const text = typeof value === 'string' ? value : JSON.stringify(value)
  return (
    <div className="api-example">
      <span className="api-muted">Example:</span> <code>{text}</code>
    </div>
  )
}

/** The children of a schema: object properties, array item properties, map values or variants. */
function SchemaBody({ raw, ctx }: { raw: any; ctx: Ctx }) {
  const { spec } = ctx
  const { schema, refName } = normalize(spec, raw)
  if (ctx.depth > MAX_DEPTH) return <div className="api-muted">…</div>
  if (refName && ctx.seen.includes(refName)) {
    return <div className="api-muted">Recursive reference to {refName}</div>
  }
  const next: Ctx = { ...ctx, depth: ctx.depth + 1, seen: refName ? [...ctx.seen, refName] : ctx.seen }
  const t = typeOf(schema)

  if (t === 'array' && schema.items) return <SchemaBody raw={schema.items} ctx={next} />

  const variants = schema.oneOf || schema.anyOf
  if (variants) {
    return (
      <div className="api-variants">
        <div className="api-muted">{schema.oneOf ? 'One of:' : 'Any of:'}</div>
        {variants.map((v: any, i: number) => (
          <div key={i} className="api-variant">
            <div className="api-variant-title">
              <span className="api-type">{typeLabel(spec, v)}</span>
            </div>
            <SchemaBody raw={v} ctx={next} />
          </div>
        ))}
      </div>
    )
  }

  if (schema.properties) {
    const required = new Set<string>(schema.required || [])
    return (
      <ul className="api-props">
        {Object.entries<any>(schema.properties).map(([name, prop]) => (
          <SchemaProperty key={name} name={name} raw={prop} required={required.has(name)} ctx={next} />
        ))}
      </ul>
    )
  }

  if (schema.additionalProperties && typeof schema.additionalProperties === 'object') {
    return (
      <ul className="api-props">
        <SchemaProperty name="{key}" raw={schema.additionalProperties} required={false} ctx={next} />
      </ul>
    )
  }
  return null
}

function SchemaProperty({ name, raw, required, ctx }: { name: string; raw: any; required: boolean; ctx: Ctx }) {
  const { spec } = ctx
  const { schema } = normalize(spec, raw)
  // A $ref sibling description (OpenAPI 3.1) wins over the referenced schema's own description.
  const description = raw.description ?? schema.description
  const itemSchema = typeOf(schema) === 'array' && schema.items ? normalize(spec, schema.items).schema : undefined
  const head = (
    <>
      <span className="api-prop-name">{name}</span>
      {required && <span className="api-required">required</span>}
      <span className="api-type">{typeLabel(spec, raw)}</span>
      <Constraints schema={schema} />
    </>
  )
  const details = (
    <>
      <Markdown text={description} className="api-prop-desc" />
      <EnumValues values={schema.enum || itemSchema?.enum} />
      <Example value={raw.example ?? schema.example} />
    </>
  )
  if (!hasChildren(spec, raw)) {
    return (
      <li className="api-prop">
        <div className="api-prop-head">{head}</div>
        {details}
      </li>
    )
  }
  return (
    <li className="api-prop">
      <details className="api-collapse">
        <summary className="api-prop-head">{head}</summary>
        {details}
        <SchemaBody raw={raw} ctx={ctx} />
      </details>
    </li>
  )
}

/** Top-level schema block used for request and response bodies. */
export function Schema({ spec, schema }: { spec: any; schema: any }) {
  if (!schema) return null
  const { schema: resolved } = normalize(spec, schema)
  return (
    <div className="api-schema">
      <div className="api-schema-head">
        <span className="api-type">{typeLabel(spec, schema)}</span>
        <Constraints schema={resolved} />
      </div>
      <Markdown text={schema.description ?? resolved.description} className="api-prop-desc" />
      <EnumValues values={resolved.enum} />
      <SchemaBody raw={schema} ctx={{ spec, depth: 0, seen: [] }} />
    </div>
  )
}
