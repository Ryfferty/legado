import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  DISPLAY_MAX_CODE_POINTS,
  DISPLAY_SOFT_TRUNCATE_CODE_POINTS,
  ELLIPSIS,
  INPUT_MAX_UTF8_BYTES,
  LABEL_COLLAPSE,
  LABEL_EXPAND,
  REVIEW_ALLOWED_ATTR,
  REVIEW_ALLOWED_TAGS,
  REVIEW_ATTR_CHECK,
  REVIEW_FORMAT_HTML,
  REVIEW_SUBTREE_REMOVED_TAGS,
  TREE_MAX_DEPTH,
  TREE_MAX_NODES,
  TRUNCATED_MARKER,
  collectTreeText,
  countCodePoints,
  displayHtml,
  displayText,
  escapeHtmlText,
  isReviewAttributeAllowed,
  isSafeReviewHref,
  limitInputUtf8Bytes,
  measureTree,
  planRender,
  sanitizeReviewRichText,
  sanitizeReviewRichTextWithBudget,
  truncateCodePoints,
  truncateReviewHtmlText,
} from '../src/utils/reviewRichText.js'

// 双端同一张白名单表：本清单与 Android 端
// app/src/test/java/io/legado/app/model/analyzeRule/ReviewRichTextTest.kt 的
// `whitelist is closed to exactly fifteen tags with anchor href only` 用同一组期望值。
test('whitelist matches the frozen fifteen-tag table shared with Android', () => {
  assert.deepEqual(REVIEW_ALLOWED_TAGS, [
    'a',
    'b',
    'strong',
    'i',
    'em',
    'u',
    's',
    'br',
    'p',
    'blockquote',
    'pre',
    'code',
    'ul',
    'ol',
    'li',
  ])
  assert.deepEqual(REVIEW_ALLOWED_ATTR, ['href'])
  // 属性策略是标签—属性二元组，不是全局 href 放行
  assert.equal(isReviewAttributeAllowed('href', 'a'), true)
  assert.equal(isReviewAttributeAllowed('href', 'A'), true)
  assert.equal(isReviewAttributeAllowed('HREF', 'a'), true)
  assert.equal(isReviewAttributeAllowed('href', 'b'), false)
  assert.equal(isReviewAttributeAllowed('href', 'strong'), false)
  assert.equal(isReviewAttributeAllowed('aria-label', 'a'), false)
  assert.equal(isReviewAttributeAllowed('target', 'a'), false)
  assert.equal(isReviewAttributeAllowed(null, 'a'), false)
  assert.equal(isReviewAttributeAllowed('href', null), false)
  assert.equal(REVIEW_ATTR_CHECK, isReviewAttributeAllowed)
  assert.deepEqual(REVIEW_SUBTREE_REMOVED_TAGS, [
    'script',
    'style',
    'iframe',
    'object',
    'embed',
  ])
  assert.equal(REVIEW_FORMAT_HTML, 'html')
})

test('only http and https hrefs are safe (case insensitive, decoded values)', () => {
  for (const href of ['http://x', 'https://x', 'HTTP://X/Y', 'HTTPS://x?y=1#z']) {
    assert.equal(isSafeReviewHref(href), true, href)
  }
  for (const href of [
    'javascript:alert(1)',
    'JaVaScRiPt:alert(1)',
    'data:text/html;base64,PHNjcmlwdD4=',
    'vbscript:x',
    '/relative',
    '#anchor',
    'ftp://x',
    'httpx://x',
    ' javascript:x',
    'java\tscript:x',
    '',
  ]) {
    assert.equal(isSafeReviewHref(href), false, href)
  }
  assert.equal(isSafeReviewHref(null), false)
  assert.equal(isSafeReviewHref(undefined), false)
  assert.equal(isSafeReviewHref(123), false)
})

// 真实 DOMPurify 行为（15 标签/子树删除/实体解码后的 href 判定）需浏览器 DOM，
// 按批五安排在波二用真 DOM 环境验证；本用例验证本模块注入 DOMPurify 的
// 配置闭包与渲染后处理（href 降级、target/rel 强制）逻辑本身。
test('sanitizeReviewRichText passes the closed config and hardens anchors', () => {
  const makeAnchor = initialHref => ({
    attrs: initialHref === null ? {} : { href: initialHref },
    getAttribute(name) {
      return name === 'href' ? (this.attrs.href ?? null) : null
    },
    removeAttribute(name) {
      delete this.attrs[name]
    },
    setAttribute(name, value) {
      this.attrs[name] = value
    },
  })

  const safe = makeAnchor('https://example.com/x')
  const unsafe = makeAnchor('javascript:alert(1)')
  const relative = makeAnchor('/relative')
  const bare = makeAnchor(null)
  const body = {
    anchors: [safe, unsafe, relative, bare],
    querySelectorAll(selector) {
      if (selector === 'a') return this.anchors
      if (selector === 'pre') return []
      throw new Error('unexpected selector ' + selector)
    },
    innerHTML: '<b>sanitized</b>',
  }

  let capturedHtml = null
  let capturedConfig = null
  const purify = {
    sanitize(html, config) {
      capturedHtml = html
      capturedConfig = config
      return body
    },
  }

  const result = sanitizeReviewRichText('<b>input</b>', purify)

  assert.equal(capturedHtml, '<b>input</b>')
  assert.equal(result, '<b>sanitized</b>')
  // 二道净化配置与冻结白名单同表；全局属性为空，href 仅按 a[href] 二元组放行
  assert.equal(capturedConfig.ALLOWED_TAGS, REVIEW_ALLOWED_TAGS)
  assert.deepEqual(capturedConfig.ALLOWED_ATTR, [])
  assert.equal(capturedConfig.ADD_ATTR, REVIEW_ATTR_CHECK)
  assert.equal(capturedConfig.FORBID_CONTENTS, REVIEW_SUBTREE_REMOVED_TAGS)
  assert.equal(capturedConfig.ALLOW_DATA_ATTR, false)
  assert.equal(capturedConfig.ALLOW_ARIA_ATTR, false)
  assert.equal(capturedConfig.KEEP_CONTENT, true)
  assert.equal(capturedConfig.RETURN_DOM, true)
  // 安全链接保留 href 并强制 target=_blank rel=noopener noreferrer
  assert.deepEqual(safe.attrs, {
    href: 'https://example.com/x',
    target: '_blank',
    rel: 'noopener noreferrer',
  })
  // 不安全/相对 href 去属性保文本（a 退化为纯文本）
  assert.deepEqual(unsafe.attrs, {})
  assert.deepEqual(relative.attrs, {})
  assert.deepEqual(bare.attrs, {})
})

// ---------- 批九 P6-04 评论长内容三预算：测试用轻量 DOM／净化器替身 ----------
// 真实 DOMPurify 行为需浏览器 DOM（node --test 无 DOM）。这里用最小 DOM 树和
// 按冻结白名单契约实现的 purify 替身驱动 sanitizeReviewRichTextWithBudget 全链，
// 覆盖输入硬限、净化后树计数／降级、显示 code point 预算与展开／收起。

const TEST_FORBIDDEN_TAGS = new Set(['script', 'style', 'iframe', 'object', 'embed'])
const TEST_ALLOWED_TAGS = new Set([
  'a',
  'b',
  'strong',
  'i',
  'em',
  'u',
  's',
  'br',
  'p',
  'blockquote',
  'pre',
  'code',
  'ul',
  'ol',
  'li',
])

const decodeTestEntities = text =>
  text
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&amp;/g, '&')

const escapeTestAttr = value =>
  String(value).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;')

const isTestSpace = ch => ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r'

const isTestTagChar = ch => {
  if (!ch) return false
  const code = ch.charCodeAt(0)
  return (
    (code >= 48 && code <= 57) ||
    (code >= 65 && code <= 90) ||
    (code >= 97 && code <= 122)
  )
}

function serializeTestNode(node) {
  if (node.nodeType === 3) return escapeHtmlText(node.data ?? '')
  if (node.nodeType !== 1) return ''
  const tag = node.tagName.toLowerCase()
  const attrs = Object.entries(node.attrs ?? {})
    .map(([key, value]) => ' ' + key + '="' + escapeTestAttr(value) + '"')
    .join('')
  if (tag === 'br') return '<br' + attrs + '>'
  const inner = (node.childNodes ?? []).map(serializeTestNode).join('')
  return '<' + tag + attrs + '>' + inner + '</' + tag + '>'
}

const makeTestTextNode = data => ({
  nodeType: 3,
  data,
  parentNode: null,
})

const makeTestElementNode = (tagName, attrs = {}) => ({
  nodeType: 1,
  tagName: tagName.toUpperCase(),
  attrs: { ...attrs },
  childNodes: [],
  parentNode: null,
  get firstChild() {
    return this.childNodes[0] ?? null
  },
  appendChild(child) {
    if (child.parentNode) child.parentNode.removeChild(child)
    child.parentNode = this
    this.childNodes.push(child)
    return child
  },
  removeChild(child) {
    const index = this.childNodes.indexOf(child)
    if (index >= 0) this.childNodes.splice(index, 1)
    child.parentNode = null
    return child
  },
  remove() {
    if (this.parentNode) this.parentNode.removeChild(this)
  },
  getAttribute(name) {
    return Object.prototype.hasOwnProperty.call(this.attrs, name) ? this.attrs[name] : null
  },
  setAttribute(name, value) {
    this.attrs[name] = String(value)
  },
  removeAttribute(name) {
    delete this.attrs[name]
  },
  querySelectorAll(selector) {
    const wanted = String(selector).toLowerCase()
    const result = []
    const walk = current => {
      for (const child of current.childNodes) {
        if (child.nodeType !== 1) continue
        if (child.tagName.toLowerCase() === wanted) result.push(child)
        walk(child)
      }
    }
    walk(this)
    return result
  },
  get textContent() {
    return collectTreeText(this)
  },
  get innerHTML() {
    return this.childNodes.map(serializeTestNode).join('')
  },
})

const parseTestTagAttrs = attrPart => {
  const attrs = {}
  let i = 0
  while (i < attrPart.length) {
    while (i < attrPart.length && isTestSpace(attrPart[i])) i++
    if (i >= attrPart.length) break
    let name = ''
    while (
      i < attrPart.length &&
      !isTestSpace(attrPart[i]) &&
      attrPart[i] !== '=' &&
      attrPart[i] !== '/' &&
      attrPart[i] !== '>'
    ) {
      name += attrPart[i]
      i++
    }
    while (i < attrPart.length && isTestSpace(attrPart[i])) i++
    let value = ''
    if (attrPart[i] === '=') {
      i++
      while (i < attrPart.length && isTestSpace(attrPart[i])) i++
      const quote = attrPart[i]
      if (quote === '"' || quote === "'") {
        i++
        while (i < attrPart.length && attrPart[i] !== quote) {
          value += attrPart[i]
          i++
        }
        if (attrPart[i] === quote) i++
      } else {
        while (i < attrPart.length && !isTestSpace(attrPart[i]) && attrPart[i] !== '>') {
          value += attrPart[i]
          i++
        }
      }
    }
    if (name) attrs[name.toLowerCase()] = decodeTestEntities(value)
  }
  return attrs
}

/** 仅覆盖夹具所需语法的最小 HTML 片段解析（实体解码、属性、br 空元素、迭代闭合）。 */
const parseTestHtmlFragment = html => {
  const root = makeTestElementNode('body')
  const stack = [root]
  let i = 0
  const appendText = text => {
    if (!text) return
    const decoded = decodeTestEntities(text)
    const parent = stack[stack.length - 1]
    const last = parent.childNodes[parent.childNodes.length - 1]
    if (last && last.nodeType === 3) last.data += decoded
    else parent.appendChild(makeTestTextNode(decoded))
  }
  while (i < html.length) {
    const lt = html.indexOf('<', i)
    if (lt === -1) {
      appendText(html.slice(i))
      break
    }
    if (lt > i) appendText(html.slice(i, lt))
    let j = lt + 1
    let quote = null
    while (j < html.length) {
      const ch = html[j]
      if (quote) {
        if (ch === quote) quote = null
      } else if (ch === '"' || ch === "'") {
        quote = ch
      } else if (ch === '>') {
        break
      }
      j++
    }
    if (j >= html.length) {
      appendText(html.slice(lt))
      break
    }
    const raw = html.slice(lt, j + 1)
    if (raw.startsWith('</')) {
      const name = raw.slice(2, -1).trim().toLowerCase()
      for (let k = stack.length - 1; k >= 1; k--) {
        if (stack[k].tagName.toLowerCase() === name) {
          stack.length = k
          break
        }
      }
    } else if (!raw.startsWith('<!--')) {
      let p = 1
      while (p < raw.length && isTestSpace(raw[p])) p++
      let tag = ''
      while (p < raw.length && isTestTagChar(raw[p])) {
        tag += raw[p]
        p++
      }
      if (!tag) {
        appendText(raw)
      } else {
        const lower = tag.toLowerCase()
        const attrs = parseTestTagAttrs(raw.slice(p, raw.endsWith('/>') ? -2 : -1))
        const el = makeTestElementNode(lower, attrs)
        stack[stack.length - 1].appendChild(el)
        if (!(lower === 'br' || raw.endsWith('/>'))) stack.push(el)
      }
    }
    i = j + 1
  }
  return root
}

/** 按冻结白名单契约构造 DOMPurify 替身：五类删子树、白名单外 unwrap 保文、仅 a[href]。 */
const cleanTestChildren = children => {
  const out = []
  for (const child of children) {
    if (child.nodeType === 3) {
      out.push(makeTestTextNode(child.data))
      continue
    }
    if (child.nodeType !== 1) continue
    const tag = child.tagName.toLowerCase()
    if (TEST_FORBIDDEN_TAGS.has(tag)) continue
    if (TEST_ALLOWED_TAGS.has(tag)) {
      const attrs = {}
      if (tag === 'a' && child.attrs.href !== undefined) attrs.href = child.attrs.href
      const el = makeTestElementNode(tag, attrs)
      for (const grand of cleanTestChildren(child.childNodes)) el.appendChild(grand)
      out.push(el)
    } else {
      out.push(...cleanTestChildren(child.childNodes))
    }
  }
  return out
}

const makeTestPurify = capture => ({
  sanitize(html, config) {
    if (capture) {
      capture.html = html
      capture.config = config
    }
    const parsed = parseTestHtmlFragment(html)
    const body = makeTestElementNode('body')
    for (const child of cleanTestChildren(parsed.childNodes)) body.appendChild(child)
    return body
  },
})

const repeat = (unit, count) => unit.repeat(count)

const endsWithLoneHighSurrogate = text => {
  if (!text.length) return false
  const code = text.charCodeAt(text.length - 1)
  return code >= 0xd800 && code <= 0xdbff
}

const hasUnclosedTagTail = html => html.lastIndexOf('<') > html.lastIndexOf('>')

// 常量与 Android ReviewRichText.kt 同值同源对表。
test('budget constants match frozen contract and Android source', () => {
  assert.equal(INPUT_MAX_UTF8_BYTES, 16384)
  assert.equal(DISPLAY_MAX_CODE_POINTS, 4096)
  assert.equal(DISPLAY_SOFT_TRUNCATE_CODE_POINTS, 1024)
  assert.equal(TREE_MAX_NODES, 4096)
  assert.equal(TREE_MAX_DEPTH, 32)
  assert.equal(LABEL_EXPAND, '展开')
  assert.equal(LABEL_COLLAPSE, '收起')
  assert.equal(ELLIPSIS, '…')
  assert.equal(TRUNCATED_MARKER, '（已截断）')

  const kt = readFileSync(
    new URL(
      '../../../app/src/main/java/io/legado/app/model/analyzeRule/ReviewRichText.kt',
      import.meta.url,
    ),
    'utf8',
  )
  const ktLines = kt.split('\n').map(line => line.replace('\r', ''))
  const expected = {
    INPUT_MAX_UTF8_BYTES: INPUT_MAX_UTF8_BYTES,
    DISPLAY_MAX_CODE_POINTS: DISPLAY_MAX_CODE_POINTS,
    DISPLAY_SOFT_TRUNCATE_CODE_POINTS: DISPLAY_SOFT_TRUNCATE_CODE_POINTS,
    TREE_MAX_NODES: TREE_MAX_NODES,
    TREE_MAX_DEPTH: TREE_MAX_DEPTH,
  }
  for (const [name, value] of Object.entries(expected)) {
    const line = ktLines.find(entry => entry.includes('const val ' + name + ' '))
    assert.ok(line, 'missing Kotlin constant ' + name)
    const digits = /[0-9]+/.exec(line.slice(line.indexOf('=')))
    assert.ok(digits, 'non-numeric Kotlin constant ' + name)
    assert.equal(Number(digits[0]), value, name)
  }
})

test('input limit allows exactly 16384 UTF-8 bytes and truncates beyond', () => {
  const exact = repeat('a', 16384)
  const exactResult = limitInputUtf8Bytes(exact)
  assert.equal(exactResult.truncated, false)
  assert.equal(exactResult.text, exact)
  assert.equal(exactResult.utf8Bytes, 16384)

  const over = repeat('a', 16385)
  const overResult = limitInputUtf8Bytes(over)
  assert.equal(overResult.truncated, true)
  assert.equal(overResult.text, repeat('a', 16384))
  assert.equal(overResult.utf8Bytes, 16384)

  const capture = {}
  const result = sanitizeReviewRichTextWithBudget(over, makeTestPurify(capture))
  assert.equal(capture.html, repeat('a', 16384))
  assert.equal(result.inputTruncated, true)
  assert.equal(result.textTruncated, true)
  assert.equal(result.truncated, true)
  assert.equal(result.degraded, false)
  assert.equal(result.textCodePoints, 4096)
  assert.equal(result.html, repeat('a', 4096))
  assert.equal(result.nodeCount, 1)
  assert.equal(result.depth, 1)
})

test('input limit truncates on UTF-8 sequence boundary without splitting multibyte', () => {
  // 3-byte CJK at boundary
  assert.deepEqual(limitInputUtf8Bytes(repeat('a', 16381) + '中'), {
    text: repeat('a', 16381) + '中',
    truncated: false,
    utf8Bytes: 16384,
  })
  assert.deepEqual(limitInputUtf8Bytes(repeat('a', 16382) + '中'), {
    text: repeat('a', 16382),
    truncated: true,
    utf8Bytes: 16382,
  })
  // 2-byte char at boundary
  assert.deepEqual(limitInputUtf8Bytes(repeat('a', 16383) + 'é'), {
    text: repeat('a', 16383),
    truncated: true,
    utf8Bytes: 16383,
  })
  // 4-byte supplementary-plane emoji at boundary (never splits surrogate pair)
  assert.deepEqual(limitInputUtf8Bytes(repeat('a', 16380) + '😀'), {
    text: repeat('a', 16380) + '😀',
    truncated: false,
    utf8Bytes: 16384,
  })
  for (const prefixLen of [16381, 16382]) {
    const input = repeat('a', prefixLen) + '😀'
    const result = limitInputUtf8Bytes(input)
    assert.equal(result.truncated, true)
    assert.equal(result.text, repeat('a', prefixLen))
    assert.equal(result.utf8Bytes, prefixLen)
    assert.ok(!result.text.includes(String.fromCharCode(0xfffd)))
    assert.ok(!endsWithLoneHighSurrogate(result.text))
  }
  // pipeline receives the boundary-truncated source before DOMPurify
  const capture = {}
  const source = repeat('a', 16382) + '中' + 'b'
  const result = sanitizeReviewRichTextWithBudget(source, makeTestPurify(capture))
  assert.equal(capture.html, repeat('a', 16382))
  assert.equal(result.inputTruncated, true)
  assert.equal(result.html, repeat('a', 4096))
})

test('display code point budget counts surrogate pairs without splitting', () => {
  assert.equal(countCodePoints('😀'), 1)
  assert.equal(countCodePoints('a😀中'), 3)
  assert.equal(truncateCodePoints('a😀中', 2), 'a😀')

  // 1024/1025 soft boundary with supplementary-plane emoji
  const softExact = displayText(repeat('😀', 1024), false)
  assert.equal(softExact.truncated, false)
  assert.equal(softExact.expandable, false)
  assert.equal(softExact.totalCodePoints, 1024)
  assert.equal(softExact.text, repeat('😀', 1024))

  const softOver = displayText(repeat('😀', 1025), false)
  assert.equal(softOver.truncated, true)
  assert.equal(softOver.expandable, true)
  assert.equal(softOver.hardTruncated, false)
  assert.equal(countCodePoints(softOver.text), 1024)
  assert.equal(softOver.text, repeat('😀', 1024))

  const softOverExpanded = displayText(repeat('😀', 1025), true)
  assert.equal(softOverExpanded.truncated, false)
  assert.equal(softOverExpanded.expandable, true)
  assert.equal(softOverExpanded.text, repeat('😀', 1025))

  // mixed pair straddling the soft boundary keeps complete pair
  const mixed = displayText(repeat('a', 1023) + '😀😀', false)
  assert.equal(mixed.text, repeat('a', 1023) + '😀')
  assert.equal(countCodePoints(mixed.text), 1024)

  // hard boundary 4096/4097 with supplementary-plane emoji
  const hardExact = displayText(repeat('a', 4095) + '😀', true)
  assert.equal(hardExact.truncated, false)
  assert.equal(hardExact.hardTruncated, false)
  assert.equal(hardExact.totalCodePoints, 4096)

  const hardOver = displayText(repeat('a', 4095) + '😀😀', true)
  assert.equal(hardOver.truncated, true)
  assert.equal(hardOver.hardTruncated, true)
  assert.equal(hardOver.text, repeat('a', 4095) + '😀')
  assert.equal(countCodePoints(hardOver.text), 4096)

  // 4096 emoji = 16384 UTF-8 bytes fits input hard limit; 4097 does not
  assert.equal(limitInputUtf8Bytes(repeat('😀', 4096)).truncated, false)
  const emojiOver = limitInputUtf8Bytes(repeat('😀', 4097))
  assert.equal(emojiOver.truncated, true)
  assert.equal(emojiOver.text, repeat('😀', 4096))
  assert.equal(emojiOver.utf8Bytes, 16384)
})

test('sanitize caps display text at 4096 code points with entity and unicode boundaries', () => {
  const long = repeat('a', 5000)
  const capped = sanitizeReviewRichTextWithBudget(long, makeTestPurify())
  assert.equal(capped.html, repeat('a', 4096))
  assert.equal(capped.textTruncated, true)
  assert.equal(capped.truncated, true)
  assert.equal(capped.degraded, false)
  assert.equal(capped.textCodePoints, 4096)
  assert.equal(capped.nodeCount, 1)
  assert.equal(capped.depth, 1)

  // decoded entity counts as ONE code point; boundary does not split entity
  const entityExact = sanitizeReviewRichTextWithBudget(
    repeat('a', 4095) + '&amp;',
    makeTestPurify(),
  )
  assert.equal(entityExact.textTruncated, false)
  assert.equal(entityExact.textCodePoints, 4096)
  assert.equal(entityExact.html, repeat('a', 4095) + '&amp;')

  const entityOver = sanitizeReviewRichTextWithBudget(
    repeat('a', 4095) + '&amp;b',
    makeTestPurify(),
  )
  assert.equal(entityOver.textTruncated, true)
  assert.equal(entityOver.textCodePoints, 4096)
  assert.equal(entityOver.html, repeat('a', 4095) + '&amp;')
  assert.ok(!entityOver.html.includes('&am<'))
  assert.ok(!hasUnclosedTagTail(entityOver.html))

  const emojiOver = sanitizeReviewRichTextWithBudget(
    repeat('a', 4095) + '😀😀',
    makeTestPurify(),
  )
  assert.equal(emojiOver.textTruncated, true)
  assert.equal(emojiOver.html, repeat('a', 4095) + '😀')
  assert.equal(countCodePoints(emojiOver.html), 4096)
  assert.ok(!endsWithLoneHighSurrogate(emojiOver.html))
})

test('tree depth boundary 32 is legal and 33 degrades', () => {
  const depth32 = repeat('<blockquote>', 31) + '<br>' + repeat('</blockquote>', 31)
  const legal = sanitizeReviewRichTextWithBudget(depth32, makeTestPurify())
  assert.equal(legal.degraded, false)
  assert.equal(legal.truncated, false)
  assert.equal(legal.inputTruncated, false)
  assert.equal(legal.textTruncated, false)
  assert.equal(legal.depth, 32)
  assert.equal(legal.nodeCount, 32)
  assert.equal(legal.html, depth32)

  const depth33 = repeat('<blockquote>', 32) + '<br>' + repeat('</blockquote>', 32)
  const over = sanitizeReviewRichTextWithBudget(depth33, makeTestPurify())
  assert.equal(over.degraded, true)
  assert.equal(over.truncated, true)
  assert.equal(over.depth, 33)
  assert.equal(over.nodeCount, 33)
  assert.equal(over.html, '')
  assert.ok(!over.html.includes('<'))

  // text node is one level below its parent element: 31 nested b + text depth 32
  const textDepth32 = repeat('<b>', 31) + 'core' + repeat('</b>', 31)
  const textLegal = sanitizeReviewRichTextWithBudget(textDepth32, makeTestPurify())
  assert.equal(textLegal.degraded, false)
  assert.equal(textLegal.truncated, false)
  assert.equal(textLegal.depth, 32)
  assert.equal(textLegal.nodeCount, 32)
  assert.equal(textLegal.html, textDepth32)

  const textDepth33 = repeat('<b>', 32) + 'core' + repeat('</b>', 32)
  const textOver = sanitizeReviewRichTextWithBudget(textDepth33, makeTestPurify())
  assert.equal(textOver.degraded, true)
  assert.equal(textOver.truncated, true)
  assert.equal(textOver.depth, 33)
  assert.equal(textOver.html, 'core')
  assert.ok(!textOver.html.includes('<'))
})

test('tree node boundary 4096 is legal and over limit degrades', () => {
  const nodes4096 = repeat('<br>x', 2048)
  const legal = sanitizeReviewRichTextWithBudget(nodes4096, makeTestPurify())
  assert.equal(legal.degraded, false)
  assert.equal(legal.truncated, false)
  assert.equal(legal.nodeCount, 4096)
  assert.equal(legal.depth, 1)
  assert.equal(legal.textCodePoints, 2048)
  assert.equal(legal.html, nodes4096)

  const nodes4098 = repeat('<br>x', 2049)
  const over = sanitizeReviewRichTextWithBudget(nodes4098, makeTestPurify())
  assert.equal(over.degraded, true)
  assert.equal(over.truncated, true)
  assert.equal(over.nodeCount, 4097)
  assert.equal(over.depth, 1)
  assert.equal(over.html, repeat('x', 2049))
  assert.equal(over.textCodePoints, 2049)
  assert.ok(!over.html.includes('<br'))
})

test('shrink fixture unwrapped by purifier stays rich without truncation', () => {
  const shrink = repeat('<section>', 33) + '<b>x</b>' + repeat('</section>', 33)
  assert.ok(Buffer.byteLength(shrink, 'utf8') < INPUT_MAX_UTF8_BYTES)

  const result = sanitizeReviewRichTextWithBudget(shrink, makeTestPurify())
  assert.equal(result.html, '<b>x</b>')
  assert.equal(result.degraded, false)
  assert.equal(result.truncated, false)
  assert.equal(result.inputTruncated, false)
  assert.equal(result.textTruncated, false)
  assert.equal(result.depth, 2)
  assert.equal(result.nodeCount, 2)
  assert.equal(result.textCodePoints, 1)

  const collapsed = planRender(shrink, makeTestPurify(), false)
  const expanded = planRender(shrink, makeTestPurify(), true)
  for (const plan of [collapsed, expanded]) {
    assert.equal(plan.html, '<b>x</b>')
    assert.equal(plan.degraded, false)
    assert.equal(plan.truncated, false)
    assert.equal(plan.hardTruncated, false)
    assert.equal(plan.expandable, false)
    assert.equal(plan.totalCodePoints, 1)
    assert.equal(plan.depth, 2)
    assert.equal(plan.nodeCount, 2)
  }
})

test('degraded output is escaped plain text without dangerous markup', () => {
  const deepDangerous =
    repeat('<b>', 33) +
    '&lt;script&gt;alert(1)&lt;/script&gt;' +
    '<a href="javascript:alert(2)" onclick="e()">x</a>' +
    repeat('</b>', 33)
  const result = sanitizeReviewRichTextWithBudget(deepDangerous, makeTestPurify())
  assert.equal(result.degraded, true)
  assert.equal(result.truncated, true)
  assert.equal(result.html, '&lt;script&gt;alert(1)&lt;/script&gt;x')
  assert.ok(!result.html.includes('<'))
  assert.ok(!result.html.includes('onclick'))
  assert.ok(!result.html.includes('javascript:'))

  // degraded output re-parsed stays a single inert text node, no rich elements
  const again = sanitizeReviewRichTextWithBudget(result.html, makeTestPurify())
  assert.equal(again.degraded, false)
  assert.equal(again.truncated, false)
  assert.equal(again.html, result.html)
  assert.equal(again.nodeCount, 1)
  assert.equal(again.depth, 1)

  // wide shallow over limit with dangerous tags already removed by whitelist
  const wideDangerous =
    repeat('<br>x', 2049) + '<script>alert(9)</script><img src=x onerror=alert(8)>'
  const wideResult = sanitizeReviewRichTextWithBudget(wideDangerous, makeTestPurify())
  assert.equal(wideResult.degraded, true)
  assert.equal(wideResult.truncated, true)
  assert.equal(wideResult.html, repeat('x', 2049))
  assert.ok(!wideResult.html.includes('alert'))
  assert.ok(!wideResult.html.includes('script'))
  assert.ok(!wideResult.html.includes('<'))
})

test('deep input does not overflow stack and degrades safely', () => {
  const deepB = repeat('<b>', 1500) + 'safe' + repeat('</b>', 1500)
  assert.ok(Buffer.byteLength(deepB, 'utf8') < INPUT_MAX_UTF8_BYTES)
  const deepResult = sanitizeReviewRichTextWithBudget(deepB, makeTestPurify())
  assert.equal(deepResult.degraded, true)
  assert.equal(deepResult.truncated, true)
  assert.ok(deepResult.depth > TREE_MAX_DEPTH)
  assert.equal(deepResult.html, 'safe')

  // deep non-whitelisted wrappers unwrap to a tiny legal tree without crashing
  const deepSections = repeat('<section>', 700) + 'ok' + repeat('</section>', 700)
  assert.ok(Buffer.byteLength(deepSections, 'utf8') < INPUT_MAX_UTF8_BYTES)
  const unwrapped = sanitizeReviewRichTextWithBudget(deepSections, makeTestPurify())
  assert.equal(unwrapped.degraded, false)
  assert.equal(unwrapped.truncated, false)
  assert.equal(unwrapped.html, 'ok')
  assert.equal(unwrapped.nodeCount, 1)
  assert.equal(unwrapped.depth, 1)
})

test('plain text display budget and expand collapse round trip', () => {
  const long = repeat('a', 5000)
  const collapsed = displayText(long, false)
  assert.equal(collapsed.text, repeat('a', 1024))
  assert.equal(collapsed.truncated, true)
  assert.equal(collapsed.expandable, true)
  assert.equal(collapsed.hardTruncated, true)

  const expanded = displayText(long, true)
  assert.equal(expanded.text, repeat('a', 4096))
  assert.equal(expanded.truncated, true)
  assert.equal(expanded.expandable, true)
  assert.equal(expanded.hardTruncated, true)

  // collapse round trip returns the exact same bounded view
  assert.deepEqual(displayText(long, false), collapsed)

  // boundaries: 1024 exact not truncated; 1025 soft-truncated but not hard
  const exactSoft = displayText(repeat('a', 1024), false)
  assert.equal(exactSoft.truncated, false)
  assert.equal(exactSoft.expandable, false)
  assert.equal(exactSoft.text, repeat('a', 1024))
  const overSoft = displayText(repeat('a', 1025), false)
  assert.equal(overSoft.truncated, true)
  assert.equal(overSoft.expandable, true)
  assert.equal(overSoft.hardTruncated, false)
  assert.equal(overSoft.text, repeat('a', 1024))
  assert.equal(displayText(repeat('a', 1025), true).text, repeat('a', 1025))

  // long pure text degraded from tree overflow also passes display code point cap
  const deepLongText = repeat('<b>', 33) + repeat('x', 5000) + repeat('</b>', 33)
  assert.ok(Buffer.byteLength(deepLongText, 'utf8') < INPUT_MAX_UTF8_BYTES)
  const degraded = sanitizeReviewRichTextWithBudget(deepLongText, makeTestPurify())
  assert.equal(degraded.degraded, true)
  assert.equal(degraded.textTruncated, true)
  assert.equal(degraded.html, repeat('x', 4096))
  assert.equal(degraded.textCodePoints, 4096)
})

test('rich expand collapse round trip never reparses unbounded tree', () => {
  const raw = '<b>' + repeat('a', 20000) + '</b>'
  const purify = makeTestPurify()
  const collapsed = planRender(raw, purify, false)
  const expanded = planRender(raw, purify, true)
  const collapsedAgain = planRender(raw, purify, false)

  assert.deepEqual(collapsedAgain, collapsed)
  for (const plan of [collapsed, expanded]) {
    assert.equal(plan.inputTruncated, true)
    assert.equal(plan.textTruncated, true)
    assert.equal(plan.truncated, true)
    assert.equal(plan.hardTruncated, true)
    assert.equal(plan.expandable, true)
    assert.equal(plan.totalCodePoints, 4096)
    assert.equal(plan.degraded, false)
  }
  assert.equal(collapsed.html, '<b>' + repeat('a', 1024) + '</b>')
  assert.equal(expanded.html, '<b>' + repeat('a', 4096) + '</b>')

  // expand/collapse reuse the already-sanitized bounded output; displayHtml never re-sanitizes
  const sanitized = sanitizeReviewRichTextWithBudget(raw, makeTestPurify())
  assert.equal(displayHtml(sanitized.html, false).html, collapsed.html)
  assert.equal(displayHtml(sanitized.html, true).html, expanded.html)
  assert.equal(displayHtml(sanitized.html, false).totalCodePoints, 4096)
})

test('old plain text and short rich content remain unchanged in display', () => {
  const legacyPlain = '普通 <b>字面</b> &lt;y&gt;'
  const plain = displayText(legacyPlain, false)
  assert.equal(plain.text, legacyPlain)
  assert.equal(plain.truncated, false)
  assert.equal(plain.expandable, false)
  assert.equal(plain.hardTruncated, false)

  const rich = displayHtml('<b>加粗</b><i>斜体</i>', false)
  assert.equal(rich.html, '<b>加粗</b><i>斜体</i>')
  assert.equal(rich.totalCodePoints, 4)
  assert.equal(rich.truncated, false)
  assert.equal(rich.expandable, false)
  assert.equal(rich.hardTruncated, false)
})

test('entity boundary in display html truncation keeps tags and entities intact', () => {
  const htmlExact = '<b>' + repeat('a', 1023) + '&amp;</b>'
  const exact = displayHtml(htmlExact, false)
  assert.equal(exact.truncated, false)
  assert.equal(exact.html, htmlExact)
  assert.equal(exact.totalCodePoints, 1024)

  const htmlOver = '<p><b>' + repeat('a', 1023) + '&amp;b</b></p>'
  const over = displayHtml(htmlOver, false)
  assert.equal(over.truncated, true)
  assert.equal(over.totalCodePoints, 1025)
  assert.equal(over.html, '<p><b>' + repeat('a', 1023) + '&amp;</b></p>')

  const emojiBoundary = '<b>' + repeat('a', 1023) + '😀😀</b>'
  const emoji = displayHtml(emojiBoundary, false)
  assert.equal(emoji.truncated, true)
  assert.equal(emoji.html, '<b>' + repeat('a', 1023) + '😀</b>')
  assert.ok(!endsWithLoneHighSurrogate(emoji.html))

  const truncated = truncateReviewHtmlText('<b>' + repeat('a', 1025) + '</b>', 1024)
  assert.equal(truncated.truncated, true)
  assert.equal(truncated.keptCodePoints, 1024)
  assert.equal(truncated.html, '<b>' + repeat('a', 1024) + '</b>')

  // TREE helpers are iterative and pure
  const tree = parseTestHtmlFragment('<b>one</b><i>two</i>')
  assert.deepEqual(measureTree(tree), { nodeCount: 4, depth: 2, withinLimits: true })
  assert.equal(collectTreeText(tree), 'onetwo')
  assert.equal(escapeHtmlText('<a&b>'), '&lt;a&amp;b&gt;')
})

test('review component source shows soft truncation expand and no reparse on toggle', () => {
  const vue = readFileSync(
    new URL('../src/components/ReviewRichText.vue', import.meta.url),
    'utf8',
  )
  assert.match(vue, /sanitizeReviewRichTextWithBudget\(props\.content, purify\)/)
  assert.match(vue, /const current = sanitized\.value/)
  assert.match(vue, /displayHtml\(current\.html, expanded\.value\)/)
  assert.match(vue, /displayText\(props\.content \?\? '', expanded\.value\)/)
  assert.doesNotMatch(vue, /displayHtml\(props\.content/)
  assert.match(vue, /const toggleExpanded = \(\) => \{\s*expanded\.value = !expanded\.value/)
  assert.match(vue, /v-html="display\.html"/)
  assert.match(vue, /TRUNCATED_MARKER/)
  assert.match(vue, /ELLIPSIS/)
  assert.match(vue, /LABEL_EXPAND/)
  assert.match(vue, /LABEL_COLLAPSE/)
})
