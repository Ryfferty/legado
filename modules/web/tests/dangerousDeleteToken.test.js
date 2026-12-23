import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const readSource = path =>
  readFileSync(new URL(`../src/${path}`, import.meta.url), 'utf8')

test('forces access tokens for dangerous delete routes when protection is off', () => {
  const axios = readSource('api/axios.ts')
  const token = readSource('api/sourceToken.ts')
  const forced = axios.match(
    /const requireTokenPaths = new Set\(\[([\s\S]*?)\]\)/,
  )?.[1]
  const protectedPaths = axios.match(
    /const protectedSourcePaths = new Set\(\[([\s\S]*?)\]\)/,
  )?.[1]

  assert.ok(forced)
  assert.ok(protectedPaths)
  for (const endpoint of [
    'deleteBook',
    'deleteBookSources',
    'deleteRssSources',
    'deleteReplaceRule',
  ]) {
    assert.match(forced, new RegExp(`'${endpoint}'`))
    assert.match(protectedPaths, new RegExp(`'${endpoint}'`))
  }
  assert.match(
    axios,
    /requestSourceApiToken\(\{\s*requireToken: requireTokenPaths\.has\(endpoint\),?\s*\}\)/,
  )
  assert.match(
    axios,
    /if \(token\) config\.headers\.set\('X-Legado-Token', token\)/,
  )
  // 普通受保护路径仍沿用保护开关语义：未强制时保护关闭不索取令牌。
  assert.match(
    token,
    /if \(!options\.requireToken\) \{\s*if \(!\(await isSourceApiTokenRequired\(\)\)\) return undefined\s*\}/,
  )
})
